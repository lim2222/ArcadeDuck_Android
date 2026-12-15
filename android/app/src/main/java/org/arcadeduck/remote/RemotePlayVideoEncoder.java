// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;

import org.arcadeduck.NativeBridge;

import java.io.IOException;
import java.nio.ByteBuffer;

/** H.264 encoder fed by the NV12 frames captured from the GL renderer. */
public final class RemotePlayVideoEncoder {
    private static final String TAG = "RemotePlayEncoder";
    private static final String MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC;

    public interface Listener {
        void onAccessUnit(ByteBuffer data, int offset, int size, long presentationTimeUs, boolean keyFrame,
                          boolean codecConfig);
    }

    private MediaCodec mCodec;
    private Thread mThread;
    private volatile boolean mRunning;
    private int mWidth;
    private int mHeight;
    private ByteBuffer mFrameBuffer;
    private final long[] mFrameInfo = new long[3];

    public boolean start(int width, int height, int bitrate, int frameRate, Listener listener) {
        stop();

        try {
            final MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                              MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                              MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            format.setInteger(MediaFormat.KEY_LATENCY, 1);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);

            mCodec = MediaCodec.createEncoderByType(MIME_TYPE);
            mCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            mCodec.start();

            mWidth = width;
            mHeight = height;
            mFrameBuffer = ByteBuffer.allocateDirect(width * height * 3 / 2);

            NativeBridge.setRemotePlayCaptureEnabled(true, width, height);
            mRunning = true;
            mThread = new Thread(() -> run(listener), "RemotePlayEncode");
            mThread.start();
            Log.i(TAG, "Encoder " + mCodec.getName() + " started: " + width + "x" + height + " @" + frameRate + " " +
                           bitrate + "bps");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Failed to start encoder", e);
            stop();
            return false;
        }
    }

    public void requestKeyFrame() {
        final MediaCodec codec = mCodec;
        if (codec == null)
            return;
        try {
            final Bundle parameters = new Bundle();
            parameters.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(parameters);
        } catch (RuntimeException e) {
            Log.w(TAG, "Keyframe request failed", e);
        }
    }

    public void stop() {
        mRunning = false;
        NativeBridge.setRemotePlayCaptureEnabled(false, mWidth, mHeight);

        if (mThread != null) {
            try {
                mThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (mThread.isAlive()) {
                // Do not release the codec under a thread that is still using it.
                Log.e(TAG, "Encoder thread did not stop; leaving the codec allocated");
                mThread = null;
                return;
            }
            mThread = null;
        }

        if (mCodec != null) {
            try {
                mCodec.stop();
            } catch (RuntimeException e) {
                Log.w(TAG, "Codec stop failed", e);
            }
            mCodec.release();
            mCodec = null;
        }
        mFrameBuffer = null;
    }

    private void run(Listener listener) {
        final MediaCodec codec = mCodec;
        if (codec == null)
            return;

        while (mRunning) {
            final int size = NativeBridge.pollRemoteVideo(mFrameBuffer, mFrameInfo, 100);
            if (size > 0)
                queueFrame(codec, size, mFrameInfo[2]);

            drainOnce(codec, listener);
        }
    }

    private void queueFrame(MediaCodec codec, int size, long presentationTimeUs) {
        final int index = codec.dequeueInputBuffer(10000);
        if (index < 0)
            return;

        final Image image = codec.getInputImage(index);
        if (image != null) {
            copyNv12ToImage(mFrameBuffer, image, mWidth, mHeight);
        } else {
            final ByteBuffer input = codec.getInputBuffer(index);
            if (input == null) {
                codec.queueInputBuffer(index, 0, 0, presentationTimeUs, 0);
                return;
            }
            input.clear();
            mFrameBuffer.position(0).limit(size);
            input.put(mFrameBuffer);
        }

        codec.queueInputBuffer(index, 0, size, presentationTimeUs, 0);
    }

    private static void copyNv12ToImage(ByteBuffer nv12, Image image, int width, int height) {
        final Image.Plane[] planes = image.getPlanes();

        final Image.Plane yPlane = planes[0];
        final ByteBuffer yBuffer = yPlane.getBuffer();
        final int yRowStride = yPlane.getRowStride();
        final int yPixelStride = yPlane.getPixelStride();
        for (int row = 0; row < height; row++) {
            final int source = row * width;
            final int destination = row * yRowStride;
            for (int x = 0; x < width; x++)
                yBuffer.put(destination + x * yPixelStride, nv12.get(source + x));
        }

        final Image.Plane uPlane = planes[1];
        final Image.Plane vPlane = planes[2];
        final ByteBuffer uBuffer = uPlane.getBuffer();
        final ByteBuffer vBuffer = vPlane.getBuffer();
        final int uRowStride = uPlane.getRowStride();
        final int uPixelStride = uPlane.getPixelStride();
        final int vRowStride = vPlane.getRowStride();
        final int vPixelStride = vPlane.getPixelStride();
        final int uvOffset = width * height;
        for (int row = 0; row < height / 2; row++) {
            for (int x = 0; x < width / 2; x++) {
                final int source = uvOffset + row * width + x * 2;
                uBuffer.put(row * uRowStride + x * uPixelStride, nv12.get(source));
                vBuffer.put(row * vRowStride + x * vPixelStride, nv12.get(source + 1));
            }
        }
    }

    private void drainOnce(MediaCodec codec, Listener listener) {
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        final int index;
        try {
            index = codec.dequeueOutputBuffer(info, 0);
        } catch (RuntimeException e) {
            Log.w(TAG, "dequeueOutputBuffer failed", e);
            return;
        }

        if (index < 0)
            return;

        final ByteBuffer buffer = codec.getOutputBuffer(index);
        if (buffer != null && info.size > 0 && listener != null) {
            final boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            final boolean codecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            listener.onAccessUnit(buffer, info.offset, info.size, info.presentationTimeUs, keyFrame, codecConfig);
        }
        codec.releaseOutputBuffer(index, false);
    }
}
