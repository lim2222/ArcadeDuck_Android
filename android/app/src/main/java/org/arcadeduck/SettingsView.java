// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.KeyEvent;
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

        void onOpenSetup();

        void onCreateMemoryCard(int slot, String name);

        void onImportMemoryCard(int slot);

        void onEraseMemoryCard(int slot);

        void onImportDriver();

        void onSelectDriver();

        void onDeleteDriver();

        void onSelectButtonSkin();

        void onImportButtonSkin();

        void onDeleteButtonSkin();

        void onSelectBackground(boolean landscape);

        void onImportBackground();

        void onDeleteBackground(boolean landscape);

        void onResetRenderingSettings();

        void onMapGamepad();

        void onAutoMapGamepad();

        void onResetTouchMapping();

        void onExtraButtonMapping();
    }

    private interface IntConsumer {
        void accept(int value);
    }

    private interface BoolConsumer {
        void accept(boolean value);
    }

    private final Listener mListener;
    private ScrollView mScrollView;
    private final TextView[] mMemoryCardLabels = new TextView[2];
    private TextView mExtraButtonSummary;

    public SettingsView(Context context, Listener listener) {
        this(context, listener, false);
    }

    public SettingsView(Context context, Listener listener, boolean perGame) {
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
        final TextView title =
            Ui.text(context, getResources().getString(perGame ? R.string.per_game_settings : R.string.settings_title),
                    24.0f, Ui.TEXT, true);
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
        mScrollView = scroll;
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
        addCoreSelectRow(audioCard, R.string.audio_backend, "Audio", "Backend",
                         new String[]{"AAudio", "AAudioOboe", "OpenSLOboe", "Null"},
                         new String[]{"AAudio (native)", "AAudio (Oboe)", "OpenSL ES (Oboe)", "Null (no sound)"},
                         "AAudio", false);
        addCoreSelectRow(audioCard, R.string.audio_expansion_mode, "Audio", "ExpansionMode",
                         new String[]{"Disabled", "StereoLFE", "Quadraphonic", "QuadraphonicLFE", "Surround51",
                                      "Surround71"},
                         new String[]{"Disabled (Stereo)", "Stereo + LFE", "Quadraphonic", "Quadraphonic + LFE",
                                      "5.1 Surround", "7.1 Surround"},
                         "Disabled", false);
        addCoreSelectRow(audioCard, R.string.audio_stretch_mode, "Audio", "StretchMode",
                         new String[]{"None", "Resample", "TimeStretch", "LowLatency"},
                         new String[]{"Off (Noisy)", "Resampling", "Time Stretch (Best Sound)", "Low Latency"},
                         "LowLatency", false);
        addCoreSeekRow(audioCard, R.string.audio_buffer_size, "Audio", "BufferMS", 15, 500, 50, " ms");
        addCoreSeekRow(audioCard, R.string.audio_output_latency, "Audio", "OutputLatencyMS", 1, 500, 20, " ms");
        addCoreSeekRow(audioCard, R.string.audio_low_latency, "Audio", "LowLatencyBufferMS", 5, 100, 10, " ms");
        addCoreSwitchRow(audioCard, R.string.audio_minimal_latency, "Audio", "OutputLatencyMinimal", false, false);
        addCoreSeekRow(audioCard, R.string.audio_ff_volume, "Audio", "FastForwardVolume", 0, 200, 100, "%");
        addCoreSeekRow(audioCard, R.string.audio_arcade_gain, "Audio", "ArcadeGainAdjustmentDB", -30, 12, 0, " dB");

        // Display.
        addSection(content, getResources().getString(R.string.section_display));
        final LinearLayout displayCard = addCard(content);
        addSeekRow(displayCard, getResources().getString(R.string.touch_scale), 50, 150,
                   Prefs.getTouchScale(context), "%", value -> Prefs.setTouchScale(context, value));
        addDivider(displayCard);
        addSeekRow(displayCard, getResources().getString(R.string.touch_alpha), 20, 100,
                   Prefs.getTouchAlpha(context), "%", value -> Prefs.setTouchAlpha(context, value));
        addDivider(displayCard);
        {
            final int[] autoHideValues = {5, 10, 20, 30, 60, 0};
            final String[] autoHideLabels = {"5 s", "10 s", "20 s", "30 s", "60 s",
                                             getResources().getString(R.string.never)};
            final int autoHide = Prefs.getTouchAutoHideSeconds(context);
            int autoHideIndex = 0;
            for (int i = 0; i < autoHideValues.length; i++) {
                if (autoHideValues[i] == autoHide)
                    autoHideIndex = i;
            }
            addSeekRow(displayCard, getResources().getString(R.string.touch_auto_hide), autoHideValues.length - 1,
                       autoHideIndex, index -> autoHideLabels[index],
                       index -> Prefs.setTouchAutoHideSeconds(context, autoHideValues[index]));
        }
        addDivider(displayCard);
        addChoiceRow(displayCard, getResources().getString(R.string.aspect_ratio),
                     new String[]{getResources().getString(R.string.aspect_4_3),
                                  getResources().getString(R.string.aspect_16_9),
                                  getResources().getString(R.string.aspect_fullscreen)},
                     Prefs.getAspectRatio(context), index -> Prefs.setAspectRatio(context, index));

        // Button skin replaces the default touch buttons with a zip of images. In the
        // per-game settings it is stored as that game's own choice.
        addDivider(displayCard);
        final String selectedSkin = Prefs.getButtonSkinFolder(context);
        final TextView skinNote =
            Ui.text(context, getResources().getString(R.string.button_skin_note), 12.0f, Ui.TEXT_SECONDARY,
                    false);
        skinNote.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 2));
        displayCard.addView(skinNote);
        addActionRow(displayCard, getResources().getString(R.string.select_button_skin),
                     selectedSkin != null && !selectedSkin.isEmpty() ? selectedSkin :
                                                                      getResources().getString(R.string.button_skin_default),
                     mListener::onSelectButtonSkin);
        addDivider(displayCard);
        addActionRow(displayCard, getResources().getString(R.string.import_button_skin),
                     getResources().getString(R.string.import_button_skin_summary),
                     mListener::onImportButtonSkin);
        addDivider(displayCard);
        addActionRow(displayCard, getResources().getString(R.string.delete_button_skin),
                     selectedSkin != null && !selectedSkin.isEmpty() ? selectedSkin :
                                                                      getResources().getString(R.string.button_skin_default),
                     mListener::onDeleteButtonSkin);
        addDivider(displayCard);
        final String portraitBackground = Prefs.getBackgroundImage(context, false);
        final String landscapeBackground = Prefs.getBackgroundImage(context, true);
        final String noBackground = getResources().getString(R.string.background_none);
        final TextView backgroundNote =
            Ui.text(context, getResources().getString(R.string.background_note), 12.0f, Ui.TEXT_SECONDARY,
                    false);
        backgroundNote.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 2));
        displayCard.addView(backgroundNote);
        addActionRow(displayCard, getResources().getString(R.string.select_background_portrait),
                     portraitBackground != null ? portraitBackground : noBackground,
                     () -> mListener.onSelectBackground(false));
        addDivider(displayCard);
        addActionRow(displayCard, getResources().getString(R.string.select_background_landscape),
                     landscapeBackground != null ? landscapeBackground : noBackground,
                     () -> mListener.onSelectBackground(true));
        addDivider(displayCard);
        addActionRow(displayCard, getResources().getString(R.string.import_background),
                     getResources().getString(R.string.import_background_summary),
                     mListener::onImportBackground);
        addDivider(displayCard);
        addActionRow(displayCard, getResources().getString(R.string.delete_background_portrait),
                     portraitBackground != null ? portraitBackground : noBackground,
                     () -> mListener.onDeleteBackground(false));
        addDivider(displayCard);
        addActionRow(displayCard, getResources().getString(R.string.delete_background_landscape),
                     landscapeBackground != null ? landscapeBackground : noBackground,
                     () -> mListener.onDeleteBackground(true));

        // Emulation.
        addSection(content, getResources().getString(R.string.section_emulation));
        final LinearLayout emulationCard = addCard(content);
        addSelectRow(emulationCard, getResources().getString(R.string.renderer),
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
        addCoreSwitchRow(emulationCard, R.string.setting_vsync, "Display", "VSync", false, false);
        addCoreSwitchRow(emulationCard, R.string.setting_sync_host, "Main", "SyncToHostRefreshRate", false, false);
        final Switch optimalPacing =
            addCoreSwitchRow(emulationCard, R.string.setting_optimal_pacing, "Display", "OptimalFramePacing", false,
                             false);
        addCoreSwitchRow(emulationCard, R.string.setting_skip_duplicate, "Display",
                         "SkipPresentingDuplicateFrames", false, false);
        final Switch reduceLatency =
            addCoreSwitchRow(emulationCard, R.string.setting_reduce_latency, "Display", "PreFrameSleep", false, false);
        final SeekBar latencyBuffer =
            addCoreSeekRow(emulationCard, R.string.setting_latency_buffer, "Display", "PreFrameSleepBuffer", 0, 10, 2,
                           "ms");

        // The core only applies pre-frame sleep when optimal frame pacing is enabled.
        final Runnable updateLatencyOptions = () -> {
            final boolean enabled = optimalPacing.isChecked();
            reduceLatency.setEnabled(enabled);
            reduceLatency.setAlpha(enabled ? 1.0f : 0.35f);
            latencyBuffer.setEnabled(enabled);
            latencyBuffer.setAlpha(enabled ? 1.0f : 0.35f);
        };
        optimalPacing.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Prefs.setCoreSetting(context, "Display", "OptimalFramePacing", Boolean.toString(isChecked));
            updateLatencyOptions.run();
        });
        updateLatencyOptions.run();

        // OSD.
        addSection(content, getResources().getString(R.string.section_osd));
        final LinearLayout osdCard = addCard(content);
        addChoiceRow(osdCard, getResources().getString(R.string.osd_position),
                     new String[]{getResources().getString(R.string.osd_top_left),
                                  getResources().getString(R.string.osd_top_right)},
                     Prefs.getOsdPosition(context), index -> Prefs.setOsdPosition(context, index));
        addCoreSwitchRow(osdCard, R.string.osd_show_fps, "Display", "ShowFPS", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_speed, "Display", "ShowSpeed", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_cpu, "Display", "ShowCPU", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_gpu, "Display", "ShowGPU", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_gpu_stats, "Display", "ShowGPUStatistics", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_frame_times, "Display", "ShowFrameTimes", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_resolution, "Display", "ShowResolution", false, false);
        addCoreSwitchRow(osdCard, R.string.osd_show_latency, "Display", "ShowLatencyStatistics", false, false);

        // Rendering, mirroring the core's Graphics > Rendering settings.
        addSection(content, getResources().getString(R.string.section_rendering));

        final String[] textureValues = {"Nearest", "Bilinear", "BilinearBinAlpha", "JINC2", "JINC2BinAlpha", "xBR",
                                        "xBRBinAlpha"};
        final String[] textureLabels = {"Nearest", "Bilinear", "Bilinear (No Blend)", "JINC2", "JINC2 (No Blend)",
                                        "xBR", "xBR (No Blend)"};

        final LinearLayout videoCard = addCard(content);
        addCoreSelectRow(videoCard, R.string.render_texture_filter, "GPU", "TextureFilter", textureValues,
                         textureLabels, "Nearest", true);
        addCoreSelectRow(videoCard, R.string.render_sprite_filter, "GPU", "SpriteTextureFilter", textureValues,
                         textureLabels, "Nearest", false);
        addCoreSelectRow(videoCard, R.string.render_downsample, "GPU", "DownsampleMode",
                         new String[]{"Disabled", "Box", "Adaptive"}, new String[]{"Disabled", "Box", "Adaptive"},
                         "Disabled", false);
        addCoreSelectRow(videoCard, R.string.render_msaa, "GPU", "Multisamples", new String[]{"1", "2", "4", "8"},
                         new String[]{"Off", "2x", "4x", "8x"}, "1", false);
        addCoreSelectRow(videoCard, R.string.render_line_detect, "GPU", "LineDetectMode",
                         new String[]{"Disabled", "Quads", "BasicTriangles", "AggressiveTriangles"},
                         new String[]{"Disabled", "Quads", "Triangles (Basic)", "Triangles (Aggressive)"},
                         "Disabled", false);
        addCoreSelectRow(videoCard, R.string.render_deinterlacing, "Display", "DeinterlacingMode",
                         new String[]{"Disabled", "Weave", "Blend", "Adaptive"},
                         new String[]{"Disabled", "Weave", "Blend", "Adaptive"}, "Disabled", false);
        addCoreSelectRow(videoCard, R.string.render_crop, "Display", "CropMode",
                         new String[]{"None", "Overscan", "Borders"},
                         new String[]{"None", "Only overscan area", "All borders"}, "Overscan", false);
        addCoreSelectRow(videoCard, R.string.render_scaling, "Display", "Scaling",
                         new String[]{"Nearest", "NearestInteger", "BilinearSmooth", "BilinearSharp", "BilinearInteger",
                                      "SGSR1", "NIS", "FSR1"},
                         new String[]{"Nearest", "Nearest (Integer)", "Bilinear (Smooth)", "Bilinear (Sharp)",
                                      "Bilinear (Integer)", "SGSR1", "NIS", "FSR1"},
                         "BilinearSmooth", false);

        final LinearLayout enhancementsCard = addCard(content);
        addCoreSwitchRow(enhancementsCard, R.string.render_true_color, "GPU", "TrueColor", false, true);
        addCoreSwitchRow(enhancementsCard, R.string.render_debanding, "GPU", "Debanding", false, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_scaled_dithering, "GPU", "ScaledDithering", true, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_widescreen, "GPU", "WidescreenHack", false, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_pgxp, "GPU", "PGXPEnable", false, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_pgxp_textures, "GPU", "PGXPTextureCorrection", true, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_pgxp_culling, "GPU", "PGXPCulling", true, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_pgxp_projection, "GPU", "PGXPPreserveProjFP", false, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_pgxp_depth, "GPU", "PGXPDepthBuffer", false, false);
        addCoreSwitchRow(enhancementsCard, R.string.render_round_texcoords, "GPU", "ForceRoundTextureCoordinates", false,
                         false);
        addCoreSwitchRow(enhancementsCard, R.string.render_accurate_blending, "GPU", "AccurateBlending", false, false);

        final LinearLayout presentationCard = addCard(content);
        addCoreSwitchRow(presentationCard, R.string.render_force_43_fmv, "Display", "Force4_3For24Bit", false, true);
        addCoreSwitchRow(presentationCard, R.string.render_chroma_smoothing, "GPU", "ChromaSmoothing24Bit", false,
                         false);
        addCoreSwitchRow(presentationCard, R.string.render_disable_interlacing, "GPU", "DisableInterlacing", false,
                         false);
        addCoreSwitchRow(presentationCard, R.string.render_force_ntsc, "GPU", "ForceNTSCTimings", false, false);
        addCoreSwitchRow(presentationCard, R.string.render_stretch_vertical, "Display", "StretchVertically", false,
                         false);
        addCoreSwitchRow(presentationCard, R.string.render_disable_mailbox, "Display", "DisableMailboxPresentation",
                         false, false);
        addCoreSwitchRow(presentationCard, R.string.render_threaded, "GPU", "UseThread", true, false);
        addCoreSwitchRow(presentationCard, R.string.render_threaded_presentation, "GPU", "ThreadedPresentation", false,
                         false);
        addCoreSwitchRow(presentationCard, R.string.render_software_readbacks, "GPU",
                         "UseSoftwareRendererForReadbacks", false, false);
        addDivider(presentationCard);
        addActionRow(presentationCard, getResources().getString(R.string.reset_rendering),
                     getResources().getString(R.string.reset_rendering_summary),
                     mListener::onResetRenderingSettings);

        // Custom Vulkan driver.
        addSection(content, getResources().getString(R.string.section_custom_driver));
        final LinearLayout driverCard = addCard(content);
        final DriverInfo selectedDriver = DriverStore.getSelected(context);
        final TextView driverNote =
            Ui.text(context, getResources().getString(R.string.custom_driver_note), 12.0f, Ui.TEXT_SECONDARY, false);
        driverNote.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 8));
        driverCard.addView(driverNote);
        addDivider(driverCard);
        addActionRow(driverCard, getResources().getString(R.string.select_driver),
                     selectedDriver != null ? selectedDriver.displayName() :
                                              getResources().getString(R.string.system_driver),
                     mListener::onSelectDriver);
        addDivider(driverCard);
        addActionRow(driverCard, getResources().getString(R.string.import_driver),
                     getResources().getString(R.string.import_driver_summary), mListener::onImportDriver);
        addDivider(driverCard);
        addActionRow(driverCard, getResources().getString(R.string.delete_driver),
                     selectedDriver != null ? selectedDriver.displayName() :
                                              getResources().getString(R.string.system_driver),
                     mListener::onDeleteDriver);

        // DS Controller gamepad mapping.
        addSection(content, getResources().getString(R.string.section_ds_mapping));
        final LinearLayout mappingCard = addCard(content);
        addChoiceRow(mappingCard, getResources().getString(R.string.gamepad_port),
                     new String[]{getResources().getString(R.string.gamepad_port_1),
                                  getResources().getString(R.string.gamepad_port_2)},
                     Prefs.getMappingPort(context) - 1, index -> Prefs.setMappingPort(context, index + 1));
        addDivider(mappingCard);
        addActionRow(mappingCard, getResources().getString(R.string.map_gamepad),
                     getResources().getString(R.string.map_gamepad_summary), mListener::onMapGamepad);
        addDivider(mappingCard);
        addActionRow(mappingCard, getResources().getString(R.string.auto_map_gamepad),
                     getResources().getString(R.string.auto_map_gamepad_summary), mListener::onAutoMapGamepad);
        addDivider(mappingCard);
        addActionRow(mappingCard, getResources().getString(R.string.reset_touch_mapping),
                     getResources().getString(R.string.reset_touch_mapping_summary),
                     mListener::onResetTouchMapping);
        addDivider(mappingCard);
        final int menuKeycode = Prefs.getMenuButtonKeycode(context);
        mExtraButtonSummary =
            addActionRow(mappingCard, getResources().getString(R.string.extra_button_mapping),
                         menuKeycode >= 0 ? KeyEvent.keyCodeToString(menuKeycode) :
                                            getResources().getString(R.string.extra_button_none),
                         mListener::onExtraButtonMapping);

        // Memory cards.
        addSection(content, getResources().getString(R.string.section_memory_cards));
        final LinearLayout memoryCardsCard = addCard(content);
        addMemoryCardRow(memoryCardsCard, 0);
        addDivider(memoryCardsCard);
        addMemoryCardRow(memoryCardsCard, 1);

        // Storage is application-wide, not per game.
        if (!perGame) {
            addSection(content, getResources().getString(R.string.section_storage));
            final LinearLayout storageCard = addCard(content);
            addActionRow(storageCard, getResources().getString(R.string.application_setup),
                         getResources().getString(R.string.application_setup_summary), mListener::onOpenSetup);
        }

        // Logging.
        addSection(content, getResources().getString(R.string.section_logging));
        final LinearLayout loggingCard = addCard(content);
        addCoreSelectRow(loggingCard, R.string.log_level, "Logging", "LogLevel",
                         new String[]{"None", "Error", "Warning", "Info", "Verbose", "Dev", "Debug", "Trace"},
                         new String[]{"None", "Error", "Warning", "Information", "Verbose", "Developer", "Debug",
                                      "Trace"},
                         "Info", true);
        addCoreSwitchRow(loggingCard, R.string.log_detailed, "Logging", "EnableDebugLogging", false, false);
        addCoreSwitchRow(loggingCard, R.string.log_to_file, "Logging", "LogToFile", true, false);
        addCoreSwitchRow(loggingCard, R.string.log_to_logcat, "Logging", "LogToConsole", true, false);
        addCoreSwitchRow(loggingCard, R.string.log_timestamps, "Logging", "LogTimestamps", true, false);

        final String appFolder = Prefs.getApplicationFolder(context);
        final String dataRoot =
            (appFolder != null && !appFolder.isEmpty()) ? appFolder : context.getFilesDir().getAbsolutePath();
        final TextView logNote =
            Ui.text(context, getResources().getString(R.string.log_file_location, dataRoot), 12.0f, Ui.TEXT_SECONDARY,
                    false);
        logNote.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 8));
        loggingCard.addView(logNote);

        // About.
        addSection(content, getResources().getString(R.string.section_about));
        final LinearLayout aboutCard = addCard(content);
        final TextView about = Ui.text(context, getResources().getString(R.string.about_text), 13.0f,
                                       Ui.TEXT_SECONDARY, false);
        about.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));
        aboutCard.addView(about);
    }

    /** Current scroll position of the settings list, for surviving a rebuild. */
    public int getScrollPosition() {
        return (mScrollView != null) ? mScrollView.getScrollY() : 0;
    }

    /** Restores a scroll position captured from the previous incarnation of this screen. */
    public void restoreScrollPosition(int scrollY) {
        if (mScrollView != null && scrollY > 0)
            mScrollView.post(() -> mScrollView.scrollTo(0, scrollY));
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
    private SeekBar addSeekRow(LinearLayout card, String title, int min, int max, int value, String suffix,
                               IntConsumer onChange) {
        return addSeekRow(card, title, max - min, value - min, progress -> (min + progress) + suffix,
                          progress -> onChange.accept(min + progress));
    }

    /** Slider with a caller-supplied label for each step. */
    private SeekBar addSeekRow(LinearLayout card, String title, int max, int progress,
                               java.util.function.IntFunction<String> label, IntConsumer onChange) {
        final Context context = getContext();
        final LinearLayout block = new LinearLayout(context);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 4));

        final LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleView = Ui.text(context, title, 15.0f, Ui.TEXT, false);
        header.addView(titleView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        final TextView valueView = Ui.text(context, label.apply(progress), 15.0f, Ui.PRIMARY, true);
        header.addView(valueView);
        block.addView(header);

        final SeekBar seek = new SeekBar(context);
        seek.setMax(max);
        seek.setProgress(Math.max(0, Math.min(max, progress)));
        seek.setProgressTintList(ColorStateList.valueOf(Ui.PRIMARY));
        seek.setThumbTintList(ColorStateList.valueOf(Ui.PRIMARY));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(Ui.SURFACE_RAISED));
        seek.setPadding(0, Ui.dp(context, 6), 0, Ui.dp(context, 6));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int newProgress, boolean fromUser) {
                if (!fromUser)
                    return;
                valueView.setText(label.apply(newProgress));
                onChange.accept(newProgress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        block.addView(seek);

        card.addView(block);
        return seek;
    }

    private Switch addSwitchRow(LinearLayout card, String title, String summary, boolean checked,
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
        return toggle;
    }

    /** Updates the Extra button mapping row in place, without rebuilding the screen. */
    public void updateExtraButtonSummary(int keycode) {
        if (mExtraButtonSummary == null)
            return;
        mExtraButtonSummary.setText(keycode >= 0 ? KeyEvent.keyCodeToString(keycode) :
                                                   getResources().getString(R.string.extra_button_none));
    }

    private TextView addActionRow(LinearLayout card, String title, String summary, Runnable action) {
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
        final TextView summaryView = Ui.text(context, summary, 12.0f, Ui.TEXT_SECONDARY, false);
        texts.addView(summaryView);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        final TextView chevron = Ui.text(context, "\u203A", 20.0f, Ui.TEXT_SECONDARY, false);
        row.addView(chevron);

        card.addView(row);
        return summaryView;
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

    private Switch addCoreSwitchRow(LinearLayout card, int titleRes, String section, String key, boolean defaultValue,
                                    boolean first) {
        if (!first)
            addDivider(card);

        final Context context = getContext();
        final boolean value =
            Boolean.parseBoolean(Prefs.getCoreSetting(context, section, key, Boolean.toString(defaultValue)));
        return addSwitchRow(card, getResources().getString(titleRes), null, value,
                            checked -> Prefs.setCoreSetting(context, section, key, Boolean.toString(checked)));
    }

    private SeekBar addCoreSeekRow(LinearLayout card, int titleRes, String section, String key, int min, int max,
                                   int defaultValue, String suffix) {
        addDivider(card);

        final Context context = getContext();
        final String stored = Prefs.getCoreSetting(context, section, key, Integer.toString(defaultValue));
        int value = defaultValue;
        try {
            value = Math.round(Float.parseFloat(stored));
        } catch (NumberFormatException ignored) {
        }
        value = Math.max(min, Math.min(max, value));

        return addSeekRow(card, getResources().getString(titleRes), min, max, value, suffix,
                          newValue -> Prefs.setCoreSetting(context, section, key, Integer.toString(newValue)));
    }

    private void addCoreSelectRow(LinearLayout card, int titleRes, String section, String key, String[] values,
                                  String[] labels, String defaultValue, boolean first) {
        if (!first)
            addDivider(card);

        final Context context = getContext();
        final String current = Prefs.getCoreSetting(context, section, key, defaultValue);
        int selected = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(current)) {
                selected = i;
                break;
            }
        }

        addSelectRow(card, getResources().getString(titleRes), labels, selected,
                     index -> Prefs.setCoreSetting(context, section, key, values[index]));
    }

    /** A settings row whose value opens a single-choice list. */
    private void addSelectRow(LinearLayout card, String title, String[] options, int selected,
                              IntConsumer onChange) {
        final Context context = getContext();
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(context, 10), 0, Ui.dp(context, 10));
        row.setClickable(true);
        row.setFocusable(true);

        final LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(context, title, 15.0f, Ui.TEXT, false));
        final TextView valueView = Ui.text(context, options[selected], 12.0f, Ui.TEXT_SECONDARY, false);
        texts.addView(valueView);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        row.addView(Ui.text(context, "\u203A", 20.0f, Ui.TEXT_SECONDARY, false));

        final int[] selectedIndex = {selected};
        row.setOnClickListener(v -> new AlertDialog.Builder(context)
                                        .setTitle(title)
                                        .setSingleChoiceItems(options, selectedIndex[0], (dialog, which) -> {
                                            selectedIndex[0] = which;
                                            valueView.setText(options[which]);
                                            onChange.accept(which);
                                            dialog.dismiss();
                                        })
                                        .setNegativeButton(android.R.string.cancel, null)
                                        .show());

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
