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
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SharedMemory;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * One captured frame returned by {@code IPrivilegedWorker.captureDisplay()}.
 *
 * <p>Screenshots (e.g. 3000x2120x4 = ~25 MB) exceed Binder's 1 MB transaction
 * limit, so the pixels live in an {@link SharedMemory} ashmem region and only
 * the filing-cabinet fd + metadata are parceled. The receiver owns (and must
 * {@link #close()}) the SharedMemory it receives; Binder duplicates the fd.
 *
 * <p>Pixel layout: tightly packed ARGB_8888 rows of {@code rowBytes} bytes
 * ({@code width * 4}); {@code rowBytes} is recorded so a non-packed producer
 * can still be converted row by row.
 */
public final class CaptureResult implements Parcelable {
    private static final String TAG = "AIPhoneAssistant.CaptureResult";
    private static final String SHARED_MEMORY_NAME = "aiphone-capture";

    /** Backing ashmem region (owned by the receiver; close via {@link #close()}). */
    public final SharedMemory memory;
    public final int width;
    public final int height;
    public final int rowBytes;
    /** Display rotation in degrees: 0/90/180/270. */
    public final int rotation;
    public final int displayId;

    private CaptureResult(SharedMemory memory, int width, int height, int rowBytes,
            int rotation, int displayId) {
        this.memory = memory;
        this.width = width;
        this.height = height;
        this.rowBytes = rowBytes;
        this.rotation = rotation;
        this.displayId = displayId;
    }

    private CaptureResult(Parcel source) {
        memory = source.readParcelable(SharedMemory.class.getClassLoader(), SharedMemory.class);
        width = source.readInt();
        height = source.readInt();
        rowBytes = source.readInt();
        rotation = source.readInt();
        displayId = source.readInt();
    }

    /**
     * Copy this frame into a freshly allocated software ARGB_8888 bitmap.
     *
     * @return the bitmap, or null if the SharedMemory could not be mapped or
     *         the geometry is invalid. The mapping is always unmapped; the
     *         SharedMemory itself is left open for the caller to close.
     */
    public Bitmap toBitmap() {
        if (memory == null || width <= 0 || height <= 0 || rowBytes <= 0) {
            return null;
        }
        long packedSize = (long) width * 4L * height;
        long sourceSize = (long) rowBytes * height;
        if (packedSize <= 0 || packedSize > Integer.MAX_VALUE) {
            Log.e(TAG, "Invalid capture geometry: " + width + "x" + height);
            return null;
        }
        ByteBuffer buffer = null;
        try {
            buffer = memory.mapReadOnly();
            if (buffer == null) {
                Log.e(TAG, "SharedMemory.mapReadOnly returned null");
                return null;
            }
            if (buffer.capacity() < sourceSize) {
                Log.e(TAG, "SharedMemory too small: " + buffer.capacity()
                        + " < " + sourceSize);
                return null;
            }
            buffer.limit((int) sourceSize);
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            if (rowBytes == width * 4) {
                bitmap.copyPixelsFromBuffer(buffer);
            } else {
                // Non-packed source rows: repack row by row.
                byte[] packed = new byte[(int) packedSize];
                byte[] row = new byte[width * 4];
                for (int y = 0; y < height; y++) {
                    buffer.position(y * rowBytes);
                    buffer.get(row, 0, row.length);
                    System.arraycopy(row, 0, packed, y * row.length, row.length);
                }
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed));
            }
            return bitmap;
        } catch (Exception e) {
            Log.e(TAG, "Failed to convert capture result to bitmap", e);
            return null;
        } finally {
            if (buffer != null) {
                SharedMemory.unmap(buffer);
            }
        }
    }

    /**
     * Copy {@code bmp}'s pixels into {@code mem} and wrap them in a
     * CaptureResult. {@code mem} must be at least {@code width*4*height} bytes;
     * ownership of {@code mem} transfers to the returned result on success and
     * stays with the caller on failure. The bitmap is never recycled here.
     */
    public static CaptureResult fromBitmap(SharedMemory mem, Bitmap bmp, int displayId,
            int rotation) {
        if (mem == null || bmp == null || bmp.isRecycled()) {
            return null;
        }
        Bitmap source = bmp;
        Bitmap owned = null;
        try {
            if (source.getConfig() != Bitmap.Config.ARGB_8888) {
                owned = source.copy(Bitmap.Config.ARGB_8888, false);
                if (owned == null) {
                    Log.e(TAG, "Cannot convert bitmap to ARGB_8888 software bitmap");
                    return null;
                }
                source = owned;
            }
            int width = source.getWidth();
            int height = source.getHeight();
            if (width <= 0 || height <= 0) {
                return null;
            }
            int rowBytes = width * 4;
            long sourceSize = (long) rowBytes * height;
            if (sourceSize > Integer.MAX_VALUE) {
                Log.e(TAG, "Bitmap too large: " + width + "x" + height);
                return null;
            }
            if (mem.getSize() < sourceSize) {
                Log.e(TAG, "SharedMemory too small for bitmap: " + mem.getSize()
                        + " < " + sourceSize);
                return null;
            }
            ByteBuffer buffer = mem.mapReadWrite();
            if (buffer == null) {
                Log.e(TAG, "SharedMemory.mapReadWrite returned null");
                return null;
            }
            try {
                if (buffer.capacity() < sourceSize) {
                    Log.e(TAG, "SharedMemory mapping too small: " + buffer.capacity()
                            + " < " + sourceSize);
                    return null;
                }
                buffer.limit((int) sourceSize);
                if (source.getRowBytes() == rowBytes) {
                    source.copyPixelsToBuffer(buffer);
                } else {
                    // Rare row padding: pack the pixels row by row.
                    buffer.order(ByteOrder.nativeOrder());
                    int[] row = new int[width];
                    for (int y = 0; y < height; y++) {
                        source.getPixels(row, 0, width, 0, y, width, 1);
                        for (int x = 0; x < width; x++) {
                            buffer.putInt(row[x]);
                        }
                    }
                }
            } finally {
                SharedMemory.unmap(buffer);
            }
            return new CaptureResult(mem, width, height, rowBytes, rotation, displayId);
        } catch (Exception e) {
            Log.e(TAG, "Failed to copy bitmap into shared memory", e);
            return null;
        } finally {
            if (owned != null) {
                owned.recycle();
            }
        }
    }

    /**
     * Allocate a SharedMemory region for {@code bmp}, copy its pixels and
     * return the CaptureResult. The bitmap is never recycled here.
     */
    public static CaptureResult createForBitmap(Bitmap bmp, int displayId, int rotation) {
        if (bmp == null || bmp.isRecycled()) {
            return null;
        }
        int width = bmp.getWidth();
        int height = bmp.getHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        long size = (long) width * 4L * height;
        if (size <= 0 || size > Integer.MAX_VALUE) {
            Log.e(TAG, "Bitmap too large for SharedMemory: " + width + "x" + height);
            return null;
        }
        SharedMemory mem = null;
        try {
            mem = SharedMemory.create(SHARED_MEMORY_NAME, (int) size);
            CaptureResult result = fromBitmap(mem, bmp, displayId, rotation);
            if (result == null) {
                mem.close();
                return null;
            }
            return result;
        } catch (Exception e) {
            Log.e(TAG, "Failed to create capture shared memory", e);
            if (mem != null) {
                try {
                    mem.close();
                } catch (Exception ignored) {
                    // Best-effort cleanup.
                }
            }
            return null;
        }
    }

    /** Close the backing SharedMemory once the frame has been consumed. */
    public void close() {
        if (memory != null) {
            try {
                memory.close();
            } catch (Exception e) {
                Log.w(TAG, "Failed to close capture shared memory", e);
            }
        }
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeParcelable(memory, flags);
        dest.writeInt(width);
        dest.writeInt(height);
        dest.writeInt(rowBytes);
        dest.writeInt(rotation);
        dest.writeInt(displayId);
    }

    public static final Parcelable.Creator<CaptureResult> CREATOR =
            new Parcelable.Creator<CaptureResult>() {
                @Override
                public CaptureResult createFromParcel(Parcel source) {
                    return new CaptureResult(source);
                }

                @Override
                public CaptureResult[] newArray(int size) {
                    return new CaptureResult[size];
                }
            };
}
