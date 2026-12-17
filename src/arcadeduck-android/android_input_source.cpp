// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// Input source for the Android frontend. The Java activity pushes touch and
// gamepad events through JNI; they are queued here and dispatched from
// InputManager::PollSources() on the emulation thread.

#include "android_input_source.h"

#include "common/log.h"
#include "common/string_util.h"

#include "core/netplay_session.h"
#include "core/netplay_spike.h"

#include "util/input_manager.h"
#include "util/input_source.h"

#include <array>
#include <atomic>
#include <deque>
#include <mutex>

Log_SetChannel(AndroidInputSource);

namespace {

constexpr u32 MAX_QUEUED_EVENTS = 256;

// 0 = touch overlay P1, 1 = gamepad 1, 2 = gamepad 2, 3 = touch overlay P2.
constexpr u32 NUM_SOURCES = 4;
constexpr u32 TOUCH_SOURCE_P1 = 0;
constexpr u32 TOUCH_SOURCE_P2 = 3;
std::atomic<u32> s_touch_source{TOUCH_SOURCE_P1};

static_assert(NetplaySpike::INPUT_SOURCE_COUNT == NUM_SOURCES);
static_assert(NetplaySpike::INPUT_BUTTON_COUNT == AndroidInput::NUM_BUTTONS);
static_assert(NetplaySpike::INPUT_AXIS_COUNT == AndroidInput::NUM_AXES);

struct Event
{
  bool is_axis;
  u32 source;
  u32 index;
  float value;
};

std::mutex s_event_mutex;
std::deque<Event> s_events;
std::array<std::array<bool, AndroidInput::NUM_BUTTONS>, NUM_SOURCES> s_button_state = {};
std::array<std::array<float, AndroidInput::NUM_AXES>, NUM_SOURCES> s_axis_state = {};
bool s_source_active = false;

/// Returns the generic binding for a virtual pad button, so the UI can offer
/// automatic controller mapping.
GenericInputBinding GetGenericBindingForButton(u32 button)
{
  switch (button)
  {
    case AndroidInput::BUTTON_UP:
      return GenericInputBinding::DPadUp;
    case AndroidInput::BUTTON_DOWN:
      return GenericInputBinding::DPadDown;
    case AndroidInput::BUTTON_LEFT:
      return GenericInputBinding::DPadLeft;
    case AndroidInput::BUTTON_RIGHT:
      return GenericInputBinding::DPadRight;
    case AndroidInput::BUTTON_1:
      return GenericInputBinding::Cross;
    case AndroidInput::BUTTON_2:
      return GenericInputBinding::Circle;
    case AndroidInput::BUTTON_3:
      return GenericInputBinding::Square;
    case AndroidInput::BUTTON_4:
      return GenericInputBinding::Triangle;
    case AndroidInput::BUTTON_5:
      return GenericInputBinding::L1;
    case AndroidInput::BUTTON_6:
      return GenericInputBinding::R1;
    case AndroidInput::BUTTON_START:
      return GenericInputBinding::Start;
    case AndroidInput::BUTTON_COIN:
      return GenericInputBinding::Select;
    case AndroidInput::BUTTON_L2:
      return GenericInputBinding::L2;
    case AndroidInput::BUTTON_R2:
      return GenericInputBinding::R2;
    case AndroidInput::BUTTON_L3:
      return GenericInputBinding::L3;
    case AndroidInput::BUTTON_R3:
      return GenericInputBinding::R3;
    case AndroidInput::BUTTON_DS_CROSS:
      return GenericInputBinding::Cross;
    case AndroidInput::BUTTON_DS_CIRCLE:
      return GenericInputBinding::Circle;
    case AndroidInput::BUTTON_DS_SQUARE:
      return GenericInputBinding::Square;
    case AndroidInput::BUTTON_DS_TRIANGLE:
      return GenericInputBinding::Triangle;
    case AndroidInput::BUTTON_DS_START:
      return GenericInputBinding::Start;
    case AndroidInput::BUTTON_DS_SELECT:
      return GenericInputBinding::Select;
    default:
      return GenericInputBinding::Unknown;
  }
}

void PushEvent(bool is_axis, u32 source, u32 index, float value)
{
  std::lock_guard lock(s_event_mutex);
  if (!s_source_active || source >= NUM_SOURCES)
    return;

  if (is_axis)
  {
    if (index >= AndroidInput::NUM_AXES || s_axis_state[source][index] == value)
      return;
    s_axis_state[source][index] = value;
  }
  else
  {
    const bool pressed = (value != 0.0f);
    if (index >= AndroidInput::NUM_BUTTONS || s_button_state[source][index] == pressed)
      return;
    s_button_state[source][index] = pressed;
  }

  if (s_events.size() >= MAX_QUEUED_EVENTS)
    s_events.pop_front();
  s_events.push_back(Event{is_axis, source, index, value});
}

NetplaySpike::InputPollState s_last_replayed_state;

// While a netplay session is active the pads are driven from the delayed input packets
// (see NetplaySession); live events are still recorded for capture but not delivered, so
// there is exactly one writer of the pad state.
bool s_netplay_input_active = false;
std::array<std::array<bool, AndroidInput::NUM_BUTTONS>, NUM_SOURCES> s_applied_button_state = {};
std::array<std::array<float, AndroidInput::NUM_AXES>, NUM_SOURCES> s_applied_axis_state = {};

void InvokeButtonEvent(u32 source, u32 button, bool pressed)
{
  const InputBindingKey key =
    InputSource::MakeGenericControllerButtonKey(InputSourceType::Android, source, static_cast<s32>(button));
  InputManager::InvokeEvents(key, pressed ? 1.0f : 0.0f, GetGenericBindingForButton(button));
}

void InvokeAxisEvent(u32 source, u32 axis, float value)
{
  const InputBindingKey key =
    InputSource::MakeGenericControllerAxisKey(InputSourceType::Android, source, static_cast<s32>(axis));
  InputManager::InvokeEvents(key, value, GenericInputBinding::Unknown);
}

/// Copies the live state of a pad source for the netplay input exchange.
void CaptureNetplaySource(u32 source, u32* buttons, float* axes)
{
  *buttons = 0;
  for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
    axes[i] = 0.0f;
  if (source >= NUM_SOURCES)
    return;

  std::lock_guard lock(s_event_mutex);
  for (u32 i = 0; i < AndroidInput::NUM_BUTTONS; i++)
  {
    if (s_button_state[source][i])
      *buttons |= (1u << i);
  }
  for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
    axes[i] = s_axis_state[source][i];
}

/// Applies a pad state to a source and forwards the changes to the InputManager. During a
/// netplay session this is the only writer of the pad state, so it tracks what it applied.
void ApplyNetplaySource(u32 source, u32 buttons, const float* axes)
{
  if (source >= NUM_SOURCES)
    return;

  std::array<bool, AndroidInput::NUM_BUTTONS> old_buttons;
  std::array<float, AndroidInput::NUM_AXES> old_axes;
  {
    std::lock_guard lock(s_event_mutex);
    if (s_netplay_input_active)
    {
      old_buttons = s_applied_button_state[source];
      old_axes = s_applied_axis_state[source];
      for (u32 i = 0; i < AndroidInput::NUM_BUTTONS; i++)
        s_applied_button_state[source][i] = (buttons & (1u << i)) != 0;
      for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
        s_applied_axis_state[source][i] = axes[i];
    }
    else
    {
      old_buttons = s_button_state[source];
      old_axes = s_axis_state[source];
      for (u32 i = 0; i < AndroidInput::NUM_BUTTONS; i++)
        s_button_state[source][i] = (buttons & (1u << i)) != 0;
      for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
        s_axis_state[source][i] = axes[i];
    }
  }

  for (u32 i = 0; i < AndroidInput::NUM_BUTTONS; i++)
  {
    const bool pressed = (buttons & (1u << i)) != 0;
    if (pressed == old_buttons[i])
      continue;

    InvokeButtonEvent(source, i, pressed);
  }

  for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
  {
    if (axes[i] == old_axes[i])
      continue;

    InvokeAxisEvent(source, i, axes[i]);
  }
}

/// Dispatches the difference between the replayed pad state and the last one, so the
/// InputManager sees the same transitions as a live poll.
void DispatchReplayedState(const NetplaySpike::InputPollState& state)
{
  for (u32 source = 0; source < NUM_SOURCES; source++)
  {
    const u32 changed = state.sources[source].buttons ^ s_last_replayed_state.sources[source].buttons;
    for (u32 button = 0; button < AndroidInput::NUM_BUTTONS; button++)
    {
      if ((changed & (1u << button)) == 0)
        continue;

      const InputBindingKey key = InputSource::MakeGenericControllerButtonKey(
        InputSourceType::Android, source, static_cast<s32>(button));
      InputManager::InvokeEvents(key, (state.sources[source].buttons & (1u << button)) ? 1.0f : 0.0f,
                                 GetGenericBindingForButton(button));
    }

    for (u32 axis = 0; axis < AndroidInput::NUM_AXES; axis++)
    {
      if (state.sources[source].axes[axis] == s_last_replayed_state.sources[source].axes[axis])
        continue;

      const InputBindingKey key =
        InputSource::MakeGenericControllerAxisKey(InputSourceType::Android, source, static_cast<s32>(axis));
      InputManager::InvokeEvents(key, state.sources[source].axes[axis], GenericInputBinding::Unknown);
    }
  }

  s_last_replayed_state = state;
}

class AndroidInputSource final : public InputSource
{
public:
  AndroidInputSource() = default;
  ~AndroidInputSource() override = default;

