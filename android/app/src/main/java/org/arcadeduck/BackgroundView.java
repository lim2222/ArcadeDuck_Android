// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.View;

/**
 * Bezel background shown over the game surface and under the touch controls.
 *
 * <p>Only the area around the fitted game rectangle is drawn; the centre is left
 * unpainted so the game surface below always shows through, whatever the artwork's alpha.
 */
public final class BackgroundView extends View {
    private Bitmap mBitmap;
    private float mGameAspect;
    private boolean mCentered = true;
    private final RectF mCustomRect = new RectF();
    private boolean mHasCustomRect;
    private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect mFullRect = new Rect();
    private final RectF mGameRect = new RectF();

    public BackgroundView(Context context) {
        super(context);
    }

    public void setBackgroundBitmap(Bitmap bitmap) {
        mBitmap = bitmap;
        invalidate();
    }

    /** Whether the game image is centred (landscape) or anchored top-left (portrait). */
    public void setGameCentered(boolean centered) {
        if (mCentered == centered)
            return;
        mCentered = centered;
        invalidate();
    }

    /** Custom game rectangle in view pixels (from Edit Screen), or null for the fitted one. */
    public void setGameRect(RectF rect) {
        if (rect == null) {
            mHasCustomRect = false;
        } else {
            mHasCustomRect = true;
            mCustomRect.set(rect);
        }
        invalidate();
    }

    /** Aspect ratio of the game image, or 0 when it fills the window (nothing is cut out). */
    public void setGameAspectRatio(float aspectRatio) {
        if (mGameAspect == aspectRatio)
            return;
        mGameAspect = aspectRatio;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mBitmap == null || getWidth() == 0 || getHeight() == 0)
            return;

        mFullRect.set(0, 0, getWidth(), getHeight());
        if (!computeGameRect(mGameRect)) {
            canvas.drawBitmap(mBitmap, null, mFullRect, mBitmapPaint);
            return;
        }

        // Paint only the four strips outside the game rectangle.
        drawStrip(canvas, 0.0f, 0.0f, getWidth(), mGameRect.top);
        drawStrip(canvas, 0.0f, mGameRect.bottom, getWidth(), getHeight());
        drawStrip(canvas, 0.0f, mGameRect.top, mGameRect.left, mGameRect.bottom);
        drawStrip(canvas, mGameRect.right, mGameRect.top, getWidth(), mGameRect.bottom);
    }

    private void drawStrip(Canvas canvas, float left, float top, float right, float bottom) {
        if (right <= left || bottom <= top)
            return;
        final int save = canvas.save();
        canvas.clipRect(left, top, right, bottom);
        canvas.drawBitmap(mBitmap, null, mFullRect, mBitmapPaint);
        canvas.restoreToCount(save);
    }

    /**
     * The rectangle with the game aspect ratio, centred in landscape and anchored to the
     * top-left in portrait, matching the native display alignment; false when it fills
     * the view.
     */
    private boolean computeGameRect(RectF out) {
        final float width = getWidth();
        final float height = getHeight();
        if (mHasCustomRect) {
            out.set(Math.max(0.0f, mCustomRect.left), Math.max(0.0f, mCustomRect.top),
                    Math.min(width, mCustomRect.right), Math.min(height, mCustomRect.bottom));
            return out.width() > 0.0f && out.height() > 0.0f &&
                   (out.left > 0.0f || out.top > 0.0f || out.right < width || out.bottom < height);
        }
        if (mGameAspect <= 0.0f)
            return false;
        final float viewAspect = width / height;
        final float gameWidth = (viewAspect > mGameAspect) ? height * mGameAspect : width;
        final float gameHeight = (viewAspect > mGameAspect) ? height : width / mGameAspect;
        if (gameWidth >= width - 1.0f && gameHeight >= height - 1.0f)
            return false;
        if (mCentered) {
            out.set((width - gameWidth) * 0.5f, (height - gameHeight) * 0.5f,
                    (width + gameWidth) * 0.5f, (height + gameHeight) * 0.5f);
        } else {
            out.set(0.0f, 0.0f, gameWidth, gameHeight);
        }
        return true;
    }
}
