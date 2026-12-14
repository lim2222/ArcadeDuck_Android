// SPDX-FileCopyrightText: 2019-2024 Connor McLaughlin <stenzek@gmail.com>
// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Modified for ArcadeDuck by lim2222, 2026.
//
// PlayStation controller/memory card serial port (SIO0, 0x1F801040).

#pragma once

#include "common/types.h"

class StateWrapper;

namespace SIO0 {

/// Maximum number of controller ports. Each port carries at most one controller and one memory card.
static constexpr u32 NUM_PORTS = 2;

/// A device on the controller port. The port sends one byte at a time and the device reports whether it
/// acknowledged it; the first device to acknowledge a transfer stays selected until it stops acknowledging.
class Device
{
public:
  virtual ~Device() = default;

  /// The device was reset.
  virtual void Reset() = 0;

  /// Drop any partially received command, keeping the device's data.
  virtual void ResetTransferState() = 0;

  /// Receives one byte, returns the byte the device drives and whether it acknowledged the transfer.
  virtual bool Transfer(u8 data_in, u8* data_out) = 0;
};

void Initialize();
void Shutdown();
void Reset();
bool DoState(StateWrapper& sw);

/// Connects a controller or memory card to a port, or disconnects it with nullptr.
void SetController(u32 port, Device* device);
void SetMemoryCard(u32 port, Device* device);

u32 ReadRegister(u32 offset);
void WriteRegister(u32 offset, u32 value);

bool IsTransmitting();

} // namespace SIO0
