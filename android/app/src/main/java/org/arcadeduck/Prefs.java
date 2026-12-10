// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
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

    public static int getVolume(Context context) {
        return get(context).getInt("volume", DEFAULT_VOLUME);
    }

    public static void setVolume(Context context, int value) {
        get(context).edit().putInt("volume", value).apply();
    }

    public static boolean getMuted(Context context) {
        return get(context).getBoolean("muted", false);
    }

    public static void setMuted(Context context, boolean value) {
        get(context).edit().putBoolean("muted", value).apply();
    }

    public static final int RENDERER_OPENGL = 0;
    public static final int RENDERER_VULKAN = 1;
    public static final int RENDERER_SOFTWARE = 2;

    /** GPU renderer for the next boot; migrates the old software-renderer boolean. */
    public static int getRenderer(Context context) {
        final SharedPreferences prefs = get(context);
        if (prefs.contains("renderer"))
            return prefs.getInt("renderer", RENDERER_OPENGL);
        return prefs.getBoolean("software_renderer", false) ? RENDERER_SOFTWARE : RENDERER_OPENGL;
    }

    public static void setRenderer(Context context, int value) {
        get(context).edit().putInt("renderer", value).remove("software_renderer").apply();
    }

    public static int getResolutionScale(Context context) {
        return get(context).getInt("resolution_scale", DEFAULT_RESOLUTION_SCALE);
    }

    public static void setResolutionScale(Context context, int value) {
        get(context).edit().putInt("resolution_scale", value).apply();
    }

    /** Picture aspect: 0 = 4:3, 1 = 16:9, 2 = fill the window. */
    public static int getAspectRatio(Context context) {
        return get(context).getInt("aspect_ratio", 0);
    }

    public static void setAspectRatio(Context context, int value) {
        get(context).edit().putInt("aspect_ratio", value).apply();
    }

    public static int getTouchScale(Context context) {
        return get(context).getInt("touch_scale", DEFAULT_TOUCH_SCALE);
    }

    public static void setTouchScale(Context context, int value) {
        get(context).edit().putInt("touch_scale", value).apply();
    }

    public static int getTouchAlpha(Context context) {
        return get(context).getInt("touch_alpha", DEFAULT_TOUCH_ALPHA);
    }

    public static void setTouchAlpha(Context context, int value) {
        get(context).edit().putInt("touch_alpha", value).apply();
    }

    public static boolean getPauseOnBackground(Context context) {
        return get(context).getBoolean("pause_on_background", true);
    }

    public static void setPauseOnBackground(Context context, boolean value) {
        get(context).edit().putBoolean("pause_on_background", value).apply();
    }

    /** Whether touch controls and the Taiko drum vibrate. */
    public static boolean getHaptics(Context context) {
        return get(context).getBoolean("haptics", true);
    }

    public static void setHaptics(Context context, boolean value) {
        get(context).edit().putBoolean("haptics", value).apply();
    }

    /** Touch light gun long-press modes. */
    public static final int LIGHTGUN_LONG_PRESS_OFF = 0;
    public static final int LIGHTGUN_LONG_PRESS_HOLD = 1;
    public static final int LIGHTGUN_LONG_PRESS_LATCH = 2;

    public static int getLightgunLongPressMode(Context context) {
        final SharedPreferences prefs = get(context);
        if (prefs.contains("lightgun_long_press_mode"))
            return prefs.getInt("lightgun_long_press_mode", LIGHTGUN_LONG_PRESS_HOLD);

        // Migrate the old boolean: it was enabled and last behaved as a latch.
        return prefs.getBoolean("lightgun_long_press", true) ? LIGHTGUN_LONG_PRESS_LATCH : LIGHTGUN_LONG_PRESS_OFF;
    }

    public static void setLightgunLongPressMode(Context context, int value) {
        get(context).edit().putInt("lightgun_long_press_mode", value).remove("lightgun_long_press").apply();
    }

    /** Touch light gun: aiming at the bottom of the screen reloads. */
    public static boolean getLightgunBottomReload(Context context) {
        return get(context).getBoolean("lightgun_bottom_reload", true);
    }

    public static void setLightgunBottomReload(Context context, boolean value) {
        get(context).edit().putBoolean("lightgun_bottom_reload", value).apply();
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

    /** Raw core setting, stored as "core.<section>/<key>". */
    public static String getCoreSetting(Context context, String section, String key, String defaultValue) {
        return get(context).getString(CORE_SETTING_PREFIX + section + "/" + key, defaultValue);
    }

    public static void setCoreSetting(Context context, String section, String key, String value) {
        get(context).edit().putString(CORE_SETTING_PREFIX + section + "/" + key, value).apply();
    }

    /** All core settings as "section/key\tvalue" records for the native layer. */
    public static String[] getCoreSettingRecords(Context context) {
        final Map<String, ?> values = get(context).getAll();
        final List<String> records = new ArrayList<>();
        for (Map.Entry<String, ?> entry : values.entrySet()) {
            if (!entry.getKey().startsWith(CORE_SETTING_PREFIX) || !(entry.getValue() instanceof String))
                continue;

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
        return get(context).getInt("pad_mode", PAD_MODE_AUTO);
    }

    public static void setPadMode(Context context, int value) {
        get(context).edit().putInt("pad_mode", value).apply();
    }

    /** Whether the left stick also presses the digital D-pad (useful for D-pad-only games). */
    public static boolean getStickAsDPad(Context context) {
        return get(context).getBoolean("stick_as_dpad", false);
    }

    public static void setStickAsDPad(Context context, boolean value) {
        get(context).edit().putBoolean("stick_as_dpad", value).apply();
    }

    /** Memory card image file name for controller slot 1 or 2, or null if the slot is empty. */
    public static String getMemoryCard(Context context, int slot) {
        return get(context).getString("memory_card_" + slot, null);
    }

    public static void setMemoryCard(Context context, int slot, String value) {
        final SharedPreferences.Editor editor = get(context).edit();
        if (value == null || value.isEmpty())
            editor.remove("memory_card_" + slot);
        else
            editor.putString("memory_card_" + slot, value);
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
    public static String getTouchLayout(Context context, String gameId, boolean landscape) {
        final SharedPreferences prefs = get(context);
        if (gameId != null && !gameId.isEmpty()) {
            final String value = prefs.getString(layoutKey(gameId, landscape), null);
            if (value != null)
                return value;
        }
        return prefs.getString(landscape ? "touch_layout_landscape" : "touch_layout", null);
    }

    public static void setTouchLayout(Context context, String gameId, boolean landscape, String value) {
        get(context).edit().putString(layoutKey(gameId, landscape), value).apply();
    }

    /** Controller preset for a game (TouchControlsView.CONTROLLER_*), or -1 for a custom layout. */
    public static int getControllerPreset(Context context, String gameId) {
        if (gameId == null || gameId.isEmpty())
            return -1;
        return get(context).getInt("controller_preset_" + sanitizeKey(gameId), -1);
    }

    public static void setControllerPreset(Context context, String gameId, int value) {
        if (gameId == null || gameId.isEmpty())
            return;
        get(context).edit().putInt("controller_preset_" + sanitizeKey(gameId), value).apply();
    }
}