  bool Initialize(SettingsInterface& si, std::unique_lock<std::mutex>& settings_lock) override
  {
    std::lock_guard lock(s_event_mutex);
    s_source_active = true;
    s_events.clear();
    s_button_state = {};
    s_axis_state = {};
    NetplaySession::SetInputCallbacks(&CaptureNetplaySource, &ApplyNetplaySource);
    NetplaySession::SetInputSessionCallbacks(&AndroidInput::BeginNetplayInput, &AndroidInput::EndNetplayInput);
    return true;
  }

  void UpdateSettings(SettingsInterface& si, std::unique_lock<std::mutex>& settings_lock) override {}

  bool ReloadDevices() override { return true; }

  void Shutdown() override
  {
    std::lock_guard lock(s_event_mutex);
    s_source_active = false;
    s_events.clear();
    s_button_state = {};
    s_axis_state = {};
  }

  void PollEvents() override
  {
    std::deque<Event> events;
    std::array<std::array<bool, AndroidInput::NUM_BUTTONS>, NUM_SOURCES> button_state;
    std::array<std::array<float, AndroidInput::NUM_AXES>, NUM_SOURCES> axis_state;
    {
      std::lock_guard lock(s_event_mutex);
      events.swap(s_events);
      button_state = s_button_state;
      axis_state = s_axis_state;
    }

    if (s_netplay_input_active)
    {
      // A netplay session drives the pads from its delayed packets (see BeginNetplayInput);
      // the live events were still recorded above, so capture keeps seeing them.
      return;
    }

    if (NetplaySpike::IsEnabled())
    {
      NetplaySpike::InputPollState spike_state;
      for (u32 source = 0; source < NUM_SOURCES; source++)
      {
        for (u32 button = 0; button < AndroidInput::NUM_BUTTONS; button++)
        {
          if (button_state[source][button])
            spike_state.sources[source].buttons |= (1u << button);
        }
        for (u32 axis = 0; axis < AndroidInput::NUM_AXES; axis++)
          spike_state.sources[source].axes[axis] = axis_state[source][axis];
      }

      if (NetplaySpike::OnInputPoll(&spike_state))
      {
        DispatchReplayedState(spike_state);
        return;
      }
    }

    for (const Event& ev : events)
    {
      if (ev.is_axis)
      {
        const InputBindingKey key =
          InputSource::MakeGenericControllerAxisKey(InputSourceType::Android, ev.source,
                                                    static_cast<s32>(ev.index));
        InputManager::InvokeEvents(key, ev.value, GenericInputBinding::Unknown);
      }
      else
      {
        const InputBindingKey key =
          InputSource::MakeGenericControllerButtonKey(InputSourceType::Android, ev.source,
                                                      static_cast<s32>(ev.index));
        InputManager::InvokeEvents(key, ev.value, GetGenericBindingForButton(ev.index));
      }
    }

    // Axes are level-based: re-report held values so delta-style consumers (light guns,
    // trackballs) keep moving while a stick is held.
    for (u32 source = 0; source < NUM_SOURCES; source++)
    {
      for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
      {
        if (axis_state[source][i] == 0.0f)
          continue;

        const InputBindingKey key =
          InputSource::MakeGenericControllerAxisKey(InputSourceType::Android, source, static_cast<s32>(i));
        InputManager::InvokeEvents(key, axis_state[source][i], GenericInputBinding::Unknown);
      }
    }
  }

