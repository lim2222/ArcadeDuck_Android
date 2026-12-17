// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Frame-synchronised netplay determinism experiment. See netplay_spike.h.

#include "netplay_spike.h"
#include "host.h"
#include "settings.h"
#include "system.h"

#include "common/error.h"
#include "common/file_system.h"
#include "common/log.h"
#include "common/path.h"
#include "common/string_util.h"

#include "core/arcade/arcade_database.h"
#include "core/arcade/arcade_save_state.h"

#include "scmversion/arcadeduck_version.h"
#include "scmversion/scmversion.h"

#include "util/state_wrapper.h"

#include "SimpleIni.h"
#include "fmt/format.h"
#include "xxhash.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <iterator>
#include <map>
#include <span>
#include <string>
#include <vector>

Log_SetChannel(NetplaySpike);

namespace NetplaySpike {
namespace {

constexpr const char* CONFIG_FILE_NAME = "netplay-spike.ini";

// Pinned clock for the RTC devices: 2000-01-01T00:00:00Z.
constexpr std::time_t PINNED_TIME = 946684800;

struct Config
{
  bool enabled = false;
  bool record = false;
  bool replay = false;
  bool pin_clock = true;
  bool apply_fixed_settings = true;
  bool save_start_state = true;
  bool load_start_state = true;
  bool log_parts = true;
  u32 hash_interval = 1;
  u32 dump_frame = 0;
  std::string tag = "run";
  std::string input_file;
};

Config s_config;
bool s_initialized = false;

std::map<u32, InputPollState> s_replay_frames;
u32 s_replay_first_frame = 0;
u32 s_replay_last_frame = 0;
std::string s_replay_game_id;
InputPollState s_last_replayed_state;
bool s_replay_started = false;
bool s_start_state_saved = false;
u32 s_last_recorded_frame = 0;
std::FILE* s_input_log = nullptr;

std::FILE* s_hash_log = nullptr;
std::FILE* s_parts_log = nullptr;
std::vector<u8> s_state_data;

std::vector<std::pair<std::string, size_t>> s_markers;

u64 NowMicroseconds()
{
  return static_cast<u64>(std::chrono::duration_cast<std::chrono::microseconds>(
                            std::chrono::steady_clock::now().time_since_epoch())
                            .count());
}

std::string GetNetplayDirectory()
{
  return Path::Combine(EmuFolders::DataRoot, "netplay");
}

std::string GetFile(const std::string& name)
{
  return Path::IsAbsolute(name) ? name : Path::Combine(GetNetplayDirectory(), name);
}

/// The start state belongs to the input recording, not to the output tag.
std::string GetStartStatePath()
{
  std::string base = s_config.input_file.empty() ? (s_config.tag + ".input") : s_config.input_file;
  if (base.size() > 6 && base.compare(base.size() - 6, 6, ".input") == 0)
    base.resize(base.size() - 6);
  return GetFile(base + ".start.sav");
}

void EnsureNetplayDirectory()
{
  FileSystem::CreateDirectory(GetNetplayDirectory().c_str(), false);
}

void MarkerCallback(void* userdata, const char* marker, size_t position)
{
  s_markers.emplace_back(marker, position);
}

void WriteInputLine(u32 frame, const InputPollState& state)
{
  if (!s_input_log)
    return;

  std::fprintf(s_input_log, "%u", frame);
  for (const InputSourceState& source : state.sources)
    std::fprintf(s_input_log, " %08x", source.buttons);
  for (const InputSourceState& source : state.sources)
  {
    for (float axis : source.axes)
      std::fprintf(s_input_log, " %.4f", axis);
  }
  std::fputc('\n', s_input_log);
  std::fflush(s_input_log);
}

std::string GetSignatureString();

bool OpenInputLog()
{
  if (s_input_log)
    return true;

  EnsureNetplayDirectory();
  const std::string path = GetFile(s_config.input_file.empty() ? (s_config.tag + ".input") : s_config.input_file);
  s_input_log = std::fopen(path.c_str(), "w");
  if (!s_input_log)
  {
    ERROR_LOG("Failed to open input recording '{}'", path);
    return false;
  }

  std::fprintf(s_input_log, "# ArcadeDuck netplay input v1\n# %s\n", GetSignatureString().c_str());
  std::fflush(s_input_log);
  return true;
}

void SaveStartState()
{
  EnsureNetplayDirectory();
  Error error;
  const std::string path = GetStartStatePath();
  if (!System::SaveState(path.c_str(), &error, false))
    ERROR_LOG("Failed to save the start state: {}", error.GetDescription());
  else
    INFO_LOG("Start state saved to '{}'", path);
}

void LoadStartState()
{
  const std::string path = GetStartStatePath();
  if (!FileSystem::FileExists(path.c_str()))
  {
    WARNING_LOG("No start state at '{}', replay continues from the current state", path);
    return;
  }

  Error error;
  if (!System::LoadState(path.c_str(), &error, false))
    ERROR_LOG("Failed to load the start state: {}", error.GetDescription());
  else
    INFO_LOG("Start state loaded from '{}'", path);
}

bool ParseInputFile(const std::string& path)
{
  std::FILE* fp = std::fopen(path.c_str(), "r");
  if (!fp)
  {
    ERROR_LOG("Failed to open the input recording '{}'", path);
    return false;
  }

  char line[2048];
  u32 line_number = 0;
  while (std::fgets(line, sizeof(line), fp))
  {
    line_number++;
    char* p = line;
    while (*p == ' ' || *p == '\t')
      p++;
    if (*p == '#')
    {
      // The header carries the game the recording belongs to.
      const char* const game = std::strstr(p, "game=");
      if (game && s_replay_game_id.empty())
      {
        const char* const end = std::strchr(game + 5, ' ');
        s_replay_game_id.assign(game + 5, end ? static_cast<size_t>(end - (game + 5)) : std::strlen(game + 5));
      }
      continue;
    }
    if (*p == '\n' || *p == '\0')
      continue;

    char* end = nullptr;
    const unsigned long frame = std::strtoul(p, &end, 10);
    if (!end || end == p)
    {
      ERROR_LOG("Bad input line {}: {}", line_number, line);
      std::fclose(fp);
      return false;
    }
    p = end;

    InputPollState state;
    bool ok = true;
    for (InputSourceState& source : state.sources)
    {
      const unsigned long buttons = std::strtoul(p, &end, 16);
      if (!end || end == p) { ok = false; break; }
      source.buttons = static_cast<u32>(buttons);
      p = end;
    }
    for (InputSourceState& source : state.sources)
    {
      for (float& axis : source.axes)
      {
        const float value = std::strtof(p, &end);
        if (!end || end == p) { ok = false; break; }
        axis = value;
        p = end;
      }
      if (!ok)
        break;
    }
    if (!ok)
    {
      ERROR_LOG("Bad input line {}: {}", line_number, line);
      std::fclose(fp);
      return false;
    }

    s_replay_frames.emplace(static_cast<u32>(frame), state);
  }

  std::fclose(fp);
  if (s_replay_frames.empty())
  {
    ERROR_LOG("Input recording '{}' is empty", path);
    return false;
  }

  s_replay_first_frame = s_replay_frames.begin()->first;
  s_replay_last_frame = s_replay_frames.rbegin()->first;
  INFO_LOG("Loaded {} input frames from '{}' (frames {}-{})", s_replay_frames.size(), path,
           s_replay_first_frame, s_replay_last_frame);
  return true;
}

std::string HashToString(const XXH128_hash_t& hash)
{
  Arcade::SaveState::Hash out;
  std::memcpy(out.data(), &hash.low64, sizeof(hash.low64));
  std::memcpy(out.data() + sizeof(hash.low64), &hash.high64, sizeof(hash.high64));
  return Arcade::SaveState::FormatHash(out);
}

// Settings which can change the emulated machine state. Grouped for the report.
struct SettingEntry
{
  const char* name;
  std::string value;
};

template<typename T>
void AddSetting(std::vector<SettingEntry>& entries, const char* name, T value)
{
  entries.push_back({name, fmt::format("{}", value)});
}

std::vector<SettingEntry> CollectEmulationSettings()
{
  std::vector<SettingEntry> e;
  const Settings& s = g_settings;

  AddSetting(e, "Console/Region", static_cast<u32>(s.region));
  AddSetting(e, "CPU/ExecutionMode", Settings::GetCPUExecutionModeName(s.cpu_execution_mode));
  AddSetting(e, "CPU/FastmemMode", Settings::GetCPUFastmemModeName(s.cpu_fastmem_mode));
  AddSetting(e, "CPU/OverclockEnable", s.cpu_overclock_enable);
  AddSetting(e, "CPU/OverclockPercent", s.GetCPUOverclockPercent());
  AddSetting(e, "CPU/RecompilerMemoryExceptions", s.cpu_recompiler_memory_exceptions);
  AddSetting(e, "CPU/RecompilerBlockLinking", s.cpu_recompiler_block_linking);
  AddSetting(e, "CPU/RecompilerICache", s.cpu_recompiler_icache);
  AddSetting(e, "Main/RunaheadFrames", s.runahead_frames);
  AddSetting(e, "Main/RewindEnable", s.rewind_enable);
  AddSetting(e, "Main/EnableCheats", s.enable_cheats);
  AddSetting(e, "Main/DisableAllEnhancements", s.disable_all_enhancements);
  AddSetting(e, "Main/ApplyCompatibilitySettings", s.apply_compatibility_settings);
  AddSetting(e, "Main/ApplyGameSettings", s.apply_game_settings);
  AddSetting(e, "Main/SystemLinkEnabled", s.system_link_enabled);
  AddSetting(e, "Main/SystemLinkCabinetId", s.system_link_cabinet_id);
  AddSetting(e, "Main/SystemLinkPort", s.system_link_port);
  AddSetting(e, "Main/SystemLinkServer", s.system_link_server_address);
  AddSetting(e, "Main/ArcadeExternalOutputs", s.arcade_external_outputs_enabled);
  AddSetting(e, "Main/ArcadeExternalOutputsProtocol", s.arcade_external_outputs_protocol);
  AddSetting(e, "Main/PGXPEnable", s.gpu_pgxp_enable);
  AddSetting(e, "Main/PGXPCulling", s.gpu_pgxp_culling);
  AddSetting(e, "Main/PGXPTextureCorrection", s.gpu_pgxp_texture_correction);
  AddSetting(e, "Main/PGXPColorCorrection", s.gpu_pgxp_color_correction);
  AddSetting(e, "Main/PGXPVertexCache", s.gpu_pgxp_vertex_cache);
  AddSetting(e, "Main/PGXPCPU", s.gpu_pgxp_cpu);
  AddSetting(e, "Main/PGXPPreserveProjFP", s.gpu_pgxp_preserve_proj_fp);
  AddSetting(e, "Main/PGXPDepthBuffer", s.gpu_pgxp_depth_buffer);
  AddSetting(e, "Main/PGXPTolerance", s.gpu_pgxp_tolerance);
  AddSetting(e, "Main/PGXPDepthClearThreshold", s.gpu_pgxp_depth_clear_threshold);
  AddSetting(e, "Main/FastBoot", s.bios_patch_fast_boot);
  AddSetting(e, "Main/Enable8MBRAM", s.enable_8mb_ram);
  AddSetting(e, "Main/UseOldMDECRoutines", s.use_old_mdec_routines);
  AddSetting(e, "Main/ExportSharedMemory", s.export_shared_memory);
  AddSetting(e, "CDROM/ReadaheadSectors", s.cdrom_readahead_sectors);
  AddSetting(e, "CDROM/MechaconVersion", Settings::GetCDROMMechVersionName(s.cdrom_mechacon_version));
  AddSetting(e, "CDROM/RegionCheck", s.cdrom_region_check);
  AddSetting(e, "CDROM/LoadImageToRAM", s.cdrom_load_image_to_ram);
  AddSetting(e, "CDROM/LoadImagePatches", s.cdrom_load_image_patches);
  AddSetting(e, "CDROM/MuteCDAudio", s.cdrom_mute_cd_audio);
  AddSetting(e, "CDROM/ReadSpeedup", s.cdrom_read_speedup);
  AddSetting(e, "CDROM/SeekSpeedup", s.cdrom_seek_speedup);
  AddSetting(e, "Main/DMAMaxSliceTicks", s.dma_max_slice_ticks);
  AddSetting(e, "Main/DMAHaltTicks", s.dma_halt_ticks);
  AddSetting(e, "Main/GPUFIFOSize", s.gpu_fifo_size);
  AddSetting(e, "Main/GPUMaxRunAhead", s.gpu_max_run_ahead);
  AddSetting(e, "Arcade/CryptKillerStereo", s.arcade_crypt_killer_stereo);
  AddSetting(e, "Arcade/CryptKillerEndlessStages", s.arcade_crypt_killer_endless_stages);
  AddSetting(e, "Arcade/CryptKillerMirror", s.arcade_crypt_killer_mirror);
  AddSetting(e, "Arcade/CryptKillerWoofer", s.arcade_crypt_killer_woofer);
  AddSetting(e, "Arcade/CryptKillerThreePlayers", s.arcade_crypt_killer_three_players);
  AddSetting(e, "Arcade/CryptKillerCommonCoin", s.arcade_crypt_killer_common_coin_mechanism);
  AddSetting(e, "Arcade/NamcoSystem11DipTest", s.arcade_namco_system11_dip_test);
  AddSetting(e, "Arcade/NamcoSystem11DipFreeze", s.arcade_namco_system11_dip_freeze);
  AddSetting(e, "Arcade/PunchMatrixMode", s.arcade_punch_matrix_mode);
  AddSetting(e, "Arcade/PunchMatrixSize", s.arcade_punch_matrix_size);
  AddSetting(e, "Arcade/CyberLeadLEDHardware", s.arcade_namco_system12_cyber_lead_led_hardware_enabled);
  AddSetting(e, "Arcade/CyberLeadLEDMode", s.arcade_namco_system12_cyber_lead_led_mode);
  AddSetting(e, "Arcade/CyberLeadLEDSize", s.arcade_namco_system12_cyber_lead_led_size);
  AddSetting(e, "Arcade/CyberLeadLEDColor", s.arcade_namco_system12_cyber_lead_led_color);
  AddSetting(e, "Arcade/SonyZNBiosServiceMode", s.arcade_sony_zn_bios_service_mode);
  AddSetting(e, "Arcade/SonyZNTestMode", s.arcade_sony_zn_game_test_mode);
  AddSetting(e, "Arcade/VideoSystemZN1BiosServiceMode", s.arcade_video_system_zn1_bios_service_mode);
  AddSetting(e, "Arcade/VideoSystemZN1TestMode", s.arcade_video_system_zn1_test_mode);
  AddSetting(e, "Arcade/VideoSystemZN1Save", s.arcade_video_system_zn1_save);
  AddSetting(e, "Arcade/BustAMove2Region", s.arcade_bust_a_move_2_region);
  AddSetting(e, "TextureReplacements/VRAMWriteReplacements", s.texture_replacements.enable_vram_write_replacements);
  AddSetting(e, "GPU/Renderer", Settings::GetRendererName(s.gpu_renderer));
  AddSetting(e, "GPU/ResolutionScale", s.gpu_resolution_scale);
  AddSetting(e, "GPU/Multisamples", s.gpu_multisamples);
  AddSetting(e, "GPU/UseThread", s.gpu_use_thread);
  AddSetting(e, "GPU/SoftwareRendererForReadbacks", s.gpu_use_software_renderer_for_readbacks);
  AddSetting(e, "GPU/AccurateBlending", s.gpu_accurate_blending);
  AddSetting(e, "GPU/TrueColor", s.gpu_true_color);
  AddSetting(e, "GPU/Debanding", s.gpu_debanding);
  AddSetting(e, "GPU/ScaledDithering", s.gpu_scaled_dithering);
  AddSetting(e, "GPU/ForceRoundTexcoords", s.gpu_force_round_texcoords);
  AddSetting(e, "GPU/DisableInterlacing", s.gpu_disable_interlacing);
  AddSetting(e, "GPU/ForceNTSCTimings", s.gpu_force_ntsc_timings);
  AddSetting(e, "GPU/WidescreenHack", s.gpu_widescreen_hack);
  AddSetting(e, "GPU/TextureFilter", Settings::GetTextureFilterName(s.gpu_texture_filter));
  AddSetting(e, "GPU/SpriteTextureFilter", Settings::GetTextureFilterName(s.gpu_sprite_texture_filter));
  AddSetting(e, "GPU/LineDetectMode", Settings::GetLineDetectModeName(s.gpu_line_detect_mode));
  AddSetting(e, "GPU/DownsampleMode", Settings::GetDownsampleModeName(s.gpu_downsample_mode));
  AddSetting(e, "GPU/DownsampleScale", s.gpu_downsample_scale);
  AddSetting(e, "GPU/WireframeMode", Settings::GetGPUWireframeModeName(s.gpu_wireframe_mode));
  return e;
}

std::string GetSettingsFingerprint()
{
  const std::vector<SettingEntry> entries = CollectEmulationSettings();
  std::string text;
  for (const SettingEntry& entry : entries)
    text += fmt::format("{}={}\n", entry.name, entry.value);
  return fmt::format("{:016x}", XXH3_64bits(text.data(), text.size()));
}

std::string GetMediaDigest()
{
  const std::string& path = System::GetDiscPath();
  if (path.empty())
    return "none";

  std::FILE* fp = std::fopen(path.c_str(), "rb");
  if (!fp)
    return "unreadable";

  XXH3_state_t* state = XXH3_createState();
  XXH3_64bits_reset(state);

  std::vector<u8> buffer(1024 * 1024);
  size_t read;
  while ((read = std::fread(buffer.data(), 1, buffer.size(), fp)) > 0)
    XXH3_64bits_update(state, buffer.data(), read);
  std::fclose(fp);

  const XXH64_hash_t hash = XXH3_64bits_digest(state);
  XXH3_freeState(state);
  return fmt::format("{:016x}", hash);
}

std::string GetArcadeRomDigest(const std::string& game_id)
{
  Arcade::Database::EnsureLoaded();
  const Arcade::Database::GameDefinition* const game = Arcade::Database::GetGame(game_id);
  if (!game)
    return "unknown";

  XXH3_state_t* state = XXH3_createState();
  XXH3_64bits_reset(state);

  const auto add_game = [&state](const Arcade::Database::GameDefinition& definition) {
    const std::string id = fmt::format("{}:{}\n", definition.id, definition.parent);
    XXH3_64bits_update(state, id.data(), id.size());
    for (const Arcade::Database::ROMDefinition& rom : definition.roms)
    {
      if (!rom.has_crc32)
        continue;
      const std::string text = fmt::format("{}:{:08x}:{}\n", rom.name, rom.crc32, rom.size);
      XXH3_64bits_update(state, text.data(), text.size());
    }
  };

  add_game(*game);
  if (!game->parent.empty())
  {
    const Arcade::Database::GameDefinition* const parent = Arcade::Database::GetGame(game->parent);
    if (parent)
      add_game(*parent);
  }

  const XXH64_hash_t hash = XXH3_64bits_digest(state);
  XXH3_freeState(state);
  return fmt::format("{:016x}", hash);
}

std::string GetSignatureString()
{
  const std::string game_id = System::GetGameSerial();
  const std::string media = System::GetDiscPath().empty() ? GetArcadeRomDigest(game_id) : GetMediaDigest();
  return fmt::format("game={} media={} build={}/{} settings={}", game_id, media, ARCADEDUCK_SEMANTIC_VERSION,
                     g_scm_version_id_str ? g_scm_version_id_str : "unknown", GetSettingsFingerprint());
}

void LogHashLine(u32 frame, size_t state_size, u64 elapsed_us, const std::string& full,
                 const std::string& no_vram)
{
  std::fprintf(s_hash_log, "H %u size=%zu time_us=%llu full=%s novram=%s\n", frame, state_size,
               static_cast<unsigned long long>(elapsed_us), full.c_str(), no_vram.c_str());
  std::fflush(s_hash_log);
}

} // namespace

void Initialize()
{
  if (s_initialized)
    return;
  s_initialized = true;

  const std::string path = Path::Combine(EmuFolders::DataRoot, CONFIG_FILE_NAME);
  CSimpleIniA ini;
  if (FileSystem::FileExists(path.c_str()) && ini.LoadFile(path.c_str()) >= 0)
  {
    s_config.enabled = ini.GetBoolValue("Spike", "Enabled", false);
    const char* const mode = ini.GetValue("Spike", "Mode", "off");
    s_config.record = (std::strcmp(mode, "record") == 0);
    s_config.replay = (std::strcmp(mode, "replay") == 0);
    s_config.pin_clock = ini.GetBoolValue("Spike", "PinClock", true);
    s_config.apply_fixed_settings = ini.GetBoolValue("Spike", "ApplyFixedSettings", true);
    s_config.save_start_state = ini.GetBoolValue("Spike", "SaveStartState", true);
    s_config.load_start_state = ini.GetBoolValue("Spike", "LoadStartState", true);
    s_config.log_parts = ini.GetBoolValue("Spike", "LogParts", true);
    s_config.hash_interval = static_cast<u32>(std::max<long>(ini.GetLongValue("Spike", "HashInterval", 1), 1));
    s_config.dump_frame = static_cast<u32>(std::max<long>(ini.GetLongValue("Spike", "DumpFrame", 0), 0));
    s_config.tag = ini.GetValue("Spike", "Tag", "run");
    s_config.input_file = ini.GetValue("Spike", "InputFile", "");
  }

  if (!s_config.enabled)
    return;

  INFO_LOG("Netplay spike enabled: mode={} tag={} hash_interval={}",
           s_config.replay ? "replay" : (s_config.record ? "record" : "observe"), s_config.tag,
           s_config.hash_interval);

  if (s_config.replay && !ParseInputFile(GetFile(s_config.input_file.empty() ? (s_config.tag + ".input") :
                                                                             s_config.input_file)))
  {
    ERROR_LOG("Netplay spike: replay disabled, no usable input recording");
    s_config.replay = false;
  }
}

bool IsEnabled()
{
  return s_config.enabled;
}

bool IsRecordingInput()
{
  return s_config.enabled && s_config.record;
}

bool IsReplayingInput()
{
  return s_config.enabled && s_config.replay;
}

bool OnInputPoll(InputPollState* state)
{
  if (!s_config.enabled)
    return false;

  const u32 frame = System::GetFrameNumber();

  if (s_config.replay)
  {
    if (frame < s_replay_first_frame || frame > s_replay_last_frame)
      return false;

    if (!s_replay_started)
    {
      s_replay_started = true;
      if (!s_replay_game_id.empty() && s_replay_game_id != System::GetGameSerial())
      {
        ERROR_LOG("Netplay spike: recording is for '{}' but '{}' is running, replay disabled",
                  s_replay_game_id, System::GetGameSerial());
        s_config.replay = false;
        return false;
      }
      if (s_config.load_start_state)
        LoadStartState();
    }

    const auto it = s_replay_frames.find(System::GetFrameNumber());
    if (it != s_replay_frames.end())
      s_last_replayed_state = it->second;
    *state = s_last_replayed_state;
    return true;
  }

  if (s_config.record)
  {
    if (!s_start_state_saved)
    {
      s_start_state_saved = true;
      if (s_config.save_start_state)
        SaveStartState();
      OpenInputLog();
    }

    if (frame != s_last_recorded_frame)
    {
      s_last_recorded_frame = frame;
      WriteInputLine(frame, *state);
    }
  }

  return false;
}

void OnFrameComplete()
{
  if (!s_config.enabled)
    return;

  const u32 frame = System::GetFrameNumber();
  if (s_config.hash_interval > 1 && (frame % s_config.hash_interval) != 0)
    return;

  if (!s_hash_log)
  {
    EnsureNetplayDirectory();
    s_hash_log = std::fopen(GetFile(s_config.tag + ".hash.log").c_str(), "w");
    s_parts_log = std::fopen(GetFile(s_config.tag + ".parts.log").c_str(), "w");
    if (!s_hash_log || !s_parts_log)
    {
      ERROR_LOG("Netplay spike: failed to open the hash logs");
      s_config.enabled = false;
      return;
    }
    std::fprintf(s_hash_log, "# %s\n", GetSignatureString().c_str());
    std::fflush(s_hash_log);
    std::fprintf(s_parts_log, "# %s\n", GetSignatureString().c_str());
    std::fflush(s_parts_log);
  }

  s_markers.clear();
  StateWrapper::SetMarkerCallback(MarkerCallback, nullptr);

  Error error;
  const u64 start_us = NowMicroseconds();
  const bool saved = System::SaveStateToMemory(&s_state_data, &error);
  const u64 elapsed_us = NowMicroseconds() - start_us;

  StateWrapper::SetMarkerCallback(nullptr, nullptr);

  if (!saved)
  {
    ERROR_LOG("Netplay spike: state save failed: {}", error.GetDescription());
    return;
  }

  const std::span<const u8> data(s_state_data.data(), s_state_data.size());
  const std::string full = HashToString(XXH3_128bits(data.data(), data.size()));

  // The marker list segments the stream: each entry owns the bytes up to the next marker.
  std::string parts;
  std::vector<u8> no_vram;
  no_vram.reserve(data.size());

  std::map<std::string, u32> name_counts;
  size_t offset = 0;
  auto append_segment = [&](std::string_view name, size_t end) {
    if (end > offset)
    {
      const std::span<const u8> segment = data.subspan(offset, end - offset);
      const std::string hash = HashToString(XXH3_128bits(segment.data(), segment.size())).substr(0, 8);
      const u32 count = ++name_counts[std::string(name)];
      if (s_config.log_parts)
      {
        if (count > 1)
          fmt::format_to(std::back_inserter(parts), "{}#{}={}({}),", name, count, hash, segment.size());
        else
          fmt::format_to(std::back_inserter(parts), "{}={}({}),", name, hash, segment.size());
      }

      if (!name.starts_with("GPU"))
        no_vram.insert(no_vram.end(), segment.begin(), segment.end());
    }
    offset = end;
  };

  for (const auto& [name, position] : s_markers)
    append_segment(name, position);
  append_segment("Tail", data.size());

  const std::string no_vram_hash = HashToString(XXH3_128bits(no_vram.data(), no_vram.size()));
  LogHashLine(frame, data.size(), elapsed_us, full, no_vram_hash);

  if (s_config.dump_frame != 0 && frame == s_config.dump_frame)
  {
    const std::string path = GetFile(fmt::format("{}.frame{}.bin", s_config.tag, frame));
    if (FileSystem::WriteBinaryFile(path.c_str(), data.data(), data.size()))
      INFO_LOG("Netplay spike: dumped frame {} to '{}'", frame, path);
  }
  if (s_config.log_parts)
  {
    std::fprintf(s_parts_log, "P %u %s\n", frame, parts.c_str());
    std::fflush(s_parts_log);
  }
}

void ApplyFixedSettings()
{
  Initialize();
  if (!s_config.enabled || !s_config.apply_fixed_settings)
    return;

  Settings& s = g_settings;

  s.cpu_execution_mode = CPUExecutionMode::Recompiler;
  s.cpu_fastmem_mode = CPUFastmemMode::LUT;
  s.cpu_recompiler_memory_exceptions = false;
  s.cpu_recompiler_block_linking = true;
  s.cpu_recompiler_icache = false;
  s.cpu_overclock_enable = false;
  s.SetCPUOverclockPercent(100);
  s.runahead_frames = 0;
  s.rewind_enable = false;
  s.gpu_pgxp_enable = false;
  s.gpu_pgxp_culling = false;
  s.gpu_pgxp_texture_correction = false;
  s.gpu_pgxp_color_correction = false;
  s.gpu_pgxp_vertex_cache = false;
  s.gpu_pgxp_cpu = false;
  s.gpu_pgxp_preserve_proj_fp = false;
  s.gpu_pgxp_depth_buffer = false;
  s.gpu_pgxp_disable_2d = false;
  s.bios_patch_fast_boot = false;
  s.enable_8mb_ram = false;
  s.enable_cheats = false;
  s.system_link_enabled = false;
  s.arcade_external_outputs_enabled = false;
  s.cdrom_readahead_sectors = Settings::DEFAULT_CDROM_READAHEAD_SECTORS;
  s.cdrom_mechacon_version = Settings::DEFAULT_CDROM_MECHACON_VERSION;
  s.cdrom_region_check = false;
  s.cdrom_load_image_to_ram = false;
  s.cdrom_load_image_patches = false;
  s.cdrom_read_speedup = 1;
  s.cdrom_seek_speedup = 1;
  s.dma_max_slice_ticks = Settings::DEFAULT_DMA_MAX_SLICE_TICKS;
  s.dma_halt_ticks = Settings::DEFAULT_DMA_HALT_TICKS;
  s.gpu_fifo_size = Settings::DEFAULT_GPU_FIFO_SIZE;
  s.gpu_max_run_ahead = Settings::DEFAULT_GPU_MAX_RUN_AHEAD;
  s.texture_replacements.enable_vram_write_replacements = false;

  INFO_LOG("Netplay spike: fixed settings profile applied");
}

void LogCompatibilitySignature()
{
  Initialize();
  INFO_LOG("Netplay signature: {}", GetSignatureString());
}

std::time_t GetEffectiveTime(std::time_t now)
{
  return (s_config.enabled && s_config.pin_clock) ? PINNED_TIME : now;
}

void GetEffectiveLocalTime(std::tm* local)
{
  if (s_config.enabled && s_config.pin_clock)
  {
#ifdef _WIN32
    gmtime_s(local, &PINNED_TIME);
#else
    gmtime_r(&PINNED_TIME, local);
#endif
    return;
  }

  const std::time_t now = std::time(nullptr);
#ifdef _WIN32
  localtime_s(local, &now);
#else
  localtime_r(&now, local);
#endif
}

} // namespace NetplaySpike
