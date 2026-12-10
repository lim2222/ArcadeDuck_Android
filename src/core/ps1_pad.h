// SPDX-FileCopyrightText: 2026 StillJC
// SPDX-License-Identifier: GPL-3.0-only
//
// PlayStation DualShock controller on the SIO0 controller port.

#pragma once

#include "common/types.h"

class StateWrapper;

namespace PS1Pad {

/// Creates the controller, connects it to port 1 and loads its input bindings.
void Initialize();

/// Disconnects the controller.
void Shutdown();

/// Re-registers the bindings from the [Pad1] settings section.
void ReloadBindings();

/// Re-reads the controller type from [Pad1] Mode: auto, digital or analog.
void ReloadModeFromSettings();

/// Drops a partially received command.
void ResetTransferState();

bool DoState(StateWrapper& sw);

} // namespace PS1Pad
