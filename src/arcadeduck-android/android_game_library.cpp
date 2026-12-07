// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// Builds the game library listing shown by the Android frontend from the
// universal arcade database.

#include "android_game_library.h"

#include "common/file_system.h"
#include "common/log.h"
#include "common/path.h"
#include "common/string_util.h"
#include "common/types.h"

#include "core/arcade/arcade_database.h"
#include "core/arcade/arcade_rom_loader.h"
#include "core/settings.h"

#include <fmt/format.h>

Log_SetChannel(AndroidGameLibrary);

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

/// Returns false when required ROM members or companion media are missing, so the
/// library does not offer games that cannot boot.
bool IsGameComplete(const std::string& archive_path, const Arcade::Database::GameDefinition& game)
{
  if (!Arcade::CanResolveGameROMs(archive_path, game, Arcade::Database::ROMArchiveSearchScope::SameDirectory))
  {
    INFO_LOG("Hiding '{}': required ROMs are missing.", game.id);
    return false;
  }

  const Arcade::Database::SystemDefinition* const system = Arcade::Database::GetSystem(game.system_id);
  if (system)
  {
    const Arcade::Database::FirmwareDefinition* const firmware =
      Arcade::Database::ResolveFirmwareProfile(*system);
    if (firmware && !firmware->archive_name.empty())
    {
      const std::string firmware_path = Path::Combine(EmuFolders::Bios, firmware->archive_name);
      if (!FileSystem::FileExists(firmware_path.c_str()))
      {
        INFO_LOG("Hiding '{}': required BIOS '{}' is missing.", game.id, firmware->archive_name);
        return false;
      }
    }
  }

  for (const Arcade::Database::MediaDefinition& media : game.media)
  {
    if (!media.required || !media.companion)
      continue;

    const std::string path = Arcade::Database::GetCompanionMediaPath(archive_path, game, media);
    if (!FileSystem::FileExists(path.c_str()))
    {
      INFO_LOG("Hiding '{}': required media '{}' is missing.", game.id, media.name);
      return false;
    }
  }

  return true;
}

} // namespace

namespace {

constexpr u32 MAX_SCAN_DEPTH = 8;

void ScanDirectory(const std::string& directory, u32 depth, std::vector<std::string>& records)
{
  if (depth > MAX_SCAN_DEPTH)
    return;

  FileSystem::FindResultsArray files;
  if (FileSystem::FindFiles(directory.c_str(), "*",
                            FILESYSTEM_FIND_FILES | FILESYSTEM_FIND_HIDDEN_FILES | FILESYSTEM_FIND_SORT_BY_NAME,
                            &files))
  {
    for (const FILESYSTEM_FIND_DATA& entry : files)
    {
      if (!IsArchiveExtension(Path::GetExtension(entry.FileName)))
        continue;

      const Arcade::Database::GameDefinition* const game = Arcade::Database::IdentifyGamePath(entry.FileName);
      if (!game || !IsGameComplete(entry.FileName, *game))
        continue;

      const Arcade::Database::SystemDefinition* const system = Arcade::Database::GetSystem(game->system_id);
      records.push_back(fmt::format("{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}", Sanitize(entry.FileName), Sanitize(game->id),
                                    Sanitize(game->title), Sanitize(system ? system->name : game->system_id),
                                    Sanitize(game->manufacturer), game->year, Sanitize(game->genre),
                                    Arcade::Database::GetWorkingStatusName(game->status)));
    }
  }

  // Recurse into subdirectories, but not into hidden ones (thumbnails, caches, ...).
  FileSystem::FindResultsArray folders;
  if (FileSystem::FindFiles(directory.c_str(), "*", FILESYSTEM_FIND_FOLDERS | FILESYSTEM_FIND_SORT_BY_NAME,
                            &folders))
  {
    for (const FILESYSTEM_FIND_DATA& entry : folders)
      ScanDirectory(entry.FileName, depth + 1, records);
  }
}

} // namespace

std::vector<std::string> AndroidGameLibrary::Scan(const std::string& roms_directory)
{
  std::vector<std::string> records;
  if (roms_directory.empty())
    return records;

  ScanDirectory(roms_directory, 0, records);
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

std::string AndroidGameLibrary::GetGameId(std::string_view path)
{
  const Arcade::Database::GameDefinition* const game = Arcade::Database::IdentifyGamePath(path);
  return game ? game->id : std::string();
}
