// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#pragma once

#include <jni.h>

#include <string>

namespace AndroidAssets {
/// Recursively copies everything under the APK's assets/ directory into dest_root.
///
/// The NDK's AAssetDir iterator intentionally hides subdirectories, so the tree
/// is enumerated with AssetManager.list() and the files are read through
/// AAssetManager. Returns false and fills error on failure.
bool ExtractAll(JNIEnv* env, jobject asset_manager, const std::string& dest_root, std::string* error);
} // namespace AndroidAssets
