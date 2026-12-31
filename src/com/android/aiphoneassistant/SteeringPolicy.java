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

import java.util.Locale;

/**
 * Pure helpers for user steering / correction text (WP2 Step 2.3).
 *
 * Steering can arrive from the confirm dialog, the ACTION_STEER intent (WP3
 * live chat) or the static {@code requestSteering()} bridge. The text is
 * folded onto a single line before it becomes an observation for the next
 * prompt: the model prompt is plain text and stray newlines/tabs would break
 * the observation formatting. No Android classes are loaded so this stays
 * unit-testable on a plain JVM.
 */
public final class SteeringPolicy {
    private SteeringPolicy() {
    }

    /**
     * Normalize user steering: trim, replace any whitespace run (spaces, tabs,
     * newlines, non-breaking spaces) with a single space, and drop leading /
     * trailing whitespace. {@code null} becomes the empty string.
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean pendingSpace = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                if (out.length() > 0) {
                    pendingSpace = true;
                }
            } else {
                if (pendingSpace) {
                    out.append(' ');
                    pendingSpace = false;
                }
                out.append(c);
            }
        }
        return out.toString();
    }

    /** True when the steering text has no visible content. */
    public static boolean isBlank(String raw) {
        return normalize(raw).isEmpty();
    }

    /**
     * Render the steering observation for the next prompt using a localized
     * format string (e.g. "User steering: %1$s"). Returns an empty string when
     * there is nothing to steer with.
     */
    public static String formatObservation(String localizedFormat, String raw) {
        return format(localizedFormat, raw);
    }

    /**
     * Render the transcript status line using a localized format string (e.g.
     * "Steering: %1$s"). Returns an empty string when there is no steering.
     */
    public static String formatStatus(String localizedFormat, String raw) {
        return format(localizedFormat, raw);
    }

    private static String format(String localizedFormat, String raw) {
        String text = normalize(raw);
        if (text.isEmpty()) {
            return "";
        }
        if (localizedFormat == null || localizedFormat.isEmpty()) {
            return text;
        }
        return String.format(Locale.ROOT, localizedFormat, text);
    }
}
