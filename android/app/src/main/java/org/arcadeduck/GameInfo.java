// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import java.util.Locale;

/** One entry of the arcade game library, as reported by the native database. */
public final class GameInfo {
    public final String path;
    public final String id;
    public final String title;
    public final String system;
    public final String manufacturer;
    public final int year;
    public final String genre;
    public final String status;

    private GameInfo(String path, String id, String title, String system, String manufacturer, int year, String genre,
                     String status) {
        this.path = path;
        this.id = id;
        this.title = title;
        this.system = system;
        this.manufacturer = manufacturer;
        this.year = year;
        this.genre = genre;
        this.status = status;
    }

    /** Parses a tab-separated record from ArcadeDuckNative.getGameLibrary(). */
    public static GameInfo parse(String record) {
        if (record == null)
            return null;

        final String[] parts = record.split("\t", -1);
        if (parts.length < 8)
            return null;

        int year = 0;
        try {
            year = Integer.parseInt(parts[5]);
        } catch (NumberFormatException ignored) {
        }

        return new GameInfo(parts[0], parts[1], parts[2], parts[3], parts[4], year, parts[6], parts[7]);
    }

    public String sortKey() {
        return title.toLowerCase(Locale.ROOT);
    }

    public boolean isWorking() {
        return "working".equalsIgnoreCase(status);
    }

    public String metadataLine() {
        final StringBuilder sb = new StringBuilder(system);
        if (year > 0)
            sb.append(" \u00B7 ").append(year);
        return sb.toString();
    }

    public String fileName() {
        final int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return (slash >= 0) ? path.substring(slash + 1) : path;
    }

    /** True for PlayStation disc images listed from the PS1 games folder. */
    public boolean isPS1() {
        return id.startsWith("ps1:") || "PlayStation".equals(system);
    }
}
