// SPDX-FileCopyrightText: 2019-2024 Connor McLaughlin <stenzek@gmail.com>
// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Modified for ArcadeDuck by lim2222, 2026.
//
// PlayStation DualShock controller on the SIO0 controller port.
//
// The pad starts in digital mode (ID 0x41), so games that only understand a
// digital controller keep working. A game that wants analog sends the 0x43
// configuration command and then 0x44 to switch modes, exactly like a real
// DualShock; after that the pad identifies as 0x73 and reports the sticks.

#include "ps1_pad.h"
#include "host.h"
#include "sio0.h"

#include "util/input_manager.h"
#include "util/state_wrapper.h"

#include "common/assert.h"
#include "common/bitutils.h"
#include "common/log.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <string>
#include <utility>
#include <vector>

Log_SetChannel(PS1Pad);

namespace PS1Pad {
namespace {

RumbleCallback s_rumble_callback;

enum class Mode : u8
{
  Auto,
  Digital,
  Analog
};

class AnalogController final : public SIO0::Device
{
public:
  enum class Command : u8
  {
    Idle,
    Ready,
    ReadPad,
    ConfigModeSetMode,
    SetAnalogMode,
    GetAnalogMode,
    Command46,
    Command47,
    Command4C,
    Command4D
  };

  // Active-low button bits of the two response bytes.
  struct ButtonBinding
  {
    const char* key;
    u16 bit;
  };

  static constexpr std::array<ButtonBinding, 16> BUTTON_BINDINGS = {{
    {"Select", 0x0001},
    {"L3", 0x0002},
    {"R3", 0x0004},
    {"Start", 0x0008},
    {"Up", 0x0010},
    {"Right", 0x0020},
    {"Down", 0x0040},
    {"Left", 0x0080},
    {"L2", 0x0100},
    {"R2", 0x0200},
    {"L1", 0x0400},
    {"R1", 0x0800},
    {"Triangle", 0x1000},
    {"Circle", 0x2000},
    {"Cross", 0x4000},
    {"Square", 0x8000},
  }};

  struct AxisBinding
  {
    const char* key;
    u32 index;
  };

  static constexpr std::array<AxisBinding, 4> AXIS_BINDINGS = {{
    {"LeftX", 0},
    {"LeftY", 1},
    {"RightX", 2},
    {"RightY", 3},
  }};

  void Reset() override
  {
    m_logged_selection = false;
    m_configuration_mode = false;
    m_analog_locked = false;
    m_analog_mode = (m_mode == Mode::Analog);
    m_rumble_config.fill(0xFF);
    m_rumble_config_large_motor_index = -1;
    m_rumble_config_small_motor_index = -1;
    SetMotorState(0, 0);
    SetMotorState(1, 0);
    ResetTransferState();
  }

  void SetPort(u32 port) { m_port = port; }

  void SetMode(Mode mode)
  {
    m_mode = mode;
    m_configuration_mode = false;
    m_analog_locked = false;
    m_analog_mode = (mode == Mode::Analog);

    // Enter analog mode with a neutral pad. Stale stick/button values would otherwise
    // be seen by the game the moment the extra axis bytes start being reported.
    m_buttons = 0xFFFF;
    m_pressed_counts.fill(0);
    m_axes.fill(0x80);
    ResetTransferState();
  }

  void ResetTransferState() override
  {
    m_command = Command::Idle;
    m_step = 0;
  }

  bool Transfer(u8 data_in, u8* data_out) override
  {
    if (m_command == Command::Idle)
    {
      *data_out = 0xFF;
      if (data_in != 0x01)
        return false;

      m_step = 0;
      m_command = Command::Ready;
      return true;
    }

    m_rx[m_step] = data_in;
    switch (m_command)
    {
      case Command::Ready:
      {
        switch (data_in)
        {
          case 0x42: // read pad
            BeginCommand(Command::ReadPad);
            if (!m_logged_selection)
            {
              INFO_LOG("PlayStation controller selected ({})", m_analog_mode ? "analog" : "digital");
              m_logged_selection = true;
            }
            break;

          case 0x43: // configuration mode
            // A plain digital pad has no configuration mode.
            if (m_mode == Mode::Digital)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::ConfigModeSetMode);
            break;

          case 0x44: // set analog mode
            if (!m_configuration_mode)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::SetAnalogMode);
            break;

          case 0x45: // get analog mode
            if (!m_configuration_mode)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::GetAnalogMode);
            m_tx[2] = 0x01;
            m_tx[3] = 0x02;
            m_tx[4] = m_analog_mode ? 0x01 : 0x00;
            m_tx[5] = 0x02;
            m_tx[6] = 0x01;
            m_tx[7] = 0x00;
            break;

          case 0x46:
            if (!m_configuration_mode)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::Command46);
            break;

