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
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Headless accessibility service used for two on-demand operations:
 * <ul>
 *   <li>inserting text into the focused field through the platform's native
 *       accessibility API ({@link AccessibilityNodeInfo#ACTION_SET_TEXT} /
 *       {@link AccessibilityNodeInfo#ACTION_PASTE}), instead of synthesising a
 *       Ctrl+V key combination;</li>
 *   <li>dumping a compact JSON snapshot of the visible UI tree for a display
 *       ({@link #dumpUiTree(int)}, WP2 Step 2.1).</li>
 * </ul>
 *
 * <p>Because this app is a platform-signed system app it can enable its own
 * accessibility service by writing the secure settings (WRITE_SECURE_SETTINGS);
 * the user can still see and disable it under Settings -> Accessibility.
 */
public class TextInputAccessibilityService extends AccessibilityService {
    private static final String TAG = "AIPhoneAssistant.A11yText";

    /** Hard cap on the number of nodes visited per dump (matches output cap). */
    private static final int UI_TREE_MAX_VISITED = UiTreeJson.MAX_NODES;
    /** Hard cap on children fetched per node (keeps wide lists bounded). */
    private static final int UI_TREE_MAX_CHILDREN_PER_NODE = 60;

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

    // ------------------------------------------------------------------
    // UI tree dump (WP2 Step 2.1)
    // ------------------------------------------------------------------

    /**
     * Dump the accessibility UI tree of {@code displayId} as compact JSON.
     *
     * <p>Uses the public SDK window APIs for the default display
     * ({@code getWindows()} first, then {@code getRootInActiveWindow()}) and
     * only falls back to {@code getWindowsOnAllDisplays()} (API 33+, and not
     * available on every standalone build) for non-default displays or when
     * the public path yields nothing. Returns an empty-nodes JSON string when
     * the service is not connected or the display has no readable windows.
     */
    public static String dumpUiTree(int displayId) {
        // Convention: negative displayId means the primary/default display.
        if (displayId < 0) {
            displayId = Display.DEFAULT_DISPLAY;
        }
        TextInputAccessibilityService service = sInstance;
        if (service == null) {
            Log.w(TAG, "dumpUiTree: accessibility service not connected");
            return UiTreeJson.empty(displayId);
        }
        int width = 0;
        int height = 0;
        try {
            DisplayManager displayManager = service.getSystemService(DisplayManager.class);
            Display display = displayManager != null ? displayManager.getDisplay(displayId) : null;
            if (display != null) {
                Point size = new Point();
                display.getRealSize(size);
                width = size.x;
                height = size.y;
            }
        } catch (Exception e) {
            Log.w(TAG, "dumpUiTree: display lookup failed for " + displayId, e);
        }

        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            collectWindowRoots(service, displayId, roots);
        } catch (Exception e) {
            Log.w(TAG, "dumpUiTree: failed to enumerate windows for " + displayId, e);
        }
        try {
            List<UiTreeJson.UiNode> nodes = new ArrayList<>();
            int[] visited = {0};
            for (AccessibilityNodeInfo root : roots) {
                collectUiNodes(root, 0, nodes, visited);
            }
            return UiTreeJson.build(displayId, width, height, nodes);
        } catch (Throwable t) {
            Log.w(TAG, "dumpUiTree: failed to collect nodes for " + displayId, t);
            return UiTreeJson.empty(displayId);
        } finally {
            for (AccessibilityNodeInfo root : roots) {
                recycleQuietly(root);
            }
        }
    }

    /**
     * Collect the root node of every readable window on {@code displayId}.
     * Caller owns the returned roots and must recycle each exactly once.
     */
    private static void collectWindowRoots(TextInputAccessibilityService service,
            int displayId, List<AccessibilityNodeInfo> roots) {
        List<AccessibilityWindowInfo> windows = null;
        if (displayId == Display.DEFAULT_DISPLAY) {
            // Public SDK path first: getWindows() works on all API levels.
            try {
                windows = service.getWindows();
            } catch (Exception e) {
                Log.w(TAG, "dumpUiTree: getWindows() failed", e);
            }
        }
        if (windows == null || windows.isEmpty()) {
            // getWindowsOnAllDisplays() is API 33+ and may be unavailable or
            // denied in standalone builds: guard with Throwable (NoSuchMethodError).
            try {
                SparseArray<List<AccessibilityWindowInfo>> all =
                        service.getWindowsOnAllDisplays();
                if (all != null) {
                    windows = all.get(displayId);
                }
            } catch (Throwable t) {
                Log.w(TAG, "dumpUiTree: getWindowsOnAllDisplays() unavailable", t);
            }
        }
        if ((windows == null || windows.isEmpty()) && displayId == Display.DEFAULT_DISPLAY) {
            // Last public fallback for the active display.
            AccessibilityNodeInfo root = null;
            try {
                root = service.getRootInActiveWindow();
            } catch (Exception e) {
                Log.w(TAG, "dumpUiTree: getRootInActiveWindow() failed", e);
            }
            if (root != null) {
                roots.add(root);
            }
            return;
        }
        if (windows == null) {
            return;
        }
        for (AccessibilityWindowInfo window : windows) {
            if (window == null) {
                continue;
            }
            AccessibilityNodeInfo root = null;
            try {
                root = window.getRoot();
            } catch (Exception e) {
                Log.w(TAG, "dumpUiTree: window.getRoot() failed", e);
            }
            if (root != null) {
                roots.add(root);
            }
        }
    }

    /**
     * Depth-first (pre-order) walk of one root. The caller owns {@code node}
     * (root or parent's child list) and recycles it; children fetched here are
     * recycled exactly once in the finally block.
     */
    private static void collectUiNodes(AccessibilityNodeInfo node, int depth,
            List<UiTreeJson.UiNode> out, int[] visited) {
        if (node == null || depth > UiTreeJson.MAX_DEPTH || visited[0] >= UI_TREE_MAX_VISITED) {
            return;
        }
        visited[0]++;
        List<AccessibilityNodeInfo> children = new ArrayList<>();
        try {
            boolean visible = safeIsVisible(node);
            boolean clickable = safeIsClickable(node);
            boolean editable = safeIsEditable(node);
            boolean scrollable = safeIsScrollable(node);
            boolean enabled = safeIsEnabled(node);
            String text = charSequenceToString(node.getText());
            String desc = charSequenceToString(node.getContentDescription());
            String className = charSequenceToString(node.getClassName());
            Rect bounds = new Rect();
            try {
                node.getBoundsInScreen(bounds);
            } catch (Exception e) {
                bounds.setEmpty();
            }

            // Fetch a bounded slice of children; they also feed the
            // "enabled container with actionable child" keep rule.
            int childCount = 0;
            try {
                childCount = node.getChildCount();
            } catch (Exception e) {
                childCount = 0;
            }
            int budget = UI_TREE_MAX_VISITED - visited[0];
            int take = Math.min(Math.min(childCount, UI_TREE_MAX_CHILDREN_PER_NODE),
                    Math.max(0, budget));
            boolean hasActionableChild = false;
            for (int i = 0; i < take; i++) {
                AccessibilityNodeInfo child = null;
                try {
                    child = node.getChild(i);
                } catch (Exception e) {
                    child = null;
                }
                if (child == null) {
                    continue;
                }
                children.add(child);
                if (safeIsClickable(child) || safeIsEditable(child) || safeIsScrollable(child)) {
                    hasActionableChild = true;
                }
            }

            if (UiTreeJson.shouldKeep(visible, enabled, text, desc, clickable, editable,
                    scrollable, hasActionableChild)) {
                out.add(new UiTreeJson.UiNode(text, desc, className,
                        bounds.left, bounds.top, bounds.right, bounds.bottom,
                        clickable, editable, scrollable));
            }

            if (depth < UiTreeJson.MAX_DEPTH) {
                for (AccessibilityNodeInfo child : children) {
                    collectUiNodes(child, depth + 1, out, visited);
                }
            }
        } finally {
            for (AccessibilityNodeInfo child : children) {
                recycleQuietly(child);
            }
        }
    }

    private static String charSequenceToString(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static boolean safeIsVisible(AccessibilityNodeInfo node) {
        try {
            return node.isVisibleToUser();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean safeIsClickable(AccessibilityNodeInfo node) {
        try {
            return node.isClickable();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean safeIsEditable(AccessibilityNodeInfo node) {
        try {
            return node.isEditable();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean safeIsScrollable(AccessibilityNodeInfo node) {
        try {
            return node.isScrollable();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean safeIsEnabled(AccessibilityNodeInfo node) {
        try {
            return node.isEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    private static void recycleQuietly(AccessibilityNodeInfo node) {
        if (node == null) {
            return;
        }
        try {
            node.recycle();
        } catch (Exception ignored) {
            // Best-effort recycle.
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        // Enable interactive-window retrieval so dumpUiTree() can enumerate
        // every window on the display (getWindows()/getWindowsOnAllDisplays()).
        // Set here rather than in res/xml so existing installs pick it up.
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                setServiceInfo(info);
            }
        } catch (Exception e) {
            Log.w(TAG, "Cannot enable interactive-window retrieval", e);
        }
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
