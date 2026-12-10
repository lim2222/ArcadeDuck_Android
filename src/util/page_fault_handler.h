// SPDX-FileCopyrightText: 2019-2024 Connor McLaughlin <stenzek@gmail.com>
// SPDX-License-Identifier: (GPL-3.0 OR CC-BY-NC-ND-4.0)

#pragma once
#include "common/types.h"

#include <optional>

class Error;

namespace PageFaultHandler {
enum class HandlerResult
{
  ContinueExecution,
  ExecuteNextHandler,
};

/// is_write is unset when the platform cannot report it without decoding the faulting instruction.
HandlerResult HandlePageFault(void* exception_pc, void* fault_address, std::optional<bool> is_write);

/// Decodes the faulting instruction to tell a load from a store. Only call when the instruction is readable.
bool IsWriteFault(const void* exception_pc);

bool Install(Error* error = nullptr);
} // namespace PageFaultHandler
