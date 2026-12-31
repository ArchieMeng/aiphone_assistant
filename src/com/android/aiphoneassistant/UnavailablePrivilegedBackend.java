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
 * Fallback backend used when the app process has no system privileges and
 * neither Shizuku nor root is usable. Every privileged operation fails
 * cleanly so the service loop can report the situation instead of crashing.
 */
final class UnavailablePrivilegedBackend implements PrivilegedBackend {
    static final String NAME = "unavailable";

    private volatile boolean mAborted;

    @Override
    public void initialize() {
        // Nothing to initialize.
    }

    @Override
    public boolean isReady() {
        return false;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Bitmap captureFrame(int displayId) {
        return null;
    }

    @Override
    public int getDisplayWidth(int displayId) {
        return 0;
    }

    @Override
    public int getDisplayHeight(int displayId) {
        return 0;
    }

    @Override
    public boolean executeAction(InputInjectionService.InputAction action) {
        return false;
    }

    @Override
    public void setAborted(boolean aborted) {
        mAborted = aborted;
    }

    @Override
    public boolean isAborted() {
        return mAborted;
    }

    @Override
    public String dumpUiTree(int displayId) {
        return UiTreeJson.empty(displayId < 0 ? Display.DEFAULT_DISPLAY : displayId);
    }

    @Override
    public void release() {
        // Nothing to release.
    }
}
