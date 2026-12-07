// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * On-screen arcade controls: a D-pad, six action buttons, Start and Coin.
 *
 * <p>Multi-touch is tracked per pointer; sliding a finger from one control to another releases
 * the old one and presses the new one. Events are forwarded to the virtual pad in the native
 * layer, so they use the same bindings as a physical gamepad.
 *
 * <p>Controls can be edited: positions are stored normalized to the view and every control has
 * its own scale, so a layout can be dragged together and persisted across launches.
 */
public final class TouchControlsView extends View {
    public interface EditListener {
        void onControlSelected(int button);
    }

    private static final int NUM_CONTROLS = 12;
    private static final int PRESSED_FILL_COLOR = 0xCCFFD24A;
    private static final int IDLE_FILL_COLOR = 0x59000000;
    private static final int PRESSED_STROKE_COLOR = 0xFFFFFFFF;
    private static final int IDLE_STROKE_COLOR = 0x99FFFFFF;
    private static final float MIN_ITEM_SCALE = 0.4f;
    private static final float MAX_ITEM_SCALE = 2.5f;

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

    // Customizable layout: normalized center position and per-control scale.
    private final float[] mNormX = new float[NUM_CONTROLS];
    private final float[] mNormY = new float[NUM_CONTROLS];
    private final float[] mItemScale = new float[NUM_CONTROLS];
    private boolean mHasCustomLayout;

    // Edit mode state.
    private boolean mEditMode;
    private int mSelectedButton = -1;
    private EditListener mEditListener;
    private final Map<Integer, Integer> mEditPointerButtons = new HashMap<>();
    private final Map<Integer, float[]> mEditPointerOffsets = new HashMap<>();

    private float mControlScale = 1.0f;
    private float mControlAlpha = 1.0f;

