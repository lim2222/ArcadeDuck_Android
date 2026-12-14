# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0
#
# Android third-party dependencies, fetched and built from source.
# Every version is pinned; the URLs and hashes mirror the versions used by
# scripts/deps/build-dependencies-android.sh.

# Keep sources inside the repository but out of the way, and on a short path.
# This must be set before including FetchContent, which caches its default.
set(FETCHCONTENT_BASE_DIR "${CMAKE_SOURCE_DIR}/build/android-deps" CACHE PATH
    "Directory for Android dependency sources" FORCE)
include(FetchContent)
set(FETCHCONTENT_QUIET OFF)
# The Android build is packaged by Gradle; skip install rules (glslang's export
# set is otherwise rejected when SPIRV-Tools-opt is not exported).
set(CMAKE_SKIP_INSTALL_RULES TRUE)
set(FETCHCONTENT_UPDATES_DISCONNECTED ON)

# The NDK ships zlib.
find_package(ZLIB REQUIRED)

# --- libpng -----------------------------------------------------------------
set(PNG_SHARED OFF CACHE BOOL "" FORCE)
set(PNG_STATIC ON CACHE BOOL "" FORCE)
set(PNG_TESTS OFF CACHE BOOL "" FORCE)
set(PNG_TOOLS OFF CACHE BOOL "" FORCE)
FetchContent_Declare(libpng
  URL https://downloads.sourceforge.net/project/libpng/libpng16/1.6.43/libpng-1.6.43.tar.xz
  URL_HASH SHA256=6a5ca0652392a2d7c9db2ae5b40210843c0bbc081cbd410825ab00cc59f14a6c)
FetchContent_MakeAvailable(libpng)
if(NOT TARGET PNG::PNG)
  add_library(PNG::PNG ALIAS png_static)
endif()
# pnglibconf.h is generated in the binary directory but upstream forgets to export it.
target_include_directories(png_static PUBLIC "${libpng_BINARY_DIR}")

# --- libjpeg-turbo ----------------------------------------------------------
# It explicitly refuses add_subdirectory(), so build it as an external project.
FetchContent_Declare(libjpeg-turbo
  URL https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.0.3/libjpeg-turbo-3.0.3.tar.gz
  URL_HASH SHA256=343e789069fc7afbcdfe44dbba7dbbf45afa98a15150e079a38e60e44578865d)
FetchContent_GetProperties(libjpeg-turbo)
if(NOT libjpeg-turbo_POPULATED)
  FetchContent_Populate(libjpeg-turbo)
endif()
include(ExternalProject)
set(ANDROID_EXTRA_INSTALL_DIR "${CMAKE_BINARY_DIR}/android-extra")
set(JPEG_INSTALL_DIR "${ANDROID_EXTRA_INSTALL_DIR}/libjpeg-turbo")
ExternalProject_Add(libjpeg-turbo-build
  SOURCE_DIR "${libjpeg-turbo_SOURCE_DIR}"
  BINARY_DIR "${CMAKE_BINARY_DIR}/libjpeg-turbo-build"
  CMAKE_ARGS
    "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
    "-DANDROID_ABI=${ANDROID_ABI}"
    "-DANDROID_PLATFORM=${ANDROID_PLATFORM}"
    "-DANDROID_STL=${ANDROID_STL}"
    "-DCMAKE_BUILD_TYPE=Release"
    "-DCMAKE_INSTALL_PREFIX=${JPEG_INSTALL_DIR}"
    "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
    "-DCMAKE_POLICY_VERSION_MINIMUM=3.5"
    -DENABLE_SHARED=OFF
    -DENABLE_STATIC=ON
    -DWITH_TURBOJPEG=OFF
    -DWITH_TOOLS=OFF
    -DWITH_TESTS=OFF
  BUILD_BYPRODUCTS "${JPEG_INSTALL_DIR}/lib/libjpeg.a"
  INSTALL_COMMAND "${CMAKE_COMMAND}" --install <BINARY_DIR>)
add_library(android_jpeg INTERFACE)
add_dependencies(android_jpeg libjpeg-turbo-build)
target_link_libraries(android_jpeg INTERFACE "${JPEG_INSTALL_DIR}/lib/libjpeg.a")
target_include_directories(android_jpeg INTERFACE "${JPEG_INSTALL_DIR}/include")
add_library(JPEG::JPEG ALIAS android_jpeg)

