// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Plays the PCM audio streamed by the host. The network thread only appends packets to a small
 * jitter queue; a dedicated thread drains it into a low-latency {@link AudioTrack}.
 */
final class RemotePlayAudioPlayer {
    private static final String TAG = "RemotePlayAudio";
    private static final int TARGET_BUFFER_MS = 40;
    private static final int MAX_BUFFER_MS = 400;

    private final LinkedBlockingQueue<byte[]> mQueue = new LinkedBlockingQueue<>();
    private AudioTrack mTrack;
    private Thread mThread;
    private volatile boolean mRunning;
    private int mSampleRate = 44100;
    private int mQueuedBytes;

    void start(int sampleRate) {
        if (mRunning)
            return;

        mSampleRate = (sampleRate > 0) ? sampleRate : 44100;
        final int minBuffer =
            AudioTrack.getMinBufferSize(mSampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        final int bufferSize = Math.max(minBuffer, 1024);

        mTrack = new AudioTrack.Builder()
                      .setAudioAttributes(new AudioAttributes.Builder()
                                              .setUsage(AudioAttributes.USAGE_MEDIA)
                                              .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                              .build())
                      .setAudioFormat(new AudioFormat.Builder()
                                          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                          .setSampleRate(mSampleRate)
                                          .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                          .build())
                      .setBufferSizeInBytes(bufferSize)
                      .setTransferMode(AudioTrack.MODE_STREAM)
                      .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                      .build();
        if (mTrack.getState() != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "Could not create the audio track");
            mTrack.release();
            mTrack = null;
            return;
        }

        mQueue.clear();
        mQueuedBytes = 0;
        mTrack.play();
        mRunning = true;
        mThread = new Thread(this::run, "RemotePlayAudioOut");
        mThread.start();
        Log.i(TAG, "Audio playback started at " + mSampleRate + " Hz (min buffer " + minBuffer + ", using " +
                       bufferSize + " bytes)");
    }

    void stop() {
        mRunning = false;

        // Stopping the track first unblocks a writer waiting in write().
        if (mTrack != null) {
            try {
                mTrack.stop();
            } catch (RuntimeException ignored) {
            }
        }

        if (mThread != null) {
            try {
                mThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mThread = null;
        }
        if (mTrack != null) {
            mTrack.release();
            mTrack = null;
        }
        mQueue.clear();
        mQueuedBytes = 0;
    }

    void queue(byte[] pcm) {
        if (!mRunning || pcm.length == 0)
            return;

        // Do not let a slow consumer turn into seconds of latency.
        final int maxBytes = mSampleRate * MAX_BUFFER_MS / 1000 * 4;
        if (mQueuedBytes + pcm.length > maxBytes) {
            mQueue.clear();
            mQueuedBytes = 0;
        }

        mQueuedBytes += pcm.length;
        mQueue.offer(pcm);
    }

    private void run() {
        final int targetBytes = mSampleRate * TARGET_BUFFER_MS / 1000 * 4;
        boolean started = false;

        long statsStartNs = System.nanoTime();
        int statsPackets = 0;
        long statsFrames = 0;
        double statsSumSquares = 0.0;
        long statsSamples = 0;
        int statsUnderruns = mTrack.getUnderrunCount();

        while (mRunning) {
            final byte[] packet;
            try {
                packet = mQueue.poll(20, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (packet == null)
                continue;

            if (!started) {
                if (mQueuedBytes < targetBytes) {
                    // Not enough buffered yet; put it back and wait a little longer.
                    mQueue.offer(packet);
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        break;
                    }
                    continue;
                }
                started = true;
            }

            mQueuedBytes = Math.max(0, mQueuedBytes - packet.length);
            mTrack.write(packet, 0, packet.length);

            for (int i = 0; i + 1 < packet.length; i += 8) {
                final int sample = (short) (((packet[i + 1] & 0xFF) << 8) | (packet[i] & 0xFF));
                statsSumSquares += (double) sample * sample;
                statsSamples++;
            }
            statsPackets++;
            statsFrames += packet.length / 4;

            final long elapsed = System.nanoTime() - statsStartNs;
            if (elapsed >= 5_000_000_000L) {
                final int underruns = mTrack.getUnderrunCount();
                final double seconds = elapsed / 1_000_000_000.0;
                final double rms = (statsSamples > 0) ? Math.sqrt(statsSumSquares / statsSamples) : 0.0;
                Log.i(TAG, String.format(java.util.Locale.ROOT,
                                         "stats: packets=%d frames=%.0f/s rms=%.0f underruns=+%d (total %d) buffered=%d ms",
                                         statsPackets, statsFrames / seconds, rms, underruns - statsUnderruns,
                                         underruns, mQueuedBytes / 4 * 1000 / mSampleRate));
                statsStartNs = System.nanoTime();
                statsPackets = 0;
                statsFrames = 0;
                statsSumSquares = 0.0;
                statsSamples = 0;
                statsUnderruns = underruns;
            }
        }
    }
}