    public TouchControlsView(Context context) {
        super(context);
        setWillNotDraw(false);
        setFocusable(false);
        setClickable(false);

        for (int i = 0; i < NUM_CONTROLS; i++) {
            mControls[i] = new Control(i, labelForButton(i));
            mItemScale[i] = 1.0f;
        }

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

    /** Human-readable name of a control, used by the layout editor. */
    public static String controlName(int button) {
        switch (button) {
            case VirtualPad.UP:
                return "D-pad Up";
            case VirtualPad.DOWN:
                return "D-pad Down";
            case VirtualPad.LEFT:
                return "D-pad Left";
            case VirtualPad.RIGHT:
                return "D-pad Right";
            case VirtualPad.START:
                return "Start";
            case VirtualPad.COIN:
                return "Coin";
            default:
                return "Button " + (button - VirtualPad.BUTTON_1 + 1);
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

    public void setEditListener(EditListener listener) {
        mEditListener = listener;
    }

    public boolean isEditMode() {
        return mEditMode;
    }

    public void setEditMode(boolean enabled) {
        if (mEditMode == enabled)
            return;

        mEditMode = enabled;
        mEditPointerButtons.clear();
        mEditPointerOffsets.clear();
        if (enabled) {
            // Freeze the current layout into the editable model.
            mHasCustomLayout = true;
        } else {
            selectControl(-1);
        }
        invalidate();
    }

    public int getSelectedButton() {
        return mSelectedButton;
    }

    public float getSelectedScale() {
        return (mSelectedButton >= 0) ? mItemScale[mSelectedButton] : 1.0f;
    }

    /** Grows or shrinks the selected control. Returns the new scale. */
    public float adjustSelectedScale(float delta) {
        if (mSelectedButton < 0)
            return 1.0f;

        mItemScale[mSelectedButton] =
            Math.max(MIN_ITEM_SCALE, Math.min(MAX_ITEM_SCALE, mItemScale[mSelectedButton] + delta));
        layoutControls(getWidth(), getHeight());
        invalidate();
        return mItemScale[mSelectedButton];
    }

    public void resetLayout() {
        mHasCustomLayout = false;
        for (int i = 0; i < NUM_CONTROLS; i++)
            mItemScale[i] = 1.0f;
        layoutControls(getWidth(), getHeight());
        mHasCustomLayout = true;
        invalidate();
    }

    /** Serializes the layout for persistence. */
    public String serializeLayout() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < NUM_CONTROLS; i++) {
            if (i > 0)
                sb.append(';');
            sb.append(String.format(Locale.ROOT, "%d,%.5f,%.5f,%.3f", i, mNormX[i], mNormY[i], mItemScale[i]));
        }
        return sb.toString();
    }

    /** Restores a layout produced by {@link #serializeLayout()}. */
    public void deserializeLayout(String value) {
        if (value == null || value.isEmpty())
            return;

        boolean any = false;
        for (String entry : value.split(";")) {
            final String[] fields = entry.split(",");
            if (fields.length < 4)
                continue;

            try {
                final int index = Integer.parseInt(fields[0]);
                if (index < 0 || index >= NUM_CONTROLS)
                    continue;
                mNormX[index] = Float.parseFloat(fields[1]);
                mNormY[index] = Float.parseFloat(fields[2]);
                mItemScale[index] = Math.max(MIN_ITEM_SCALE, Math.min(MAX_ITEM_SCALE, Float.parseFloat(fields[3])));
                any = true;
            } catch (NumberFormatException ignored) {
            }
        }

        if (any) {
            mHasCustomLayout = true;
            layoutControls(getWidth(), getHeight());
            invalidate();
        }
    }

    private void selectControl(int button) {
        if (mSelectedButton == button)
            return;

        mSelectedButton = button;
        if (mEditListener != null)
            mEditListener.onControlSelected(button);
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
        final float cell = dp(58) * scale;
        final float radius = dp(30) * scale;
        final float gap = dp(18) * scale;
        final float pillWidth = dp(92) * scale;
        final float pillHeight = dp(40) * scale;
        final float pillGap = dp(16) * scale;

        final float[] centerX = new float[NUM_CONTROLS];
        final float[] centerY = new float[NUM_CONTROLS];
        final float[] halfWidth = new float[NUM_CONTROLS];
        final float[] halfHeight = new float[NUM_CONTROLS];

        // D-pad in the bottom-left corner: a 3x3 grid with only the arms active.
        final float dpadLeft = margin;
        final float dpadTop = height - margin - cell * 3.0f;
        centerX[VirtualPad.UP] = dpadLeft + cell * 1.5f;
        centerY[VirtualPad.UP] = dpadTop + cell * 0.5f;
        centerX[VirtualPad.DOWN] = dpadLeft + cell * 1.5f;
        centerY[VirtualPad.DOWN] = dpadTop + cell * 2.5f;
        centerX[VirtualPad.LEFT] = dpadLeft + cell * 0.5f;
        centerY[VirtualPad.LEFT] = dpadTop + cell * 1.5f;
        centerX[VirtualPad.RIGHT] = dpadLeft + cell * 2.5f;
        centerY[VirtualPad.RIGHT] = dpadTop + cell * 1.5f;
        for (int i = 0; i < 4; i++) {
            halfWidth[i] = cell * 0.5f;
            halfHeight[i] = cell * 0.5f;
        }

        // Action buttons in the bottom-right corner, two rows of three.
        final float right = width - margin;
        final float bottom = height - margin;
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 3; col++) {
                final int button = VirtualPad.BUTTON_1 + row * 3 + col;
                centerX[button] = right - radius - (2 - col) * (radius * 2.0f + gap);
                centerY[button] = bottom - radius - row * (radius * 2.0f + gap);
                halfWidth[button] = radius;
                halfHeight[button] = radius;
            }
        }

