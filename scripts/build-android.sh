#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0
#
# Configures and builds libarcadeduck.so for Android/arm64-v8a.
#
# Usage:
#   scripts/build-android.sh [--ndk <path>] [--deps <path>] [--api <level>]
#                            [--abi <abi>] [--build-dir <dir>] [--clean]

set -euo pipefail

SCRIPTDIR=$(realpath "$(dirname "${BASH_SOURCE[0]}")")
REPO_ROOT=$(realpath "$SCRIPTDIR/..")

NDK="${ANDROID_NDK_HOME:-/home/acer/android-ndk-r27c-linux}"
DEPS_PREFIX="${ARCADEDUCK_ANDROID_DEPS:-/home/acer/arcadeduck-android-deps}"
ANDROID_API=26
ANDROID_ABI=arm64-v8a
BUILD_DIR="$REPO_ROOT/build-android"
CLEAN=false

while [ "$#" -gt 0 ]; do
	case "$1" in
		--ndk) NDK="$2"; shift 2 ;;
		--deps) DEPS_PREFIX="$2"; shift 2 ;;
		--api) ANDROID_API="$2"; shift 2 ;;
		--abi) ANDROID_ABI="$2"; shift 2 ;;
		--build-dir) BUILD_DIR="$2"; shift 2 ;;
		--clean) CLEAN=true; shift ;;
		-h|--help)
			echo "Usage: $0 [--ndk <path>] [--deps <path>] [--api <level>] [--abi <abi>] [--build-dir <dir>] [--clean]"
			exit 0
			;;
		*)
			echo "Unknown argument: $1" >&2
			exit 1
			;;
	esac
done

NDK=$(realpath "$NDK")
if [ -n "$DEPS_PREFIX" ] && [ -d "$DEPS_PREFIX" ]; then
	DEPS_PREFIX=$(realpath "$DEPS_PREFIX")
else
	DEPS_PREFIX=""
fi
if [ "$CLEAN" = true ]; then
	rm -rf "$BUILD_DIR"
fi

NPROCS="$(getconf _NPROCESSORS_ONLN)"

CMAKE_DEPS_ARGS=()
if [ -n "$DEPS_PREFIX" ]; then
	CMAKE_DEPS_ARGS+=("-DCMAKE_PREFIX_PATH=$DEPS_PREFIX" "-DCMAKE_FIND_ROOT_PATH=$DEPS_PREFIX")
fi

cmake -S "$REPO_ROOT" -B "$BUILD_DIR" -G Ninja \
	-DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
	-DANDROID_ABI="$ANDROID_ABI" \
	-DANDROID_PLATFORM="android-$ANDROID_API" \
	-DANDROID_STL=c++_static \
	-DCMAKE_BUILD_TYPE=Release \
	-DCMAKE_POSITION_INDEPENDENT_CODE=ON \
	"${CMAKE_DEPS_ARGS[@]}" \
	-DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
	-DBUILD_QT_FRONTEND=OFF \
	-DENABLE_VULKAN=ON \
	-DENABLE_DISCORD_PRESENCE=OFF \
	-DBUILD_REGTEST=OFF \
	-DBUILD_TESTS=OFF

cmake --build "$BUILD_DIR" --parallel "$NPROCS"

# Runtime shader compiler packaged into the APK next to libarcadeduck.so.
SHADERC_LIB="$BUILD_DIR/shaderc-build/libshaderc/libshaderc_shared.so"
if [ -f "$SHADERC_LIB" ]; then
	JNI_LIBS_DIR="$BUILD_DIR/jniLibs/$ANDROID_ABI"
	mkdir -p "$JNI_LIBS_DIR"
	cp "$SHADERC_LIB" "$JNI_LIBS_DIR/"
else
	echo "warning: $SHADERC_LIB not found; Vulkan shader compilation will fail at runtime" >&2
fi
