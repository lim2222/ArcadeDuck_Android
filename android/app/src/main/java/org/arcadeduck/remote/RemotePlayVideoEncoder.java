// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import org.arcadeduck.NativeBridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;

/**
 * H.264 encoder fed either by the GPU capture thread (Surface input) or by NV12 frames read
 * back from the GL renderer (ByteBuffer input).
 */
public final class RemotePlayVideoEncoder {
    private static final String TAG = "RemotePlayEncoder";
    private static final String MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC;

    public interface Listener {
        void onAccessUnit(ByteBuffer data, int offset, int size, long presentationTimeUs, boolean keyFrame,
                          boolean codecConfig);
    }

    private MediaCodec mCodec;
    private Surface mInputSurface;
    private boolean mSurfaceInput;
    private Thread mInputThread;
    private Thread mOutputThread;
    private volatile boolean mRunning;
    private int mWidth;
    private int mHeight;
    private ByteBuffer mFrameBuffer;
    private final long[] mFrameInfo = new long[4];
    private final Map<Long, long[]> mPendingFrames = new java.util.concurrent.ConcurrentHashMap<>();
    private long mStatsStartNs;
    private long mStatsBytes;
    private long mStatsEncodeNs;
    private long mStatsMaxEncodeNs;
    private long mStatsCaptureUs;
    private int mStatsFrames;
    private int mStatsLatencyFrames;

    public boolean start(int width, int height, int bitrate, int frameRate, Listener listener) {
        stop();

        mWidth = width;
        mHeight = height;

        // Prefer rendering straight into the encoder from the capture thread: no readback and
        // no NV12 conversion. Fall back to the CPU path if the EGL handoff is unavailable.
        if (startSurfaceInput(width, height, bitrate, frameRate, listener))
            return true;

        return startBufferInput(width, height, bitrate, frameRate, listener);
    }

