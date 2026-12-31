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

import android.view.KeyEvent;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Input injection facade over the platform InputManager API.
 *
 * <p>WP2 Step 2.1 moved the injection implementation into
 * {@link PrivilegedWorkerCore} so System mode and the future worker processes
 * share one abort-aware implementation. This class keeps the public API used by
 * the rest of the app: {@link InputAction}/{@link ActionType} (parsed by
 * {@code LLMClientService}), {@link #keyNameToKeyCode(String)}, and the
 * gesture methods, all delegating to a {@link PrivilegedWorkerCore}.
 *
 * <p>Note: all execute / tap / swipe methods block (they sleep between injected
 * events), so they must be called from a background thread, never the UI thread.
 */
public class InputInjectionService {
    private final PrivilegedWorkerCore mCore;

    // Key names accepted from LLM responses, e.g. {"action":"key_press","key":"BACK"}
    private static final Map<String, Integer> KEY_NAMES = buildKeyNames();

    public InputInjectionService(AIPhoneAssistantService parent) {
        mCore = new PrivilegedWorkerCore(parent);
    }

    /** Request that the gesture currently in progress is wound up. */
    public void setAborted(boolean aborted) {
        mCore.setAborted(aborted);
    }

    public boolean isAborted() {
        return mCore.isAborted();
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
        return mCore.executeAction(action);
    }

    /** Tap at the given screen coordinates. */
    public void tap(float x, float y) {
        mCore.tap(x, y);
    }

    /**
     * Swipe gesture; see {@link PrivilegedWorkerCore#swipe}. Returns false when
     * the gesture was aborted mid-way.
     */
    public boolean swipe(float startX, float startY, float endX, float endY, long durationMs) {
        return mCore.swipe(startX, startY, endX, endY, durationMs);
    }

    /** Drag with a hold; see {@link PrivilegedWorkerCore#drag}. */
    public boolean drag(float startX, float startY, float endX, float endY, long durationMs) {
        return mCore.drag(startX, startY, endX, endY, durationMs);
    }

    /** Long press. */
    public void longPress(float x, float y, long durationMs) {
        mCore.longPress(x, y, durationMs);
    }

    /** Double tap: two taps 120 ms apart. */
    public void doubleTap(float x, float y) {
        mCore.doubleTap(x, y);
    }

    /** Press a key. */
    public void keyPress(int keyCode) {
        mCore.keyPress(keyCode);
    }

    /** Type text into the focused field (accessibility -> clipboard -> KCM). */
    public void textInput(String text) {
        mCore.textInput(text);
    }

    /** Scroll vertically at the given position. Negative deltaY scrolls up. */
    public void scroll(float x, float y, float deltaY) {
        mCore.scroll(x, y, deltaY);
    }

    public float getLastTouchX() {
        return mCore.getLastTouchX();
    }

    public float getLastTouchY() {
        return mCore.getLastTouchY();
    }

    public void release() {
        mCore.release();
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
