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
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Root transport (WP2 Step 2.2).
 *
 * <p>Launches {@link RootWorkerMain} through {@code su} as a disposable
 * {@code app_process}, waits for it to register its {@link IPrivilegedWorker}
 * binder with {@link PrivilegedBridgeProvider} (validated by a per-launch
 * token), and keeps the process handle so it can be shut down cleanly. Works
 * on userdebug LineageOS with the built-in {@code su} and on rooted production
 * devices with Magisk / KernelSU (subject to the su manager's prompt/policy).
 */
public final class RootBackend extends RemoteWorkerBackend {
    private static final String TAG = "AIPhoneAssistant.Root";

    /** Backend identifier reported by {@link #name()}. */
    public static final String NAME = "root";

    private static final long CONNECT_TIMEOUT_MS = 15000;
    private static final String WORKER_PROCESS_NAME = "aiphone_worker";

    private static final String[] SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/vendor/bin/su",
            "/product/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su",
    };

    private final BackendEvents mEvents;
    private final Object mStateLock = new Object();
    /** App-owned binder handed to the worker so it exits when the app dies. */
    private final Binder mAppBinder = new Binder();

    private Process mProcess;
    private String mPendingToken;
    private boolean mReleased;
    private boolean mProcessExited;
    private int mProcessExitCode = -1;
    private volatile String mStatus = "Root (idle)";

    private final IBinder.DeathRecipient mDeathRecipient = () -> {
        Log.w(TAG, "Root worker binder died");
        boolean notify;
        synchronized (mStateLock) {
            mWorker = null;
            mStatus = "Root (worker died)";
            notify = !mReleased;
            mStateLock.notifyAll();
        }
        notifyStatus();
        if (notify) {
            notifyUnavailable("worker binder died");
        }
    };

    RootBackend(Context context, BackendEvents events) {
        super(context);
        mEvents = events;
    }

    // ------------------------------------------------------------------
    // Detection
    // ------------------------------------------------------------------

    /**
     * Locate an executable {@code su} without invoking it: invoking {@code su}
     * would pop the root manager's prompt just to detect availability. The
     * prompt only appears when {@link #initialize()} actually launches the
     * worker for a task.
     */
    static String findSuBinary() {
        if (android.os.Process.myUid() == 0) {
            return null; // already root; launch app_process directly
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (String path : SU_PATHS) {
            candidates.add(path);
        }
        String envPath = System.getenv("PATH");
        if (envPath != null) {
            for (String dir : envPath.split(":")) {
                if (!dir.isEmpty()) {
                    candidates.add(dir + "/su");
                }
            }
        }
        for (String candidate : candidates) {
            try {
                File file = new File(candidate);
                if (file.isFile() && file.canExecute()) {
                    return candidate;
                }
            } catch (Throwable ignored) {
                // Keep looking.
            }
        }
        return null;
    }

    /** True when root is plausible: app is already uid 0 or an su binary exists. */
    public static boolean isRootAvailable() {
        return android.os.Process.myUid() == 0 || findSuBinary() != null;
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    public void initialize() {
        Log.i(TAG, "Initializing root backend");
        boolean needLaunch;
        synchronized (mStateLock) {
            mReleased = false;
            if (currentWorker() != null) {
                mStatus = "Root (ready)";
                needLaunch = false;
            } else if (mProcess != null && mProcess.isAlive()) {
                // A previous attempt is still waiting for the su prompt or a
                // late registration; wait for it instead of launching twice.
                needLaunch = false;
            } else {
                needLaunch = true;
            }
        }
        if (needLaunch) {
            if (!launchWorker()) {
                notifyStatus();
                notifyUnavailable("root worker launch failed");
                return;
            }
        }

        long deadline = SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS;
        boolean failed = false;
        String failureReason = null;
        synchronized (mStateLock) {
            while (!mReleased && mWorker == null && !mProcessExited) {
                long remaining = deadline - SystemClock.uptimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    mStateLock.wait(Math.min(remaining, 250));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (mWorker != null) {
                mStatus = "Root (ready)";
            } else if (mProcessExited) {
                mStatus = "Root (worker exited: " + mProcessExitCode + ")";
                failed = true;
                failureReason = "worker exited with code " + mProcessExitCode;
            } else {
                // Process is still alive (e.g. the su prompt is waiting for the
                // user). Keep the pending token so a late registration is
                // still accepted; the capture loop retries until ready.
                mStatus = "Root (waiting for su / worker)";
            }
        }
        notifyStatus();
        if (failed) {
            notifyUnavailable(failureReason);
        }
    }

    private boolean launchWorker() {
        String su = null;
        if (android.os.Process.myUid() != 0) {
            su = findSuBinary();
            if (su == null) {
                synchronized (mStateLock) {
                    mStatus = "Root (su not found)";
                }
                return false;
            }
        }
        String token = newToken();
        String codePath = mContext.getPackageCodePath();
        String packageName = mContext.getPackageName();
        String appProcess = new File("/system/bin/app_process").exists()
                ? "/system/bin/app_process" : "/system/bin/app_process64";
        String workerClass = RootWorkerMain.class.getName();

        Process process;
        synchronized (mStateLock) {
            mPendingToken = token;
            mProcessExited = false;
            mProcessExitCode = -1;
            mWorker = null;
            try {
                ProcessBuilder builder;
                if (android.os.Process.myUid() == 0) {
                    builder = new ProcessBuilder(appProcess, "/system/bin",
                            "--nice-name=" + WORKER_PROCESS_NAME, workerClass,
                            packageName, token);
                    builder.environment().put("CLASSPATH", codePath);
                } else {
                    String command = "CLASSPATH=" + shellQuote(codePath) + " "
                            + appProcess + " /system/bin --nice-name=" + WORKER_PROCESS_NAME
                            + " " + workerClass + " " + shellQuote(packageName)
                            + " " + shellQuote(token);
                    Log.i(TAG, "Launching root worker via " + su);
                    builder = new ProcessBuilder(su, "-c", command);
                }
                builder.redirectErrorStream(true);
                process = builder.start();
                mProcess = process;
                mStatus = "Root (launching worker)";
            } catch (Throwable t) {
                Log.e(TAG, "Failed to launch root worker", t);
                mPendingToken = null;
                mStatus = "Root (launch failed: " + t.getMessage() + ")";
                mProcess = null;
                return false;
            }
        }
        Thread drain = new Thread(() -> drainProcess(process), "aiphone-root-drain");
        drain.setDaemon(true);
        drain.start();
        notifyStatus();
        return true;
    }

    /** Read worker output until exit, then update state and notify. */
    private void drainProcess(Process process) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Log.i(TAG, "[root-worker] " + line);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Root worker output reader failed", t);
        }
        int exitCode = -1;
        try {
            exitCode = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Log.w(TAG, "Root worker process exited with code " + exitCode);
        boolean notify;
        synchronized (mStateLock) {
            mProcessExited = true;
            mProcessExitCode = exitCode;
            mPendingToken = null;
            if (mWorker != null) {
                mWorker = null;
            }
            mStatus = "Root (worker exited: " + exitCode + ")";
            notify = !mReleased;
            mStateLock.notifyAll();
        }
        notifyStatus();
        if (notify) {
            notifyUnavailable("worker exited with code " + exitCode);
        }
    }

    /**
     * Called by {@link PrivilegedBridgeProvider} on a binder thread when the
     * root worker registers. Accepts only a registration carrying the token of
     * the worker this backend launched.
     */
    boolean deliverWorker(IBinder binder, int uid, int pid, String token) {
        if (binder == null || !binder.pingBinder()) {
            Log.w(TAG, "Rejecting dead/empty root worker binder");
            return false;
        }
        synchronized (mStateLock) {
            if (mReleased) {
                Log.w(TAG, "Rejecting root worker: backend released");
                return false;
            }
            if (mPendingToken == null || token == null || !mPendingToken.equals(token)) {
                Log.w(TAG, "Rejecting root worker: token mismatch");
                return false;
            }
            if (mWorker != null) {
                Log.w(TAG, "Rejecting root worker: a worker is already registered");
                return false;
            }
            IPrivilegedWorker worker = IPrivilegedWorker.Stub.asInterface(binder);
            if (worker == null) {
                Log.w(TAG, "Rejecting root worker: binder is not an IPrivilegedWorker");
                return false;
            }
            try {
                binder.linkToDeath(mDeathRecipient, 0);
            } catch (RemoteException e) {
                Log.w(TAG, "Rejecting root worker: binder already dead", e);
                return false;
            }
            mWorker = worker;
            syncAbortState(worker);
            mPendingToken = null;
            mStatus = "Root (ready, uid=" + uid + ", pid=" + pid + ")";
            mStateLock.notifyAll();
            Log.i(TAG, "Root worker registered: uid=" + uid + " pid=" + pid);
        }
        notifyStatus();
        return true;
    }

    /** App-side binder handed to the root worker for app-death detection. */
    IBinder getAppBinder() {
        return mAppBinder;
    }

    @Override
    public boolean isReady() {
        Process process;
        synchronized (mStateLock) {
            process = mProcess;
        }
        return currentWorker() != null && process != null && process.isAlive();
    }

    @Override
    public String name() {
        return NAME;
    }

    /** Current human-readable state for Settings / logs. */
    public String getStatus() {
        return mStatus;
    }

    @Override
    public void release() {
        Log.i(TAG, "Releasing root backend");
        IPrivilegedWorker worker;
        Process process;
        synchronized (mStateLock) {
            if (mReleased) {
                return;
            }
            mReleased = true;
            mPendingToken = null;
            worker = mWorker;
            mWorker = null;
            process = mProcess;
            mProcess = null;
            mStateLock.notifyAll();
        }
        if (worker != null) {
            try {
                worker.shutdown();
            } catch (Throwable t) {
                Log.w(TAG, "Worker shutdown request failed", t);
            }
        }
        if (process != null) {
            try {
                process.destroy();
            } catch (Throwable t) {
                Log.w(TAG, "Process destroy failed", t);
            }
        }
        synchronized (mStateLock) {
            mStatus = "Root (released)";
        }
        notifyStatus();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String newToken() {
        byte[] bytes = new byte[16];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private static String shellQuote(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private void notifyStatus() {
        if (mEvents != null) {
            try {
                mEvents.onBackendStatusChanged();
            } catch (Throwable t) {
                Log.w(TAG, "Backend status listener failed", t);
            }
        }
    }

    private void notifyUnavailable(String reason) {
        if (mEvents != null) {
            try {
                mEvents.onRootUnavailable(reason);
            } catch (Throwable t) {
                Log.w(TAG, "Backend unavailable listener failed", t);
            }
        }
    }
}
