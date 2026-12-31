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
import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.KeyCharacterMap;
import android.view.MotionEvent;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Input injection via the platform InputManager API.
 *
 * Built with platform_apis: true, so {@link InputManager#injectInputEvent} is
 * called directly (the framework enforces the INJECT_EVENTS permission, which
 * this app holds via the privapp-permissions XML).
 *
 * Note: all execute* methods block (they sleep between injected events), so
 * they must be called from a background thread, never the UI thread.
 */
public class InputInjectionService {
    private static final String TAG = "AIPhoneAssistant.Input";

    private final AIPhoneAssistantService mParentService;
    private InputManager mInputManager;

    // Key names accepted from LLM responses, e.g. {"action":"key_press","key":"BACK"}
    private static final Map<String, Integer> KEY_NAMES = buildKeyNames();

    private float mLastTouchX;
    private float mLastTouchY;
    private long mLastTouchTime;

    // Set by the service when the user interrupts the task: gestures in
    // progress are wound up as soon as possible (always still sending the
    // closing ACTION_UP so no touch stays stuck down).
    private volatile boolean mAborted = false;

    public InputInjectionService(AIPhoneAssistantService parent) {
        mParentService = parent;
        initialize();
    }

    /** Request that the gesture currently in progress is wound up. */
    public void setAborted(boolean aborted) {
        mAborted = aborted;
    }

    public boolean isAborted() {
        return mAborted;
    }

    private void initialize() {
        Log.i(TAG, "Initializing InputInjectionService");
        try {
            mInputManager = InputManager.getInstance();
            Log.i(TAG, "InputInjectionService initialized successfully");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize InputInjectionService", e);
        }
    }

    /**
     * Resolve a key name like "back", "BACK" or "KEYCODE_BACK" to a keycode.
     * Returns 0 when unknown.
     */
    public static int keyNameToKeyCode(String name) {
        if (name == null) {
            return 0;
        }
        String normalized = name.trim().toUpperCase(Locale.US);
        if (normalized.startsWith("KEYCODE_")) {
            normalized = normalized.substring("KEYCODE_".length());
        }
        Integer code = KEY_NAMES.get(normalized);
        return code != null ? code : 0;
    }

    private static Map<String, Integer> buildKeyNames() {
        Map<String, Integer> map = new HashMap<>();
        map.put("BACK", KeyEvent.KEYCODE_BACK);
        map.put("ESCAPE", KeyEvent.KEYCODE_BACK); // convenience alias
        map.put("HOME", KeyEvent.KEYCODE_HOME);
        map.put("APP_SWITCH", KeyEvent.KEYCODE_APP_SWITCH);
        map.put("RECENTS", KeyEvent.KEYCODE_APP_SWITCH);
        map.put("ENTER", KeyEvent.KEYCODE_ENTER);
        map.put("DPAD_CENTER", KeyEvent.KEYCODE_DPAD_CENTER);
        map.put("DEL", KeyEvent.KEYCODE_DEL);
        map.put("DELETE", KeyEvent.KEYCODE_DEL);
        map.put("BACKSPACE", KeyEvent.KEYCODE_DEL);
        map.put("SPACE", KeyEvent.KEYCODE_SPACE);
        map.put("TAB", KeyEvent.KEYCODE_TAB);
        map.put("DPAD_UP", KeyEvent.KEYCODE_DPAD_UP);
        map.put("DPAD_DOWN", KeyEvent.KEYCODE_DPAD_DOWN);
        map.put("DPAD_LEFT", KeyEvent.KEYCODE_DPAD_LEFT);
        map.put("DPAD_RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT);
        map.put("MEDIA_PLAY_PAUSE", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        map.put("MEDIA_NEXT", KeyEvent.KEYCODE_MEDIA_NEXT);
        map.put("MEDIA_PREVIOUS", KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        map.put("MEDIA_STOP", KeyEvent.KEYCODE_MEDIA_STOP);
        map.put("PLAY_PAUSE", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        map.put("NEXT", KeyEvent.KEYCODE_MEDIA_NEXT);
        map.put("PREVIOUS", KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        map.put("VOLUME_UP", KeyEvent.KEYCODE_VOLUME_UP);
        map.put("VOLUME_DOWN", KeyEvent.KEYCODE_VOLUME_DOWN);
        map.put("VOLUME_MUTE", KeyEvent.KEYCODE_VOLUME_MUTE);
        map.put("MUTE", KeyEvent.KEYCODE_VOLUME_MUTE);
        map.put("POWER", KeyEvent.KEYCODE_POWER);
        map.put("MENU", KeyEvent.KEYCODE_MENU);
        map.put("NOTIFICATION", KeyEvent.KEYCODE_NOTIFICATION);
        map.put("SEARCH", KeyEvent.KEYCODE_SEARCH);
        map.put("CAMERA", KeyEvent.KEYCODE_CAMERA);
        return map;
    }

    /**
     * Execute an input action from the LLM response. NONE is a no-op, WAIT
     * simply sleeps so the screen can settle before the next analysis.
     * Returns false when the gesture was aborted mid-way by the user
     * interrupt (the gesture is always closed with a final ACTION_UP).
     */
    public boolean executeAction(InputAction action) {
        if (action == null || mAborted) {
            return false;
        }

        switch (action.type) {
            case TAP:
                tap(action.x, action.y);
                break;
            case SWIPE:
                return swipe(action.x, action.y, action.endX, action.endY, action.durationMs);
            case LONG_PRESS:
                longPress(action.x, action.y, action.durationMs);
                break;
            case DOUBLE_TAP:
                doubleTap(action.x, action.y);
                break;
            case DRAG:
                return drag(action.x, action.y, action.endX, action.endY, action.durationMs);
            case KEY_PRESS:
                keyPress(action.keyCode);
                break;
            case TEXT_INPUT:
                textInput(action.text);
                break;
            case SCROLL:
                scroll(action.x, action.y, action.deltaY);
                break;
            case WAIT:
                Log.i(TAG, "Waiting " + action.durationMs + "ms for screen to settle");
                sleepCancellable(action.durationMs);
                break;
            case NONE:
            default:
                Log.d(TAG, "No-op action: " + action.type);
                break;
        }
        return !mAborted;
    }

    private void injectMotionEvent(int action, float x, float y, long downTime) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(downTime, now, action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        injectInputEvent(event);
        event.recycle();
    }

    private void injectKeyEvent(int action, int keyCode, long downTime) {
        injectKeyEvent(action, keyCode, downTime, 0);
    }

    private void injectKeyEvent(int action, int keyCode, long downTime, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(downTime, now, action, keyCode, 0, metaState, 0, 0,
                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        injectInputEvent(event);
    }

    private void injectInputEvent(android.view.InputEvent event) {
        if (mInputManager == null) {
            Log.e(TAG, "Input injection not available");
            return;
        }
        try {
            mInputManager.injectInputEvent(event,
                    InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (SecurityException e) {
            Log.e(TAG, "Not allowed to inject input - check INJECT_EVENTS grant", e);
        } catch (Exception e) {
            Log.e(TAG, "Failed to inject input event", e);
        }
    }

    /** Tap at the given screen coordinates. */
    public void tap(float x, float y) {
        Log.i(TAG, "Tapping at (" + x + ", " + y + ")");
        long downTime = SystemClock.uptimeMillis();
        injectMotionEvent(MotionEvent.ACTION_DOWN, x, y, downTime);
        sleepCancellable(50);
        injectMotionEvent(MotionEvent.ACTION_UP, x, y, downTime);
        mLastTouchX = x;
        mLastTouchY = y;
        mLastTouchTime = downTime;
    }

    /**
     * Swipe gesture. When the abort flag is raised mid-gesture the swipe is
     * wound up early, but the closing ACTION_UP is always injected so the
     * system never keeps a touch stuck down.
     *
     * @return false when the gesture was aborted mid-way
     */
    public boolean swipe(float startX, float startY, float endX, float endY, long durationMs) {
        Log.i(TAG, "Swiping from (" + startX + ", " + startY + ") to (" + endX + ", " + endY + ")");
        long downTime = SystemClock.uptimeMillis();
        long steps = Math.max(1, durationMs / 50);
        float dx = (endX - startX) / steps;
        float dy = (endY - startY) / steps;
        float curX = startX;
        float curY = startY;

        injectMotionEvent(MotionEvent.ACTION_DOWN, startX, startY, downTime);
        boolean aborted = false;
        for (int i = 1; i <= steps; i++) {
            if (sleepCancellable(50)) {
                aborted = true;
                break;
            }
            curX = startX + dx * i;
            curY = startY + dy * i;
            injectMotionEvent(MotionEvent.ACTION_MOVE, curX, curY, downTime);
        }
        float releaseX = aborted ? curX : endX;
        float releaseY = aborted ? curY : endY;
        injectMotionEvent(MotionEvent.ACTION_UP, releaseX, releaseY, downTime);
        mLastTouchX = releaseX;
        mLastTouchY = releaseY;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /**
     * Drag with a hold: press at the start point, move to the end point over
     * {@code durationMs}, keep holding there for a moment, then release. This
     * is the gesture 3D games expect from a virtual joystick: a plain quick
     * swipe only looks like a camera flick, while the hold actually makes the
     * character run. Also useful for drag-and-drop.
     */
    public boolean drag(float startX, float startY, float endX, float endY, long durationMs) {
        Log.i(TAG, "Dragging (hold) from (" + startX + ", " + startY + ") to ("
                + endX + ", " + endY + ") over " + durationMs + "ms");
        long downTime = SystemClock.uptimeMillis();
        long moveMs = Math.max(120, Math.min(durationMs, 2000));
        long steps = Math.max(2, moveMs / 40);
        float dx = (endX - startX) / steps;
        float dy = (endY - startY) / steps;
        float curX = startX;
        float curY = startY;
        injectMotionEvent(MotionEvent.ACTION_DOWN, startX, startY, downTime);
        boolean aborted = false;
        for (int i = 1; i <= steps; i++) {
            if (sleepCancellable(40)) {
                aborted = true;
                break;
            }
            curX = startX + dx * i;
            curY = startY + dy * i;
            injectMotionEvent(MotionEvent.ACTION_MOVE, curX, curY, downTime);
        }
        if (!aborted && sleepCancellable(350)) {
            // Keep it pressed at the destination so the game keeps running /
            // keeps the drag selected, then release.
            aborted = true;
        }
        float releaseX = aborted ? curX : endX;
        float releaseY = aborted ? curY : endY;
        injectMotionEvent(MotionEvent.ACTION_UP, releaseX, releaseY, downTime);
        mLastTouchX = releaseX;
        mLastTouchY = releaseY;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /** Long press. */
    public void longPress(float x, float y, long durationMs) {
        Log.i(TAG, "Long press at (" + x + ", " + y + ") for " + durationMs + "ms");
        long downTime = SystemClock.uptimeMillis();
        injectMotionEvent(MotionEvent.ACTION_DOWN, x, y, downTime);
        sleepCancellable(durationMs);
        injectMotionEvent(MotionEvent.ACTION_UP, x, y, downTime);
        mLastTouchX = x;
        mLastTouchY = y;
        mLastTouchTime = downTime;
    }

    /** Double tap: two taps 120 ms apart. */
    public void doubleTap(float x, float y) {
        Log.i(TAG, "Double tapping at (" + x + ", " + y + ")");
        tap(x, y);
        if (sleepCancellable(120) || mAborted) {
            return;
        }
        tap(x, y);
    }

    /** Press a key. */
    public void keyPress(int keyCode) {
        Log.i(TAG, "Pressing key code: " + keyCode);
        long downTime = SystemClock.uptimeMillis();
        injectKeyEvent(KeyEvent.ACTION_DOWN, keyCode, downTime);
        sleepCancellable(50);
        injectKeyEvent(KeyEvent.ACTION_UP, keyCode, downTime);
    }

    /**
     * Type text into the focused field.
     *
     * Tries the accessibility API ({@code ACTION_SET_TEXT}, then clipboard +
     * {@code ACTION_PASTE}) first so Unicode and CJK text work regardless of
     * the active IME, then falls back to clipboard + {@code KEYCODE_PASTE},
     * and finally {@link KeyCharacterMap} for ASCII-only legacy input.
     */
    public void textInput(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Log.i(TAG, "Inputting text of length " + text.length());
        // Native accessibility path for ALL text, ASCII included: the old
        // KeyCharacterMap route loses characters when a third-party IME (e.g.
        // a Chinese keyboard) consumes the injected key events.
        TextInputAccessibilityService.ensureEnabled(mParentService);
        if (TextInputAccessibilityService.isConnected()) {
            if (TextInputAccessibilityService.setFocusedText(text)) {
                Log.i(TAG, "Text set through accessibility ACTION_SET_TEXT");
                return;
            }
            if (mAborted) {
                return;
            }
            // Fallback 2: clipboard + accessibility ACTION_PASTE (native action).
            if (pasteViaClipboard(text)) {
                Log.i(TAG, "Text pasted through accessibility ACTION_PASTE");
                return;
            }
            if (mAborted) {
                return;
            }
        } else {
            Log.w(TAG, "Text accessibility service not connected yet; skipping "
                    + "ACTION_SET_TEXT / ACTION_PASTE");
        }
        // Fallback 3: clipboard + the dedicated KEYCODE_PASTE key.
        if (keycodePasteFromClipboard(text)) {
            Log.i(TAG, "Text pasted through KEYCODE_PASTE");
            return;
        }
        if (mAborted) {
            return;
        }
        Log.w(TAG, "All native text input paths failed; "
                + "falling back to KeyCharacterMap (ASCII only)");
        try {
            KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
            KeyEvent[] events = kcm.getEvents(text.toCharArray());
            if (events != null) {
                for (KeyEvent event : events) {
                    if (mAborted) {
                        return;
                    }
                    injectInputEvent(event);
                    if (sleepCancellable(20)) {
                        return;
                    }
                }
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "KeyCharacterMap typing failed, falling back to simple mapping", e);
        }
        // Fallback: basic A-Z, 0-9, space, enter
        for (char c : text.toCharArray()) {
            if (mAborted) {
                return;
            }
            int keyCode = getKeyCodeForChar(c);
            if (keyCode != 0) {
                keyPress(keyCode);
                if (sleepCancellable(30)) {
                    return;
                }
            }
        }
    }

    /** Scroll vertically at the given position. Negative deltaY scrolls up. */
    public void scroll(float x, float y, float deltaY) {
        Log.i(TAG, "Scrolling at (" + x + ", " + y + ") by " + deltaY);
        long downTime = SystemClock.uptimeMillis();
        float endY = y + deltaY;
        injectMotionEvent(MotionEvent.ACTION_DOWN, x, y, downTime);
        sleepCancellable(50);
        injectMotionEvent(MotionEvent.ACTION_MOVE, x, y + deltaY / 2, downTime);
        sleepCancellable(50);
        injectMotionEvent(MotionEvent.ACTION_MOVE, x, endY, downTime);
        sleepCancellable(50);
        injectMotionEvent(MotionEvent.ACTION_UP, x, endY, downTime);
        mLastTouchX = x;
        mLastTouchY = endY;
        mLastTouchTime = downTime;
    }

    /**
     * Put the text on the clipboard and ask the focused editable view to paste
     * it through the accessibility ACTION_PASTE action. This is the native
     * fallback for fields that reject ACTION_SET_TEXT: no synthetic Ctrl+V keys.
     */
    private boolean pasteViaClipboard(String text) {
        try {
            ClipboardManager clipboard = (ClipboardManager)
                    mParentService.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                Log.w(TAG, "No ClipboardManager");
                return false;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AIPhoneAssistant", text));
            if (sleepCancellable(120)) {
                return false;
            }
            if (TextInputAccessibilityService.pasteFocused()) {
                Log.i(TAG, "Pasted " + text.length() + " chars through ACTION_PASTE");
                return true;
            }
            Log.w(TAG, "ACTION_PASTE was rejected by the focused field");
            return false;
        } catch (Exception e) {
            Log.w(TAG, "Clipboard paste failed", e);
            return false;
        }
    }

    /** Last-resort paste: clipboard + the platform KEYCODE_PASTE key. */
    private boolean keycodePasteFromClipboard(String text) {
        try {
            ClipboardManager clipboard = (ClipboardManager)
                    mParentService.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                Log.w(TAG, "No ClipboardManager for KEYCODE_PASTE");
                return false;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AIPhoneAssistant", text));
            if (sleepCancellable(120)) {
                return false;
            }
            long t = SystemClock.uptimeMillis();
            injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PASTE, t);
            boolean aborted = sleepCancellable(40);
            injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PASTE, t);
            if (aborted || sleepCancellable(80) || mAborted) {
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "KEYCODE_PASTE failed", e);
            return false;
        }
    }

    private int getKeyCodeForChar(char c) {
        if (c >= 'a' && c <= 'z') {
            return KeyEvent.KEYCODE_A + (c - 'a');
        }
        if (c >= 'A' && c <= 'Z') {
            // Same physical key; real typing needs shift, not handled in the fallback.
            return KeyEvent.KEYCODE_A + (c - 'A');
        }
        if (c >= '0' && c <= '9') {
            return KeyEvent.KEYCODE_0 + (c - '0');
        }
        if (c == ' ') {
            return KeyEvent.KEYCODE_SPACE;
        }
        if (c == '\n') {
            return KeyEvent.KEYCODE_ENTER;
        }
        return 0;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Like {@link #sleep(long)} but wakes up early when the abort flag is set
     * or the thread is interrupted.
     *
     * @return true when the wait was cut short by the abort flag
     */
    private boolean sleepCancellable(long ms) {
        long deadline = SystemClock.uptimeMillis() + ms;
        while (!mAborted) {
            long remaining = deadline - SystemClock.uptimeMillis();
            if (remaining <= 0) {
                return false;
            }
            try {
                Thread.sleep(Math.min(remaining, 25));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return mAborted;
            }
        }
        return true;
    }

    public float getLastTouchX() {
        return mLastTouchX;
    }

    public float getLastTouchY() {
        return mLastTouchY;
    }

    public void release() {
        Log.i(TAG, "Releasing InputInjectionService");
        mInputManager = null;
    }

    /** Input action types. */
    public enum ActionType {
        TAP,
        SWIPE,
        LONG_PRESS,
        /** Press, move while holding, keep holding, release (virtual joystick). */
        DRAG,
        KEY_PRESS,
        TEXT_INPUT,
        SCROLL,
        DOUBLE_TAP,
        PINCH,
        WAIT,
        NONE,
        /** Open a URI deep link with ACTION_VIEW. */
        OPEN_URI,
        /** Pull down the notification shade. */
        EXPAND_NOTIFICATIONS,
        /** Pull down the quick-settings shade. */
        EXPAND_QUICK_SETTINGS,
        /** Launch an installed app (optionally at a deep-link URI). */
        OPEN_APP,
        /** Launch one of an app's launcher shortcuts (e.g. Bilibili "search"). */
        OPEN_SHORTCUT,
        /** Enumerate installed apps and their entry points. Not an injection. */
        LIST_APPS
    }

    /** Represents an input action to be executed. */
    public static class InputAction {
        public ActionType type;
        public float x;
        public float y;
        public float endX;
        public float endY;
        public long durationMs;
        public int keyCode;
        public String text;
        public float deltaY;
        /** {@link ActionType#OPEN_APP}: display name or package name. */
        public String app;
        /** {@link ActionType#OPEN_URI} / {@link ActionType#OPEN_APP}: URI to open. */
        public String uri;
        /** {@link ActionType#OPEN_SHORTCUT}: shortcut id or visible label. */
        public String shortcut;
        /** {@link ActionType#LIST_APPS}: filter, empty = launchable apps only. */
        public String query;

        public static InputAction tap(float x, float y) {
            InputAction action = new InputAction();
            action.type = ActionType.TAP;
            action.x = x;
            action.y = y;
            return action;
        }

        public static InputAction swipe(float startX, float startY, float endX, float endY,
                long durationMs) {
            InputAction action = new InputAction();
            action.type = ActionType.SWIPE;
            action.x = startX;
            action.y = startY;
            action.endX = endX;
            action.endY = endY;
            action.durationMs = durationMs;
            return action;
        }

        public static InputAction drag(float startX, float startY, float endX, float endY,
                long durationMs) {
            InputAction action = new InputAction();
            action.type = ActionType.DRAG;
            action.x = startX;
            action.y = startY;
            action.endX = endX;
            action.endY = endY;
            action.durationMs = durationMs;
            return action;
        }

        public static InputAction longPress(float x, float y, long durationMs) {
            InputAction action = new InputAction();
            action.type = ActionType.LONG_PRESS;
            action.x = x;
            action.y = y;
            action.durationMs = durationMs;
            return action;
        }

        public static InputAction keyPress(int keyCode) {
            InputAction action = new InputAction();
            action.type = ActionType.KEY_PRESS;
            action.keyCode = keyCode;
            return action;
        }

        public static InputAction textInput(String text) {
            InputAction action = new InputAction();
            action.type = ActionType.TEXT_INPUT;
            action.text = text;
            return action;
        }

        public static InputAction scroll(float x, float y, float deltaY) {
            InputAction action = new InputAction();
            action.type = ActionType.SCROLL;
            action.x = x;
            action.y = y;
            action.deltaY = deltaY;
            return action;
        }

        public static InputAction waitAction(long durationMs) {
            InputAction action = new InputAction();
            action.type = ActionType.WAIT;
            action.durationMs = Math.min(Math.max(durationMs, 100), 5000);
            return action;
        }

        public static InputAction openUri(String uri) {
            InputAction action = new InputAction();
            action.type = ActionType.OPEN_URI;
            action.uri = uri;
            return action;
        }

        /** Launch an app by display name / package, optionally at a URI. */
        public static InputAction openApp(String app, String uri) {
            InputAction action = new InputAction();
            action.type = ActionType.OPEN_APP;
            action.app = app;
            action.uri = uri;
            return action;
        }

        public static InputAction expandNotifications() {
            InputAction action = new InputAction();
            action.type = ActionType.EXPAND_NOTIFICATIONS;
            return action;
        }

        public static InputAction expandQuickSettings() {
            InputAction action = new InputAction();
            action.type = ActionType.EXPAND_QUICK_SETTINGS;
            return action;
        }

        public static InputAction doubleTap(float x, float y) {
            InputAction action = new InputAction();
            action.type = ActionType.DOUBLE_TAP;
            action.x = x;
            action.y = y;
            return action;
        }

        /** Ask the device which apps are installed and how they can be entered. */
        public static InputAction openShortcut(String app, String shortcut) {
            InputAction action = new InputAction();
            action.type = ActionType.OPEN_SHORTCUT;
            action.app = app;
            action.shortcut = shortcut;
            return action;
        }

        public static InputAction listApps(String query) {
            InputAction action = new InputAction();
            action.type = ActionType.LIST_APPS;
            action.query = query;
            return action;
        }

        /**
         * Representative screen point for this action, used to position the overlay
         * marker at the location of injection. For tap/long-press this is the touch
         * point; for swipe/scroll it is the gesture start point. Returns null for
         * actions without a screen position.
         */
        public android.graphics.PointF getPrimaryPoint() {
            switch (type) {
                case TAP:
                case DOUBLE_TAP:
                case LONG_PRESS:
                case SWIPE:
                case DRAG:
                case SCROLL:
                    return new android.graphics.PointF(x, y);
                default:
                    return null;
            }
        }
    }
}
