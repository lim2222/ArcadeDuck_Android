// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// Builds the game library listing shown by the Android frontend from the
// universal arcade database.

#include "android_game_library.h"

#include "common/file_system.h"
#include "common/path.h"
#include "common/string_util.h"
#include "common/types.h"

#include "core/arcade/arcade_database.h"

#include <fmt/format.h>

namespace {

/// The Java side splits records on tabs and lines, so keep fields single-line.
std::string Sanitize(std::string_view value)
{
  std::string out(value);
  for (char& c : out)
  {
    if (c == '\t' || c == '\n' || c == '\r')
      c = ' ';
  }
  return out;
}

bool IsArchiveExtension(std::string_view extension)
{
  return StringUtil::EqualNoCase(extension, "zip") || StringUtil::EqualNoCase(extension, "7z");
}

} // namespace

std::vector<std::string> AndroidGameLibrary::Scan(const std::string& roms_directory)
{
  std::vector<std::string> records;
  if (roms_directory.empty())
    return records;

  FileSystem::FindResultsArray results;
  if (!FileSystem::FindFiles(roms_directory.c_str(), "*",
                             FILESYSTEM_FIND_FILES | FILESYSTEM_FIND_HIDDEN_FILES | FILESYSTEM_FIND_SORT_BY_NAME,
                             &results))
  {
    return records;
  }

  for (const FILESYSTEM_FIND_DATA& entry : results)
  {
    if (!IsArchiveExtension(Path::GetExtension(entry.FileName)))
      continue;

    const Arcade::Database::GameDefinition* const game = Arcade::Database::IdentifyGamePath(entry.FileName);
    if (!game)
      continue;

    const Arcade::Database::SystemDefinition* const system = Arcade::Database::GetSystem(game->system_id);
    records.push_back(fmt::format("{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}", Sanitize(entry.FileName), Sanitize(game->id),
                                  Sanitize(game->title),
                                  Sanitize(system ? system->name : game->system_id),
                                  Sanitize(game->manufacturer), game->year, Sanitize(game->genre),
                                  Arcade::Database::GetWorkingStatusName(game->status)));
  }

  return records;
}

bool AndroidGameLibrary::IsKnownArchive(std::string_view file_name)
{
  return Arcade::Database::IdentifyArchive(file_name) != nullptr;
}

bool AndroidGameLibrary::IsKnownGame(std::string_view game_id)
{
  return Arcade::Database::GetGame(game_id) != nullptr;
}
