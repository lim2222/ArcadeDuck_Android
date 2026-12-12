# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0

# Native methods are bound by name in JNI_OnLoad(), so R8 must not rename them
# or remove their class if shrinking is enabled.
-keepclasseswithmembernames class * {
    native <methods>;
}
