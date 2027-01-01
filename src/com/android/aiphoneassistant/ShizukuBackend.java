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

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import rikka.shizuku.Shizuku;

/**
 * Shizuku transport (WP2 Step 2.2).
 *
 * <p>Receives the Shizuku server binder through the manifest-declared
 * {@code rikka.shizuku.ShizukuProvider}, checks/requests the Shizuku
 * permission, and binds {@link PrivilegedWorkerService} as a Shizuku user
 * service ({@code app_process} running as shell or root uid). The returned
 * {@link IPrivilegedWorker} binder is used for capture/input/panel expansion;
 * accessibility text input and UI-tree dumps still run in the app process
 * (see {@link RemoteWorkerBackend}).
 *
 * <p>This backend works with the official Shizuku app, Sui, and compatible
 * forks (Shizuku Next / Android 17 builds) because it only uses the pinned
 * Shizuku 13.1.5 API + provider protocol.
 */
public final class ShizukuBackend extends RemoteWorkerBackend {
    private static final String TAG = "AIPhoneAssistant.Shizuku";

    /** Backend identifier reported by {@link #name()}. */
    public static final String NAME = "shizuku";

    /** Shizuku manager package (used to detect "installed, connecting"). */
    public static final String SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api";

    private static final int REQUEST_PERMISSION_CODE = 1001;
    private static final int WORKER_VERSION = 1;
    private static final long CONNECT_TIMEOUT_MS = 6000;
    private static final long REBIND_DELAY_MS = 1000;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final BackendEvents mEvents;
    private final ComponentName mComponent;
    private final Shizuku.UserServiceArgs mArgs;
    private final ServiceConnection mConnection;

    private boolean mListenersRegistered = false;
    private boolean mPermissionRequested = false;
    private boolean mBinding = false;
    private boolean mBindRequested = false;
    private boolean mBound = false;
    private boolean mReleased = false;
    private volatile String mStatus = "Shizuku (idle)";

    private final IBinder.DeathRecipient mDeathRecipient = () -> {
        Log.w(TAG, "Shizuku user-service binder died");
        clearWorker("Shizuku (user service died, rebinding)");
        if (!mReleased) {
            mMainHandler.postDelayed(this::rebindIfPossible, REBIND_DELAY_MS);
        }
    };

    private final Runnable mConnectTimeout = () -> {
        if (mReleased || mBound || mBinding || mPermissionRequested) {
            return;
        }
        try {
            if (Shizuku.pingBinder()) {
                // Binder arrived somehow; listeners/ensurePermission handle it.
                return;
            }
        } catch (Throwable ignored) {
            // fall through
        }
        Log.w(TAG, "Timed out waiting for the Shizuku binder");
        setStatus("Shizuku (not connected)");
        notifyUnavailable(false);
    };

    private final Shizuku.OnBinderReceivedListener mBinderReceivedListener = () -> {
        Log.i(TAG, "Shizuku binder received");
        mMainHandler.removeCallbacks(mConnectTimeout);
        ensurePermissionAndBind();
    };

    private final Shizuku.OnBinderDeadListener mBinderDeadListener = () -> {
        Log.w(TAG, "Shizuku server binder died");
        clearWorker("Shizuku (server stopped)");
        mBindRequested = false;
    };

