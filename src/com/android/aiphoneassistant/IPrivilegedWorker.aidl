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
 * </ul>
 */
interface IPrivilegedWorker {
    CaptureResult captureDisplay(int displayId);
    int getDisplayWidth(int displayId);
    int getDisplayHeight(int displayId);
    int getDisplayRotation(int displayId);       // degrees: 0/90/180/270
    boolean tap(float x, float y);
    boolean swipe(float startX, float startY, float endX, float endY, long durationMs);
    boolean drag(float startX, float startY, float endX, float endY, long durationMs);
    boolean longPress(float x, float y, long durationMs);
    boolean doubleTap(float x, float y);
    boolean keyPress(int keyCode);
    boolean textInput(String text);
    boolean scroll(float x, float y, float deltaY);
    void setAborted(boolean aborted);
    boolean isAborted();
    String dumpUiTree(int displayId);
}
