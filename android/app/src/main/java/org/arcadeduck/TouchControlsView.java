// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.HashMap;
import java.util.Map;

/**
 * On-screen arcade controls: a D-pad, six action buttons, Start and Coin.
 *
 * <p>Multi-touch is tracked per pointer; sliding a finger from one control to another releases
 * the old one and presses the new one. Events are forwarded to the virtual pad in the native
 * layer, so they use the same bindings as a physical gamepad.
 */
public final class TouchControlsView extends View {
    private static final int NUM_CONTROLS = 12;
    private static final int PRESSED_FILL_COLOR = 0xCCFFD24A;
    private static final int IDLE_FILL_COLOR = 0x59000000;
    private static final int PRESSED_STROKE_COLOR = 0xFFFFFFFF;
    private static final int IDLE_STROKE_COLOR = 0x99FFFFFF;

    private static final class Control {
        final int button;
        final String label;
        final RectF bounds = new RectF();
        boolean circle;
        boolean pressed;
        int pointers;
        float cornerRadius;
        float textSize;

        Control(int button, String label) {
            this.button = button;
            this.label = label;
        }
    }

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Control[] mControls = new Control[NUM_CONTROLS];
    private final Map<Integer, Integer> mPointerButtons = new HashMap<>();
    private float mControlScale = 1.0f;
    private float mControlAlpha = 1.0f;

    public TouchControlsView(Context context) {
        super(context);
        setWillNotDraw(false);
        setFocusable(false);
        setClickable(false);

        for (int i = 0; i < NUM_CONTROLS; i++)
            mControls[i] = new Control(i, labelForButton(i));

        mStrokePaint.setStyle(Paint.Style.STROKE);
        mTextPaint.setTextAlign(Paint.Align.CENTER);
        mTextPaint.setTypeface(Typeface.DEFAULT_BOLD);
    }

    private static String labelForButton(int button) {
        switch (button) {
            case VirtualPad.UP:
                return "\u25B2";
            case VirtualPad.DOWN:
                return "\u25BC";
            case VirtualPad.LEFT:
                return "\u25C0";
            case VirtualPad.RIGHT:
                return "\u25B6";
            case VirtualPad.START:
                return "START";
            case VirtualPad.COIN:
                return "COIN";
            default:
                return Integer.toString(button - VirtualPad.BUTTON_1 + 1);
        }
    }

    /** Releases every pressed control, e.g. when the activity pauses. */
    public void releaseAll() {
        for (Control control : mControls) {
            control.pointers = 0;
            if (!control.pressed)
                continue;
            control.pressed = false;
            ArcadeDuckNative.setButton(control.button, false);
        }
        mPointerButtons.clear();
        invalidate();
    }

    /** Scales the controls relative to their default size. */
    public void setControlScale(float scale) {
        scale = Math.max(0.5f, Math.min(2.0f, scale));
        if (mControlScale == scale)
            return;
        mControlScale = scale;
        layoutControls(getWidth(), getHeight());
        invalidate();
    }

    /** Sets the opacity of the controls, from fully transparent to fully opaque. */
    public void setControlAlpha(float alpha) {
        alpha = Math.max(0.1f, Math.min(1.0f, alpha));
        if (mControlAlpha == alpha)
            return;
        mControlAlpha = alpha;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layoutControls(width, height);
    }