    private final Shizuku.OnRequestPermissionResultListener mPermissionListener =
            (requestCode, grantResult) -> {
                if (requestCode != REQUEST_PERMISSION_CODE) {
                    return;
                }
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    Log.i(TAG, "Shizuku permission granted");
                    mPermissionRequested = false;
                    bindUserService();
                } else {
                    Log.w(TAG, "Shizuku permission denied");
                    setStatus("Shizuku (permission denied)");
                    notifyUnavailable(true);
                }
            };

    ShizukuBackend(Context context, BackendEvents events) {
        super(context);
        mEvents = events;
        mComponent = new ComponentName(context, PrivilegedWorkerService.class);
        mArgs = new Shizuku.UserServiceArgs(mComponent)
                .daemon(true)
                // Shizuku.UserServiceArgs.forAdd() requires a non-null process
                // name suffix; the user-service process is <pkg>:worker.
                .processNameSuffix("worker")
                .tag("aiphone_worker")
                .version(WORKER_VERSION);
        mConnection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                if (mReleased) {
                    return;
                }
                if (service == null) {
                    Log.w(TAG, "Shizuku user service connected with null binder");
                    return;
                }
                try {
                    service.linkToDeath(mDeathRecipient, 0);
                } catch (RemoteException e) {
                    Log.w(TAG, "Cannot link to user-service binder death", e);
                }
                mWorker = IPrivilegedWorker.Stub.asInterface(service);
                // The user service is a daemon that may have kept the abort
                // flag from the previous task's teardown; reset it on connect.
                syncAbortState(mWorker);
                mBinding = false;
                mBound = true;
                mMainHandler.removeCallbacks(mConnectTimeout);
                setStatus("Shizuku (ready)");
                Log.i(TAG, "Shizuku user service connected");
                notifyStatus();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                if (mReleased) {
                    return;
                }
                Log.w(TAG, "Shizuku user service disconnected: " + name);
                mBound = false;
                mBinding = false;
                clearWorker("Shizuku (disconnected, rebinding)");
                if (!mReleased) {
                    mMainHandler.postDelayed(ShizukuBackend.this::rebindIfPossible, REBIND_DELAY_MS);
                }
            }

            @Override
            public void onBindingDied(ComponentName name) {
                if (mReleased) {
                    return;
                }
                Log.w(TAG, "Shizuku user-service binding died: " + name);
                mBound = false;
                mBinding = false;
                clearWorker("Shizuku (binding died, rebinding)");
                if (!mReleased) {
                    mMainHandler.postDelayed(ShizukuBackend.this::rebindIfPossible, REBIND_DELAY_MS);
                }
            }
        };
    }

    /**
     * Whether Shizuku is worth trying: either its binder is already available
     * (Shizuku server or Sui) or the Shizuku manager app is installed, in which
     * case the binder may arrive shortly after the process starts.
     */
    public static boolean isShizukuCandidate(Context context) {
        try {
            if (Shizuku.pingBinder()) {
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku.pingBinder failed", t);
        }
        if (context != null) {
            try {
                context.getPackageManager().getPackageInfo(SHIZUKU_MANAGER_PACKAGE, 0);
                return true;
            } catch (Throwable ignored) {
                // Not installed / not visible.
            }
        }
        return false;
    }

    @Override
    public void initialize() {
        Log.i(TAG, "Initializing Shizuku backend");
        mReleased = false;
        mMainHandler.post(() -> {
            if (mReleased) {
                return;
            }
            registerListeners();
            if (Shizuku.pingBinder()) {
                ensurePermissionAndBind();
            } else {
                setStatus("Shizuku (waiting for binder)");
                mMainHandler.removeCallbacks(mConnectTimeout);
                mMainHandler.postDelayed(mConnectTimeout, CONNECT_TIMEOUT_MS);
            }
        });
    }

    @Override
    public boolean isReady() {
        return !mReleased && mBound && currentWorker() != null;
    }

    @Override
    public String name() {
        return NAME;
    }

    /** Current human-readable state for Settings / logs. */
    public String getStatus() {
        return mStatus;
    }

    /** Re-open the Shizuku permission prompt (Settings "Authorize" button). */
    public void requestPermissionAgain() {
        mMainHandler.post(() -> {
            if (mReleased) {
                return;
            }
            registerListeners();
            mPermissionRequested = false;
            ensurePermissionAndBind();
        });
    }

    @Override
    public void release() {
        Log.i(TAG, "Releasing Shizuku backend");
        mReleased = true;
        mMainHandler.removeCallbacksAndMessages(null);
        unregisterListeners();
        synchronized (this) {
            if (mWorker != null) {
                IBinder binder = mWorker.asBinder();
                mWorker = null;
                try {
                    binder.unlinkToDeath(mDeathRecipient, 0);
                } catch (Throwable ignored) {
                    // Best effort.
                }
            }
            mBound = false;
            mBinding = false;
        }
        if (mBindRequested) {
            try {
                Shizuku.unbindUserService(mArgs, mConnection, false);
            } catch (Throwable t) {
                Log.w(TAG, "unbindUserService failed", t);
            }
        }
        mBindRequested = false;
        mPermissionRequested = false;
        setStatus("Shizuku (released)");
    }

    // ------------------------------------------------------------------
    // Internal handshake
    // ------------------------------------------------------------------

    private void registerListeners() {
        if (mListenersRegistered) {
            return;
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(mBinderReceivedListener);
            Shizuku.addBinderDeadListener(mBinderDeadListener);
            Shizuku.addRequestPermissionResultListener(mPermissionListener);
            mListenersRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "Cannot register Shizuku listeners", t);
        }
    }

    private void unregisterListeners() {
        if (!mListenersRegistered) {
            return;
        }
        try {
            Shizuku.removeBinderReceivedListener(mBinderReceivedListener);
        } catch (Throwable ignored) {
            // Best effort.
        }
        try {
            Shizuku.removeBinderDeadListener(mBinderDeadListener);
        } catch (Throwable ignored) {
            // Best effort.
        }
        try {
            Shizuku.removeRequestPermissionResultListener(mPermissionListener);
        } catch (Throwable ignored) {
            // Best effort.
        }
        mListenersRegistered = false;
    }

    /** Must run on the main thread. */
    private void ensurePermissionAndBind() {
        if (mReleased) {
            return;
        }
        if (mBound && currentWorker() != null) {
            setStatus("Shizuku (ready)");
            return;
        }
        try {
            if (!Shizuku.pingBinder()) {
                setStatus("Shizuku (waiting for binder)");
                return;
            }
            int permission = Shizuku.checkSelfPermission();
            if (permission != PackageManager.PERMISSION_GRANTED) {
                if (!mPermissionRequested) {
                    mPermissionRequested = true;
                    setStatus("Shizuku (permission required)");
                    Log.i(TAG, "Requesting Shizuku permission");
                    try {
                        Shizuku.requestPermission(REQUEST_PERMISSION_CODE);
                    } catch (Throwable t) {
                        Log.w(TAG, "requestPermission failed", t);
                        setStatus("Shizuku (permission request failed)");
                        notifyUnavailable(false);
                    }
                } else {
                    setStatus("Shizuku (permission required)");
                }
                return;
            }
            bindUserService();
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku permission/bind check failed", t);
            setStatus("Shizuku (error: " + t.getMessage() + ")");
            notifyUnavailable(false);
        }
    }

    /** Must run on the main thread. */
    private void bindUserService() {
        if (mReleased || mBinding || mBound) {
            return;
        }
        try {
            mBinding = true;
            mBindRequested = true;
            setStatus("Shizuku (binding user service)");
            Shizuku.bindUserService(mArgs, mConnection);
        } catch (Throwable t) {
            Log.w(TAG, "bindUserService failed", t);
            mBinding = false;
            setStatus("Shizuku (bind failed)");
            notifyUnavailable(false);
        }
    }

    private void rebindIfPossible() {
        if (mReleased || mBound || mBinding) {
            return;
        }
        try {
            if (Shizuku.pingBinder()) {
                ensurePermissionAndBind();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku rebind failed", t);
        }
    }

    private void clearWorker(String status) {
        synchronized (this) {
            mWorker = null;
            mBound = false;
            mBinding = false;
        }
        setStatus(status);
        notifyStatus();
    }

    private void setStatus(String status) {
        mStatus = status;
        Log.i(TAG, "Shizuku status: " + status);
        notifyStatus();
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

    private void notifyUnavailable(boolean permissionDenied) {
        if (mEvents != null) {
            try {
                mEvents.onShizukuUnavailable(permissionDenied);
            } catch (Throwable t) {
                Log.w(TAG, "Backend unavailable listener failed", t);
            }
        }
    }
}
