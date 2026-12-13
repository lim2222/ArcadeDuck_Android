// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Per-game INI overrides, stored in the application folder's gamesettings directory.
 * Core settings keep their real section/key; Android-only settings live in [Android].
 */
public final class GameSettingsStore {
    private static final String TAG = "GameSettings";
    private static final String ANDROID_SECTION = "Android";

    private GameSettingsStore() {}

    private static File getDataRoot(Context context) {
        final String appFolder = Prefs.getApplicationFolder(context);
        return (appFolder != null && !appFolder.isEmpty()) ? new File(appFolder) : context.getFilesDir();
    }

    public static File getDirectory(Context context) {
        return new File(getDataRoot(context), "gamesettings");
    }

    public static File getFile(Context context, String gameId) {
        String name = gameId.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 160)
            name = name.substring(0, 140) + "_" + Integer.toHexString(gameId.hashCode());
        return new File(getDirectory(context), name + ".ini");
    }

    /** Older PS1 builds keyed the INI by the disc file name instead of the full path. */
    private static String[] getLegacyIds(String gameId) {
        if (gameId == null || !gameId.startsWith("ps1:"))
            return new String[0];

        final int slash = Math.max(gameId.lastIndexOf('/'), gameId.lastIndexOf('\\'));
        if (slash < 0 || (slash + 1) >= gameId.length())
            return new String[0];

        final String filename = gameId.substring(slash + 1);
        final String withExtension = "ps1:" + filename;
        final int dot = filename.lastIndexOf('.');
        if (dot > 0) {
            final String withoutExtension = "ps1:" + filename.substring(0, dot);
            if (!withoutExtension.equals(withExtension))
                return new String[]{withoutExtension, withExtension};
        }
        return new String[]{withExtension};
    }

    public static Map<String, String> load(Context context, String gameId) {
        final Map<String, String> values = new HashMap<>();
        // Oldest keys first, then the current full-path file wins.
        for (String legacy : getLegacyIds(gameId))
            values.putAll(loadFile(getFile(context, legacy)));
        values.putAll(loadFile(getFile(context, gameId)));
        return values;
    }

    private static Map<String, String> loadFile(File file) {
        final Map<String, String> values = new HashMap<>();
        if (!file.isFile())
            return values;

        try (BufferedReader reader =
                 new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String section = "";
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith(";") || line.startsWith("#"))
                    continue;

                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length() - 1).trim();
                    continue;
                }

                final int equals = line.indexOf('=');
                if (equals <= 0)
                    continue;

                final String key = line.substring(0, equals).trim();
                final String value = line.substring(equals + 1).trim();
                values.put(ANDROID_SECTION.equals(section) ? key : ("core." + section + "/" + key), value);
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed to read " + file, e);
        }
        return values;
    }

    public static boolean save(Context context, String gameId, Map<String, String> values) {
        return writeFile(getFile(context, gameId), values);
    }

    /** Removes matching keys from every INI variant for this game (legacy names and full path). */
    public static void removeKeys(Context context, String gameId, String prefix) {
        for (String id : getAllIds(gameId)) {
            final File file = getFile(context, id);
            if (!file.isFile())
                continue;

            final Map<String, String> values = loadFile(file);
            if (values.keySet().removeIf(key -> key.startsWith(prefix)))
                writeFile(file, values);
        }
    }

    private static String[] getAllIds(String gameId) {
        final String[] legacy = getLegacyIds(gameId);
        final String[] ids = new String[legacy.length + 1];
        System.arraycopy(legacy, 0, ids, 0, legacy.length);
        ids[legacy.length] = gameId;
        return ids;
    }

    private static boolean writeFile(File file, Map<String, String> values) {
        final File directory = file.getParentFile();
        if (directory != null && !directory.isDirectory() && !directory.mkdirs()) {
            Log.w(TAG, "Failed to create " + directory);
            return false;
        }

        final TreeMap<String, TreeMap<String, String>> sections = new TreeMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String section;
            String key;
            if (entry.getKey().startsWith("core.")) {
                final String path = entry.getKey().substring("core.".length());
                final int slash = path.indexOf('/');
                if (slash <= 0)
                    continue;
                section = path.substring(0, slash);
                key = path.substring(slash + 1);
            } else {
                section = ANDROID_SECTION;
                key = entry.getKey();
            }
            sections.computeIfAbsent(section, k -> new TreeMap<>()).put(key, entry.getValue());
        }

        final File temporary = new File(directory, file.getName() + ".tmp");
        try (BufferedWriter writer =
                 new BufferedWriter(new OutputStreamWriter(new FileOutputStream(temporary), StandardCharsets.UTF_8))) {
            for (Map.Entry<String, TreeMap<String, String>> section : sections.entrySet()) {
                writer.write('[');
                writer.write(section.getKey());
                writer.write("]\n");
                for (Map.Entry<String, String> entry : section.getValue().entrySet()) {
                    writer.write(entry.getKey());
                    writer.write('=');
                    writer.write(entry.getValue());
                    writer.write('\n');
                }
                writer.write('\n');
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed to write " + temporary, e);
            //noinspection ResultOfMethodCallIgnored
            temporary.delete();
            return false;
        }

        if (!temporary.renameTo(file)) {
            Log.w(TAG, "Failed to replace " + file);
            //noinspection ResultOfMethodCallIgnored
            temporary.delete();
            return false;
        }
        return true;
    }
}
