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
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.IBinder;
import android.text.InputType;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Full-screen dim + centered card drawn INSIDE the overlay layer (not an
 * Activity) so the underlying screen — and the paused task's context — stays
 * untouched underneath. Shown after the interrupt gesture: the task is paused
 * and the user can continue, steer with extra instructions, take over
 * manually, or stop the task.
 *
 * The hosting window (see {@link OverlayController}) is FOCUSABLE with
 * softInputMode ADJUST_RESIZE so the steering {@link EditText} can take focus
 * and receive IME input. The card sits inside a ScrollView that pads for the
 * system bars + IME, keeping all four actions reachable on phones and tablets
 * in both orientations.
 *
 * Colors follow the app theme (Material You dynamic palette, day/night). The
 * service context has no themed application, so the view resolves its colors
 * through a {@link ContextThemeWrapper} using the app theme (with safe
 * fallbacks so the dialog is readable even if an attribute cannot resolve).
 */
public class ConfirmDialogView extends FrameLayout {
    private static final String TAG = "AIPhoneAssistant.Dialog";

    /** Callbacks invoked on the UI thread. */
    public interface Listener {
        /** User chose to keep going directly (no steering text). */
        void onContinue();

        /**
         * User chose to steer with the given (normalized) text and resume.
         * May be empty, in which case it has the same effect as {@link #onContinue()}.
         */
        void onSteer(String text);

        /** User chose to operate the phone manually; the assistant stays paused. */
        void onTakeover();

        /** User confirmed: interrupt and stop the task. */
        void onStopConfirmed();
    }

    private EditText mSteeringInput;
    private ScrollView mScroll;
    private final Listener mListener;

