// SPDX-FileCopyrightText: 2019-2024 Connor McLaughlin <stenzek@gmail.com>
// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Modified for ArcadeDuck by lim2222, 2026.
//
// PlayStation controller/memory card serial port (SIO0, 0x1F801040).

#include "sio0.h"
#include "interrupt_controller.h"
#include "system.h"
#include "timing_event.h"

#include "util/state_wrapper.h"

#include "common/bitfield.h"
#include "common/bitutils.h"
#include "common/log.h"

#include <algorithm>
#include <array>
#include <memory>

Log_SetChannel(SIO0);

namespace SIO0 {
namespace {

enum class TransferState : u8
{
  Idle,
  Transferring,
  WaitingForACK
};

enum class ActiveDevice : u8
{
  None,
  Controller,
  MemoryCard
};

union JOY_CTRL
{
  u16 bits;

  BitField<u16, bool, 0, 1> TXEN;
  BitField<u16, bool, 1, 1> SELECT;
  BitField<u16, bool, 2, 1> RXEN;
  BitField<u16, bool, 4, 1> ACK;
  BitField<u16, bool, 6, 1> RESET;
  BitField<u16, u8, 8, 2> RXIMODE;
  BitField<u16, bool, 10, 1> TXINTEN;
  BitField<u16, bool, 11, 1> RXINTEN;
  BitField<u16, bool, 12, 1> ACKINTEN;
  BitField<u16, u8, 13, 1> SLOT;
};

union JOY_STAT
{
  u32 bits;

  BitField<u32, bool, 0, 1> TXRDY;
  BitField<u32, bool, 1, 1> RXFIFONEMPTY;
  BitField<u32, bool, 2, 1> TXDONE;
  BitField<u32, bool, 7, 1> ACKINPUT;
  BitField<u32, bool, 9, 1> INTR;
  BitField<u32, u32, 11, 21> TMR;
};

union JOY_MODE
{
  u16 bits;

  BitField<u16, u8, 0, 2> reload_factor;
};

struct Port
{
  Device* controller = nullptr;
  Device* memory_card = nullptr;
};

} // namespace

static bool CanTransfer();
static TickCount GetTransferTicks();
static void UpdateJoyStat();
static void SoftReset();
static void BeginTransfer();
static void TransferEvent(void* param, TickCount ticks, TickCount ticks_late);
static void DoTransfer();
static void DoACK();
static void EndTransfer();
static void ResetDeviceTransferState();

static std::array<Port, NUM_PORTS> s_ports;
static std::unique_ptr<TimingEvent> s_transfer_event;

static JOY_CTRL s_JOY_CTRL = {};
static JOY_STAT s_JOY_STAT = {};
static JOY_MODE s_JOY_MODE = {};
static u16 s_JOY_BAUD = 0;

static TransferState s_transfer_state = TransferState::Idle;
static ActiveDevice s_active_device = ActiveDevice::None;
static u8 s_receive_buffer = 0;
static u8 s_transmit_buffer = 0;
static u8 s_transmit_value = 0;
static bool s_receive_buffer_full = false;
static bool s_transmit_buffer_full = false;

} // namespace SIO0

void SIO0::Initialize()
{
  s_transfer_event = std::make_unique<TimingEvent>("SIO0 Transfer", 1, 1, TransferEvent, nullptr);
  s_transfer_event->Deactivate();
  Reset();
}

void SIO0::Shutdown()
{
  if (s_transfer_event)
    s_transfer_event->Deactivate();
  s_transfer_event.reset();
  s_ports = {};
  s_active_device = ActiveDevice::None;
  s_transfer_state = TransferState::Idle;
}

void SIO0::Reset()
{
  for (const Port& port : s_ports)
  {
    if (port.controller)
      port.controller->Reset();
    if (port.memory_card)
      port.memory_card->Reset();
  }

  SoftReset();
}

void SIO0::SetController(u32 port, Device* device)
{
  if (port >= NUM_PORTS)
    return;

  // A device change resets the bus so a half-finished transaction cannot leak into the new device.
  if (s_ports[port].controller != device)
    ResetDeviceTransferState();

  s_ports[port].controller = device;
}

void SIO0::SetMemoryCard(u32 port, Device* device)
{
  if (port >= NUM_PORTS)
    return;

  if (s_ports[port].memory_card != device)
    ResetDeviceTransferState();

  s_ports[port].memory_card = device;
}

