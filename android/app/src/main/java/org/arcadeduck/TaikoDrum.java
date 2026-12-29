// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// Taiko drum (Tatacon) touch controller.
//
// Ported from MAME4droid's TouchTaiko
// (Copyright (C) David Valdeita (Seleuco), GPL-2.0-or-later).
// The hit geometry constants are kept unchanged so the tuned hit points and
// effects still line up with the same tatacon.png artwork.

package org.arcadeduck;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.MotionEvent;

/**
 * The Taiko drum control. Two drum faces, each with a head (don) split into an
 * upper/lower quadrant and a rim (ka); every zone drives one virtual-pad button.
 */
public final class TaikoDrum {
    public interface ButtonSink {
        void onButton(int virtualPadButton, boolean pressed);
    }

    /** Returns true if another control should receive a touch at this point. */
    public interface YieldCheck {
        boolean shouldYield(float x, float y);
    }

    public static final float DON_RATIO_X = 0.28f;
    public static final float DON_RATIO_Y = 0.36f;
    public static final float DON_CENTER_OFFSET_Y = -0.028f;

    public static final int ZONE_NONE = -1;
    public static final int ZONE_DON_UP_LEFT = 0;
    public static final int ZONE_DON_DOWN_LEFT = 1;
    public static final int ZONE_DON_UP_RIGHT = 2;
    public static final int ZONE_DON_DOWN_RIGHT = 3;
    public static final int ZONE_KA_LEFT = 4;
    public static final int ZONE_KA_RIGHT = 5;

    private static final float HEAD_SPLIT_DEAD_BAND = 0.12f;
    private static final long RETRIGGER_RELEASE_GAP_MS = 30L;
    private static final long RETRIGGER_MIN_INTERVAL_MS = 45L;
    private static final long BIG_HIT_PAIR_WINDOW_MS = 50L;
    private static final long BIG_HIT_QUIET_BEFORE_MS = 110L;
    private static final int MAX_POINTERS = 20;

    /** Peach "hit" glow used for the drum head. */
    private static final int GLOW_COLOR = 0xFFFBAD96;
    private static final float GLOW_W = 0.46f * 1.1f;
    private static final float GLOW_H = 0.60f * 1.1f;
    private static final float PRESS_OFFSET = 0.007f;

    // Continuous decaying hum: many short segments with no gaps, so the motor
    // keeps buzzing instead of rattling.
    private static final long HAPTIC_NORMAL_SEGMENT_MS = 18L;
    private static final long HAPTIC_BIG_SEGMENT_MS = 20L;
    private static final int[] HAPTIC_NORMAL_AMPLITUDES = {0, 220, 200, 180, 160, 140, 120, 100, 80, 60, 45, 30};
    // A big note hits harder and rings longer, with a slower decay.
    private static final int[] HAPTIC_BIG_AMPLITUDES =
        {0, 255, 246, 232, 218, 204, 190, 176, 162, 148, 134, 120, 106, 92, 78, 64, 50};
    private static final long[] HAPTIC_NORMAL_TIMINGS =
        BuildTimings(HAPTIC_NORMAL_AMPLITUDES.length, HAPTIC_NORMAL_SEGMENT_MS);
    private static final long[] HAPTIC_BIG_TIMINGS =
        BuildTimings(HAPTIC_BIG_AMPLITUDES.length, HAPTIC_BIG_SEGMENT_MS);

    private static long[] BuildTimings(int count, long segmentMs) {
        final long[] timings = new long[count];
        for (int i = 1; i < count; i++)
            timings[i] = segmentMs;
        return timings;
    }

    private final Context mContext;
    private final ButtonSink mButtonSink;

    private final Rect mArea = new Rect();
    private float mCenterX;
    private float mCenterY;
    private float mHalfWidth;
    private float mHalfHeight;

    private final boolean[] mOwned = new boolean[MAX_POINTERS];
    private final int[] mZoneOf = new int[MAX_POINTERS];
    private int mHeldMask;
    private final int[] mSuppressMask = new int[MAX_POINTERS];
    private final long[] mLastRetrigger = new long[MAX_POINTERS];
    private final int[] mRetriggerToken = new int[MAX_POINTERS];
    private final Handler mRetriggerHandler = new Handler(Looper.getMainLooper());

