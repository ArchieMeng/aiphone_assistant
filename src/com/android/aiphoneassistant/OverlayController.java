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
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;

/**
 * Controls the user-facing overlay windows.
 *
 * 1. The full-screen effect overlay ({@link OverlayView}) for the
 *    thinking/acting signals. It uses TYPE_APPLICATION_OVERLAY (requires
 *    SYSTEM_ALERT_WINDOW, held by the preinstalled app and grantable by the
 *    user in standalone builds) and is non-touchable so injected input events
 *    pass through it to the app underneath.
 *
 * 2. The interrupt bar ({@link InterruptBarView}): a semi-transparent pill
 *    shown while a task executes. In System mode it prefers
 *    TYPE_STATUS_BAR_ADDITIONAL (layer above the status bar, requires
 *    INTERNAL_SYSTEM_WINDOW held via the platform signature). When that
 *    permission/window type is unavailable it degrades automatically to
 *    TYPE_APPLICATION_OVERLAY placed just below the status bar. Unlike the
 *    effect overlay it IS touchable; while the assistant injects input the
 *    service temporarily flips it to FLAG_NOT_TOUCHABLE so model taps pass
 *    through.
 *
 * 3. The pause/steering dialog ({@link ConfirmDialogView}) drawn inside the
 *    overlay layer so the paused task's screen stays untouched underneath.
 *    Because it contains an EditText for steering text it is hosted in a
 *    FOCUSABLE window that accepts the IME (TYPE_APPLICATION_OVERLAY preferred,
 *    TYPE_STATUS_BAR_ADDITIONAL as a system-mode fallback), unlike the
 *    non-focusable effect overlay.
 *
 * All window/view operations are marshalled onto the supplied UI handler, since window
 * mutations must happen on the thread that owns the view. Callers (e.g. the capture
 * thread) may invoke the public methods from any thread.
 */
public class OverlayController {
    private static final String TAG = "AIPhoneAssistant.Overlay";
    private static final boolean DEBUG = true;
    private static final String PERMISSION_INTERNAL_SYSTEM_WINDOW =
            "android.permission.INTERNAL_SYSTEM_WINDOW";

    private final Context mContext;
    private final Handler mUiHandler;
    private final WindowManager mWindowManager;

    private OverlayView mView;
    private WindowManager.LayoutParams mParams;
    private volatile boolean mVisible = false;

    private InterruptBarView mBarView;
    private WindowManager.LayoutParams mBarParams;
    private volatile boolean mBarVisible = false;
    private volatile boolean mBarTouchable = true;
    private int mBarWindowMode = OverlayPolicy.MODE_SYSTEM_BAR;

    private ConfirmDialogView mDialogView;
    private WindowManager.LayoutParams mDialogParams;
    private volatile boolean mDialogVisible = false;
    private int mDialogWindowMode = OverlayPolicy.MODE_APP_OVERLAY;

    // Remembered capability snapshot + per-type failures. Retrying a window type
    // that already failed just spams BadTokenException; the flags reset when the
    // permission state changes (e.g. the user grants "Display over other apps").
    private boolean mCapInternalSystemWindow = false;
    private boolean mCapCanDrawOverlays = false;
    private boolean mSystemBarTypeFailed = false;
    private boolean mAppOverlayTypeFailed = false;

    private Runnable mOverlayUnavailableListener;
    private String mLastReportedUnavailableReason;