u32 SIO0::ReadRegister(u32 offset)
{
  switch (offset)
  {
    case 0x00: // JOY_DATA
    {
      if (IsTransmitting())
        s_transfer_event->InvokeEarly();

      const u8 value = s_receive_buffer_full ? s_receive_buffer : 0xFF;
      s_receive_buffer_full = false;
      UpdateJoyStat();

      return ZeroExtend32(value) | (ZeroExtend32(value) << 8) | (ZeroExtend32(value) << 16) |
             (ZeroExtend32(value) << 24);
    }

    case 0x04: // JOY_STAT
    {
      if (IsTransmitting())
        s_transfer_event->InvokeEarly();

      const u32 bits = s_JOY_STAT.bits;
      s_JOY_STAT.ACKINPUT = false;
      return bits;
    }

    case 0x08: // JOY_MODE
      return ZeroExtend32(s_JOY_MODE.bits);

    case 0x0A: // JOY_CTRL
      return ZeroExtend32(s_JOY_CTRL.bits);

    case 0x0E: // JOY_BAUD
      return ZeroExtend32(s_JOY_BAUD);

    [[unlikely]] default:
      ERROR_LOG("Unknown register read: 0x{:X}", offset);
      return UINT32_C(0xFFFFFFFF);
  }
}

void SIO0::WriteRegister(u32 offset, u32 value)
{
  switch (offset)
  {
    case 0x00: // JOY_DATA
    {
      if (s_transmit_buffer_full)
        WARNING_LOG("TX buffer overrun, byte 0x{:02X} lost", Truncate8(value));

      s_transmit_buffer = Truncate8(value);
      s_transmit_buffer_full = true;

      if (!IsTransmitting() && CanTransfer())
        BeginTransfer();

      return;
    }

    case 0x0A: // JOY_CTRL
    {
      s_JOY_CTRL.bits = Truncate16(value);
      if (s_JOY_CTRL.RESET)
      {
        SoftReset();
        return;
      }

      if (s_JOY_CTRL.ACK)
      {
        s_JOY_STAT.INTR = false;
        InterruptController::SetLineState(InterruptController::IRQ::PAD, false);
      }

      if (!s_JOY_CTRL.SELECT)
        ResetDeviceTransferState();

      if (!s_JOY_CTRL.SELECT || !s_JOY_CTRL.TXEN)
      {
        if (IsTransmitting())
          EndTransfer();
      }
      else if (!IsTransmitting() && CanTransfer())
      {
        BeginTransfer();
      }

      UpdateJoyStat();
      return;
    }

    case 0x08: // JOY_MODE
      s_JOY_MODE.bits = Truncate16(value);
      return;

    case 0x0E: // JOY_BAUD
      s_JOY_BAUD = Truncate16(value);
      return;

    [[unlikely]] default:
      ERROR_LOG("Unknown register write: 0x{:X} <- 0x{:08X}", offset, value);
      return;
  }
}

bool SIO0::IsTransmitting()
{
  return s_transfer_state != TransferState::Idle;
}

bool SIO0::DoState(StateWrapper& sw)
{
  u32 transfer_state = static_cast<u32>(s_transfer_state);
  u32 active_device = static_cast<u32>(s_active_device);
  sw.Do(&transfer_state);
  sw.Do(&active_device);
  sw.Do(&s_JOY_CTRL.bits);
  sw.Do(&s_JOY_STAT.bits);
  sw.Do(&s_JOY_MODE.bits);
  sw.Do(&s_JOY_BAUD);
  sw.Do(&s_receive_buffer);
  sw.Do(&s_transmit_buffer);
  sw.Do(&s_receive_buffer_full);
  sw.Do(&s_transmit_buffer_full);

  if (sw.HasError())
    return false;

  if (sw.IsReading())
  {
    if (transfer_state > static_cast<u32>(TransferState::WaitingForACK) ||
        active_device > static_cast<u32>(ActiveDevice::MemoryCard))
    {
      return false;
    }

    s_transfer_state = static_cast<TransferState>(transfer_state);
    s_active_device = static_cast<ActiveDevice>(active_device);
    if (s_transfer_state != TransferState::Idle)
      s_transfer_event->Activate();
    else
      s_transfer_event->Deactivate();
  }

  return true;
}

bool SIO0::CanTransfer()
{
  return s_transmit_buffer_full && s_JOY_CTRL.SELECT && s_JOY_CTRL.TXEN;
}

TickCount SIO0::GetTransferTicks()
{
  static constexpr std::array<u32, 4> PRESCALER = {1, 1, 16, 64};

  const u32 prescaler = PRESCALER[s_JOY_MODE.reload_factor];
  const u64 ticks = static_cast<u64>(std::max<u16>(s_JOY_BAUD, 1)) * prescaler * 8u;
  return System::ScaleTicksToOverclock(static_cast<TickCount>(ticks));
}

