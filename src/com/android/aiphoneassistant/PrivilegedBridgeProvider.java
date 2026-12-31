/*
 * Copyright (C) 2026 The AgentVisOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.aiphoneassistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import moe.shizuku.api.BinderContainer;

/**
 * Receives the root worker's {@link IPrivilegedWorker} binder (WP2 Step 2.2).
 *
 * <p>Declared exported with {@code android.permission.INTERACT_ACROSS_USERS_FULL}
 * so only the app itself, root (uid 0) and privileged system identities can
 * call it. {@code RootWorkerMain} invokes {@code call("register", ...)} with a
 * {@link BinderContainer}; the binder is forwarded to the active
 * {@link RootBackend} only if the call carries the expected per-launch token
 * and the backend is actually waiting for a worker.
 *
 * <p>This is deliberately narrow: unknown methods, missing binders, wrong
 * tokens and unexpected calls are rejected with {@code ok=false}.
 */
public class PrivilegedBridgeProvider extends ContentProvider {
    private static final String TAG = "AIPhoneAssistant.BridgeProvider";

    public static final String AUTHORITY = "com.android.aiphoneassistant.privileged";
    public static final String METHOD_REGISTER = "register";

    /** BinderContainer wrapping the IPrivilegedWorker binder. */
    public static final String EXTRA_WORKER = "worker";
    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_UID = "uid";
    public static final String EXTRA_PID = "pid";
    /** Reply: app-owned binder the worker links to so it exits if the app dies. */
    public static final String EXTRA_APP_BINDER = "appBinder";

    /** Reply fields: ok=true and (on failure) error. */
    public static final String EXTRA_OK = "ok";
    public static final String EXTRA_ERROR = "error";

    @Override
    public boolean onCreate() {
        Log.i(TAG, "PrivilegedBridgeProvider created");
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Log.i(TAG, "call method=" + method + " arg=" + arg);
        if (!METHOD_REGISTER.equals(method)) {
            return failure("unknown method: " + method);
        }
        if (extras == null) {
            return failure("missing extras");
        }
        try {
            extras.setClassLoader(BinderContainer.class.getClassLoader());
            BinderContainer container = extras.getParcelable(EXTRA_WORKER,
                    BinderContainer.class);
            IBinder binder = container != null ? container.binder : null;
            int uid = extras.getInt(EXTRA_UID, -1);
            int pid = extras.getInt(EXTRA_PID, -1);
            String token = extras.getString(EXTRA_TOKEN, "");
            Log.i(TAG, "register request from uid=" + uid + " pid=" + pid
                    + " binder=" + (binder != null)
                    + " token=" + (token == null || token.isEmpty() ? "<none>" : "<set>"));
            if (binder == null) {
                return failure("missing worker binder");
            }
            Context context = getContext();
            boolean accepted = PrivilegedBackendManager.handleRootWorkerRegistration(
                    context, binder, uid, pid, token);
            if (!accepted) {
                Log.w(TAG, "Rejected root worker registration from uid=" + uid
                        + " pid=" + pid);
                return failure("unexpected worker registration");
            }
            Bundle reply = new Bundle();
            reply.putBoolean(EXTRA_OK, true);
            IBinder appBinder = PrivilegedBackendManager.getRootAppBinder();
            if (appBinder != null) {
                reply.putParcelable(EXTRA_APP_BINDER, new BinderContainer(appBinder));
            }
            Log.i(TAG, "Accepted root worker from uid=" + uid + " pid=" + pid);
            return reply;
        } catch (Throwable t) {
            Log.w(TAG, "register failed", t);
            return failure(String.valueOf(t.getMessage()));
        }
    }

    private static Bundle failure(String error) {
        Bundle reply = new Bundle();
        reply.putBoolean(EXTRA_OK, false);
        reply.putString(EXTRA_ERROR, error);
        return reply;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
            String[] selectionArgs) {
        return 0;
    }
}