    private long mLastHitTime;
    private long mPrevHitTime;
    private int mLastHitZone = ZONE_NONE;
    private boolean mLastPairWasBig;

    private Bitmap mDrumImage;
    private boolean mImageResolved;

    // Skin images replacing the built-in drum artwork ("tatacon" / "tatacon_pressed").
    private Bitmap mSkinImage;
    private Bitmap mSkinPressedImage;

    private final Paint mFallbackFace = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFallbackRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint mGlowPaint;
    private int mGlowKey = Integer.MIN_VALUE;
    private final RectF mOuterOval = new RectF();
    private final RectF mInnerOval = new RectF();
    private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private float mAlpha = 1.0f;
    private boolean mEnabled = true;

    public TaikoDrum(Context context, ButtonSink buttonSink) {
        mContext = context;
        mButtonSink = buttonSink;
        mFallbackRim.setColor(0xFF5D4037);  // dark brown drum shell
        mFallbackFace.setColor(0xFFE0C097); // light drum head
    }

    public void setEnabled(boolean enabled) {
        mEnabled = enabled;
        if (!enabled)
            reset();
    }

    public boolean isEnabled() {
        return mEnabled;
    }

    /** Sets the skin images for the drum; null entries keep the built-in artwork. */
    public void setSkinImages(java.util.Map<String, Bitmap> images) {
        mSkinImage = (images != null) ? images.get("tatacon") : null;
        mSkinPressedImage = (images != null) ? images.get("tatacon_pressed") : null;
    }

    public void setAlpha(float alpha) {
        mAlpha = Math.max(0.0f, Math.min(1.0f, alpha));
    }

    public Rect getArea() {
        return mArea;
    }

    public void setArea(Rect area) {
        if (area == null || area.isEmpty())
            return;

        mArea.set(area);
        mCenterX = mArea.exactCenterX();
        mCenterY = mArea.exactCenterY();
        mHalfWidth = mArea.width() * 0.5f;
        mHalfHeight = mArea.height() * 0.5f;
    }

    /** True while the given pointer id is captured by the drum. */
    public boolean ownsPointer(int pointerId) {
        return pointerId >= 0 && pointerId < MAX_POINTERS && mOwned[pointerId];
    }

    public void reset() {
        cancelAllRetriggers();
        releasePointers();
        mHeldMask = 0;
        mLastHitTime = 0L;
        mPrevHitTime = 0L;
        mLastHitZone = ZONE_NONE;
        mLastPairWasBig = false;
    }

    private void releasePointers() {
        for (int i = 0; i < MAX_POINTERS; i++) {
            mOwned[i] = false;
            mZoneOf[i] = ZONE_NONE;
        }
    }

    /**
     * Which drum zone a point falls in. The centre ellipse is the head (don),
     * everything else inside the control is the rim (ka), split left/right.
     */
    public int zoneForTouch(float x, float y, int previousZone) {
        if (mHalfWidth <= 0.0f || mHalfHeight <= 0.0f)
            return ZONE_NONE;

        final float dx = (x - mCenterX) / mHalfWidth;
        // Measured from the drum head centre, which sits above the control centre.
        final float dy = (y - mCenterY) / mHalfHeight - DON_CENTER_OFFSET_Y;

        final float donCheck = (dx * dx) / (DON_RATIO_X * DON_RATIO_X) + (dy * dy) / (DON_RATIO_Y * DON_RATIO_Y);
        if (donCheck <= 1.0f) {
            final boolean left = x < mCenterX;

            // Inside the dead band keep the previous half while the finger stays
            // on the same side, so jitter around the centre line doesn't flip.
            final float headDy = dy / DON_RATIO_Y;
            final boolean up;
            if (isDonZone(previousZone) && isLeftZone(previousZone) == left &&
                Math.abs(headDy) < HEAD_SPLIT_DEAD_BAND) {
                up = isTopZone(previousZone);
            } else {
                up = headDy < 0.0f;
            }

            if (left)
                return up ? ZONE_DON_UP_LEFT : ZONE_DON_DOWN_LEFT;
            return up ? ZONE_DON_UP_RIGHT : ZONE_DON_DOWN_RIGHT;
        }

        return (x < mCenterX) ? ZONE_KA_LEFT : ZONE_KA_RIGHT;
    }

