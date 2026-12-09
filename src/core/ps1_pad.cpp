// SPDX-FileCopyrightText: 2026 StillJC
// SPDX-License-Identifier: GPL-3.0-only
//
// PlayStation digital controller on the SIO0 controller port.

#include "ps1_pad.h"
#include "host.h"
#include "sio0.h"

#include "util/input_manager.h"
#include "util/state_wrapper.h"

#include "common/assert.h"
#include "common/bitutils.h"
#include "common/log.h"

#include <array>
#include <cstddef>
#include <string>
#include <vector>

Log_SetChannel(PS1Pad);

namespace PS1Pad {
namespace {

class DigitalController final : public SIO0::Device
{
public:
  enum class State : u8
  {
    Idle,
    Command,
    ButtonsLSB,
    ButtonsMSB,
    Extra
  };

  void Reset() override
  {
    m_logged_selection = false;
    ResetTransferState();
  }

  void ResetTransferState() override
  {
    m_state = State::Idle;
  }

  bool Transfer(u8 data_in, u8* data_out) override
  {
    bool ack = false;
    switch (m_state)
    {
      case State::Idle:
      {
        if (data_in == 0x01)
        {
          *data_out = 0x41; // digital controller
          ack = true;
          m_state = State::Command;
        }
      }
      break;

      case State::Command:
      {
        if (data_in == 0x42)
        {
          if (!m_logged_selection)
          {
            INFO_LOG("PlayStation digital controller selected");
            m_logged_selection = true;
          }

          *data_out = 0x5A;
          ack = true;
          m_state = State::ButtonsLSB;
        }
        else
        {
          *data_out = 0xFF;
          ack = false;
          m_state = State::Idle;
        }
      }
      break;

      case State::ButtonsLSB:
        *data_out = Truncate8(m_buttons);
        ack = true;
        m_state = State::ButtonsMSB;
        break;

      case State::ButtonsMSB:
        *data_out = Truncate8(m_buttons >> 8);
        ack = true;
        m_state = State::Extra;
        break;

      case State::Extra:
        *data_out = 0xFF;
        ack = false;
        m_state = State::Idle;
        break;
    }

    return ack;
  }

  void ResetBindings()
  {
    m_pressed_counts.fill(0);
    m_buttons = 0xFFFF;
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

  bool DoState(StateWrapper& sw)
  {
    u32 state = static_cast<u32>(m_state);
    sw.Do(&state);
    if (sw.HasError())
      return false;

    if (sw.IsReading())
    {
      if (state > static_cast<u32>(State::Extra))
        return false;
      m_state = static_cast<State>(state);
    }

    return true;
  }

  // Active-low button bits of the two response bytes.
  struct ButtonBinding
  {
    const char* key;
    u16 bit;
  };

  static constexpr std::array<ButtonBinding, 14> BUTTON_BINDINGS = {{
    {"Select", 0x0001},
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

private:
  State m_state = State::Idle;
  bool m_logged_selection = false;
  u16 m_buttons = 0xFFFF;
  std::array<u8, BUTTON_BINDINGS.size()> m_pressed_counts = {};
};

DigitalController s_controller;
bool s_active = false;

} // namespace

void Initialize()
{
  if (s_active)
    return;

  s_active = true;
  SIO0::SetController(0, &s_controller);
  ReloadBindings();
}

void Shutdown()
{
  if (!s_active)
    return;

  SIO0::SetController(0, nullptr);
  s_active = false;
}

void ReloadBindings()
{
  // The input manager has just dropped every fixed binding; start from a released pad.
  s_controller.ResetBindings();
  if (!s_active)
    return;

  for (size_t i = 0; i < DigitalController::BUTTON_BINDINGS.size(); i++)
  {
    const DigitalController::ButtonBinding& button = DigitalController::BUTTON_BINDINGS[i];
    for (const std::string& binding : Host::GetStringListSetting("Pad1", button.key))
    {
      InputManager::AddBinding(binding, InputButtonEventHandler{[i](s32 value) {
                                 s_controller.SetButton(i, value > 0);
                               }});
    }
  }
}

void ResetTransferState()
{
  s_controller.ResetTransferState();
}

bool DoState(StateWrapper& sw)
{
  return s_controller.DoState(sw);
}

} // namespace PS1Pad
