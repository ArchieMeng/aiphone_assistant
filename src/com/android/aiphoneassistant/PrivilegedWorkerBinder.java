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
 * Binder implementation of {@link IPrivilegedWorker} that delegates every call
 * to a {@link PrivilegedWorkerCore}.
 *
 * <p>Constructible with just a core so it works both in-process (System mode)
 * and inside the Step 2.2 Shizuku UserService / root app_process worker, where
 * no Activity/Service Context exists.
 */
public class PrivilegedWorkerBinder extends IPrivilegedWorker.Stub {
    private final PrivilegedWorkerCore mCore;

    public PrivilegedWorkerBinder(PrivilegedWorkerCore core) {
        if (core == null) {
            throw new IllegalArgumentException("core must not be null");
        }
        mCore = core;
    }

    /** Access to the wrapped core for process-lifetime teardown in subclasses. */
    protected final PrivilegedWorkerCore getCore() {
        return mCore;
    }

    @Override
    public CaptureResult captureDisplay(int displayId) {
        return mCore.captureDisplay(displayId);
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
    public int getDisplayRotation(int displayId) {
        return mCore.getDisplayRotation(displayId);
    }

    @Override
    public boolean tap(float x, float y) {
        return mCore.tap(x, y);
    }

    @Override
    public boolean swipe(float startX, float startY, float endX, float endY, long durationMs) {
        return mCore.swipe(startX, startY, endX, endY, durationMs);
    }

    @Override
    public boolean drag(float startX, float startY, float endX, float endY, long durationMs) {
        return mCore.drag(startX, startY, endX, endY, durationMs);
    }

    @Override
    public boolean longPress(float x, float y, long durationMs) {
        return mCore.longPress(x, y, durationMs);
    }

    @Override
    public boolean doubleTap(float x, float y) {
        return mCore.doubleTap(x, y);
    }

    @Override
    public boolean keyPress(int keyCode) {
        return mCore.keyPress(keyCode);
    }

    @Override
    public boolean textInput(String text) {
        return mCore.textInput(text);
    }

    @Override
    public boolean scroll(float x, float y, float deltaY) {
        return mCore.scroll(x, y, deltaY);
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
    public boolean expandNotifications() {
        return mCore.expandNotifications();
    }

    @Override
    public boolean expandQuickSettings() {
        return mCore.expandQuickSettings();
    }

    @Override
    public void shutdown() {
        // In-process System backend / Shizuku daemon user service stay alive;
        // the root worker overrides this to exit its disposable app_process.
    }

    @Override
    public void destroy() {
        // Shizuku UserService reserved destroy transaction. A long-lived
        // in-process binder ignores it; PrivilegedWorkerService/RootWorkerMain
        // override it to release resources and exit their disposable process.
    }
}
