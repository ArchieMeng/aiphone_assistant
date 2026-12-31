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
import android.graphics.Bitmap;

/**
 * In-process {@link PrivilegedBackend} for System mode: wraps
 * {@link PrivilegedWorkerCore} directly (no Binder, no SharedMemory for the
 * capture fast path).
 */
public final class LocalPrivilegedBackend implements PrivilegedBackend {
    /** Backend identifier reported by {@link #name()}. */
    public static final String NAME = "local";

    private final PrivilegedWorkerCore mCore;

    LocalPrivilegedBackend(Context context) {
        mCore = new PrivilegedWorkerCore(context);
    }

    @Override
    public void initialize() {
        mCore.initialize();
    }

    @Override
    public boolean isReady() {
        return true;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Bitmap captureFrame(int displayId) {
        return mCore.captureDisplayBitmap(displayId);
    }

    @Override
    public int getDisplayWidth(int displayId) {
        return mCore.getDisplayWidth(displayId);
    }

    @Override
    public int getDisplayHeight(int displayId) {
        return mCore.getDisplayHeight(displayId);
    }

    @Override
    public boolean executeAction(InputInjectionService.InputAction action) {
        return mCore.executeAction(action);
    }

    @Override
    public void setAborted(boolean aborted) {
        mCore.setAborted(aborted);
    }

    @Override
    public boolean isAborted() {
        return mCore.isAborted();
    }

    @Override
    public String dumpUiTree(int displayId) {
        return mCore.dumpUiTree(displayId);
    }

    @Override
    public void release() {
        mCore.release();
    }
}
