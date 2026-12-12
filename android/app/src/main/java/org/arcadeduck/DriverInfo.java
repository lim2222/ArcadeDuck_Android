// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

/** An imported Vulkan driver package. */
public final class DriverInfo {
    public final String folder;
    public final String name;
    public final String version;
    public final String libraryName;
    public final String description;
    public final String author;

    DriverInfo(String folder, String name, String version, String libraryName, String description,
               String author) {
        this.folder = folder;
        this.name = name;
        this.version = version;
        this.libraryName = libraryName;
        this.description = description;
        this.author = author;
    }

    public String displayName() {
        return version == null || version.isEmpty() ? name : (name + " (" + version + ")");
    }
}
