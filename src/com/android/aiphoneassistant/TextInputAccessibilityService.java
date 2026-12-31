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

import android.accessibilityservice.AccessibilityService;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;

/**
 * Headless accessibility service used ONLY to insert text into the focused
 * field through the platform's native accessibility API
 * ({@link AccessibilityNodeInfo#ACTION_SET_TEXT} / {@link AccessibilityNodeInfo#ACTION_PASTE}),
 * instead of synthesising a Ctrl+V key combination.
 *
 * <p>Because this app is a platform-signed system app it can enable its own
 * accessibility service by writing the secure settings (WRITE_SECURE_SETTINGS);
 * the user can still see and disable it under Settings -> Accessibility.
 */
public class TextInputAccessibilityService extends AccessibilityService {
    private static final String TAG = "AIPhoneAssistant.A11yText";

    private static volatile TextInputAccessibilityService sInstance;

    /** Called by the input injector before using the service. */
    public static boolean isConnected() {
        return sInstance != null;
    }

    /**
     * Enable this accessibility service (idempotent). Safe to call often; a
     * SecurityException just means the caller lacks WRITE_SECURE_SETTINGS.
     */
    public static void ensureEnabled(android.content.Context context) {
        try {
            android.content.ComponentName target = new android.content.ComponentName(context,
                    TextInputAccessibilityService.class);
            String component = target.flattenToString();
            android.content.ContentResolver cr = context.getContentResolver();
            String current = Settings.Secure.getString(cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (current == null) {
                current = "";
            }
            boolean alreadyEnabled = false;
            for (String entry : current.split(":")) {
                if (entry == null || entry.isEmpty()) {
                    continue;
                }
                android.content.ComponentName existing =
                        android.content.ComponentName.unflattenFromString(entry);
                if (target.equals(existing)) {
                    alreadyEnabled = true;
                    break;
                }
            }
            if (!alreadyEnabled) {
                String updated = current.isEmpty() ? component : current + ":" + component;
                Settings.Secure.putString(cr,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
        } catch (Exception e) {
            Log.w(TAG, "Cannot enable the text accessibility service", e);
        }
    }

    /** Replace the focused editable field's text. Returns false when unsupported. */
    public static boolean setFocusedText(String text) {
        AccessibilityNodeInfo node = focusedEditable();
        if (node == null) {
            return false;
        }
        try {
            Bundle args = new Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Exception e) {
            Log.w(TAG, "ACTION_SET_TEXT failed", e);
            return false;
        } finally {
            node.recycle();
        }
    }

    /** Paste the current clipboard into the focused editable field (native action). */
    public static boolean pasteFocused() {
        AccessibilityNodeInfo node = focusedEditable();
        if (node == null) {
            return false;
        }
        try {
            return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        } catch (Exception e) {
            Log.w(TAG, "ACTION_PASTE failed", e);
            return false;
        } finally {
            node.recycle();
        }
    }

    /** Focused editable node, or the first editable node found in the tree. */
    private static AccessibilityNodeInfo focusedEditable() {
        TextInputAccessibilityService service = sInstance;
        if (service == null) {
            return null;
        }
        AccessibilityNodeInfo root;
        try {
            root = service.getRootInActiveWindow();
        } catch (Exception e) {
            return null;
        }
        if (root == null) {
            return null;
        }
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused != null && focused.isEditable()) {
            root.recycle();
            return focused;
        }
        if (focused != null) {
            focused.recycle();
        }
        AccessibilityNodeInfo editable = findEditable(root);
        if (editable != root) {
            root.recycle();
        }
        return editable;
    }

    /** Breadth-first search for the first editable node (bounded). */
    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 300) {
            AccessibilityNodeInfo node = queue.poll();
            visited++;
            if (node.isEditable()) {
                // Recycle the rest of the queue to avoid leaks.
                for (AccessibilityNodeInfo queued : queue) {
                    queued.recycle();
                }
                return node;
            }
            int children = node.getChildCount();
            for (int i = 0; i < children; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.add(child);
                }
            }
            if (node != root) {
                node.recycle();
            }
        }
        for (AccessibilityNodeInfo queued : queue) {
            queued.recycle();
        }
        return null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "Text accessibility service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Not used: we only perform on-demand actions.
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        Log.i(TAG, "Text accessibility service destroyed");
        super.onDestroy();
    }
}
