// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** The game library screen: a grid of cover cards plus the add-ROM and settings actions. */
@SuppressLint("ViewConstructor")
public final class LibraryView extends FrameLayout {
    public interface Listener {
        void onGameSelected(GameInfo game);

        void onCustomCover(GameInfo game);

        void onRemoveCover(GameInfo game);

        void onGameSettings(GameInfo game);

        void onNetplayHost(GameInfo game);

        void onNetplayJoin(GameInfo game);

        void onNetplayAutoJoin(GameInfo game);

        void onAddRom();

        void onRefresh();

        void onOpenSettings();

        void onOpenRemotePlay();

        void onExitApp();
    }

    private final Listener mListener;
    private final LinearLayout mGrid;
    private final List<GameInfo> mGames = new ArrayList<>();
    private final List<GameInfo> mAllGames = new ArrayList<>();
    private final TextView[] mFilterButtons = new TextView[3];
    private ScrollView mScroll;
    private EditText mSearch;
    private String mSearchQuery = "";
    private int mFilter = FILTER_ALL;
    private int mColumns;

    private static final int FILTER_ALL = 0;
    private static final int FILTER_ARCADE = 1;
    private static final int FILTER_PS1 = 2;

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

        // Arcade / PS1 / All filter.
        final LinearLayout filterRow = new LinearLayout(context);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(barPadding, 0, barPadding, Ui.dp(context, 8));
        final int[] filterLabels = {R.string.filter_all, R.string.filter_arcade, R.string.filter_ps1};
        for (int i = 0; i < filterLabels.length; i++) {
            final int filter = i;
            final TextView chip = Ui.text(context, getResources().getString(filterLabels[i]), 13.0f, Ui.TEXT, true);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(Ui.dp(context, 16), Ui.dp(context, 6), Ui.dp(context, 16), Ui.dp(context, 6));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> setFilter(filter));
            final LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                              LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0)
                params.leftMargin = Ui.dp(context, 8);
            filterRow.addView(chip, params);
            mFilterButtons[i] = chip;
        }

        final TextView remotePlay =
            Ui.text(context, getResources().getString(R.string.remote_play), 13.0f, Ui.PRIMARY, true);
        remotePlay.setGravity(Gravity.CENTER);
        remotePlay.setPadding(Ui.dp(context, 16), Ui.dp(context, 6), Ui.dp(context, 16), Ui.dp(context, 6));
        remotePlay.setBackground(Ui.ripple(Ui.RIPPLE,
                                          Ui.roundedStroke(context, Ui.SURFACE_RAISED, Ui.DIVIDER, 20.0f, 1.0f)));
        remotePlay.setClickable(true);
        remotePlay.setFocusable(true);
        remotePlay.setOnClickListener(v -> mListener.onOpenRemotePlay());
        final LinearLayout.LayoutParams remotePlayParams =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        remotePlayParams.leftMargin = Ui.dp(context, 8);
        filterRow.addView(remotePlay, remotePlayParams);

        root.addView(filterRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                             LinearLayout.LayoutParams.WRAP_CONTENT));
        updateFilterButtons();

        // Search row: filters as you type, and clearing it restores the full list.
        final LinearLayout searchRow = new LinearLayout(context);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setPadding(barPadding, 0, barPadding, Ui.dp(context, 10));

        mSearch = new EditText(context);
        mSearch.setSingleLine(true);
        mSearch.setHint(R.string.search_games);
        mSearch.setHintTextColor(Ui.TEXT_SECONDARY);
        mSearch.setTextColor(Ui.TEXT);
        mSearch.setTextSize(15.0f);
        mSearch.setPadding(Ui.dp(context, 16), Ui.dp(context, 8), Ui.dp(context, 16), Ui.dp(context, 8));
        mSearch.setBackground(Ui.rounded(context, Ui.SURFACE_RAISED, 20.0f));
        mSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                mSearchQuery = s.toString();
                applyFilter();
                if (mScroll != null)
                    mScroll.scrollTo(0, 0);
            }
        });
        searchRow.addView(mSearch, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        final TextView clearSearch = Ui.text(context, "\u2715", 18.0f, Ui.TEXT_SECONDARY, true);
        clearSearch.setPadding(Ui.dp(context, 14), Ui.dp(context, 8), Ui.dp(context, 8), Ui.dp(context, 8));
        clearSearch.setClickable(true);
        clearSearch.setFocusable(true);
        clearSearch.setOnClickListener(v -> mSearch.setText(""));
        searchRow.addView(clearSearch);

        root.addView(searchRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                             LinearLayout.LayoutParams.WRAP_CONTENT));

        // Scrollable grid.
        final ScrollView scroll = new ScrollView(context);
        mScroll = scroll;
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
        mAllGames.clear();
        mAllGames.addAll(games);
        applyFilter();
    }

    private void setFilter(int filter) {
        mFilter = filter;
        updateFilterButtons();
        applyFilter();
    }

    private void applyFilter() {
        mGames.clear();
        final String query = mSearchQuery.trim().toLowerCase(Locale.ROOT);
        final List<GameInfo> prefixMatches = new ArrayList<>();
        final List<GameInfo> containsMatches = new ArrayList<>();

        for (GameInfo game : mAllGames) {
            if (mFilter == FILTER_ARCADE && game.isPS1())
                continue;
            if (mFilter == FILTER_PS1 && !game.isPS1())
                continue;

            if (query.isEmpty()) {
                mGames.add(game);
                continue;
            }

            final String title = game.title.toLowerCase(Locale.ROOT);
            if (title.startsWith(query))
                prefixMatches.add(game);
            else if (title.contains(query))
                containsMatches.add(game);
        }

        if (!query.isEmpty()) {
            // Typing "t" should land on the T games first; fall back to substring matches
            // when nothing starts with the query.
            mGames.addAll(!prefixMatches.isEmpty() ? prefixMatches : containsMatches);
        }

        Collections.sort(mGames, (a, b) -> a.sortKey().compareTo(b.sortKey()));
        rebuildGrid();
    }

    private void updateFilterButtons() {
        for (int i = 0; i < mFilterButtons.length; i++) {
            final TextView chip = mFilterButtons[i];
            if (chip == null)
                continue;

            final boolean selected = (i == mFilter);
            chip.setTextColor(selected ? Ui.ON_PRIMARY : Ui.TEXT);
            chip.setBackground(selected ? Ui.rounded(getContext(), Ui.PRIMARY, 16.0f) :
                                          Ui.roundedStroke(getContext(), Ui.SURFACE_RAISED, Ui.DIVIDER, 16.0f, 1.0f));
        }
    }

    public int getGameCount() {
        return mGames.size();
    }

    /** Recreates the cards after a cover file changed. */
    public void refreshCovers() {
        rebuildGrid();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);

        final int widthDp = Math.round(width / getResources().getDisplayMetrics().density);
        final int columns = computeColumns(widthDp);
        if (columns != mColumns) {
            mColumns = columns;
            // Rebuilding inside onSizeChanged adds and removes views during the layout
            // pass, which can leave the grid blank after a rotation. Do it afterwards.
            post(this::rebuildGrid);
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

    /** Long card text scrolls horizontally instead of being cut off with an ellipsis. */
    private static void makeMarquee(TextView view) {
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        view.setMarqueeRepeatLimit(-1);
        view.setHorizontallyScrolling(true);
        // Marquee only runs on a selected view; this starts it without user interaction.
        view.setSelected(true);
    }

    private void showNetplayMenu(Context context, GameInfo game) {
        new AlertDialog.Builder(context)
            .setTitle(game.title + " \u00B7 " + getResources().getString(R.string.netplay))
            .setItems(new String[]{getResources().getString(R.string.netplay_host),
                                   getResources().getString(R.string.netplay_join),
                                   getResources().getString(R.string.netplay_auto_join)},
                      (dialog, which) -> {
                          if (which == 0)
                              mListener.onNetplayHost(game);
                          else if (which == 1)
                              mListener.onNetplayJoin(game);
                          else
                              mListener.onNetplayAutoJoin(game);
                      })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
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
        card.setOnLongClickListener(v -> {
            new AlertDialog.Builder(context)
                .setTitle(game.title)
                .setItems(new String[]{getResources().getString(R.string.custom_game_cover),
                                       getResources().getString(R.string.remove_game_cover),
                                       getResources().getString(R.string.per_game_settings),
                                       getResources().getString(R.string.netplay)},
                          (dialog, which) -> {
                              if (which == 0)
                                  mListener.onCustomCover(game);
                              else if (which == 1)
                                  mListener.onRemoveCover(game);
                              else if (which == 2)
                                  mListener.onGameSettings(game);
                              else
                                  showNetplayMenu(context, game);
                          })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return true;
        });

        final GameCoverView cover = new GameCoverView(context);
        cover.setGame(game);
        card.addView(cover, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                         LinearLayout.LayoutParams.WRAP_CONTENT));

        final TextView title = Ui.text(context, game.title, 14.0f, Ui.TEXT, true);
        makeMarquee(title);
        title.setPadding(Ui.dp(context, 12), Ui.dp(context, 10), Ui.dp(context, 12), 0);
        card.addView(title);

        final TextView metadata =
            Ui.text(context, game.metadataLine(), 10.0f,
                    game.isWorking() ? Ui.TEXT_SECONDARY : Ui.WARNING, false);
        makeMarquee(metadata);
        metadata.setPadding(Ui.dp(context, 12), Ui.dp(context, 2), Ui.dp(context, 12), Ui.dp(context, 12));
        card.addView(metadata);

        return card;
    }
}
