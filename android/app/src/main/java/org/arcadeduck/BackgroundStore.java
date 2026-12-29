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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Imports background (bezel) images shown behind the touch overlay. */
public final class BackgroundStore {
    private static final String TAG = "BackgroundStore";
    private static final int MAX_IMAGE_DIMENSION = 1920;

    private BackgroundStore() {}

    public static File getDirectory(Context context) {
        return new File(context.getFilesDir(), "backgrounds");
    }

    /** Imported images that can be decoded, by file name. */
    public static List<String> list(Context context) {
        final File[] children = getDirectory(context).listFiles();
        if (children == null)
            return Collections.emptyList();

        final List<String> backgrounds = new ArrayList<>();
        for (File child : children) {
            if (child.isFile() && decodeSampled(child) != null)
                backgrounds.add(child.getName());
        }
        Collections.sort(backgrounds, String.CASE_INSENSITIVE_ORDER);
        return backgrounds;
    }

    /** Copies an image into the backgrounds folder and returns its stored file name. */
    public static String importFromUri(Context context, Uri uri) throws Exception {
        final File directory = getDirectory(context);
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IOException("Cannot create " + directory);

        String storedName = sanitizeFileName(displayNameOf(context, uri));
        File destination = new File(directory, storedName);
        for (int suffix = 2; destination.exists(); suffix++) {
            final int dot = storedName.lastIndexOf('.');
            final String candidate = (dot > 0) ? storedName.substring(0, dot) + "_" + suffix +
                                                  storedName.substring(dot) :
                                                 storedName + "_" + suffix;
            destination = new File(directory, candidate);
            storedName = candidate;
        }

        try (InputStream input = context.getContentResolver().openInputStream(uri);
             OutputStream output = new FileOutputStream(destination)) {
            if (input == null)
                throw new IOException("No stream");
            final byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = input.read(buffer)) > 0)
                output.write(buffer, 0, count);
        }

        if (decodeSampled(destination) == null) {
            //noinspection ResultOfMethodCallIgnored
            destination.delete();
            throw new IOException("That file is not a valid image.");
        }
        return storedName;
    }

    public static void delete(Context context, String fileName) {
        final File file = new File(getDirectory(context), fileName);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        if (fileName.equals(Prefs.getBackgroundImage(context, false)))
            Prefs.setBackgroundImage(context, false, null);
        if (fileName.equals(Prefs.getBackgroundImage(context, true)))
            Prefs.setBackgroundImage(context, true, null);
    }

    /** Decodes a stored background sampled to at most {@link #MAX_IMAGE_DIMENSION} px per side. */
    public static Bitmap load(Context context, String fileName) {
        if (fileName == null || fileName.isEmpty())
            return null;
        return decodeSampled(new File(getDirectory(context), fileName));
    }

    private static Bitmap decodeSampled(File file) {
        if (!file.isFile())
            return null;

        final BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
            return null;

        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_IMAGE_DIMENSION)
            sample *= 2;

        final BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        try (FileInputStream ignored = new FileInputStream(file)) {
            return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        } catch (IOException | OutOfMemoryError e) {
            Log.w(TAG, "Background image cannot be decoded: " + file, e);
            return null;
        }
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

    private static String sanitizeFileName(String value) {
        String name = (value == null) ? "" : value.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals(".."))
            name = "background.png";
        return name;
    }
}
