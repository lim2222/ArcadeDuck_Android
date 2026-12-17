// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#pragma once

#include "common/types.h"

#include <memory>

class InputSource;

/// Input source fed by the Java frontend (touch overlay and gamepad events).
/// Events are queued from the UI thread and consumed by InputManager::PollSources()
/// on the emulation thread, so all InputManager state stays on one thread.
namespace AndroidInput {

/// Virtual pad button indices shared with the Java frontend.
enum : u32
{
  BUTTON_UP = 0,
  BUTTON_DOWN = 1,
  BUTTON_LEFT = 2,
  BUTTON_RIGHT = 3,
  BUTTON_1 = 4,
  BUTTON_2 = 5,
  BUTTON_3 = 6,
  BUTTON_4 = 7,
  BUTTON_5 = 8,
  BUTTON_6 = 9,
  BUTTON_START = 10,
  BUTTON_COIN = 11,
  BUTTON_L2 = 12,
  BUTTON_R2 = 13,
  BUTTON_L3 = 14,
  BUTTON_R3 = 15,
  BUTTON_TEST = 16,
  BUTTON_SERVICE = 17,
  BUTTON_7 = 18,
  BUTTON_8 = 19,
  START_2 = 20,
  COIN_2 = 21,
  BUTTON_DS_CROSS = 22,
  BUTTON_DS_CIRCLE = 23,
  BUTTON_DS_SQUARE = 24,
  BUTTON_DS_TRIANGLE = 25,
  BUTTON_DS_START = 26,
  BUTTON_DS_SELECT = 27,
  NUM_BUTTONS = 28,
};

/// Virtual pad axis indices shared with the Java frontend.
enum : u32
{
  AXIS_LEFT_X = 0,
  AXIS_LEFT_Y = 1,
  AXIS_RIGHT_X = 2,
  AXIS_RIGHT_Y = 3,
  AXIS_LEFT_TRIGGER = 4,
  AXIS_RIGHT_TRIGGER = 5,
  NUM_AXES = 6,
};

/// Selects which player the touch overlay reports as: 0 = P1 (Android-0), 3 = P2 (Android-3).
void SetTouchSource(u32 source);

/// Queues a touch-overlay button state change. Safe to call from any thread.
void PushButtonEvent(u32 button, bool pressed);

/// Queues a touch-overlay axis value in [-1, 1] (triggers use [0, 1]).
void PushAxisEvent(u32 axis, float value);

/// Queues a physical-gamepad button state change (separate from the touch overlay).
/// controller is 1 or 2 (Android-1 / Android-2).
void PushGamepadButtonEvent(u32 controller, u32 button, bool pressed);

/// Queues a physical-gamepad axis value in [-1, 1].
void PushGamepadAxisEvent(u32 controller, u32 axis, float value);

/// Releases every button and re-centers every axis, e.g. when the app loses focus.
void ReleaseAllEvents();

/// Netplay drives the pads from delayed packets while a lockstep session runs: live events
/// keep updating the captured state but stop reaching the pad. Both run on the CPU thread.
void BeginNetplayInput();
void EndNetplayInput();

} // namespace AndroidInput
