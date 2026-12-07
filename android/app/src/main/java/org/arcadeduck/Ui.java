// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.widget.TextView;

/** Shared colors and small view helpers for the Android frontend. */
public final class Ui {
    public static final int BACKGROUND = 0xFF0E1014;
    public static final int SURFACE = 0xFF171A21;
    public static final int SURFACE_RAISED = 0xFF1F2430;
    public static final int PRIMARY = 0xFFFFC94A;
    public static final int ON_PRIMARY = 0xFF1A1405;
    public static final int TEXT = 0xFFF2F4F8;
    public static final int TEXT_SECONDARY = 0xFF9AA3B2;
    public static final int SUCCESS = 0xFF66D19E;
    public static final int WARNING = 0xFFFFB020;
    public static final int ERROR = 0xFFFF6B6B;
    public static final int DIVIDER = 0x1FFFFFFF;
    public static final int RIPPLE = 0x33FFFFFF;

    private Ui() {}

    public static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                                                   context.getResources().getDisplayMetrics()));
    }

    public static GradientDrawable rounded(Context context, int color, float radiusDp) {
        final GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radiusDp));
        return drawable;
    }

    public static GradientDrawable roundedStroke(Context context, int color, int strokeColor, float radiusDp,
                                                 float strokeDp) {
        final GradientDrawable drawable = rounded(context, color, radiusDp);
        drawable.setStroke(dp(context, strokeDp), strokeColor);
        return drawable;
    }

    public static RippleDrawable ripple(int maskColor, Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf(maskColor), content, null);
    }

    public static TextView text(Context context, CharSequence text, float sizeSp, int color, boolean bold) {
        final TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        if (bold)
            view.setTypeface(view.getTypeface(), Typeface.BOLD);
        return view;
    }

    /** A small uppercase label used for section headers. */
    public static TextView sectionLabel(Context context, CharSequence text) {
        final TextView view = text(context, text, 12.0f, PRIMARY, true);
        view.setLetterSpacing(0.12f);
        view.setAllCaps(true);
        return view;
    }
}
