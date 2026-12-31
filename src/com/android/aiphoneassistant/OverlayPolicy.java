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

/**
 * Pure decision logic for choosing overlay window strategies (WP2 Step 2.3).
 *
 * The system build is platform-signed and holds INTERNAL_SYSTEM_WINDOW, so the
 * interrupt bar can sit ABOVE the status bar (TYPE_STATUS_BAR_ADDITIONAL).
 * Standalone / non-system builds do not hold that permission: every overlay
 * must degrade to TYPE_APPLICATION_OVERLAY, which requires the user-granted
 * "Display over other apps" permission (SYSTEM_ALERT_WINDOW).
 *
 * This class is Android-free on purpose so the fallback order can be unit
 * tested on a plain JVM; {@link OverlayController} maps the modes onto
 * WindowManager types and flags.
 */
public final class OverlayPolicy {
    /** Above the status bar (TYPE_STATUS_BAR_ADDITIONAL, system only). */
    public static final int MODE_SYSTEM_BAR = 1;
    /** Application overlay (TYPE_APPLICATION_OVERLAY, needs SYSTEM_ALERT_WINDOW). */
    public static final int MODE_APP_OVERLAY = 2;

    private OverlayPolicy() {
    }

    /**
     * Ordered window modes to try for the interrupt bar.
     *
     * <p>System builds prefer the status-bar window and fall back to the
     * application overlay if the first add fails (e.g. the permission was
     * revoked or an OEM policy denies system window types). A remembered
     * failure for a mode suppresses retrying that same mode until the
     * permission state changes. When no overlay capability remains the
     * returned array is empty and the caller reports the overlay unavailable.
     */
    public static int[] barTryOrder(boolean hasInternalSystemWindow,
            boolean systemBarFailed, boolean canDrawOverlays, boolean appOverlayFailed) {
        boolean systemBar = hasInternalSystemWindow && !systemBarFailed;
        // A system app may still be allowed to add an application overlay even
        // when Settings.canDrawOverlays() reports false, so include the app
        // overlay fallback whenever any overlay capability exists.
        boolean appOverlay = !appOverlayFailed
                && (canDrawOverlays || hasInternalSystemWindow);
        int[] order = new int[(systemBar ? 1 : 0) + (appOverlay ? 1 : 0)];
        int i = 0;
        if (systemBar) {
            order[i++] = MODE_SYSTEM_BAR;
        }
        if (appOverlay) {
            order[i] = MODE_APP_OVERLAY;
        }
        return order;
    }

    /**
     * Ordered window modes to try for the focusable confirm dialog.
     *
     * <p>The dialog contains an EditText and needs the IME, so the application
     * overlay is preferred in every mode where it might work; the status-bar
     * window is kept as a best-effort fallback for system builds whose
     * application overlay is unavailable. Standalone builds without the
     * overlay permission get an empty order.
     */
    public static int[] dialogTryOrder(boolean hasInternalSystemWindow,
            boolean canDrawOverlays) {
        if (hasInternalSystemWindow) {
            return new int[] {MODE_APP_OVERLAY, MODE_SYSTEM_BAR};
        }
        if (canDrawOverlays) {
            return new int[] {MODE_APP_OVERLAY};
        }
        return new int[0];
    }

    /** True when at least one overlay family can be attempted. */
    public static boolean anyOverlayAvailable(boolean hasInternalSystemWindow,
            boolean canDrawOverlays) {
        return hasInternalSystemWindow || canDrawOverlays;
    }

    /**
     * Y offset for the interrupt bar. Application overlays cannot be drawn
     * above the status bar, so the fallback bar is placed immediately below it
     * instead of at y = 0.
     */
    public static int barYOffset(int mode, int statusBarHeight) {
        return mode == MODE_APP_OVERLAY ? Math.max(0, statusBarHeight) : 0;
    }

    /**
     * Bar height for the given mode. The system-bar bar matches the status bar
     * strip; the application-overlay fallback is at least a comfortable touch
     * target tall (the status bar can be thin on some devices).
     */
    public static int barHeight(int mode, int statusBarHeight, int minTouchHeight) {
        if (mode == MODE_APP_OVERLAY) {
            return Math.max(Math.max(0, statusBarHeight), Math.max(0, minTouchHeight));
        }
        return Math.max(0, statusBarHeight);
    }
}