    private void layoutControls(int width, int height) {
        if (width == 0 || height == 0)
            return;

        final float scale = Math.min(1.0f, width / (float) dp(900)) * mControlScale;
        final float margin = dp(20) * scale;

        // D-pad in the bottom-left corner: a 3x3 grid with only the arms active.
        final float cell = dp(58) * scale;
        final float dpadLeft = margin;
        final float dpadTop = height - margin - cell * 3.0f;
        setBounds(VirtualPad.UP, dpadLeft + cell, dpadTop, dpadLeft + cell * 2.0f, dpadTop + cell);
        setBounds(VirtualPad.DOWN, dpadLeft + cell, dpadTop + cell * 2.0f, dpadLeft + cell * 2.0f,
                  dpadTop + cell * 3.0f);
        setBounds(VirtualPad.LEFT, dpadLeft, dpadTop + cell, dpadLeft + cell, dpadTop + cell * 2.0f);
        setBounds(VirtualPad.RIGHT, dpadLeft + cell * 2.0f, dpadTop + cell, dpadLeft + cell * 3.0f,
                  dpadTop + cell * 2.0f);

        // Action buttons in the bottom-right corner, two rows of three.
        final float radius = dp(30) * scale;
        final float gap = dp(18) * scale;
        final float right = width - margin;
        final float bottom = height - margin;
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 3; col++) {
                final int button = VirtualPad.BUTTON_1 + row * 3 + col;
                final float cx = right - radius - (2 - col) * (radius * 2.0f + gap);
                final float cy = bottom - radius - row * (radius * 2.0f + gap);
                final Control control = mControls[button];
                control.circle = true;
                control.bounds.set(cx - radius, cy - radius, cx + radius, cy + radius);
            }
        }

        // Start and Coin pills along the top edge.
        final float pillWidth = dp(92) * scale;
        final float pillHeight = dp(40) * scale;
        final float pillGap = dp(16) * scale;
        final float pillLeft = (width - pillWidth * 2.0f - pillGap) / 2.0f;
        setBounds(VirtualPad.START, pillLeft, margin, pillLeft + pillWidth, margin + pillHeight);
        setBounds(VirtualPad.COIN, pillLeft + pillWidth + pillGap, margin, pillLeft + pillWidth * 2.0f + pillGap,
                  margin + pillHeight);

        for (Control control : mControls) {
            control.cornerRadius = control.circle ? 0.0f : Math.min(control.bounds.height() / 2.0f, dp(10) * scale);
            control.textSize = (control.button >= VirtualPad.START) ? dp(14) * scale : dp(18) * scale;
        }
    }

    private void setBounds(int button, float left, float top, float right, float bottom) {
        mControls[button].bounds.set(left, top, right, bottom);
    }

    private int withControlAlpha(int color) {
        return (color & 0x00FFFFFF) | (Math.round(Color.alpha(color) * mControlAlpha) << 24);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        for (Control control : mControls) {
            mFillPaint.setColor(withControlAlpha(control.pressed ? PRESSED_FILL_COLOR : IDLE_FILL_COLOR));
            mStrokePaint.setColor(withControlAlpha(control.pressed ? PRESSED_STROKE_COLOR : IDLE_STROKE_COLOR));
            mStrokePaint.setStrokeWidth(dp(2));

            if (control.circle) {
                final float radius = control.bounds.width() / 2.0f;
                canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, mFillPaint);
                canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, mStrokePaint);
            } else {
                canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mFillPaint);
                canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mStrokePaint);
            }

            mTextPaint.setColor(withControlAlpha(control.pressed ? Color.BLACK : Color.WHITE));
            mTextPaint.setTextSize(control.textSize);
            final Paint.FontMetrics metrics = mTextPaint.getFontMetrics();
            canvas.drawText(control.label, control.bounds.centerX(),
                            control.bounds.centerY() - (metrics.ascent + metrics.descent) / 2.0f, mTextPaint);
        }
    }

    // This is a game control surface, not a clickable widget; the controls are
    // exposed to assistive technology through the virtual-pad actions instead.
    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            {
                final int index = event.getActionIndex();
                final int hit = hitTest(event.getX(index), event.getY(index));
                if (hit < 0)
                    return event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN || !mPointerButtons.isEmpty();

                assignPointer(event.getPointerId(index), hit);
                return true;
            }

            case MotionEvent.ACTION_MOVE:
            {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    final int pointerId = event.getPointerId(i);
                    final Integer current = mPointerButtons.get(pointerId);
                    final int hit = hitTest(event.getX(i), event.getY(i));
                    if (current != null && current == hit)
                        continue;
                    if (current != null)
                        releasePointer(pointerId);
                    if (hit >= 0)
                        assignPointer(pointerId, hit);
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                releasePointer(event.getPointerId(event.getActionIndex()));
                return true;

            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                return true;

            default:
                return true;
        }
    }

    private void assignPointer(int pointerId, int button) {
        mPointerButtons.put(pointerId, button);
        final Control control = mControls[button];
        if (control.pointers++ == 0)
            setPressed(control, true);
    }

    private void releasePointer(int pointerId) {
        final Integer button = mPointerButtons.remove(pointerId);
        if (button == null)
            return;

        final Control control = mControls[button];
        if (control.pointers > 0 && --control.pointers == 0)
            setPressed(control, false);
    }

    private void setPressed(Control control, boolean pressed) {
        control.pressed = pressed;
        ArcadeDuckNative.setButton(control.button, pressed);
        invalidate();
    }

    private int hitTest(float x, float y) {
        for (int i = mControls.length - 1; i >= 0; i--) {
            final Control control = mControls[i];
            if (control.circle) {
                final float radius = control.bounds.width() / 2.0f;
                final float dx = x - control.bounds.centerX();
                final float dy = y - control.bounds.centerY();
                if (dx * dx + dy * dy <= radius * radius)
                    return i;
            } else if (control.bounds.contains(x, y)) {
                return i;
            }
        }
        return -1;
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseAll();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE)
            releaseAll();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
