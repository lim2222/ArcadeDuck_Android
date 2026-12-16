// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#pragma once

#include "common/types.h"

#include <android/native_window.h>
#include <jni.h>

#include <array>
#include <string>

namespace AndroidHost {
/// Sets the application data directory and the directory containing ArcadeDuck's resources.
/// Must be called once before ArcadeDuck::Initialize().
void SetFolders(std::string data_root, std::string resources_root);

/// Supplies the APK AssetManager whose assets/ tree is extracted into the
/// resource directory during Initialize(). Must be called before Initialize(),
/// on the same thread and before the JNI local reference becomes invalid.
void SetAssetManager(JNIEnv* env, jobject asset_manager);

/// Installs the EGL surface window used by the renderer. Can be called before or after boot.
/// The host takes ownership of the window reference (as returned by ANativeWindow_fromSurface)
/// and releases it when the window is replaced or cleared. Width/height may be zero, in which
/// case the window's own dimensions are used.
/// Returns a generation token that must be passed to ClearNativeWindow() for this window.
u32 SetNativeWindow(ANativeWindow* window, u32 width, u32 height);

/// Removes the window, e.g. when the Android surface is destroyed. Blocks until the renderer
/// has detached its EGL surface from the window.
/// Only clears the window if it still belongs to the given generation; a stale activity must
/// not tear down a window that a new activity has already installed.
void ClearNativeWindow(u32 generation);

/// Returns the current window handle, or nullptr if the surface is gone.
ANativeWindow* GetNativeWindow();

/// Current render surface size as {width, height}, or zeroes before boot.
std::array<u32, 2> GetDisplaySize();

/// Returns the last boot error string.
const std::string& GetLastError();

/// Sends a message to the Java UI. Implemented in jni_bridge.cpp.
void ReportHostMessage(const std::string& message);

/// Sends an OSD message to the Java UI. action: 0 = add, 1 = remove, 2 = clear.
void ReportOSDMessage(int action, const std::string& key, const std::string& message, float duration);

/// Sends the FPS/speed/CPU/GPU overlay text to the Java UI. Empty hides it.
void ReportPerformanceStats(const std::string& text);

/// Sends controller rumble strengths (0-255) for port 0-1 to the Java UI.
void ReportRumble(u32 port, u8 large, u8 small);

/// Boots an arcade ROM archive on the emulation thread. Blocking.
bool BootArcade(const std::string& rom_path);

/// Stops the running machine and destroys it. Blocking.
void Stop();

/// Pauses or resumes the running machine. Blocking.
void SetPaused(bool paused);

/// Sets the audio output volume (0-200) and unmutes. Blocking.
void SetVolume(s32 volume);

/// Mutes or unmutes audio output. Blocking.
void SetMuted(bool muted);

/// Saves the running machine's state to the given slot. Blocking.
bool SaveState(s32 slot);

/// Loads the given slot's state into the running machine. Blocking.
bool LoadState(s32 slot);

/// Selects the GPU renderer used by the next boot: 0 = OpenGL ES, 1 = Vulkan, 2 = software.
void SetRendererPreference(s32 renderer);

/// Aligns the game picture to the top of the window (true) or centers it (false).
void SetDisplayAlignment(bool top);

/// Sets the picture aspect: 0 = 4:3, 1 = 16:9, 2 = fill the window.
void SetDisplayAspectRatio(s32 index);

/// Sets the absolute light gun aim position, normalized to the game window.
void SetPointerPosition(float x, float y);

/// Changes the BIOS search directory (PS1 BIOS and arcade firmware archives).
void SetBiosFolder(const std::string& path);

/// Lists the PS1 BIOS images in a folder as "filename\tregion\tdescription".
std::vector<std::string> ListBiosImages(const std::string& folder);

/// Forces a BIOS image (file name inside the BIOS folder) for a console region.
void SetBiosImage(s32 region, const std::string& filename);

/// Sets the GPU resolution scale used by the next boot (1-16).
void SetResolutionScale(s32 scale);

/// Sets the memory card image used in each controller port for the next boot. Empty ejects.
void SetMemoryCardPaths(const std::string& slot1, const std::string& slot2);

/// Selects the PS1 pad type: 0 = auto (digital, then analog if the game asks), 1 = digital, 2 = analog.
void SetPadMode(s32 mode);

/// Configures the custom Vulkan driver. Empty paths/names disable it.
void SetCustomDriver(bool enabled, const std::string& driver_dir, const std::string& driver_name,
                     const std::string& hook_dir, const std::string& tmp_dir, const std::string& display_name,
                     const std::string& version);

/// Creates a formatted 128 KiB memory card image at the given path.
bool CreateMemoryCardFile(const std::string& path);

/// Validates a raw memory card image and copies it to the destination.
bool ImportMemoryCardFile(const std::string& source, const std::string& destination);

/// Checks that a file is a valid raw memory card image.
bool ValidateMemoryCardFile(const std::string& path);

/// Arcade control names from the driver, resolved to the virtual button each one currently uses.
/// Records are "display name\tb\tbutton index".
std::vector<std::string> GetArcadeInputTargets();

/// Writes generic core settings. Each record is "section/key\tvalue".
void SetCoreSettings(const std::vector<std::string>& records);

/// Starts the emulation thread and performs process-wide startup.
bool Initialize();

/// Stops the emulation thread and releases process-wide resources.
void Shutdown();

/// True while the CPU thread is running.
bool IsInitialized();
} // namespace AndroidHost
