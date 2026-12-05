#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0
#
# Builds the third-party libraries ArcadeDuck needs for Android/arm64-v8a.
# All sources are official upstream releases or pinned upstream commits, and
# all libraries are installed as static archives into a single prefix.
#
# Usage:
#   scripts/deps/build-dependencies-android.sh [--ndk <path>] [--prefix <path>]
#                                              [--api <level>] [--abi <abi>]
#
# Defaults match the milestone toolchain:
#   NDK    /home/acer/android-ndk-r27c-linux
#   prefix /home/acer/arcadeduck-android-deps
#   API    26
#   ABI    arm64-v8a

set -euo pipefail

SCRIPTDIR=$(realpath "$(dirname "${BASH_SOURCE[0]}")")

NDK="${ANDROID_NDK_HOME:-/home/acer/android-ndk-r27c-linux}"
INSTALLDIR="/home/acer/arcadeduck-android-deps"
ANDROID_API=26
ANDROID_ABI=arm64-v8a

while [ "$#" -gt 0 ]; do
	case "$1" in
		--ndk) NDK="$2"; shift 2 ;;
		--prefix) INSTALLDIR="$2"; shift 2 ;;
		--api) ANDROID_API="$2"; shift 2 ;;
		--abi) ANDROID_ABI="$2"; shift 2 ;;
		-h|--help)
			echo "Usage: $0 [--ndk <path>] [--prefix <path>] [--api <level>] [--abi <abi>]"
			exit 0
			;;
		*)
			echo "Unknown argument: $1" >&2
			exit 1
			;;
	esac
done

NDK=$(realpath "$NDK")
if [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
	echo "Android NDK not found at: $NDK" >&2
	exit 1
fi
mkdir -p "$INSTALLDIR"
INSTALLDIR=$(realpath "$INSTALLDIR")

NPROCS="$(getconf _NPROCESSORS_ONLN)"
# Keep extracted sources and object files on the native Linux filesystem. Building
# under /mnt/c is dramatically slower, and these artifacts must not be committed.
BUILDDIR="${ARCADEDUCK_ANDROID_DEPS_BUILD:-$HOME/arcadeduck-android-deps-build}"
mkdir -p "$BUILDDIR"
cd "$BUILDDIR"

if [ "$ANDROID_ABI" != "arm64-v8a" ]; then
	echo "Only arm64-v8a is supported by this script (got: $ANDROID_ABI)." >&2
	exit 1
fi

case "$(uname -m)" in
	x86_64) NDK_HOST_TAG=linux-x86_64 ;;
	aarch64|arm64) NDK_HOST_TAG=linux-aarch64 ;;
	*)
		echo "Unsupported NDK host architecture: $(uname -m)" >&2
		exit 1
		;;
esac
NDK_BIN="$NDK/toolchains/llvm/prebuilt/$NDK_HOST_TAG/bin"
NDK_CXX="$NDK_BIN/aarch64-linux-android${ANDROID_API}-clang++"
NDK_AR="$NDK_BIN/llvm-ar"

# Pinned upstream versions. Keep these in sync with the desktop dependency
# script where the same library is used.
ZLIB=1.3.1
LIBPNG=1.6.43
LIBJPEGTURBO=3.0.3
LIBWEBP=1.4.0
FREETYPE=2.13.3
ZSTD=1.5.6
# Use a 2.30.x patch release newer than 2.30.6: 2.30.6's SDL_androidsensor.c
# calls ALooper_pollAll(), which the r27 NDK headers mark as unavailable and
# breaks the arm64 cross build. The ALooper_pollOnce rewrite landed in 2.30.7.
SDL2=2.30.11
CPUINFO_COMMIT=58610d0f392752dae1547ece759d4a2254cffbad
SOUNDTOUCH=2.3.3

TOOLCHAIN_ARGS=(
	"-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake"
	"-DANDROID_ABI=$ANDROID_ABI"
	"-DANDROID_PLATFORM=android-$ANDROID_API"
	"-DANDROID_STL=c++_static"
	"-DCMAKE_BUILD_TYPE=Release"
	"-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
	"-DCMAKE_PREFIX_PATH=$INSTALLDIR"
	"-DCMAKE_INSTALL_PREFIX=$INSTALLDIR"
	"-DCMAKE_FIND_ROOT_PATH=$INSTALLDIR"
	# CMake 4 rejects projects that declare a policy version below 3.5.
	"-DCMAKE_POLICY_VERSION_MINIMUM=3.5"
)

