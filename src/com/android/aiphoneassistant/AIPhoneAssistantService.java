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

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.PointF;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main AI Phone Assistant Service.
 *
 * Owns one task lifecycle at a time:
 *   pending (set via ChatActivity / Settings / boot) → beginExecution():
 *   show the interrupt bar + live foreground notification, then run the
 *   see → think → act loop on a background capture thread:
 *     1. Captures the screen (WindowManager captureDisplay, with a mirror
 *        VirtualDisplay fallback).
 *     2. When {@link FrameChangeDetector} decides a settled, meaningful change
 *        happened, sends the frame to the configured LLM with the task.
 *     3. Injects the returned action via InputManager, recording each action
 *        node (description + screenshot) in the {@link ChatStore}.
 *   → end paths, all of which deactivate the service again:
 *     - the model replies done (summary) → result notification,
 *     - the user interrupts (triple-tap on the interrupt bar, confirm dialog),
 *     - the stale-task watchdog exhausts / repeated LLM errors → stalled.
 *   A new task arriving later re-activates the service.
 *
 * While executing, three quick taps on the interrupt bar PAUSE the loop and
 * open a confirm dialog: continue resumes (the frame detector re-baselines),
 * stop takes the interrupt path. During each input injection the interrupt bar
 * is briefly made non-touchable so the injected events reach the app.
 */
public class AIPhoneAssistantService extends Service {
    private static final String TAG = "AIPhoneAssistant";

    /** Broadcast sent by {@link AskUserActivity} with the user's answer. */
    public static final String ACTION_ASK_ANSWER =
            "com.android.aiphoneassistant.action.ASK_ANSWER";
    public static final String EXTRA_ANSWER = "answer";
    /** How long to wait for an answer before continuing without one. */
    private static final long ASK_TIMEOUT_MS = 180000;
    private static final int MAX_ASKS_PER_TASK = 3;

    public static final String ACTION_ACTIVATE =
            "com.android.aiphoneassistant.action.ACTIVATE";
    public static final String ACTION_INTERRUPT =
            "com.android.aiphoneassistant.action.INTERRUPT";
    /** Resume a paused / taken-over task from the dialog, a notification action
     *  or WP3 live chat. Optionally carries {@link #EXTRA_STEERING} text. */
    public static final String ACTION_STEER =
            "com.android.aiphoneassistant.action.STEER";
    /** Resume a paused / taken-over task without steering text. */
    public static final String ACTION_RESUME =
            "com.android.aiphoneassistant.action.RESUME";
    /** Extra on {@link #ACTION_STEER}: user steering / correction text. */
    public static final String EXTRA_STEERING = "steering";

    /** Broadcast on every task-state change; ChatActivity listens and refreshes. */
    public static final String BROADCAST_STATE_CHANGED =
            "com.android.aiphoneassistant.STATE_CHANGED";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_TASK = "task";
    public static final String EXTRA_CONV = "conv";

    private static final String NOTIFICATION_CHANNEL_ID = "ai_phone_assistant";
    private static final int NOTIFICATION_ID = 1001;
    private static final String RESULT_CHANNEL_ID = "ai_task_result";
    private static final int RESULT_NOTIFICATION_ID = 1002;
    // PendingIntent request codes for the notification's "Continue" action.
    private static final int REQUEST_RESUME = 1101;

    // How long to leave the "acting" overlay up after injecting an action
    private static final long ACT_HIDE_DELAY_MS = 220;
    // Keep the interrupt bar non-touchable this long after the last injected
    // event, so the injection has been dispatched before touches are captured
    // by the bar again.
    private static final long BAR_RETOUCH_DELAY_MS = 120;
    // Window transitions from open_uri need time to draw before the next
    // capture; otherwise the model sees the old screen again.
    private static final long APP_LAUNCH_SETTLE_MS = 900;
    // Only log the first of a run of consecutive capture failures
    private static final int CAPTURE_FAILURE_LOG_THRESHOLD = 3;
    // Give up (stalled) after this many consecutive LLM request failures
    private static final int MAX_CONSECUTIVE_LLM_ERRORS = 5;
    // Hard bound for one LLM round. Slow-dripping responses can evade the
    // HTTP read timeout; without this the loop would freeze forever with
    // mAnalyzing stuck true (the watchdog lives inside the skipped block).
    private static final long ANALYZE_TIMEOUT_MS = 300000;
    // How many recent actions are included in the prompt
    private static final int PROMPT_ACTION_HISTORY = 8;
    // How many device observations (list_apps / open_app results) to keep
    private static final int PROMPT_OBSERVATION_LIMIT = 6;
    // Hard cap on one observation: a list_apps answer is naturally long
    private static final int OBSERVATION_MAX_CHARS = 2400;
    private static final int TASK_TITLE_MAX_LEN = 40;

    // Stale-task watchdog: when a task is executing but nothing has been
    // escalated for STALE_TASK_REANALYZE_MS (e.g. the model returned the
    // screen to an already-analyzed state), force a re-analysis so the model
    // gets another chance. Bounded by MAX_FORCED_REANALYSES consecutive
    // forced rounds: if the last forced round still yields no action the
    // task is declared stalled and the service deactivates. A natural
    // (change-driven) escalation refills the budget.
    private static final long STALE_TASK_REANALYZE_MS = 20000;
    private static final int MAX_FORCED_REANALYSES = 3;
    private long mLastEscalationAtMs;
    private int mForcedReanalyses = 0;
    // True when the current analysis was triggered by the watchdog (read on
    // the capture thread only).
    private boolean mForcedRound = false;

    private final IBinder mBinder = new AIPhoneAssistantBinder();
    private final AtomicBoolean mIsRunning = new AtomicBoolean(false);
    private final AtomicBoolean mAnalyzing = new AtomicBoolean(false);
    private final AtomicBoolean mPaused = new AtomicBoolean(false);
    // ask_user handshake: the capture thread waits on mAskLock until
    // AskUserActivity broadcasts the answer (or the wait is aborted).
    private final Object mAskLock = new Object();
    private String mAskAnswer;
    private boolean mAskAnswered;
    private int mAskCount;
    private BroadcastReceiver mAskReceiver;
    // Set when the user confirms the stop dialog; makes the loop and any
    // in-flight work wind down at the next checkpoint.
    private volatile boolean mInterrupted = false;

    private static final AtomicBoolean sRunning = new AtomicBoolean(false);

    private HandlerThread mCaptureThread;
    private Handler mCaptureHandler;
    private Handler mMainHandler;

    // Subsystems
    /** Privileged operations (capture, input injection, UI tree) for this process. */
    private PrivilegedBackend mBackend;
    private LLMClientService mLLMClientService;
    private FrameChangeDetector mFrameDetector;
    private OverlayController mOverlayController;
    private ChatStore mChatStore;

    // Task lifecycle (capture thread unless noted)
    private volatile String mCurrentTask;
    private volatile long mConvId;
    private Bitmap mCurrentFrame;
    private final List<String> mActionHistory = new ArrayList<>();
    /**
     * Non-visual results (list_apps catalogue slices, open_app failures) that
     * the next prompt must see. Bounded: a full app catalogue would consume
     * the whole context for no benefit.
     */
    private final List<String> mObservations = new ArrayList<>();
    private int mConsecutiveLlmErrors = 0;
    private int mConsecutiveCaptureFailures = 0;
    // Fast/strong cascade: number of rounds in a row where the fast model
    // produced no action (none/wait). Two in a row escalates to the strong
    // model; any executed action resets it.
    private int mConsecutiveNoAction = 0;
    // Stuck detection for the fast/strong cascade: a perceptual signature of
    // the last analysed frame and repeated-action bookkeeping. When the same
    // screen keeps coming back (or the same action is issued twice), the fast
    // model is looping and the strong model is called to judge instead.
    private int[] mLastScreenLuma = null;
    private int mRepeatedScreenRounds = 0;
    private String mLastActionDesc = "";
    private int mRepeatedActionCount = 0;
    // Generation counter for the in-flight analysis; bumped whenever a round
    // ends, is superseded or is cancelled (pause / steering) so a late timeout
    // or cancelled callback knows it is stale.
    private final AtomicInteger mAnalyzeGen = new AtomicInteger(0);
    // Throttle the "overlay unavailable" toast (once per task / 15 s).
    private long mLastOverlayUnavailableToastAt = 0L;
    /** Force the next captured frame to be analysed even without a visual change. */
    private volatile boolean mForceNextAnalysis = false;

