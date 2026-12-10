// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.View;

import java.io.File;
import java.util.Locale;

/**
 * Cover art for a game card. If the user placed {@code covers/<game id>.png} (or jpg/webp) in
 * the app data directory it is drawn center-cropped; otherwise a gradient cover with the title
 * is generated from the game id, so every game has a distinct, stable look.
 */
public final class GameCoverView extends View {
    private static final int[][] PALETTE = {
        {0xFF2A1B3D, 0xFF5B3A8E},
        {0xFF102A33, 0xFF1F6E75},
        {0xFF331A1A, 0xFF8E3A2E},
        {0xFF122A1E, 0xFF2E7D52},
        {0xFF2E2410, 0xFF8E6A1F},
        {0xFF141B33, 0xFF33418E},
        {0xFF2B1030, 0xFF7A2E86},
        {0xFF102733, 0xFF2E6E8E},
    };

    private static final String[] COVER_EXTENSIONS = {"png", "jpg", "jpeg", "webp"};

    private static final LruCache<String, Bitmap> COVER_CACHE = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStripePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mWatermarkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint mSystemPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path mClipPath = new Path();
    private final RectF mBounds = new RectF();
    private final Matrix mMatrix = new Matrix();

    private GameInfo mGame;
    private Bitmap mCover;

    public GameCoverView(Context context) {
        super(context);
        mBorderPaint.setStyle(Paint.Style.STROKE);
        mBorderPaint.setColor(0x24FFFFFF);
        mBorderPaint.setStrokeWidth(Ui.dp(context, 1));
        mSystemPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        mSystemPaint.setLetterSpacing(0.08f);
        mTitlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
    }

    public void setGame(GameInfo game) {
        mGame = game;
        loadCover();
        invalidate();
    }

    /** Drops the cached bitmap after the cover file changed. */
    public static void invalidateCover(String gameId) {
        COVER_CACHE.remove(gameId);
    }

    /** Filesystem-safe cover name. PS1 ids contain the whole disc path, including slashes. */
    public static String getCoverKey(GameInfo game) {
        String key = game.id.replaceAll("[^A-Za-z0-9._-]", "_");
        if (key.length() > 160)
            key = key.substring(0, 140) + "_" + Integer.toHexString(game.id.hashCode());
        return key;
    }

    /** The covers directory in the configured application folder. */
    public static File getCoverDirectory(Context context) {
        final String appFolder = Prefs.getApplicationFolder(context);
        final File root = (appFolder != null && !appFolder.isEmpty()) ? new File(appFolder) :
                                                                       context.getFilesDir();
        return new File(root, "covers");
    }

    private void loadCover() {
        mCover = null;
        if (mGame == null)
            return;

        mCover = COVER_CACHE.get(mGame.id);
        if (mCover != null)
            return;

        // Try the sanitized name first, then the raw id for covers made by older builds.
        final String cover_key = getCoverKey(mGame);
        final String[] names = cover_key.equals(mGame.id) ? new String[]{cover_key} :
                                                           new String[]{cover_key, mGame.id};
        // Covers used to live in the internal files directory; keep reading those as a fallback.
        final File[] directories = {getCoverDirectory(getContext()), new File(getContext().getFilesDir(), "covers")};
        for (File directory : directories) {
            for (String name : names) {
                for (String extension : COVER_EXTENSIONS) {
                    final File file = new File(directory, name + "." + extension);
                    if (!file.isFile())
                        continue;

                    final Bitmap bitmap = decodeCover(file);
                    if (bitmap != null) {
                        COVER_CACHE.put(mGame.id, bitmap);
                        mCover = bitmap;
                    }
                    return;
                }
            }
        }
    }

    private static Bitmap decodeCover(File file) {
        final BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0)
            return null;

        // Covers are drawn into small cards; downsample large photos instead of caching them full size.
        int sampleSize = 1;
        while ((options.outWidth / sampleSize) > 1024 || (options.outHeight / sampleSize) > 1024)
            sampleSize *= 2;

