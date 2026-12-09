// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#pragma once

#include <string>
#include <vector>

namespace AndroidGameLibrary {

/// Scans a directory for recognized ROM archives.
/// Each record is tab-separated: path, id, title, system, manufacturer, year, genre, status.
std::vector<std::string> Scan(const std::string& roms_directory);

/// Scans a directory tree for PlayStation disc images.
/// Each record is tab-separated: path, id, title, system, manufacturer, year, genre, status.
std::vector<std::string> ScanPS1(const std::string& games_directory);

/// Returns true if the database recognizes this archive file name (e.g. "tekken.zip").
bool IsKnownArchive(std::string_view file_name);

/// Returns true if the database has a game with this id (e.g. "taiko2").
bool IsKnownGame(std::string_view game_id);

/// Returns the database id for a ROM path, or an empty string if it is not recognized.
std::string GetGameId(std::string_view path);

} // namespace AndroidGameLibrary