    /** Cheap liveness check for the UI (ChatActivity header). */
    public static boolean isRunning() {
        return sRunning.get();
    }

    /**
     * Deliver steering text to the currently running task (WP3 live chat,
     * notification helpers, tests). Does nothing when no task is active: these
     * actions never start a new task. Equivalent to sending
     * {@link #ACTION_STEER} with {@link #EXTRA_STEERING}.
     */
    public static void requestSteering(Context context, String text) {
        requestServiceAction(context, ACTION_STEER, text);
    }

    /** Resume a paused task without steering text (same as {@link #ACTION_RESUME}). */
    public static void requestResume(Context context) {
        requestServiceAction(context, ACTION_RESUME, null);
    }

    private static void requestServiceAction(Context context, String action, String steering) {
        if (context == null) {
            return;
        }
        if (!sRunning.get()) {
            Log.i(TAG, "Ignoring " + action + ": no active task");
            return;
        }
        Intent intent = new Intent(context, AIPhoneAssistantService.class);
        intent.setAction(action);
        if (steering != null) {
            intent.putExtra(EXTRA_STEERING, steering);
        }
        try {
            context.startService(intent);
        } catch (IllegalStateException e) {
            // Background start restriction: the service is already foreground
            // when a task is active, so the foreground variant is allowed.
            try {
                context.startForegroundService(intent);
            } catch (Exception e2) {
                Log.w(TAG, "Failed to deliver " + action, e2);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to deliver " + action, e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "AI Phone Assistant Service created");
        sRunning.set(true);

        mMainHandler = new Handler(Looper.getMainLooper());

        mCaptureThread = new HandlerThread("AIPhoneAssistant-Capture");
        mCaptureThread.start();
        mCaptureHandler = new Handler(mCaptureThread.getLooper());

        mBackend = PrivilegedBackendManager.create(this);
        Log.i(TAG, "Privileged backend: "
                + PrivilegedBackendManager.get(this).getStatus());
        mLLMClientService = new LLMClientService(this);
        mFrameDetector = new FrameChangeDetector();
        mOverlayController = new OverlayController(this, mMainHandler);
        mOverlayController.setOverlayUnavailableListener(this::onOverlayUnavailable);
        mChatStore = new ChatStore(this);
        TextInputAccessibilityService.ensureEnabled(this);

        mAskReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !ACTION_ASK_ANSWER.equals(intent.getAction())) {
                    return;
                }
                synchronized (mAskLock) {
                    mAskAnswer = intent.getStringExtra(EXTRA_ANSWER);
                    mAskAnswered = true;
                    mAskLock.notifyAll();
                }
            }
        };
        registerReceiver(mAskReceiver, new IntentFilter(ACTION_ASK_ANSWER),
                Context.RECEIVER_NOT_EXPORTED);

        createNotificationChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null && intent.getAction() != null
                ? intent.getAction() : ACTION_ACTIVATE;
        Log.i(TAG, "AI Phone Assistant Service started (action=" + action + ")");

        // Resume/steering entries (dialog, notification action, WP3 live chat).
        // Only meaningful for a task that is already running or paused; these
        // actions must never start a new task (that is ACTION_ACTIVATE only).
        if (ACTION_STEER.equals(action) || ACTION_RESUME.equals(action)) {
            String steering = ACTION_STEER.equals(action)
                    ? intent.getStringExtra(EXTRA_STEERING) : "";
            if (mIsRunning.get()) {
                if (mInterrupted) {
                    // Task is already winding down; let it finish cleanly.
                    Log.i(TAG, "Ignoring " + action + ": task is winding down");
                    return START_STICKY;
                }
                if (resumeWithSteering(steering)) {
                    return START_STICKY;
                }
            }
            Log.i(TAG, "Ignoring " + action + ": no active task to resume");
            // A fresh service start from a stale notification action must still
            // honour the startForegroundService() contract before stopping.
            startForeground(NOTIFICATION_ID, buildFgNotification(
                    getString(R.string.notification_starting)));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildFgNotification(
                getString(R.string.notification_starting)));

        if (ACTION_INTERRUPT.equals(action)) {
            if (mIsRunning.get()) {
                beginInterrupt();
            } else {
                stopSelf();
            }
            return START_STICKY;
        }

        SharedPreferences prefs = LLMClientService.getPrefs(this);
        if (!prefs.getBoolean(LLMClientService.KEY_ENABLED, false)) {
            Log.i(TAG, "Assistant disabled; not activating");
            stopSelf();
            return START_NOT_STICKY;
        }

