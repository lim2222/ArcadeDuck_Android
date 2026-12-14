# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0

add_library(arcadeduck SHARED
  android_host.cpp
  android_host.h
  custom_driver_android.cpp
  custom_driver_android.h
  oboe_audio_stream.cpp
  android_audio_stream.cpp
  android_game_library.cpp
  android_game_library.h
  android_input_source.cpp
  android_input_source.h
  asset_extractor.cpp
  asset_extractor.h
  jni_bridge.cpp
)

target_link_libraries(arcadeduck PRIVATE core common scmversion)
target_link_libraries(arcadeduck PRIVATE android log aaudio)
if(ANDROID)
  target_link_libraries(arcadeduck PRIVATE adrenotools oboe)
endif()

# The JNI entry points must remain visible in the shared object.
set_target_properties(arcadeduck PROPERTIES
  CXX_VISIBILITY_PRESET default
  VISIBILITY_INLINES_HIDDEN OFF
)

# SDL2 exports its own JNI_OnLoad, which registers methods on SDL's Java glue
# classes (org.libsdl.app.*). This app does not include those classes: it renders
# through EGL and feeds input through its own source. SDL's entry point is renamed
# in AndroidDependencies.cmake, and symbols from static archives stay hidden; the
# NativeBridge entry points live in this target and stay exported.
target_link_options(arcadeduck PRIVATE "LINKER:--exclude-libs,ALL")

add_core_resources(arcadeduck)
