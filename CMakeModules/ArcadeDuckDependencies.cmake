# From PCSX2: On macOS, Mono.framework contains an ancient version of libpng. We don't want that.
# Avoid it by telling cmake to avoid finding frameworks while we search for libpng.
if(APPLE)
  set(FIND_FRAMEWORK_BACKUP ${CMAKE_FIND_FRAMEWORK})
  set(CMAKE_FIND_FRAMEWORK NEVER)
endif()

# Enable threads everywhere.
set(THREADS_PREFER_PTHREAD_FLAG ON)
find_package(Threads REQUIRED)

find_package(SDL2 2.30.6 REQUIRED)
find_package(Zstd 1.5.6 REQUIRED)
find_package(WebP REQUIRED) # v1.4.0, spews an error on Linux because no pkg-config.
if(ANDROID)
  # The libwebp encoder calls into SharpYUV, which upstream ships as a separate
  # static archive. CMake's FindWebP does not surface it, so attach it to the
  # imported target.
  find_library(SHARPYUV_LIBRARY NAMES sharpyuv REQUIRED)
  set_property(TARGET WebP::libwebp APPEND PROPERTY INTERFACE_LINK_LIBRARIES "${SHARPYUV_LIBRARY}")
endif()
find_package(ZLIB REQUIRED) # 1.3, but Mac currently doesn't use it.
find_package(PNG 1.6.40 REQUIRED)
find_package(JPEG REQUIRED)
find_package(Freetype 2.13.2 REQUIRED) # 2.13.3, but flatpak is still on 2.13.2.
if(NOT ANDROID)
  # Official lunasvg does not ship the C wrapper used by ImGui's SVG-in-font
  # renderer, which is disabled on Android.
  find_package(lunasvg 2.4.1 REQUIRED)
endif()
find_package(cpuinfo REQUIRED)
find_package(SoundTouch 2.3.3 REQUIRED)

if(ANDROID)
  # The Android dependency build compiles SoundTouch's C wrapper into a static
  # archive (the upstream project only installs it as a shared DLL). Expose it
  # under the same target name the desktop builds use.
  find_library(SOUNDTOUCHDLL_LIBRARY NAMES SoundTouchDLL REQUIRED)
  add_library(SoundTouch::SoundTouchDLL STATIC IMPORTED)
  set_target_properties(SoundTouch::SoundTouchDLL PROPERTIES
    IMPORTED_LOCATION "${SOUNDTOUCHDLL_LIBRARY}"
    INTERFACE_LINK_LIBRARIES SoundTouch::SoundTouch)
endif()

if(NOT ANDROID)
  # Discord RPC has no Android integration in this port and is not needed for the
  # milestone builds. The achievements code does not use it directly.
  find_package(DiscordRPC 3.4.0 REQUIRED)
endif()

if(NOT WIN32 AND NOT ANDROID)
  # Android uses a null HTTP downloader for now; libcurl/TLS is deferred.
  find_package(CURL REQUIRED)
endif()

if(ENABLE_X11)
  find_package(X11 REQUIRED)
  if (NOT X11_Xrandr_FOUND)
    message(FATAL_ERROR "XRandR extension is required")
  endif()
endif()

if(ENABLE_WAYLAND)
  find_package(ECM REQUIRED NO_MODULE)
  list(APPEND CMAKE_MODULE_PATH "${ECM_MODULE_PATH}")
  find_package(Wayland REQUIRED Egl)
endif()

if(ENABLE_VULKAN)
  # Android loads shaderc from the APK at runtime and only needs its headers,
  # which src/util/CMakeLists.txt finds in the deps prefix.
  if(NOT ANDROID)
    find_package(Shaderc REQUIRED)
    find_package(spirv_cross_c_shared REQUIRED)
  endif()

  if(LINUX)
    # We need to add the rpath for shaderc to the executable.
    get_target_property(SHADERC_LIBRARY Shaderc::shaderc_shared IMPORTED_LOCATION)
    get_filename_component(SHADERC_LIBRARY_DIRECTORY ${SHADERC_LIBRARY} DIRECTORY)
    list(APPEND CMAKE_BUILD_RPATH ${SHADERC_LIBRARY_DIRECTORY})
    get_target_property(SPIRV_CROSS_LIBRARY spirv-cross-c-shared IMPORTED_LOCATION)
    get_filename_component(SPIRV_CROSS_LIBRARY_DIRECTORY ${SPIRV_CROSS_LIBRARY} DIRECTORY)
    list(APPEND CMAKE_BUILD_RPATH ${SPIRV_CROSS_LIBRARY_DIRECTORY})
  endif()
endif()

if(LINUX)
  find_package(UDEV REQUIRED)
endif()

if(NOT WIN32 AND NOT APPLE AND NOT ANDROID)
  find_package(Libbacktrace REQUIRED)
endif()

if(NOT WIN32 AND NOT ANDROID)
  find_package(FFMPEG COMPONENTS avcodec avformat avutil swresample swscale)
  if(NOT FFMPEG_FOUND)
    message(WARNING "FFmpeg not found, using bundled headers.")
  endif()
endif()
if(NOT FFMPEG_FOUND)
  set(FFMPEG_INCLUDE_DIRS "${CMAKE_SOURCE_DIR}/dep/ffmpeg/include")
endif()

if(APPLE)
  set(CMAKE_FIND_FRAMEWORK ${FIND_FRAMEWORK_BACKUP})
endif()