# Android static libraries are consumed by a shared libarcadeduck.so, so the
# archives must be PIC and must use the NDK sysroot without host leakage.
export PKG_CONFIG_PATH="$INSTALLDIR/lib/pkgconfig"
export PKG_CONFIG_LIBDIR="$INSTALLDIR/lib/pkgconfig"
export PKG_CONFIG_SYSROOT_DIR="$INSTALLDIR"

download() {
	local url="$1"
	local out="$2"
	if [ ! -f "$out" ]; then
		echo "Downloading $out..."
		curl -fL --retry 3 -o "$out" "$url"
	fi
}

configure_build_install() {
	local srcdir="$1"
	shift
	rm -rf "$srcdir/build-android"
	cmake -S "$srcdir" -B "$srcdir/build-android" -G Ninja \
		"${TOOLCHAIN_ARGS[@]}" "$@"
	cmake --build "$srcdir/build-android" --parallel "$NPROCS"
	cmake --install "$srcdir/build-android"
}

echo "=== zlib $ZLIB ==="
download "https://zlib.net/fossils/zlib-$ZLIB.tar.gz" "zlib-$ZLIB.tar.gz"
rm -rf "zlib-$ZLIB"
tar xf "zlib-$ZLIB.tar.gz"
( cd "zlib-$ZLIB" && \
	cmake -S . -B build-android -G Ninja "${TOOLCHAIN_ARGS[@]}" \
		-DBUILD_SHARED_LIBS=OFF \
	&& cmake --build build-android --parallel "$NPROCS" \
	&& cmake --install build-android )
# zlib's CMake always installs a shared library too; remove it so that the
# Android build links the static archive we just built.
rm -f "$INSTALLDIR"/lib/libz.so "$INSTALLDIR"/lib/libz.so.*

echo "=== libpng $LIBPNG ==="
download "https://downloads.sourceforge.net/project/libpng/libpng16/$LIBPNG/libpng-$LIBPNG.tar.xz" "libpng-$LIBPNG.tar.xz"
rm -rf "libpng-$LIBPNG"
tar xf "libpng-$LIBPNG.tar.xz"
configure_build_install "libpng-$LIBPNG" \
	-DPNG_SHARED=OFF -DPNG_STATIC=ON -DPNG_TESTS=OFF -DPNG_TOOLS=OFF

echo "=== libjpeg-turbo $LIBJPEGTURBO ==="
download "https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/$LIBJPEGTURBO/libjpeg-turbo-$LIBJPEGTURBO.tar.gz" "libjpeg-turbo-$LIBJPEGTURBO.tar.gz"
rm -rf "libjpeg-turbo-$LIBJPEGTURBO"
tar xf "libjpeg-turbo-$LIBJPEGTURBO.tar.gz"
configure_build_install "libjpeg-turbo-$LIBJPEGTURBO" \
	-DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DWITH_TURBOJPEG=OFF -DWITH_TOOLS=OFF -DWITH_TESTS=OFF

echo "=== libwebp $LIBWEBP ==="
download "https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-$LIBWEBP.tar.gz" "libwebp-$LIBWEBP.tar.gz"
rm -rf "libwebp-$LIBWEBP"
tar xf "libwebp-$LIBWEBP.tar.gz"
configure_build_install "libwebp-$LIBWEBP" \
	-DBUILD_SHARED_LIBS=OFF \
	-DWEBP_BUILD_ANIM_UTILS=OFF -DWEBP_BUILD_CWEBP=OFF -DWEBP_BUILD_DWEBP=OFF \
	-DWEBP_BUILD_GIF2WEBP=OFF -DWEBP_BUILD_IMG2WEBP=OFF -DWEBP_BUILD_VWEBP=OFF \
	-DWEBP_BUILD_WEBPINFO=OFF -DWEBP_BUILD_WEBPMUX=OFF -DWEBP_BUILD_EXTRAS=OFF

echo "=== zstd $ZSTD ==="
download "https://github.com/facebook/zstd/releases/download/v$ZSTD/zstd-$ZSTD.tar.gz" "zstd-$ZSTD.tar.gz"
rm -rf "zstd-$ZSTD"
tar xf "zstd-$ZSTD.tar.gz"
configure_build_install "zstd-$ZSTD/build/cmake" \
	-DZSTD_BUILD_SHARED=OFF -DZSTD_BUILD_STATIC=ON -DZSTD_BUILD_PROGRAMS=OFF \
	-DZSTD_BUILD_TESTS=OFF -DZSTD_LEGACY_SUPPORT=OFF