  std::optional<InputBindingKey> ParseKeyString(std::string_view device, std::string_view binding) override
  {
    if (!device.starts_with("Android-") || binding.empty())
      return std::nullopt;

    bool invert = false;
    if (binding.ends_with('~'))
    {
      invert = true;
      binding.remove_suffix(1);
    }

    std::optional<InputBindingKey> key =
      InputSource::ParseGenericControllerKey(InputSourceType::Android, device, binding);
    if (key.has_value() && invert)
      key->invert = 1;
    return key;
  }

  TinyString ConvertKeyToString(InputBindingKey key) override
  {
    TinyString ret;
    if (key.source_type != InputSourceType::Android)
      return ret;

    if (key.source_subtype == InputSubclass::ControllerAxis)
    {
      const char* modifier =
        (key.modifier == InputModifier::FullAxis ? "Full" : (key.modifier == InputModifier::Negate ? "-" : "+"));
      ret.format("Android-{}/{}Axis{}{}", static_cast<u32>(key.source_index), modifier, key.data,
                 key.invert ? "~" : "");
    }
    else if (key.source_subtype == InputSubclass::ControllerButton)
    {
      ret.format("Android-{}/Button{}", static_cast<u32>(key.source_index), key.data);
    }

    return ret;
  }

  TinyString ConvertKeyToIcon(InputBindingKey key) override { return TinyString(); }

