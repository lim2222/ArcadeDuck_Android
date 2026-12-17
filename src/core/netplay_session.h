// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Lockstep netplay core.
//
// Both peers run the same arcade game locally. At every frame boundary the emulation
// thread captures its own pad sources, exchanges them with the peer and applies the
// peer's sources for the frame it is about to run. A fixed input delay (chosen from the
// measured round trip) lets the peer's packets arrive ahead of time instead of stalling
// every frame; both pads are delayed by the same amount, so the two machines always feed
// the game the same input pair for the same frame. The network layer (Java) moves the
// packets over TCP and owns discovery, pairing and the compatibility handshake.
//
// This mirrors MAME's netplay in spirit: lockstep with a start-of-session handshake and
// periodic state checksums; rollback is not implemented.

#pragma once

#include "common/types.h"

#include <array>

namespace NetplaySession {

constexpr u32 AXIS_COUNT = 6;
constexpr u32 SOURCES_PER_PLAYER = 2; // touch + gamepad of one player
constexpr u32 CRC_INTERVAL = 30;
constexpr u32 MAX_INPUT_DELAY = 20;

struct SourceState
{
  u32 buttons = 0;
  std::array<float, AXIS_COUNT> axes = {};
};

struct FramePacket
{
  u32 frame = 0;
  std::array<SourceState, SOURCES_PER_PLAYER> sources = {};
};

/// Copies the live state of a pad source (frontend callback, indexes AndroidInput sources).
using CaptureCallback = void (*)(u32 source, u32* buttons, float* axes);

/// Applies a pad source state (frontend callback, same source indexes).
using ApplyCallback = void (*)(u32 source, u32 buttons, const float* axes);

/// Runs when a session starts/stops driving the pads from exchanged packets.
using InputSessionCallback = void (*)();

void SetInputCallbacks(CaptureCallback capture, ApplyCallback apply);
void SetInputSessionCallbacks(InputSessionCallback begin, InputSessionCallback end);

/// Frames of input delay. Both peers must use the same value; the delay absorbs the
/// network round trip so frames are not stalled waiting for the peer.
void SetInputDelay(u32 frames);
u32 GetInputDelay();

/// Starts a lockstep session as player 1 or 2. The peer plays the other slot.
void Start(u32 local_player);
void Stop();
bool IsActive();
u32 GetLocalPlayer();

// --- called by the network thread ---

/// Queues the peer's pad state for a frame (later duplicates are ignored).
void PushPeerPacket(const FramePacket& packet);
void PushPeerCRC(u32 frame, u32 crc);

/// Pops the next packet the network thread should send. Returns false when empty.
bool PollOutgoingPacket(FramePacket* packet);
bool PollOutgoingCRC(u32* frame, u32* crc);

/// Start-of-session state handover. The request is serviced on the emulation thread at the
/// next frame boundary, which is the only place a save state may be touched.
/// RequestStateSave() holds the machine at that boundary until ReleaseStateHold().
void RequestStateSave(std::string path);
void ReleaseStateHold();

/// Loads a received state and joins the session at the loaded frame, atomically at the
/// next frame boundary.
void RequestStateLoad(std::string path, u32 local_player, bool reset_first = false);

/// True once a requested state save has been written (the host can then send the file).
bool IsStateSaveComplete();

// --- called by the emulation thread ---

/// Frame boundary hook: exchange input, then let the frame run.
void OnFrameBoundary();

} // namespace NetplaySession
