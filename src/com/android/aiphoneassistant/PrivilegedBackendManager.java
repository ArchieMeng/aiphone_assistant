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

import android.content.Context;

/**
 * Picks the {@link PrivilegedBackend} implementation for the running build.
 *
 * <p>Step 2.1 only supports System mode (in-process {@link LocalPrivilegedBackend}).
 * Step 2.2 extends {@link #create(Context)} with System / Shizuku / Root
 * detection while keeping the {@link PrivilegedBackend} contract stable.
 */
public final class PrivilegedBackendManager {
    private PrivilegedBackendManager() {
    }

    /** Create the privileged backend for this process. */
    public static PrivilegedBackend create(Context context) {
        return new LocalPrivilegedBackend(context);
    }
}