    public OverlayController(Context context, Handler uiHandler) {
        mContext = context;
        mUiHandler = uiHandler;
        mWindowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    // ------------------------------------------------------------------
    // Capability checks (also used by Settings / other callers)
    // ------------------------------------------------------------------

    /** True when this process holds INTERNAL_SYSTEM_WINDOW (system build). */
    public static boolean hasInternalSystemWindowPermission(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return context.checkSelfPermission(PERMISSION_INTERNAL_SYSTEM_WINDOW)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    /** True when "Display over other apps" (SYSTEM_ALERT_WINDOW) is granted. */
    public static boolean canDrawOverlays(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return Settings.canDrawOverlays(context);
        } catch (Exception e) {
            return false;
        }
    }

    /** True when at least one overlay window family can be attempted. */
    public static boolean hasAnyOverlayPermission(Context context) {
        return hasInternalSystemWindowPermission(context) || canDrawOverlays(context);
    }

    /**
     * Optional callback invoked on the UI thread when an overlay window could
     * not be shown (missing SYSTEM_ALERT_WINDOW / INTERNAL_SYSTEM_WINDOW, or
     * addView refused). The service uses it to log, toast and update its
     * notification instead of crashing.
     */
    public void setOverlayUnavailableListener(Runnable listener) {
        mOverlayUnavailableListener = listener;
    }

    /** True while the pause/steering dialog is on screen (readable from any thread). */
    public boolean isConfirmDialogVisible() {
        return mDialogVisible;
    }

    /** True when the last shown window used the application-overlay fallback. */
    public boolean isUsingFallbackOverlay() {
        return (mBarVisible && mBarWindowMode == OverlayPolicy.MODE_APP_OVERLAY)
                || (mDialogVisible && mDialogWindowMode == OverlayPolicy.MODE_APP_OVERLAY);
    }

    // ------------------------------------------------------------------
    // Effect overlay
    // ------------------------------------------------------------------

    /** Show the "thinking" effect while the LLM is analyzing. */
    public void showThinking() {
        mUiHandler.post(this::showThinkingInternal);
    }

    /** Show the "acting" ripple at the given screen coordinates. */
    public void showActing(final float x, final float y) {
        mUiHandler.post(() -> showActingInternal(x, y));
    }

    /** Remove the overlay immediately. */
    public void hide() {
        mUiHandler.post(this::hideInternal);
    }

    /** Remove the overlay after a short delay, letting the acting marker finish. */
    public void hideDelayed(long delayMs) {
        mUiHandler.postDelayed(this::hideInternal, delayMs);
    }

    /** True while the overlay window is on screen (readable from any thread). */
    public boolean isVisible() {
        return mVisible;
    }

    // ------------------------------------------------------------------
    // Interrupt bar
    // ------------------------------------------------------------------

    /** Show the interrupt bar, replacing any previous listener. */
    public void showInterruptBar(InterruptBarView.Listener listener) {
        mUiHandler.post(() -> showInterruptBarInternal(listener));
    }

    public void hideInterruptBar() {
        mUiHandler.post(this::hideInterruptBarInternal);
    }

    /**
     * Temporarily make the bar pass touches through (while the assistant
     * injects input near the top of the screen), then restore it.
     */
    public void setInterruptBarTouchable(final boolean touchable) {
        mUiHandler.post(() -> setInterruptBarTouchableInternal(touchable));
    }

    public boolean isInterruptBarVisible() {
        return mBarVisible;
    }

    /**
     * Switch the status glyph at the interrupt bar's left end to the given
     * agent phase ({@link InterruptBarView#PHASE_OBSERVING}/{@code THINKING}
     * /{@code ACTING}); a no-op while the bar is not on screen.
     */
    public void setInterruptBarPhase(final int phase) {
        mUiHandler.post(() -> {
            if (mBarView != null && mBarVisible) {
                mBarView.setPhase(phase);
            }
        });
    }

    // ------------------------------------------------------------------
    // Pause / steering dialog
    // ------------------------------------------------------------------

    /** Show the pause dialog ("continue / steer / takeover / stop"). */
    public void showConfirmDialog(String taskText, ConfirmDialogView.Listener listener) {
        mUiHandler.post(() -> showConfirmDialogInternal(taskText, listener));
    }

    public void hideConfirmDialog() {
        mUiHandler.post(this::hideConfirmDialogInternal);
    }

    // ------------------------------------------------------------------
    // Internals (UI thread only)
    // ------------------------------------------------------------------

    private void refreshCapabilities() {
        boolean internal = hasInternalSystemWindowPermission(mContext);
        boolean canDraw = canDrawOverlays(mContext);
        if (internal != mCapInternalSystemWindow || canDraw != mCapCanDrawOverlays) {
            mCapInternalSystemWindow = internal;
            mCapCanDrawOverlays = canDraw;
            mSystemBarTypeFailed = false;
            mAppOverlayTypeFailed = false;
        }
    }

    private void ensureWindow() {
        if (mView != null) {
            return;
        }
        mView = new OverlayView(mContext);
        mParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        mParams.gravity = Gravity.TOP | Gravity.LEFT;
    }

    private void addIfAbsent() {
        ensureWindow();
        if (mVisible) {
            return;
        }
        refreshCapabilities();
        if (!OverlayPolicy.anyOverlayAvailable(
                mCapInternalSystemWindow, mCapCanDrawOverlays)) {
            notifyOverlayUnavailable("effect overlay: overlay permission missing");
            return;
        }
        try {
            mWindowManager.addView(mView, mParams);
            mVisible = true;
            mLastReportedUnavailableReason = null;
        } catch (Exception e) {
            Log.e(TAG, "Failed to add overlay view", e);
            if (isWindowTypeFailure(e)) {
                notifyOverlayUnavailable("effect overlay: addView refused");
            }
        }
    }

    private void showThinkingInternal() {
        addIfAbsent();
        if (mView != null) {
            mView.showThinking();
        }
    }

    private void showActingInternal(float x, float y) {
        addIfAbsent();
        if (mView != null) {
            mView.showActing(x, y);
        }
    }

    private void hideInternal() {
        if (mView != null && mVisible) {
            try {
                mView.hide();
                mWindowManager.removeView(mView);
            } catch (Exception e) {
                Log.w(TAG, "Failed to remove overlay view", e);
            }
        }
        mVisible = false;
    }

    private void showInterruptBarInternal(InterruptBarView.Listener listener) {
        // Always a fresh view so the tap sequence starts clean; replace any
        // bar that is already on screen.
        removeBarViewInternal();
        refreshCapabilities();

        int[] order = OverlayPolicy.barTryOrder(
                mCapInternalSystemWindow,
                mSystemBarTypeFailed,
                mCapCanDrawOverlays,
                mAppOverlayTypeFailed);
        if (order.length == 0) {
            notifyOverlayUnavailable("interrupt bar: overlay permission missing");
            return;
        }

        float density = mContext.getResources().getDisplayMetrics().density;
        int statusBarH = statusBarHeight(density);
        for (int mode : order) {
            InterruptBarView view = new InterruptBarView(mContext, listener);
            WindowManager.LayoutParams params = buildBarParams(mode, statusBarH, density);
            try {
                mWindowManager.addView(view, params);
                mBarView = view;
                mBarParams = params;
                mBarWindowMode = mode;
                mBarTouchable = true;
                mBarVisible = true;
                mLastReportedUnavailableReason = null;
                if (mode == OverlayPolicy.MODE_APP_OVERLAY) {
                    Log.i(TAG, "Interrupt bar using TYPE_APPLICATION_OVERLAY fallback (y="
                            + params.y + ")");
                }
                return;
            } catch (Exception e) {
                Log.w(TAG, "Failed to add interrupt bar (mode=" + mode + ")", e);
                if (isWindowTypeFailure(e)) {
                    if (mode == OverlayPolicy.MODE_SYSTEM_BAR) {
                        mSystemBarTypeFailed = true;
                    } else if (mode == OverlayPolicy.MODE_APP_OVERLAY) {
                        mAppOverlayTypeFailed = true;
                    }
                }
            }
        }
        mBarView = null;
        mBarParams = null;
        mBarVisible = false;
        mBarTouchable = true;
        notifyOverlayUnavailable("interrupt bar: addView failed");
    }

    private WindowManager.LayoutParams buildBarParams(int mode, int statusBarHeight,
            float density) {
        int screenW = mContext.getResources().getDisplayMetrics().widthPixels;
        int minTouchHeight = (int) (32 * density);
        int barHeight = OverlayPolicy.barHeight(mode, statusBarHeight, minTouchHeight);
        int barWidth = Math.max((int) (120 * density), screenW / 3);

        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (mode == OverlayPolicy.MODE_APP_OVERLAY) {
            // Position the fallback bar in absolute screen coordinates just
            // below the status bar (application overlays cannot sit above it).
            flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        }

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                barWidth,
                barHeight,
                windowType(mode),
                flags,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = OverlayPolicy.barYOffset(mode, statusBarHeight);
        params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        return params;
    }

    private int statusBarHeight(float density) {
        int resId = mContext.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            try {
                return mContext.getResources().getDimensionPixelSize(resId);
            } catch (Exception ignored) {
            }
        }
        return (int) (28 * density);
    }

