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

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;

import moe.shizuku.api.BinderContainer;

/**
 * Entry point of the Root transport (WP2 Step 2.2).
 *
 * <p>Launched by {@link RootBackend} through {@code su -c "CLASSPATH=<apk>
 * app_process /system/bin --nice-name=aiphone_worker
 * com.android.aiphoneassistant.RootWorkerMain <package> <token>"}. The process
 * runs as root (uid 0), creates a {@link PrivilegedWorkerCore} with a system
 * Context, and registers a {@link PrivilegedWorkerBinder} with the app's
 * exported {@link PrivilegedBridgeProvider} via
 * {@code ContentResolver.call("content://...", "register", ...)}. The token
 * lets the app validate that the registering worker is the one it launched.
 *
 * <p>Hidden-API restrictions are lifted first with
 * {@code VMRuntime.setHiddenApiExemptions("L")}. A dedicated binder pool thread
 * is started so transactions arrive while the main thread sits in
 * {@link Looper#loop()}.
 */
public final class RootWorkerMain {
    private static final String TAG = "AIPhoneAssistant.RootWorker";

    /**
     * Kept alive for the process lifetime: linkToDeath is automatically
     * unlinked when all references to a BinderProxy are dropped, so the
     * app-owned binder must be held here for app-death detection to work.
     */
    @SuppressWarnings("FieldCanBeLocal")
    private static IBinder sAppBinder;

    private RootWorkerMain() {
    }

    public static void main(String[] args) {
        try {
            enableHiddenApiExemptions();
            if (Looper.getMainLooper() == null) {
                Looper.prepareMainLooper();
            }
            startBinderThreadPool();

            String packageName = args.length > 0 && args[0] != null
                    ? args[0] : "com.android.aiphoneassistant";
            String token = args.length > 1 && args[1] != null ? args[1] : "";
            Log.i(TAG, "Root worker starting: uid=" + Process.myUid()
                    + " pid=" + Process.myPid() + " package=" + packageName
                    + " token=" + (token.isEmpty() ? "<none>" : "<set>"));

            Context context = acquireSystemContext();
            if (context == null) {
                Log.e(TAG, "Cannot acquire a system Context (ActivityThread.systemMain); exiting");
                System.exit(2);
                return;
            }

            PrivilegedWorkerCore core = new PrivilegedWorkerCore(context);
            try {
                core.initialize();
            } catch (Throwable t) {
                // Capture/input are retried lazily; keep going so the app at
                // least sees a connected worker and a clear log.
                Log.w(TAG, "Worker core initialize failed; continuing", t);
            }
            PrivilegedWorkerBinder binder = new PrivilegedWorkerBinder(core) {
                @Override
                public void shutdown() {
                    exitSoon();
                }

                @Override
                public void destroy() {
                    exitSoon();
                }

                private void exitSoon() {
                    Log.i(TAG, "Shutdown requested; exiting");
                    Thread exit = new Thread(() -> {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ignored) {
                            // Exit immediately anyway.
                        }
                        System.exit(0);
                    }, "aiphone-root-exit");
                    exit.setDaemon(true);
                    exit.start();
                }
            };

            Bundle extras = new Bundle();
            extras.putParcelable(PrivilegedBridgeProvider.EXTRA_WORKER,
                    new BinderContainer(binder));
            extras.putInt(PrivilegedBridgeProvider.EXTRA_UID, Process.myUid());
            extras.putInt(PrivilegedBridgeProvider.EXTRA_PID, Process.myPid());
            extras.putString(PrivilegedBridgeProvider.EXTRA_TOKEN, token);

            long startedAt = SystemClock.uptimeMillis();
            Bundle reply;
            try {
                Uri uri = Uri.parse("content://" + PrivilegedBridgeProvider.AUTHORITY);
                reply = context.getContentResolver().call(
                        uri, PrivilegedBridgeProvider.METHOD_REGISTER, null, extras);
            } catch (Throwable t) {
                Log.e(TAG, "Failed to register worker with "
                        + PrivilegedBridgeProvider.AUTHORITY, t);
                core.release();
                System.exit(3);
                return;
            }
            boolean accepted = reply != null
                    && reply.getBoolean(PrivilegedBridgeProvider.EXTRA_OK, false);
            if (!accepted) {
                String error = reply != null
                        ? reply.getString(PrivilegedBridgeProvider.EXTRA_ERROR) : "no reply";
                Log.e(TAG, "Bridge rejected worker registration: " + error);
                core.release();
                System.exit(3);
                return;
            }
            // Exit automatically if the app process goes away while the worker
            // is idle (root processes would otherwise outlive the app).
            try {
                reply.setClassLoader(BinderContainer.class.getClassLoader());
                BinderContainer appContainer = reply.getParcelable(
                        PrivilegedBridgeProvider.EXTRA_APP_BINDER, BinderContainer.class);
                if (appContainer != null && appContainer.binder != null) {
                    sAppBinder = appContainer.binder;
                    sAppBinder.linkToDeath(() -> {
                        Log.i(TAG, "App process died; exiting");
                        System.exit(0);
                    }, 0);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Cannot link to app death; continuing", t);
            }
            Log.i(TAG, "Worker registered with app in "
                    + (SystemClock.uptimeMillis() - startedAt) + "ms; entering looper");

            Looper.loop();
            Log.i(TAG, "Root worker looper exited");
            core.release();
            System.exit(0);
        } catch (Throwable t) {
            Log.e(TAG, "Root worker failed", t);
            System.exit(4);
        }
    }