          case 0x47:
            if (!m_configuration_mode)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::Command47);
            break;

          case 0x4C:
            if (!m_configuration_mode)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::Command4C);
            break;

          case 0x4D:
            if (!m_configuration_mode)
            {
              *data_out = 0xFF;
              return false;
            }
            BeginCommand(Command::Command4D);
            m_tx[2] = 0xFF;
            m_tx[3] = 0xFF;
            m_tx[4] = 0xFF;
            m_tx[5] = 0xFF;
            m_tx[6] = 0xFF;
            m_tx[7] = 0xFF;
            break;

          default:
            *data_out = 0xFF;
            return false;
        }
      }
      break;

      case Command::ReadPad:
      {
        // If the host starts the next poll before reading the analog-only bytes,
        // resynchronize instead of feeding it axis data as command bytes.
        if (m_step >= 4 && data_in == 0x01)
        {
          m_command = Command::Ready;
          m_step = 0;
          m_tx.fill(0);
          m_rx.fill(0);
          *data_out = 0xFF;
          return true;
        }

        switch (m_step)
        {
          case 2:
            m_tx[2] = Truncate8(m_buttons);
            break;
          case 3:
            m_tx[3] = Truncate8(m_buttons >> 8);
            break;
          case 4:
            if (m_configuration_mode || m_analog_mode)
              m_tx[4] = m_axes[2];
            break;
          case 5:
            if (m_configuration_mode || m_analog_mode)
              m_tx[5] = m_axes[3];
            break;
          case 6:
            if (m_configuration_mode || m_analog_mode)
              m_tx[6] = m_axes[0];
            break;
          case 7:
            if (m_configuration_mode || m_analog_mode)
              m_tx[7] = m_axes[1];
            break;
        }

        // Bytes 3-7 carry the rumble strengths when the game configured them.
        if (m_step >= 3)
          SetMotorStateForConfigIndex(static_cast<int>(m_step) - 2, data_in);
      }
      break;

      case Command::ConfigModeSetMode:
      {
        if (m_step == 2 && m_mode != Mode::Digital)
          m_configuration_mode = (data_in == 0x01);
      }
      break;

      case Command::SetAnalogMode:
      {
        if (m_step == 2 && m_mode != Mode::Digital && (data_in == 0x00 || data_in == 0x01))
          SetAnalogMode(data_in == 0x01);
        else if (m_step == 3 && (data_in == 0x02 || data_in == 0x03))
          m_analog_locked = (data_in == 0x03);
      }
      break;

      case Command::GetAnalogMode:
        break;

      case Command::Command46:
      {
        if (m_step == 2)
        {
          if (data_in == 0x00)
          {
            m_tx[4] = 0x01;
            m_tx[5] = 0x02;
            m_tx[6] = 0x00;
            m_tx[7] = 0x0A;
          }
          else if (data_in == 0x01)
          {
            m_tx[4] = 0x01;
            m_tx[5] = 0x01;
            m_tx[6] = 0x01;
            m_tx[7] = 0x14;
          }
        }
      }
      break;

      case Command::Command47:
      {
        if (m_step == 2 && data_in != 0x00)
        {
          m_tx[4] = 0x00;
          m_tx[5] = 0x00;
          m_tx[6] = 0x00;
          m_tx[7] = 0x00;
        }
      }
      break;

      case Command::Command4C:
      {
        if (m_step == 2)
        {
          if (data_in == 0x00)
            m_tx[5] = 0x04;
          else if (data_in == 0x01)
            m_tx[5] = 0x07;
        }
      }
      break;

      case Command::Command4D:
      {
        const int rumble_index = static_cast<int>(m_step) - 2;
        if (rumble_index >= 0 && rumble_index < static_cast<int>(m_rumble_config.size()))
        {
          m_tx[m_step] = m_rumble_config[rumble_index];
          m_rumble_config[rumble_index] = data_in;
          if (data_in == 0x00)
            m_rumble_config_small_motor_index = rumble_index;
          else if (data_in == 0x01)
            m_rumble_config_large_motor_index = rumble_index;
        }

        if (m_step == 7)
        {
          if (m_rumble_config_large_motor_index == -1)
            SetMotorState(1, 0);
          if (m_rumble_config_small_motor_index == -1)
            SetMotorState(0, 0);
        }
      }
      break;

      default:
        break;
    }

    *data_out = m_tx[m_step];
    // A response length of zero is a legitimate state right after a reset, before the first
    // command byte; keep the step at zero instead of dividing by it.
    m_step = (m_response_length != 0) ? ((m_step + 1) % m_response_length) : 0;
    const bool ack = (m_step != 0);
    if (m_step == 0)
    {
      m_command = Command::Idle;
      m_tx.fill(0);
      m_rx.fill(0);
    }
    return ack;
  }

  void ResetBindings()
  {
    m_pressed_counts.fill(0);
    m_buttons = 0xFFFF;
    m_axes.fill(0x80);
  }

  void SetButton(size_t index, bool pressed)
  {
    DebugAssert(index < BUTTON_BINDINGS.size());
    u8& count = m_pressed_counts[index];
    const u16 bit = BUTTON_BINDINGS[index].bit;

    if (pressed)
    {
      if (count == 0)
        m_buttons &= ~bit;
      if (count != 255)
        count++;
    }
    else if (count != 0)
    {
      count--;
      if (count == 0)
        m_buttons |= bit;
    }
  }

  void SetAxis(size_t index, float value)
  {
    DebugAssert(index < m_axes.size());
    // Axis handlers deliver a full axis as 0..1.
    m_axes[index] = static_cast<u8>(std::lround(std::clamp(value, 0.0f, 1.0f) * 255.0f));
  }

  bool DoState(StateWrapper& sw)
  {
    if (sw.GetVersion() < 81)
    {
      // Version 80 stored only the digital pad's state enum.
      u32 old_state = 0;
      sw.Do(&old_state);
      if (sw.IsReading())
        ResetTransferState();
      return !sw.HasError();
    }

    u32 command = static_cast<u32>(m_command);
    sw.Do(&command);
    sw.Do(&m_step);
    sw.Do(&m_response_length);
    sw.Do(&m_analog_mode);
    sw.Do(&m_configuration_mode);
    sw.Do(&m_analog_locked);
    sw.DoArray(m_tx.data(), m_tx.size());
    sw.DoArray(m_rx.data(), m_rx.size());
    if (sw.HasError())
      return false;

    if (sw.IsReading())
    {
      // response_length is 0 until the first command byte arrives, which is the normal state
      // of an unused pad (arcade boards have their own inputs), so it is not an error.
      if (command > static_cast<u32>(Command::Command4D) || m_step >= std::size(m_tx) ||
          m_response_length > m_tx.size())
      {
        ERROR_LOG("PS1Pad port {}: unusable state command={:#04x} step={} response_length={} analog={} config={} "
                  "locked={}",
                  m_port, command, m_step, m_response_length, m_analog_mode, m_configuration_mode, m_analog_locked);
        return false;
      }

      m_command = static_cast<Command>(command);
      if (m_command == Command::Idle)
        m_step = 0;
    }

    return true;
  }

