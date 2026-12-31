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

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the active {@link PrivilegedBackend} and selects it for the running
 * build (WP2 Step 2.2).
 *
 * <p>Selection order (auto mode): System (in-process privileges) → Shizuku
 * (binder/manager present) → Root (su available) → Unavailable. The pure
 * policy lives in {@link PrivilegedBackendSelector} so it is unit-testable on
 * a plain JVM; this class supplies the detection inputs and manages the
 * backends' lifecycle.
 *
 * <p>{@link #create(Context)} returns a stable delegating backend, so
 * {@code AIPhoneAssistantService} keeps one reference while the manager can
 * fall back from Shizuku to Root (permission denied / Shizuku not running) and
 * surface status to Settings. Settings can force a mode via
 * {@link #setMode(Context, String)} and re-detect via {@link #refresh()}.
 *
 * <p>The root worker's registration arrives through
 * {@link PrivilegedBridgeProvider}; it is accepted only while a
 * {@link RootBackend} launched by this manager is waiting and only with the
 * matching per-launch token.
 */
public final class PrivilegedBackendManager {
    private static final String TAG = "AIPhoneAssistant.Backends";

    /** Shared-preferences key holding the selected mode (auto/system/shizuku/root). */
    public static final String KEY_BACKEND_MODE = "privileged_backend_mode";

    public static final String MODE_AUTO = PrivilegedBackendSelector.MODE_AUTO;
    public static final String MODE_SYSTEM = PrivilegedBackendSelector.MODE_SYSTEM;
    public static final String MODE_SHIZUKU = PrivilegedBackendSelector.MODE_SHIZUKU;
    public static final String MODE_ROOT = PrivilegedBackendSelector.MODE_ROOT;

    private static PrivilegedBackendManager sInstance;

    private final Context mAppContext;
    private final Object mStateLock = new Object();
    private final DelegatingBackend mDelegating = new DelegatingBackend();
    private final List<Runnable> mStatusListeners = new ArrayList<>();

    private PrivilegedBackend mActive;
    private PrivilegedBackendSelector.Kind mKind = PrivilegedBackendSelector.Kind.UNAVAILABLE;
    private ShizukuBackend mShizukuBackend;
    private RootBackend mRootBackend;
    private String mStatus = "Unavailable";

    private final BackendEvents mEvents = new BackendEvents() {
        @Override
        public void onBackendStatusChanged() {
            PrivilegedBackendManager.this.onBackendStatusChanged();
        }

        @Override
        public void onShizukuUnavailable(boolean permissionDenied) {
            PrivilegedBackendManager.this.onShizukuUnavailable(permissionDenied);
        }

        @Override
        public void onRootUnavailable(String reason) {
            PrivilegedBackendManager.this.onRootUnavailable(reason);
        }
    };

    private PrivilegedBackendManager(Context context) {
        Context app = context.getApplicationContext();
        mAppContext = app != null ? app : context;
    }

    /** Process-wide manager instance (one backend stack per app process). */
    public static PrivilegedBackendManager get(Context context) {
        synchronized (PrivilegedBackendManager.class) {
            if (sInstance == null) {
                if (context == null) {
                    throw new IllegalArgumentException("context must not be null");
                }
                sInstance = new PrivilegedBackendManager(context);
            }
            return sInstance;
        }
    }

    /**
     * Return the stable backend facade used by {@code AIPhoneAssistantService}.
     * Kept as a static factory so the Step 2.1 call site does not change.
     */
    public static PrivilegedBackend create(Context context) {
        return get(context).getBackend();
    }

    // ------------------------------------------------------------------
    // Public status / mode API (logs + Settings)
    // ------------------------------------------------------------------

    /** Current backend facade; lazily selects a backend if none is active. */
    public PrivilegedBackend getBackend() {
        synchronized (mStateLock) {
            ensureActiveLocked();
        }
        return mDelegating;
    }

    /** Selected backend kind (never null). */
    public PrivilegedBackendSelector.Kind getKind() {
        synchronized (mStateLock) {
            ensureActiveLocked();
            return mKind;
        }
    }

    /** Display name: System / Shizuku / Root / Unavailable. */
    public String getDisplayName() {
        return PrivilegedBackendSelector.displayName(getKind());
    }

    /** Human-readable backend state, e.g. {@code "Shizuku (ready)"}. */
    public String getStatus() {
        synchronized (mStateLock) {
            ensureActiveLocked();
            return mStatus;
        }
    }

    /** Persisted mode: auto / system / shizuku / root. */
    public static String getMode(Context context) {
        try {
            String raw = LLMClientService.getPrefs(context).getString(KEY_BACKEND_MODE, MODE_AUTO);
            return PrivilegedBackendSelector.normalizeMode(raw);
        } catch (Throwable t) {
            return MODE_AUTO;
        }
    }

    /** Persist a mode; call {@link #refresh()} to apply it. */
    public static void setMode(Context context, String mode) {
        LLMClientService.getPrefs(context).edit()
                .putString(KEY_BACKEND_MODE, PrivilegedBackendSelector.normalizeMode(mode))
                .apply();
    }

    /** Register a status listener (invoked on an arbitrary thread). */
    public void addStatusListener(Runnable listener) {
        if (listener == null) {
            return;
        }
        synchronized (mStatusListeners) {
            if (!mStatusListeners.contains(listener)) {
                mStatusListeners.add(listener);
            }
        }
    }

    public void removeStatusListener(Runnable listener) {
        if (listener == null) {
            return;
        }
        synchronized (mStatusListeners) {
            mStatusListeners.remove(listener);
        }
    }

    /**
     * Re-detect and re-create the backend according to the persisted mode.
     * Intended for Settings while no task is running; the old backend is
     * released and the new one initialized (Root/Shizuku asynchronously).
     */
    public void refresh() {
        PrivilegedBackend oldActive;
        ShizukuBackend oldShizuku;
        RootBackend oldRoot;
        synchronized (mStateLock) {
            oldActive = mActive;
            oldShizuku = mShizukuBackend;
            oldRoot = mRootBackend;
            mActive = null;
            mShizukuBackend = null;
            mRootBackend = null;
            mKind = PrivilegedBackendSelector.Kind.UNAVAILABLE;
            mStatus = "Unavailable";
        }
        releaseBackend(oldActive, oldShizuku, oldRoot);

        PrivilegedBackend newActive;
        PrivilegedBackendSelector.Kind kind;
        synchronized (mStateLock) {
            selectAndCreateLocked();
            newActive = mActive;
            kind = mKind;
        }
        notifyStatusListeners();
        if (newActive == null) {
            return;
        }
        if (kind == PrivilegedBackendSelector.Kind.ROOT && newActive instanceof RootBackend) {
            final RootBackend root = (RootBackend) newActive;
            Thread init = new Thread(root::initialize, "aiphone-root-init");
            init.setDaemon(true);
            init.start();
        } else {
            newActive.initialize();
        }
    }

    /** Re-open the Shizuku permission prompt on the active Shizuku backend. */
    public boolean requestShizukuPermission() {
        ShizukuBackend shizuku;
        synchronized (mStateLock) {
            ensureActiveLocked();
            shizuku = mShizukuBackend;
        }
        if (shizuku != null) {
            shizuku.requestPermissionAgain();
            return true;
        }
        return false;
    }

    /** Release the active backend (called from the service's onDestroy). */
    void releaseActive() {
        PrivilegedBackend oldActive;
        ShizukuBackend oldShizuku;
        RootBackend oldRoot;
        synchronized (mStateLock) {
            oldActive = mActive;
            oldShizuku = mShizukuBackend;
            oldRoot = mRootBackend;
            mActive = null;
            mShizukuBackend = null;
            mRootBackend = null;
            mKind = PrivilegedBackendSelector.Kind.UNAVAILABLE;
            mStatus = "Unavailable";
        }
        releaseBackend(oldActive, oldShizuku, oldRoot);
        notifyStatusListeners();
    }

    // ------------------------------------------------------------------
    // Root bridge handshake (called from PrivilegedBridgeProvider)
    // ------------------------------------------------------------------

    /**
     * Deliver a root worker binder from {@link PrivilegedBridgeProvider}.
     * Static because the provider runs in the app process while the manager
     * singleton may not have been created yet; a manager is only consulted if
     * it already exists and currently owns a RootBackend.
     */
    static boolean handleRootWorkerRegistration(Context context, IBinder binder,
            int uid, int pid, String token) {
        PrivilegedBackendManager manager = sInstance;
        if (manager == null) {
            Log.w(TAG, "Rejecting root worker: backend manager not initialized");
            return false;
        }
        RootBackend root;
        synchronized (manager.mStateLock) {
            if (manager.mKind != PrivilegedBackendSelector.Kind.ROOT
                    || manager.mRootBackend == null) {
                Log.w(TAG, "Rejecting root worker: root backend is not active (kind="
                        + manager.mKind + ")");
                return false;
            }
            root = manager.mRootBackend;
        }
        boolean accepted = root.deliverWorker(binder, uid, pid, token);
        if (accepted) {
            manager.notifyStatusListeners();
        }
        return accepted;
    }

    /** App-owned binder handed to the root worker for app-death detection. */
    static IBinder getRootAppBinder() {
        PrivilegedBackendManager manager = sInstance;
        if (manager == null) {
            return null;
        }
        RootBackend root;
        synchronized (manager.mStateLock) {
            root = manager.mRootBackend;
        }
        return root != null ? root.getAppBinder() : null;
    }

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    private void ensureActiveLocked() {
        if (mActive == null) {
            selectAndCreateLocked();
        }
    }

    private void selectAndCreateLocked() {
        String mode = getMode(mAppContext);
        boolean systemPrivileged = hasSystemPrivileges(mAppContext);
        boolean shizukuCandidate = ShizukuBackend.isShizukuCandidate(mAppContext);
        boolean rootCandidate = RootBackend.isRootAvailable();
        PrivilegedBackendSelector.Kind kind = PrivilegedBackendSelector.select(
                mode, systemPrivileged, shizukuCandidate, rootCandidate);
        mKind = kind;
        switch (kind) {
            case SYSTEM:
                mActive = new LocalPrivilegedBackend(mAppContext);
                mStatus = "System (in-process)";
                break;
            case SHIZUKU:
                mShizukuBackend = new ShizukuBackend(mAppContext, mEvents);
                mActive = mShizukuBackend;
                mStatus = mShizukuBackend.getStatus();
                break;
            case ROOT:
                mRootBackend = new RootBackend(mAppContext, mEvents);
                mActive = mRootBackend;
                mStatus = mRootBackend.getStatus();
                break;
            case UNAVAILABLE:
            default:
                mActive = new UnavailablePrivilegedBackend();
                mStatus = unavailableStatus(mode, systemPrivileged, shizukuCandidate, rootCandidate);
                break;
        }
        Log.i(TAG, "Selected backend: " + kind + " (mode=" + mode + ", status=" + mStatus + ")");
    }

    private static String unavailableStatus(String mode, boolean systemPrivileged,
            boolean shizukuCandidate, boolean rootCandidate) {
        String normalized = PrivilegedBackendSelector.normalizeMode(mode);
        if (MODE_SYSTEM.equals(normalized)) {
            return "Unavailable (mode=system, but app has no system privileges)";
        }
        if (MODE_SHIZUKU.equals(normalized)) {
            return "Unavailable (mode=shizuku, but Shizuku is not installed/connected)";
        }
        if (MODE_ROOT.equals(normalized)) {
            return "Unavailable (mode=root, but su was not found)";
        }
        if (!rootCandidate && !shizukuCandidate && !systemPrivileged) {
            return "Unavailable (no system privileges, no Shizuku, no root)";
        }
        return "Unavailable";
    }

    /** System mode: uid 1000 or both privileged permissions granted. */
    static boolean hasSystemPrivileges(Context context) {
        try {
            if (Process.myUid() == Process.SYSTEM_UID) {
                return true;
            }
        } catch (Throwable ignored) {
            // Fall through to permission checks.
        }
        try {
            return context.checkSelfPermission(Manifest.permission.READ_FRAME_BUFFER)
                    == PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(Manifest.permission.INJECT_EVENTS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            Log.w(TAG, "System privilege check failed", t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Backend events
    // ------------------------------------------------------------------

    private void onBackendStatusChanged() {
        synchronized (mStateLock) {
            if (mKind == PrivilegedBackendSelector.Kind.SHIZUKU && mShizukuBackend != null) {
                mStatus = mShizukuBackend.getStatus();
            } else if (mKind == PrivilegedBackendSelector.Kind.ROOT && mRootBackend != null) {
                mStatus = mRootBackend.getStatus();
            }
        }
        notifyStatusListeners();
    }

    private void onShizukuUnavailable(boolean permissionDenied) {
        ShizukuBackend oldShizuku = null;
        RootBackend newRoot = null;
        boolean swapped = false;
        synchronized (mStateLock) {
            if (mKind != PrivilegedBackendSelector.Kind.SHIZUKU || mShizukuBackend == null) {
                return;
            }
            String mode = getMode(mAppContext);
            PrivilegedBackendSelector.Kind fallback = PrivilegedBackendSelector
                    .fallbackFromShizuku(mode, RootBackend.isRootAvailable());
            if (fallback == PrivilegedBackendSelector.Kind.ROOT) {
                oldShizuku = mShizukuBackend;
                mShizukuBackend = null;
                newRoot = new RootBackend(mAppContext, mEvents);
                mRootBackend = newRoot;
                mActive = newRoot;
                mKind = PrivilegedBackendSelector.Kind.ROOT;
                mStatus = "Root (fallback from Shizuku"
                        + (permissionDenied ? ": permission denied" : ": not connected") + ")";
                swapped = true;
                Log.i(TAG, "Shizuku unavailable; falling back to Root"
                        + (permissionDenied ? " (permission denied)" : ""));
            } else {
                mStatus = mShizukuBackend.getStatus();
            }
        }
        notifyStatusListeners();
        if (swapped) {
            final ShizukuBackend toRelease = oldShizuku;
            final RootBackend root = newRoot;
            Thread thread = new Thread(() -> {
                if (toRelease != null) {
                    try {
                        toRelease.release();
                    } catch (Throwable t) {
                        Log.w(TAG, "Releasing Shizuku backend after fallback failed", t);
                    }
                }
                if (root != null) {
                    root.initialize();
                }
            }, "aiphone-root-fallback");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void onRootUnavailable(String reason) {
        synchronized (mStateLock) {
            if (mKind == PrivilegedBackendSelector.Kind.ROOT && mRootBackend != null) {
                mStatus = mRootBackend.getStatus();
                if (reason != null && !reason.isEmpty()) {
                    Log.w(TAG, "Root backend unavailable: " + reason);
                }
            }
        }
        notifyStatusListeners();
    }

    private void releaseBackend(PrivilegedBackend active, ShizukuBackend shizuku, RootBackend root) {
        try {
            if (shizuku != null) {
                shizuku.release();
            } else if (root != null) {
                root.release();
            } else if (active != null && !(active instanceof UnavailablePrivilegedBackend)) {
                active.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Backend release failed", t);
        }
    }

    private void notifyStatusListeners() {
        List<Runnable> copy;
        synchronized (mStatusListeners) {
            if (mStatusListeners.isEmpty()) {
                return;
            }
            copy = new ArrayList<>(mStatusListeners);
        }
        for (Runnable listener : copy) {
            try {
                listener.run();
            } catch (Throwable t) {
                Log.w(TAG, "Status listener failed", t);
            }
        }
    }

    // ------------------------------------------------------------------
    // Stable delegating facade
    // ------------------------------------------------------------------

    /**
     * Stable {@link PrivilegedBackend} handed to the service. Always forwards
     * to the manager's current backend, so an auto-fallback from Shizuku to
     * Root becomes visible to the service without re-creating it.
     */
    private final class DelegatingBackend implements PrivilegedBackend {
        private PrivilegedBackend active() {
            synchronized (mStateLock) {
                ensureActiveLocked();
                return mActive;
            }
        }

        @Override
        public void initialize() {
            PrivilegedBackend backend = active();
            if (backend != null) {
                backend.initialize();
            }
        }

        @Override
        public boolean isReady() {
            PrivilegedBackend backend = active();
            return backend != null && backend.isReady();
        }

        @Override
        public String name() {
            PrivilegedBackend backend = active();
            return backend != null ? backend.name() : UnavailablePrivilegedBackend.NAME;
        }

        @Override
        public Bitmap captureFrame(int displayId) {
            PrivilegedBackend backend = active();
            return backend != null ? backend.captureFrame(displayId) : null;
        }

        @Override
        public int getDisplayWidth(int displayId) {
            PrivilegedBackend backend = active();
            return backend != null ? backend.getDisplayWidth(displayId) : 0;
        }

        @Override
        public int getDisplayHeight(int displayId) {
            PrivilegedBackend backend = active();
            return backend != null ? backend.getDisplayHeight(displayId) : 0;
        }

        @Override
        public boolean executeAction(InputInjectionService.InputAction action) {
            PrivilegedBackend backend = active();
            return backend != null && backend.executeAction(action);
        }

        @Override
        public void setAborted(boolean aborted) {
            PrivilegedBackend backend = active();
            if (backend != null) {
                backend.setAborted(aborted);
            }
        }

        @Override
        public boolean isAborted() {
            PrivilegedBackend backend = active();
            return backend != null && backend.isAborted();
        }

        @Override
        public String dumpUiTree(int displayId) {
            PrivilegedBackend backend = active();
            return backend != null ? backend.dumpUiTree(displayId) : "{}";
        }

        @Override
        public void release() {
            releaseActive();
        }
    }
}
