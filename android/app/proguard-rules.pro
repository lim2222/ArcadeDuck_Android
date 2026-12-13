# SPDX-FileCopyrightText: 2026 lim2222
# SPDX-License-Identifier: GPL-3.0

# Native methods are bound by name in JNI_OnLoad(), so R8 must not rename them
# or remove their class if shrinking is enabled.
-keepclasseswithmembernames class * {
    native <methods>;
}

# Called by name from JNI_OnLoad()/native code.
-keepclassmembers class org.arcadeduck.NativeBridge {
    private static void onHostMessage(java.lang.String);
    private static void onOSDMessage(int, java.lang.String, java.lang.String, float);
    private static void onPerformanceStats(java.lang.String);
    private static void onRumble(int, int, int);
}