    private static boolean isDonZone(int zone) {
        return zone == ZONE_DON_UP_LEFT || zone == ZONE_DON_DOWN_LEFT || zone == ZONE_DON_UP_RIGHT ||
               zone == ZONE_DON_DOWN_RIGHT;
    }

    private static boolean isTopZone(int zone) {
        return zone == ZONE_DON_UP_LEFT || zone == ZONE_DON_UP_RIGHT;
    }

    private static boolean isLeftZone(int zone) {
        return zone == ZONE_DON_UP_LEFT || zone == ZONE_DON_DOWN_LEFT || zone == ZONE_KA_LEFT;
    }

    /** One head sensor per side: both head quadrants of a side drive one button. */
    private static int zoneMask(int zone) {
        switch (zone) {
            case ZONE_DON_UP_LEFT:
            case ZONE_DON_DOWN_LEFT:
                return 1 << (VirtualPad.BUTTON_3 - VirtualPad.BUTTON_1);
            case ZONE_DON_UP_RIGHT:
            case ZONE_DON_DOWN_RIGHT:
                return 1 << (VirtualPad.BUTTON_2 - VirtualPad.BUTTON_1);
            case ZONE_KA_LEFT:
                return 1 << (VirtualPad.BUTTON_4 - VirtualPad.BUTTON_1);
            case ZONE_KA_RIGHT:
                return 1 << (VirtualPad.BUTTON_1 - VirtualPad.BUTTON_1);
            default:
                return 0;
        }
    }

    /**
     * Routes a MotionEvent to the drum. Only pointers that went down inside the
     * drum (and not over another control) are captured.
     */
    public void handleMotion(MotionEvent event, YieldCheck yieldCheck) {
        if (!mEnabled) {
            cancelAllRetriggers();
            if (mHeldMask != 0) {
                releaseMask(mHeldMask);
                mHeldMask = 0;
            }
            releasePointers();
            return;
        }

        final int actionMasked = event.getActionMasked();
        final int actionIndex = event.getActionIndex();
        final int actionPid = event.getPointerId(actionIndex);

        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (actionPid >= 0 && actionPid < MAX_POINTERS) {
                    final int px = (int) event.getX(actionIndex);
                    final int py = (int) event.getY(actionIndex);
                    if (mArea.contains(px, py) && (yieldCheck == null || !yieldCheck.shouldYield(px, py))) {
                        cancelRetrigger(actionPid);
                        mOwned[actionPid] = true;
                    }
                }
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                // Keep heldMask so the release below still runs.
                cancelAllRetriggers();
                releasePointers();
                break;

            case MotionEvent.ACTION_POINTER_UP:
                if (actionPid >= 0 && actionPid < MAX_POINTERS) {
                    cancelRetrigger(actionPid);
                    mOwned[actionPid] = false;
                    mZoneOf[actionPid] = ZONE_NONE;
                }
                break;

            default:
                break;
        }

        // Refresh the zone of every pointer still held by the drum.
        for (int i = 0; i < event.getPointerCount(); i++) {
            final int pid = event.getPointerId(i);
            if (pid < 0 || pid >= MAX_POINTERS || !mOwned[pid])
                continue;

            final int previous = mZoneOf[pid];
            final int zone = zoneForTouch(event.getX(i), event.getY(i), previous);
            mZoneOf[pid] = zone;
            if (previous != zone)
                onZoneChanged(pid, previous, zone, event.getEventTime());
        }

