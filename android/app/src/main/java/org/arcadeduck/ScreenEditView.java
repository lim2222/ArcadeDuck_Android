// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

/**
 * Overlay used by Edit Screen: draws the game rectangle being edited and its four corner
 * handles. In move mode a drag anywhere moves the rectangle; in size mode dragging a
 * corner stretches the two edges meeting at that corner.
 */
public final class ScreenEditView extends View {
    public interface RectListener {
        void onRectChanged();
    }

    public static final int MODE_MOVE = 0;
    public static final int MODE_SIZE = 1;

    private static final int CORNER_TOP_LEFT = 0;
    private static final int CORNER_TOP_RIGHT = 1;
    private static final int CORNER_BOTTOM_RIGHT = 2;
    private static final int CORNER_BOTTOM_LEFT = 3;

    private final RectF mRect = new RectF();
    private final RectF mStartRect = new RectF();
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHandlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mMode = MODE_MOVE;
    private RectListener mListener;

    private float mDownX;
    private float mDownY;
    private int mDragCorner = -1;

    public ScreenEditView(Context context) {
        super(context);
        mBorderPaint.setStyle(Paint.Style.STROKE);
        mBorderPaint.setColor(0xFFFFC94A);
        mBorderPaint.setStrokeWidth(dp(2.0f));
        mHandlePaint.setColor(0xFFFFC94A);
        setWillNotDraw(false);
    }

    public void setRectListener(RectListener listener) {
        mListener = listener;
    }

    public void setRect(RectF rect) {
        mRect.set(rect);
        invalidate();
    }

    public RectF getRect() {
        return new RectF(mRect);
    }

    public void setMode(int mode) {
        mMode = mode;
        mDragCorner = -1;
        invalidate();
    }

    public int getMode() {
        return mMode;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mRect.isEmpty())
            return;

        canvas.drawRect(mRect, mBorderPaint);
        final float handle = dp(mMode == MODE_SIZE ? 26.0f : 18.0f);
        final float half = handle * 0.5f;
        for (int corner = 0; corner < 4; corner++) {
            final float cx = cornerX(corner);
            final float cy = cornerY(corner);
            canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, dp(4.0f), dp(4.0f),
                                 mHandlePaint);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                mDownX = event.getX();
                mDownY = event.getY();
                mStartRect.set(mRect);
                mDragCorner = (mMode == MODE_SIZE) ? hitCorner(event.getX(), event.getY()) : -1;
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (mMode == MODE_MOVE) {
                    final float dx = event.getX() - mDownX;
                    final float dy = event.getY() - mDownY;
                    final float width = mStartRect.width();
                    final float height = mStartRect.height();
                    final float left = clamp(mStartRect.left + dx, 0.0f, Math.max(0.0f, getWidth() - width));
                    final float top = clamp(mStartRect.top + dy, 0.0f, Math.max(0.0f, getHeight() - height));
                    mRect.set(left, top, left + width, top + height);
                } else if (mDragCorner >= 0) {
                    resizeCorner(mDragCorner, event.getX(), event.getY());
                } else {
                    return true;
                }
                invalidate();
                if (mListener != null)
                    mListener.onRectChanged();
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mDragCorner = -1;
                return true;

            default:
                return true;
        }
    }

    private void resizeCorner(int corner, float x, float y) {
        final float minWidth = getWidth() * 0.15f;
        final float minHeight = getHeight() * 0.15f;
        switch (corner) {
            case CORNER_TOP_LEFT:
                mRect.left = clamp(x, 0.0f, mStartRect.right - minWidth);
                mRect.top = clamp(y, 0.0f, mStartRect.bottom - minHeight);
                break;
            case CORNER_TOP_RIGHT:
                mRect.right = clamp(x, mStartRect.left + minWidth, getWidth());
                mRect.top = clamp(y, 0.0f, mStartRect.bottom - minHeight);
                break;
            case CORNER_BOTTOM_RIGHT:
                mRect.right = clamp(x, mStartRect.left + minWidth, getWidth());
                mRect.bottom = clamp(y, mStartRect.top + minHeight, getHeight());
                break;
            case CORNER_BOTTOM_LEFT:
                mRect.left = clamp(x, 0.0f, mStartRect.right - minWidth);
                mRect.bottom = clamp(y, mStartRect.top + minHeight, getHeight());
                break;
            default:
                break;
        }
    }

    private int hitCorner(float x, float y) {
        final float hitRadius = dp(40.0f);
        int best = -1;
        float bestDistance = Float.MAX_VALUE;
        for (int corner = 0; corner < 4; corner++) {
            final float dx = x - cornerX(corner);
            final float dy = y - cornerY(corner);
            final float distance = dx * dx + dy * dy;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = corner;
            }
        }
        return (bestDistance <= hitRadius * hitRadius) ? best : -1;
    }

    private float cornerX(int corner) {
        return (corner == CORNER_TOP_LEFT || corner == CORNER_BOTTOM_LEFT) ? mRect.left : mRect.right;
    }

    private float cornerY(int corner) {
        return (corner == CORNER_TOP_LEFT || corner == CORNER_TOP_RIGHT) ? mRect.top : mRect.bottom;
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                                         getResources().getDisplayMetrics());
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
