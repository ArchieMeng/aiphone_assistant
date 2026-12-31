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

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Settings UI: enable/disable the assistant, pick the backend (remote API or
 * on-device LiteRT-LM model), configure the LLM endpoint, model, API key and
 * capture interval, and — most importantly — the TASK the
 * assistant should work on. Without a task the assistant stays idle.
 */
public class SettingsActivity extends Activity {
    private static final String TAG = "AIPhoneAssistant.Settings";

    private static final String DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions";
    private static final String DEFAULT_MODEL = "gpt-4o";
    /** DeepSeek exposes an OpenAI-compatible chat-completions endpoint with vision. */
    private static final String DEEPSEEK_ENDPOINT = "https://api.deepseek.com/v1/chat/completions";
    private static final String DEEPSEEK_MODEL = "deepseek-flash";

    private SharedPreferences mPrefs;
    private Switch mEnableSwitch;
    private TextView mProviderText;
    private TextView mTaskText;
    private TextView mEndpointText;
    private TextView mModelText;
    private TextView mFastModelText;
    private TextView mStrongModelText;
    private TextView mThinkingText;
    private TextView mStrongThinkingText;
    private TextView mTaskHintText;
    private TextView mApiKeyText;
    private TextView mIntervalText;
    private TextView mBackendText;
    private TextView mStrongBackendText;
    private TextView mModelPathText;
    private TextView mAccelText;
    private TextView mNpuDirText;
    private TextView mPrivilegedBackendText;
    private TextView mBackendModeText;
    private TextView mOverlayPermissionText;
    private TextView mUseUiTreeText;
    private ChatStore mStore;

