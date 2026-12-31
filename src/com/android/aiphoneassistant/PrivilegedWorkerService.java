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
import android.os.Process;
import android.util.Log;

/**
 * Shizuku UserService implementation (WP2 Step 2.2).
 *
 * <p>Shizuku does not start this through ActivityManager: its server launches
 * {@code app_process} as shell/root, loads this class from the app APK and
 * casts the instance to {@link android.os.IBinder}. Therefore the class extends
 * {@link PrivilegedWorkerBinder} (an {@code IPrivilegedWorker.Stub}) rather than
 * {@code android.app.Service}; declaring it as a {@code <service>} in the
 * manifest is not required or useful. It provides a public no-arg constructor
 * and, for Shizuku v13+, a public {@code (Context)} constructor.
 *
 * <p>The Context Shizuku supplies is a package Context created with
 * {@code createPackageContextAsUser}; many APIs that rely on a real app process
 * (ContentResolver, registerReceiver, accessibility connection) do not work in
 * this process, which is why {@link PrivilegedWorkerCore} guards every Context
 * use and why text input/UI trees prefer the app-process accessibility service
 * in {@link RemoteWorkerBackend}.
 *
 * <p>Shizuku sends its reserved {@code destroy()} transaction (code 16777115)
 * when the user service is removed/restarted; the process is not killed
 * automatically, so {@link #destroy()} exits explicitly.
 */
public class PrivilegedWorkerService extends PrivilegedWorkerBinder {
    private static final String TAG = "AIPhoneAssistant.WorkerService";

    /** Required by Shizuku for older servers / reflection fallback. */
    public PrivilegedWorkerService() {
        this(null);
    }

    /** Shizuku v13+ constructs the user service with a Context. */
    public PrivilegedWorkerService(Context context) {
        super(createCore(context));
        Log.i(TAG, "Shizuku user service created (uid=" + Process.myUid()
                + ", pid=" + Process.myPid() + ", context=" + (context != null) + ")");
    }

    private static PrivilegedWorkerCore createCore(Context context) {
        PrivilegedWorkerCore core = new PrivilegedWorkerCore(context);
        try {
            core.initialize();
        } catch (Throwable t) {
            // Display metrics / input handle may be unavailable in the
            // user-service sandbox; capture/input calls retry lazily.
            Log.w(TAG, "Worker core initialize failed; continuing", t);
        }
        return core;
    }

    @Override
    public void shutdown() {
        destroy();
    }

    @Override
    public void destroy() {
        Log.i(TAG, "Shizuku destroy transaction received; exiting");
        try {
            getCore().release();
        } catch (Throwable t) {
            Log.w(TAG, "Worker core release failed", t);
        }
        System.exit(0);
    }
}
