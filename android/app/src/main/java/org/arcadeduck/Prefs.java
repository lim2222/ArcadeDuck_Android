// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Persisted Android frontend settings. */
public final class Prefs {
    private static final String NAME = "arcadeduck";

    public static final int DEFAULT_VOLUME = 100;
    public static final int DEFAULT_RESOLUTION_SCALE = 1;
    public static final int DEFAULT_TOUCH_SCALE = 100;
    public static final int DEFAULT_TOUCH_ALPHA = 100;

    private Prefs() {}

    private static SharedPreferences get(Context context) {
        return context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    // Per-game settings: while a game is running (or its settings are being edited), these
    // values shadow the global preferences. They are saved as an INI under gamesettings/.
    private static Map<String, String> sOverrides;
    private static boolean sEditingOverrides;

    public static void beginOverrideSession(Map<String, String> initial) {
        sOverrides = new HashMap<>(initial);
        sEditingOverrides = true;
    }

    /** Ends editing and returns the values to save. */
    public static Map<String, String> endOverrideSession() {
        final Map<String, String> result = (sOverrides != null) ? new HashMap<>(sOverrides) : new HashMap<>();
        sOverrides = null;
        sEditingOverrides = false;
        return result;
    }

    /** Applies saved per-game values for the running game. */
    public static void loadOverrides(Map<String, String> values) {
        sOverrides = (values != null && !values.isEmpty()) ? new HashMap<>(values) : null;
        sEditingOverrides = false;
    }

    public static void clearOverrides() {
        sOverrides = null;
        sEditingOverrides = false;
    }

    private static String getOverride(String key) {
        return (sOverrides != null) ? sOverrides.get(key) : null;
    }

    /** True if a per-game override is loaded for this key. */
    public static boolean hasOverride(String key) {
        return sOverrides != null && sOverrides.containsKey(key);
    }

    private static Integer getOverrideInt(String key) {
        final String value = getOverride(key);
        if (value == null)
            return null;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Boolean getOverrideBool(String key) {
        final String value = getOverride(key);
        return (value != null) ? Boolean.valueOf(value) : null;
    }

    public static int getVolume(Context context) {
        final Integer value = getOverrideInt("volume");
        return (value != null) ? value : get(context).getInt("volume", DEFAULT_VOLUME);
    }

    public static void setVolume(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("volume", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("volume", value).apply();
    }

    public static boolean getMuted(Context context) {
        final Boolean value = getOverrideBool("muted");
        return (value != null) ? value : get(context).getBoolean("muted", false);
    }

    public static void setMuted(Context context, boolean value) {
        if (sEditingOverrides) {
            sOverrides.put("muted", Boolean.toString(value));
            return;
        }
        get(context).edit().putBoolean("muted", value).apply();
    }

    public static final int RENDERER_OPENGL = 0;
    public static final int RENDERER_VULKAN = 1;
    public static final int RENDERER_SOFTWARE = 2;
    public static final int RENDERER_VULKAN_CUSTOM = 3;

    /** Selected custom Vulkan driver folder under drivers/, or null for the system driver. */
    public static String getCustomDriverFolder(Context context) {
        final String override = getOverride("custom_driver_folder");
        return (override != null) ? (override.isEmpty() ? null : override) :
                                    get(context).getString("custom_driver_folder", null);
    }

    public static void setCustomDriverFolder(Context context, String value) {
        if (sEditingOverrides) {
            sOverrides.put("custom_driver_folder", (value != null) ? value : "");
            return;
        }
        if (value == null || value.isEmpty())
            get(context).edit().remove("custom_driver_folder").apply();
        else
            get(context).edit().putString("custom_driver_folder", value).apply();
    }

    /** GPU renderer for the next boot; migrates the old software-renderer boolean. */
    public static int getRenderer(Context context) {
        final Integer override = getOverrideInt("renderer");
        if (override != null)
            return (override == RENDERER_VULKAN_CUSTOM) ? RENDERER_VULKAN : override;

        final SharedPreferences prefs = get(context);
        if (prefs.contains("renderer")) {
            final int value = prefs.getInt("renderer", RENDERER_OPENGL);
            // Older builds exposed a separate "Vulkan (Custom)" choice.
            return (value == RENDERER_VULKAN_CUSTOM) ? RENDERER_VULKAN : value;
        }
        return prefs.getBoolean("software_renderer", false) ? RENDERER_SOFTWARE : RENDERER_OPENGL;
    }

    public static void setRenderer(Context context, int value) {
        if (value == RENDERER_VULKAN_CUSTOM)
            value = RENDERER_VULKAN;
        if (sEditingOverrides) {
            sOverrides.put("renderer", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("renderer", value).remove("software_renderer").apply();
    }

    public static int getResolutionScale(Context context) {
        final Integer override = getOverrideInt("resolution_scale");
        return (override != null) ? override : get(context).getInt("resolution_scale", DEFAULT_RESOLUTION_SCALE);
    }

    public static void setResolutionScale(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("resolution_scale", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("resolution_scale", value).apply();
    }

    /** Picture aspect: 0 = 4:3, 1 = 16:9, 2 = fill the window. */
    public static int getAspectRatio(Context context) {
        final Integer override = getOverrideInt("aspect_ratio");
        return (override != null) ? override : get(context).getInt("aspect_ratio", 0);
    }

    public static void setAspectRatio(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("aspect_ratio", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("aspect_ratio", value).apply();
    }

    /** Touch-scale key for one orientation; portrait and landscape are sized separately. */
    public static String touchScaleKey(boolean landscape) {
        return landscape ? "touch_scale_landscape" : "touch_scale_portrait";
    }

    private static boolean isLandscape(Context context) {
        return context.getResources().getConfiguration().orientation ==
               android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    /**
     * Touch control size for the current orientation. An orientation-specific value
     * (per-game override first, then global) wins; the shared legacy touch_scale
     * value applies to both orientations until one of them is set separately.
     */
    public static int getTouchScale(Context context) {
        final String key = touchScaleKey(isLandscape(context));
        final Integer override = getOverrideInt(key);
        if (override != null)
            return override;

        final SharedPreferences prefs = get(context);
        if (prefs.contains(key))
            return prefs.getInt(key, DEFAULT_TOUCH_SCALE);

        final Integer legacyOverride = getOverrideInt("touch_scale");
        return (legacyOverride != null) ? legacyOverride : prefs.getInt("touch_scale", DEFAULT_TOUCH_SCALE);
    }

    public static void setTouchScale(Context context, int value) {
        final String key = touchScaleKey(isLandscape(context));
        if (sEditingOverrides) {
            sOverrides.put(key, Integer.toString(value));
            return;
        }
        get(context).edit().putInt(key, value).apply();
    }

    public static int getTouchAlpha(Context context) {
        final Integer override = getOverrideInt("touch_alpha");
        return (override != null) ? override : get(context).getInt("touch_alpha", DEFAULT_TOUCH_ALPHA);
    }

    public static void setTouchAlpha(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("touch_alpha", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("touch_alpha", value).apply();
    }

    /** Seconds without input before the touch overlay hides; 0 keeps it visible. */
    public static int getTouchAutoHideSeconds(Context context) {
        final Integer override = getOverrideInt("touch_auto_hide");
        return (override != null) ? override : get(context).getInt("touch_auto_hide", 0);
    }

    public static void setTouchAutoHideSeconds(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("touch_auto_hide", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("touch_auto_hide", value).apply();
    }

    public static boolean getPauseOnBackground(Context context) {
        final Boolean override = getOverrideBool("pause_on_background");
        return (override != null) ? override : get(context).getBoolean("pause_on_background", true);
    }

    public static void setPauseOnBackground(Context context, boolean value) {
        if (sEditingOverrides) {
            sOverrides.put("pause_on_background", Boolean.toString(value));
            return;
        }
        get(context).edit().putBoolean("pause_on_background", value).apply();
    }

    /** Whether touch controls and the Taiko drum vibrate. */
    public static boolean getHaptics(Context context) {
        final Boolean override = getOverrideBool("haptics");
        return (override != null) ? override : get(context).getBoolean("haptics", true);
    }

    public static void setHaptics(Context context, boolean value) {
        if (sEditingOverrides) {
            sOverrides.put("haptics", Boolean.toString(value));
            return;
        }
        get(context).edit().putBoolean("haptics", value).apply();
    }

    /** Remote Play host. */
    public static boolean getRemotePlayEnabled(Context context) {
        return get(context).getBoolean("remote_play_enabled", false);
    }

    public static void setRemotePlayEnabled(Context context, boolean value) {
        get(context).edit().putBoolean("remote_play_enabled", value).apply();
    }

    public static int getRemotePlayPort(Context context) {
        return get(context).getInt("remote_play_port", 38434);
    }

    public static int getRemotePlayBitrate(Context context) {
        return get(context).getInt("remote_play_bitrate", 5_000_000);
    }

    public static void setRemotePlayBitrate(Context context, int value) {
        get(context).edit().putInt("remote_play_bitrate", value).apply();
    }

    public static int getRemotePlayMaxDimension(Context context) {
        return get(context).getInt("remote_play_max_dimension", 1280);
    }

    public static void setRemotePlayMaxDimension(Context context, int value) {
        get(context).edit().putInt("remote_play_max_dimension", value).apply();
    }

    public static boolean getRemotePlayStats(Context context) {
        return get(context).getBoolean("remote_play_stats", false);
    }

    public static void setRemotePlayStats(Context context, boolean value) {
        get(context).edit().putBoolean("remote_play_stats", value).apply();
    }

    /** OSD visibility and corner. */
    public static final int OSD_POSITION_TOP_LEFT = 0;
    public static final int OSD_POSITION_TOP_RIGHT = 1;

    /** Whether the touch overlay controls player 2. */
    public static boolean getPlayAsP2(Context context) {
        final Boolean override = getOverrideBool("play_as_p2");
        return (override != null) ? override : get(context).getBoolean("play_as_p2", false);
    }

    public static void setPlayAsP2(Context context, boolean value) {
        if (sEditingOverrides) {
            sOverrides.put("play_as_p2", Boolean.toString(value));
            return;
        }
        get(context).edit().putBoolean("play_as_p2", value).apply();
        if (sOverrides != null)
            sOverrides.put("play_as_p2", Boolean.toString(value));
    }

    /** Which physical controller port the mapping screen edits (1 or 2). */
    public static int getMappingPort(Context context) {
        return get(context).getInt("mapping_port", 1);
    }

    public static void setMappingPort(Context context, int value) {
        get(context).edit().putInt("mapping_port", value).apply();
    }

    /** Key code that opens the in-game menu, or -1. */
    public static int getMenuButtonKeycode(Context context) {
        final Integer override = getOverrideInt("menu_button_keycode");
        return (override != null) ? override : get(context).getInt("menu_button_keycode", -1);
    }

    public static void setMenuButtonKeycode(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("menu_button_keycode", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("menu_button_keycode", value).apply();
        if (sOverrides != null)
            sOverrides.put("menu_button_keycode", Integer.toString(value));
    }

    // OSD visibility is a frontend-wide toggle (the in-game menu switch), not a per-game setting.
    public static boolean getOsdEnabled(Context context) {
        return get(context).getBoolean("osd_enabled", true);
    }

    public static void setOsdEnabled(Context context, boolean value) {
        get(context).edit().putBoolean("osd_enabled", value).apply();
    }

    public static int getOsdPosition(Context context) {
        final Integer override = getOverrideInt("osd_position");
        return (override != null) ? override : get(context).getInt("osd_position", OSD_POSITION_TOP_LEFT);
    }

    public static void setOsdPosition(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("osd_position", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("osd_position", value).apply();
        if (sOverrides != null)
            sOverrides.put("osd_position", Integer.toString(value));
    }

    /** Touch light gun long-press modes. */
    public static final int LIGHTGUN_LONG_PRESS_OFF = 0;
    public static final int LIGHTGUN_LONG_PRESS_HOLD = 1;
    public static final int LIGHTGUN_LONG_PRESS_LATCH = 2;

    public static int getLightgunLongPressMode(Context context) {
        final Integer override = getOverrideInt("lightgun_long_press_mode");
        if (override != null)
            return override;

        final SharedPreferences prefs = get(context);
        if (prefs.contains("lightgun_long_press_mode"))
            return prefs.getInt("lightgun_long_press_mode", LIGHTGUN_LONG_PRESS_HOLD);

        // Migrate the old boolean: it was enabled and last behaved as a latch.
        return prefs.getBoolean("lightgun_long_press", true) ? LIGHTGUN_LONG_PRESS_LATCH : LIGHTGUN_LONG_PRESS_OFF;
    }

    public static void setLightgunLongPressMode(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("lightgun_long_press_mode", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("lightgun_long_press_mode", value).remove("lightgun_long_press").apply();
    }

    /** Touch light gun: aiming at the bottom of the screen reloads. */
    public static boolean getLightgunBottomReload(Context context) {
        final Boolean override = getOverrideBool("lightgun_bottom_reload");
        return (override != null) ? override : get(context).getBoolean("lightgun_bottom_reload", true);
    }

    public static void setLightgunBottomReload(Context context, boolean value) {
        if (sEditingOverrides) {
            sOverrides.put("lightgun_bottom_reload", Boolean.toString(value));
            return;
        }
        get(context).edit().putBoolean("lightgun_bottom_reload", value).apply();
    }

    /**
     * Selected touch-button skin folder under button_skins/, or null for the default skin.
     * A per-game override shadows the global choice; an empty override means this game
     * explicitly uses the default skin.
     */
    public static String getButtonSkinFolder(Context context) {
        final String override = getOverride("button_skin_folder");
        return (override != null) ? (override.isEmpty() ? null : override) :
                                    get(context).getString("button_skin_folder", null);
    }

    public static void setButtonSkinFolder(Context context, String value) {
        if (sEditingOverrides) {
            sOverrides.put("button_skin_folder", (value != null) ? value : "");
            return;
        }
        if (value == null || value.isEmpty())
            get(context).edit().remove("button_skin_folder").apply();
        else
            get(context).edit().putString("button_skin_folder", value).apply();
    }

    /**
     * Selected background (bezel) image for one orientation: the file name under
     * backgrounds/, or null for none. Portrait and landscape are chosen separately;
     * until an orientation has its own choice, the shared legacy choice applies to both.
     * A per-game override shadows the global choice; an empty value means that
     * orientation explicitly uses no background.
     */
    public static String getBackgroundImage(Context context, boolean landscape) {
        final String key = backgroundKey(landscape);
        final String override = getOverride(key);
        if (override != null)
            return override.isEmpty() ? null : override;

        final SharedPreferences prefs = get(context);
        if (prefs.contains(key)) {
            final String value = prefs.getString(key, null);
            return (value == null || value.isEmpty()) ? null : value;
        }

        final String legacyOverride = getOverride("background_image");
        return (legacyOverride != null) ? (legacyOverride.isEmpty() ? null : legacyOverride) :
                                          prefs.getString("background_image", null);
    }

    public static void setBackgroundImage(Context context, boolean landscape, String value) {
        final String key = backgroundKey(landscape);
        if (sEditingOverrides) {
            sOverrides.put(key, (value != null) ? value : "");
            return;
        }
        // Store an explicit empty value instead of removing the key, so the legacy
        // shared choice does not reappear for this orientation.
        get(context).edit().putString(key, (value != null) ? value : "").apply();
    }

    private static String backgroundKey(boolean landscape) {
        return landscape ? "background_landscape" : "background_portrait";
    }

    /** Folder scanned for ROMs, or null if none was chosen yet. */
    public static String getRomFolder(Context context) {
        return get(context).getString("rom_folder", null);
    }

    public static void setRomFolder(Context context, String value) {
        get(context).edit().putString("rom_folder", value).remove("rom_tree").apply();
    }

    /** First-run setup state. */
    public static boolean isSetupCompleted(Context context) {
        return get(context).getBoolean("setup_completed", false);
    }

    public static void setSetupCompleted(Context context, boolean value) {
        get(context).edit().putBoolean("setup_completed", value).apply();
    }

    /** Application data folder; null means the app's default files directory. */
    public static String getApplicationFolder(Context context) {
        return get(context).getString("application_folder", null);
    }

    public static void setApplicationFolder(Context context, String value) {
        get(context).edit().putString("application_folder", value).apply();
    }

    /** Folder holding the PS1 BIOS images (also used as the arcade BIOS folder). */
    public static String getBiosFolder(Context context) {
        return get(context).getString("bios_folder", null);
    }

    public static void setBiosFolder(Context context, String value) {
        get(context).edit().putString("bios_folder", value).apply();
    }

    /** Selected PS1 BIOS image (file name inside the BIOS folder) and its console region. */
    public static String getBiosImageName(Context context) {
        return get(context).getString("bios_image_name", null);
    }

    public static int getBiosImageRegion(Context context) {
        return get(context).getInt("bios_image_region", 2);
    }

    public static void setBiosImage(Context context, String name, int region) {
        get(context).edit().putString("bios_image_name", name).putInt("bios_image_region", region).apply();
    }

    private static final String CORE_SETTING_PREFIX = "core.";

    /** The rendering options exposed in Settings > Rendering. */
    private static final String[] RENDERING_SETTING_KEYS = {
        "core.GPU/TextureFilter",          "core.GPU/SpriteTextureFilter",
        "core.GPU/DownsampleMode",         "core.GPU/Multisamples",
        "core.GPU/LineDetectMode",         "core.GPU/TrueColor",
        "core.GPU/Debanding",              "core.GPU/ScaledDithering",
        "core.GPU/WidescreenHack",         "core.GPU/PGXPEnable",
        "core.GPU/PGXPTextureCorrection",  "core.GPU/PGXPCulling",
        "core.GPU/PGXPPreserveProjFP",     "core.GPU/PGXPDepthBuffer",
        "core.GPU/ForceRoundTextureCoordinates", "core.GPU/AccurateBlending",
        "core.GPU/ChromaSmoothing24Bit",   "core.GPU/DisableInterlacing",
        "core.GPU/ForceNTSCTimings",       "core.GPU/UseThread",
        "core.GPU/ThreadedPresentation",   "core.GPU/UseSoftwareRendererForReadbacks",
        "core.Display/DeinterlacingMode",  "core.Display/CropMode",
        "core.Display/Scaling",           "core.Display/Force4_3For24Bit",
        "core.Display/StretchVertically", "core.Display/DisableMailboxPresentation",
    };

    /** Restores the default value of every Rendering option (or drops its per-game override). */
    public static void resetRenderingSettings(Context context) {
        if (sEditingOverrides) {
            for (String key : RENDERING_SETTING_KEYS)
                sOverrides.remove(key);
            return;
        }

        final SharedPreferences.Editor editor = get(context).edit();
        for (String key : RENDERING_SETTING_KEYS) {
            editor.remove(key);
            if (sOverrides != null)
                sOverrides.remove(key);
        }
        editor.apply();
    }

    /** Raw core setting, stored as "core.<section>/<key>". */
    public static String getCoreSetting(Context context, String section, String key, String defaultValue) {
        final String full_key = CORE_SETTING_PREFIX + section + "/" + key;
        final String override = getOverride(full_key);
        return (override != null) ? override : get(context).getString(full_key, defaultValue);
    }

    public static void setCoreSetting(Context context, String section, String key, String value) {
        final String full_key = CORE_SETTING_PREFIX + section + "/" + key;
        if (sEditingOverrides) {
            sOverrides.put(full_key, value);
            return;
        }
        get(context).edit().putString(full_key, value).apply();
    }

    /** Removes every stored value for a core settings section (or its per-game overrides). */
    public static void clearCoreSection(Context context, String section) {
        final String prefix = CORE_SETTING_PREFIX + section + "/";
        if (sEditingOverrides) {
            sOverrides.keySet().removeIf(key -> key.startsWith(prefix));
            return;
        }

        final SharedPreferences.Editor editor = get(context).edit();
        for (String key : get(context).getAll().keySet()) {
            if (key.startsWith(prefix))
                editor.remove(key);
        }
        editor.apply();
        if (sOverrides != null)
            sOverrides.keySet().removeIf(key -> key.startsWith(prefix));
    }

    /** All core settings as "section/key\tvalue" records for the native layer. */
    public static String[] getCoreSettingRecords(Context context) {
        final Map<String, String> merged = new HashMap<>();
        for (Map.Entry<String, ?> entry : get(context).getAll().entrySet()) {
            if (entry.getKey().startsWith(CORE_SETTING_PREFIX) && entry.getValue() instanceof String)
                merged.put(entry.getKey(), (String) entry.getValue());
        }
        if (sOverrides != null) {
            for (Map.Entry<String, String> entry : sOverrides.entrySet()) {
                if (entry.getKey().startsWith(CORE_SETTING_PREFIX))
                    merged.put(entry.getKey(), entry.getValue());
            }
        }

        final List<String> records = new ArrayList<>();
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            final String path = entry.getKey().substring(CORE_SETTING_PREFIX.length());
            final int slash = path.indexOf('/');
            if (slash <= 0)
                continue;
            records.add(path + "\t" + entry.getValue());
        }
        return records.toArray(new String[0]);
    }

    /** PS1 pad type: let the game negotiate, force a digital pad, or force a DualShock. */
    public static final int PAD_MODE_AUTO = 0;
    public static final int PAD_MODE_DIGITAL = 1;
    public static final int PAD_MODE_ANALOG = 2;

    public static int getPadMode(Context context) {
        final Integer override = getOverrideInt("pad_mode");
        return (override != null) ? override : get(context).getInt("pad_mode", PAD_MODE_AUTO);
    }

    public static void setPadMode(Context context, int value) {
        if (sEditingOverrides) {
            sOverrides.put("pad_mode", Integer.toString(value));
            return;
        }
        get(context).edit().putInt("pad_mode", value).apply();
    }

    /** Whether the left stick also presses the digital D-pad (useful for D-pad-only games). */
    public static boolean getStickAsDPad(Context context) {
        final Boolean override = getOverrideBool("stick_as_dpad");
        return (override != null) ? override : get(context).getBoolean("stick_as_dpad", false);
    }

    public static void setStickAsDPad(Context context, boolean value) {
        if (sEditingOverrides) {
            sOverrides.put("stick_as_dpad", Boolean.toString(value));
            return;
        }
        get(context).edit().putBoolean("stick_as_dpad", value).apply();
    }

    /** Memory card image file name for controller slot 1 or 2, or null if the slot is empty. */
    public static String getMemoryCard(Context context, int slot) {
        final String key = "memory_card_" + slot;
        final String override = getOverride(key);
        if (override != null)
            return override.isEmpty() ? null : override;
        return get(context).getString(key, null);
    }

    public static void setMemoryCard(Context context, int slot, String value) {
        final String key = "memory_card_" + slot;
        if (sEditingOverrides) {
            sOverrides.put(key, (value != null) ? value : "");
            return;
        }

        final SharedPreferences.Editor editor = get(context).edit();
        if (value == null || value.isEmpty())
            editor.remove(key);
        else
            editor.putString(key, value);
        editor.apply();
    }

    /** Second game folder, for PS1 games. */
    public static String getPs1Folder(Context context) {
        return get(context).getString("ps1_folder", null);
    }

    public static void setPs1Folder(Context context, String value) {
        get(context).edit().putString("ps1_folder", value).apply();
    }

    /** Tree URI saved by older builds, migrated to a plain folder path. */
    public static String getLegacyRomTree(Context context) {
        return get(context).getString("rom_tree", null);
    }

    private static String sanitizeKey(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String layoutKey(String gameId, boolean landscape) {
        final String sanitized = (gameId == null) ? "default" : sanitizeKey(gameId);
        return "touch_layout_" + sanitized + (landscape ? "_landscape" : "_portrait");
    }

    /**
     * Serialized touch layout for a game and orientation. Games without their own layout fall
     * back to the global layout saved by older builds.
     */
    /** Older PS1 builds keyed settings by the disc file name instead of its full path. */
    private static String ps1LegacyId(String gameId) {
        if (gameId == null || !gameId.startsWith("ps1:"))
            return null;

        final int slash = Math.max(gameId.lastIndexOf('/'), gameId.lastIndexOf('\\'));
        if (slash < 0)
            return null;

        final String legacy = "ps1:" + gameId.substring(slash + 1);
        return legacy.equals(gameId) ? null : legacy;
    }

    public static String getTouchLayout(Context context, String gameId, boolean landscape) {
        final SharedPreferences prefs = get(context);
        if (gameId != null && !gameId.isEmpty()) {
            final String legacy = ps1LegacyId(gameId);
            final String[] keys = (legacy != null) ? new String[]{layoutKey(gameId, landscape),
                                                                  layoutKey(legacy, landscape)} :
                                                     new String[]{layoutKey(gameId, landscape)};
            for (String key : keys) {
                final String override = getOverride(key);
                if (override != null)
                    return override.isEmpty() ? null : override;

                final String value = prefs.getString(key, null);
                if (value != null)
                    return value;
            }
        }

        final String default_key = layoutKey(null, landscape);
        final String default_override = getOverride(default_key);
        if (default_override != null)
            return default_override.isEmpty() ? null : default_override;

        final String default_value = prefs.getString(default_key, null);
        if (default_value != null)
            return default_value;

        final String fallback_key = landscape ? "touch_layout_landscape" : "touch_layout";
        final String override = getOverride(fallback_key);
        return (override != null) ? (override.isEmpty() ? null : override) : prefs.getString(fallback_key, null);
    }

    public static void setTouchLayout(Context context, String gameId, boolean landscape, String value) {
        final String key = layoutKey(gameId, landscape);
        if (sEditingOverrides) {
            sOverrides.put(key, (value != null) ? value : "");
            return;
        }

        get(context).edit().putString(key, value).apply();
        if (sOverrides != null)
            sOverrides.put(key, (value != null) ? value : "");
        recordGameSetting(context, gameId, key, value);
    }

    private static String screenRectKey(String gameId, boolean landscape) {
        final String sanitized = (gameId == null || gameId.isEmpty()) ? "default" : sanitizeKey(gameId);
        return "screen_rect_" + sanitized + (landscape ? "_landscape" : "_portrait");
    }

    /**
     * Custom game-screen rectangle for a game and orientation, normalized to the window
     * as {left, top, width, height}, or null when the default fitted rectangle applies.
     */
    public static float[] getScreenRect(Context context, String gameId, boolean landscape) {
        final String key = screenRectKey(gameId, landscape);
        final String override = getOverride(key);
        final String value = (override != null) ? override : get(context).getString(key, null);
        if (value == null || value.isEmpty())
            return null;

        try {
            final String[] fields = value.split(",");
            if (fields.length != 4)
                return null;
            final float[] rect = new float[4];
            for (int i = 0; i < 4; i++)
                rect[i] = Float.parseFloat(fields[i].trim());
            if (!(rect[2] > 0.0f) || !(rect[3] > 0.0f))
                return null;
            return rect;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Stores (or clears, with null) the custom screen rectangle for a game/orientation. */
    public static void setScreenRect(Context context, String gameId, boolean landscape, float[] rect) {
        final String key = screenRectKey(gameId, landscape);
        final String value = (rect == null) ? "" :
                             String.format(java.util.Locale.ROOT, "%.5f,%.5f,%.5f,%.5f",
                                           rect[0], rect[1], rect[2], rect[3]);
        if (sEditingOverrides) {
            sOverrides.put(key, value);
            return;
        }
        get(context).edit().putString(key, value).apply();
        if (sOverrides != null)
            sOverrides.put(key, value);
        recordGameSetting(context, gameId, key, value);
    }

    /** Controller preset for a game (TouchControlsView.CONTROLLER_*), or -1 for a custom layout. */
    public static int getControllerPreset(Context context, String gameId) {
        if (gameId == null || gameId.isEmpty())
            return -1;

        final SharedPreferences prefs = get(context);
        final String legacy = ps1LegacyId(gameId);
        final String[] keys = (legacy != null) ? new String[]{"controller_preset_" + sanitizeKey(gameId),
                                                             "controller_preset_" + sanitizeKey(legacy)} :
                                                new String[]{"controller_preset_" + sanitizeKey(gameId)};
        for (String key : keys) {
            final Integer override = getOverrideInt(key);
            if (override != null)
                return override;
            if (prefs.contains(key))
                return prefs.getInt(key, -1);
        }
        return -1;
    }

    public static void setControllerPreset(Context context, String gameId, int value) {
        if (gameId == null || gameId.isEmpty())
            return;

        final String key = "controller_preset_" + sanitizeKey(gameId);
        if (sEditingOverrides) {
            sOverrides.put(key, Integer.toString(value));
            return;
        }

        get(context).edit().putInt(key, value).apply();
        if (sOverrides != null)
            sOverrides.put(key, Integer.toString(value));
        recordGameSetting(context, gameId, key, Integer.toString(value));
    }

    /**
     * Writes a value into the running game's override map and its INI file, for settings
     * adjusted from the in-game menu while that game's overrides are loaded. Without
     * this, the menu writes only the global value and the loaded override shadows it,
     * so the menu control appears locked and the settings screen never sees the change.
     */
    public static void recordGameSettingValue(Context context, String gameId, String key, String value) {
        if (gameId == null || gameId.isEmpty())
            return;
        if (sOverrides != null)
            sOverrides.put(key, value);
        recordGameSetting(context, gameId, key, value);
    }

    /** Mirrors touch settings into the game's INI, so a layout can later become a default. */
    private static void recordGameSetting(Context context, String gameId, String key, String value) {
        if (gameId == null || gameId.isEmpty())
            return;

        final Map<String, String> values = GameSettingsStore.load(context, gameId);
        values.put(key, (value != null) ? value : "");
        GameSettingsStore.save(context, gameId, values);
    }
}