        if (mIsRunning.compareAndSet(false, true)) {
            mLastEscalationAtMs = System.currentTimeMillis();
            mForcedReanalyses = 0;
            mCaptureHandler.post(mBackend::initialize);
            mCaptureHandler.post(mCaptureRunnable);
        }
        mCaptureHandler.post(this::beginExecution);

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "AI Phone Assistant Service stopping");
        if (mAskReceiver != null) {
            try {
                unregisterReceiver(mAskReceiver);
            } catch (Exception ignored) {
                // already unregistered
            }
            mAskReceiver = null;
        }
        cancelAskDialog();
        sRunning.set(false);
        mIsRunning.set(false);
        mInterrupted = true;
        wakeAskWaiter();

        // If the service is torn down mid-task (user flipped the master
        // switch, system killed us), record the stop in the chat so the UI
        // does not keep claiming a task is running.
        String state = ChatStore.getTaskState(this);
        if (ChatStore.STATE_EXECUTING.equals(state) || ChatStore.STATE_PAUSED.equals(state)) {
            ChatStore.setTaskState(this, ChatStore.STATE_STOPPED);
            if (mChatStore != null && mConvId > 0) {
                mChatStore.appendStatus(mConvId, getString(R.string.chat_status_stopped));
                mChatStore.updateConversation(mConvId, ChatStore.STATE_STOPPED,
                        getString(R.string.chat_status_stopped));
            }
        }

        if (mCaptureHandler != null) {
            mCaptureHandler.removeCallbacksAndMessages(null);
        }

        if (mLLMClientService != null) {
            mLLMClientService.cancelInFlight();
        }
        if (mBackend != null) {
            mBackend.setAborted(true);
            mBackend.release();
        }
        if (mLLMClientService != null) {
            mLLMClientService.release();
            LLMClientService.unloadLocalModel(this);
        }
        if (mOverlayController != null) {
            mOverlayController.release();
        }

        if (mCaptureThread != null) {
            mCaptureThread.quitSafely();
            try {
                mCaptureThread.join();
            } catch (InterruptedException e) {
                Log.w(TAG, "Interrupted while stopping capture thread", e);
            }
        }

        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    // ------------------------------------------------------------------
    // Task lifecycle
    // ------------------------------------------------------------------

    /** Called on the capture thread: pick up the pending task and activate. */
    private void beginExecution() {
        mAskCount = 0;
        synchronized (mAskLock) {
            mAskAnswered = false;
            mAskAnswer = null;
        }
        String task = ChatStore.getTask(this);
        if (task.isEmpty()) {
            Log.i(TAG, "No task configured; deactivating");
            stopSelf();
            return;
        }
        String state = ChatStore.getTaskState(this);
        if (!ChatStore.STATE_PENDING.equals(state)
                && !ChatStore.STATE_EXECUTING.equals(state)
                && !ChatStore.STATE_PAUSED.equals(state)) {
            // Sticky restart or stray start with a finished/old task: the
            // task must be (re)armed via a new conversation from the UI.
            Log.i(TAG, "Task state is '" + state + "'; not re-executing old task");
            stopSelf();
            return;
        }

        mConvId = ChatStore.getCurrentConvId(this);
        if (mConvId <= 0 || mChatStore.getConversation(mConvId) == null) {
            // Fallback for start paths that did not create a conversation
            // (should not happen; keeps the transcript complete anyway).
            mConvId = mChatStore.createConversation(this, task);
        }

        mCurrentTask = task;
        ChatStore.setTaskState(this, ChatStore.STATE_EXECUTING);
        mChatStore.updateConversation(mConvId, ChatStore.STATE_EXECUTING, task);
        mInterrupted = false;
        mPaused.set(false);
        mBackend.setAborted(false);
        mActionHistory.clear();
        mObservations.clear();
        mForceNextAnalysis = false;
        mLastOverlayUnavailableToastAt = 0L;
        // Enumerating a few hundred packages costs a second; get it off the
        // capture thread before the model first asks for apps.
        AppCatalog.warmUp(this);
        mForcedReanalyses = 0;
        mForcedRound = false;
        mConsecutiveLlmErrors = 0;
        mConsecutiveCaptureFailures = 0;
        mConsecutiveNoAction = 0;
        mLastScreenLuma = null;
        mRepeatedScreenRounds = 0;
        mLastActionDesc = "";
        mRepeatedActionCount = 0;
        mLastEscalationAtMs = System.currentTimeMillis();

        mChatStore.appendStatus(mConvId, getString(R.string.chat_status_started_format, shorten(task)));
        broadcastState(ChatStore.STATE_EXECUTING);
        updateFgNotification(getString(R.string.notification_observing));
        mOverlayController.showInterruptBar(mInterruptBarListener);
    }

    /**
     * Main loop: capture at the configured interval and escalate to the LLM
     * when the frame detector decides the change is worth analyzing. Paused
     * while the interrupt confirm dialog is up.
     */
    private final Runnable mCaptureRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mIsRunning.get()) {
                return;
            }

            int intervalMs = LLMClientService.getPrefs(AIPhoneAssistantService.this)
                    .getInt(LLMClientService.KEY_CAPTURE_INTERVAL,
                            LLMClientService.DEFAULT_CAPTURE_INTERVAL_MS);

            if (mPaused.get() || mInterrupted) {
                mCaptureHandler.postDelayed(this, Math.max(intervalMs, 100));
                return;
            }

            boolean configured = LLMClientService.isConfigured(AIPhoneAssistantService.this)
                    && mCurrentTask != null && !mCurrentTask.trim().isEmpty();

            try {
                boolean overlayVisible = mOverlayController != null
                        && mOverlayController.isVisible();
                // Skip capture while an LLM request is in flight or the overlay is up:
                // its own pixels would feed the change detector and could self-trigger.
                if (configured && !overlayVisible && mAnalyzing.compareAndSet(false, true)) {
                    Bitmap screenshot = captureScreen();

                    if (screenshot != null) {
                        mConsecutiveCaptureFailures = 0;
                        long now = System.currentTimeMillis();
                        boolean stale = now - mLastEscalationAtMs >= STALE_TASK_REANALYZE_MS;
                        // A device action (open_app / list_apps) may leave the
                        // screen unchanged but always produces new information
                        // for the model, so analyse the very next frame.
                        boolean forceNow = mForceNextAnalysis;
                        boolean allowForce = forceNow
                                || (stale && mForcedReanalyses < MAX_FORCED_REANALYSES);
                        boolean escalate;
                        if (allowForce) {
                            escalate = mFrameDetector.forceAnalyze(screenshot);
                            if (escalate) {
                                if (forceNow) {
                                    mForceNextAnalysis = false;
                                    mForcedReanalyses = 0;
                                    mForcedRound = false;
                                } else {
                                    mForcedReanalyses++;
                                    mForcedRound = true;
                                    Log.i(TAG, "Stale-task watchdog: forcing re-analysis (#"
                                            + mForcedReanalyses + ", no escalation for "
                                            + sinceEscalationSeconds(mLastEscalationAtMs, now)
                                            + "s)");
                                }
                            }
                        } else {
                            escalate = mFrameDetector.shouldAnalyze(screenshot);
                            if (escalate) {
                                // a natural change refills the watchdog budget
                                mForcedReanalyses = 0;
                                mForcedRound = false;
                            }
                        }
                        if (escalate) {
                            analyzeWithLLM(screenshot);
                        } else {
                            mAnalyzing.set(false);
                        }
                    } else {
                        mAnalyzing.set(false);
                        if (++mConsecutiveCaptureFailures == CAPTURE_FAILURE_LOG_THRESHOLD) {
                            Log.e(TAG, "Screen capture keeps failing ("
                                    + mConsecutiveCaptureFailures + " attempts)");
                        }
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Error during screen capture", e);
                mAnalyzing.set(false);
            }

            long nextDelayMs = Math.max(intervalMs, 100);
            if (!mPaused.get() && !mInterrupted
                    && mFrameDetector != null && mFrameDetector.isAwaitingSettle()) {
                nextDelayMs = Math.min(nextDelayMs, 150);
            }
            mCaptureHandler.postDelayed(this, nextDelayMs);
        }
    };

    private static long sinceEscalationSeconds(long lastEscalationAtMs, long now) {
        return Math.max(0, (now - lastEscalationAtMs) / 1000);
    }

    /**
     * Coarse 16x16 luma sample of a frame. Used only to detect "the same screen
     * keeps coming back" - the trigger for escalating from the fast model to
     * the strong model. A tolerant per-pixel comparison rather than an exact
     * hash, so status-bar clocks or a blinking cursor do not count as a change.
     */
    private static int[] screenLuma(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return null;
        }
        Bitmap small = null;
        try {
            small = Bitmap.createScaledBitmap(bitmap, 16, 16, false);
            int[] px = new int[16 * 16];
            small.getPixels(px, 0, 16, 0, 0, 16, 16);
            int[] luma = new int[px.length];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                luma[i] = (((c >> 16) & 0xff) * 30 + ((c >> 8) & 0xff) * 59
                        + (c & 0xff) * 11) / 100;
            }
            return luma;
        } catch (Exception e) {
            return null;
        } finally {
            if (small != null && small != bitmap) {
                small.recycle();
            }
        }
    }

    /** Whether two 16x16 luma samples are effectively the same screen. */
    private static boolean isSameScreen(int[] a, int[] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        int total = 0;
        for (int i = 0; i < a.length; i++) {
            total += Math.abs(a[i] - b[i]);
        }
        return total <= (a.length * 4); // mean absolute difference <= 4/255
    }

    /**
     * Send the frame to the LLM and act on the reply. The mAnalyzing flag is
     * already set by the caller; it is cleared on completion (including
     * errors).
     */
    private void analyzeWithLLM(Bitmap screenshot) {
        mLastEscalationAtMs = System.currentTimeMillis();
        mCurrentFrame = screenshot;
        if (mOverlayController != null) {
            mOverlayController.showThinking();
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_THINKING);
        }
        updateFgNotification(getString(R.string.notification_thinking));

        final int gen = mAnalyzeGen.incrementAndGet();
        mCaptureHandler.removeCallbacks(mAnalyzeTimeout);
        mCaptureHandler.postDelayed(mAnalyzeTimeout, ANALYZE_TIMEOUT_MS);

        // captureDisplay returns the screen at native resolution, so when the
        // display metrics are unknown the screenshot's own size is the
        // correct mapping target (scale = 1).
        int screenW = mBackend.getDisplayWidth(Display.DEFAULT_DISPLAY);
        int screenH = mBackend.getDisplayHeight(Display.DEFAULT_DISPLAY);
        if (screenW <= 0 || screenH <= 0) {
            screenW = screenshot.getWidth();
            screenH = screenshot.getHeight();
        }

        // Stuck detection ("small model acts immediately; call the big model
        // when it is visibly looping"): compare a cheap 16x16 perceptual
        // signature with the previous analysed frame. Two identical frames in
        // a row means the fast model is spinning on the same screen.
        int[] luma = screenLuma(screenshot);
        if (isSameScreen(mLastScreenLuma, luma)) {
            mRepeatedScreenRounds++;
        } else {
            mRepeatedScreenRounds = 0;
            mLastScreenLuma = luma;
        }
        boolean screenLoop = mRepeatedScreenRounds >= 2;
        if (screenLoop && mRepeatedScreenRounds == 2) {
            Log.i(TAG, "Stuck: same screen analysed 3 rounds in a row; escalating");
            Log.i(TAG, "The screen has not changed for 3 rounds; the previous "
                    + "actions are likely looping. Try a different strategy (go back, "
                    + "or open the app again).");
        }
        boolean actionLoop = mRepeatedActionCount >= 2;

        // Fast/strong cascade: the fast model handles routine steps; only a
        // stuck loop (repeated screen/action, watchdog round, two no-op rounds,
        // or a request failure) escalates to the configured strong model.
        boolean preferStrong = mForcedRound
                || mConsecutiveNoAction >= 2
                || mConsecutiveLlmErrors >= 1
                || screenLoop
                || actionLoop;
        // WP2 Step 2.4: one UI-tree snapshot per analysis round. Disabled or
        // empty dumps leave the screenshot-only path untouched; pause/confirm
        // paths never dump because they do not call analyzeWithLLM.
        String uiTree = dumpUiTreeForRound();
        mLLMClientService.analyzeScreen(screenshot,
                screenW,
                screenH,
                mCurrentTask,
                recentActionHistory(),
                recentObservations(),
                preferStrong,
                uiTree,
                new LLMClientService.LLMCallback() {
            @Override
            public void onDecision(LLMClientService.LLMDecision decision) {
                // Inject on the capture (background) thread, never the UI thread:
                // the injectors block with Thread.sleep and would freeze the UI.
                mCaptureHandler.post(() -> {
                    if (gen != mAnalyzeGen.get()) {
                        Log.i(TAG, "Ignoring late LLM decision (superseded or cancelled)");
                        return;
                    }
                    endAnalyzeRound();
                    if (mPaused.get() || mInterrupted) {
                        // Pause/stop raced with the response: drop the stale
                        // decision. The next analysis after resume re-reads the
                        // screen and the latest steering observation.
                        Log.i(TAG, "Ignoring in-flight LLM decision: task paused/interrupted");
                        mAnalyzing.set(false);
                        if (mOverlayController != null) {
                            mOverlayController.hide();
                        }
                        return;
                    }
                    handleDecision(decision);
                });
            }

            @Override
            public void onInterrupted() {
                mCaptureHandler.post(() -> {
                    if (gen != mAnalyzeGen.get()) {
                        return;
                    }
                    endAnalyzeRound();
                    mAnalyzing.set(false);
                    if (mOverlayController != null) {
                        mOverlayController.hide();
                    }
                });
            }

            @Override
            public void onError(String error) {
                Log.e(TAG, "LLM analysis error: " + error);
                mCaptureHandler.post(() -> {
                    if (gen != mAnalyzeGen.get()) {
                        Log.i(TAG, "Ignoring late LLM error (superseded or cancelled)");
                        return;
                    }
                    endAnalyzeRound();
                    handleLlmError();
                });
            }
        });
    }

    /**
     * Capture the compact UI tree for the current analysis round (WP2 Step
     * 2.4). Returns null when the setting is off, the backend fails, or the
     * dump is empty, so the caller falls back to screenshot-only analysis.
     * Runs on the capture thread once per analysis; failures never abort the
     * round.
     */
    private String dumpUiTreeForRound() {
        SharedPreferences prefs = LLMClientService.getPrefs(this);
        if (!prefs.getBoolean(LLMClientService.KEY_USE_UI_TREE,
                LLMClientService.DEFAULT_USE_UI_TREE)) {
            return null;
        }
        long t0 = SystemClock.elapsedRealtime();
        try {
            String json = mBackend.dumpUiTree(Display.DEFAULT_DISPLAY);
            long ms = SystemClock.elapsedRealtime() - t0;
            if (json == null || json.trim().isEmpty()) {
                Log.w(TAG, "UI tree dump empty (" + ms + " ms); using screenshot only");
                return null;
            }
            Log.i(TAG, "UI tree dump: " + json.length() + " chars in " + ms + " ms");
            return json;
        } catch (Exception e) {
            Log.w(TAG, "UI tree dump failed; using screenshot only", e);
            return null;
        }
    }

    private List<String> recentActionHistory() {
        int from = Math.max(0, mActionHistory.size() - PROMPT_ACTION_HISTORY);
        return new ArrayList<>(mActionHistory.subList(from, mActionHistory.size()));
    }

    /**
     * Execute device-level actions: {@code open_app} / {@code open_shortcut} /
     * {@code list_apps} / {@code open_uri} / {@code expand_notifications} /
     * {@code expand_quick_settings}. They are not input injections; the outcome
     * rides into the next prompt as an observation. Runs on the capture thread;
     * the catalogue is usually warm because the task start kicked a background
     * build.
     */
    private void handleDeviceAction(InputInjectionService.InputAction action) {
        String desc;
        String observation;
        if (mOverlayController != null) {
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_ACTING);
        }
        if (action.type == InputInjectionService.ActionType.LIST_APPS) {
            AppCatalog catalog = AppCatalog.get(this);
            String query = action.query == null ? "" : action.query.trim();
            // Long answers are useful for a broad query, but they must not
            // crowd out the action history in the prompt.
            int limit = query.isEmpty() ? 30 : 25;
            observation = catalog.describeForPrompt(query, limit);
            desc = getString(R.string.chat_action_list_apps_format,
                    query.isEmpty() ? "*" : query);
        } else if (action.type == InputInjectionService.ActionType.OPEN_SHORTCUT) {
            String requested = action.app == null ? "" : action.app.trim();
            String wanted = action.shortcut == null ? "" : action.shortcut.trim();
            AppCatalog catalog = AppCatalog.get(this);
            AppCatalog.App app = catalog.resolve(requested);
            String failure = null;
            String shortcutId = null;
            if (app == null) {
                failure = getString(R.string.observation_open_app_unknown_format, requested);
            } else {
                shortcutId = app.resolveShortcutId(wanted);
                if (shortcutId == null) {
                    failure = "No shortcut matching \"" + wanted + "\" in " + app.label;
                } else {
                    try {
                        LauncherApps launcherApps = getSystemService(LauncherApps.class);
                        if (launcherApps == null) {
                            failure = "LauncherApps service unavailable";
                        } else {
                            launcherApps.startShortcut(app.pkg, shortcutId, null, null,
                                    android.os.Process.myUserHandle());
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Shortcut launch failed: " + app.pkg + "/" + shortcutId, e);
                        failure = "Shortcut launch failed: " + e.getMessage();
                    }
                }
            }
            if (failure != null) {
                observation = failure;
                desc = "open_shortcut failed: " + requested + " / " + wanted;
            } else {
                observation = "Opened shortcut \"" + wanted + "\" (" + shortcutId + ") in "
                        + app.label;
                desc = "Opened " + app.label + " shortcut: " + wanted;
                mFrameDetector.notifyActionInjected();
                sleepQuietly(APP_LAUNCH_SETTLE_MS);
            }
        } else if (action.type == InputInjectionService.ActionType.OPEN_URI) {
            String uri = action.uri == null ? "" : action.uri.trim();
            if (uri.isEmpty()) {
                Log.w(TAG, "open_uri without a uri");
                observation = "open_uri failed: no uri provided.";
                desc = "open_uri failed: no uri";
            } else if (!AppCatalog.isSafeUriScheme(uri)) {
                Log.w(TAG, "open_uri blocked unsafe scheme: " + shorten(uri));
                observation = "open_uri blocked: unsafe URI scheme in " + shorten(uri);
                desc = "open_uri blocked: " + shorten(uri);
            } else {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    observation = "Opened URI: " + shorten(uri);
                    desc = "Opened URI: " + shorten(uri);
                    mFrameDetector.notifyActionInjected();
                    sleepQuietly(APP_LAUNCH_SETTLE_MS);
                } catch (Exception e) {
                    Log.w(TAG, "open_uri failed: " + uri, e);
                    observation = "open_uri failed for " + shorten(uri) + ": "
                            + String.valueOf(e.getMessage());
                    desc = "open_uri failed: " + uri;
                }
            }
        } else if (action.type == InputInjectionService.ActionType.EXPAND_NOTIFICATIONS
                || action.type == InputInjectionService.ActionType.EXPAND_QUICK_SETTINGS) {
            boolean notifications = action.type
                    == InputInjectionService.ActionType.EXPAND_NOTIFICATIONS;
            desc = notifications ? "expand_notifications" : "expand_quick_settings";
            boolean expanded = false;
            try {
                // Route through the privileged backend: System mode calls
                // StatusBarManager in-process; Shizuku/Root perform the same
                // operation in the worker (standalone builds cannot use the
                // hidden StatusBarManager / panel permission directly).
                expanded = mBackend.executeAction(action);
            } catch (Exception e) {
                Log.w(TAG, "Panel expand failed", e);
            }
            if (expanded) {
                desc = notifications ? "Notification shade opened" : "Quick settings opened";
                observation = notifications ? "Notification shade opened."
                        : "Quick settings opened.";
                mFrameDetector.notifyActionInjected();
                sleepQuietly(500);
            } else {
                observation = desc + " failed: panel expand unavailable.";
            }
        } else {
            String requested = action.app == null ? "" : action.app.trim();
            AppCatalog catalog = AppCatalog.get(this);
            AppCatalog.App app = catalog.resolve(requested);
            if (app == null) {
                observation = getString(R.string.observation_open_app_unknown_format, requested);
                desc = getString(R.string.chat_action_open_app_failed_format, requested);
            } else {
                Intent intent = AppCatalog.buildLaunchIntent(this, app, action.uri);
                String failure = null;
                if (intent == null) {
                    failure = getString(R.string.observation_open_app_no_intent_format, app.label);
                } else {
                    try {
                        startActivity(intent);
                    } catch (Exception e) {
                        Log.w(TAG, "Launch failed for " + app.pkg, e);
                        failure = getString(R.string.observation_open_app_failed_format,
                                app.label, String.valueOf(e.getMessage()));
                    }
                }
                if (failure != null) {
                    observation = failure;
                    desc = getString(R.string.chat_action_open_app_failed_format, requested);
                } else {
                    observation = getString(R.string.observation_open_app_ok_format,
                            app.label, app.pkg);
                    desc = action.uri == null || action.uri.isEmpty()
                            ? getString(R.string.chat_action_open_app_format, app.label)
                            : getString(R.string.chat_action_open_app_uri_format,
                                    app.label, action.uri);
                    // The window transition is a real change; give the target
                    // app time to draw before the next capture.
                    mFrameDetector.notifyActionInjected();
                    sleepQuietly(APP_LAUNCH_SETTLE_MS);
                }
            }
        }

        Log.i(TAG, "Device action: " + desc + " -> " + shorten(observation));
        addObservation(observation);
        if (desc.equals(mLastActionDesc)) {
            mRepeatedActionCount++;
        } else {
            mLastActionDesc = desc;
            mRepeatedActionCount = 0;
        }
        mActionHistory.add(desc);
        mChatStore.appendAction(mConvId, desc, mCurrentFrame);
        mForcedReanalyses = 0;
        mForcedRound = false;
        // The observation is only useful if the model gets another round, and a
        // list_apps answer or failed launch does not change the screen at all.
        mForceNextAnalysis = true;
        broadcastState(ChatStore.STATE_EXECUTING);
        updateFgNotification(getString(R.string.notification_acting_format, desc));
        if (mOverlayController != null) {
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
        }
    }

    /** Device observations since the task started, oldest first. */
    private List<String> recentObservations() {
        return new ArrayList<>(mObservations);
    }

    /** Append one observation, keeping the ring bounded. */
    private void addObservation(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        String flat = text.trim();
        if (flat.length() > OBSERVATION_MAX_CHARS) {
            flat = flat.substring(0, OBSERVATION_MAX_CHARS) + "…";
        }
        mObservations.add(flat);
        while (mObservations.size() > PROMPT_OBSERVATION_LIMIT) {
            mObservations.remove(0);
        }
    }

    /** Mark the current analysis round as finished and cancel its timeout. */
    private void endAnalyzeRound() {
        mAnalyzeGen.incrementAndGet();
        mCaptureHandler.removeCallbacks(mAnalyzeTimeout);
    }

    /**
     * Cancel the in-flight LLM round and invalidate its pending callbacks.
     * Safe from any thread (used by pause, stop and live steering).
     */
    private void invalidateInFlightAnalysis() {
        mAnalyzeGen.incrementAndGet();
        if (mCaptureHandler != null) {
            mCaptureHandler.removeCallbacks(mAnalyzeTimeout);
        }
        mAnalyzing.set(false);
        if (mLLMClientService != null) {
            mLLMClientService.cancelInFlight();
        }
    }

    /** Abort the in-flight LLM request when one round exceeds the hard bound;
     *  a bit later, force-recover the loop in case even the cancel stalls. */
    private final Runnable mAnalyzeTimeout = new Runnable() {
        @Override
        public void run() {
            if (!mIsRunning.get()) {
                return;
            }
            if (mAnalyzing.get()) {
                Log.w(TAG, "LLM round exceeded " + ANALYZE_TIMEOUT_MS + " ms; aborting");
                mLLMClientService.cancelInFlight();
                mCaptureHandler.postDelayed(() -> {
                    if (mAnalyzing.get() && mIsRunning.get()) {
                        Log.w(TAG, "LLM round still stuck; force-recovering loop");
                        endAnalyzeRound();
                        mAnalyzing.set(false);
                        if (mOverlayController != null) {
                            mOverlayController.hide();
                            mOverlayController.setInterruptBarPhase(
                                    InterruptBarView.PHASE_OBSERVING);
                        }
                    }
                }, ANALYZE_TIMEOUT_MS + 15000);
            }
        }
    };

    /** Wake a capture thread blocked in {@link #askUser(String)} (pause/stop). */
    private void wakeAskWaiter() {
        synchronized (mAskLock) {
            mAskLock.notifyAll();
        }
    }

    /** Dismiss an open ask-user dialog, if any (safe from any thread). */
    private void cancelAskDialog() {
        try {
            Intent intent = new Intent(AskUserActivity.ACTION_ASK_CANCEL);
            intent.setPackage(getPackageName());
            sendBroadcast(intent);
        } catch (Exception e) {
            Log.w(TAG, "Failed to broadcast ask-user cancel", e);
        }
    }

    /**
     * Ask the user a question and block the capture thread until an answer
     * arrives, the wait is aborted (pause/interrupt) or the timeout expires.
     * Runs on the capture thread on purpose: the frame loop stops while the
     * dialog is up, so no stale decisions are injected while the user is typing.
     *
     * @return the user's answer (may be empty for Skip), or null on timeout/abort
     */
    private String askUser(String question) {
        if (question == null || question.isEmpty() || mInterrupted || !mIsRunning.get()) {
            return null;
        }
        if (mAskCount >= MAX_ASKS_PER_TASK) {
            Log.w(TAG, "ask_user limit reached for this task; continuing without asking");
            return null;
        }
        mAskCount++;
        synchronized (mAskLock) {
            mAskAnswered = false;
            mAskAnswer = null;
        }
        if (mOverlayController != null) {
            mOverlayController.hide();
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
        }
        updateFgNotification(getString(R.string.notification_waiting_answer));
        Log.i(TAG, "ask_user: " + shorten(question));
        try {
            Intent intent = new Intent(this, AskUserActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            intent.putExtra(AskUserActivity.EXTRA_QUESTION, question);
            intent.putExtra(AskUserActivity.EXTRA_TASK, mCurrentTask);
            startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Cannot show ask-user dialog", e);
            return null;
        }
        long deadline = SystemClock.elapsedRealtime() + ASK_TIMEOUT_MS;
        boolean answered;
        String answer;
        synchronized (mAskLock) {
            while (!mAskAnswered && !mInterrupted && !mPaused.get()) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    // Wake at least every 2 s so pause/stop is noticed promptly
                    // even if a notify was missed.
                    mAskLock.wait(Math.min(remaining, 2000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            answered = mAskAnswered;
            answer = mAskAnswer;
        }
        if (!answered) {
            // Timeout or pause/stop: make sure a still-open dialog goes away.
            cancelAskDialog();
        }
        return answered ? answer : null;
    }

    /** Called on the capture thread with the model's decision. */
    private void handleDecision(LLMClientService.LLMDecision decision) {
        try {
            if (mInterrupted || mPaused.get()) {
                // Stop/resume was requested while the request was in flight:
                // skip the stale decision entirely. After a resume the frame
                // detector is re-baselined and the screen is re-analyzed.
                Log.i(TAG, "Skipping stale decision: task paused/interrupted");
                return;
            }
            // A decision (any kind) means the request succeeded; only
            // consecutive failures count towards the stall bound.
            mConsecutiveLlmErrors = 0;

            if (decision.kind == LLMClientService.LLMDecision.Kind.DONE) {
                String summary = decision.summary != null && !decision.summary.trim().isEmpty()
                        ? decision.summary.trim()
                        : getString(R.string.chat_result_default);
                endExecutionDone(summary);
                return;
            }

            if (decision.kind == LLMClientService.LLMDecision.Kind.NONE) {
                // No action = the fast model made no progress; escalate if it
                // happens again. "wait" decisions are actions and reset this.
                mConsecutiveNoAction++;
                if (mForcedRound && mForcedReanalyses >= MAX_FORCED_REANALYSES) {
                    Log.i(TAG, "Watchdog exhausted with no model action; task stalled");
                    endExecutionStalled(null);
                }
                return;
            }

            if (decision.kind == LLMClientService.LLMDecision.Kind.ASK) {
                // The model genuinely cannot proceed without the user: block
                // the capture thread on AskUserActivity (frame loop stops), then
                // feed the answer (or a skip note) into the next round as an
                // observation.
                String question = decision.question == null ? "" : decision.question.trim();
                String answer = askUser(question);
                if (mInterrupted || mPaused.get()) {
                    // Paused/stopped while waiting: drop this stale round rather
                    // than recording a fake "skipped" observation. A pause does
                    // not consume the per-task ask budget: the model can ask
                    // again after the user resumes.
                    if (!mInterrupted) {
                        mAskCount = Math.max(0, mAskCount - 1);
                    }
                    return;
                }
                if (answer != null && !answer.trim().isEmpty()) {
                    addObservation(getString(R.string.observation_user_answer_format,
                            answer.trim()));
                } else {
                    addObservation(getString(R.string.observation_user_skipped));
                }
                mForceNextAnalysis = true;
                mFrameDetector.notifyActionInjected();
                return;
            }

            // ACTION
            if (mInterrupted || mPaused.get()) {
                // Stop/resume was requested while the request was in flight:
                // skip injecting a stale decision. After a resume the frame
                // detector is re-baselined and the screen is re-analyzed.
                return;
            }
            mConsecutiveNoAction = 0;

            // A batch reply runs its gesture steps blindly; the fresh
            // screenshot taken afterwards is the first feedback the model gets.
            if (decision.steps != null && !decision.steps.isEmpty()) {
                executeBatch(decision.steps);
                return;
            }

            // Device-level actions are not input injections: resolve them
            // against the app catalogue / intent / StatusBarManager and let the
            // outcome ride into the next prompt as an observation.
            if (decision.action.type == InputInjectionService.ActionType.OPEN_APP
                    || decision.action.type == InputInjectionService.ActionType.OPEN_SHORTCUT
                    || decision.action.type == InputInjectionService.ActionType.LIST_APPS
                    || decision.action.type == InputInjectionService.ActionType.OPEN_URI
                    || decision.action.type == InputInjectionService.ActionType.EXPAND_NOTIFICATIONS
                    || decision.action.type
                            == InputInjectionService.ActionType.EXPAND_QUICK_SETTINGS) {
                handleDeviceAction(decision.action);
                return;
            }

            PointF point = decision.action.getPrimaryPoint();
            if (mOverlayController != null) {
                if (point != null) {
                    mOverlayController.showActing(point.x, point.y);
                }
                mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_ACTING);
            }
            String desc = describeAction(decision.action);
            updateFgNotification(getString(R.string.notification_acting_format, desc));

            // Let injected events reach the app: the interrupt bar must not
            // capture touches while we are injecting (it covers the middle of
            // the status bar strip).
            mOverlayController.setInterruptBarTouchable(false);
            boolean completed = mBackend.executeAction(decision.action);
            sleepQuietly(BAR_RETOUCH_DELAY_MS);
            mOverlayController.setInterruptBarTouchable(true);

            if (mInterrupted) {
                return;
            }
            if (!completed) {
                Log.i(TAG, "Action aborted by interrupt");
                return;
            }

            mFrameDetector.notifyActionInjected();
            // An executed action is real progress: refill the watchdog
            // budget so typing-heavy tasks (small on-screen deltas) are not
            // starved of re-analyses. Only forced rounds that yield NO
            // action consecutively may exhaust it into a stall.
            mForcedReanalyses = 0;
            mForcedRound = false;
            if (decision.action.type != InputInjectionService.ActionType.WAIT) {
                String executedDesc = decision.historyEntry != null
                        ? decision.historyEntry : desc;
                if (executedDesc.equals(mLastActionDesc)) {
                    mRepeatedActionCount++;
                } else {
                    mLastActionDesc = executedDesc;
                    mRepeatedActionCount = 0;
                }
                mActionHistory.add(executedDesc);
                mChatStore.appendAction(mConvId, desc, mCurrentFrame);
                broadcastState(ChatStore.STATE_EXECUTING);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error executing action", e);
        } finally {
            mAnalyzing.set(false);
            // Let the acting marker finish, then hide and resume capture.
            if (mOverlayController != null && !mPaused.get() && !mInterrupted) {
                mOverlayController.hideDelayed(ACT_HIDE_DELAY_MS);
                mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
            } else if (mOverlayController != null) {
                mOverlayController.hide();
            }
        }
    }

    /**
     * Execute a batch of gesture steps blindly in order (the model decided
     * they do not depend on intermediate screens), then let the normal frame
     * loop take a fresh screenshot. Batch steps are only injection actions.
     */
    private void executeBatch(List<InputInjectionService.InputAction> steps) {
        StringBuilder executed = new StringBuilder();
        PointF firstPoint = steps.get(0).getPrimaryPoint();
        if (mOverlayController != null && firstPoint != null) {
            mOverlayController.showActing(firstPoint.x, firstPoint.y);
        }
        if (mOverlayController != null) {
            mOverlayController.setInterruptBarTouchable(false);
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_ACTING);
        }
        boolean completed = true;
        for (int i = 0; i < steps.size(); i++) {
            if (mInterrupted || mPaused.get()) {
                completed = false;
                break;
            }
            InputInjectionService.InputAction step = steps.get(i);
            String d = describeAction(step);
            updateFgNotification(getString(R.string.notification_acting_format, d));
            if (!mBackend.executeAction(step)) {
                completed = false;
                break;
            }
            if (executed.length() > 0) {
                executed.append("; ");
            }
            executed.append(d);
            if (step.type != InputInjectionService.ActionType.WAIT) {
                sleepQuietly(120);
            }
        }
        sleepQuietly(BAR_RETOUCH_DELAY_MS);
        if (mOverlayController != null) {
            mOverlayController.setInterruptBarTouchable(true);
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
        }
        if (!completed || mInterrupted) {
            return;
        }
        mFrameDetector.notifyActionInjected();
        mForcedReanalyses = 0;
        mForcedRound = false;
        String desc = "batch(" + steps.size() + "): " + executed;
        if (desc.length() > 240) {
            desc = desc.substring(0, 237) + "…";
        }
        if (desc.equals(mLastActionDesc)) {
            mRepeatedActionCount++;
        } else {
            mLastActionDesc = desc;
            mRepeatedActionCount = 0;
        }
        mActionHistory.add(desc);
        mChatStore.appendAction(mConvId, desc, mCurrentFrame);
        broadcastState(ChatStore.STATE_EXECUTING);
    }

    private void handleLlmError() {
        mAnalyzing.set(false);
        if (mOverlayController != null) {
            mOverlayController.hide();
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
        }
        if (mInterrupted || !mIsRunning.get()) {
            return;
        }
        // Repeated request failures must not leave a zombie loop running: if
        // the failure happened on the last watchdog round (no more forcing
        // will occur) or errors pile up back to back, end the task.
        if ((mForcedRound && mForcedReanalyses >= MAX_FORCED_REANALYSES)
                || mConsecutiveLlmErrors + 1 >= MAX_CONSECUTIVE_LLM_ERRORS) {
            endExecutionStalled(getString(R.string.chat_status_error_stalled));
            return;
        }
        mConsecutiveLlmErrors++;
    }

    /**
     * Capture the default display through the privileged backend. The backend
     * core holds the WindowManager capture path, the reflective Android 13..17
     * backend selection and the mirror VirtualDisplay fallback.
     */
    private Bitmap captureScreen() {
        PrivilegedBackend backend = mBackend;
        if (backend == null) {
            return null;
        }
        try {
            return backend.captureFrame(Display.DEFAULT_DISPLAY);
        } catch (Exception e) {
            Log.w(TAG, "Screen capture failed", e);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Pause / interrupt / end paths
    // ------------------------------------------------------------------

    /** Interrupt bar listener — invoked on the UI thread. */
    private final InterruptBarView.Listener mInterruptBarListener =
            new InterruptBarView.Listener() {
        @Override
        public void onInterruptGestureStarted() {
            // Progress toasts below cover the hint; nothing extra needed here.
        }

        @Override
        public void onInterruptGestureProgress(int tapsRemaining) {
            Toast.makeText(AIPhoneAssistantService.this,
                    getString(R.string.toast_tap_n_more_format, tapsRemaining),
                    Toast.LENGTH_SHORT).show();
        }

        @Override
        public void onInterruptRequested() {
            pauseForConfirmation();
        }
    };

    /**
     * Pause the loop and ask the user what to do next (continue / steer /
     * manual takeover / stop). Also used to reopen the dialog after a manual
     * takeover when the user triple-taps the interrupt bar again.
     */
    private void pauseForConfirmation() {
        if (!mIsRunning.get() || mInterrupted) {
            return;
        }
        if (mOverlayController != null && mOverlayController.isConfirmDialogVisible()) {
            return; // already asking
        }
        boolean alreadyPaused = mPaused.get();
        if (!alreadyPaused) {
            mPaused.set(true);
            // If the capture thread is blocked in askUser(), let it return so
            // the pause can take effect, and close the ask dialog underneath.
            wakeAskWaiter();
            cancelAskDialog();
            invalidateInFlightAnalysis();
            ChatStore.setTaskState(this, ChatStore.STATE_PAUSED);
            mChatStore.updateConversation(mConvId, ChatStore.STATE_PAUSED, null);
            if (mOverlayController != null) {
                mOverlayController.hide();
                mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
            }
        }
        // Include a "Continue" action on the notification so the user can
        // resume even if the on-screen dialog cannot be shown (e.g. missing
        // overlay permission in a standalone build).
        updateFgNotification(getString(R.string.notification_paused), true);
        broadcastState(ChatStore.STATE_PAUSED);
        if (mOverlayController != null) {
            mOverlayController.showConfirmDialog(mCurrentTask, mDialogListener);
        }
    }

    private final ConfirmDialogView.Listener mDialogListener = new ConfirmDialogView.Listener() {
        @Override
        public void onContinue() {
            resumeWithSteering("");
        }

        @Override
        public void onSteer(String text) {
            resumeWithSteering(text);
        }

        @Override
        public void onTakeover() {
            takeoverManually();
        }

        @Override
        public void onStopConfirmed() {
            beginInterrupt();
        }
    };

    /**
     * Resume a paused or paused-via-takeover task, optionally with steering
     * text; also accepts steering while the task is running normally.
     *
     * <p>Public and safe to call from the UI thread, a binder thread, the
     * capture thread or WP3 live chat: the state transition is posted to the
     * main thread and the capture-side re-baseline is applied on the capture
     * thread before the loop is unpaused. Returns true when the request was
     * accepted (a task is active), false when no task is running.
     *
     * <p>Empty/blank steering behaves exactly like "continue": the frame
     * detector is re-baselined and the next captured frame is analysed so the
     * model sees whatever the user did on screen while paused. Non-empty
     * steering additionally appends a "User steering: …" observation (and a
     * transcript status line) and forces the next analysis to include it.
     */
    public boolean resumeWithSteering(String text) {
        if (!mIsRunning.get() || mInterrupted || mCaptureHandler == null || mMainHandler == null) {
            Log.i(TAG, "resumeWithSteering ignored: no active task");
            return false;
        }
        final String steering = SteeringPolicy.normalize(text);
        mMainHandler.post(() -> resumeWithSteeringOnMain(steering));
        return true;
    }

    /** Main-thread half of {@link #resumeWithSteering(String)}. */
    private void resumeWithSteeringOnMain(String steering) {
        if (!mIsRunning.get() || mInterrupted) {
            Log.i(TAG, "resumeWithSteering: task no longer active; ignoring");
            return;
        }
        boolean wasPaused = mPaused.get()
                || ChatStore.STATE_PAUSED.equals(ChatStore.getTaskState(this));
        boolean hasSteering = steering != null && !steering.isEmpty();
        if (hasSteering && mChatStore != null && mConvId > 0) {
            // Record the steering line before the state broadcast so an open
            // ChatActivity refresh already includes it.
            mChatStore.appendStatus(mConvId, SteeringPolicy.formatStatus(
                    getString(R.string.chat_status_steering_format), steering));
        }
        if (wasPaused) {
            ChatStore.setTaskState(this, ChatStore.STATE_EXECUTING);
            mChatStore.updateConversation(mConvId, ChatStore.STATE_EXECUTING, null);
            if (mOverlayController != null) {
                mOverlayController.hideConfirmDialog();
                mOverlayController.hide();
                mOverlayController.showInterruptBar(mInterruptBarListener);
            }
            updateFgNotification(getString(R.string.notification_observing));
            broadcastState(ChatStore.STATE_EXECUTING);
        } else if (hasSteering) {
            updateFgNotification(
                    getString(R.string.notification_steering_format, shorten(steering)));
            broadcastState(ChatStore.STATE_EXECUTING);
        }
        // Apply the capture-side changes before unpausing: the capture loop
        // runs on the same handler, so it cannot slip in between.
        mCaptureHandler.post(() -> applyResumeOnCapture(wasPaused, steering));
    }

    /** Capture-thread half: append steering, re-baseline, force next analysis, unpause. */
    private void applyResumeOnCapture(boolean wasPaused, String steering) {
        if (!mIsRunning.get() || mInterrupted) {
            return;
        }
        boolean hasSteering = steering != null && !steering.isEmpty();
        if (hasSteering) {
            String observation = SteeringPolicy.formatObservation(
                    getString(R.string.observation_user_steering_format), steering);
            addObservation(observation);
        }
        if (wasPaused || hasSteering) {
            // Drop any stale round that might still be pending, then force the
            // next captured frame through (re-baselining FrameChangeDetector).
            invalidateInFlightAnalysis();
            if (wasPaused) {
                mFrameDetector.reset();
            }
            mForceNextAnalysis = true;
            mLastEscalationAtMs = System.currentTimeMillis();
            mForcedReanalyses = 0;
            mForcedRound = false;
        }
        // Unpause last: the loop re-checks mPaused on its next iteration.
        mPaused.set(false);
        Log.i(TAG, "Resumed" + (wasPaused ? " from pause" : "")
                + (hasSteering ? " with steering: " + shorten(steering) : ""));
    }

    /**
     * Manual takeover: keep the loop paused (no capture analysis, no input
     * injection), hide the dialog, restore the interrupt bar so triple-tap can
     * reopen the dialog, and post a notification with a "Continue" action so
     * the user can resume after operating the phone themselves.
     */
    private void takeoverManually() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            doTakeoverOnMain();
        } else if (mMainHandler != null) {
            mMainHandler.post(this::doTakeoverOnMain);
        }
    }

    private void doTakeoverOnMain() {
        if (!mIsRunning.get() || mInterrupted) {
            return;
        }
        boolean alreadyPaused = mPaused.get();
        mPaused.set(true);
        wakeAskWaiter();
        cancelAskDialog();
        if (!alreadyPaused) {
            invalidateInFlightAnalysis();
        }
        ChatStore.setTaskState(this, ChatStore.STATE_PAUSED);
        mChatStore.updateConversation(mConvId, ChatStore.STATE_PAUSED, null);
        if (mChatStore != null && mConvId > 0) {
            mChatStore.appendStatus(mConvId, getString(R.string.chat_status_takeover));
        }
        if (mOverlayController != null) {
            mOverlayController.hideConfirmDialog();
            mOverlayController.hide();
            mOverlayController.setInterruptBarPhase(InterruptBarView.PHASE_OBSERVING);
            // Keep an interactive way back: the bar's triple-tap reopens the
            // dialog and the notification carries a "Continue" action.
            mOverlayController.showInterruptBar(mInterruptBarListener);
        }
        updateFgNotification(getString(R.string.notification_takeover), true);
        broadcastState(ChatStore.STATE_PAUSED);
        Log.i(TAG, "Manual takeover: loop paused; resume via notification or interrupt bar");
    }

    /** User confirmed the stop: wind down everything and finish. */
    private void beginInterrupt() {
        if (!mIsRunning.get()) {
            return;
        }
        mInterrupted = true;
        mPaused.set(false);
        mBackend.setAborted(true);
        wakeAskWaiter();
        cancelAskDialog();
        invalidateInFlightAnalysis();
        mOverlayController.hideConfirmDialog();
        mOverlayController.hide();
        mOverlayController.hideInterruptBar();
        mCaptureHandler.post(this::endExecutionInterrupted);
    }

    private void endExecutionDone(String summary) {
        mChatStore.appendResult(mConvId,
                getString(R.string.chat_result_prefix_format, summary), mCurrentFrame);
        finishExecution(ChatStore.STATE_DONE,
                getString(R.string.notification_result_done_title),
                summary);
    }

    private void endExecutionInterrupted() {
        String text = getString(R.string.chat_status_interrupted);
        mChatStore.appendStatus(mConvId, text);
        finishExecution(ChatStore.STATE_INTERRUPTED,
                getString(R.string.notification_result_interrupted_title),
                text);
    }

    private void endExecutionStalled(String reason) {
        String text = reason != null ? reason : getString(R.string.chat_status_stalled);
        mChatStore.appendStatus(mConvId, text);
        finishExecution(ChatStore.STATE_STALLED,
                getString(R.string.notification_result_stalled_title),
                text);
    }

    /** Common teardown for every end path: notify, deactivate, stop. */
    private void finishExecution(String state, String notifTitle, String notifText) {
        mPaused.set(false);
        mInterrupted = true;
        ChatStore.setTaskState(this, state);
        mChatStore.updateConversation(mConvId, state, notifText);
        postResultNotification(notifTitle, notifText, mConvId);

        if (mOverlayController != null) {
            mOverlayController.hideConfirmDialog();
            mOverlayController.hideInterruptBar();
            mOverlayController.hide();
        }
        mCurrentFrame = null;
        mActionHistory.clear();
        mObservations.clear();
        mForceNextAnalysis = false;

        broadcastState(state);
        mIsRunning.set(false);
        if (mCaptureHandler != null) {
            mCaptureHandler.removeCallbacks(mCaptureRunnable);
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    // ------------------------------------------------------------------
    // Notifications
    // ------------------------------------------------------------------

    private void createNotificationChannels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            Log.w(TAG, "NotificationManager unavailable; cannot create channels");
            return;
        }

        NotificationChannel channel = new NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_MIN);
        channel.setDescription(getString(R.string.notification_channel_description));
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);

        NotificationChannel result = new NotificationChannel(
                RESULT_CHANNEL_ID,
                getString(R.string.notification_channel_result_name),
                NotificationManager.IMPORTANCE_DEFAULT);
        result.setDescription(getString(R.string.notification_channel_result_description));
        nm.createNotificationChannel(result);
    }

    private PendingIntent chatContentIntent() {
        if (mConvId > 0 && mChatStore.getConversation(mConvId) != null) {
            return PendingIntent.getActivity(this, 0,
                    ChatActivity.intent(this, mConvId),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        return PendingIntent.getActivity(this, 0,
                new Intent(this, ConversationListActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Notification action: resume the paused/taken-over task (ACTION_RESUME). */
    private PendingIntent resumeActionPendingIntent() {
        Intent intent = new Intent(this, AIPhoneAssistantService.class);
        intent.setAction(ACTION_RESUME);
        return PendingIntent.getForegroundService(this, REQUEST_RESUME, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildFgNotification(String statusText) {
        return buildFgNotification(statusText, false);
    }

    private Notification buildFgNotification(String statusText, boolean withContinueAction) {
        String title = mCurrentTask != null && !mCurrentTask.isEmpty()
                ? getString(R.string.notification_task_title_format, shorten(mCurrentTask))
                : getString(R.string.notification_title);
        Notification.Builder builder = new Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setOngoing(true)
                .setContentIntent(chatContentIntent());
        if (withContinueAction) {
            try {
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_play,
                        getString(R.string.notification_action_continue),
                        resumeActionPendingIntent()).build());
            } catch (Exception e) {
                Log.w(TAG, "Failed to add resume action to notification", e);
            }
        }
        return builder.build();
    }

    private void updateFgNotification(String statusText) {
        updateFgNotification(statusText, false);
    }

    private void updateFgNotification(String statusText, boolean withContinueAction) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            Log.w(TAG, "NotificationManager unavailable; cannot update notification");
            return;
        }
        try {
            nm.notify(NOTIFICATION_ID, buildFgNotification(statusText, withContinueAction));
        } catch (SecurityException e) {
            // Standalone builds may not hold POST_NOTIFICATIONS yet; the task
            // must keep running even when notifications are suppressed.
            Log.w(TAG, "Not allowed to post notification (POST_NOTIFICATIONS denied?)", e);
        }
    }

    private void postResultNotification(String title, String text, long convId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            Log.w(TAG, "NotificationManager unavailable; cannot post result notification");
            return;
        }
        PendingIntent content = convId > 0
                ? PendingIntent.getActivity(this, 0,
                        ChatActivity.intent(this, convId),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getActivity(this, 0,
                        new Intent(this, ConversationListActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, RESULT_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setContentIntent(content)
                .build();
        try {
            nm.notify(RESULT_NOTIFICATION_ID, notification);
        } catch (SecurityException e) {
            Log.w(TAG, "Not allowed to post result notification", e);
        }
    }

    private void broadcastState(String state) {
        Intent intent = new Intent(BROADCAST_STATE_CHANGED);
        intent.putExtra(EXTRA_STATE, state);
        intent.putExtra(EXTRA_TASK, mCurrentTask != null ? mCurrentTask : "");
        intent.putExtra(EXTRA_CONV, mConvId);
        sendBroadcast(intent);
    }

    /**
     * Overlay controller callback (UI thread): the interrupt bar/dialog/effect
     * could not be shown, usually because a standalone build lacks the
     * "Display over other apps" permission. Never crash: log, toast the user
     * and keep the task controllable via the notification's Continue action.
     */
    private void onOverlayUnavailable() {
        Log.w(TAG, "Overlay windows unavailable; interrupt bar/dialog degraded");
        if (mMainHandler == null) {
            return;
        }
        mMainHandler.post(() -> {
            if (!mIsRunning.get()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - mLastOverlayUnavailableToastAt >= 15000L) {
                mLastOverlayUnavailableToastAt = now;
                Toast.makeText(this, R.string.toast_overlay_permission_missing,
                        Toast.LENGTH_LONG).show();
            }
            // Keep the paused/takeover text (and its Continue action) when the
            // dialog could not be shown; otherwise append the hint to the
            // normal observing status.
            boolean paused = mPaused.get()
                    || ChatStore.STATE_PAUSED.equals(ChatStore.getTaskState(this));
            String base = paused ? getString(R.string.notification_paused)
                    : getString(R.string.notification_observing);
            updateFgNotification(base + " · "
                    + getString(R.string.notification_overlay_unavailable), paused);
        });
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Human-readable one-liner for a model action (chat + notification). */
    private String describeAction(InputInjectionService.InputAction action) {
        switch (action.type) {
            case TAP:
                return getString(R.string.chat_action_tap_format,
                        (int) action.x, (int) action.y);
            case LONG_PRESS:
                return getString(R.string.chat_action_long_press_format,
                        (int) action.x, (int) action.y);
            case SWIPE:
                return getString(R.string.chat_action_swipe_format,
                        (int) action.x, (int) action.y,
                        (int) action.endX, (int) action.endY);
            case SCROLL:
                return getString(R.string.chat_action_scroll_format,
                        (int) action.x, (int) action.y);
            case KEY_PRESS:
                String keyName = KeyEvent.keyCodeToString(action.keyCode)
                        .replace("KEYCODE_", "");
                return getString(R.string.chat_action_key_format, keyName);
            case TEXT_INPUT:
                return getString(R.string.chat_action_text_format, action.text);
            case DRAG:
                return "drag (" + (int) action.x + "," + (int) action.y + ") -> ("
                        + (int) action.endX + "," + (int) action.endY + ")";
            case DOUBLE_TAP:
                return "double_tap (" + (int) action.x + "," + (int) action.y + ")";
            case OPEN_URI:
                return "open_uri " + (action.uri == null ? "" : action.uri);
            case EXPAND_NOTIFICATIONS:
                return "expand_notifications";
            case EXPAND_QUICK_SETTINGS:
                return "expand_quick_settings";
            case WAIT:
                return getString(R.string.chat_action_wait_format, action.durationMs);
            case OPEN_APP:
                return getString(R.string.chat_action_open_app_format,
                        action.app == null ? "" : action.app);
            case OPEN_SHORTCUT:
                return "open_shortcut " + (action.app == null ? "" : action.app)
                        + " / " + (action.shortcut == null ? "" : action.shortcut);
            case LIST_APPS:
                return getString(R.string.chat_action_list_apps_format,
                        action.query == null || action.query.isEmpty() ? "*" : action.query);
            default:
                return action.type.name();
        }
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        String flat = s.replace('\n', ' ').trim();
        return flat.length() <= TASK_TITLE_MAX_LEN
                ? flat : flat.substring(0, TASK_TITLE_MAX_LEN) + "…";
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Binder for local service access. */
    public class AIPhoneAssistantBinder extends Binder {
        public AIPhoneAssistantService getService() {
            return AIPhoneAssistantService.this;
        }
    }
}
