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

import android.app.StatusBarManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.DisplayManagerGlobal;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.IWindowManager;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManagerGlobal;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Reusable core for all platform-privileged device operations (WP2 Step 2.1):
 * screen capture, input injection and accessibility UI-tree dumps.
 *
 * <p>Extracted from {@link ScreenCaptureService}, {@link InputInjectionService}
 * and {@code AIPhoneAssistantService.setupVirtualDisplay()} so the exact same
 * logic backs both:
 * <ul>
 *   <li>System mode: called in-process by {@link LocalPrivilegedBackend} (no
 *       binder, no SharedMemory for the frame path);</li>
 *   <li>Worker mode (Step 2.2): wrapped by {@link PrivilegedWorkerBinder} and
 *       called over Binder from a Shizuku UserService or root app_process.</li>
 * </ul>
 *
 * <p>The Context is optional: worker processes have no real app Context. All
 * privileged calls use static platform entry points
 * ({@link WindowManagerGlobal#getWindowManagerService()},
 * {@link InputManager#getInstance()}, {@link DisplayManagerGlobal}) and every
 * Context-dependent step (display lookup, clipboard, accessibility service
 * enablement) is guarded and degrades to a fallback or a no-op.
 *
 * <p>Capture notes (preserved from ScreenCaptureService/WP1):
 * <ul>
 *   <li>Android 14..16 expose {@code android.window.ScreenCapture}; Android 17
 *       (cp2a) replaced it with {@code android.window.ScreenCaptureInternal}.
 *       Both are accessed reflectively, trying ScreenCaptureInternal first.</li>
 *   <li>{@code IWindowManager.captureDisplay(displayId, args, listener)} is
 *       invoked for the requested display; the resulting hardware buffer is
 *       copied into a software ARGB_8888 bitmap.</li>
 *   <li>If the WindowManager path fails, the default display falls back to a
 *       mirror VirtualDisplay + ImageReader (CAPTURE_VIDEO_OUTPUT). Non-default
 *       displays have no fallback yet (reserved for WP4).</li>
 * </ul>
 *
 * <p>Input notes (preserved from Step 2.0 fixes): abort is abort-aware in
 * real time, the closing ACTION_UP is always injected at the last injected
 * position, the drag 350 ms hold honours abort, and doubleTap never sends the
 * second tap when aborted during the gap.
 */
public class PrivilegedWorkerCore {
    private static final String TAG = "AIPhoneAssistant.PrivilegedWorker";

    private static final String CAPTURE_INTERNAL_CLASS = "android.window.ScreenCaptureInternal";
    private static final String CAPTURE_LEGACY_CLASS = "android.window.ScreenCapture";

    private final Context mContext;

    // Display info for the default display (filled in by initialize(); 0 = unknown)
    private boolean mInitialized = false;
    private int mDisplayWidth = 0;
    private int mDisplayHeight = 0;
    private int mDisplayDensityDpi = 0;

    /** Resolved once: {captureClass, argsBuilderCtor, createSyncListener, captureDisplay}. */
    private Object[] mCaptureApi;

    // Mirror VirtualDisplay fallback (default display only)
    private ImageReader mImageReader;
    private VirtualDisplay mVirtualDisplay;

    // Input injection
    private InputManager mInputManager;
    private float mLastTouchX;
    private float mLastTouchY;
    private long mLastTouchTime;
    // Set by the service when the user interrupts the task: gestures in
    // progress are wound up as soon as possible (always still sending the
    // closing ACTION_UP so no touch stays stuck down).
    private volatile boolean mAborted = false;

    /**
     * @param context app/service Context in System mode, or a limited/null
     *                Context in a worker process (all Context uses are optional)
     */
    public PrivilegedWorkerCore(Context context) {
        mContext = context;
        initializeInput();
    }

    // ------------------------------------------------------------------
    // Lifecycle / display metrics
    // ------------------------------------------------------------------

    /**
     * Refresh default-display metrics and input handle. Cheap, no persistent
     * capture resources are allocated. Safe to call repeatedly.
     */
    public void initialize() {
        initializeInput();
        updateDisplayInfo();
        mInitialized = true;
        Log.i(TAG, "PrivilegedWorkerCore initialized: " + mDisplayWidth + "x" + mDisplayHeight
                + " @" + mDisplayDensityDpi);
    }

    private void initializeInput() {
        if (mInputManager != null) {
            return;
        }
        Log.i(TAG, "Initializing input injection");
        try {
            mInputManager = InputManager.getInstance();
            Log.i(TAG, "Input injection initialized successfully");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize input injection", e);
        }
    }

    private void updateDisplayInfo() {
        try {
            Display display = getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                Point size = new Point();
                display.getRealSize(size);
                mDisplayWidth = size.x;
                mDisplayHeight = size.y;
                DisplayMetrics metrics = new DisplayMetrics();
                display.getMetrics(metrics);
                mDisplayDensityDpi = metrics.densityDpi;
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to get display info, using defaults", e);
        }
    }

    private static int normalizeDisplayId(int displayId) {
        return displayId < 0 ? Display.DEFAULT_DISPLAY : displayId;
    }

    /**
     * Resolve a Display for displayId. Prefers DisplayManager when a Context is
     * available and falls back to the hidden DisplayManagerGlobal singleton
     * (no Context needed) for worker processes.
     */
    private Display getDisplay(int displayId) {
        int id = normalizeDisplayId(displayId);
        if (mContext != null) {
            try {
                DisplayManager displayManager = mContext.getSystemService(DisplayManager.class);
                if (displayManager != null) {
                    Display display = displayManager.getDisplay(id);
                    if (display != null) {
                        return display;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "DisplayManager lookup failed for display " + id, e);
            }
        }
        try {
            DisplayManagerGlobal global = DisplayManagerGlobal.getInstance();
            if (global != null) {
                Display display = global.getRealDisplay(id);
                if (display != null) {
                    return display;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "DisplayManagerGlobal lookup failed for display " + id, t);
        }
        return null;
    }

    /** Context-free DisplayInfo fallback (DisplayManagerGlobal.getDisplayInfo). */
    private DisplayInfo getDisplayInfo(int displayId) {
        int id = normalizeDisplayId(displayId);
        try {
            DisplayManagerGlobal global = DisplayManagerGlobal.getInstance();
            if (global != null) {
                return global.getDisplayInfo(id);
            }
        } catch (Throwable t) {
            Log.w(TAG, "DisplayManagerGlobal.getDisplayInfo failed for display " + id, t);
        }
        return null;
    }

    /** Real display width in pixels (0 when the display is unknown). */
    public int getDisplayWidth(int displayId) {
        int id = normalizeDisplayId(displayId);
        if (id == Display.DEFAULT_DISPLAY && mDisplayWidth > 0) {
            return mDisplayWidth;
        }
        Display display = getDisplay(id);
        if (display != null) {
            try {
                Point size = new Point();
                display.getRealSize(size);
                if (size.x > 0) {
                    return size.x;
                }
            } catch (Exception e) {
                Log.w(TAG, "getRealSize failed for display " + id, e);
            }
        }
        DisplayInfo info = getDisplayInfo(id);
        return info != null ? info.logicalWidth : 0;
    }

    /** Real display height in pixels (0 when the display is unknown). */
    public int getDisplayHeight(int displayId) {
        int id = normalizeDisplayId(displayId);
        if (id == Display.DEFAULT_DISPLAY && mDisplayHeight > 0) {
            return mDisplayHeight;
        }
        Display display = getDisplay(id);
        if (display != null) {
            try {
                Point size = new Point();
                display.getRealSize(size);
                if (size.y > 0) {
                    return size.y;
                }
            } catch (Exception e) {
                Log.w(TAG, "getRealSize failed for display " + id, e);
            }
        }
        DisplayInfo info = getDisplayInfo(id);
        return info != null ? info.logicalHeight : 0;
    }

    /** Display rotation in degrees: 0/90/180/270. */
    public int getDisplayRotation(int displayId) {
        int id = normalizeDisplayId(displayId);
        Display display = getDisplay(id);
        if (display != null) {
            try {
                return display.getRotation() * 90;
            } catch (Exception e) {
                Log.w(TAG, "getRotation failed for display " + id, e);
            }
        }
        DisplayInfo info = getDisplayInfo(id);
        return info != null ? (info.rotation & 3) * 90 : 0;
    }

    /** Display density in DPI (0 when unknown). */
    public int getDisplayDensityDpi(int displayId) {
        int id = normalizeDisplayId(displayId);
        if (id == Display.DEFAULT_DISPLAY && mDisplayDensityDpi > 0) {
            return mDisplayDensityDpi;
        }
        Display display = getDisplay(id);
        if (display != null) {
            try {
                DisplayMetrics metrics = new DisplayMetrics();
                display.getMetrics(metrics);
                if (metrics.densityDpi > 0) {
                    return metrics.densityDpi;
                }
            } catch (Exception e) {
                Log.w(TAG, "getMetrics failed for display " + id, e);
            }
        }
        DisplayInfo info = getDisplayInfo(id);
        return info != null ? info.logicalDensityDpi : 0;
    }

    public boolean isInitialized() {
        return mInitialized;
    }

    // ------------------------------------------------------------------
    // Screen capture
    // ------------------------------------------------------------------

    /**
     * Capture {@code displayId} and return it as a SharedMemory-backed
     * CaptureResult (Binder-safe). The temporary software bitmap is recycled
     * after the pixels are copied.
     *
     * @return null on failure
     */
    public CaptureResult captureDisplay(int displayId) {
        int id = normalizeDisplayId(displayId);
        Bitmap bitmap = captureDisplayBitmap(id);
        if (bitmap == null) {
            return null;
        }
        try {
            return CaptureResult.createForBitmap(bitmap, id, getDisplayRotation(id));
        } finally {
            bitmap.recycle();
        }
    }

    /**
     * Capture {@code displayId} as a software ARGB_8888 bitmap (in-process fast
     * path). Tries the platform WindowManager capture API first; the default
     * display falls back to a mirror VirtualDisplay + ImageReader.
     *
     * @return a software bitmap, or null if capture failed
     */
    public Bitmap captureDisplayBitmap(int displayId) {
        int id = normalizeDisplayId(displayId);
        if (!mInitialized) {
            initialize();
        }
        try {
            Bitmap captured = captureViaWindowManager(id);
            if (captured != null) {
                return captured;
            }
            Log.w(TAG, "WindowManager capture returned no frame");
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SecurityException) {
                Log.e(TAG, "Not allowed to capture display - check READ_FRAME_BUFFER grant",
                        cause);
            } else {
                Log.e(TAG, "Error capturing frame", cause != null ? cause : e);
            }
        } catch (SecurityException e) {
            Log.e(TAG, "Not allowed to capture display - check READ_FRAME_BUFFER grant", e);
        } catch (Exception e) {
            Log.e(TAG, "Error capturing frame", e);
        }
        if (id != Display.DEFAULT_DISPLAY) {
            Log.w(TAG, "No mirror fallback for non-default display " + id);
            return null;
        }
        return captureViaMirror();
    }

    /**
     * Version-independent capture: resolve the platform capture class that
     * exists on this device, build CaptureArgs, create a sync listener, call
     * {@code IWindowManager.captureDisplay(displayId, ...)} and copy the buffer
     * to a bitmap.
     */
    private Bitmap captureViaWindowManager(int displayId) throws Exception {
        Object[] api = resolveCaptureApi();
        if (api == null) {
            Log.e(TAG, "No platform screen-capture class found (tried "
                    + CAPTURE_INTERNAL_CLASS + " and " + CAPTURE_LEGACY_CLASS + ")");
            return null;
        }
        Constructor<?> builderCtor = (Constructor<?>) api[1];
        Method createSyncListener = (Method) api[2];
        Method captureDisplay = (Method) api[3];

        Object builder = builderCtor.newInstance();
        Method build = builder.getClass().getMethod("build");
        Object args = build.invoke(builder);
        Object listener = createSyncListener.invoke(null);

        IWindowManager wms = WindowManagerGlobal.getWindowManagerService();
        captureDisplay.invoke(wms, displayId, args, listener);

        Method getBuffer = findMethodInHierarchy(listener.getClass(), "getBuffer");
        if (getBuffer == null) {
            Log.e(TAG, "SynchronousScreenCaptureListener.getBuffer() not found");
            return null;
        }
        Object buffer = getBuffer.invoke(listener);
        if (buffer == null) {
            return null;
        }
        Method asBitmap = findMethodInHierarchy(buffer.getClass(), "asBitmap");
        if (asBitmap == null) {
            Log.e(TAG, "ScreenshotHardwareBuffer.asBitmap() not found");
            return null;
        }
        Object bitmap = asBitmap.invoke(buffer);
        if (!(bitmap instanceof Bitmap)) {
            return null;
        }
        Bitmap hardwareBitmap = (Bitmap) bitmap;
        // asBitmap() wraps a HardwareBuffer; copy to a software bitmap so that
        // later pixel access (scaling, diffing, JPEG encode) works everywhere.
        Bitmap software = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false);
        hardwareBitmap.recycle();
        return software;
    }

    /**
     * Resolve {captureClass, CaptureArgs.Builder ctor, createSyncCaptureListener,
     * IWindowManager.captureDisplay method} for the running Android version.
     */
    private Object[] resolveCaptureApi() {
        if (mCaptureApi != null) {
            return (Object[]) mCaptureApi;
        }
        for (String className : new String[]{CAPTURE_INTERNAL_CLASS, CAPTURE_LEGACY_CLASS}) {
            try {
                Class<?> captureClass = Class.forName(className);
                Class<?> builderClass = Class.forName(className + "$CaptureArgs$Builder");
                Constructor<?> builderCtor = builderClass.getDeclaredConstructor();
                builderCtor.setAccessible(true);
                Method createSyncListener = captureClass.getDeclaredMethod(
                        "createSyncCaptureListener");
                createSyncListener.setAccessible(true);
                Class<?> argsClass = Class.forName(className + "$CaptureArgs");
                Method captureDisplay = findCaptureDisplayMethod(argsClass);
                if (captureDisplay == null) {
                    Log.w(TAG, "IWindowManager.captureDisplay not found for " + className);
                    continue;
                }
                captureDisplay.setAccessible(true);
                mCaptureApi = new Object[]{captureClass, builderCtor, createSyncListener,
                        captureDisplay};
                Log.i(TAG, "Screen capture backend: " + className);
                return mCaptureApi;
            } catch (ClassNotFoundException e) {
                // Class does not exist on this Android version: try the next one.
            } catch (Exception e) {
                Log.w(TAG, "Cannot resolve capture API " + className, e);
            }
        }
        return null;
    }

    /** Find IWindowManager.captureDisplay(int, CaptureArgs, ScreenCaptureListener). */
    private static Method findCaptureDisplayMethod(Class<?> argsClass) {
        for (Method method : IWindowManager.class.getMethods()) {
            if (!"captureDisplay".equals(method.getName())) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 3
                    && (params[0] == int.class || params[0] == Integer.class)
                    && params[1].isAssignableFrom(argsClass)) {
                return method;
            }
        }
        return null;
    }

    private static Method findMethodInHierarchy(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // keep walking up
            }
        }
        return null;
    }

    /** Default-display fallback: read the latest mirror VirtualDisplay frame. */
    private Bitmap captureViaMirror() {
        if (mImageReader == null) {
            setupVirtualDisplay();
        }
        if (mImageReader != null) {
            try {
                Image image = mImageReader.acquireLatestImage();
                if (image != null) {
                    try {
                        return imageToBitmap(image);
                    } finally {
                        image.close();
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "ImageReader capture failed", e);
            }
        }
        return null;
    }

    /**
     * Create a mirror VirtualDisplay feeding an ImageReader. Requires
     * CAPTURE_VIDEO_OUTPUT (granted via the privapp-permissions XML). Needs a
     * Context: worker processes without one skip the fallback.
     */
    private void setupVirtualDisplay() {
        if (mContext == null) {
            Log.w(TAG, "No Context; skipping mirror VirtualDisplay fallback");
            return;
        }
        try {
            DisplayManager displayManager = mContext.getSystemService(DisplayManager.class);
            Display display = displayManager != null
                    ? displayManager.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (display == null) {
                return;
            }
            Point size = new Point();
            display.getRealSize(size);
            DisplayMetrics metrics = new DisplayMetrics();
            display.getMetrics(metrics);

            mImageReader = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2);
            mVirtualDisplay = displayManager.createVirtualDisplay(
                    "AIPhoneAssistantMirror", size.x, size.y, metrics.densityDpi,
                    mImageReader.getSurface(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR);
            if (mVirtualDisplay == null) {
                Log.w(TAG, "Failed to create mirror VirtualDisplay");
                mImageReader.close();
                mImageReader = null;
            } else {
                Log.i(TAG, "Mirror VirtualDisplay created as capture fallback");
            }
        } catch (SecurityException e) {
            Log.e(TAG, "Not allowed to create mirror display - check CAPTURE_VIDEO_OUTPUT", e);
            mImageReader = null;
        } catch (Exception e) {
            Log.e(TAG, "Error setting up VirtualDisplay", e);
            mImageReader = null;
        }
    }

    private Bitmap imageToBitmap(Image image) {
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer buffer = planes[0].getBuffer();
        int pixelStride = planes[0].getPixelStride();
        int rowStride = planes[0].getRowStride();
        int rowPadding = rowStride - pixelStride * image.getWidth();

        Bitmap bitmap = Bitmap.createBitmap(
                image.getWidth() + rowPadding / pixelStride,
                image.getHeight(),
                Bitmap.Config.ARGB_8888);
        bitmap.copyPixelsFromBuffer(buffer);
        return bitmap;
    }

    // ------------------------------------------------------------------
    // Input injection
    // ------------------------------------------------------------------

    /** Request that the gesture currently in progress is wound up. */
    public void setAborted(boolean aborted) {
        mAborted = aborted;
    }

    public boolean isAborted() {
        return mAborted;
    }

    /**
     * Execute an input action from the LLM response. NONE is a no-op, WAIT
     * simply sleeps so the screen can settle before the next analysis.
     * Returns false when the gesture was aborted mid-way by the user
     * interrupt (the gesture is always closed with a final ACTION_UP).
     */
    public boolean executeAction(InputInjectionService.InputAction action) {
        if (action == null || mAborted) {
            return false;
        }
        switch (action.type) {
            case TAP:
                return tap(action.x, action.y);
            case SWIPE:
                return swipe(action.x, action.y, action.endX, action.endY, action.durationMs);
            case LONG_PRESS:
                return longPress(action.x, action.y, action.durationMs);
            case DOUBLE_TAP:
                return doubleTap(action.x, action.y);
            case DRAG:
                return drag(action.x, action.y, action.endX, action.endY, action.durationMs);
            case KEY_PRESS:
                return keyPress(action.keyCode);
            case TEXT_INPUT:
                return textInput(action.text);
            case SCROLL:
                return scroll(action.x, action.y, action.deltaY);
            case EXPAND_NOTIFICATIONS:
                return expandNotifications();
            case EXPAND_QUICK_SETTINGS:
                return expandQuickSettings();
            case WAIT:
                Log.i(TAG, "Waiting " + action.durationMs + "ms for screen to settle");
                sleepCancellable(action.durationMs);
                return !mAborted;
            case NONE:
            default:
                Log.d(TAG, "No-op action: " + action.type);
                return !mAborted;
        }
    }

    private void injectMotionEvent(int action, float x, float y, long downTime) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(downTime, now, action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        injectInputEvent(event);
        event.recycle();
    }

    private void injectKeyEvent(int action, int keyCode, long downTime) {
        injectKeyEvent(action, keyCode, downTime, 0);
    }

    private void injectKeyEvent(int action, int keyCode, long downTime, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(downTime, now, action, keyCode, 0, metaState, 0, 0,
                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        injectInputEvent(event);
    }

    private void injectInputEvent(InputEvent event) {
        if (mInputManager == null) {
            Log.e(TAG, "Input injection not available");
            return;
        }
        try {
            mInputManager.injectInputEvent(event,
                    InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (SecurityException e) {
            Log.e(TAG, "Not allowed to inject input - check INJECT_EVENTS grant", e);
        } catch (Exception e) {
            Log.e(TAG, "Failed to inject input event", e);
        }
    }

    /**
     * Tap at the given screen coordinates.
     *
     * @return false when aborted mid-way (ACTION_UP is still injected)
     */
    public boolean tap(float x, float y) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Tapping at (" + x + ", " + y + ")");
        long downTime = SystemClock.uptimeMillis();
        injectMotionEvent(MotionEvent.ACTION_DOWN, x, y, downTime);
        boolean aborted = sleepCancellable(50);
        injectMotionEvent(MotionEvent.ACTION_UP, x, y, downTime);
        mLastTouchX = x;
        mLastTouchY = y;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /**
     * Swipe gesture. When the abort flag is raised mid-gesture the swipe is
     * wound up early, but the closing ACTION_UP is always injected at the last
     * injected position so the system never keeps a touch stuck down.
     *
     * @return false when the gesture was aborted mid-way
     */
    public boolean swipe(float startX, float startY, float endX, float endY, long durationMs) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Swiping from (" + startX + ", " + startY + ") to (" + endX + ", " + endY + ")");
        long downTime = SystemClock.uptimeMillis();
        long steps = Math.max(1, durationMs / 50);
        float dx = (endX - startX) / steps;
        float dy = (endY - startY) / steps;
        float curX = startX;
        float curY = startY;

        injectMotionEvent(MotionEvent.ACTION_DOWN, startX, startY, downTime);
        boolean aborted = false;
        for (int i = 1; i <= steps; i++) {
            if (sleepCancellable(50)) {
                aborted = true;
                break;
            }
            curX = startX + dx * i;
            curY = startY + dy * i;
            injectMotionEvent(MotionEvent.ACTION_MOVE, curX, curY, downTime);
        }
        float releaseX = aborted ? curX : endX;
        float releaseY = aborted ? curY : endY;
        injectMotionEvent(MotionEvent.ACTION_UP, releaseX, releaseY, downTime);
        mLastTouchX = releaseX;
        mLastTouchY = releaseY;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /**
     * Drag with a hold: press at the start point, move to the end point over
     * {@code durationMs}, keep holding there for a moment, then release. This
     * is the gesture 3D games expect from a virtual joystick: a plain quick
     * swipe only looks like a camera flick, while the hold actually makes the
     * character run. Also useful for drag-and-drop.
     */
    public boolean drag(float startX, float startY, float endX, float endY, long durationMs) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Dragging (hold) from (" + startX + ", " + startY + ") to ("
                + endX + ", " + endY + ") over " + durationMs + "ms");
        long downTime = SystemClock.uptimeMillis();
        long moveMs = Math.max(120, Math.min(durationMs, 2000));
        long steps = Math.max(2, moveMs / 40);
        float dx = (endX - startX) / steps;
        float dy = (endY - startY) / steps;
        float curX = startX;
        float curY = startY;
        injectMotionEvent(MotionEvent.ACTION_DOWN, startX, startY, downTime);
        boolean aborted = false;
        for (int i = 1; i <= steps; i++) {
            if (sleepCancellable(40)) {
                aborted = true;
                break;
            }
            curX = startX + dx * i;
            curY = startY + dy * i;
            injectMotionEvent(MotionEvent.ACTION_MOVE, curX, curY, downTime);
        }
        if (!aborted && sleepCancellable(350)) {
            // Keep it pressed at the destination so the game keeps running /
            // keeps the drag selected, then release.
            aborted = true;
        }
        float releaseX = aborted ? curX : endX;
        float releaseY = aborted ? curY : endY;
        injectMotionEvent(MotionEvent.ACTION_UP, releaseX, releaseY, downTime);
        mLastTouchX = releaseX;
        mLastTouchY = releaseY;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /**
     * Long press.
     *
     * @return false when aborted mid-way (ACTION_UP is still injected)
     */
    public boolean longPress(float x, float y, long durationMs) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Long press at (" + x + ", " + y + ") for " + durationMs + "ms");
        long downTime = SystemClock.uptimeMillis();
        injectMotionEvent(MotionEvent.ACTION_DOWN, x, y, downTime);
        boolean aborted = sleepCancellable(durationMs);
        injectMotionEvent(MotionEvent.ACTION_UP, x, y, downTime);
        mLastTouchX = x;
        mLastTouchY = y;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /**
     * Double tap: two taps 120 ms apart. If aborted during the gap (or during
     * the first tap) the second tap is not sent.
     */
    public boolean doubleTap(float x, float y) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Double tapping at (" + x + ", " + y + ")");
        if (!tap(x, y)) {
            return false;
        }
        if (sleepCancellable(120) || mAborted) {
            return false;
        }
        return tap(x, y);
    }

    /**
     * Press a key.
     *
     * @return false when aborted mid-way (ACTION_UP is still injected)
     */
    public boolean keyPress(int keyCode) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Pressing key code: " + keyCode);
        long downTime = SystemClock.uptimeMillis();
        injectKeyEvent(KeyEvent.ACTION_DOWN, keyCode, downTime);
        boolean aborted = sleepCancellable(50);
        injectKeyEvent(KeyEvent.ACTION_UP, keyCode, downTime);
        return !aborted;
    }

    /**
     * Type text into the focused field.
     *
     * <p>Tries the accessibility API ({@code ACTION_SET_TEXT}, then clipboard +
     * {@code ACTION_PASTE}) first so Unicode and CJK text work regardless of
     * the active IME, then falls back to clipboard + {@code KEYCODE_PASTE},
     * and finally {@link KeyCharacterMap} for ASCII-only legacy input.
     *
     * <p>In a worker process without a Context (or without the accessibility
     * service connected) the accessibility paths are skipped and the key-event
     * fallbacks are used.
     *
     * @return false when aborted before/during typing
     */
    public boolean textInput(String text) {
        if (text == null || text.isEmpty()) {
            return !mAborted;
        }
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Inputting text of length " + text.length());
        // Native accessibility path for ALL text, ASCII included: the old
        // KeyCharacterMap route loses characters when a third-party IME (e.g.
        // a Chinese keyboard) consumes the injected key events.
        if (mContext != null) {
            try {
                TextInputAccessibilityService.ensureEnabled(mContext);
            } catch (Exception e) {
                Log.w(TAG, "Cannot enable the text accessibility service", e);
            }
        }
        if (TextInputAccessibilityService.isConnected()) {
            if (TextInputAccessibilityService.setFocusedText(text)) {
                Log.i(TAG, "Text set through accessibility ACTION_SET_TEXT");
                return !mAborted;
            }
            if (mAborted) {
                return false;
            }
            // Fallback 2: clipboard + accessibility ACTION_PASTE (native action).
            if (pasteViaClipboard(text)) {
                Log.i(TAG, "Text pasted through accessibility ACTION_PASTE");
                return !mAborted;
            }
            if (mAborted) {
                return false;
            }
        } else {
            Log.w(TAG, "Text accessibility service not connected yet; skipping "
                    + "ACTION_SET_TEXT / ACTION_PASTE");
        }
        // Fallback 3: clipboard + the dedicated KEYCODE_PASTE key.
        if (keycodePasteFromClipboard(text)) {
            Log.i(TAG, "Text pasted through KEYCODE_PASTE");
            return !mAborted;
        }
        if (mAborted) {
            return false;
        }
        Log.w(TAG, "All native text input paths failed; "
                + "falling back to KeyCharacterMap (ASCII only)");
        try {
            KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
            KeyEvent[] events = kcm.getEvents(text.toCharArray());
            if (events != null) {
                for (KeyEvent event : events) {
                    if (mAborted) {
                        return false;
                    }
                    injectInputEvent(event);
                    if (sleepCancellable(20)) {
                        return false;
                    }
                }
                return !mAborted;
            }
        } catch (Exception e) {
            Log.w(TAG, "KeyCharacterMap typing failed, falling back to simple mapping", e);
        }
        // Fallback: basic A-Z, 0-9, space, enter
        for (char c : text.toCharArray()) {
            if (mAborted) {
                return false;
            }
            int keyCode = getKeyCodeForChar(c);
            if (keyCode != 0) {
                if (!keyPress(keyCode)) {
                    return false;
                }
                if (sleepCancellable(30)) {
                    return false;
                }
            }
        }
        return !mAborted;
    }

    /**
     * Scroll vertically at the given position. Negative deltaY scrolls up.
     * Wound up early on abort with ACTION_UP at the last injected position.
     *
     * @return false when aborted mid-way
     */
    public boolean scroll(float x, float y, float deltaY) {
        if (mAborted) {
            return false;
        }
        Log.i(TAG, "Scrolling at (" + x + ", " + y + ") by " + deltaY);
        long downTime = SystemClock.uptimeMillis();
        float endY = y + deltaY;
        injectMotionEvent(MotionEvent.ACTION_DOWN, x, y, downTime);
        boolean aborted = sleepCancellable(50);
        float curY = y;
        if (!aborted) {
            curY = y + deltaY / 2;
            injectMotionEvent(MotionEvent.ACTION_MOVE, x, curY, downTime);
            aborted = sleepCancellable(50);
        }
        if (!aborted) {
            curY = endY;
            injectMotionEvent(MotionEvent.ACTION_MOVE, x, curY, downTime);
            aborted = sleepCancellable(50);
        }
        float releaseY = aborted ? curY : endY;
        injectMotionEvent(MotionEvent.ACTION_UP, x, releaseY, downTime);
        mLastTouchX = x;
        mLastTouchY = releaseY;
        mLastTouchTime = downTime;
        return !aborted;
    }

    /** ClipboardManager, or null in a Context-less worker process. */
    private ClipboardManager clipboardManager() {
        if (mContext == null) {
            return null;
        }
        try {
            return (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
        } catch (Exception e) {
            Log.w(TAG, "ClipboardManager unavailable", e);
            return null;
        }
    }

    /**
     * Put the text on the clipboard and ask the focused editable view to paste
     * it through the accessibility ACTION_PASTE action. This is the native
     * fallback for fields that reject ACTION_SET_TEXT: no synthetic Ctrl+V keys.
     */
    private boolean pasteViaClipboard(String text) {
        try {
            ClipboardManager clipboard = clipboardManager();
            if (clipboard == null) {
                Log.w(TAG, "No ClipboardManager");
                return false;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AIPhoneAssistant", text));
            if (sleepCancellable(120)) {
                return false;
            }
            if (TextInputAccessibilityService.pasteFocused()) {
                Log.i(TAG, "Pasted " + text.length() + " chars through ACTION_PASTE");
                return true;
            }
            Log.w(TAG, "ACTION_PASTE was rejected by the focused field");
            return false;
        } catch (Exception e) {
            Log.w(TAG, "Clipboard paste failed", e);
            return false;
        }
    }

    /** Last-resort paste: clipboard + the platform KEYCODE_PASTE key. */
    private boolean keycodePasteFromClipboard(String text) {
        try {
            ClipboardManager clipboard = clipboardManager();
            if (clipboard == null) {
                Log.w(TAG, "No ClipboardManager for KEYCODE_PASTE");
                return false;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("AIPhoneAssistant", text));
            if (sleepCancellable(120)) {
                return false;
            }
            long t = SystemClock.uptimeMillis();
            injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PASTE, t);
            boolean aborted = sleepCancellable(40);
            injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PASTE, t);
            if (aborted || sleepCancellable(80) || mAborted) {
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "KEYCODE_PASTE failed", e);
            return false;
        }
    }

    private int getKeyCodeForChar(char c) {
        if (c >= 'a' && c <= 'z') {
            return KeyEvent.KEYCODE_A + (c - 'a');
        }
        if (c >= 'A' && c <= 'Z') {
            // Same physical key; real typing needs shift, not handled in the fallback.
            return KeyEvent.KEYCODE_A + (c - 'A');
        }
        if (c >= '0' && c <= '9') {
            return KeyEvent.KEYCODE_0 + (c - '0');
        }
        if (c == ' ') {
            return KeyEvent.KEYCODE_SPACE;
        }
        if (c == '\n') {
            return KeyEvent.KEYCODE_ENTER;
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // System panels (notification shade / quick settings)
    // ------------------------------------------------------------------

    /**
     * Pull down the notification shade. Prefers the in-process
     * {@link StatusBarManager} when a usable Context exists (System mode and
     * the root worker's system context); otherwise falls back to the shell
     * {@code cmd statusbar} entry point, which works for the shell-uid Shizuku
     * user service.
     */
    public boolean expandNotifications() {
        return expandPanel(true);
    }

    /** Pull down the quick-settings shade; see {@link #expandNotifications()}. */
    public boolean expandQuickSettings() {
        return expandPanel(false);
    }

    private boolean expandPanel(boolean notifications) {
        if (mAborted) {
            return false;
        }
        if (mContext != null) {
            try {
                StatusBarManager statusBar = mContext.getSystemService(StatusBarManager.class);
                if (statusBar != null) {
                    if (notifications) {
                        statusBar.expandNotificationsPanel();
                    } else {
                        statusBar.expandSettingsPanel(null);
                    }
                    Log.i(TAG, notifications
                            ? "Notification shade opened via StatusBarManager"
                            : "Quick settings opened via StatusBarManager");
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "StatusBarManager expand failed; trying cmd statusbar", t);
            }
        }
        String command = notifications
                ? "cmd statusbar expand-notifications"
                : "cmd statusbar expand-settings";
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            boolean finished = process.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                Log.w(TAG, "Timed out running: " + command);
                return false;
            }
            int exit = process.exitValue();
            if (exit == 0) {
                Log.i(TAG, "Expanded panel via: " + command);
                return true;
            }
            Log.w(TAG, "Command failed (" + exit + "): " + command);
        } catch (Exception e) {
            Log.w(TAG, "Panel expand command failed: " + command, e);
        } finally {
            if (process != null) {
                try {
                    process.getInputStream().close();
                    process.getErrorStream().close();
                    process.getOutputStream().close();
                } catch (Exception ignored) {
                    // Best-effort cleanup.
                }
            }
        }
        return false;
    }

    /**
     * Like sleeping for {@code ms} but wakes up early when the abort flag is
     * set or the thread is interrupted.
     *
     * @return true when the wait was cut short by the abort flag
     */
    private boolean sleepCancellable(long ms) {
        long deadline = SystemClock.uptimeMillis() + ms;
        while (!mAborted) {
            long remaining = deadline - SystemClock.uptimeMillis();
            if (remaining <= 0) {
                return false;
            }
            try {
                Thread.sleep(Math.min(remaining, 25));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return mAborted;
            }
        }
        return true;
    }

    public float getLastTouchX() {
        return mLastTouchX;
    }

    public float getLastTouchY() {
        return mLastTouchY;
    }

    // ------------------------------------------------------------------
    // UI tree
    // ------------------------------------------------------------------

    /**
     * Dump the accessibility UI tree of {@code displayId} as compact JSON.
     * In a worker process (or when the accessibility service is not connected)
     * this returns an empty-nodes JSON instead of throwing.
     */
    public String dumpUiTree(int displayId) {
        int id = normalizeDisplayId(displayId);
        try {
            return TextInputAccessibilityService.dumpUiTree(id);
        } catch (Throwable t) {
            Log.w(TAG, "dumpUiTree failed for display " + id, t);
            return "{}";
        }
    }

    // ------------------------------------------------------------------
    // Teardown
    // ------------------------------------------------------------------

    /** Release the mirror VirtualDisplay/ImageReader and the input handle. */
    public void release() {
        Log.i(TAG, "Releasing PrivilegedWorkerCore");
        if (mVirtualDisplay != null) {
            mVirtualDisplay.release();
            mVirtualDisplay = null;
        }
        if (mImageReader != null) {
            mImageReader.close();
            mImageReader = null;
        }
        mInputManager = null;
        mInitialized = false;
    }
}
