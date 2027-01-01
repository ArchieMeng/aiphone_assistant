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

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared app-side implementation of {@link PrivilegedBackend} for out-of-process
 * workers (WP2 Step 2.2): the Shizuku user service and the root app_process
 * worker. Both transports expose an {@link IPrivilegedWorker} binder; everything
 * that can be done in the app process (accessibility text input / UI tree,
 * clipboard) is done here first and only the privileged operations
 * (capture, input injection, panel expansion) cross the binder.
 */
abstract class RemoteWorkerBackend implements PrivilegedBackend {
    private static final String TAG = "AIPhoneAssistant.RemoteBackend";

    protected final Context mContext;
    /** Set by the concrete transport (Shizuku or Root). */
    protected volatile IPrivilegedWorker mWorker;
    private final AtomicBoolean mAborted = new AtomicBoolean(false);

    protected RemoteWorkerBackend(Context context) {
        mContext = context;
    }

    /** Live worker binder, or null when not connected / dead. */
    protected IPrivilegedWorker currentWorker() {
        IPrivilegedWorker worker = mWorker;
        if (worker == null) {
            return null;
        }
        try {
            if (worker.asBinder().pingBinder()) {
                return worker;
            }
        } catch (Throwable ignored) {
            // Treat any ping failure as disconnected; the transport resets.
        }
        return null;
    }

    protected void onRemoteCallFailed(String operation, Throwable error) {
        Log.w(TAG, operation + " failed over binder", error);
    }

    // ------------------------------------------------------------------
    // PrivilegedBackend: capture / display
    // ------------------------------------------------------------------

    @Override
    public Bitmap captureFrame(int displayId) {
        IPrivilegedWorker worker = currentWorker();
        if (worker == null) {
            return null;
        }
        CaptureResult result = null;
        try {
            result = worker.captureDisplay(displayId);
            if (result == null) {
                return null;
            }
            return result.toBitmap();
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("captureDisplay", e);
            return null;
        } finally {
            if (result != null) {
                result.close();
            }
        }
    }

    @Override
    public int getDisplayWidth(int displayId) {
        IPrivilegedWorker worker = currentWorker();
        if (worker == null) {
            return 0;
        }
        try {
            return worker.getDisplayWidth(displayId);
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("getDisplayWidth", e);
            return 0;
        }
    }

