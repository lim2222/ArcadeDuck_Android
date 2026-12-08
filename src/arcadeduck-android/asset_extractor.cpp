// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#include "asset_extractor.h"

#include "common/error.h"
#include "common/file_system.h"
#include "common/log.h"
#include "common/path.h"
#include "common/types.h"

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <string_view>
#include <vector>

Log_SetChannel(AndroidAssets);

namespace {

// Bump when the set of bundled assets changes, so an existing extraction is
// refreshed instead of being reused.
constexpr const char* ASSET_CACHE_VERSION = "5";
constexpr const char* ASSET_CACHE_MARKER = ".arcadeduck_assets";

bool IsCacheCurrent(const std::string& dest_root)
{
  const std::string marker_path = Path::Combine(dest_root, ASSET_CACHE_MARKER);
  std::FILE* fp = FileSystem::OpenCFile(marker_path.c_str(), "rb");
  if (!fp)
    return false;

  char buffer[32] = {};
  const size_t read = std::fread(buffer, 1, sizeof(buffer) - 1, fp);
  std::fclose(fp);

  // Ignore trailing whitespace/newlines.
  std::string_view value(buffer, read);
  while (!value.empty() && (value.back() == '\n' || value.back() == '\r' || value.back() == ' '))
    value.remove_suffix(1);
  return value == ASSET_CACHE_VERSION;
}

struct Extractor
{
  JNIEnv* env;
  jobject asset_manager_object;
  AAssetManager* asset_manager;
  jmethodID list_method;
  std::string error;

  bool ExtractFile(AAsset* asset, const std::string& dest_path)
  {
    const off64_t length = AAsset_getLength64(asset);
    if (length < 0)
    {
      error = "Could not determine the size of an asset";
      return false;
    }

    Error open_error;
    std::FILE* fp = FileSystem::OpenCFile(dest_path.c_str(), "wb", &open_error);
    if (!fp)
    {
      error = open_error.GetDescription();
      return false;
    }

    std::vector<u8> buffer(64 * 1024);
    off64_t remaining = length;
    bool ok = true;
    while (remaining > 0)
    {
      const size_t to_read = static_cast<size_t>(std::min<off64_t>(remaining, static_cast<off64_t>(buffer.size())));
      const int read = AAsset_read(asset, buffer.data(), to_read);
      if (read <= 0)
      {
        error = "Short read while extracting an asset";
        ok = false;
        break;
      }

      if (std::fwrite(buffer.data(), 1, static_cast<size_t>(read), fp) != static_cast<size_t>(read))
      {
        error = "Write failed while extracting an asset";
        ok = false;
        break;
      }

      remaining -= read;
    }

    if (std::fclose(fp) != 0 && ok)
    {
      error = "Close failed while extracting an asset";
      ok = false;
    }

    return ok;
  }

  bool ExtractDirectory(const std::string& asset_dir, const std::string& dest_dir)
  {
    jstring jasset_dir = env->NewStringUTF(asset_dir.c_str());
    if (!jasset_dir)
    {
      error = "Out of memory allocating an asset path";
      return false;
    }

    jobjectArray entries =
      static_cast<jobjectArray>(env->CallObjectMethod(asset_manager_object, list_method, jasset_dir));
    env->DeleteLocalRef(jasset_dir);

    if (env->ExceptionCheck())
    {
      env->ExceptionDescribe();
      env->ExceptionClear();
      error = "AssetManager.list() failed for '" + asset_dir + "'";
      return false;
    }

    if (!entries)
      return true;

    bool ok = true;
    const jsize count = env->GetArrayLength(entries);
    for (jsize i = 0; i < count && ok; i++)
    {
      jstring jname = static_cast<jstring>(env->GetObjectArrayElement(entries, i));
      if (!jname)
        continue;

      std::string name;
      const char* chars = env->GetStringUTFChars(jname, nullptr);
      if (chars)
      {
        name.assign(chars);
        env->ReleaseStringUTFChars(jname, chars);
      }
      env->DeleteLocalRef(jname);

      if (name.empty())
        continue;

      const std::string child_asset = asset_dir.empty() ? name : (asset_dir + "/" + name);
      const std::string child_dest = Path::Combine(dest_dir, name);

      AAsset* asset = AAssetManager_open(asset_manager, child_asset.c_str(), AASSET_MODE_STREAMING);
      if (asset)
      {
        ok = ExtractFile(asset, child_dest);
        AAsset_close(asset);
      }
      else
      {
        Error mkdir_error;
        if (!FileSystem::CreateDirectory(child_dest.c_str(), true, &mkdir_error))
        {
          error = mkdir_error.GetDescription();
          ok = false;
        }
        else
        {
          ok = ExtractDirectory(child_asset, child_dest);
        }
      }
    }

    env->DeleteLocalRef(entries);
    return ok;
  }
};

} // namespace

bool AndroidAssets::ExtractAll(JNIEnv* env, jobject asset_manager, const std::string& dest_root, std::string* error)
{
  if (!env || !asset_manager)
  {
    if (error)
      *error = "No AssetManager was provided";
    return false;
  }

  if (dest_root.empty())
  {
    if (error)
      *error = "No resource directory was provided";
    return false;
  }

  if (IsCacheCurrent(dest_root))
  {
    VERBOSE_LOG("APK assets are already extracted to '{}'", dest_root);
    return true;
  }

  AAssetManager* native_manager = AAssetManager_fromJava(env, asset_manager);
  if (!native_manager)
  {
    if (error)
      *error = "Could not obtain the native AssetManager";
    return false;
  }

  jclass manager_class = env->GetObjectClass(asset_manager);
  if (!manager_class)
  {
    if (error)
      *error = "Could not inspect the AssetManager class";
    return false;
  }

  jmethodID list_method = env->GetMethodID(manager_class, "list", "(Ljava/lang/String;)[Ljava/lang/String;");
  env->DeleteLocalRef(manager_class);
  if (!list_method)
  {
    if (error)
      *error = "AssetManager.list() is unavailable";
    return false;
  }

  Error mkdir_error;
  if (!FileSystem::CreateDirectory(dest_root.c_str(), true, &mkdir_error))
  {
    if (error)
      *error = mkdir_error.GetDescription();
    return false;
  }

  Extractor extractor{env, asset_manager, native_manager, list_method, {}};
  if (!extractor.ExtractDirectory(std::string(), dest_root))
  {
    if (error)
      *error = extractor.error;
    return false;
  }

  const std::string marker_path = Path::Combine(dest_root, ASSET_CACHE_MARKER);
  std::FILE* marker = FileSystem::OpenCFile(marker_path.c_str(), "wb");
  if (marker)
  {
    std::fwrite(ASSET_CACHE_VERSION, 1, std::strlen(ASSET_CACHE_VERSION), marker);
    std::fclose(marker);
  }

  INFO_LOG("Extracted APK assets to '{}'", dest_root);
  return true;
}
