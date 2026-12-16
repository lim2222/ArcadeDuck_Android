// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.util.Log;

import org.arcadeduck.NativeBridge;

import java.nio.ByteBuffer;

/**
 * Pulls the host's mixed audio output from the native side and forwards it to the viewer as
 * PCM packets, mirroring {@link RemotePlayVideoEncoder}'s role for video.
 */
public final class RemotePlayAudioStreamer {
    private static final String TAG = "RemotePlayAudio";
    private static final int MAX_FRAMES = 256;

    private Thread mThread;
    private volatile boolean mRunning;
    private ByteBuffer mBuffer;
    private final long[] mInfo = new long[2];

    public boolean start() {
        stop();

        mBuffer = ByteBuffer.allocateDirect(MAX_FRAMES * 4);
        if (!NativeBridge.setRemotePlayAudioEnabled(true))
            return false;

        mRunning = true;
        mThread = new Thread(this::run, "RemotePlayAudio");
        mThread.start();
        Log.i(TAG, "Audio streaming started at " + NativeBridge.getRemotePlayAudioSampleRate() + " Hz");
        return true;
    }

    public void stop() {
        mRunning = false;
        NativeBridge.setRemotePlayAudioEnabled(false);

        if (mThread != null) {
            try {
                mThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mThread = null;
        }
        mBuffer = null;
    }

    private void run() {
        while (mRunning) {
            final int frames = NativeBridge.pollRemoteAudio(mBuffer, mInfo, MAX_FRAMES, 50);
            if (frames > 0)
                RemotePlayHost.getInstance().sendAudio(mBuffer, frames, mInfo[0], mInfo[1]);
        }
    }
}