        applyMask();
    }

    /**
     * Handles a pointer entering a new drum region. Sliding between the two
     * head quadrants of one side keeps the same button, but the real drum
     * would fire a fresh hit, so the button is released now and pressed again
     * after a short gap.
     */
    private void onZoneChanged(int pid, int previous, int zone, long eventTime) {
        if (zone == ZONE_NONE) {
            cancelRetrigger(pid);
            return;
        }

        final boolean sameSideHead =
            isDonZone(previous) && isDonZone(zone) && isLeftZone(previous) == isLeftZone(zone);
        if (!sameSideHead) {
            cancelRetrigger(pid);
            if (!isBitHeldByOther(pid, zone))
                onTaikoHit(zone);
            return;
        }

        final long now = SystemClock.uptimeMillis();
        if (now - mLastRetrigger[pid] < RETRIGGER_MIN_INTERVAL_MS)
            return;

        final int bit = zoneMask(zone);
        final int finalPid = pid;
        final int finalZone = zone;
        mLastRetrigger[pid] = now;
        mSuppressMask[pid] = bit;
        final int token = ++mRetriggerToken[pid];
        mRetriggerHandler.postDelayed(() -> {
            if (mRetriggerToken[finalPid] != token)
                return;
            if (!mOwned[finalPid] || zoneMask(mZoneOf[finalPid]) != bit)
                return;

            mSuppressMask[finalPid] = 0;
            if (mEnabled) {
                applyMask();
                onTaikoHit(mZoneOf[finalPid]);
            }
        }, RETRIGGER_RELEASE_GAP_MS);
    }

    /** True when another finger already holds the same drum button. */
    private boolean isBitHeldByOther(int pid, int zone) {
        final int bit = zoneMask(zone);
        if (bit == 0)
            return false;

        for (int i = 0; i < MAX_POINTERS; i++) {
            if (i == pid || !mOwned[i])
                continue;
            if ((zoneMask(mZoneOf[i]) & bit) != 0)
                return true;
        }
        return false;
    }

    /**
     * Haptic feedback for a drum hit. A normal hit clicks; two fingers landing
     * almost together on opposite sides of the same kind of region get the
     * heavy thud with a fading aftershock instead.
     */
    private void onTaikoHit(int zone) {
        final long eventTime = SystemClock.uptimeMillis();
        final boolean big = mLastHitZone != ZONE_NONE && eventTime - mLastHitTime >= 0 &&
                            eventTime - mLastHitTime <= BIG_HIT_PAIR_WINDOW_MS &&
                            isLeftZone(mLastHitZone) != isLeftZone(zone) &&
                            isDonZone(mLastHitZone) == isDonZone(zone) && !mLastPairWasBig &&
                            mLastHitTime - mPrevHitTime >= BIG_HIT_QUIET_BEFORE_MS;

        mPrevHitTime = mLastHitTime;
        mLastHitTime = eventTime;
        mLastHitZone = zone;
        mLastPairWasBig = big;

        vibrate(big);
    }

    private void vibrate(boolean big) {
        if (!Prefs.getHaptics(mContext))
            return;

        final Vibrator vibrator = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator())
            return;

        final boolean amplitudeControl = vibrator.hasAmplitudeControl();
        if (big) {
            if (amplitudeControl)
                vibrator.vibrate(VibrationEffect.createWaveform(HAPTIC_BIG_TIMINGS, HAPTIC_BIG_AMPLITUDES, -1));
            else
                vibrator.vibrate(VibrationEffect.createWaveform(HAPTIC_BIG_TIMINGS, -1));
        } else {
            if (amplitudeControl)
                vibrator.vibrate(VibrationEffect.createWaveform(HAPTIC_NORMAL_TIMINGS, HAPTIC_NORMAL_AMPLITUDES, -1));
            else
                vibrator.vibrate(VibrationEffect.createWaveform(HAPTIC_NORMAL_TIMINGS, -1));
        }
    }

    private void cancelRetrigger(int pid) {
        mRetriggerToken[pid]++;
        mSuppressMask[pid] = 0;
    }

    private void cancelAllRetriggers() {
        mRetriggerHandler.removeCallbacksAndMessages(null);
        for (int i = 0; i < MAX_POINTERS; i++) {
            mRetriggerToken[i]++;
            mSuppressMask[i] = 0;
        }
    }

    /** Recomputes the union of held drum bits and pushes the delta to the pad. */
    private void applyMask() {
        int newMask = 0;
        for (int pid = 0; pid < MAX_POINTERS; pid++) {
            if (mOwned[pid])
                newMask |= zoneMask(mZoneOf[pid]) & ~mSuppressMask[pid];
        }

        releaseMask(mHeldMask & ~newMask);
        pressMask(newMask & ~mHeldMask);
        mHeldMask = newMask;
    }

    private void pressMask(int mask) {
        for (int i = 0; i < 4; i++) {
            if ((mask & (1 << i)) != 0)
                mButtonSink.onButton(VirtualPad.BUTTON_1 + i, true);
        }
    }

    private void releaseMask(int mask) {
        for (int i = 0; i < 4; i++) {
            if ((mask & (1 << i)) != 0)
                mButtonSink.onButton(VirtualPad.BUTTON_1 + i, false);
        }
    }

    private RectF innerRectF() {
        final float iw = mHalfWidth * DON_RATIO_X;
        final float ih = mHalfHeight * DON_RATIO_Y;
        final float icY = mCenterY + mHalfHeight * DON_CENTER_OFFSET_Y;
        mInnerOval.set(mCenterX - iw, icY - ih, mCenterX + iw, icY + ih);
        return mInnerOval;
    }

    private void ensureGlowPaint() {
        final int key = ((mArea.left * 31 + mArea.top) * 31 + mArea.width()) * 31 + mArea.height();
        if (mGlowPaint != null && key == mGlowKey)
            return;

        mGlowKey = key;
        final float r = Math.max(2.0f, mHalfWidth * GLOW_W * 0.5f);
        mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mGlowPaint.setShader(new RadialGradient(mCenterX, mCenterY, r,
                                               new int[]{GLOW_COLOR, GLOW_COLOR & 0x00FFFFFF},
                                               new float[]{0.0f, 1.0f}, Shader.TileMode.CLAMP));
    }

    private void resolveImage() {
        if (mImageResolved)
            return;

        mImageResolved = true;
        mDrumImage = BitmapFactory.decodeResource(mContext.getResources(), R.drawable.tatacon);
    }

    public void draw(Canvas canvas) {
        if (mArea.isEmpty() || mHalfWidth <= 0.0f || mHalfHeight <= 0.0f)
            return;

        resolveImage();

        final int alpha = Math.round(255.0f * mAlpha);
        final boolean pressed = (mHeldMask != 0);
        final boolean donPressed = (mHeldMask & (zoneMask(ZONE_DON_UP_LEFT) | zoneMask(ZONE_DON_UP_RIGHT))) != 0;

        final int save = canvas.save();
        if (pressed)
            canvas.translate(0.0f, mArea.height() * PRESS_OFFSET);

        final Bitmap skinBitmap = (pressed && mSkinPressedImage != null) ? mSkinPressedImage : mSkinImage;
        if (skinBitmap != null) {
            mBitmapPaint.setAlpha(pressed ? Math.min((int) (alpha * 1.15f), 255) : alpha);
            canvas.drawBitmap(skinBitmap, null, mArea, mBitmapPaint);
        } else if (mDrumImage != null) {
            mBitmapPaint.setAlpha(pressed ? Math.min((int) (alpha * 1.15f), 255) : alpha);
            canvas.drawBitmap(mDrumImage, null, mArea, mBitmapPaint);
        } else {
            mOuterOval.set(mArea.left, mArea.top, mArea.right, mArea.bottom);
            mFallbackRim.setAlpha(alpha);
            mFallbackFace.setAlpha(alpha);
            canvas.drawOval(mOuterOval, mFallbackRim);
            canvas.drawOval(innerRectF(), mFallbackFace);
        }
        canvas.restoreToCount(save);

        if (!mEnabled)
            return;

        // Only the head flashes; the rim (ka) deliberately has no effect.
        if (donPressed) {
            ensureGlowPaint();
            mGlowPaint.setAlpha(Math.min((int) (alpha * 1.45f), 255));
            final float gw = Math.max(2.0f, mHalfWidth * GLOW_W);
            final float gh = Math.max(2.0f, mHalfHeight * GLOW_H);
            canvas.drawOval(mCenterX - gw * 0.5f, mCenterY - gh * 0.5f, mCenterX + gw * 0.5f,
                            mCenterY + gh * 0.5f, mGlowPaint);
        }
    }
}
