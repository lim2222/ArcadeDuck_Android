// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** First-run setup: application folder, BIOS folder, then the game folders. */
@SuppressLint("ViewConstructor")
public final class SetupView extends FrameLayout {
    public interface Listener {
        /** step: 0 = application, 1 = BIOS, 2 = arcade games, 3 = PS1 games. */
        void onChooseFolder(int step);

        void onNext();

        void onBack();

        void onFinish();
    }

    private static final int NUM_STEPS = 3;

    private final Listener mListener;
    private final TextView mStepLabel;
    private final LinearLayout mContent;
    private int mStep;

    public SetupView(Context context, Listener listener) {
        super(context);
        mListener = listener;
        setBackgroundColor(Ui.BACKGROUND);

        final LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        addView(root, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        final LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        final int padding = Ui.dp(context, 20);
        bar.setPadding(padding, Ui.dp(context, 18), padding, Ui.dp(context, 8));
        bar.addView(Ui.text(context, getResources().getString(R.string.setup_title), 24.0f, Ui.TEXT, true),
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        mStepLabel = Ui.text(context, "", 13.0f, Ui.PRIMARY, true);
        bar.addView(mStepLabel);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                        LinearLayout.LayoutParams.WRAP_CONTENT));

        final ScrollView scroll = new ScrollView(context);
        mContent = new LinearLayout(context);
        mContent.setOrientation(LinearLayout.VERTICAL);
        mContent.setPadding(padding, Ui.dp(context, 8), padding, Ui.dp(context, 24));
        scroll.addView(mContent);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        setStep(0);
    }

    public void setStep(int step) {
        mStep = Math.max(0, Math.min(NUM_STEPS - 1, step));
        rebuild();
    }