    @Override
    public int getDisplayHeight(int displayId) {
        IPrivilegedWorker worker = currentWorker();
        if (worker == null) {
            return 0;
        }
        try {
            return worker.getDisplayHeight(displayId);
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("getDisplayHeight", e);
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // PrivilegedBackend: input
    // ------------------------------------------------------------------

    @Override
    public void setAborted(boolean aborted) {
        mAborted.set(aborted);
        IPrivilegedWorker worker = currentWorker();
        if (worker == null) {
            return;
        }
        try {
            worker.setAborted(aborted);
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("setAborted", e);
        }
    }

    @Override
    public boolean isAborted() {
        return mAborted.get();
    }

    /**
     * Push the current abort flag to a newly connected worker binder.
     *
     * <p>Daemon workers (Shizuku user service) outlive one task: the previous
     * task's teardown calls {@code setAborted(true)}, and the next task may
     * call {@code setAborted(false)} before the binder has reconnected. Without
     * this sync the worker would reject every gesture (stale abort flag) until
     * the process restarts.
     */
    protected void syncAbortState(IPrivilegedWorker worker) {
        if (worker == null) {
            return;
        }
        try {
            worker.setAborted(mAborted.get());
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("setAborted(sync)", e);
        }
    }

    @Override
    public boolean executeAction(InputInjectionService.InputAction action) {
        if (action == null || mAborted.get()) {
            return false;
        }
        IPrivilegedWorker worker = currentWorker();
        try {
            switch (action.type) {
                case TAP:
                    return worker != null && worker.tap(action.x, action.y);
                case SWIPE:
                    return worker != null && worker.swipe(action.x, action.y,
                            action.endX, action.endY, action.durationMs);
                case LONG_PRESS:
                    return worker != null && worker.longPress(action.x, action.y,
                            action.durationMs);
                case DOUBLE_TAP:
                    return worker != null && worker.doubleTap(action.x, action.y);
                case DRAG:
                    return worker != null && worker.drag(action.x, action.y,
                            action.endX, action.endY, action.durationMs);
                case KEY_PRESS:
                    return worker != null && worker.keyPress(action.keyCode);
                case TEXT_INPUT:
                    return textInput(action.text);
                case SCROLL:
                    return worker != null && worker.scroll(action.x, action.y, action.deltaY);
                case EXPAND_NOTIFICATIONS:
                    return worker != null && worker.expandNotifications();
                case EXPAND_QUICK_SETTINGS:
                    return worker != null && worker.expandQuickSettings();
                case WAIT:
                    Log.i(TAG, "Waiting " + action.durationMs + "ms for screen to settle");
                    sleepCancellable(action.durationMs);
                    return !mAborted.get();
                case NONE:
                default:
                    Log.d(TAG, "No-op action: " + action.type);
                    return !mAborted.get();
            }
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("executeAction(" + action.type + ")", e);
            return false;
        }
    }

    /**
     * Type text into the focused field through a remote worker.
     *
     * <p>Order of attempts:
     * <ol>
     *   <li>App-process accessibility service: {@code ACTION_SET_TEXT}, then
     *       clipboard + {@code ACTION_PASTE}. This runs in the app process where
     *       the accessibility service is actually connected, and handles
     *       Unicode/CJK regardless of the active IME.</li>
     *   <li>{@code worker.textInput(text)} for ASCII text only. The Shizuku
     *       user-service process has no accessibility service or clipboard, so
     *       its only fallback is KeyCharacterMap key events (ASCII-only), and
     *       it can report success for unsupported characters; Unicode therefore
     *       skips this step. The root worker has a system context and can use
     *       clipboard + KEYCODE_PASTE here.</li>
     *   <li>App-process clipboard + {@code worker.keyPress(KEYCODE_PASTE)}:
     *       clipboard writes are global, so the worker's paste key sees the
     *       text. This is the reliable Unicode fallback when accessibility is
     *       not connected.</li>
     *   <li>Last resort: {@code worker.textInput(text)} even for Unicode.</li>
     * </ol>
     */
    public boolean textInput(String text) {
        if (text == null || text.isEmpty()) {
            return !mAborted.get();
        }
        if (mAborted.get()) {
            return false;
        }
        Log.i(TAG, "Inputting text of length " + text.length() + " via " + name());
        try {
            TextInputAccessibilityService.ensureEnabled(mContext);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot enable the text accessibility service", t);
        }

        boolean clipboardPathTried = false;
        if (TextInputAccessibilityService.isConnected()) {
            if (TextInputAccessibilityService.setFocusedText(text)) {
                Log.i(TAG, "Text set through accessibility ACTION_SET_TEXT");
                return !mAborted.get();
            }
            if (mAborted.get()) {
                return false;
            }
            clipboardPathTried = true;
            if (pasteViaAppClipboard(text, true)) {
                Log.i(TAG, "Text pasted through accessibility ACTION_PASTE / KEYCODE_PASTE");
                return !mAborted.get();
            }
            if (mAborted.get()) {
                return false;
            }
        }

        IPrivilegedWorker worker = currentWorker();
        if (worker == null) {
            Log.w(TAG, "No worker connected; cannot input text");
            return false;
        }

        if (isAsciiText(text)) {
            try {
                if (worker.textInput(text)) {
                    Log.i(TAG, "Text input through worker (ASCII)");
                    return !mAborted.get();
                }
            } catch (RemoteException | RuntimeException e) {
                onRemoteCallFailed("textInput", e);
            }
            if (mAborted.get()) {
                return false;
            }
        }

        if (!clipboardPathTried && pasteViaAppClipboard(text, false)) {
            Log.i(TAG, "Text pasted through app clipboard + KEYCODE_PASTE");
            return !mAborted.get();
        }
        if (mAborted.get()) {
            return false;
        }

        try {
            boolean ok = worker.textInput(text);
            return ok && !mAborted.get();
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("textInput", e);
            return false;
        }
    }

    private static boolean isAsciiText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\t') {
                continue;
            }
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    /**
     * Put {@code text} on the clipboard from the app process, then paste with
     * the accessibility ACTION_PASTE (when {@code allowA11y}) or the worker's
     * KEYCODE_PASTE key. Clipboard writes are global on Android; this avoids
     * relying on a ClipboardManager inside the Shizuku/root worker process.
     */
    private boolean pasteViaAppClipboard(String text, boolean allowA11y) {
        try {
            ClipboardManager clipboard = (ClipboardManager) mContext.getSystemService(
                    Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                Log.w(TAG, "No ClipboardManager in app process");
                return false;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AIPhoneAssistant", text));
        } catch (Throwable t) {
            Log.w(TAG, "Cannot set app clipboard", t);
            return false;
        }
        if (sleepCancellable(120)) {
            return false;
        }
        if (allowA11y && TextInputAccessibilityService.isConnected()
                && TextInputAccessibilityService.pasteFocused()) {
            return true;
        }
        IPrivilegedWorker worker = currentWorker();
        if (worker == null) {
            return false;
        }
        try {
            if (!worker.keyPress(KeyEvent.KEYCODE_PASTE)) {
                return false;
            }
        } catch (RemoteException | RuntimeException e) {
            onRemoteCallFailed("keyPress(KEYCODE_PASTE)", e);
            return false;
        }
        return !sleepCancellable(80) && !mAborted.get();
    }

    // ------------------------------------------------------------------
    // PrivilegedBackend: UI tree
    // ------------------------------------------------------------------

    @Override
    public String dumpUiTree(int displayId) {
        int id = displayId < 0 ? Display.DEFAULT_DISPLAY : displayId;
        // Prefer the app-process accessibility service: the worker process has
        // no accessibility connection, so its dump is always empty.
        if (TextInputAccessibilityService.isConnected()) {
            try {
                return TextInputAccessibilityService.dumpUiTree(id);
            } catch (Throwable t) {
                Log.w(TAG, "App-process dumpUiTree failed", t);
            }
        }
        IPrivilegedWorker worker = currentWorker();
        if (worker != null) {
            try {
                String json = worker.dumpUiTree(displayId);
                if (json != null) {
                    return json;
                }
            } catch (RemoteException | RuntimeException e) {
                onRemoteCallFailed("dumpUiTree", e);
            }
        }
        return UiTreeJson.empty(id);
    }

    private boolean sleepCancellable(long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (!mAborted.get()) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return false;
            }
            try {
                Thread.sleep(Math.min(remaining, 25));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return mAborted.get();
            }
        }
        return true;
    }
}
