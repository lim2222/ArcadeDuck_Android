// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import org.arcadeduck.NativeBridge;

import java.io.IOException;
import java.nio.ByteBuffer;

/** H.264 encoder fed by the GL capture surface. */
public final class RemotePlayVideoEncoder {
    private static final String TAG = "RemotePlayEncoder";
    private static final String MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC;

    public interface Listener {
        void onAccessUnit(ByteBuffer data, int offset, int size, long presentationTimeUs, boolean keyFrame);
    }

    private MediaCodec mCodec;
    private Surface mInputSurface;
    private Thread mDrainThread;
    private volatile boolean mRunning;

    public boolean start(int width, int height, int bitrate, int frameRate, Listener listener) {
        stop();

        try {
            final MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                              MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                              MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            format.setInteger(MediaFormat.KEY_LATENCY, 1);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);

            mCodec = MediaCodec.createEncoderByType(MIME_TYPE);
            mCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            mInputSurface = mCodec.createInputSurface();
            mCodec.start();

            mRunning = true;
            mDrainThread = new Thread(() -> drain(listener), "RemotePlayEncode");
            mDrainThread.start();
            NativeBridge.setRemotePlaySurface(mInputSurface);
            Log.i(TAG, "Encoder started: " + width + "x" + height + " @" + frameRate + " " + bitrate + "bps");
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
        NativeBridge.setRemotePlaySurface(null);

        if (mDrainThread != null) {
            try {
                mDrainThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mDrainThread = null;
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

        if (mInputSurface != null) {
            mInputSurface.release();
            mInputSurface = null;
        }
    }

    private void drain(Listener listener) {
        final MediaCodec codec = mCodec;
        if (codec == null)
            return;

        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (mRunning) {
            final int index;
            try {
                index = codec.dequeueOutputBuffer(info, 10000);
            } catch (RuntimeException e) {
                Log.w(TAG, "dequeueOutputBuffer failed", e);
                break;
            }

            if (index < 0)
                continue;

            final ByteBuffer buffer = codec.getOutputBuffer(index);
            if (buffer != null && info.size > 0 && listener != null) {
                final boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                listener.onAccessUnit(buffer, info.offset, info.size, info.presentationTimeUs, keyFrame);
            }
            codec.releaseOutputBuffer(index, false);
        }
    }
}
