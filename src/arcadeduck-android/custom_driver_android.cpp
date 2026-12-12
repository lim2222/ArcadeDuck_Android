// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Custom Android Vulkan driver loading through libadrenotools.
// Verified on Adreno only; other GPUs use the basic ADRENOTOOLS_DRIVER_CUSTOM path
// and are unverified.

#include "custom_driver_android.h"

#include "util/gpu_device.h"
#include "util/vulkan_loader.h"

#include "common/error.h"
#include "common/log.h"

#include "adrenotools/driver.h"

#include <dlfcn.h>

#include <cctype>
#include <string>

Log_SetChannel(CustomDriver);

namespace CustomDriver {
namespace {

std::string s_driver_dir;
std::string s_driver_name;
std::string s_hook_dir;
std::string s_tmp_dir;
std::string s_display_name;
std::string s_version;
bool s_enabled = false;

std::string SanitizeForCacheName(const std::string& value)
{
  std::string ret;
  ret.reserve(value.size());
  for (char ch : value)
  {
    if (std::isalnum(static_cast<unsigned char>(ch)))
      ret.push_back(ch);
    else
      ret.push_back('_');
  }
  if (ret.empty())
    ret = "custom";
  return ret;
}

u32 GetDriverFeatureFlags()
{
  // Only the basic custom-driver path is enabled. Adreno-specific hooks (file
  // redirect, etc.) can be added here later; they are not needed to load the
  // driver, and Mali remains unverified.
  return ADRENOTOOLS_DRIVER_CUSTOM;
}

void* OpenDriver(Error* error)
{
  const u32 flags = GetDriverFeatureFlags();
  INFO_LOG("Loading custom Vulkan driver '{}' version '{}' from '{}' (library '{}', flags 0x{:X})", s_display_name,
           s_version, s_driver_dir, s_driver_name, flags);

  // adrenotools concatenates customDriverDir and customDriverName directly.
  const std::string driver_dir_with_slash = s_driver_dir + "/";

  void* handle = adrenotools_open_libvulkan(RTLD_NOW, flags, s_tmp_dir.c_str(), s_hook_dir.c_str(),
                                            driver_dir_with_slash.c_str(), s_driver_name.c_str(), nullptr);
  if (!handle)
  {
    ERROR_LOG("Failed to load custom Vulkan driver '{}' from '{}'", s_display_name, s_driver_dir);
    Error::SetStringFmt(error, "Failed to load custom Vulkan driver '{}'.", s_display_name);
    return nullptr;
  }

  INFO_LOG("Custom Vulkan driver '{}' loaded", s_display_name);
  return handle;
}

} // namespace

void Configure(bool enabled, const std::string& driver_dir, const std::string& driver_name,
               const std::string& hook_dir, const std::string& tmp_dir, const std::string& display_name,
               const std::string& version)
{
  s_enabled = enabled && !driver_dir.empty() && !driver_name.empty();
  s_driver_dir = driver_dir;
  s_driver_name = driver_name;
  s_hook_dir = hook_dir;
  s_tmp_dir = tmp_dir;
  s_display_name = display_name;
  s_version = version;

  if (s_enabled)
  {
    const std::string cache_suffix =
      "_" + SanitizeForCacheName(s_display_name) + "_" + SanitizeForCacheName(s_version);
    SetDriverCacheSuffix(cache_suffix);
    Vulkan::SetCustomVulkanLibraryLoader(OpenDriver);
    INFO_LOG("Custom Vulkan driver enabled: '{}' version '{}'", s_display_name, s_version);
  }
  else
  {
    SetDriverCacheSuffix(std::string());
    Vulkan::SetCustomVulkanLibraryLoader({});
    INFO_LOG("Custom Vulkan driver disabled, using the system driver");
  }
}

bool IsEnabled()
{
  return s_enabled;
}

const std::string& GetDisplayName()
{
  return s_display_name;
}

const std::string& GetVersion()
{
  return s_version;
}

} // namespace CustomDriver
