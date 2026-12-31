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

import java.util.List;
import java.util.Locale;

/**
 * Pure-Java filtering/truncation/JSON-formatting helper for the accessibility
 * UI tree snapshot returned by {@code IPrivilegedWorker.dumpUiTree()}.
 *
 * <p>Kept Android-free on purpose so the compact schema, filtering rules and
 * bounds can be unit-tested on a plain JVM (tests/com/.../UiTreeJsonTest.java).
 *
 * <p>Output shape:
 * <pre>
 * {"displayId":N,"width":W,"height":H,"nodes":[
 *   {"i":0,"t":"text","d":"desc","c":"Button","b":[l,t,r,b],
 *    "k":true,"e":false,"s":false}, ...]}
 * </pre>
 * Nodes are in pre-order; at most {@link #MAX_NODES} nodes, each text/desc at
 * most {@link #MAX_TEXT_CHARS} characters. Output is compact (no whitespace).
 */
final class UiTreeJson {
    /** Hard cap on the number of nodes emitted in one dump. */
    static final int MAX_NODES = 200;
    /** Hard cap on the tree depth (root = depth 0) walked by the dumper. */
    static final int MAX_DEPTH = 12;
    /** Hard cap on the characters kept per text / content-description. */
    static final int MAX_TEXT_CHARS = 60;

    private UiTreeJson() {
    }

    /** Flattened snapshot of one accessibility node. */
    static final class UiNode {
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

        UiNode(String text, String desc, String className, int left, int top, int right,
                int bottom, boolean clickable, boolean editable, boolean scrollable) {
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
    }

    /**
     * Whether a node carries text/description worth keeping.
     */
    static boolean hasText(String text, String desc) {
        return (text != null && !text.trim().isEmpty())
                || (desc != null && !desc.trim().isEmpty());
    }

    /**
     * Keep rule: the node must be visible to the user and either carry
     * text/description, be directly actionable (clickable/editable/scrollable),
     * or be an enabled container with an actionable direct child.
     */
    static boolean shouldKeep(boolean visible, boolean enabled, String text, String desc,
            boolean clickable, boolean editable, boolean scrollable,
            boolean hasActionableChildren) {
        if (!visible) {
            return false;
        }
        if (hasText(text, desc) || clickable || editable || scrollable) {
            return true;
        }
        return enabled && hasActionableChildren;
    }

    /** Trim and clamp to {@link #MAX_TEXT_CHARS} characters (never null). */
    static String truncate(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_TEXT_CHARS) {
            return trimmed.substring(0, MAX_TEXT_CHARS);
        }
        return trimmed;
    }

    /** Simple class name from a fully-qualified accessibility class name. */
    static String simpleClassName(String className) {
        if (className == null || className.isEmpty()) {
            return "";
        }
        int dot = className.lastIndexOf('.');
        if (dot >= 0 && dot < className.length() - 1) {
            return className.substring(dot + 1);
        }
        return className;
    }

    /** JSON-escape a string (quotes, backslashes and control characters). */
    static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    /** Empty-but-valid tree JSON (accessibility unavailable / nothing to dump). */
    static String empty(int displayId) {
        return "{\"displayId\":" + displayId + ",\"nodes\":[]}";
    }

    /** Serialize the flattened node list into the compact wire JSON. */
    static String build(int displayId, int width, int height, List<UiNode> nodes) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"displayId\":").append(displayId)
                .append(",\"width\":").append(width)
                .append(",\"height\":").append(height)
                .append(",\"nodes\":[");
        int count = nodes == null ? 0 : Math.min(nodes.size(), MAX_NODES);
        for (int i = 0; i < count; i++) {
            UiNode node = nodes.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"i\":").append(i)
                    .append(",\"t\":\"").append(escape(truncate(node.text)))
                    .append("\",\"d\":\"").append(escape(truncate(node.desc)))
                    .append("\",\"c\":\"").append(escape(truncate(simpleClassName(node.className))))
                    .append("\",\"b\":[").append(node.left).append(',').append(node.top)
                    .append(',').append(node.right).append(',').append(node.bottom).append(']')
                    .append(",\"k\":").append(node.clickable)
                    .append(",\"e\":").append(node.editable)
                    .append(",\"s\":").append(node.scrollable)
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }
}