    private void removeBarViewInternal() {
        if (mBarView != null && mBarVisible) {
            try {
                mWindowManager.removeView(mBarView);
            } catch (Exception e) {
                Log.w(TAG, "Failed to replace interrupt bar", e);
            }
        }
        mBarView = null;
        mBarParams = null;
        mBarVisible = false;
        mBarTouchable = true;
    }

    private void hideInterruptBarInternal() {
        removeBarViewInternal();
    }

    private void setInterruptBarTouchableInternal(boolean touchable) {
        if (mBarView == null || !mBarVisible || mBarTouchable == touchable) {
            mBarTouchable = touchable;
            return;
        }
        mBarTouchable = touchable;
        if (touchable) {
            mBarParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            mBarParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        try {
            mWindowManager.updateViewLayout(mBarView, mBarParams);
        } catch (Exception e) {
            Log.w(TAG, "Failed to toggle interrupt bar touchability", e);
        }
    }

    private void showConfirmDialogInternal(String taskText, ConfirmDialogView.Listener listener) {
        hideConfirmDialogInternal();
        refreshCapabilities();

        int[] order = OverlayPolicy.dialogTryOrder(
                mCapInternalSystemWindow, mCapCanDrawOverlays);
        if (order.length == 0) {
            notifyOverlayUnavailable("confirm dialog: overlay permission missing");
            return;
        }

        for (int mode : order) {
            ConfirmDialogView view = new ConfirmDialogView(mContext, taskText, listener);
            WindowManager.LayoutParams params = buildDialogParams(mode);
            try {
                mWindowManager.addView(view, params);
                mDialogView = view;
                mDialogParams = params;
                mDialogWindowMode = mode;
                mDialogVisible = true;
                mLastReportedUnavailableReason = null;
                Log.i(TAG, "Confirm dialog shown (mode="
                        + (mode == OverlayPolicy.MODE_SYSTEM_BAR ? "status_bar" : "app_overlay")
                        + ")");
                // The dialog replaces the bar visually; drop it while paused.
                hideInterruptBarInternal();
                // Focusable window + focused EditText: let the IME appear so
                // the user can type steering text immediately.
                view.requestInputFocus();
                return;
            } catch (Exception e) {
                Log.w(TAG, "Failed to add confirm dialog (mode=" + mode + ")", e);
                if (isWindowTypeFailure(e)) {
                    if (mode == OverlayPolicy.MODE_SYSTEM_BAR) {
                        mSystemBarTypeFailed = true;
                    } else if (mode == OverlayPolicy.MODE_APP_OVERLAY) {
                        mAppOverlayTypeFailed = true;
                    }
                }
            }
        }
        mDialogView = null;
        mDialogParams = null;
        mDialogVisible = false;
        notifyOverlayUnavailable("confirm dialog: addView failed");
    }

    private WindowManager.LayoutParams buildDialogParams(int mode) {
        // Focusable on purpose: the steering EditText needs window focus and
        // the IME. FLAG_NOT_FOCUSABLE / FLAG_ALT_FOCUSABLE_IM are deliberately
        // NOT set. softInputMode ADJUST_RESIZE keeps the card above the IME
        // (ConfirmDialogView also pads for WindowInsets as a belt-and-braces).
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType(mode),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE;
        params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        return params;
    }

    private void hideConfirmDialogInternal() {
        if (mDialogView != null) {
            // Drop the IME + view focus before removing the window so focus
            // returns cleanly to the app underneath.
            try {
                mDialogView.clearInputFocus();
            } catch (Exception e) {
                Log.w(TAG, "Failed to clear dialog input focus", e);
            }
        }
        if (mDialogView != null && mDialogVisible) {
            try {
                mWindowManager.removeView(mDialogView);
            } catch (Exception e) {
                Log.w(TAG, "Failed to remove confirm dialog", e);
            }
        }
        mDialogView = null;
        mDialogParams = null;
        mDialogVisible = false;
    }

    private static int windowType(int mode) {
        return mode == OverlayPolicy.MODE_SYSTEM_BAR
                ? WindowManager.LayoutParams.TYPE_STATUS_BAR_ADDITIONAL
                : WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
    }

    private static boolean isWindowTypeFailure(Throwable t) {
        return t instanceof SecurityException || t instanceof WindowManager.BadTokenException;
    }

    /**
     * Log a missing/failed overlay and tell the service once per distinct
     * reason so it can show a toast/notification instead of crashing.
     */
    private void notifyOverlayUnavailable(String reason) {
        Log.w(TAG, "Overlay unavailable (" + reason + "): internalSystemWindow="
                + mCapInternalSystemWindow + ", canDrawOverlays=" + mCapCanDrawOverlays);
        if (mOverlayUnavailableListener == null) {
            return;
        }
        if (reason.equals(mLastReportedUnavailableReason)) {
            return;
        }
        mLastReportedUnavailableReason = reason;
        try {
            mOverlayUnavailableListener.run();
        } catch (Exception e) {
            Log.w(TAG, "Overlay unavailable listener failed", e);
        }
    }

    /** Tear down all overlay windows and cancel pending callbacks. */
    public void release() {
        mUiHandler.removeCallbacksAndMessages(null);
        hideInternal();
        hideInterruptBarInternal();
        hideConfirmDialogInternal();
        mView = null;
        mBarView = null;
        mDialogView = null;
        if (DEBUG) {
            Log.i(TAG, "Overlay controller released");
        }
    }
}
