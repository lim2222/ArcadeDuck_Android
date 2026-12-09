// SPDX-FileCopyrightText: 2026 StillJC
// SPDX-License-Identifier: GPL-3.0-only
//
// PlayStation memory card device and raw image helpers.

#pragma once

#include "common/types.h"

#include <string>

class Error;
class StateWrapper;

namespace MemoryCard {

/// Raw card image size, 1 Mbit.
static constexpr u32 DATA_SIZE = 128 * 1024;

/// Number of controller ports that can hold a card.
static constexpr u32 NUM_SLOTS = 2;

/// Opens the cards configured in the settings and connects them to the controller ports.
void Initialize();

/// Saves and disconnects all cards.
void Shutdown();

/// Resets the card protocol, keeping card data.
void Reset();

/// Saves the protocol state and data of the inserted cards.
bool DoState(StateWrapper& sw);

/// Swaps the card in a slot while the system is running. An empty path ejects it.
bool SetSlotPath(u32 slot, const std::string& path, Error* error);

bool HasCard(u32 slot);
std::string GetSlotPath(u32 slot);

/// Formats a new blank card at the given path.
bool CreateBlankFile(const std::string& path, Error* error);

/// Checks that a file is a raw 128 KiB card with a consistent header and directory.
bool ValidateFile(const std::string& path, Error* error);

/// Validates a card image and copies it to the destination.
bool ImportFile(const std::string& source, const std::string& destination, Error* error);

} // namespace MemoryCard