        options.inJustDecodeBounds = false;
        options.inSampleSize = sampleSize;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int width = MeasureSpec.getSize(widthMeasureSpec);
        setMeasuredDimension(width, Math.round(width * 4.0f / 3.0f));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mGame == null)
            return;

        final float radius = Ui.dp(getContext(), 14);
        mBounds.set(0, 0, getWidth(), getHeight());
        mClipPath.reset();
        mClipPath.addRoundRect(mBounds, radius, radius, Path.Direction.CW);

        canvas.save();
        canvas.clipPath(mClipPath);

        if (mCover != null)
            drawCoverImage(canvas);
        else
            drawGeneratedCover(canvas);

        drawBottomScrim(canvas);
        drawSystemLabel(canvas);
        canvas.restore();

        canvas.drawRoundRect(mBounds, radius, radius, mBorderPaint);
    }

    private void drawCoverImage(Canvas canvas) {
        final float scale = Math.max(getWidth() / (float) mCover.getWidth(),
                                    getHeight() / (float) mCover.getHeight());
        mMatrix.reset();
        mMatrix.setScale(scale, scale);
        mMatrix.postTranslate((getWidth() - mCover.getWidth() * scale) / 2.0f,
                              (getHeight() - mCover.getHeight() * scale) / 2.0f);
        canvas.drawBitmap(mCover, mMatrix, mFillPaint);
    }

    private void drawGeneratedCover(Canvas canvas) {
        final int[] colors = PALETTE[Math.floorMod(mGame.id.hashCode(), PALETTE.length)];
        mFillPaint.setShader(new LinearGradient(0, 0, getWidth(), getHeight(), colors[0], colors[1],
                                               Shader.TileMode.CLAMP));
        canvas.drawRect(mBounds, mFillPaint);
        mFillPaint.setShader(null);

        // Diagonal texture.
        mStripePaint.setColor(0x0FFFFFFF);
        mStripePaint.setStrokeWidth(Ui.dp(getContext(), 1.5f));
        final float spacing = Ui.dp(getContext(), 26);
        for (float x = -getHeight(); x < getWidth() + getHeight(); x += spacing)
            canvas.drawLine(x, 0, x + getHeight(), getHeight(), mStripePaint);

        // Oversized initial as a watermark.
        final String watermark =
            mGame.title.isEmpty() ? "?" : mGame.title.substring(0, 1).toUpperCase(Locale.ROOT);
        mWatermarkPaint.setTextSize(getWidth() * 0.95f);
        mWatermarkPaint.setTypeface(Typeface.DEFAULT_BOLD);
        mWatermarkPaint.setColor(0x1CFFFFFF);
        mWatermarkPaint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(watermark, getWidth(), getHeight() - Ui.dp(getContext(), 16), mWatermarkPaint);

        // Title.
        final int horizontalPadding = Ui.dp(getContext(), 14);
        mTitlePaint.setColor(Ui.TEXT);
        mTitlePaint.setTextSize(getWidth() * 0.10f);
        final int textWidth = getWidth() - horizontalPadding * 2;
        final StaticLayout layout =
            StaticLayout.Builder.obtain(mGame.title, 0, mGame.title.length(), mTitlePaint, textWidth)
                .setMaxLines(3)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(0, 1.05f)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .build();

        final float titleTop = (getHeight() - layout.getHeight()) / 2.0f - Ui.dp(getContext(), 8);
        mFillPaint.setColor(Ui.PRIMARY);
        canvas.drawRoundRect(horizontalPadding, titleTop - Ui.dp(getContext(), 12),
                             horizontalPadding + Ui.dp(getContext(), 26),
                             titleTop - Ui.dp(getContext(), 9), 2, 2, mFillPaint);
        canvas.save();
        canvas.translate(horizontalPadding, titleTop);
        layout.draw(canvas);
        canvas.restore();
    }

    private void drawBottomScrim(Canvas canvas) {
        mScrimPaint.setShader(new LinearGradient(0, getHeight() * 0.6f, 0, getHeight(), 0x00000000,
                                                 0xCC000000, Shader.TileMode.CLAMP));
        canvas.drawRect(0, getHeight() * 0.6f, getWidth(), getHeight(), mScrimPaint);
        mScrimPaint.setShader(null);
    }

    private void drawSystemLabel(Canvas canvas) {
        mSystemPaint.setColor(Ui.PRIMARY);
        mSystemPaint.setTextSize(Ui.dp(getContext(), 11));
        canvas.drawText(mGame.system.toUpperCase(Locale.ROOT), Ui.dp(getContext(), 14),
                        getHeight() - Ui.dp(getContext(), 12), mSystemPaint);
    }
}