    /**
     * Lift hidden-API restrictions before touching ActivityThread / platform
     * hidden APIs. On some builds this is already unrestricted (root); failures
     * are logged and the worker keeps going.
     */
    private static void enableHiddenApiExemptions() {
        try {
            Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
            Method getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime");
            getRuntime.setAccessible(true);
            Object runtime = getRuntime.invoke(null);
            Method setExemptions = vmRuntimeClass.getDeclaredMethod(
                    "setHiddenApiExemptions", String[].class);
            setExemptions.setAccessible(true);
            setExemptions.invoke(runtime, (Object) new String[]{"L"});
            Log.i(TAG, "Hidden API exemptions installed");
        } catch (Throwable t) {
            Log.w(TAG, "Cannot set hidden API exemptions; continuing", t);
        }
    }

    /**
     * Turn a background thread into a binder pool thread so incoming
     * transactions to the worker binder are dispatched while the main thread is
     * parked in {@link Looper#loop()}. {@code Binder.joinThreadPool} is hidden;
     * call it reflectively after the hidden-API exemptions above.
     */
    private static void startBinderThreadPool() {
        Thread thread = new Thread(() -> {
            try {
                Class<?> binderClass = Class.forName("android.os.Binder");
                Method join = binderClass.getDeclaredMethod("joinThreadPool");
                join.setAccessible(true);
                join.invoke(null);
            } catch (Throwable t) {
                Log.w(TAG, "Binder.joinThreadPool failed", t);
            }
        }, "aiphone-root-binder");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Obtain a system Context through {@code ActivityThread.systemMain()}, which
     * gives a ContentResolver usable by a root app_process. Falls back through
     * reflection so the worker only links against public SDK types at compile
     * time where possible.
     */
    private static Context acquireSystemContext() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method systemMain = activityThreadClass.getDeclaredMethod("systemMain");
            systemMain.setAccessible(true);
            Object activityThread = systemMain.invoke(null);
            if (activityThread == null) {
                Log.e(TAG, "ActivityThread.systemMain() returned null");
                return null;
            }
            Method getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext");
            getSystemContext.setAccessible(true);
            Object context = getSystemContext.invoke(activityThread);
            if (context instanceof Context) {
                return (Context) context;
            }
            Log.e(TAG, "ActivityThread.getSystemContext() returned "
                    + (context == null ? "null" : context.getClass().getName()));
        } catch (Throwable t) {
            Log.e(TAG, "ActivityThread.systemMain() failed", t);
        }
        return null;
    }
}
