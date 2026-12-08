// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** Haptic feedback for the touch controls and the Taiko drum. */
public final class Haptics {
    /** 100 ms gravelly rattle for the action buttons. */
    private static final long[] BUTTON_TIMINGS = {0, 10, 6, 10, 6, 10, 6, 10, 6, 10, 6, 10, 6, 10};
    private static final int[] BUTTON_AMPLITUDES = {0, 255, 90, 230, 80, 255, 110, 220, 90, 255, 120, 200, 90, 160};

    private Haptics() {}

    private static Vibrator getVibrator(Context context) {
        final Vibrator vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        return (vibrator != null && vibrator.hasVibrator()) ? vibrator : null;
    }

    /** Button hit: a short gravelly rattle rather than a single click. */
    public static void button(Context context) {
        if (!Prefs.getHaptics(context))
            return;

        final Vibrator vibrator = getVibrator(context);
        if (vibrator == null)
            return;

        if (vibrator.hasAmplitudeControl())
            vibrator.vibrate(VibrationEffect.createWaveform(BUTTON_TIMINGS, BUTTON_AMPLITUDES, -1));
        else
            vibrator.vibrate(VibrationEffect.createWaveform(BUTTON_TIMINGS, -1));
    }

    /** One tick when the D-pad enters a new direction (including diagonals). */
    public static void dPad(Context context) {
        oneShot(context, 18L, 180);
    }

    /** One tick when the analog stick reaches its outer edge. */
    public static void stickEdge(Context context) {
        oneShot(context, 22L, 220);
    }

    private static void oneShot(Context context, long milliseconds, int amplitude) {
        if (!Prefs.getHaptics(context))
            return;

        final Vibrator vibrator = getVibrator(context);
        if (vibrator == null)
            return;

        vibrator.vibrate(VibrationEffect.createOneShot(
            milliseconds, vibrator.hasAmplitudeControl() ? amplitude : VibrationEffect.DEFAULT_AMPLITUDE));
    }
}