    private boolean startSurfaceInput(int width, int height, int bitrate, int frameRate, Listener listener) {
        MediaCodec codec = null;
        Surface surface = null;
        try {
            int tuning = 0;
            while (true) {
                final MediaFormat format = buildFormat(width, height, bitrate, frameRate, tuning, true);
                codec = MediaCodec.createEncoderByType(MIME_TYPE);
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    break;
                } catch (MediaCodec.CodecException e) {
                    codec.release();
                    codec = null;
                    if (tuning >= 3)
                        throw e;
                    Log.w(TAG, "Encoder rejected tuning level " + tuning + ", retrying with fewer keys", e);
                    tuning++;
                }
            }
            Log.i(TAG, "Using encoder tuning level " + tuning + " for Surface input");

            surface = codec.createInputSurface();
            if (!NativeBridge.setRemotePlayCaptureSurface(surface, width, height)) {
                Log.i(TAG, "EGL capture surface unavailable; falling back to CPU readback");
                surface.release();
                codec.release();
                return false;
            }

            codec.start();
            mCodec = codec;
            mInputSurface = surface;
            mSurfaceInput = true;
            mStatsStartNs = System.nanoTime();
            mRunning = true;
            mOutputThread = new Thread(() -> runOutput(listener), "RemotePlayEncodeOut");
            mOutputThread.start();
            Log.i(TAG, "Encoder " + codec.getName() + " started with Surface input: " + width + "x" + height + " @" +
                           frameRate + " " + bitrate + "bps");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Surface input encoder failed; falling back to CPU readback", e);
            if (surface != null) {
                NativeBridge.setRemotePlayCaptureSurface(null, 0, 0);
                surface.release();
            }
            if (codec != null)
                codec.release();
            return false;
        }
    }

    private boolean startBufferInput(int width, int height, int bitrate, int frameRate, Listener listener) {
        try {
            int tuning = 0;
            while (true) {
                final MediaFormat format = buildFormat(width, height, bitrate, frameRate, tuning, false);
                mCodec = MediaCodec.createEncoderByType(MIME_TYPE);
                try {
                    mCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    break;
                } catch (MediaCodec.CodecException e) {
                    mCodec.release();
                    mCodec = null;
                    if (tuning >= 3)
                        throw e;
                    Log.w(TAG, "Encoder rejected tuning level " + tuning + ", retrying with fewer keys", e);
                    tuning++;
                }
            }
            Log.i(TAG, "Using encoder tuning level " + tuning);
            mCodec.start();

            mFrameBuffer = ByteBuffer.allocateDirect(width * height * 3 / 2);
            mStatsStartNs = System.nanoTime();

            NativeBridge.setRemotePlayCaptureEnabled(true, width, height);
            mRunning = true;
            mInputThread = new Thread(this::runInput, "RemotePlayEncodeIn");
            mOutputThread = new Thread(() -> runOutput(listener), "RemotePlayEncodeOut");
            mInputThread.start();
            mOutputThread.start();
            Log.i(TAG, "Encoder " + mCodec.getName() + " started: " + width + "x" + height + " @" + frameRate + " " +
                           bitrate + "bps");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Failed to start encoder", e);
            stop();
            return false;
        }
    }

    private static MediaFormat buildFormat(int width, int height, int bitrate, int frameRate, int tuning,
                                           boolean surfaceInput) {
        final MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                          surfaceInput ? MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface :
                                         MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        format.setInteger(MediaFormat.KEY_LATENCY, 1);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (tuning == 0) {
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            // Not a public key, but the Qualcomm encoder understands it.
            format.setInteger("max-b-frames", 0);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        } else if (tuning == 1) {
            format.setInteger("max-b-frames", 0);
        } else if (tuning == 2) {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        return format;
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

        // Detach the encoder Surface first: the capture thread must release its EGL surface
        // while the codec is still consuming buffers, or eglSwapBuffers() can block.
        if (mSurfaceInput) {
            NativeBridge.setRemotePlayCaptureSurface(null, 0, 0);
            mSurfaceInput = false;
        }
        NativeBridge.setRemotePlayCaptureEnabled(false, mWidth, mHeight);

        for (Thread thread : new Thread[]{mInputThread, mOutputThread}) {
            if (thread == null)
                continue;
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                // Do not release the codec under a thread that is still using it.
                Log.e(TAG, "Encoder thread did not stop; leaving the codec allocated");
                mInputThread = null;
                mOutputThread = null;
                return;
            }
        }
        mInputThread = null;
        mOutputThread = null;

        if (mCodec != null) {
            try {
                mCodec.stop();
            } catch (RuntimeException e) {
                Log.w(TAG, "Codec stop failed", e);
            }
            mCodec.release();
            mCodec = null;
        }
        if (mInputSurface != null) {
            mInputSurface.release();
            mInputSurface = null;
        }
        mFrameBuffer = null;
    }

    /** Input thread: pull captured frames and feed the encoder (ByteBuffer path only). */
    private void runInput() {
        final MediaCodec codec = mCodec;
        if (codec == null)
            return;

        while (mRunning) {
            final int size = NativeBridge.pollRemoteVideo(mFrameBuffer, mFrameInfo, 100);
            if (size > 0)
                queueFrame(codec, size, mFrameInfo[2], mFrameInfo[3]);
        }
    }

    /** Output thread: never let encoder output wait behind an input dequeue. */
    private void runOutput(Listener listener) {
        final MediaCodec codec = mCodec;
        if (codec == null)
            return;

        while (mRunning)
            drainOnce(codec, listener, 10000);
    }

    private void queueFrame(MediaCodec codec, int size, long presentationTimeUs, long captureUs) {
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
        mPendingFrames.put(presentationTimeUs, new long[]{System.nanoTime(), captureUs});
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

    private void drainOnce(MediaCodec codec, Listener listener, int timeoutUs) {
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        final int index;
        try {
            index = codec.dequeueOutputBuffer(info, timeoutUs);
        } catch (RuntimeException e) {
            Log.w(TAG, "dequeueOutputBuffer failed", e);
            return;
        }

        if (index < 0)
            return;

        final boolean codecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        final ByteBuffer buffer = codec.getOutputBuffer(index);
        if (buffer != null && codecConfig)
            logSpsProfile(buffer, info.offset, info.size);
        if (buffer != null && info.size > 0 && listener != null) {
            final boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            listener.onAccessUnit(buffer, info.offset, info.size, info.presentationTimeUs, keyFrame, codecConfig);
        }
        codec.releaseOutputBuffer(index, false);

        if (codecConfig || info.size == 0)
            return;

        final long[] pending = mPendingFrames.remove(info.presentationTimeUs);
        mStatsFrames++;
        mStatsBytes += info.size;
        if (pending != null) {
            mStatsLatencyFrames++;
            final long encodeNs = System.nanoTime() - pending[0];
            mStatsEncodeNs += encodeNs;
            mStatsMaxEncodeNs = Math.max(mStatsMaxEncodeNs, encodeNs);
            mStatsCaptureUs += pending[1];
        }
        if (mStatsFrames >= 60)
            logStats();
    }

    private static void logSpsProfile(ByteBuffer buffer, int offset, int size) {
        // Find the SPS NAL (type 7) and print its first three bytes.
        for (int i = offset; i + 3 < (offset + size); i++) {
            if ((buffer.get(i) & 0x1F) != 7)
                continue;
            final int profile = buffer.get(i + 1) & 0xFF;
            final int constraints = buffer.get(i + 2) & 0xFF;
            final int level = buffer.get(i + 3) & 0xFF;
            Log.i(TAG, String.format(java.util.Locale.ROOT,
                                     "SPS profile=%d constraints=0x%02X level=%d", profile, constraints, level));
            return;
        }
    }

    private void logStats() {
        final long elapsedNs = Math.max(1, System.nanoTime() - mStatsStartNs);
        final double seconds = elapsedNs / 1_000_000_000.0;
        final double fps = mStatsFrames / seconds;
        final double kbps = (mStatsBytes * 8.0 / 1000.0) / seconds;
        if (mStatsLatencyFrames > 0) {
            Log.i(TAG, String.format(java.util.Locale.ROOT,
                                     "stats: fps=%.1f kbps=%.0f enc=%.1f/%.1f ms cap=%.1f ms", fps, kbps,
                                     mStatsEncodeNs / 1_000_000.0 / mStatsLatencyFrames,
                                     mStatsMaxEncodeNs / 1_000_000.0,
                                     mStatsCaptureUs / 1000.0 / mStatsLatencyFrames));
        } else {
            // Surface input: capture time is logged by the native capture thread instead.
            Log.i(TAG, String.format(java.util.Locale.ROOT, "stats: fps=%.1f kbps=%.0f (Surface input)", fps, kbps));
        }
        mStatsStartNs = System.nanoTime();
        mStatsFrames = 0;
        mStatsBytes = 0;
        mStatsEncodeNs = 0;
        mStatsMaxEncodeNs = 0;
        mStatsCaptureUs = 0;
        mStatsLatencyFrames = 0;
    }
}
