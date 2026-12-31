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
import android.view.Display;

/**
 * Legacy facade for the platform WindowManager screen-capture path.
 *
 * <p>WP2 Step 2.1 moved the implementation into {@link PrivilegedWorkerCore}
 * (which backs both the in-process System mode through
 * {@link LocalPrivilegedBackend} and the future worker processes through
 * {@link PrivilegedWorkerBinder}). This class remains as a thin delegating
 * wrapper so existing callers keep working; new code should use
 * {@link PrivilegedBackend} / {@link PrivilegedWorkerCore} directly.
 *
 * <p>See {@link PrivilegedWorkerCore} for the Android 13..17 reflective capture
 * backend selection and the mirror VirtualDisplay fallback.
 */
public class ScreenCaptureService {
    private final PrivilegedWorkerCore mCore;
    private boolean mInitialized = false;

    public ScreenCaptureService(AIPhoneAssistantService parent) {
        mCore = new PrivilegedWorkerCore(parent);
    }

    /**
     * Refresh display metrics. Cheap, no resources held.
     */
    public void initialize() {
        mCore.initialize();
        mInitialized = true;
    }

    /**
     * Capture the current contents of the default display.
     *
     * @return a software ARGB_8888 bitmap, or null if capture failed
     */
    public Bitmap captureFrame() {
        if (!mInitialized) {
            initialize();
        }
        return mCore.captureDisplayBitmap(Display.DEFAULT_DISPLAY);
    }

    /** Display width in real pixels. */
    public int getDisplayWidth() {
        return mCore.getDisplayWidth(Display.DEFAULT_DISPLAY);
    }

    /** Display height in real pixels. */
    public int getDisplayHeight() {
        return mCore.getDisplayHeight(Display.DEFAULT_DISPLAY);
    }

    /** Display density DPI. */
    public int getDisplayDensityDpi() {
        return mCore.getDisplayDensityDpi(Display.DEFAULT_DISPLAY);
    }

    /** Whether display metrics have been loaded. */
    public boolean isInitialized() {
        return mInitialized;
    }

    /** Releases the lazy mirror fallback capture resources. */
    public void release() {
        mCore.release();
        mInitialized = false;
    }
}
