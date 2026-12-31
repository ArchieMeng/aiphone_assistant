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

import android.graphics.Bitmap;

/**
 * App-side seam over whichever privileged transport is active (WP2 Step 2.1).
 *
 * <p>Implementations: in-process {@link LocalPrivilegedBackend} (System mode),
 * {@link ShizukuBackend} (Shizuku/Sui user service) and {@link RootBackend}
 * (root {@code app_process} worker), plus {@link UnavailablePrivilegedBackend}.
 * {@link PrivilegedBackendManager} selects one and hands
 * {@code AIPhoneAssistantService} a stable delegating facade, so the service
 * loop is independent of where privileged operations actually execute.
 */
public interface PrivilegedBackend {
    /** Prepare display/input state (safe to call repeatedly). */
    void initialize();

    /** Whether the backend is currently usable. */
    boolean isReady();

    /** Short backend identifier for logs/diagnostics (e.g. "local"). */
    String name();

    /** Capture one frame of {@code displayId} (< 0 = primary display). */
    Bitmap captureFrame(int displayId);

    int getDisplayWidth(int displayId);

    int getDisplayHeight(int displayId);

    /** Execute one input action; false when aborted mid-way. */
    boolean executeAction(InputInjectionService.InputAction action);

    void setAborted(boolean aborted);

    boolean isAborted();

    /** Compact JSON UI tree of {@code displayId}; never null. */
    String dumpUiTree(int displayId);

    /** Release capture fallback resources and input handles. */
    void release();
}