void SIO0::SoftReset()
{
  if (IsTransmitting())
    EndTransfer();

  s_JOY_CTRL.bits = 0;
  s_JOY_STAT.bits = 0;
  s_JOY_MODE.bits = 0;
  s_receive_buffer = 0;
  s_receive_buffer_full = false;
  s_transmit_buffer = 0;
  s_transmit_buffer_full = false;
  ResetDeviceTransferState();
  UpdateJoyStat();
}

void SIO0::UpdateJoyStat()
{
  s_JOY_STAT.RXFIFONEMPTY = s_receive_buffer_full;
  s_JOY_STAT.TXDONE = !s_transmit_buffer_full && s_transfer_state != TransferState::Transferring;
  s_JOY_STAT.TXRDY = !s_transmit_buffer_full;
}

void SIO0::TransferEvent(void* param, TickCount ticks, TickCount ticks_late)
{
  if (s_transfer_state == TransferState::Transferring)
    DoTransfer();
  else if (s_transfer_state == TransferState::WaitingForACK)
    DoACK();
}

void SIO0::BeginTransfer()
{
  DebugAssert(s_transfer_state == TransferState::Idle && CanTransfer());

  s_JOY_CTRL.RXEN = true;
  s_transmit_value = s_transmit_buffer;
  s_transmit_buffer_full = false;

  const TickCount transfer_ticks = GetTransferTicks();
  if (transfer_ticks <= 0)
    return;

  s_transfer_state = TransferState::Transferring;
  s_transfer_event->SetPeriodAndSchedule(transfer_ticks);
}

void SIO0::DoTransfer()
{
  const u32 port_index = static_cast<u32>(s_JOY_CTRL.SLOT) & (NUM_PORTS - 1);
  Port& port = s_ports[port_index];

  u8 data_in = 0xFF;
  bool ack = false;
  switch (s_active_device)
  {
    case ActiveDevice::None:
    {
      if (port.controller && (ack = port.controller->Transfer(s_transmit_value, &data_in)))
      {
        s_active_device = ActiveDevice::Controller;
      }
      else if (port.memory_card && (ack = port.memory_card->Transfer(s_transmit_value, &data_in)))
      {
        s_active_device = ActiveDevice::MemoryCard;
      }
    }
    break;

    case ActiveDevice::Controller:
    {
      if (port.controller)
        ack = port.controller->Transfer(s_transmit_value, &data_in);
    }
    break;

    case ActiveDevice::MemoryCard:
    {
      if (port.memory_card)
        ack = port.memory_card->Transfer(s_transmit_value, &data_in);
    }
    break;
  }

  s_receive_buffer = data_in;
  s_receive_buffer_full = true;

  if (!ack)
  {
    s_active_device = ActiveDevice::None;
    EndTransfer();
  }
  else
  {
    // The device pulls /ACK after a short delay. Memory cards answer sooner than controllers.
    static constexpr TickCount MEMORY_CARD_ACK_TICKS = 170;
    static constexpr TickCount CONTROLLER_ACK_TICKS = 450;
    const TickCount ack_ticks =
      System::ScaleTicksToOverclock(s_active_device == ActiveDevice::MemoryCard ? MEMORY_CARD_ACK_TICKS :
                                                                                  CONTROLLER_ACK_TICKS);
    s_transfer_state = TransferState::WaitingForACK;
    s_transfer_event->SetPeriodAndSchedule(ack_ticks);
  }

  UpdateJoyStat();
}

void SIO0::DoACK()
{
  s_JOY_STAT.ACKINPUT = true;

  if (s_JOY_CTRL.ACKINTEN)
  {
    s_JOY_STAT.INTR = true;
    InterruptController::SetLineState(InterruptController::IRQ::PAD, true);
  }

  EndTransfer();
  UpdateJoyStat();

  if (CanTransfer())
    BeginTransfer();
}

void SIO0::EndTransfer()
{
  s_transfer_state = TransferState::Idle;
  if (s_transfer_event)
    s_transfer_event->Deactivate();
}

void SIO0::ResetDeviceTransferState()
{
  for (const Port& port : s_ports)
  {
    if (port.controller)
      port.controller->ResetTransferState();
    if (port.memory_card)
      port.memory_card->ResetTransferState();
  }

  s_active_device = ActiveDevice::None;
}