private:
  static constexpr u32 MAX_RESPONSE_LENGTH = 8;
  static constexpr u8 STATUS_BYTE = 0x5A;

  u8 GetResponseNumHalfwords() const
  {
    return (m_configuration_mode || m_analog_mode) ? 0x3 : 0x1;
  }

  u8 GetIDByte() const
  {
    const u8 mode = m_configuration_mode ? 0xF : (m_analog_mode ? 0x7 : 0x4);
    return static_cast<u8>((mode << 4) | GetResponseNumHalfwords());
  }

  void BeginCommand(Command command)
  {
    m_command = command;
    m_step = 0;
    m_response_length = (static_cast<u32>(GetResponseNumHalfwords()) + 1u) * 2u;
    m_tx.fill(0);
    m_tx[0] = GetIDByte();
    m_tx[1] = STATUS_BYTE;
  }

  void SetAnalogMode(bool enabled)
  {
    if (m_analog_mode == enabled)
      return;

    INFO_LOG("Controller switched to {} mode", enabled ? "analog" : "digital");
    m_analog_mode = enabled;
  }

  void SetMotorState(u32 motor, u8 value)
  {
    if (m_motor_state[motor] == value)
      return;

    m_motor_state[motor] = value;
    if (s_rumble_callback)
      s_rumble_callback(m_port, m_motor_state[1], m_motor_state[0]);
  }

  void SetMotorStateForConfigIndex(int index, u8 value)
  {
    if (index == m_rumble_config_small_motor_index)
      SetMotorState(0, (value & 0x01) ? 255 : 0);
    else if (index == m_rumble_config_large_motor_index)
      SetMotorState(1, value);
  }

  u32 m_port = 0;
  std::array<u8, 6> m_rumble_config = {};
  std::array<u8, 2> m_motor_state = {};
  int m_rumble_config_large_motor_index = -1;
  int m_rumble_config_small_motor_index = -1;
  Mode m_mode = Mode::Auto;
  Command m_command = Command::Idle;
  u32 m_step = 0;
  u32 m_response_length = 0;
  std::array<u8, MAX_RESPONSE_LENGTH> m_tx = {};
  std::array<u8, MAX_RESPONSE_LENGTH> m_rx = {};
  bool m_analog_mode = false;
  bool m_configuration_mode = false;
  bool m_analog_locked = false;
  bool m_logged_selection = false;
  u16 m_buttons = 0xFFFF;
  std::array<u8, BUTTON_BINDINGS.size()> m_pressed_counts = {};
  std::array<u8, AXIS_BINDINGS.size()> m_axes = {0x80, 0x80, 0x80, 0x80};
};

