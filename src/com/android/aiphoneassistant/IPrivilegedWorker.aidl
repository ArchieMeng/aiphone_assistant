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

import com.android.aiphoneassistant.CaptureResult;

/**
 * Privileged device operations contract (WP2 Step 2.1).
 *
 * <p>Implemented in-process by PrivilegedWorkerBinder for System mode and, in
 * Step 2.2, by the Shizuku/Root worker processes. Conventions:
 * <ul>
 *   <li>{@code displayId < 0} means the primary/default display.</li>
 *   <li>{@code captureDisplay} returns null on failure (screenshots travel as a
 *       SharedMemory fd inside CaptureResult to stay under Binder's 1 MB limit).</li>
 *   <li>Gesture methods return false when aborted mid-way; the closing
 *       ACTION_UP is still injected so no touch stays stuck down.</li>
 *   <li>{@code dumpUiTree} returns compact JSON
 *       ({@code {"displayId":N,"width":W,"height":H,"nodes":[...]}}) or an
 *       empty-nodes JSON / "{}" when accessibility is unavailable.</li>
 *   <li>{@code expandNotifications} / {@code expandQuickSettings} pull down the
 *       system panels from the privileged process. In System mode the app can
 *       call StatusBarManager directly; in Shizuku/Root mode (and standalone
 *       builds where the app process holds no system privileges or hidden-API
 *       access) the worker performs the call instead.</li>
 * </ul>
 */
interface IPrivilegedWorker {
    // Transaction ids are explicit because Shizuku's UserService protocol
    // reserves transaction 16777115 for destroy(): the AIDL id below is offset
    // by FIRST_CALL_TRANSACTION (1), so Shizuku's transact(16777115) maps to
    // destroy(). AIDL requires ids on all methods once one is assigned.
    CaptureResult captureDisplay(int displayId) = 0;
    int getDisplayWidth(int displayId) = 1;
    int getDisplayHeight(int displayId) = 2;
    int getDisplayRotation(int displayId) = 3;       // degrees: 0/90/180/270
    boolean tap(float x, float y) = 4;
    boolean swipe(float startX, float startY, float endX, float endY, long durationMs) = 5;
    boolean drag(float startX, float startY, float endX, float endY, long durationMs) = 6;
    boolean longPress(float x, float y, long durationMs) = 7;
    boolean doubleTap(float x, float y) = 8;
    boolean keyPress(int keyCode) = 9;
    boolean textInput(String text) = 10;
    boolean scroll(float x, float y, float deltaY) = 11;
    void setAborted(boolean aborted) = 12;
    boolean isAborted() = 13;
    String dumpUiTree(int displayId) = 14;
    boolean expandNotifications() = 15;
    boolean expandQuickSettings() = 16;
    /**
     * Ask a disposable worker process (root app_process) to exit cleanly.
     * The in-process System backend and Shizuku's daemon user service treat
     * this as a no-op.
     */
    void shutdown() = 17;

    /**
     * Shizuku UserService reserved destroy transaction. Shizuku sends
     * transaction code 16777115 (FIRST_CALL_TRANSACTION + 16777114) when the
     * user service is removed/restarted; see ShizukuApiConstants.
     * USER_SERVICE_TRANSACTION_destroy. Shizuku user services must exit in
     * this callback (the process is otherwise not killed).
     */
    void destroy() = 16777114;
}
