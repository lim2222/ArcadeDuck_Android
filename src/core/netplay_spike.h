// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Frame-synchronised netplay determinism experiment.
//
// Everything here is driven by the "NetplaySpike" section of the settings INI and is off by
// default, so normal emulation is unaffected. The module records/replays the full pad state at
// the input poll boundary, hashes the machine state every N frames, and can pin the settings and
// clock values that would otherwise differ between two devices.

#pragma once

#include "common/types.h"

#include <array>
#include <ctime>
#include <string>
#include <string_view>
#include <vector>

namespace NetplaySpike {

// Matches AndroidInput: four sources (touch P1/P2, gamepad 1/2), 28 buttons, 6 axes.
constexpr u32 INPUT_SOURCE_COUNT = 4;
constexpr u32 INPUT_BUTTON_COUNT = 28;
constexpr u32 INPUT_AXIS_COUNT = 6;

struct InputSourceState
{
  u32 buttons = 0;
  std::array<float, INPUT_AXIS_COUNT> axes = {};
};

struct InputPollState
{
  std::array<InputSourceState, INPUT_SOURCE_COUNT> sources = {};
};

/// Reads the configuration. Safe to call more than once; later calls are ignored.
void Initialize();

bool IsEnabled();
bool IsRecordingInput();
bool IsReplayingInput();

/// Called from the input source at the frame boundary.
/// When recording, 'state' is logged. When replaying, 'state' is replaced with the recorded
/// state and true is returned, meaning the caller should dispatch exactly this state instead of
/// the live events. Returns false when the live events should be dispatched.
bool OnInputPoll(InputPollState* state);

/// Called once per emulated frame, after the frame ran, when the spike is enabled.
void OnFrameComplete();

/// Pins the settings and clock values that would otherwise differ between machines.
/// Called before the machine is booted.
void ApplyFixedSettings();

/// Logs the netplay compatibility signature (game, media, build, settings).
void LogCompatibilitySignature();

/// Real-time source override for arcade RTC chips. Returns 'now' unless the spike pins the clock.
std::time_t GetEffectiveTime(std::time_t now);

/// Fills 'local' with the cabinet calendar clock: the host's local time normally, or a pinned
/// UTC time when the spike pins the clock.
void GetEffectiveLocalTime(std::tm* local);

} // namespace NetplaySpike