    private void rebuild() {
        final Context context = getContext();
        mContent.removeAllViews();
        mStepLabel.setText(getResources().getString(R.string.setup_step, mStep + 1, NUM_STEPS));

        final int title;
        final int description;
        switch (mStep) {
            case 0:
                title = R.string.setup_application_title;
                description = R.string.setup_application_description;
                break;
            case 1:
                title = R.string.setup_bios_title;
                description = R.string.setup_bios_description;
                break;
            default:
                title = R.string.setup_games_title;
                description = R.string.setup_games_description;
                break;
        }

        mContent.addView(Ui.text(context, getResources().getString(title), 20.0f, Ui.TEXT, true));
        final TextView descriptionView = Ui.text(context, getResources().getString(description), 14.0f,
                                                 Ui.TEXT_SECONDARY, false);
        descriptionView.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 16));
        mContent.addView(descriptionView);

        switch (mStep) {
            case 0:
                addFolderRow(R.string.setup_application_folder, getApplicationFolderText(), 0);
                break;

            case 1:
                addFolderRow(R.string.setup_bios_folder, folderText(Prefs.getBiosFolder(context)), 1);
                addBiosList(Prefs.getBiosFolder(context));
                break;

            default:
                addFolderRow(R.string.setup_arcade_folder, folderText(Prefs.getRomFolder(context)), 2);
                addFolderRow(R.string.setup_ps1_folder, folderText(Prefs.getPs1Folder(context)), 3);
                break;
        }

        final LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, Ui.dp(context, 24), 0, 0);
        if (mStep > 0)
            actions.addView(makePill(getResources().getString(R.string.setup_back), false, v -> mListener.onBack()));
        actions.addView(makePill(getResources().getString(mStep == (NUM_STEPS - 1) ? R.string.setup_finish :
                                                                                    R.string.setup_next),
                                 true, v -> {
                                     if (mStep == (NUM_STEPS - 1))
                                         mListener.onFinish();
                                     else
                                         mListener.onNext();
                                 }));
        mContent.addView(actions);
    }

    private int addBiosListGeneration;

    private void addBiosList(String folder) {
        if (folder == null || folder.isEmpty()) {
            mContent.addView(Ui.text(getContext(), getResources().getString(R.string.setup_bios_none), 13.0f,
                                     Ui.TEXT_SECONDARY, false));
            return;
        }

        final int generation = ++addBiosListGeneration;
        new Thread(() -> {
            final String[] images = ArcadeDuckNative.listBiosImages(folder);
            post(() -> {
                if (generation == addBiosListGeneration)
                    showBiosImages(images);
            });
        }).start();
    }

    private void showBiosImages(String[] images) {
        final Context context = getContext();
        if (images == null || images.length == 0) {
            mContent.addView(Ui.text(context, getResources().getString(R.string.setup_bios_none), 13.0f,
                                     Ui.TEXT_SECONDARY, false));
            return;
        }

        String selected = Prefs.getBiosImageName(context);
        int selectedRegion = Prefs.getBiosImageRegion(context);
        if (selected == null) {
            // Auto-select the first US image, otherwise the first one.
            for (String entry : images) {
                final String[] fields = entry.split("\t");
                if (fields.length >= 2 && Integer.parseInt(fields[1]) == 2) {
                    selected = fields[0];
                    selectedRegion = 2;
                    break;
                }
            }
            if (selected == null) {
                final String[] fields = images[0].split("\t");
                selected = fields[0];
                selectedRegion = (fields.length >= 2) ? Integer.parseInt(fields[1]) : 2;
            }
            Prefs.setBiosImage(context, selected, selectedRegion);
        }

        for (String entry : images) {
            final String[] fields = entry.split("\t");
            if (fields.length < 2)
                continue;

            final String name = fields[0];
            final int region = Integer.parseInt(fields[1]);
            final String description = (fields.length >= 3) ? fields[2] : name;
            final boolean isSelected = name.equals(selected);
            final TextView row = Ui.text(
                context, (isSelected ? "\u2611 " : "\u2610 ") + description + " (" + regionName(region) + ")",
                13.0f, isSelected ? Ui.PRIMARY : Ui.TEXT, isSelected);
            row.setPadding(0, Ui.dp(context, 6), 0, Ui.dp(context, 6));
            row.setClickable(true);
            row.setOnClickListener(v -> {
                Prefs.setBiosImage(context, name, region);
                rebuild();
            });
            mContent.addView(row);
        }
    }

    private static String regionName(int region) {
        switch (region) {
            case 1:
                return "Japan";
            case 2:
                return "US";
            case 3:
                return "Europe";
            default:
                return "Any";
        }
    }

    private String getApplicationFolderText() {
        final String selected = Prefs.getApplicationFolder(getContext());
        if (selected != null && !selected.isEmpty())
            return selected;
        return getContext().getFilesDir().getAbsolutePath() + " " +
               getResources().getString(R.string.setup_default_suffix);
    }

    private static String folderText(String folder) {
        return (folder != null && !folder.isEmpty()) ? folder : "-";
    }

    private void addFolderRow(int labelRes, String value, int step) {
        final Context context = getContext();
        final LinearLayout block = new LinearLayout(context);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 8));
        block.addView(Ui.text(context, getResources().getString(labelRes), 13.0f, Ui.PRIMARY, true));

        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final TextView path = Ui.text(context, value, 14.0f, Ui.TEXT, false);
        path.setPadding(0, Ui.dp(context, 4), Ui.dp(context, 8), 0);
        row.addView(path, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        row.addView(makePill(getResources().getString(R.string.setup_choose), false, v -> mListener.onChooseFolder(step)));
        block.addView(row);

        mContent.addView(block);
    }

    private TextView makePill(String text, boolean primary, OnClickListener listener) {
        final Context context = getContext();
        final TextView view = Ui.text(context, text, 14.0f, primary ? Ui.ON_PRIMARY : Ui.TEXT, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(Ui.dp(context, 20), Ui.dp(context, 8), Ui.dp(context, 20), Ui.dp(context, 8));
        view.setBackground(Ui.ripple(primary ? 0x44000000 : Ui.RIPPLE,
                                    primary ? Ui.rounded(context, Ui.PRIMARY, 20.0f) :
                                              Ui.roundedStroke(context, Ui.SURFACE_RAISED, Ui.DIVIDER, 20.0f, 1.0f)));
        view.setClickable(true);
        view.setFocusable(true);
        view.setOnClickListener(listener);
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.leftMargin = Ui.dp(context, 8);
        view.setLayoutParams(params);
        return view;
    }
}