std::array<AnalogController, SIO0::NUM_PORTS> s_controllers;
bool s_active = false;

} // namespace

void Initialize()
{
  if (s_active)
    return;

  s_active = true;
  for (u32 port = 0; port < SIO0::NUM_PORTS; port++)
  {
    s_controllers[port].SetPort(port);
    SIO0::SetController(port, &s_controllers[port]);
  }
  ReloadModeFromSettings();
  ReloadBindings();
}

void ReloadModeFromSettings()
{
  for (u32 port = 0; port < SIO0::NUM_PORTS; port++)
  {
    const std::string section = "Pad" + std::to_string(port + 1);
    const std::string mode = Host::GetStringSettingValue(section.c_str(), "Mode", "auto");
    if (mode == "digital")
      s_controllers[port].SetMode(Mode::Digital);
    else if (mode == "analog")
      s_controllers[port].SetMode(Mode::Analog);
    else
      s_controllers[port].SetMode(Mode::Auto);
  }
}

void Shutdown()
{
  for (u32 port = 0; port < SIO0::NUM_PORTS; port++)
  {
    if (s_rumble_callback)
      s_rumble_callback(port, 0, 0);
  }

  if (!s_active)
    return;

  for (u32 port = 0; port < SIO0::NUM_PORTS; port++)
    SIO0::SetController(port, nullptr);
  s_active = false;
}

void SetRumbleCallback(RumbleCallback callback)
{
  s_rumble_callback = std::move(callback);
}

void ReloadBindings()
{
  // The input manager has just dropped every fixed binding; start from released pads.
  for (AnalogController& controller : s_controllers)
    controller.ResetBindings();
  if (!s_active)
    return;

  for (u32 port = 0; port < SIO0::NUM_PORTS; port++)
  {
    // PadN is the touch overlay, PadNGamepad the physical controller.
    const std::string touch_section = "Pad" + std::to_string(port + 1);
    const std::string gamepad_section = touch_section + "Gamepad";
    const std::string sections[] = {touch_section, gamepad_section};

    for (size_t i = 0; i < AnalogController::BUTTON_BINDINGS.size(); i++)
    {
      const AnalogController::ButtonBinding& button = AnalogController::BUTTON_BINDINGS[i];
      for (const std::string& section : sections)
      {
        for (const std::string& binding : Host::GetStringListSetting(section.c_str(), button.key))
        {
          InputManager::AddBinding(binding, InputButtonEventHandler{[port, i](s32 value) {
                                     s_controllers[port].SetButton(i, value > 0);
                                   }});
        }
      }
    }

    for (const AnalogController::AxisBinding& axis : AnalogController::AXIS_BINDINGS)
    {
      for (const std::string& section : sections)
      {
        for (const std::string& binding : Host::GetStringListSetting(section.c_str(), axis.key))
        {
          InputManager::AddBinding(binding, InputAxisEventHandler{[port, index = axis.index](float value) {
                                     s_controllers[port].SetAxis(index, value);
                                   }});
        }
      }
    }
  }
}

void ResetTransferState()
{
  for (AnalogController& controller : s_controllers)
    controller.ResetTransferState();
}

bool DoState(StateWrapper& sw)
{
  if (sw.GetVersion() < 82)
  {
    // Older states stored only the first controller.
    if (!s_controllers[0].DoState(sw))
      return false;
    if (sw.IsReading())
      s_controllers[1].Reset();
    return !sw.HasError();
  }

  for (AnalogController& controller : s_controllers)
  {
    if (!controller.DoState(sw))
      return false;
  }
  return !sw.HasError();
}

} // namespace PS1Pad