    /** Resolve a theme attribute color on the given context, with a fallback. */
    private static int themeColor(Context context, int attr, int fallback) {
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(attr, value, true)
                && value.type != TypedValue.TYPE_NULL && value.data != 0) {
            return value.data;
        }
        return fallback;
    }

    public ConfirmDialogView(Context context, String taskText, Listener listener) {
        super(context);
        mListener = listener;
        float density = context.getResources().getDisplayMetrics().density;

        // The overlay is hosted by a Service context, which has no themed
        // application; wrap it with the app theme so the Material You palette
        // and day/night colors resolve.
        Context ui = new ContextThemeWrapper(context, R.style.Theme_AIPhoneAssistant);

        int surfaceColor = themeColor(ui, R.attr.surfaceColor, 0xFFFFFFFF);
        int surfaceVariantColor = themeColor(ui, R.attr.surfaceVariantColor, 0xFFEEF2FF);
        int accentColor = themeColor(ui, R.attr.accentColor, 0xFF4F46E5);
        int primaryText = themeColor(ui, android.R.attr.textColorPrimary, 0xFF111827);
        int secondaryText = themeColor(ui, android.R.attr.textColorSecondary, 0xFF6B7280);

        // Full-screen dim; clickable so touches are consumed, never forwarded.
        setBackgroundColor(0x88000000);
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setOnClickListener(v -> hideKeyboard());

        mScroll = new ScrollView(ui);
        mScroll.setFillViewport(true);
        mScroll.setClipToPadding(false);
        mScroll.setVerticalScrollBarEnabled(false);
        int basePad = (int) (16 * density);
        mScroll.setPadding(basePad, basePad, basePad, basePad);
        LayoutParams scrollParams = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        addView(mScroll, scrollParams);

        // Vertical container: centres the card when it fits (fillViewport) and
        // scrolls when the IME / small screen makes it taller than the viewport.
        LinearLayout container = new LinearLayout(ui);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER);
        container.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        mScroll.addView(container);

        int screenW = context.getResources().getDisplayMetrics().widthPixels;
        int cardW = Math.min(screenW - (int) (48 * density), (int) (480 * density));
        if (cardW < (int) (200 * density)) {
            cardW = Math.max((int) (200 * density), screenW - (int) (24 * density));
        }

        LinearLayout card = new LinearLayout(ui);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(surfaceColor);
        cardBg.setCornerRadius(26 * density);
        card.setBackground(cardBg);
        int cardPad = (int) (22 * density);
        card.setPadding(cardPad, cardPad, cardPad, cardPad);
        card.setClickable(true);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                cardW, LinearLayout.LayoutParams.WRAP_CONTENT);
        container.addView(card, cardParams);

        TextView title = new TextView(ui);
        title.setText(R.string.dialog_pause_title);
        title.setTextSize(19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(primaryText);
        card.addView(title);

        if (taskText != null && !taskText.isEmpty()) {
            TextView message = new TextView(ui);
            message.setText(context.getString(R.string.dialog_stop_message_format, taskText));
            message.setTextSize(14);
            message.setTextColor(secondaryText);
            message.setPadding(0, (int) (8 * density), 0, 0);
            card.addView(message);
        }

        // Steering input (optional): multi-line, focusable, IME-capable.
        mSteeringInput = new EditText(ui);
        mSteeringInput.setHint(R.string.dialog_steering_hint);
        mSteeringInput.setHintTextColor(secondaryText);
        mSteeringInput.setTextColor(primaryText);
        mSteeringInput.setTextSize(15);
        mSteeringInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        mSteeringInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mSteeringInput.setMinLines(2);
        mSteeringInput.setMaxLines(4);
        mSteeringInput.setGravity(Gravity.TOP | Gravity.START);
        mSteeringInput.setHorizontallyScrolling(false);
        int inputPadH = (int) (12 * density);
        int inputPadV = (int) (10 * density);
        mSteeringInput.setPadding(inputPadH, inputPadV, inputPadH, inputPadV);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(surfaceVariantColor);
        inputBg.setCornerRadius(14 * density);
        inputBg.setStroke(Math.max(1, (int) density), 0x334F46E5);
        mSteeringInput.setBackground(inputBg);
        mSteeringInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitSteering();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        inputParams.topMargin = (int) (14 * density);
        card.addView(mSteeringInput, inputParams);

        // Primary row: continue directly / steer & resume.
        LinearLayout primaryRow = new LinearLayout(ui);
        primaryRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams primaryRowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        primaryRowParams.topMargin = (int) (16 * density);
        primaryRow.setLayoutParams(primaryRowParams);

        Button cont = createButton(ui, R.string.dialog_btn_continue, accentColor, density);
        cont.setOnClickListener(v -> {
            if (mListener != null) {
                mListener.onContinue();
            }
        });
        primaryRow.addView(cont, weightedParams(0, 0));

        Button steer = createButton(ui, R.string.dialog_btn_steer, accentColor, density);
        steer.setOnClickListener(v -> submitSteering());
        primaryRow.addView(steer, weightedParams(1, (int) (8 * density)));
        card.addView(primaryRow);

        // Secondary row: manual takeover / stop.
        LinearLayout secondaryRow = new LinearLayout(ui);
        secondaryRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams secondaryRowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        secondaryRowParams.topMargin = (int) (6 * density);
        secondaryRow.setLayoutParams(secondaryRowParams);

        Button takeover = createButton(ui, R.string.dialog_btn_takeover, primaryText, density);
        takeover.setOnClickListener(v -> {
            if (mListener != null) {
                mListener.onTakeover();
            }
        });
        secondaryRow.addView(takeover, weightedParams(0, 0));

        Button stop = createButton(ui, R.string.dialog_btn_stop_task,
                Color.parseColor("#E5484D"), density);
        stop.setOnClickListener(v -> {
            if (mListener != null) {
                mListener.onStopConfirmed();
            }
        });
        secondaryRow.addView(stop, weightedParams(1, (int) (8 * density)));
        card.addView(secondaryRow);

        // Keep paddings for system bars + IME so the card stays reachable when
        // the keyboard is open (also with FLAG_LAYOUT_NO_LIMITS / ADJUST_RESIZE).
        setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            int pad = (int) (16 * density);
            mScroll.setPadding(bars.left + pad, bars.top + pad,
                    bars.right + pad, bars.bottom + pad);
            return insets;
        });
    }

    private static LinearLayout.LayoutParams weightedParams(int index, int startMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (index > 0) {
            params.leftMargin = startMargin;
        }
        return params;
    }

    private static Button createButton(Context ui, int textRes, int textColor, float density) {
        Button button = new Button(ui);
        button.setText(textRes);
        button.setAllCaps(false);
        button.setTextColor(textColor);
        button.setTextSize(15);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setSingleLine(false);
        button.setGravity(Gravity.CENTER);
        int hPad = (int) (4 * density);
        int vPad = (int) (8 * density);
        button.setPadding(hPad, vPad, hPad, vPad);
        return button;
    }

    /** Steer with the current input text; empty text falls back to continue. */
    private void submitSteering() {
        if (mListener == null || mSteeringInput == null) {
            return;
        }
        CharSequence raw = mSteeringInput.getText();
        String text = SteeringPolicy.normalize(raw == null ? null : raw.toString());
        if (text.isEmpty()) {
            mListener.onContinue();
        } else {
            mListener.onSteer(text);
        }
    }

    /**
     * Focus the steering field and ask the IME to show. Called by
     * {@link OverlayController} once the focusable window has been added.
     */
    public void requestInputFocus() {
        if (mSteeringInput == null) {
            return;
        }
        mSteeringInput.post(() -> {
            mSteeringInput.requestFocus();
            InputMethodManager imm = (InputMethodManager) getContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(mSteeringInput, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    /** Hide the IME and clear view focus before the window is removed. */
    public void clearInputFocus() {
        hideKeyboard();
        if (mSteeringInput != null) {
            mSteeringInput.clearFocus();
        }
        clearFocus();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        IBinder token = getWindowToken();
        if (token == null && mSteeringInput != null) {
            token = mSteeringInput.getWindowToken();
        }
        if (imm != null && token != null) {
            imm.hideSoftInputFromWindow(token, 0);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            // Back only dismisses the IME; the paused task stays paused until
            // the user makes an explicit choice.
            if (event.getAction() == KeyEvent.ACTION_UP) {
                hideKeyboard();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
