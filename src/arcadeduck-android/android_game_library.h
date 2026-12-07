// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#pragma once

#include <string>
#include <vector>

namespace AndroidGameLibrary {

/// Scans a directory for recognized ROM archives.
/// Each record is tab-separated: path, id, title, system, manufacturer, year, genre, status.
std::vector<std::string> Scan(const std::string& roms_directory);

} // namespace AndroidGameLibrary
