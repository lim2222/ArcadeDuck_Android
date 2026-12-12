// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#pragma once

#include <string>

namespace CustomDriver {

/// Configures the Vulkan driver override. Must run on the emulation thread before boot.
/// An empty directory/name disables it.
void Configure(bool enabled, const std::string& driver_dir, const std::string& driver_name,
               const std::string& hook_dir, const std::string& tmp_dir, const std::string& display_name,
               const std::string& version);

bool IsEnabled();
const std::string& GetDisplayName();
const std::string& GetVersion();

} // namespace CustomDriver