# --- libwebp ---------------------------------------------------------------
set(WEBP_BUILD_ANIM_UTILS OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_CWEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_DWEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_GIF2WEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_IMG2WEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_VWEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_WEBPINFO OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_WEBPMUX OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_EXTRAS OFF CACHE BOOL "" FORCE)
FetchContent_Declare(libwebp
  URL https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-1.4.0.tar.gz
  URL_HASH SHA256=61f873ec69e3be1b99535634340d5bde750b2e4447caa1db9f61be3fd49ab1e5)
FetchContent_MakeAvailable(libwebp)
if(NOT TARGET WebP::libwebp)
  add_library(WebP::libwebp ALIAS webp)
endif()
if(NOT TARGET WebP::demux)
  add_library(WebP::demux ALIAS webpdemux)
endif()

# --- zstd ------------------------------------------------------------------
set(ZSTD_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(ZSTD_BUILD_STATIC ON CACHE BOOL "" FORCE)
set(ZSTD_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(ZSTD_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(ZSTD_LEGACY_SUPPORT OFF CACHE BOOL "" FORCE)
FetchContent_Declare(zstd
  URL https://github.com/facebook/zstd/releases/download/v1.5.6/zstd-1.5.6.tar.gz
  URL_HASH SHA256=8c29e06cf42aacc1eafc4077ae2ec6c6fcb96a626157e0593d5e82a34fd403c1
  SOURCE_SUBDIR build/cmake)
FetchContent_MakeAvailable(zstd)
if(NOT TARGET Zstd::Zstd)
  add_library(Zstd::Zstd ALIAS libzstd_static)
endif()

# --- freetype --------------------------------------------------------------
set(FT_REQUIRE_ZLIB ON CACHE BOOL "" FORCE)
# freetype's find_package(PNG) cannot see the FetchContent target. The app only
# uses ordinary TTF fonts, so skip its optional PNG (color bitmap) support.
set(FT_DISABLE_PNG ON CACHE BOOL "" FORCE)
set(FT_DISABLE_BZIP2 ON CACHE BOOL "" FORCE)
set(FT_DISABLE_BROTLI ON CACHE BOOL "" FORCE)
set(FT_DISABLE_HARFBUZZ ON CACHE BOOL "" FORCE)
FetchContent_Declare(freetype
  URL https://download.savannah.gnu.org/releases/freetype/freetype-2.13.3.tar.xz
  URL_HASH SHA256=0550350666d427c74daeb85d5ac7bb353acba5f76956395995311a9c6f063289)
FetchContent_MakeAvailable(freetype)
if(NOT TARGET Freetype::Freetype)
  add_library(Freetype::Freetype ALIAS freetype)
endif()

# --- SDL2 ------------------------------------------------------------------
set(SDL_SHARED OFF CACHE BOOL "" FORCE)
set(SDL_STATIC ON CACHE BOOL "" FORCE)
set(SDL_TEST OFF CACHE BOOL "" FORCE)
set(SDL_TESTS OFF CACHE BOOL "" FORCE)
set(SDL_VIDEO ON CACHE BOOL "" FORCE)
set(SDL_VIDEO_OPENGL ON CACHE BOOL "" FORCE)
set(SDL_VIDEO_OPENGL_ES ON CACHE BOOL "" FORCE)
set(SDL_AUDIO ON CACHE BOOL "" FORCE)
set(SDL_JOYSTICK ON CACHE BOOL "" FORCE)
set(SDL_HAPTIC ON CACHE BOOL "" FORCE)
set(SDL_GAMECONTROLLER ON CACHE BOOL "" FORCE)
set(SDL_SENSOR ON CACHE BOOL "" FORCE)
set(SDL_POWER ON CACHE BOOL "" FORCE)
FetchContent_Declare(SDL2
  URL https://github.com/libsdl-org/SDL/releases/download/release-2.30.11/SDL2-2.30.11.tar.gz
  URL_HASH SHA256=8b8d4aef2038533da814965220f88f77d60dfa0f32685f80ead65e501337da7f)
FetchContent_MakeAvailable(SDL2)
# SDL's Android core also defines a strong JNI_OnLoad(). This frontend does not use
# SDL's Java glue, so rename SDL's symbol and keep our own JNI_OnLoad as the entry point.
if(TARGET SDL2-static)
  target_compile_definitions(SDL2-static PRIVATE JNI_OnLoad=SDL_JNI_OnLoad)
endif()

# --- cpuinfo (clog is its submodule) ---------------------------------------
set(CPUINFO_LIBRARY_TYPE static CACHE STRING "" FORCE)
set(CPUINFO_RUNTIME_TYPE static CACHE STRING "" FORCE)
set(CPUINFO_LOG_LEVEL error CACHE STRING "" FORCE)
set(CPUINFO_LOG_TO_STDIO ON CACHE BOOL "" FORCE)
set(CPUINFO_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(CPUINFO_BUILD_UNIT_TESTS OFF CACHE BOOL "" FORCE)
set(CPUINFO_BUILD_MOCK_TESTS OFF CACHE BOOL "" FORCE)
set(CPUINFO_BUILD_BENCHMARKS OFF CACHE BOOL "" FORCE)
set(CPUINFO_AVOID_SELINUX_VIOLATIONS ON CACHE BOOL "" FORCE)
FetchContent_Declare(cpuinfo
  GIT_REPOSITORY https://github.com/pytorch/cpuinfo.git
  GIT_TAG 58610d0f392752dae1547ece759d4a2254cffbad
  GIT_SUBMODULES deps/clog
  GIT_SHALLOW FALSE)
FetchContent_MakeAvailable(cpuinfo)

# --- SoundTouch ------------------------------------------------------------
set(SOUNDSTRETCH OFF CACHE BOOL "" FORCE)
set(_android_saved_build_shared_libs "${BUILD_SHARED_LIBS}")
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
FetchContent_Declare(soundtouch
  URL https://codeberg.org/soundtouch/soundtouch/archive/2.3.3.tar.gz
  URL_HASH SHA256=06c00f37d28e5984944951c20d0845c7931e691c59820922230915d205131a47)
FetchContent_MakeAvailable(soundtouch)
set(BUILD_SHARED_LIBS "${_android_saved_build_shared_libs}" CACHE BOOL "" FORCE)
unset(_android_saved_build_shared_libs)
# The project builds with exceptions disabled, but SoundTouch throws on invalid input.
target_compile_options(SoundTouch PRIVATE -fexceptions)
if(NOT TARGET SoundTouch::SoundTouch)
  add_library(SoundTouch::SoundTouch ALIAS SoundTouch)
endif()

# The official C wrapper used by util/audio_stream.cpp.
add_library(SoundTouchDLL STATIC "${soundtouch_SOURCE_DIR}/source/SoundTouchDLL/SoundTouchDLL.cpp")
target_include_directories(SoundTouchDLL PUBLIC
  "${soundtouch_SOURCE_DIR}/include"
  "${soundtouch_SOURCE_DIR}/source/SoundTouch")
# audio_stream.cpp includes it as "soundtouch/SoundTouchDLL.h".
set(SoundTouchDLLIncludeDir "${CMAKE_BINARY_DIR}/soundtouch-include")
file(MAKE_DIRECTORY "${SoundTouchDLLIncludeDir}/soundtouch")
configure_file("${soundtouch_SOURCE_DIR}/source/SoundTouchDLL/SoundTouchDLL.h"
               "${SoundTouchDLLIncludeDir}/soundtouch/SoundTouchDLL.h" COPYONLY)
# audio_stream.cpp includes both headers through a soundtouch/ prefix.
configure_file("${soundtouch_SOURCE_DIR}/include/SoundTouch.h"
               "${SoundTouchDLLIncludeDir}/soundtouch/SoundTouch.h" COPYONLY)
target_include_directories(SoundTouchDLL PUBLIC "${SoundTouchDLLIncludeDir}")
target_compile_options(SoundTouchDLL PRIVATE -fexceptions)
target_link_libraries(SoundTouchDLL PUBLIC SoundTouch)
add_library(SoundTouch::SoundTouchDLL ALIAS SoundTouchDLL)

# --- libadrenotools --------------------------------------------------------
FetchContent_Declare(libadrenotools
  GIT_REPOSITORY https://github.com/bylaws/libadrenotools.git
  GIT_TAG cc96fcaf159b06d6db8678c166cd9f2f53ff4b6d
  GIT_SUBMODULES lib/linkernsbypass
  GIT_SHALLOW FALSE)
FetchContent_MakeAvailable(libadrenotools)

# --- Oboe ------------------------------------------------------------------
# Oboe 1.9.3 (tag), pinned to its release commit.
set(OBOE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(OBOE_BUILD_SAMPLES OFF CACHE BOOL "" FORCE)
FetchContent_Declare(oboe
  GIT_REPOSITORY https://github.com/google/oboe.git
  GIT_TAG b15f5e39c01a7ada306d959e5129620b145fb8b4
  GIT_SHALLOW FALSE)
FetchContent_MakeAvailable(oboe)

# --- Shaderc ---------------------------------------------------------------
# The commits are the ones recorded in shaderc v2025.4's DEPS file. Populate
# them separately and point shaderc at the sources, instead of git-sync-deps.
FetchContent_Declare(spirv-headers
  GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Headers.git
  GIT_TAG 01e0577914a75a2569c846778c2f93aa8e6feddd
  GIT_SHALLOW FALSE)
FetchContent_Declare(spirv-tools
  GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Tools.git
  GIT_TAG 19042c8921f35f7bec56b9e5c96c5f5691588ca8
  GIT_SHALLOW FALSE)
FetchContent_Declare(glslang
  GIT_REPOSITORY https://github.com/KhronosGroup/glslang.git
  GIT_TAG d213562e35573012b6348b2d584457c3704ac09b
  GIT_SHALLOW FALSE)
FetchContent_Declare(shaderc
  GIT_REPOSITORY https://github.com/google/shaderc.git
  GIT_TAG 73743588fe9c39f2f1c780a087d94afac691a189
  GIT_SHALLOW FALSE)
# Only its C API headers are needed; the Android build does not package the runtime.
FetchContent_Declare(spirv-cross
  GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Cross.git
  GIT_TAG 5d127b917f080c6f052553c47170ec0ba702e54f
  GIT_SHALLOW FALSE)

foreach(_dep spirv-headers spirv-tools glslang shaderc spirv-cross)
  FetchContent_GetProperties(${_dep})
  if(NOT ${_dep}_POPULATED)
    FetchContent_Populate(${_dep})
  endif()
endforeach()

set(SHADERC_SKIP_TESTS ON CACHE BOOL "" FORCE)
set(SHADERC_SKIP_EXAMPLES ON CACHE BOOL "" FORCE)
set(SHADERC_SKIP_EXECUTABLES ON CACHE BOOL "" FORCE)
set(SHADERC_SKIP_INSTALL ON CACHE BOOL "" FORCE)
set(SHADERC_ENABLE_WGSL_OUTPUT OFF CACHE BOOL "" FORCE)
set(SHADERC_ENABLE_WERROR_COMPILE OFF CACHE BOOL "" FORCE)
# gpu_device.cpp includes "spirv_cross/spirv_cross_c.h"; the repo keeps it at its root.
set(SPIRVCrossIncludeDir "${CMAKE_BINARY_DIR}/spirv-cross-include")
file(MAKE_DIRECTORY "${SPIRVCrossIncludeDir}/spirv_cross")
configure_file("${spirv-cross_SOURCE_DIR}/spirv_cross_c.h"
               "${SPIRVCrossIncludeDir}/spirv_cross/spirv_cross_c.h" COPYONLY)
configure_file("${spirv-cross_SOURCE_DIR}/spirv.h"
               "${SPIRVCrossIncludeDir}/spirv_cross/spirv.h" COPYONLY)
set(SHADERC_SPIRV_HEADERS_DIR "${spirv-headers_SOURCE_DIR}" CACHE PATH "" FORCE)
set(SHADERC_SPIRV_TOOLS_DIR "${spirv-tools_SOURCE_DIR}" CACHE PATH "" FORCE)
set(SHADERC_GLSLANG_DIR "${glslang_SOURCE_DIR}" CACHE PATH "" FORCE)
set(SPIRV_SKIP_TESTS ON CACHE BOOL "" FORCE)
set(SPIRV_SKIP_EXECUTABLES ON CACHE BOOL "" FORCE)
set(GLSLANG_TESTS OFF CACHE BOOL "" FORCE)
set(ENABLE_GLSLANG_BINARIES OFF CACHE BOOL "" FORCE)
# Shaderc explicitly builds its shared library; keep the other subprojects static
# so SPIRV-Tools does not add another .so to the APK.
set(_android_saved_build_shared_libs "${BUILD_SHARED_LIBS}")
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
add_subdirectory("${shaderc_SOURCE_DIR}" "${CMAKE_BINARY_DIR}/shaderc-build")
set(BUILD_SHARED_LIBS "${_android_saved_build_shared_libs}" CACHE BOOL "" FORCE)
unset(_android_saved_build_shared_libs)

# Only the shared library is packaged; keep the unversioned file name for dlopen.
if(TARGET shaderc_shared)
  set_target_properties(shaderc_shared PROPERTIES VERSION "" SOVERSION "")
endif()
