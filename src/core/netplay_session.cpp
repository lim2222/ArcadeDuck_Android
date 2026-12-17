// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Lockstep netplay core. See netplay_session.h.

#include "netplay_session.h"
#include "spu.h"
#include "system.h"

#include "common/error.h"
#include "common/file_system.h"
#include "common/log.h"
#include "common/path.h"
#include "util/state_wrapper.h"

#include "xxhash.h"

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <deque>
#include <map>
#include <mutex>
#include <string>
#include <vector>

Log_SetChannel(NetplaySession);

namespace NetplaySession {
namespace {

constexpr u32 MAX_QUEUED_PACKETS = 64;
constexpr u32 MAX_QUEUED_CRCS = 64;
constexpr u32 FRAME_TIMEOUT_MS = 10000;

std::mutex s_mutex;
std::condition_variable s_cv;
bool s_active = false;
u32 s_local_player = 1;
u32 s_remote_player = 2;

CaptureCallback s_capture = nullptr;
ApplyCallback s_apply = nullptr;
InputSessionCallback s_input_begin = nullptr;
InputSessionCallback s_input_end = nullptr;
bool s_input_session_begun = false;

u32 s_input_delay = 0;
u32 s_first_frame = 0;
bool s_first_frame_valid = false;

std::map<u32, FramePacket> s_peer_packets;
std::map<u32, FramePacket> s_local_history;
std::map<u32, u32> s_peer_crcs;
std::deque<FramePacket> s_outgoing_packets;
std::deque<std::pair<u32, u32>> s_outgoing_crcs;
std::string s_pending_save_path;
std::string s_pending_load_path;
u32 s_pending_load_player = 0;
bool s_pending_load_reset = false;
bool s_state_save_complete = false;
bool s_state_hold = false;
bool s_state_hold_released = false;

// One hashed section of a save state, for locating a desync.
struct PartHash
{
  std::string name;
  u32 hash = 0;
  size_t size = 0;
};

struct LocalCRC
{
  u32 crc = 0;
  std::vector<PartHash> parts;
};

std::map<u32, LocalCRC> s_local_crcs;

// Marker callback target while a state is being hashed (emulation thread only).
std::vector<std::pair<std::string, size_t>> s_marker_snapshot;

void CollectMarker(void* userdata, const char* marker, size_t position)
{
  s_marker_snapshot.emplace_back(marker, position);
}

u32 HashBytes(const u8* data, size_t size)
{
  return static_cast<u32>(XXH3_64bits(data, size));
}

// Hashes each marker-delimited section of the last serialized state. The marker list segments
// the stream: each entry owns the bytes up to the next marker.
void BuildPartHashes(const std::vector<u8>& data, std::vector<PartHash>* parts)
{
  parts->clear();
  if (s_marker_snapshot.empty())
  {
    parts->push_back({"all", HashBytes(data.data(), data.size()), data.size()});
    return;
  }

  size_t previous = 0;
  std::map<std::string, u32> seen;
  for (size_t i = 0; i <= s_marker_snapshot.size(); i++)
  {
    const size_t end = (i < s_marker_snapshot.size()) ? s_marker_snapshot[i].second : data.size();
    if (end < previous || end > data.size())
      break;

    PartHash part;
    part.hash = HashBytes(data.data() + previous, end - previous);
    part.size = end - previous;
    if (i == 0)
    {
      part.name = "head";
    }
    else
    {
      part.name = s_marker_snapshot[i - 1].first;
      const u32 index = seen[part.name]++;
      if (index != 0)
        part.name += fmt::format("#{}", index);
    }
    parts->push_back(std::move(part));
    previous = end;
  }
}

void DumpParts(u32 frame, u32 player, const std::vector<PartHash>& parts)
{
  const std::string directory = Path::Combine(EmuFolders::DataRoot, "netplay");
  if (!FileSystem::CreateDirectory(directory.c_str(), false))
    return;

  const std::string path = Path::Combine(directory, fmt::format("desync-{}-p{}.parts", frame, player));
  std::FILE* fp = FileSystem::OpenCFile(path.c_str(), "w");
  if (!fp)
    return;

  std::fprintf(fp, "# frame=%u player=%u\n", frame, player);
  for (const PartHash& part : parts)
    std::fprintf(fp, "%s=%08x(%zu),", part.name.c_str(), part.hash, part.size);
  std::fprintf(fp, "\n");
  std::fclose(fp);
  WARNING_LOG("Netplay: wrote section hashes to '{}'", path);
}

// Source indexes of one player, in packet order: touch overlay first, then gamepad. The P2
// touch overlay is source 3 while gamepad 2 is source 2, so P2's order is reversed.
constexpr u32 SOURCE_ORDER[3][SOURCES_PER_PLAYER] = {{}, {0, 1}, {3, 2}};

u32 SourceFor(u32 player, u32 index)
{
  return SOURCE_ORDER[(player == 2) ? 2 : 1][index];
}

void CaptureLocalSources(FramePacket* packet)
{
  for (u32 i = 0; i < SOURCES_PER_PLAYER; i++)
  {
    SourceState& source = packet->sources[i];
    if (s_capture)
    {
      s_capture(SourceFor(s_local_player, i), &source.buttons, source.axes.data());
    }
    else
    {
      source.buttons = 0;
      source.axes = {};
    }
  }
}

void ApplySources(u32 player, const FramePacket& packet)
{
  if (!s_apply)
    return;

  for (u32 i = 0; i < SOURCES_PER_PLAYER; i++)
  {
    const SourceState& source = packet.sources[i];
    s_apply(SourceFor(player, i), source.buttons, source.axes.data());
  }
}

u32 ComputeStateCRC(std::vector<PartHash>* parts)
{
  std::vector<u8> data;
  Error error;
  s_marker_snapshot.clear();
  StateWrapper::SetMarkerCallback(CollectMarker, nullptr);
  const bool saved = System::SaveStateToMemory(&data, &error);
  StateWrapper::SetMarkerCallback(nullptr, nullptr);
  if (!saved)
  {
    s_marker_snapshot.clear();
    return 0;
  }

  BuildPartHashes(data, parts);
  s_marker_snapshot.clear();
  return HashBytes(data.data(), data.size());
}

} // namespace

void SetInputCallbacks(CaptureCallback capture, ApplyCallback apply)
{
  s_capture = capture;
  s_apply = apply;
}

void SetInputSessionCallbacks(InputSessionCallback begin, InputSessionCallback end)
{
  s_input_begin = begin;
  s_input_end = end;
}

void SetInputDelay(u32 frames)
{
  std::lock_guard lock(s_mutex);
  s_input_delay = std::min(frames, MAX_INPUT_DELAY);
  INFO_LOG("Netplay input delay: {} frames", s_input_delay);
}

u32 GetInputDelay()
{
  std::lock_guard lock(s_mutex);
  return s_input_delay;
}

void Start(u32 local_player)
{
  std::lock_guard lock(s_mutex);

  s_local_player = (local_player == 2) ? 2 : 1;
  s_remote_player = 3 - s_local_player;
  s_peer_packets.clear();
  s_local_history.clear();
  s_first_frame_valid = false;
  s_local_crcs.clear();
  s_peer_crcs.clear();
  s_outgoing_packets.clear();
  s_outgoing_crcs.clear();
  s_active = true;
  s_cv.notify_all();

  INFO_LOG("Netplay session started: local player {}, remote player {}", s_local_player, s_remote_player);
}

void Stop()
{
  std::lock_guard lock(s_mutex);
  if (!s_active)
    return;

  s_active = false;
  s_cv.notify_all();
  INFO_LOG("Netplay session stopped");
}

bool IsActive()
{
  std::lock_guard lock(s_mutex);
  return s_active;
}

u32 GetLocalPlayer()
{
  std::lock_guard lock(s_mutex);
  return s_local_player;
}

void PushPeerPacket(const FramePacket& packet)
{
  std::lock_guard lock(s_mutex);
  if (!s_active)
    return;

  if (s_peer_packets.size() >= MAX_QUEUED_PACKETS)
    s_peer_packets.erase(s_peer_packets.begin());
  s_peer_packets.emplace(packet.frame, packet);
  s_cv.notify_all();
}

void PushPeerCRC(u32 frame, u32 crc)
{
  std::lock_guard lock(s_mutex);

  const auto it = s_local_crcs.find(frame);
  if (it != s_local_crcs.end())
  {
    if (it->second.crc != crc)
    {
      WARNING_LOG("Netplay DESYNC at frame {}: local {:08x} peer {:08x}", frame, it->second.crc, crc);
      DumpParts(frame, s_local_player, it->second.parts);
    }
    s_local_crcs.erase(it);
    return;
  }

  if (s_peer_crcs.size() >= MAX_QUEUED_CRCS)
    s_peer_crcs.erase(s_peer_crcs.begin());
  s_peer_crcs.emplace(frame, crc);
}

bool PollOutgoingPacket(FramePacket* packet)
{
  std::lock_guard lock(s_mutex);
  if (s_outgoing_packets.empty())
    return false;

  *packet = s_outgoing_packets.front();
  s_outgoing_packets.pop_front();
  return true;
}

bool PollOutgoingCRC(u32* frame, u32* crc)
{
  std::lock_guard lock(s_mutex);
  if (s_outgoing_crcs.empty())
    return false;

  *frame = s_outgoing_crcs.front().first;
  *crc = s_outgoing_crcs.front().second;
  s_outgoing_crcs.pop_front();
  return true;
}

void RequestStateSave(std::string path)
{
  std::lock_guard lock(s_mutex);
  s_pending_save_path = std::move(path);
  s_state_save_complete = false;
  s_state_hold = true;
  s_state_hold_released = false;
}

void ReleaseStateHold()
{
  std::lock_guard lock(s_mutex);
  s_state_hold_released = true;
  s_cv.notify_all();
}

void RequestStateLoad(std::string path, u32 local_player, bool reset_first)
{
  std::lock_guard lock(s_mutex);
  s_pending_load_path = std::move(path);
  s_pending_load_player = local_player;
  s_pending_load_reset = reset_first;
}

bool IsStateSaveComplete()
{
  std::lock_guard lock(s_mutex);
  return s_state_save_complete;
}

void OnFrameBoundary()
{
  // A stopped session gives the pads back to the live input path. This runs on the
  // emulation thread, like the begin below.
  {
    bool end_input = false;
    {
      std::lock_guard lock(s_mutex);
      if (!s_active && s_input_session_begun)
      {
        s_input_session_begun = false;
        end_input = true;
      }
    }
    if (end_input && s_input_end)
      s_input_end();
  }

  // State handover requests are serviced at the boundary even before the session is active:
  // the client joins by loading the host's state.
  {
    std::string save_path;
    std::string load_path;
    u32 load_player = 0;
    bool reset_first = false;
    {
      std::lock_guard lock(s_mutex);
      save_path.swap(s_pending_save_path);
      load_path.swap(s_pending_load_path);
      load_player = s_pending_load_player;
      s_pending_load_player = 0;
      reset_first = s_pending_load_reset;
      s_pending_load_reset = false;
    }

    if (!save_path.empty())
    {
      // Normalize the SPU sample event interval first: it depends on the host audio buffer,
      // which differs between devices, and it is part of the state.
      SPU::UpdateEventIntervalForNetplay();

      // The peer starts exchanging input from this frame, so the input delay timeline
      // starts here as well.
      {
        std::lock_guard lock(s_mutex);
        s_first_frame = System::GetFrameNumber();
        s_first_frame_valid = true;
        s_local_history.clear();
      }

      Error error;
      const bool saved = System::SaveState(save_path.c_str(), &error, false);
      INFO_LOG("Netplay: state save to '{}' {}", save_path, saved ? "complete" : error.GetDescription());

      std::unique_lock lock(s_mutex);
      s_state_save_complete = saved;
      // Hold the machine here until the peer has loaded the state (or the session ends).
      // The peer may still be starting its game, so the wait is generous.
      if (!s_cv.wait_for(lock, std::chrono::seconds(60),
                         [] { return s_state_hold_released || !s_state_hold || !s_active; }))
      {
        WARNING_LOG("Netplay: peer did not acknowledge the state handover; continuing");
      }
      s_state_hold = false;
    }

    if (!load_path.empty())
    {
      if (reset_first)
      {
        // The NVRAM files were just replaced; a reset makes the devices re-read them.
        INFO_LOG("Netplay: resetting the machine before loading the received state");
        System::ResetSystem();
      }

      Error error;
      System::SetAllowNVRAMMismatchOnLoad(true);
      const bool loaded = System::LoadState(load_path.c_str(), &error, false);
      System::SetAllowNVRAMMismatchOnLoad(false);
      if (loaded)
      {
        std::lock_guard lock(s_mutex);
        INFO_LOG("Netplay: state loaded at frame {}", System::GetFrameNumber());
        if (load_player != 0)
        {
          s_local_player = (load_player == 2) ? 2 : 1;
          s_remote_player = 3 - s_local_player;
          s_peer_packets.clear();
          s_local_history.clear();
          s_first_frame = System::GetFrameNumber();
          s_first_frame_valid = true;
          s_local_crcs.clear();
          s_peer_crcs.clear();
          s_outgoing_packets.clear();
          s_outgoing_crcs.clear();
          s_active = true;
          s_cv.notify_all();
          INFO_LOG("Netplay session started from state: local player {}", s_local_player);
        }
      }
      else
      {
        ERROR_LOG("Netplay: state load failed: {}", error.GetDescription());
      }
    }
  }

  if (!s_active)
    return;

  const u32 frame = System::GetFrameNumber();

  FramePacket local;
  local.frame = frame;
  CaptureLocalSources(&local);

  // Hash the settled state of the previous frame at a fixed point, so both peers compare
  // the same boundary. This is a full save state, hence the interval.
  const bool want_crc = ((frame % CRC_INTERVAL) == 0);
  u32 crc = 0;
  std::vector<PartHash> parts;
  if (want_crc)
    crc = ComputeStateCRC(&parts);

  std::unique_lock lock(s_mutex);
  if (!s_active)
    return;

  // The pads are driven by the delayed packets for the whole session, so the live event
  // path is held back (the frontend switches it on here, on the emulation thread).
  if (!s_input_session_begun)
  {
    s_input_session_begun = true;
    lock.unlock();
    if (s_input_begin)
      s_input_begin();
    lock.lock();
  }

  s_outgoing_packets.push_back(local);
  while (s_outgoing_packets.size() > MAX_QUEUED_PACKETS)
    s_outgoing_packets.pop_front();

  s_local_history.emplace(frame, local);

  // Apply the input from `delay` frames ago: by then the peer's packet has had a round trip
  // to arrive, so the frame normally runs without waiting. Both pads use the same delayed
  // frame, which keeps the two machines on identical input pairs.
  const u32 elapsed = (s_first_frame_valid && frame >= s_first_frame) ? (frame - s_first_frame) : 0;
  const u32 delay = std::min(s_input_delay, elapsed);
  const u32 apply_frame = frame - delay;

  if ((frame % 600) == 0)
  {
    INFO_LOG("Netplay frame {}: input delay {}, peer queue {}, local queue {}", frame, delay,
             s_peer_packets.size(), s_local_history.size());
  }

  if (want_crc)
  {
    s_outgoing_crcs.emplace_back(frame, crc);
    while (s_outgoing_crcs.size() > MAX_QUEUED_CRCS)
      s_outgoing_crcs.pop_front();

    const auto peer = s_peer_crcs.find(frame);
    if (peer != s_peer_crcs.end())
    {
      if (peer->second != crc)
      {
        WARNING_LOG("Netplay DESYNC at frame {}: local {:08x} peer {:08x}", frame, crc, peer->second);
        DumpParts(frame, s_local_player, parts);
      }
      s_peer_crcs.erase(peer);
    }
    else
    {
      if (s_local_crcs.size() >= MAX_QUEUED_CRCS)
        s_local_crcs.erase(s_local_crcs.begin());
      s_local_crcs.emplace(frame, LocalCRC{crc, std::move(parts)});
    }
  }

  if (!s_cv.wait_for(lock, std::chrono::milliseconds(FRAME_TIMEOUT_MS),
                     [apply_frame]() { return !s_active || s_peer_packets.count(apply_frame) != 0; }))
  {
    WARNING_LOG("Netplay: peer input timed out at frame {} (waiting for {}), ending the session", frame,
                apply_frame);
    s_active = false;
    s_cv.notify_all();
    return;
  }
  if (!s_active)
    return;

  const FramePacket peer = s_peer_packets[apply_frame];
  const auto local_it = s_local_history.find(apply_frame);
  const FramePacket delayed_local = (local_it != s_local_history.end()) ? local_it->second : local;

  // Keep the applied frame itself: the first frames of a session repeat it until the delay
  // has built up. Anything older is never needed again.
  while (!s_peer_packets.empty() && s_peer_packets.begin()->first < apply_frame)
    s_peer_packets.erase(s_peer_packets.begin());
  while (!s_local_history.empty() && s_local_history.begin()->first < apply_frame)
    s_local_history.erase(s_local_history.begin());

  lock.unlock();
  ApplySources(s_local_player, delayed_local);
  ApplySources(s_remote_player, peer);
}

} // namespace NetplaySession
