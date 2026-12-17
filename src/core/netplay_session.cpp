// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Lockstep netplay core. See netplay_session.h.

#include "netplay_session.h"
#include "system.h"

#include "common/error.h"
#include "common/log.h"

#include "xxhash.h"

#include <algorithm>
#include <chrono>
#include <condition_variable>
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
u32 s_local_base_source = 0;
u32 s_remote_base_source = 2;

CaptureCallback s_capture = nullptr;
ApplyCallback s_apply = nullptr;

std::map<u32, FramePacket> s_peer_packets;
std::map<u32, u32> s_local_crcs;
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

u32 BaseSourceForPlayer(u32 player)
{
  return (player == 1) ? 0 : 2;
}

void CaptureLocalSources(FramePacket* packet)
{
  for (u32 i = 0; i < SOURCES_PER_PLAYER; i++)
  {
    SourceState& source = packet->sources[i];
    if (s_capture)
    {
      s_capture(s_local_base_source + i, &source.buttons, source.axes.data());
    }
    else
    {
      source.buttons = 0;
      source.axes = {};
    }
  }
}

void ApplyPeerSources(const FramePacket& packet)
{
  if (!s_apply)
    return;

  for (u32 i = 0; i < SOURCES_PER_PLAYER; i++)
  {
    const SourceState& source = packet.sources[i];
    s_apply(s_remote_base_source + i, source.buttons, source.axes.data());
  }
}

u32 ComputeStateCRC()
{
  std::vector<u8> data;
  Error error;
  if (!System::SaveStateToMemory(&data, &error))
    return 0;

  return static_cast<u32>(XXH3_64bits(data.data(), data.size()));
}

} // namespace

void SetInputCallbacks(CaptureCallback capture, ApplyCallback apply)
{
  s_capture = capture;
  s_apply = apply;
}

void Start(u32 local_player)
{
  std::lock_guard lock(s_mutex);

  s_local_player = (local_player == 2) ? 2 : 1;
  s_remote_player = 3 - s_local_player;
  s_local_base_source = BaseSourceForPlayer(s_local_player);
  s_remote_base_source = BaseSourceForPlayer(s_remote_player);
  s_peer_packets.clear();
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
    if (it->second != crc)
      WARNING_LOG("Netplay DESYNC at frame {}: local {:08x} peer {:08x}", frame, it->second, crc);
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
      Error error;
      const bool saved = System::SaveState(save_path.c_str(), &error, false);
      INFO_LOG("Netplay: state save to '{}' {}", save_path, saved ? "complete" : error.GetDescription());

      std::unique_lock lock(s_mutex);
      s_state_save_complete = saved;
      // Hold the machine here until the peer has loaded the state.
      s_cv.wait_for(lock, std::chrono::seconds(15), [] { return s_state_hold_released || !s_state_hold; });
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
          s_local_base_source = BaseSourceForPlayer(s_local_player);
          s_remote_base_source = BaseSourceForPlayer(s_remote_player);
          s_peer_packets.clear();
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
  if (want_crc)
    crc = ComputeStateCRC();

  std::unique_lock lock(s_mutex);
  if (!s_active)
    return;

  s_outgoing_packets.push_back(local);
  while (s_outgoing_packets.size() > MAX_QUEUED_PACKETS)
    s_outgoing_packets.pop_front();

  if (want_crc)
  {
    s_outgoing_crcs.emplace_back(frame, crc);
    while (s_outgoing_crcs.size() > MAX_QUEUED_CRCS)
      s_outgoing_crcs.pop_front();

    const auto peer = s_peer_crcs.find(frame);
    if (peer != s_peer_crcs.end())
    {
      if (peer->second != crc)
        WARNING_LOG("Netplay DESYNC at frame {}: local {:08x} peer {:08x}", frame, crc, peer->second);
      s_peer_crcs.erase(peer);
    }
    else
    {
      if (s_local_crcs.size() >= MAX_QUEUED_CRCS)
        s_local_crcs.erase(s_local_crcs.begin());
      s_local_crcs.emplace(frame, crc);
    }
  }

  if (!s_cv.wait_for(lock, std::chrono::milliseconds(FRAME_TIMEOUT_MS),
                     [frame]() { return !s_active || s_peer_packets.count(frame) != 0; }))
  {
    WARNING_LOG("Netplay: peer input timed out at frame {}, ending the session", frame);
    s_active = false;
    s_cv.notify_all();
    return;
  }
  if (!s_active)
    return;

  const FramePacket peer = s_peer_packets[frame];
  s_peer_packets.erase(frame);

  // Drop anything clearly in the past.
  while (!s_peer_packets.empty() && s_peer_packets.begin()->first < frame)
    s_peer_packets.erase(s_peer_packets.begin());

  lock.unlock();
  ApplyPeerSources(peer);
}

} // namespace NetplaySession
