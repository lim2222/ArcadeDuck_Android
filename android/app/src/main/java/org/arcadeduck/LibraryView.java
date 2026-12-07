// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The game library screen: a grid of cover cards plus the add-ROM and settings actions. */
@SuppressLint("ViewConstructor")
public final class LibraryView extends FrameLayout {
    public interface Listener {
        void onGameSelected(GameInfo game);

        void onAddRom();

        void onRefresh();

        void onOpenSettings();

        void onExitApp();
    }

    private final Listener mListener;
    private final LinearLayout mGrid;
    private final List<GameInfo> mGames = new ArrayList<>();
    private int mColumns;

    public LibraryView(Context context, Listener listener) {
        super(context);
        mListener = listener;
        setBackgroundColor(Ui.BACKGROUND);

        final LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        addView(root, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // Top bar.
        final LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        final int barPadding = Ui.dp(context, 20);
        bar.setPadding(barPadding, Ui.dp(context, 18), barPadding, Ui.dp(context, 8));

        final LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(LinearLayout.VERTICAL);
        final TextView appName = Ui.text(context, "ArcadeDuck", 26.0f, Ui.TEXT, true);
        appName.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titles.addView(appName);
        final TextView subtitle = Ui.text(context, getResources().getString(R.string.library_subtitle), 11.0f,
                                          Ui.PRIMARY, true);
        subtitle.setLetterSpacing(0.18f);
        titles.addView(subtitle);
        bar.addView(titles, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        final TextView refresh = Ui.text(context, getResources().getString(R.string.refresh), 13.0f, Ui.TEXT, true);
        refresh.setPadding(Ui.dp(context, 16), Ui.dp(context, 8), Ui.dp(context, 16), Ui.dp(context, 8));
        refresh.setBackground(Ui.ripple(Ui.RIPPLE,
                                       Ui.roundedStroke(context, Ui.SURFACE_RAISED, Ui.DIVIDER, 20.0f, 1.0f)));
        refresh.setClickable(true);
        refresh.setFocusable(true);
        refresh.setOnClickListener(v -> mListener.onRefresh());
        final LinearLayout.LayoutParams refreshParams =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        refreshParams.rightMargin = Ui.dp(context, 8);
        bar.addView(refresh, refreshParams);

        final TextView settings = Ui.text(context, getResources().getString(R.string.settings), 13.0f, Ui.PRIMARY,
                                         true);
        settings.setPadding(Ui.dp(context, 16), Ui.dp(context, 8), Ui.dp(context, 16), Ui.dp(context, 8));
        settings.setBackground(Ui.ripple(Ui.RIPPLE,
                                        Ui.roundedStroke(context, Ui.SURFACE_RAISED, Ui.DIVIDER, 20.0f, 1.0f)));
        settings.setClickable(true);
        settings.setFocusable(true);
        settings.setOnClickListener(v -> mListener.onOpenSettings());
        bar.addView(settings);

        final TextView exit = Ui.text(context, getResources().getString(R.string.exit), 13.0f, Ui.TEXT, true);
        exit.setPadding(Ui.dp(context, 16), Ui.dp(context, 8), Ui.dp(context, 16), Ui.dp(context, 8));
        exit.setBackground(Ui.ripple(Ui.RIPPLE,
                                     Ui.roundedStroke(context, Ui.SURFACE_RAISED, Ui.DIVIDER, 20.0f, 1.0f)));
        exit.setClickable(true);
        exit.setFocusable(true);
        exit.setOnClickListener(v -> mListener.onExitApp());
        final LinearLayout.LayoutParams exitParams =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        exitParams.leftMargin = Ui.dp(context, 8);
        bar.addView(exit, exitParams);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                        LinearLayout.LayoutParams.WRAP_CONTENT));

        // Scrollable grid.
        final ScrollView scroll = new ScrollView(context);
        scroll.setClipToPadding(false);
        final LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(Ui.dp(context, 8), Ui.dp(context, 8), Ui.dp(context, 8), Ui.dp(context, 96));
        mGrid = content;
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        // Floating add button.
        final TextView add = Ui.text(context, "+", 26.0f, Ui.ON_PRIMARY, true);
        add.setGravity(Gravity.CENTER);
        add.setBackground(Ui.ripple(0x44000000, Ui.rounded(context, Ui.PRIMARY, 28.0f)));
        add.setElevation(Ui.dp(context, 8));
        add.setClickable(true);
        add.setFocusable(true);
        add.setOnClickListener(v -> mListener.onAddRom());
        final FrameLayout.LayoutParams addParams =
            new FrameLayout.LayoutParams(Ui.dp(context, 56), Ui.dp(context, 56));
        addParams.gravity = Gravity.BOTTOM | Gravity.END;
        addParams.setMargins(0, 0, Ui.dp(context, 24), Ui.dp(context, 24));
        addView(add, addParams);

        mColumns = computeColumns(getResources().getConfiguration().screenWidthDp);
    }

