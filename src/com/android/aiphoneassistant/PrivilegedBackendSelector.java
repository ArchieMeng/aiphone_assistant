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

import java.util.Locale;

/**
 * Pure-JVM selection policy for the privileged backend (WP2 Step 2.2).
 *
 * <p>Kept free of Android imports so the System → Shizuku → Root precedence and
 * the explicit-mode / fallback rules are unit-testable on a plain JVM.
 * {@link PrivilegedBackendManager} supplies the runtime detection booleans
 * (system privileges, Shizuku installed/connected, su available).
 */
public final class PrivilegedBackendSelector {
    private PrivilegedBackendSelector() {
    }

    /** User-selectable backend modes (persisted in the shared preferences). */
    public static final String MODE_AUTO = "auto";
    public static final String MODE_SYSTEM = "system";
    public static final String MODE_SHIZUKU = "shizuku";
    public static final String MODE_ROOT = "root";

    /** Backend kinds in selection order. */
    public enum Kind {
        /** In-process PrivilegedWorkerCore using the app's system privileges. */
        SYSTEM,
        /** Shizuku user service (shell/root uid, no app system privileges needed). */
        SHIZUKU,
        /** Root app_process worker registering its binder via the bridge provider. */
        ROOT,
        /** No usable transport. */
        UNAVAILABLE
    }

    /** Normalize a persisted mode string; unknown/blank values map to auto. */
    public static String normalizeMode(String raw) {
        if (raw == null) {
            return MODE_AUTO;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        switch (mode) {
            case MODE_SYSTEM:
            case MODE_SHIZUKU:
            case MODE_ROOT:
            case MODE_AUTO:
                return mode;
            default:
                return MODE_AUTO;
        }
    }

    /**
     * Select the active backend.
     *
     * <p>In {@code auto} mode System wins, then Shizuku, then Root, then
     * Unavailable. An explicit mode is honoured strictly (no silent fallback):
     * selecting root on a device without su yields Unavailable so the UI can
     * show why.
     */
    public static Kind select(String mode, boolean systemPrivileged,
            boolean shizukuCandidate, boolean rootCandidate) {
        switch (normalizeMode(mode)) {
            case MODE_SYSTEM:
                return systemPrivileged ? Kind.SYSTEM : Kind.UNAVAILABLE;
            case MODE_SHIZUKU:
                return shizukuCandidate ? Kind.SHIZUKU : Kind.UNAVAILABLE;
            case MODE_ROOT:
                return rootCandidate ? Kind.ROOT : Kind.UNAVAILABLE;
            case MODE_AUTO:
            default:
                if (systemPrivileged) {
                    return Kind.SYSTEM;
                }
                if (shizukuCandidate) {
                    return Kind.SHIZUKU;
                }
                if (rootCandidate) {
                    return Kind.ROOT;
                }
                return Kind.UNAVAILABLE;
        }
    }

    /**
     * Decide what to run after Shizuku is unavailable or its permission was
     * denied. Only {@code auto} mode falls back to Root; explicit modes stay
     * Unavailable so the user's choice is respected.
     */
    public static Kind fallbackFromShizuku(String mode, boolean rootCandidate) {
        if (MODE_AUTO.equals(normalizeMode(mode)) && rootCandidate) {
            return Kind.ROOT;
        }
        return Kind.UNAVAILABLE;
    }

    /** Human-readable backend name for logs and the Settings row. */
    public static String displayName(Kind kind) {
        if (kind == null) {
            return "Unavailable";
        }
        switch (kind) {
            case SYSTEM:
                return "System";
            case SHIZUKU:
                return "Shizuku";
            case ROOT:
                return "Root";
            case UNAVAILABLE:
            default:
                return "Unavailable";
        }
    }
}
