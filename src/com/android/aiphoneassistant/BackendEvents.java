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

/**
 * Callbacks from a concrete backend to {@link PrivilegedBackendManager}.
 * Implementations must be safe to call from any thread.
 */
interface BackendEvents {
    /** A backend status string changed (connected, permission state, ...). */
    void onBackendStatusChanged();

    /**
     * Shizuku cannot be used: its binder never arrived, the user denied the
     * permission, or the user service could not be bound.
     *
     * @param permissionDenied true when the user explicitly denied Shizuku
     */
    void onShizukuUnavailable(boolean permissionDenied);

    /** The root worker failed to start, register or stay alive. */
    void onRootUnavailable(String reason);
}
