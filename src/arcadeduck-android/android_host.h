// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#pragma once

#include "common/types.h"

#include <android/native_window.h>

#include <string>

namespace AndroidHost {
/// Sets the application data directory and the directory containing ArcadeDuck's resources.
/// Must be called once before ArcadeDuck::Initialize().
void SetFolders(std::string data_root, std::string resources_root);

/// Installs the EGL surface window used by the renderer. Can be called before or after boot.
void SetNativeWindow(ANativeWindow* window, u32 width, u32 height);

/// Removes the window, e.g. when the Android surface is destroyed.
void ClearNativeWindow();

/// Returns the current window handle, or nullptr if the surface is gone.
ANativeWindow* GetNativeWindow();

/// Returns the last boot error string.
const std::string& GetLastError();

/// Boots an arcade ROM archive on the emulation thread. Blocking.
bool BootArcade(const std::string& rom_path);

/// Stops the running machine and destroys it. Blocking.
void Stop();

/// Starts the emulation thread and performs process-wide startup.
bool Initialize();

/// Stops the emulation thread and releases process-wide resources.
void Shutdown();

/// True while the CPU thread is running.
bool IsInitialized();
} // namespace AndroidHost
