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

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java helper for WP2 Step 2.4 (hybrid screen understanding): turns the
 * compact UI-tree JSON from {@code PrivilegedBackend.dumpUiTree()} into a
 * token-bounded prompt section and resolves model {@code "node": N} actions
 * back to real screen pixels.
 *
 * <p>Kept Android-free (only org.json) so the formatting, prioritisation,
 * bounds handling and node-vs-x/y fallback can be unit-tested on a plain JVM
 * (tests/com/.../UiTreePromptTest.java).
 *
 * <p>Input schema (see {@link UiTreeJson}):
 * <pre>
 * {"displayId":N,"width":W,"height":H,"nodes":[
 *   {"i":0,"t":"text","d":"desc","c":"Button","b":[l,t,r,b],
 *    "k":true,"e":false,"s":false}, ...]}
 * </pre>
 *
 * <p>Only nodes that are actually advertised in the prompt are resolvable via
 * {@link #resolveNode(int)}. Filters out zero-area nodes and container nodes
 * with neither text nor an action; ranks clickable/editable nodes first, then
 * text nodes, then scrollable ones; keeps at most
 * {@link #MAX_PROMPT_NODES} and prints them in ascending index order. Node
 * bounds are REAL screen pixels (never image-scaled).
 */
final class UiTreePrompt {
    /** Maximum number of nodes included in one prompt section. */
    static final int MAX_PROMPT_NODES = 60;
    /** Characters kept per text / content-description in the prompt. */
    static final int MAX_PROMPT_TEXT_CHARS = 40;
    /** Header line that introduces the section in the user prompt. */
    static final String HEADER =
            "UI tree (real screen coordinates; prefer node index for tap):";

    private static final UiTreePrompt EMPTY =
            new UiTreePrompt(0, 0, 0, 0, Collections.<UiNode>emptyList());

    /** One parsed UI node. Bounds are real screen pixels. */
    static final class UiNode {
        final int index;
        final String text;
        final String desc;
        final String className;
        final int left;
        final int top;
        final int right;
        final int bottom;
        final boolean clickable;
        final boolean editable;
        final boolean scrollable;

        UiNode(int index, String text, String desc, String className, int left, int top,
                int right, int bottom, boolean clickable, boolean editable, boolean scrollable) {
            this.index = index;
            this.text = text;
            this.desc = desc;
            this.className = className;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.clickable = clickable;
            this.editable = editable;
            this.scrollable = scrollable;
        }

        int centerX() {
            return (left + right) / 2;
        }

        int centerY() {
            return (top + bottom) / 2;
        }

        boolean hasArea() {
            return right > left && bottom > top;
        }

        boolean hasText() {
            return !text.isEmpty() || !desc.isEmpty();
        }

        boolean isActionable() {
            return clickable || editable || scrollable;
        }

        /** One prompt line, e.g. {@code [0] text="Settings" class=Button bounds=[1,2][3,4]}. */
        String formatLine() {
            StringBuilder sb = new StringBuilder(96);
            sb.append('[').append(index).append(']');
            if (!text.isEmpty()) {
                sb.append(" text=\"").append(text).append('"');
            }
            if (!desc.isEmpty()) {
                sb.append(" desc=\"").append(desc).append('"');
            }
            if (!className.isEmpty()) {
                sb.append(" class=").append(className);
            }
            sb.append(" bounds=[").append(left).append(',').append(top).append("][")
                    .append(right).append(',').append(bottom).append(']');
            if (clickable) {
                sb.append(" clickable");
            }
            if (editable) {
                sb.append(" editable");
            }
            if (scrollable) {
                sb.append(" scrollable");
            }
            return sb.toString();
        }
    }

    /** Result of resolving a tap-like action's coordinates. */
    static final class ResolvedPoint {
        final float x;
        final float y;
        /** True when the point came from a prompt node's real-screen center. */
        final boolean fromNode;
        /** Resolved node index, or -1 when the x/y fallback was used. */
        final int nodeIndex;
        /** True when the reply carried a "node" field that did not resolve. */
        final boolean nodeInvalid;

        ResolvedPoint(float x, float y, boolean fromNode, int nodeIndex, boolean nodeInvalid) {
            this.x = x;
            this.y = y;
            this.fromNode = fromNode;
            this.nodeIndex = nodeIndex;
            this.nodeInvalid = nodeInvalid;
        }
    }

    private final int mDisplayId;
    private final int mWidth;
    private final int mHeight;
    private final int mParsedNodeCount;
    private final List<UiNode> mPromptNodes;
    private final Map<Integer, UiNode> mIndexMap;

    private UiTreePrompt(int displayId, int width, int height, int parsedNodeCount,
            List<UiNode> promptNodes) {
        mDisplayId = displayId;
        mWidth = width;
        mHeight = height;
        mParsedNodeCount = parsedNodeCount;
        mPromptNodes = Collections.unmodifiableList(promptNodes);
        Map<Integer, UiNode> map = new HashMap<>();
        for (UiNode node : promptNodes) {
            map.put(node.index, node);
        }
        mIndexMap = map;
    }

    /**
     * Parse a {@code dumpUiTree} JSON payload. Invalid, empty or unrecognised
     * input yields an empty prompt (never null, never throws).
     */
    static UiTreePrompt parse(String json) {
        if (json == null || json.trim().isEmpty()) {
            return EMPTY;
        }
        try {
            JSONObject root = new JSONObject(json);
            int displayId = root.optInt("displayId", 0);
            int width = root.optInt("width", 0);
            int height = root.optInt("height", 0);
            JSONArray array = root.optJSONArray("nodes");
            if (array == null || array.length() == 0) {
                return new UiTreePrompt(displayId, width, height, 0,
                        Collections.<UiNode>emptyList());
            }
            List<UiNode> candidates = new ArrayList<>();
            Set<Integer> seen = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                UiNode node = parseNode(array.optJSONObject(i), i);
                if (node == null || !seen.add(node.index)) {
                    continue;
                }
                candidates.add(node);
            }
            if (candidates.isEmpty()) {
                return new UiTreePrompt(displayId, width, height, 0,
                        Collections.<UiNode>emptyList());
            }
            List<RankedNode> ranked = new ArrayList<>(candidates.size());
            for (int i = 0; i < candidates.size(); i++) {
                ranked.add(new RankedNode(candidates.get(i), i));
            }
            // Stable priority order: clickable/editable, then text, then
            // scrollable, then original order as the tie-breaker.
            Collections.sort(ranked, new Comparator<RankedNode>() {
                @Override
                public int compare(RankedNode a, RankedNode b) {
                    int cmp = Integer.compare(priority(a.node), priority(b.node));
                    if (cmp != 0) {
                        return cmp;
                    }
                    return Integer.compare(a.order, b.order);
                }
            });
            List<UiNode> selected = new ArrayList<>(Math.min(MAX_PROMPT_NODES, ranked.size()));
            for (int i = 0; i < ranked.size() && selected.size() < MAX_PROMPT_NODES; i++) {
                selected.add(ranked.get(i).node);
            }
            // Print in tree order so node indexes read naturally.
            Collections.sort(selected, new Comparator<UiNode>() {
                @Override
                public int compare(UiNode a, UiNode b) {
                    return Integer.compare(a.index, b.index);
                }
            });
            return new UiTreePrompt(displayId, width, height, candidates.size(), selected);
        } catch (Exception e) {
            return EMPTY;
        }
    }

    private static final class RankedNode {
        final UiNode node;
        final int order;

        RankedNode(UiNode node, int order) {
            this.node = node;
            this.order = order;
        }
    }

    private static int priority(UiNode node) {
        if (node.clickable || node.editable) {
            return 0;
        }
        if (node.hasText()) {
            return 1;
        }
        if (node.scrollable) {
            return 2;
        }
        return 3;
    }

    private static UiNode parseNode(JSONObject obj, int arrayIndex) {
        if (obj == null) {
            return null;
        }
        int index = obj.optInt("i", arrayIndex);
        if (index < 0 || index >= UiTreeJson.MAX_NODES) {
            return null;
        }
        JSONArray bounds = obj.optJSONArray("b");
        if (bounds == null || bounds.length() < 4) {
            return null;
        }
        int l = bounds.optInt(0, Integer.MIN_VALUE);
        int t = bounds.optInt(1, Integer.MIN_VALUE);
        int r = bounds.optInt(2, Integer.MIN_VALUE);
        int b = bounds.optInt(3, Integer.MIN_VALUE);
        if (l == Integer.MIN_VALUE || t == Integer.MIN_VALUE
                || r == Integer.MIN_VALUE || b == Integer.MIN_VALUE) {
            return null;
        }
        if (r <= l || b <= t) {
            // Zero-area / inverted bounds cannot be tapped; skip.
            return null;
        }
        UiNode node = new UiNode(index,
                sanitize(obj.optString("t", "")),
                sanitize(obj.optString("d", "")),
                sanitizeClassName(UiTreeJson.simpleClassName(obj.optString("c", ""))),
                l, t, r, b,
                obj.optBoolean("k", false),
                obj.optBoolean("e", false),
                obj.optBoolean("s", false));
        if (!node.hasText() && !node.isActionable()) {
            // Container without text or action: not useful to the model.
            return null;
        }
        return node;
    }

    /** Collapse whitespace, keep at most {@link #MAX_PROMPT_TEXT_CHARS} chars, escape quotes. */
    static String sanitize(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder collapsed = new StringBuilder(trimmed.length());
        boolean pendingSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c)) {
                pendingSpace = true;
                continue;
            }
            if (pendingSpace && collapsed.length() > 0) {
                collapsed.append(' ');
            }
            pendingSpace = false;
            collapsed.append(c);
        }
        String text = collapsed.toString();
        if (text.length() > MAX_PROMPT_TEXT_CHARS) {
            text = text.substring(0, MAX_PROMPT_TEXT_CHARS);
        }
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                out.append("\\\\");
            } else if (c == '"') {
                out.append("\\\"");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String sanitizeClassName(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() > MAX_PROMPT_TEXT_CHARS
                ? trimmed.substring(0, MAX_PROMPT_TEXT_CHARS) : trimmed;
    }

    int displayId() {
        return mDisplayId;
    }

    int width() {
        return mWidth;
    }

    int height() {
        return mHeight;
    }

    /** True when at least one node is advertised in the prompt. */
    boolean hasNodes() {
        return !mPromptNodes.isEmpty();
    }

    /** Number of nodes printed in the prompt section. */
    int promptNodeCount() {
        return mPromptNodes.size();
    }

    /** Number of valid nodes found in the JSON before the prompt cap. */
    int parsedNodeCount() {
        return mParsedNodeCount;
    }

    List<UiNode> promptNodes() {
        return mPromptNodes;
    }

    /**
     * Resolve a prompt node index to its parsed node (real-screen bounds and
     * center). Only indexes shown in the prompt are resolvable; out-of-range,
     * filtered-out or unknown indexes return null.
     */
    UiNode resolveNode(int index) {
        return index < 0 ? null : mIndexMap.get(index);
    }

    /**
     * Compact prompt section, or an empty string when there are no nodes.
     * Lines are in ascending node-index order.
     */
    String toPromptSection() {
        if (mPromptNodes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(HEADER.length() + 1 + mPromptNodes.size() * 80);
        sb.append(HEADER);
        for (UiNode node : mPromptNodes) {
            sb.append('\n').append(node.formatLine());
        }
        return sb.toString();
    }

    /**
     * Resolve the real-screen point for a tap-like action JSON object.
     *
     * <p>Resolution order:
     * <ol>
     *   <li>If the object has {@code "node"}, look it up in the prompt tree and
     *       use the node's real-screen center (no image scaling).</li>
     *   <li>Otherwise (or when the node is invalid/unresolvable), fall back to
     *       {@code x}/{@code y} multiplied by the image-to-screen scale.</li>
     *   <li>If neither yields a point, return null (caller must ignore the
     *       action instead of guessing).</li>
     * </ol>
     *
     * @param tree parsed UI tree advertised to the model, or null
     * @param action reply object carrying {@code node} and/or {@code x},{@code y}
     * @param sx   real-screen pixels per image pixel on X
     * @param sy   real-screen pixels per image pixel on Y
     */
    static ResolvedPoint resolvePoint(UiTreePrompt tree, JSONObject action, float sx, float sy) {
        if (action == null) {
            return null;
        }
        boolean nodeInvalid = false;
        if (action.has("node") && !action.isNull("node")) {
            Integer nodeIndex = parseNodeIndex(action);
            if (nodeIndex == null) {
                nodeInvalid = true;
            } else {
                UiNode node = tree == null ? null : tree.resolveNode(nodeIndex);
                if (node != null) {
                    return new ResolvedPoint(node.centerX(), node.centerY(), true,
                            node.index, false);
                }
                nodeInvalid = true;
            }
        }
        Double x = number(action, "x");
        Double y = number(action, "y");
        if (x != null && y != null) {
            return new ResolvedPoint((float) (x * sx), (float) (y * sy), false, -1,
                    nodeInvalid);
        }
        return null;
    }

    /**
     * Parse the optional {@code "node"} field as an integer in
     * {@code [0, UiTreeJson.MAX_NODES - 1]}. Returns null when absent or invalid.
     */
    static Integer parseNodeIndex(JSONObject action) {
        if (action == null) {
            return null;
        }
        Object raw = action.opt("node");
        if (!(raw instanceof Number)) {
            return null;
        }
        double value = ((Number) raw).doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value) || value != Math.rint(value)) {
            return null;
        }
        if (value < 0 || value > UiTreeJson.MAX_NODES - 1) {
            return null;
        }
        return (int) value;
    }

    /** Numeric JSON field (number or numeric string), or null when absent/invalid. */
    static Double number(JSONObject object, String key) {
        if (object == null || !object.has(key)) {
            return null;
        }
        Object raw = object.opt(key);
        if (raw == null || raw == JSONObject.NULL) {
            return null;
        }
        double value;
        if (raw instanceof Number) {
            value = ((Number) raw).doubleValue();
        } else if (raw instanceof String) {
            try {
                value = Double.parseDouble(((String) raw).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        } else {
            return null;
        }
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return value;
    }
}
