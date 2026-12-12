// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Imports and enumerates libadrenotools driver packages under the application folder. */
public final class DriverStore {
    private static final String TAG = "DriverStore";
    private static final String META_FILE = "meta.json";

    private DriverStore() {}

    public static File getDirectory(Context context) {
        // Drivers are executable code: they must live in app-private storage, not on
        // external/shared storage (which is mounted noexec for the app).
        return new File(context.getFilesDir(), "drivers");
    }

    public static List<DriverInfo> list(Context context) {
        final File directory = getDirectory(context);
        final File[] children = directory.listFiles();
        if (children == null)
            return Collections.emptyList();

        final List<DriverInfo> drivers = new ArrayList<>();
        for (File child : children) {
            if (!child.isDirectory() || child.getName().startsWith("."))
                continue;
            final DriverInfo info = readInfo(child);
            if (info != null)
                drivers.add(info);
        }
        Collections.sort(drivers, (a, b) -> a.displayName().compareToIgnoreCase(b.displayName()));
        return drivers;
    }

    public static DriverInfo getSelected(Context context) {
        final String folder = Prefs.getCustomDriverFolder(context);
        if (folder == null || folder.isEmpty())
            return null;
        for (DriverInfo info : list(context)) {
            if (info.folder.equals(folder))
                return info;
        }
        return null;
    }

    private static DriverInfo readInfo(File directory) {
        final File meta = new File(directory, META_FILE);
        if (!meta.isFile())
            return null;

        try {
            final JSONObject json = new JSONObject(readText(meta));
            final String libraryName = json.optString("libraryName", "");
            final String name = json.optString("name", directory.getName());
            if (libraryName.isEmpty() || !new File(directory, libraryName).isFile())
                return null;

            return new DriverInfo(directory.getName(), name,
                                  json.optString("driverVersion", json.optString("packageVersion", "")),
                                  libraryName, json.optString("description", ""), json.optString("author", ""));
        } catch (Exception e) {
            Log.w(TAG, "Invalid driver metadata in " + directory, e);
            return null;
        }
    }

    private static String readText(File file) throws IOException {
        final StringBuilder sb = new StringBuilder();
        try (BufferedReader reader =
                 new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null)
                sb.append(line).append('\n');
        }
        return sb.toString();
    }

    /** Extracts and validates a driver zip. Throws with a user-readable message on failure. */
    public static DriverInfo importFromUri(Context context, Uri uri) throws Exception {
        final File directory = getDirectory(context);
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IOException("Cannot create " + directory);

        final File temporary = new File(directory, ".import");
        deleteRecursively(temporary);
        if (!temporary.mkdirs())
            throw new IOException("Cannot create " + temporary);

        try {
            final String root = temporary.getCanonicalPath() + File.separator;
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null)
                    throw new IOException("No stream");

                try (ZipInputStream zip = new ZipInputStream(input)) {
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        final String entryName = entry.getName().replace('\\', '/');
                        if (entryName.isEmpty())
                            continue;
                        if (entryName.startsWith("/") || entryName.contains("..") ||
                            entryName.matches("^[A-Za-z]:.*")) {
                            throw new IOException("Unsafe driver entry: " + entryName);
                        }

                        final File destination = new File(temporary, entryName);
                        if (!destination.getCanonicalPath().startsWith(root))
                            throw new IOException("Unsafe driver entry: " + entryName);

                        if (entry.isDirectory()) {
                            if (!destination.isDirectory() && !destination.mkdirs())
                                throw new IOException("Cannot create " + destination);
                            continue;
                        }

                        final File parent = destination.getParentFile();
                        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                            throw new IOException("Cannot create " + parent);

                        try (OutputStream output = new FileOutputStream(destination)) {
                            final byte[] buffer = new byte[32 * 1024];
                            int count;
                            while ((count = zip.read(buffer)) > 0)
                                output.write(buffer, 0, count);
                        }
                    }
                }
            }

            final File metaFile = new File(temporary, META_FILE);
            if (!metaFile.isFile())
                throw new IOException("The package has no meta.json.");

            final JSONObject meta = new JSONObject(readText(metaFile));
            final String name = meta.optString("name", "").trim();
            final String libraryName = meta.optString("libraryName", "").trim();
            if (name.isEmpty())
                throw new IOException("meta.json is missing the name field.");
            if (libraryName.isEmpty())
                throw new IOException("meta.json is missing the libraryName field.");

            final File library = new File(temporary, libraryName);
            if (!library.isFile())
                throw new IOException("meta.json names a library that is not in the package: " + libraryName);

            final int minApi = meta.optInt("minApi", 0);
            if (minApi > Build.VERSION.SDK_INT)
                throw new IOException("This driver needs Android API " + minApi + " or newer.");

            final String version = meta.optString("driverVersion", meta.optString("packageVersion", ""));
            String folderBase = sanitize(name);
            if (!version.isEmpty())
                folderBase += "_" + sanitize(version);

            File destination = new File(directory, folderBase);
            for (int suffix = 2; destination.exists(); suffix++)
                destination = new File(directory, folderBase + "_" + suffix);

            if (!temporary.renameTo(destination))
                throw new IOException("Cannot move the driver into " + destination);

            final DriverInfo info = readInfo(destination);
            if (info == null)
                throw new IOException("The imported driver is incomplete.");
            return info;
        } finally {
            deleteRecursively(temporary);
        }
    }

    public static void delete(Context context, DriverInfo info) {
        deleteRecursively(new File(getDirectory(context), info.folder));
        if (info.folder.equals(Prefs.getCustomDriverFolder(context)))
            Prefs.setCustomDriverFolder(context, null);
    }

    private static String sanitize(String value) {
        final String sanitized = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return sanitized.isEmpty() ? "driver" : sanitized;
    }

    public static void deleteRecursively(File file) {
        if (file.isDirectory()) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (File child : children)
                    deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    public static String activeMarkerPath(Context context) {
        return new File(getDirectory(context), ".active").getAbsolutePath();
    }
}
