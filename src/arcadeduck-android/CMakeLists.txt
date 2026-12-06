# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0

add_library(arcadeduck SHARED
  android_host.cpp
  android_host.h
  android_input_source.cpp
  android_input_source.h
  asset_extractor.cpp
  asset_extractor.h
  jni_bridge.cpp
)

target_link_libraries(arcadeduck PRIVATE core common scmversion)
target_link_libraries(arcadeduck PRIVATE android log)

# The JNI entry points must remain visible in the shared object.
set_target_properties(arcadeduck PROPERTIES
  CXX_VISIBILITY_PRESET default
  VISIBILITY_INLINES_HIDDEN OFF
)

add_core_resources(arcadeduck)
