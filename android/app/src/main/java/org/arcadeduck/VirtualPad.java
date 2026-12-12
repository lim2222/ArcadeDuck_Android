// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

/**
 * Virtual pad indices shared with {@code src/arcadeduck-android/android_input_source.h}.
 * Touch controls and physical gamepads both produce these events.
 */
public final class VirtualPad {
    private VirtualPad() {}

    // Buttons.
    public static final int UP = 0;
    public static final int DOWN = 1;
    public static final int LEFT = 2;
    public static final int RIGHT = 3;
    public static final int BUTTON_1 = 4;
    public static final int BUTTON_2 = 5;
    public static final int BUTTON_3 = 6;
    public static final int BUTTON_4 = 7;
    public static final int BUTTON_5 = 8;
    public static final int BUTTON_6 = 9;
    public static final int START = 10;
    public static final int COIN = 11;
    public static final int L2 = 12;
    public static final int R2 = 13;
    public static final int L3 = 14;
    public static final int R3 = 15;
    public static final int TEST = 16;
    public static final int SERVICE = 17;
    public static final int BUTTON_7 = 18;
    public static final int BUTTON_8 = 19;
    public static final int START2 = 20;
    public static final int COIN2 = 21;

    // Separate virtual buttons for the standalone DualShock touch controls.
    public static final int DS_CROSS = 22;
    public static final int DS_CIRCLE = 23;
    public static final int DS_SQUARE = 24;
    public static final int DS_TRIANGLE = 25;
    public static final int DS_START = 26;
    public static final int DS_SELECT = 27;

    // Axes.
    public static final int AXIS_LEFT_X = 0;
    public static final int AXIS_LEFT_Y = 1;
    public static final int AXIS_RIGHT_X = 2;
    public static final int AXIS_RIGHT_Y = 3;
    public static final int AXIS_LEFT_TRIGGER = 4;
    public static final int AXIS_RIGHT_TRIGGER = 5;
}
