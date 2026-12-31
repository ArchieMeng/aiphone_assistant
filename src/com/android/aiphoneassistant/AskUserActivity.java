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
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Small floating dialog shown while a task is running, when the model says it
 * genuinely cannot decide without the user (the {@code ask_user} action).
 *
 * The task is paused (the service blocks on the answer) until this activity
 * posts the answer back via {@link AIPhoneAssistantService#ACTION_ASK_ANSWER};
 * "Skip" sends an empty answer so the task continues without waiting forever.
 */
public class AskUserActivity extends Activity {
    public static final String EXTRA_QUESTION = "question";
    public static final String EXTRA_TASK = "task";
    /** Sent by the service to close the dialog when the task pauses/stops. */
    public static final String ACTION_ASK_CANCEL =
            "com.android.aiphoneassistant.action.ASK_CANCEL";

    private EditText mAnswer;
    private BroadcastReceiver mCancelReceiver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String question = getIntent().getStringExtra(EXTRA_QUESTION);
        String task = getIntent().getStringExtra(EXTRA_TASK);

        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);
        box.setBackgroundColor(0xF2202020);

        TextView title = new TextView(this);
        title.setText(getString(R.string.ask_user_title));
        title.setTextSize(18);
        box.addView(title);

        TextView questionView = new TextView(this);
        questionView.setText(question == null ? "" : question);
        questionView.setTextSize(16);
        questionView.setPadding(0, pad / 2, 0, pad / 2);
        box.addView(questionView);

        if (task != null && !task.trim().isEmpty()) {
            TextView taskView = new TextView(this);
            taskView.setText(getString(R.string.ask_user_task_format, task.trim()));
            taskView.setTextSize(12);
            box.addView(taskView);
        }

        mAnswer = new EditText(this);
        mAnswer.setHint(R.string.ask_user_answer_hint);
        mAnswer.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        mAnswer.setMinLines(2);
        mAnswer.setGravity(Gravity.TOP);
        box.addView(mAnswer);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, pad / 2, 0, 0);

        Button skip = new Button(this);
        skip.setText(R.string.ask_user_skip);
        skip.setOnClickListener(v -> finishWithAnswer(""));

        Button send = new Button(this);
        send.setText(R.string.ask_user_send);
        send.setOnClickListener(v -> finishWithAnswer(
                mAnswer.getText() == null ? "" : mAnswer.getText().toString().trim()));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        buttons.addView(skip, lp);
        buttons.addView(send, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(buttons);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        setContentView(scroll);

        mCancelReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null && ACTION_ASK_CANCEL.equals(intent.getAction())) {
                    // Do not send an answer: the service already abandoned this
                    // question (pause/stop/timeout).
                    finish();
                }
            }
        };
        registerReceiver(mCancelReceiver, new IntentFilter(ACTION_ASK_CANCEL),
                Context.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onDestroy() {
        if (mCancelReceiver != null) {
            try {
                unregisterReceiver(mCancelReceiver);
            } catch (Exception ignored) {
                // already unregistered
            }
            mCancelReceiver = null;
        }
        super.onDestroy();
    }

    /** Back / dismiss = skip: the task continues without an answer. */
    @Override
    public void onBackPressed() {
        finishWithAnswer("");
    }

    private void finishWithAnswer(String answer) {
        if (isFinishing()) {
            return;
        }
        Intent intent = new Intent(AIPhoneAssistantService.ACTION_ASK_ANSWER);
        intent.setPackage(getPackageName());
        intent.putExtra(AIPhoneAssistantService.EXTRA_ANSWER, answer);
        sendBroadcast(intent);
        finish();
    }
}
