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

import android.graphics.Bitmap;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.IWindowManager;
import android.view.WindowManagerGlobal;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Screen capture via the platform's WindowManager capture API.
 *
 * <p>The capture classes moved between Android releases: Android 14..16 expose
 * {@code android.window.ScreenCapture}, while Android 17 (cp2a) replaced it
 * with {@code android.window.ScreenCaptureInternal}. Referencing either class
 * directly makes the app compile only against one Android version (and the old
 * symbol crashes with NoClassDefFoundError on 17), so both are accessed
 * through reflection here:
 *
 * <ul>
 *   <li>try {@code android.window.ScreenCaptureInternal} first (Android 17+),</li>
 *   <li>fall back to {@code android.window.ScreenCapture} (Android 14..16).</li>
 * </ul>
 *
 * <p>The rest of the pipeline is version independent: a synchronous listener
 * captures the default display through {@code IWindowManager.captureDisplay()}
 * (READ_FRAME_BUFFER is granted to this platform-signed app) and the resulting
 * {@code ScreenshotHardwareBuffer} is copied into a software bitmap so later
 * pixel access (scaling, diffing, JPEG encode) works everywhere.
 */
public class ScreenCaptureService {
    private static final String TAG = "AIPhoneAssistant.ScreenCap";

    private static final String CAPTURE_INTERNAL_CLASS = "android.window.ScreenCaptureInternal";
    private static final String CAPTURE_LEGACY_CLASS = "android.window.ScreenCapture";

    private final AIPhoneAssistantService mParentService;
    private boolean mInitialized = false;

    // Display info (filled in by initialize(); 0 = unknown)
    private int mDisplayWidth = 0;
    private int mDisplayHeight = 0;
    private int mDisplayDensityDpi = 0;

    /** Resolved once: {captureClass, argsBuilderCtor, createSyncListener, captureDisplay}. */
    private Object[] mCaptureApi;

    public ScreenCaptureService(AIPhoneAssistantService parent) {
        mParentService = parent;
    }

    /**
     * Refresh display metrics. Cheap, no resources held.
     */
    public void initialize() {
        updateDisplayInfo();
        mInitialized = true;
        Log.i(TAG, "ScreenCaptureService initialized: " + mDisplayWidth + "x" + mDisplayHeight
                + " @" + mDisplayDensityDpi);
    }

    private void updateDisplayInfo() {
        try {
            DisplayManager displayManager = mParentService.getSystemService(DisplayManager.class);
            Display display = displayManager != null
                    ? displayManager.getDisplay(Display.DEFAULT_DISPLAY) : null;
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

    /**
     * Capture the current contents of the default display.
     *
     * @return a software ARGB_8888 bitmap, or null if capture failed
     */
    public Bitmap captureFrame() {
        if (!mInitialized) {
            initialize();
        }
        try {
            Bitmap captured = captureViaWindowManager();
            if (captured != null) {
                return captured;
            }
            Log.w(TAG, "WindowManager capture returned no frame");
            return null;
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SecurityException) {
                Log.e(TAG, "Not allowed to capture display - check READ_FRAME_BUFFER grant",
                        cause);
            } else {
                Log.e(TAG, "Error capturing frame", cause != null ? cause : e);
            }
            return null;
        } catch (SecurityException e) {
            Log.e(TAG, "Not allowed to capture display - check READ_FRAME_BUFFER grant", e);
            return null;
        } catch (Exception e) {
            Log.e(TAG, "Error capturing frame", e);
            return null;
        }
    }

    /**
     * Version-independent capture: resolve the platform capture class that
     * exists on this device, build CaptureArgs, create a sync listener, call
     * {@code IWindowManager.captureDisplay()} and copy the buffer to a bitmap.
     */
    private Bitmap captureViaWindowManager() throws Exception {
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
        captureDisplay.invoke(wms, Display.DEFAULT_DISPLAY, args, listener);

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

    /** Display width in real pixels. */
    public int getDisplayWidth() {
        return mDisplayWidth;
    }

    /** Display height in real pixels. */
    public int getDisplayHeight() {
        return mDisplayHeight;
    }

    /** Display density DPI. */
    public int getDisplayDensityDpi() {
        return mDisplayDensityDpi;
    }

    /** Whether display metrics have been loaded. */
    public boolean isInitialized() {
        return mInitialized;
    }

    /** No persistent resources; kept for symmetric lifecycle. */
    public void release() {
        Log.i(TAG, "Releasing ScreenCaptureService");
        mInitialized = false;
    }
}