    private LLMClientService mTestClient;
    private Runnable mBackendStatusListener;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.settings_title);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mPrefs = LLMClientService.getPrefs(this);
        mStore = new ChatStore(this);
        mBackendStatusListener = () -> runOnUiThread(this::updatePrivilegedBackendDisplay);
        createUI();
    }

    @Override
    protected void onResume() {
        super.onResume();
        PrivilegedBackendManager.get(this).addStatusListener(mBackendStatusListener);
        updatePrivilegedBackendDisplay();
        updateOverlayPermissionDisplay();
    }

    @Override
    protected void onPause() {
        PrivilegedBackendManager.get(this).removeStatusListener(mBackendStatusListener);
        super.onPause();
    }

    private void createUI() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 48, 48, 48);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(24);
        title.setPadding(0, 0, 0, 8);
        layout.addView(title);

        // The chat is the main surface now; settings is secondary.
        layout.addView(createButton(getString(R.string.action_back_to_chat), () -> finish()));
        addSpacer(layout);

        // Enable/Disable switch
        LinearLayout enableLayout = new LinearLayout(this);
        enableLayout.setOrientation(LinearLayout.HORIZONTAL);

        TextView enableLabel = new TextView(this);
        enableLabel.setText("Enable AI Assistant:");
        enableLabel.setTextSize(16);
        enableLabel.setPadding(0, 0, 16, 0);

        mEnableSwitch = new Switch(this);
        mEnableSwitch.setChecked(mPrefs.getBoolean(LLMClientService.KEY_ENABLED, false));
        mEnableSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            setEnabled(isChecked);
            Toast.makeText(this,
                    isChecked ? R.string.toast_service_enabled : R.string.toast_service_disabled,
                    Toast.LENGTH_SHORT).show();
        });

        enableLayout.addView(enableLabel);
        enableLayout.addView(mEnableSwitch);
        layout.addView(enableLayout);
        addSpacer(layout);

        // Privileged transport: System (in-process) / Shizuku / Root. Shown so
        // the user can see which backend is active, authorize Shizuku, or
        // force a mode when the automatic choice is wrong.
        mPrivilegedBackendText = createConfigRow(layout,
                getString(R.string.settings_privileged_backend),
                privilegedBackendDisplayValue());
        layout.addView(createButton(getString(R.string.settings_privileged_backend_refresh),
                this::refreshPrivilegedBackend));
        mBackendModeText = createConfigRow(layout,
                getString(R.string.settings_privileged_backend_mode),
                backendModeDisplayValue());
        layout.addView(createButton(
                getString(R.string.settings_privileged_backend_mode_change),
                this::editBackendMode));
        addSpacer(layout);

        // Overlay capability (WP2 Step 2.3): System builds use the status-bar
        // window type; standalone builds need "Display over other apps" for the
        // interrupt bar and pause dialog. Never crash when it is missing.
        mOverlayPermissionText = createConfigRow(layout,
                getString(R.string.settings_overlay_permission),
                overlayPermissionDisplayValue());
        layout.addView(createButton(
                getString(R.string.settings_overlay_permission_grant),
                this::requestOverlayPermission));
        addSpacer(layout);

        // Task (what the assistant should do; empty = idle)
        mTaskText = createConfigRow(layout, "Task (what should the assistant do?)",
                taskDisplayValue());
        layout.addView(createButton("Change Task", () -> editTask()));
        addSpacer(layout);

        // Backend choice + on-device settings: only in builds that include
        // the LiteRT-LM backend (WITH_LITERTLM); otherwise remote-only.
        if (LocalInference.isAvailable()) {
            // Backend: remote OpenAI-compatible API or on-device LiteRT-LM model
            mBackendText = createConfigRow(layout, "Fast Backend", backendDisplayValue());
            layout.addView(createButton("Change Backend", () -> editBackend()));
            addSpacer(layout);

            // On-device model file (.litertlm)
            mModelPathText = createConfigRow(layout, "On-device Model File",
                    LLMClientService.localModelPath(this));
            layout.addView(createButton("Change Model File", () ->
                    showEditTextDialog("On-device Model File",
                            LLMClientService.KEY_LOCAL_MODEL_PATH,
                            LLMClientService.localModelPath(this),
                            "Path to a .litertlm model readable by the app, e.g. "
                                    + "gemma-4-E2B-it.litertlm. Leave empty for the default.")));
            addSpacer(layout);

            // On-device accelerator (NPU = Qualcomm Hexagon, needs the optional
            // dispatch/QNN libraries and falls back to GPU/CPU automatically)
            mAccelText = createConfigRow(layout, "On-device Accelerator", accelDisplayValue());
            layout.addView(createButton("Change Accelerator", () -> editAccel()));
            addSpacer(layout);

            mNpuDirText = createConfigRow(layout, "NPU Library Dir", npuDirDisplayValue());
            layout.addView(createButton("Change NPU Library Dir", () ->
                    showEditTextDialog("NPU Library Dir", LLMClientService.KEY_NPU_LIB_DIR,
                            "", "Empty = app native library dir (libraries bundled in the "
                                    + "APK). Otherwise a readable dir containing "
                                    + "libLiteRtDispatch_Qualcomm.so + libQnn* + the HTP skel.")));
            addSpacer(layout);

            // Strong rounds can use a different transport than fast rounds, e.g.
            // fast = on-device and strong = online.
            mStrongBackendText = createConfigRow(layout, "Strong Backend",
                    strongBackendDisplayValue());
            layout.addView(createButton("Change Strong Backend", () -> editStrongBackend()));
            addSpacer(layout);
        }

        // Provider preset: one tap fills endpoint + model for a known service
        mProviderText = createConfigRow(layout, "Provider", providerDisplayValue());
        layout.addView(createButton("Choose Provider", () -> chooseProvider()));
        addSpacer(layout);

        // Endpoint
        mEndpointText = createConfigRow(layout, "LLM Endpoint",
                mPrefs.getString(LLMClientService.KEY_ENDPOINT, DEFAULT_ENDPOINT));
        layout.addView(createButton("Change Endpoint", () ->
                showEditTextDialog("LLM Endpoint", LLMClientService.KEY_ENDPOINT,
                        DEFAULT_ENDPOINT, "OpenAI-compatible chat completions URL")));
        addSpacer(layout);

        // Model
        mModelText = createConfigRow(layout, "Model",
                mPrefs.getString(LLMClientService.KEY_MODEL, DEFAULT_MODEL));
        layout.addView(createButton("Change Model", () ->
                showEditTextDialog("Model Name", LLMClientService.KEY_MODEL,
                        DEFAULT_MODEL, "e.g. gpt-4o, glm-4v-plus, qwen-vl-max")));
        addSpacer(layout);

        // Fast/strong cascade: routine steps use the fast (instant) model; the
        // strong model is only consulted when the fast loop gets stuck.
        mFastModelText = createConfigRow(layout, "Fast Model (instant)",
                fastModelDisplayValue());
        layout.addView(createButton("Change Fast Model", () ->
                showEditTextDialog("Fast Model", LLMClientService.KEY_MODEL_FAST,
                        "", "Empty = same as Model above. Use a NON-thinking, fast "
                                + "vision model here (e.g. deepseek-chat, qwen-vl-plus, "
                                + "gpt-4o-mini) for 1-3 s steps.")));
        addSpacer(layout);

        mStrongModelText = createConfigRow(layout, "Strong Model (only when stuck)",
                strongModelDisplayValue());
        layout.addView(createButton("Change Strong Model", () ->
                showEditTextDialog("Strong Model", LLMClientService.KEY_MODEL_STRONG,
                        "", "Empty = never escalate. Used only after two no-op rounds "
                                + "or a request failure (e.g. a larger thinking model).")));
        addSpacer(layout);

        mThinkingText = createConfigRow(layout, "Fast Model Thinking",
                thinkingDisplayValue());
        layout.addView(createButton("Toggle Model Thinking", this::toggleDisableThinking));
        addSpacer(layout);

        mStrongThinkingText = createConfigRow(layout, "Strong Model Thinking",
                strongThinkingDisplayValue());
        layout.addView(createButton("Toggle Strong Model Thinking",
                this::toggleStrongThinking));
        addSpacer(layout);

        // Persistent extra notes for every task prompt (also editable in the
        // pre-flight task confirmation dialog).
        mTaskHintText = createConfigRow(layout, "Task Notes (extra instructions)",
                taskHintDisplayValue());
        layout.addView(createButton("Edit Task Notes", () ->
                showEditTextDialog("Task Notes", LLMClientService.KEY_TASK_HINT,
                        "", "Extra instructions added to every task prompt, e.g. game daily "
                                + "routine steps, preferred apps, things to avoid.")));
        addSpacer(layout);

        // API key
        mApiKeyText = createConfigRow(layout, "API Key", maskApiKey(
                mPrefs.getString(LLMClientService.KEY_API_KEY, "")));
        layout.addView(createButton("Change API Key", () ->
                showEditTextDialog("API Key", LLMClientService.KEY_API_KEY, "",
                        "Leave empty for local servers without auth", true)));
        addSpacer(layout);

        // Capture interval
        mIntervalText = createConfigRow(layout, "Capture Interval (ms)",
                String.valueOf(mPrefs.getInt(LLMClientService.KEY_CAPTURE_INTERVAL,
                        LLMClientService.DEFAULT_CAPTURE_INTERVAL_MS)));
        layout.addView(createButton("Change Interval", () -> editCaptureInterval()));
        addSpacer(layout);

        // UI tree / hybrid screen understanding (WP2 Step 2.4): with the UI
        // tree enabled, a round sends the compact accessibility node list plus
        // a 768px screenshot and lets the model tap nodes by index.
        mUseUiTreeText = createConfigRow(layout,
                getString(R.string.settings_use_ui_tree), useUiTreeDisplayValue());
        layout.addView(createButton(getString(R.string.settings_use_ui_tree_toggle),
                this::toggleUseUiTree));
        addSpacer(layout);

        // Test connection
        layout.addView(createButton("Test Connection", () -> testConnection()));
        addSpacer(layout);

        // App catalogue: what open_app / list_apps will see. Written as JSON so
        // it can be pulled with `adb pull` and inspected off-device.
        layout.addView(createButton("Dump App Catalog (JSON)", () -> dumpAppCatalog()));

        // ScrollView so the form stays usable on small screens
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);

        // targetSdk 35 enforces edge-to-edge: without padding the first row
        // (the enable switch) draws underneath the status bar and cannot be
        // tapped at the bottom of the screen.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout());
            scroll.setPadding(0, bars.top, 0, bars.bottom);
            return insets;
        });
    }

    private String providerDisplayValue() {
        String endpoint = mPrefs.getString(LLMClientService.KEY_ENDPOINT, DEFAULT_ENDPOINT);
        String e = endpoint == null ? "" : endpoint.trim().toLowerCase(java.util.Locale.ROOT);
        if (e.startsWith("https://api.deepseek.com")) {
            return "DeepSeek";
        }
        if (e.startsWith("https://api.openai.com")) {
            return "OpenAI";
        }
        return e.isEmpty() ? "(not set)" : "Custom";
    }

    /**
     * Fill endpoint + model for a known OpenAI-compatible provider. DeepSeek's
     * {@code deepseek-flash} accepts images in the same {@code image_url} shape
     * this app already sends, so no other setting has to change.
     */
    private void chooseProvider() {
        final String[] items = {
                "DeepSeek — deepseek-flash (vision)",
                "OpenAI — gpt-4o",
                "Custom — edit endpoint/model below",
        };
        new AlertDialog.Builder(this)
                .setTitle("Choose a provider")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        applyProvider(DEEPSEEK_ENDPOINT, DEEPSEEK_MODEL);
                    } else if (which == 1) {
                        applyProvider(DEFAULT_ENDPOINT, DEFAULT_MODEL);
                    }
                })
                .show();
    }

    private void applyProvider(String endpoint, String model) {
        mPrefs.edit()
                .putString(LLMClientService.KEY_ENDPOINT, endpoint)
                .putString(LLMClientService.KEY_MODEL, model)
                .apply();
        if (mEndpointText != null) {
            mEndpointText.setText(endpoint);
        }
        if (mModelText != null) {
            mModelText.setText(model);
        }
        if (mProviderText != null) {
            mProviderText.setText(providerDisplayValue());
        }
        updateDisplay();
        Toast.makeText(this, "Provider set to " + model, Toast.LENGTH_SHORT).show();
    }

    private String taskDisplayValue() {
        String task = mPrefs.getString(LLMClientService.KEY_TASK, "");
        return task == null || task.trim().isEmpty() ? "(not set - assistant idles)" : task;
    }

    // ------------------------------------------------------------------
    // Privileged backend (WP2 Step 2.2)
    // ------------------------------------------------------------------

    private String privilegedBackendDisplayValue() {
        PrivilegedBackendManager manager = PrivilegedBackendManager.get(this);
        return manager.getDisplayName() + " - " + manager.getStatus();
    }

    private String backendModeDisplayValue() {
        String mode = PrivilegedBackendManager.getMode(this);
        if (PrivilegedBackendManager.MODE_SYSTEM.equals(mode)) {
            return getString(R.string.settings_privileged_backend_mode_system_label);
        }
        if (PrivilegedBackendManager.MODE_SHIZUKU.equals(mode)) {
            return "Shizuku";
        }
        if (PrivilegedBackendManager.MODE_ROOT.equals(mode)) {
            return getString(R.string.settings_privileged_backend_mode_root_label);
        }
        return getString(R.string.settings_privileged_backend_mode_auto_label);
    }

    private void updatePrivilegedBackendDisplay() {
        if (mPrivilegedBackendText != null) {
            mPrivilegedBackendText.setText(privilegedBackendDisplayValue());
        }
        if (mBackendModeText != null) {
            mBackendModeText.setText(backendModeDisplayValue());
        }
    }

    private void refreshPrivilegedBackend() {
        if (AIPhoneAssistantService.isRunning()) {
            Toast.makeText(this, R.string.toast_backend_stop_first, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, R.string.toast_backend_refreshing, Toast.LENGTH_SHORT).show();
        PrivilegedBackendManager manager = PrivilegedBackendManager.get(this);
        new Thread(() -> {
            manager.refresh();
            runOnUiThread(this::updatePrivilegedBackendDisplay);
        }, "aiphone-backend-refresh").start();
    }

    private void editBackendMode() {
        final String[] modes = {
                PrivilegedBackendManager.MODE_AUTO,
                PrivilegedBackendManager.MODE_SYSTEM,
                PrivilegedBackendManager.MODE_SHIZUKU,
                PrivilegedBackendManager.MODE_ROOT,
        };
        String[] labels = {
                getString(R.string.settings_privileged_backend_mode_auto_label),
                getString(R.string.settings_privileged_backend_mode_system_label),
                "Shizuku",
                getString(R.string.settings_privileged_backend_mode_root_label),
        };
        String current = PrivilegedBackendManager.getMode(this);
        int checked = 0;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i].equals(current)) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.settings_privileged_backend_mode)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    PrivilegedBackendManager.setMode(this, modes[which]);
                    dialog.dismiss();
                    updatePrivilegedBackendDisplay();
                    if (AIPhoneAssistantService.isRunning()) {
                        Toast.makeText(this, R.string.toast_backend_mode_saved,
                                Toast.LENGTH_SHORT).show();
                    } else {
                        refreshPrivilegedBackend();
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    // ------------------------------------------------------------------
    // Overlay permission (WP2 Step 2.3)
    // ------------------------------------------------------------------

    private String overlayPermissionDisplayValue() {
        if (OverlayController.hasInternalSystemWindowPermission(this)) {
            return getString(R.string.settings_overlay_permission_system);
        }
        if (OverlayController.canDrawOverlays(this)) {
            return getString(R.string.settings_overlay_permission_fallback);
        }
        return getString(R.string.settings_overlay_permission_missing);
    }

    private void updateOverlayPermissionDisplay() {
        if (mOverlayPermissionText != null) {
            mOverlayPermissionText.setText(overlayPermissionDisplayValue());
        }
    }

    private void requestOverlayPermission() {
        if (OverlayController.hasInternalSystemWindowPermission(this)) {
            Toast.makeText(this, R.string.settings_overlay_permission_system,
                    Toast.LENGTH_SHORT).show();
            updateOverlayPermissionDisplay();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            android.util.Log.w(TAG, "Overlay permission settings unavailable", e);
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e2) {
                android.util.Log.w(TAG, "App details settings unavailable", e2);
                Toast.makeText(this, R.string.toast_overlay_permission_open_failed,
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    /**
     * Build the app catalogue on a background thread and write the full JSON
     * dump into the app's files dir, so the capability inventory can be pulled
     * off the device and reviewed.
     */
    private void dumpAppCatalog() {
        Toast.makeText(this, "Building app catalog…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String message;
            try {
                AppCatalog.invalidate();
                AppCatalog catalog = AppCatalog.get(getApplicationContext());
                java.io.File out = new java.io.File(getFilesDir(), "app-catalog.json");
                try (java.io.FileWriter writer = new java.io.FileWriter(out)) {
                    writer.write(catalog.toJson());
                }
                message = catalog.size() + " apps → " + out.getAbsolutePath();
            } catch (Exception e) {
                android.util.Log.e(TAG, "App catalog dump failed", e);
                message = "Catalog dump failed: " + e.getMessage();
            }
            final String text = message;
            runOnUiThread(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
        }, "app-catalog-dump").start();
    }

    private String backendDisplayValue() {
        return LLMClientService.isLocalBackend(mPrefs)
                ? "On-device (LiteRT-LM)" : "Remote API (OpenAI-compatible)";
    }

    private String strongBackendDisplayValue() {
        String value = mPrefs.getString(LLMClientService.KEY_STRONG_BACKEND, "");
        if (value == null || value.trim().isEmpty()) {
            return "Same as Fast Backend (" + (LLMClientService.isLocalBackend(mPrefs)
                    ? "On-device" : "Remote API") + ")";
        }
        return LLMClientService.BACKEND_LOCAL.equals(value)
                ? "On-device (LiteRT-LM)" : "Remote API (OpenAI-compatible)";
    }

    private String accelDisplayValue() {
        String accel = LLMClientService.localAccel(this);
        if (LocalInference.ACCEL_NPU.equals(accel)) {
            return "NPU (Hexagon; falls back to GPU/CPU)";
        }
        return LocalInference.ACCEL_CPU.equals(accel) ? "CPU" : "GPU (falls back to CPU)";
    }

    private String npuDirDisplayValue() {
        String configured = mPrefs.getString(LLMClientService.KEY_NPU_LIB_DIR, "");
        if (configured != null && !configured.trim().isEmpty()) {
            return configured.trim();
        }
        String nativeDir = getApplicationInfo().nativeLibraryDir;
        return "(app native dir: " + nativeDir + ")";
    }

    private void editBackend() {
        String[] labels = {"Remote API (OpenAI-compatible)", "On-device (LiteRT-LM)"};
        String[] values = {LLMClientService.BACKEND_REMOTE, LLMClientService.BACKEND_LOCAL};
        int checked = LLMClientService.isLocalBackend(mPrefs) ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle("Backend")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    mPrefs.edit().putString(LLMClientService.KEY_BACKEND, values[which]).apply();
                    updateDisplay();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void editStrongBackend() {
        final String[] labels = {
                "Same as Fast Backend",
                "Remote API (OpenAI-compatible; uses Endpoint/API Key/Strong Model)",
                "On-device (LiteRT-LM; uses Model Path/Accelerator)",
        };
        final String[] values = {"", LLMClientService.BACKEND_REMOTE,
                LLMClientService.BACKEND_LOCAL};
        String current = mPrefs.getString(LLMClientService.KEY_STRONG_BACKEND, "");
        int checked = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(current == null ? "" : current.trim())) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Strong Backend")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    mPrefs.edit().putString(LLMClientService.KEY_STRONG_BACKEND,
                            values[which]).apply();
                    updateDisplay();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void editAccel() {
        String[] labels = {"NPU (Hexagon, experimental)", "GPU (falls back to CPU)", "CPU"};
        String[] values = {LocalInference.ACCEL_NPU, LocalInference.ACCEL_GPU,
                LocalInference.ACCEL_CPU};
        String current = LLMClientService.localAccel(this);
        int checked = LocalInference.ACCEL_NPU.equals(current) ? 0
                : (LocalInference.ACCEL_CPU.equals(current) ? 2 : 1);
        new AlertDialog.Builder(this)
                .setTitle("On-device Accelerator")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    mPrefs.edit().putString(LLMClientService.KEY_LOCAL_ACCEL, values[which])
                            .apply();
                    updateDisplay();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private TextView createConfigRow(LinearLayout layout, String label, String value) {
        TextView labelView = new TextView(this);
        labelView.setText(label);
        labelView.setTextSize(16);
        labelView.setPadding(0, 16, 0, 4);
        layout.addView(labelView);

        TextView valueView = new TextView(this);
        valueView.setText(value);
        valueView.setTextSize(14);
        valueView.setPadding(16, 0, 0, 8);
        layout.addView(valueView);

        return valueView;
    }

    private Button createButton(String text, Runnable onClick) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(v -> onClick.run());
        return button;
    }

    private void addSpacer(LinearLayout layout) {
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 16));
        layout.addView(spacer);
    }

    private void setEnabled(boolean enabled) {
        mPrefs.edit().putBoolean(LLMClientService.KEY_ENABLED, enabled).apply();

        Intent serviceIntent = new Intent(this, AIPhoneAssistantService.class);
        if (enabled) {
            // Arming alone does not run anything: only a pending task activates
            // the assistant. The chat is the primary way to send one.
            String state = ChatStore.getTaskState(this);
            if (ChatStore.STATE_PENDING.equals(state)
                    && !ChatStore.getTask(this).isEmpty()) {
                serviceIntent.setAction(AIPhoneAssistantService.ACTION_ACTIVATE);
                startForegroundService(serviceIntent);
            }
        } else {
            // Master off also aborts anything in flight or armed.
            String state = ChatStore.getTaskState(this);
            if (ChatStore.STATE_EXECUTING.equals(state)
                    || ChatStore.STATE_PAUSED.equals(state)
                    || ChatStore.STATE_PENDING.equals(state)) {
                ChatStore.setTaskState(this, ChatStore.STATE_STOPPED);
            }
            stopService(serviceIntent);
        }
    }

    private void editTask() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("Task");
        builder.setMessage("Describe what the assistant should do on the current screen, "
                + "e.g. \"Open the browser and search for the weather\". "
                + "Saving activates the assistant (the chat window is the primary entry).");

        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(2);
        input.setText(mPrefs.getString(LLMClientService.KEY_TASK, ""));
        builder.setView(input);

        builder.setPositiveButton(R.string.action_save, (dialog, which) -> {
            String task = input.getText().toString().trim();
            if (!task.isEmpty()) {
                mStore.createConversation(this, task);
                ChatStore.addRecentTask(this, task);
                if (mPrefs.getBoolean(LLMClientService.KEY_ENABLED, false)) {
                    Intent serviceIntent = new Intent(this, AIPhoneAssistantService.class);
                    serviceIntent.setAction(AIPhoneAssistantService.ACTION_ACTIVATE);
                    startForegroundService(serviceIntent);
                }
            }
            updateDisplay();
        });
        builder.setNegativeButton(R.string.action_cancel, (dialog, which) -> dialog.cancel());
        builder.show();
    }

    private void editCaptureInterval() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("Capture Interval (ms)");
        builder.setMessage("How often to check the screen (200-2000 ms)");

        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(mPrefs.getInt(LLMClientService.KEY_CAPTURE_INTERVAL,
                LLMClientService.DEFAULT_CAPTURE_INTERVAL_MS)));
        builder.setView(input);

        builder.setPositiveButton(R.string.action_save, (dialog, which) -> {
            try {
                int value = Integer.parseInt(input.getText().toString().trim());
                value = Math.min(Math.max(value, 100), 5000);
                mPrefs.edit().putInt(LLMClientService.KEY_CAPTURE_INTERVAL, value).apply();
            } catch (NumberFormatException e) {
                Toast.makeText(this, "Invalid number", Toast.LENGTH_SHORT).show();
            }
            updateDisplay();
        });
        builder.setNegativeButton(R.string.action_cancel, (dialog, which) -> dialog.cancel());
        builder.show();
    }

    private void showEditTextDialog(String title, String key, String defaultValue,
            String message) {
        showEditTextDialog(title, key, defaultValue, message, false);
    }

    private void showEditTextDialog(String title, String key, String defaultValue,
            String message, boolean password) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(title);
        builder.setMessage(message);

        EditText input = new EditText(this);
        input.setInputType(password
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT);
        input.setText(mPrefs.getString(key, defaultValue));
        builder.setView(input);

        builder.setPositiveButton(R.string.action_save, (dialog, which) -> {
            mPrefs.edit().putString(key, input.getText().toString().trim()).apply();
            updateDisplay();
        });
        builder.setNegativeButton(R.string.action_cancel, (dialog, which) -> dialog.cancel());
        builder.show();
    }

    private String fastModelDisplayValue() {
        String fast = mPrefs.getString(LLMClientService.KEY_MODEL_FAST, "");
        if (fast == null || fast.trim().isEmpty()) {
            return "(same as Model: " + mPrefs.getString(LLMClientService.KEY_MODEL,
                    DEFAULT_MODEL) + ")";
        }
        return fast;
    }

    private String strongModelDisplayValue() {
        String strong = mPrefs.getString(LLMClientService.KEY_MODEL_STRONG, "");
        return strong == null || strong.trim().isEmpty()
                ? "(never - no escalation)" : strong;
    }

    private String thinkingDisplayValue() {
        boolean disabled = mPrefs.getBoolean(LLMClientService.KEY_DISABLE_THINKING,
                LLMClientService.DEFAULT_DISABLE_THINKING);
        return (disabled ? "disabled (fast replies)" : "enabled (model may reason)")
                + " - strong rounds may always think";
    }

    private String strongThinkingDisplayValue() {
        boolean on = mPrefs.getBoolean(LLMClientService.KEY_STRONG_THINKING,
                LLMClientService.DEFAULT_STRONG_THINKING);
        return on ? "allowed (4096-token planning budget)"
                : "suppressed (same fast policy)";
    }

    private String taskHintDisplayValue() {
        String hint = mPrefs.getString(LLMClientService.KEY_TASK_HINT, "");
        if (hint == null || hint.trim().isEmpty()) {
            return "(none)";
        }
        String flat = hint.replace('\n', ' ').trim();
        return flat.length() <= 80 ? flat : flat.substring(0, 77) + "…";
    }

    private String useUiTreeDisplayValue() {
        boolean on = mPrefs.getBoolean(LLMClientService.KEY_USE_UI_TREE,
                LLMClientService.DEFAULT_USE_UI_TREE);
        return getString(on ? R.string.settings_use_ui_tree_on
                : R.string.settings_use_ui_tree_off);
    }

    private void toggleUseUiTree() {
        boolean current = mPrefs.getBoolean(LLMClientService.KEY_USE_UI_TREE,
                LLMClientService.DEFAULT_USE_UI_TREE);
        mPrefs.edit().putBoolean(LLMClientService.KEY_USE_UI_TREE, !current).apply();
        updateDisplay();
        Toast.makeText(this, useUiTreeDisplayValue(), Toast.LENGTH_SHORT).show();
    }

    private void toggleStrongThinking() {
        boolean current = mPrefs.getBoolean(LLMClientService.KEY_STRONG_THINKING,
                LLMClientService.DEFAULT_STRONG_THINKING);
        mPrefs.edit().putBoolean(LLMClientService.KEY_STRONG_THINKING, !current).apply();
        updateDisplay();
        Toast.makeText(this, strongThinkingDisplayValue(), Toast.LENGTH_SHORT).show();
    }

    private void toggleDisableThinking() {
        boolean current = mPrefs.getBoolean(LLMClientService.KEY_DISABLE_THINKING,
                LLMClientService.DEFAULT_DISABLE_THINKING);
        mPrefs.edit().putBoolean(LLMClientService.KEY_DISABLE_THINKING, !current).apply();
        updateDisplay();
        Toast.makeText(this, thinkingDisplayValue(), Toast.LENGTH_SHORT).show();
    }

    private void updateDisplay() {
        mTaskText.setText(taskDisplayValue());
        updatePrivilegedBackendDisplay();
        updateOverlayPermissionDisplay();
        if (mProviderText != null) {
            mProviderText.setText(providerDisplayValue());
        }
        if (mStrongBackendText != null) {
            mStrongBackendText.setText(strongBackendDisplayValue());
        }
        if (mBackendText != null) {
            mBackendText.setText(backendDisplayValue());
            mModelPathText.setText(LLMClientService.localModelPath(this));
            mAccelText.setText(accelDisplayValue());
            if (mNpuDirText != null) {
                mNpuDirText.setText(npuDirDisplayValue());
            }
        }
        mEndpointText.setText(mPrefs.getString(LLMClientService.KEY_ENDPOINT,
                mEndpointText.getText().toString()));
        mModelText.setText(mPrefs.getString(LLMClientService.KEY_MODEL,
                mModelText.getText().toString()));
        if (mFastModelText != null) {
            mFastModelText.setText(fastModelDisplayValue());
        }
        if (mStrongModelText != null) {
            mStrongModelText.setText(strongModelDisplayValue());
        }
        if (mThinkingText != null) {
            mThinkingText.setText(thinkingDisplayValue());
        }
        if (mStrongThinkingText != null) {
            mStrongThinkingText.setText(strongThinkingDisplayValue());
        }
        if (mTaskHintText != null) {
            mTaskHintText.setText(taskHintDisplayValue());
        }
        if (mUseUiTreeText != null) {
            mUseUiTreeText.setText(useUiTreeDisplayValue());
        }
        mApiKeyText.setText(maskApiKey(mPrefs.getString(LLMClientService.KEY_API_KEY, "")));
        mIntervalText.setText(String.valueOf(mPrefs.getInt(LLMClientService.KEY_CAPTURE_INTERVAL,
                LLMClientService.DEFAULT_CAPTURE_INTERVAL_MS)));
    }

    private String maskApiKey(String key) {
        if (key == null || key.isEmpty()) {
            return "(not set)";
        }
        if (key.length() > 8) {
            return key.substring(0, 4) + "..." + key.substring(key.length() - 4);
        }
        return "****";
    }

    private void testConnection() {
        Toast.makeText(this, R.string.toast_testing_connection, Toast.LENGTH_SHORT).show();
        if (mTestClient == null) {
            mTestClient = new LLMClientService(this);
        }
        mTestClient.testConnection((success, detail) ->
                Toast.makeText(this,
                        (success
                                ? getString(R.string.toast_connection_success)
                                : getString(R.string.toast_connection_failed)) + "\n" + detail,
                        Toast.LENGTH_LONG)
                        .show());
    }

    @Override
    protected void onDestroy() {
        if (mTestClient != null) {
            mTestClient.release();
            mTestClient = null;
        }
        super.onDestroy();
    }
}