        // Start and Coin pills along the top edge.
        final float pillLeft = (width - pillWidth * 2.0f - pillGap) / 2.0f;
        centerX[VirtualPad.START] = pillLeft + pillWidth * 0.5f;
        centerY[VirtualPad.START] = margin + pillHeight * 0.5f;
        centerX[VirtualPad.COIN] = pillLeft + pillWidth * 1.5f + pillGap;
        centerY[VirtualPad.COIN] = centerY[VirtualPad.START];
        halfWidth[VirtualPad.START] = halfWidth[VirtualPad.COIN] = pillWidth * 0.5f;
        halfHeight[VirtualPad.START] = halfHeight[VirtualPad.COIN] = pillHeight * 0.5f;

        for (int i = 0; i < NUM_CONTROLS; i++) {
            if (!mHasCustomLayout) {
                mNormX[i] = centerX[i] / width;
                mNormY[i] = centerY[i] / height;
                mItemScale[i] = 1.0f;
            }

            final Control control = mControls[i];
            control.circle = (i >= VirtualPad.BUTTON_1 && i <= VirtualPad.BUTTON_6);

            final float itemScale = mItemScale[i];
            final float cx = mNormX[i] * width;
            final float cy = mNormY[i] * height;
            final float halfW = halfWidth[i] * itemScale;
            final float halfH = halfHeight[i] * itemScale;
            control.bounds.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
            control.cornerRadius =
                control.circle ? 0.0f : Math.min(control.bounds.height() / 2.0f, dp(10) * scale * itemScale);
            control.textSize =
                ((i >= VirtualPad.START) ? dp(14) : dp(18)) * scale * Math.max(itemScale, 0.5f);
        }
    }

    private int withControlAlpha(int color) {
        return (color & 0x00FFFFFF) | (Math.round(Color.alpha(color) * mControlAlpha) << 24);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        for (Control control : mControls) {
            final boolean selected = mEditMode && control.button == mSelectedButton;
            final int fillColor = selected ? 0x66FFC94A : (control.pressed ? PRESSED_FILL_COLOR : IDLE_FILL_COLOR);
            final int strokeColor =
                selected ? 0xFFFFC94A :
                           (mEditMode ? 0xCCFFFFFF : (control.pressed ? PRESSED_STROKE_COLOR : IDLE_STROKE_COLOR));

            mFillPaint.setColor(withControlAlpha(fillColor));
            mStrokePaint.setColor(withControlAlpha(strokeColor));
            mStrokePaint.setStrokeWidth(dp(selected ? 3 : 2));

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
        if (mEditMode)
            return handleEditTouch(event);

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

    private boolean handleEditTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            {
                final int index = event.getActionIndex();
                final int hit = hitTest(event.getX(index), event.getY(index));
                if (hit < 0)
                    return event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN ||
                           !mEditPointerButtons.isEmpty();

                selectControl(hit);
                mEditPointerButtons.put(event.getPointerId(index), hit);
                mEditPointerOffsets.put(event.getPointerId(index),
                                        new float[]{event.getX(index) - mControls[hit].bounds.centerX(),
                                                    event.getY(index) - mControls[hit].bounds.centerY()});
                return true;
            }

            case MotionEvent.ACTION_MOVE:
            {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    final int pointerId = event.getPointerId(i);
                    final Integer button = mEditPointerButtons.get(pointerId);
                    if (button == null)
                        continue;

                    final float[] offset = mEditPointerOffsets.get(pointerId);
                    mNormX[button] = clamp((event.getX(i) - offset[0]) / getWidth(), 0.02f, 0.98f);
                    mNormY[button] = clamp((event.getY(i) - offset[1]) / getHeight(), 0.02f, 0.98f);
                }
                layoutControls(getWidth(), getHeight());
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            {
                final int pointerId = event.getPointerId(event.getActionIndex());
                mEditPointerButtons.remove(pointerId);
                mEditPointerOffsets.remove(pointerId);
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                mEditPointerButtons.clear();
                mEditPointerOffsets.clear();
                return true;

            default:
                return true;
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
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