    public void setGames(List<GameInfo> games) {
        mGames.clear();
        mGames.addAll(games);
        Collections.sort(mGames, (a, b) -> a.sortKey().compareTo(b.sortKey()));
        rebuildGrid();
    }

    public int getGameCount() {
        return mGames.size();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);

        final int widthDp = Math.round(width / getResources().getDisplayMetrics().density);
        final int columns = computeColumns(widthDp);
        if (columns != mColumns) {
            mColumns = columns;
            rebuildGrid();
        }
    }

    private static int computeColumns(int widthDp) {
        return Math.max(3, Math.min(6, widthDp / 150));
    }

    private void rebuildGrid() {
        mGrid.removeAllViews();

        if (mGames.isEmpty()) {
            mGrid.addView(buildEmptyState());
            return;
        }

        final int columns = Math.max(1, mColumns);
        for (int i = 0; i < mGames.size(); i += columns) {
            final LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int column = 0; column < columns; column++) {
                final int index = i + column;
                final LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
                final int margin = Ui.dp(getContext(), 6);
                params.setMargins(margin, margin, margin, margin);
                if (index < mGames.size())
                    row.addView(buildCard(mGames.get(index)), params);
                else
                    row.addView(new View(getContext()), params);
            }
            mGrid.addView(row);
        }
    }

    private View buildEmptyState() {
        final LinearLayout empty = new LinearLayout(getContext());
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(0, Ui.dp(getContext(), 120), 0, 0);

        final ImageView icon = new ImageView(getContext());
        icon.setImageResource(R.drawable.ic_launcher);
        final LinearLayout.LayoutParams iconParams =
            new LinearLayout.LayoutParams(Ui.dp(getContext(), 96), Ui.dp(getContext(), 96));
        empty.addView(icon, iconParams);

        final TextView title = Ui.text(getContext(), getResources().getString(R.string.no_games), 20.0f, Ui.TEXT, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, Ui.dp(getContext(), 16), 0, 0);
        empty.addView(title);

        final TextView hint =
            Ui.text(getContext(), getResources().getString(R.string.no_games_hint), 14.0f, Ui.TEXT_SECONDARY, false);
        hint.setGravity(Gravity.CENTER);
        empty.addView(hint);

        return empty;
    }

    private View buildCard(GameInfo game) {
        final Context context = getContext();
        final LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.ripple(Ui.RIPPLE, Ui.rounded(context, Ui.SURFACE, 16.0f)));
        card.setElevation(Ui.dp(context, 2));
        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(v -> mListener.onGameSelected(game));

        final GameCoverView cover = new GameCoverView(context);
        cover.setGame(game);
        card.addView(cover, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                         LinearLayout.LayoutParams.WRAP_CONTENT));

        final TextView title = Ui.text(context, game.title, 14.0f, Ui.TEXT, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(Ui.dp(context, 12), Ui.dp(context, 10), Ui.dp(context, 12), 0);
        card.addView(title);

        final TextView metadata =
            Ui.text(context, game.metadataLine(), 12.0f,
                    game.isWorking() ? Ui.TEXT_SECONDARY : Ui.WARNING, false);
        metadata.setMaxLines(1);
        metadata.setEllipsize(TextUtils.TruncateAt.END);
        metadata.setPadding(Ui.dp(context, 12), Ui.dp(context, 2), Ui.dp(context, 12), Ui.dp(context, 12));
        card.addView(metadata);

        return card;
    }
}
