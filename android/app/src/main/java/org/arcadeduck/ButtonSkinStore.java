// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Imports touch-button skins: a .zip of images named after the controls they replace
 * (for example {@code button1.png} or {@code start.png}; add {@code _pressed} before the
 * extension for the pressed variant). Files may sit in any folder inside the zip and are
 * loaded by name without any whitelist: a control uses its image when the zip defines one
 * and keeps the default drawing otherwise.
 */
public final class ButtonSkinStore {
    private static final String TAG = "ButtonSkinStore";

    private static final int MAX_IMAGE_DIMENSION = 512;

    /**
     * Controls drawn over a large part of the screen keep a near-screen-resolution
     * image, so the drum and wheel artwork does not look pixelated when stretched.
     */
    private static final int MAX_LARGE_IMAGE_DIMENSION = 1920;

    private ButtonSkinStore() {}

    public static File getDirectory(Context context) {
        return new File(context.getFilesDir(), "button_skins");
    }

    /** Folders of the imported skins that contain at least one decodable image. */
    public static List<String> list(Context context) {
        final File[] children = getDirectory(context).listFiles();
        if (children == null)
            return Collections.emptyList();

        final List<String> skins = new ArrayList<>();
        for (File child : children) {
            if (child.isDirectory() && !child.getName().startsWith(".") && hasAnyImage(child))
                skins.add(child.getName());
        }
        Collections.sort(skins, String.CASE_INSENSITIVE_ORDER);
        return skins;
    }

    public static String getSelectedFolder(Context context) {
        return Prefs.getButtonSkinFolder(context);
    }

    /**
     * Extracts a skin zip, flattening every file into the skin folder under its lower-cased
     * file name. No name is required: entries that match no control are simply never used,
     * and controls without an entry keep the default drawing.
     */
    public static String importFromUri(Context context, Uri uri) throws Exception {
        final File directory = getDirectory(context);
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IOException("Cannot create " + directory);

        final File temporary = new File(directory, ".import");
        deleteRecursively(temporary);
        if (!temporary.mkdirs())
            throw new IOException("Cannot create " + temporary);

        try {
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null)
                    throw new IOException("No stream");

                try (ZipInputStream zip = new ZipInputStream(input)) {
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        if (entry.isDirectory())
                            continue;

                        final String fileName = flatFileName(entry.getName());
                        if (fileName == null)
                            continue;

                        final File destination = new File(temporary, fileName);
                        try (OutputStream output = new FileOutputStream(destination)) {
                            final byte[] buffer = new byte[32 * 1024];
                            int count;
                            while ((count = zip.read(buffer)) > 0)
                                output.write(buffer, 0, count);
                        }
                    }
                }
            }

            String folderBase = sanitize(displayNameOf(context, uri));
            if (folderBase.isEmpty() || folderBase.equalsIgnoreCase("skin") && displayNameOf(context, uri) == null)
                folderBase = "skin";

            File destination = new File(directory, folderBase);
            for (int suffix = 2; destination.exists(); suffix++)
                destination = new File(directory, folderBase + "_" + suffix);

            if (!temporary.renameTo(destination))
                throw new IOException("Cannot move the skin into " + destination);
            return destination.getName();
        } finally {
            deleteRecursively(temporary);
        }
    }

    public static void delete(Context context, String folder) {
        deleteRecursively(new File(getDirectory(context), folder));
        if (folder.equals(Prefs.getButtonSkinFolder(context)))
            Prefs.setButtonSkinFolder(context, null);
    }

    /** Decodes the selected skin, keyed by file base name (e.g. {@code button1_pressed}). */
    public static Map<String, Bitmap> loadSelected(Context context) {
        final String folder = Prefs.getButtonSkinFolder(context);
        if (folder == null || folder.isEmpty())
            return Collections.emptyMap();
        return load(context, folder);
    }

    public static Map<String, Bitmap> load(Context context, String folder) {
        final File directory = new File(getDirectory(context), folder);
        final File[] files = directory.listFiles();
        if (files == null)
            return Collections.emptyMap();

        final Map<String, Bitmap> images = new HashMap<>();
        for (File file : files) {
            if (!file.isFile())
                continue;
            final String key = fileKey(file.getName());
            if (key == null)
                continue;
            final Bitmap bitmap = decodeSampled(file);
            if (bitmap != null)
                images.put(key, bitmap);
        }
        return images;
    }

    /** Lower-cased last path segment of an entry, or null when it has no usable file name. */
    private static String flatFileName(String entryName) {
        final String flat = entryName.replace('\\', '/');
        final String name = flat.substring(flat.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT).trim();
        return (name.isEmpty() || name.equals(".") || name.equals("..")) ? null : name;
    }

    /** Map key for a file: its lower-cased name without the extension (any extension). */
    private static String fileKey(String fileName) {
        final int dot = fileName.lastIndexOf('.');
        final String key = (dot > 0) ? fileName.substring(0, dot) : fileName;
        return key.isEmpty() ? null : key.toLowerCase(Locale.ROOT);
    }

    private static boolean hasAnyImage(File directory) {
        final File[] files = directory.listFiles();
        if (files == null)
            return false;
        for (File file : files) {
            if (file.isFile() && decodeSampled(file) != null)
                return true;
        }
        return false;
    }

    private static Bitmap decodeSampled(File file) {
        final BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
            return null;

        int sample = 1;
        final int maxDimension = isLargeControl(fileKey(file.getName())) ? MAX_LARGE_IMAGE_DIMENSION :
                                  MAX_IMAGE_DIMENSION;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimension)
            sample *= 2;

        final BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        try {
            return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        } catch (OutOfMemoryError e) {
            Log.w(TAG, "Skin image too large: " + file, e);
            return null;
        }
    }

    /** True for the drum and steering wheel images, which cover a large area of the screen. */
    private static boolean isLargeControl(String key) {
        if (key == null)
            return false;
        if (key.endsWith("_pressed"))
            key = key.substring(0, key.length() - "_pressed".length());
        return key.equals("tatacon") || key.equals("steering") || key.equals("steering_wheel") ||
               key.equals("wheel");
    }

    private static String displayNameOf(Context context, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                final int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0)
                    return cursor.getString(index);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null)
                cursor.close();
        }
        return null;
    }

    private static String sanitize(String value) {
        if (value == null)
            return "";
        String name = value.trim();
        if (name.toLowerCase(Locale.ROOT).endsWith(".zip"))
            name = name.substring(0, name.length() - ".zip".length());
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return name.isEmpty() ? "skin" : name;
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists())
            return;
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
}