  std::vector<std::pair<std::string, std::string>> EnumerateDevices() override
  {
    return {{"Android-0", "Android Touch 1"},
            {"Android-1", "Android Gamepad 1"},
            {"Android-2", "Android Gamepad 2"},
            {"Android-3", "Android Touch 2"}};
  }

  std::vector<InputBindingKey> EnumerateMotors() override { return {}; }

  bool GetGenericBindingMapping(std::string_view device, GenericInputBindingMapping* mapping) override
  {
    if (!device.starts_with("Android-"))
      return false;

    const std::optional<s32> source_index = StringUtil::FromChars<s32>(device.substr(8));
    if (!source_index.has_value() || source_index.value() < 0 ||
        source_index.value() >= static_cast<s32>(NUM_SOURCES))
    {
      return false;
    }

    const std::string prefix = std::string(device) + "/";
    mapping->emplace_back(GenericInputBinding::DPadUp, prefix + "Button0");
    mapping->emplace_back(GenericInputBinding::DPadDown, prefix + "Button1");
    mapping->emplace_back(GenericInputBinding::DPadLeft, prefix + "Button2");
    mapping->emplace_back(GenericInputBinding::DPadRight, prefix + "Button3");
    mapping->emplace_back(GenericInputBinding::Cross, prefix + "Button4");
    mapping->emplace_back(GenericInputBinding::Circle, prefix + "Button5");
    mapping->emplace_back(GenericInputBinding::Square, prefix + "Button6");
    mapping->emplace_back(GenericInputBinding::Triangle, prefix + "Button7");
    mapping->emplace_back(GenericInputBinding::L1, prefix + "Button8");
    mapping->emplace_back(GenericInputBinding::R1, prefix + "Button9");
    mapping->emplace_back(GenericInputBinding::Start, prefix + "Button10");
    mapping->emplace_back(GenericInputBinding::Select, prefix + "Button11");
    mapping->emplace_back(GenericInputBinding::L2, prefix + "+Axis4");
    mapping->emplace_back(GenericInputBinding::R2, prefix + "+Axis5");
    mapping->emplace_back(GenericInputBinding::LeftStickUp, prefix + "-Axis1");
    mapping->emplace_back(GenericInputBinding::LeftStickDown, prefix + "+Axis1");
    mapping->emplace_back(GenericInputBinding::LeftStickLeft, prefix + "-Axis0");
    mapping->emplace_back(GenericInputBinding::LeftStickRight, prefix + "+Axis0");
    mapping->emplace_back(GenericInputBinding::RightStickUp, prefix + "-Axis3");
    mapping->emplace_back(GenericInputBinding::RightStickDown, prefix + "+Axis3");
    mapping->emplace_back(GenericInputBinding::RightStickLeft, prefix + "-Axis2");
    mapping->emplace_back(GenericInputBinding::RightStickRight, prefix + "+Axis2");
    return true;
  }

