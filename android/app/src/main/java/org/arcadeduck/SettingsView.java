// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.View.OnClickListener;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import android.annotation.SuppressLint;

/** Settings screen: audio, display, emulation. Every change is persisted immediately. */
@SuppressLint("ViewConstructor")
public final class SettingsView extends FrameLayout {
    public interface Listener {
        void onClose();

        void onClearImportedRoms();

        void onOpenSetup();

        void onCreateMemoryCard(int slot, String name);

        void onImportMemoryCard(int slot);

        void onEraseMemoryCard(int slot);
    }

    private interface IntConsumer {
        void accept(int value);
    }

    private interface BoolConsumer {
        void accept(boolean value);
    }

    private final Listener mListener;
    private final TextView[] mMemoryCardLabels = new TextView[2];

    public SettingsView(Context context, Listener listener) {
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
        final TextView title = Ui.text(context, getResources().getString(R.string.settings_title), 24.0f, Ui.TEXT,
                                       true);
        bar.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        final TextView done = Ui.text(context, getResources().getString(R.string.done), 13.0f, Ui.ON_PRIMARY, true);
        done.setPadding(Ui.dp(context, 20), Ui.dp(context, 8), Ui.dp(context, 20), Ui.dp(context, 8));
        done.setBackground(Ui.ripple(0x44000000, Ui.rounded(context, Ui.PRIMARY, 20.0f)));
        done.setClickable(true);
        done.setFocusable(true);
        done.setOnClickListener(v -> mListener.onClose());
        bar.addView(done);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                        LinearLayout.LayoutParams.WRAP_CONTENT));

        // Content.
        final ScrollView scroll = new ScrollView(context);
        final LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        final int padding = Ui.dp(context, 20);
        content.setPadding(padding, Ui.dp(context, 8), padding, Ui.dp(context, 32));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        // Audio.
        addSection(content, getResources().getString(R.string.section_audio));
        final LinearLayout audioCard = addCard(content);
        addSeekRow(audioCard, getResources().getString(R.string.volume), 0, 200, Prefs.getVolume(context), "%",
                   value -> Prefs.setVolume(context, value));
        addDivider(audioCard);
        addSwitchRow(audioCard, getResources().getString(R.string.mute), null, Prefs.getMuted(context),
                     checked -> Prefs.setMuted(context, checked));

        // Display.
        addSection(content, getResources().getString(R.string.section_display));
        final LinearLayout displayCard = addCard(content);
        addSeekRow(displayCard, getResources().getString(R.string.touch_scale), 50, 150,
                   Prefs.getTouchScale(context), "%", value -> Prefs.setTouchScale(context, value));
        addDivider(displayCard);
        addSeekRow(displayCard, getResources().getString(R.string.touch_alpha), 20, 100,
                   Prefs.getTouchAlpha(context), "%", value -> Prefs.setTouchAlpha(context, value));
        addDivider(displayCard);
        addChoiceRow(displayCard, getResources().getString(R.string.aspect_ratio),
                     new String[]{getResources().getString(R.string.aspect_4_3),
                                  getResources().getString(R.string.aspect_16_9),
                                  getResources().getString(R.string.aspect_fullscreen)},
                     Prefs.getAspectRatio(context), index -> Prefs.setAspectRatio(context, index));

        // Emulation.
        addSection(content, getResources().getString(R.string.section_emulation));
        final LinearLayout emulationCard = addCard(content);
        addChoiceRow(emulationCard, getResources().getString(R.string.renderer),
                     new String[]{getResources().getString(R.string.renderer_gl),
                                  getResources().getString(R.string.renderer_vk),
                                  getResources().getString(R.string.renderer_sw)},
                     Prefs.getRenderer(context), index -> Prefs.setRenderer(context, index));
        addDivider(emulationCard);
        addSeekRow(emulationCard, getResources().getString(R.string.resolution_scale), 1, 4,
                   Prefs.getResolutionScale(context), "x", value -> Prefs.setResolutionScale(context, value));
        addDivider(emulationCard);
        addSwitchRow(emulationCard, getResources().getString(R.string.pause_on_background),
                     getResources().getString(R.string.pause_on_background_summary),
                     Prefs.getPauseOnBackground(context), checked -> Prefs.setPauseOnBackground(context, checked));

        // Memory cards.
        addSection(content, getResources().getString(R.string.section_memory_cards));
        final LinearLayout memoryCardsCard = addCard(content);
        addMemoryCardRow(memoryCardsCard, 0);
        addDivider(memoryCardsCard);
        addMemoryCardRow(memoryCardsCard, 1);

        // Storage.
        addSection(content, getResources().getString(R.string.section_storage));
        final LinearLayout storageCard = addCard(content);
        addActionRow(storageCard, getResources().getString(R.string.application_setup),
                     getResources().getString(R.string.application_setup_summary), mListener::onOpenSetup);
        addDivider(storageCard);
        addActionRow(storageCard, getResources().getString(R.string.clear_imported_roms),
                     getResources().getString(R.string.clear_imported_roms_summary),
                     mListener::onClearImportedRoms);

        // About.
        addSection(content, getResources().getString(R.string.section_about));
        final LinearLayout aboutCard = addCard(content);
        final TextView about = Ui.text(context, getResources().getString(R.string.about_text), 13.0f,
                                       Ui.TEXT_SECONDARY, false);
        about.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));
        aboutCard.addView(about);
    }

    /** Re-reads the configured cards, e.g. after a create, import or erase. */
    public void refreshMemoryCards() {
        for (int slot = 0; slot < mMemoryCardLabels.length; slot++)
            refreshMemoryCardLabel(slot);
    }

    private void refreshMemoryCardLabel(int slot) {
        final TextView label = mMemoryCardLabels[slot];
        if (label == null)
            return;

        final String name = Prefs.getMemoryCard(getContext(), slot);
        label.setText((name == null || name.isEmpty()) ? getResources().getString(R.string.memory_card_none) : name);
    }

    private void addMemoryCardRow(LinearLayout card, int slot) {
        final Context context = getContext();
        final LinearLayout block = new LinearLayout(context);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));

        final LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(Ui.text(context, getResources().getString(R.string.memory_card_slot, slot + 1), 15.0f,
                               Ui.TEXT, false),
                       new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        final TextView label = Ui.text(context, "", 13.0f, Ui.TEXT_SECONDARY, false);
        mMemoryCardLabels[slot] = label;
        header.addView(label);
        block.addView(header);

        final LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, Ui.dp(context, 8), 0, 0);
        buttons.addView(memoryCardButton(context, R.string.memory_card_create,
                                         v -> showCreateMemoryCardDialog(slot)));
        buttons.addView(memoryCardButton(context, R.string.memory_card_import,
                                         v -> mListener.onImportMemoryCard(slot)));
        buttons.addView(memoryCardButton(context, R.string.memory_card_erase,
                                         v -> showEraseMemoryCardDialog(slot)));
        block.addView(buttons);

        card.addView(block);
        refreshMemoryCardLabel(slot);
    }

    private TextView memoryCardButton(Context context, int textRes, OnClickListener listener) {
        final TextView button = Ui.text(context, getResources().getString(textRes), 14.0f, Ui.TEXT, true);
        button.setGravity(Gravity.CENTER);
        button.setPadding(Ui.dp(context, 14), Ui.dp(context, 8), Ui.dp(context, 14), Ui.dp(context, 8));
        button.setBackground(Ui.ripple(Ui.RIPPLE,
                                      Ui.roundedStroke(context, Ui.SURFACE_RAISED, Ui.DIVIDER, 20.0f, 1.0f)));
        button.setClickable(true);
        button.setFocusable(true);
        button.setOnClickListener(listener);

        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        params.rightMargin = Ui.dp(context, 8);
        button.setLayoutParams(params);
        return button;
    }

    private void showCreateMemoryCardDialog(int slot) {
        final EditText input = new EditText(getContext());
        input.setHint(R.string.memory_card_name_hint);
        new AlertDialog.Builder(getContext())
            .setTitle(R.string.memory_card_name_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                final String name = input.getText().toString().trim();
                if (!name.isEmpty())
                    mListener.onCreateMemoryCard(slot, name);
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void showEraseMemoryCardDialog(int slot) {
        final String name = Prefs.getMemoryCard(getContext(), slot);
        if (name == null || name.isEmpty())
            return;

        new AlertDialog.Builder(getContext())
            .setTitle(R.string.memory_card_erase_title)
            .setMessage(getResources().getString(R.string.memory_card_erase_message, name))
            .setPositiveButton(android.R.string.ok, (dialog, which) -> mListener.onEraseMemoryCard(slot))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void addSection(LinearLayout parent, String title) {
        final TextView label = Ui.sectionLabel(getContext(), title);
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = Ui.dp(getContext(), 16);
        params.bottomMargin = Ui.dp(getContext(), 8);
        params.leftMargin = Ui.dp(getContext(), 4);
        parent.addView(label, params);
    }

    private LinearLayout addCard(LinearLayout parent) {
        final LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.rounded(getContext(), Ui.SURFACE, 16.0f));
        final int padding = Ui.dp(getContext(), 16);
        card.setPadding(padding, Ui.dp(getContext(), 4), padding, Ui.dp(getContext(), 4));
        parent.addView(card, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                          LinearLayout.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private void addDivider(LinearLayout card) {
        final View divider = new View(getContext());
        divider.setBackgroundColor(Ui.DIVIDER);
        card.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                           Ui.dp(getContext(), 1)));
    }

    @SuppressLint("SetTextI18n")
    private void addSeekRow(LinearLayout card, String title, int min, int max, int value, String suffix,
                            IntConsumer onChange) {
        final Context context = getContext();
        final LinearLayout block = new LinearLayout(context);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 4));

        final LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleView = Ui.text(context, title, 15.0f, Ui.TEXT, false);
        header.addView(titleView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        final TextView valueView = Ui.text(context, value + suffix, 15.0f, Ui.PRIMARY, true);
        header.addView(valueView);
        block.addView(header);

        final SeekBar seek = new SeekBar(context);
        seek.setMax(max - min);
        seek.setProgress(Math.max(0, Math.min(max - min, value - min)));
        seek.setProgressTintList(ColorStateList.valueOf(Ui.PRIMARY));
        seek.setThumbTintList(ColorStateList.valueOf(Ui.PRIMARY));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(Ui.SURFACE_RAISED));
        seek.setPadding(0, Ui.dp(context, 6), 0, Ui.dp(context, 6));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser)
                    return;
                final int newValue = min + progress;
                valueView.setText(newValue + suffix);
                onChange.accept(newValue);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        block.addView(seek);

        card.addView(block);
    }

    private void addSwitchRow(LinearLayout card, String title, String summary, boolean checked,
                              BoolConsumer onChange) {
        final Context context = getContext();
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));

        final LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(context, title, 15.0f, Ui.TEXT, false));
        if (summary != null)
            texts.addView(Ui.text(context, summary, 12.0f, Ui.TEXT_SECONDARY, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        final Switch toggle = new Switch(context);
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> onChange.accept(isChecked));
        row.addView(toggle);

        card.addView(row);
    }

    private void addActionRow(LinearLayout card, String title, String summary, Runnable action) {
        final Context context = getContext();
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> action.run());

        final LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(context, title, 15.0f, Ui.TEXT, false));
        texts.addView(Ui.text(context, summary, 12.0f, Ui.TEXT_SECONDARY, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        final TextView chevron = Ui.text(context, "\u203A", 20.0f, Ui.TEXT_SECONDARY, false);
        row.addView(chevron);

        card.addView(row);
    }

    private void addChoiceRow(LinearLayout card, String title, String[] options, int selected,
                              IntConsumer onChange) {        final Context context = getContext();
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));
        row.addView(Ui.text(context, title, 15.0f, Ui.TEXT, false));

        final LinearLayout choices = new LinearLayout(context);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        choices.setPadding(0, Ui.dp(context, 8), 0, 0);

        final TextView[] buttons = new TextView[options.length];
        for (int i = 0; i < options.length; i++) {
            final int index = i;
            final TextView button = Ui.text(context, options[i], 14.0f, Ui.TEXT, true);
            button.setGravity(Gravity.CENTER);
            button.setPadding(Ui.dp(context, 12), Ui.dp(context, 8), Ui.dp(context, 12), Ui.dp(context, 8));
            button.setClickable(true);
            button.setFocusable(true);
            button.setOnClickListener(v -> {
                updateChoiceButtons(buttons, index);
                onChange.accept(index);
            });
            buttons[i] = button;

            final LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
            if (i > 0)
                params.leftMargin = Ui.dp(context, 8);
            choices.addView(button, params);
        }
        updateChoiceButtons(buttons, selected);
        row.addView(choices);

        card.addView(row);
    }

    private void updateChoiceButtons(TextView[] buttons, int selected) {
        for (int i = 0; i < buttons.length; i++) {
            final boolean isSelected = (i == selected);
            buttons[i].setTextColor(isSelected ? Ui.ON_PRIMARY : Ui.TEXT);
            buttons[i].setBackground(Ui.ripple(isSelected ? 0x44000000 : Ui.RIPPLE,
                                              isSelected ? Ui.rounded(getContext(), Ui.PRIMARY, 20.0f) :
                                                           Ui.roundedStroke(getContext(), Ui.SURFACE_RAISED,
                                                                            Ui.DIVIDER, 20.0f, 1.0f)));
        }
    }
}