echo "=== freetype $FREETYPE ==="
download "https://download.savannah.gnu.org/releases/freetype/freetype-$FREETYPE.tar.xz" "freetype-$FREETYPE.tar.xz"
rm -rf "freetype-$FREETYPE"
tar xf "freetype-$FREETYPE.tar.xz"
configure_build_install "freetype-$FREETYPE" \
	-DBUILD_SHARED_LIBS=OFF \
	-DFT_REQUIRE_ZLIB=ON -DFT_REQUIRE_PNG=ON \
	-DFT_DISABLE_BZIP2=ON -DFT_DISABLE_BROTLI=ON -DFT_DISABLE_HARFBUZZ=ON

# lunasvg is intentionally not built for Android. ImGui's SVG-in-font renderer,
# which is the only consumer, requires a C wrapper that the official lunasvg
# release does not provide, so that renderer is disabled for this platform.

echo "=== SDL2 $SDL2 ==="
download "https://github.com/libsdl-org/SDL/releases/download/release-$SDL2/SDL2-$SDL2.tar.gz" "SDL2-$SDL2.tar.gz"
rm -rf "SDL2-$SDL2"
tar xf "SDL2-$SDL2.tar.gz"
configure_build_install "SDL2-$SDL2" \
	-DBUILD_SHARED_LIBS=OFF -DSDL_SHARED=OFF -DSDL_STATIC=ON \
	-DSDL_TEST=OFF -DSDL_TESTS=OFF \
	-DSDL_VIDEO=ON -DSDL_VIDEO_OPENGL=ON -DSDL_VIDEO_OPENGL_ES=ON \
	-DSDL_AUDIO=ON -DSDL_JOYSTICK=ON -DSDL_HAPTIC=ON -DSDL_GAMECONTROLLER=ON \
	-DSDL_SENSOR=ON -DSDL_POWER=ON

echo "=== cpuinfo $CPUINFO_COMMIT ==="
download "https://github.com/pytorch/cpuinfo/archive/$CPUINFO_COMMIT.tar.gz" "cpuinfo-$CPUINFO_COMMIT.tar.gz"
rm -rf "cpuinfo-$CPUINFO_COMMIT"
tar xf "cpuinfo-$CPUINFO_COMMIT.tar.gz"
configure_build_install "cpuinfo-$CPUINFO_COMMIT" \
	-DCPUINFO_LIBRARY_TYPE=static -DCPUINFO_RUNTIME_TYPE=static \
	-DCPUINFO_LOG_LEVEL=error -DCPUINFO_LOG_TO_STDIO=ON \
	-DCPUINFO_BUILD_TOOLS=OFF -DCPUINFO_BUILD_UNIT_TESTS=OFF \
	-DCPUINFO_BUILD_MOCK_TESTS=OFF -DCPUINFO_BUILD_BENCHMARKS=OFF \
	-DUSE_SYSTEM_LIBS=ON

echo "=== SoundTouch $SOUNDTOUCH ==="
download "https://codeberg.org/soundtouch/soundtouch/archive/$SOUNDTOUCH.tar.gz" "soundtouch-$SOUNDTOUCH.tar.gz"
rm -rf "soundtouch"
tar xf "soundtouch-$SOUNDTOUCH.tar.gz"
configure_build_install "soundtouch" \
	-DBUILD_SHARED_LIBS=OFF -DSOUNDSTRETCH=OFF

# Upstream's CMake builds only the C++ library. ArcadeDuck's audio path uses the
# official soundtouch_* C wrapper, which upstream ships as a source file for its
# Windows DLL target, so compile it here against the static library and install
# it as a static archive plus its public header.
echo "=== SoundTouch $SOUNDTOUCH (C wrapper) ==="
"$NDK_CXX" -std=c++17 -O2 -fPIC -DNDEBUG \
	-I"$INSTALLDIR/include/soundtouch" \
	-c "soundtouch/source/SoundTouchDLL/SoundTouchDLL.cpp" \
	-o "SoundTouchDLL.o"
"$NDK_AR" rcs "$INSTALLDIR/lib/libSoundTouchDLL.a" "SoundTouchDLL.o"
cp "soundtouch/source/SoundTouchDLL/SoundTouchDLL.h" "$INSTALLDIR/include/soundtouch/SoundTouchDLL.h"

echo "Dependencies installed to: $INSTALLDIR"