  void UpdateMotorState(InputBindingKey key, float intensity) override {}

  void UpdateMotorState(InputBindingKey large_key, InputBindingKey small_key, float large_intensity,
                        float small_intensity) override
  {
  }
};

} // namespace

std::unique_ptr<InputSource> InputSource::CreateAndroidSource()
{
  return std::make_unique<AndroidInputSource>();
}

void AndroidInput::SetTouchSource(u32 source)
{
  s_touch_source.store((source == TOUCH_SOURCE_P2) ? TOUCH_SOURCE_P2 : TOUCH_SOURCE_P1);
}

void AndroidInput::PushButtonEvent(u32 button, bool pressed)
{
  PushEvent(false, s_touch_source.load(), button, pressed ? 1.0f : 0.0f);
}

void AndroidInput::PushAxisEvent(u32 axis, float value)
{
  PushEvent(true, s_touch_source.load(), axis, value);
}

void AndroidInput::PushGamepadButtonEvent(u32 controller, u32 button, bool pressed)
{
  PushEvent(false, controller, button, pressed ? 1.0f : 0.0f);
}

void AndroidInput::PushGamepadAxisEvent(u32 controller, u32 axis, float value)
{
  PushEvent(true, controller, axis, value);
}

void AndroidInput::BeginNetplayInput()
{
  std::lock_guard lock(s_event_mutex);
  s_netplay_input_active = true;
  for (u32 source = 0; source < NUM_SOURCES; source++)
  {
    s_applied_button_state[source] = s_button_state[source];
    s_applied_axis_state[source] = s_axis_state[source];
  }
}

void AndroidInput::EndNetplayInput()
{
  decltype(s_applied_button_state) applied_buttons;
  decltype(s_applied_axis_state) applied_axes;
  decltype(s_button_state) live_buttons;
  decltype(s_axis_state) live_axes;
  {
    std::lock_guard lock(s_event_mutex);
    if (!s_netplay_input_active)
      return;

    s_netplay_input_active = false;
    applied_buttons = s_applied_button_state;
    applied_axes = s_applied_axis_state;
    live_buttons = s_button_state;
    live_axes = s_axis_state;
  }

  // Bring the pad back to the live state the delayed packets were hiding.
  for (u32 source = 0; source < NUM_SOURCES; source++)
  {
    for (u32 i = 0; i < AndroidInput::NUM_BUTTONS; i++)
    {
      if (live_buttons[source][i] != applied_buttons[source][i])
        InvokeButtonEvent(source, i, live_buttons[source][i]);
    }
    for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
    {
      if (live_axes[source][i] != applied_axes[source][i])
        InvokeAxisEvent(source, i, live_axes[source][i]);
    }
  }
}

void AndroidInput::ReleaseAllEvents()
{
  std::lock_guard lock(s_event_mutex);
  if (!s_source_active)
    return;

  for (u32 source = 0; source < NUM_SOURCES; source++)
  {
    for (u32 i = 0; i < AndroidInput::NUM_BUTTONS; i++)
    {
      if (!s_button_state[source][i])
        continue;
      s_button_state[source][i] = false;
      s_events.push_back(Event{false, source, i, 0.0f});
    }

    for (u32 i = 0; i < AndroidInput::NUM_AXES; i++)
    {
      if (s_axis_state[source][i] == 0.0f)
        continue;
      s_axis_state[source][i] = 0.0f;
      s_events.push_back(Event{true, source, i, 0.0f});
    }
  }
}