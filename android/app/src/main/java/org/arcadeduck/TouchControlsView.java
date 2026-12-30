// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * On-screen arcade controls: a D-pad, six action buttons, Start and Coin, and an analog stick.
 *
 * <p>Multi-touch is tracked per pointer; sliding a finger from one control to another releases
 * the old one and presses the new one. Events are forwarded to the virtual pad in the native
 * layer, so they use the same bindings as a physical gamepad.
 *
 * <p>Controls can be edited: positions are stored normalized to the view and every control has
 * its own scale, so a layout can be dragged together and persisted across launches.
 *
 * <p>The analog stick behavior is adapted from MAME4droid's TouchStick
 * (Copyright (C) David Valdeita (Seleuco), GPL-2.0-or-later).
 */
public final class TouchControlsView extends View {
    public interface EditListener {
        void onControlSelected(int button);

        /** A control was tapped while the Map tool was active. */
        void onControlSelectedForMapping(int button);
    }

    /** Receives the pad events the overlay generates. Defaults to the local native input. */
    public interface InputSink {
        void setButton(int index, boolean pressed);

        void setAxis(int index, float value);

        void setPointerPosition(float x, float y);
    }

    private static final InputSink LOCAL_INPUT_SINK = new InputSink() {
        @Override
        public void setButton(int index, boolean pressed) {
            NativeBridge.setButton(index, pressed);
        }

        @Override
        public void setAxis(int index, float value) {
            NativeBridge.setAxis(index, value);
        }

        @Override
        public void setPointerPosition(float x, float y) {
            NativeBridge.setPointerPosition(x, y);
        }
    };

    private InputSink mInputSink = LOCAL_INPUT_SINK;

    /** Redirects the overlay's pad events, e.g. to a Remote Play viewer. Pass null for local. */
    public void setInputSink(InputSink sink) {
        mInputSink = (sink != null) ? sink : LOCAL_INPUT_SINK;
    }

    private static final int NUM_CONTROLS = 38;
    private static final int STICK = 12;
    private static final int TATACON = 13;
    private static final int LIGHTGUN = 14;
    private static final int DRIVE_STEER = 15;
    private static final int PEDAL_BRAKE = 16;
    private static final int PEDAL_ACCEL = 17;
    private static final int STICK_RIGHT = 18;
    private static final int TEST = 19;
    private static final int SERVICE = 20;
    private static final int EXTRA_BUTTON_7 = 21;
    private static final int EXTRA_BUTTON_8 = 22;
    private static final int START2 = 23;
    private static final int COIN2 = 24;
    private static final int DANCE_LEFT = 25;
    private static final int DANCE_DOWN = 26;
    private static final int DANCE_UP = 27;
    private static final int DANCE_RIGHT = 28;
    private static final int L3_BUTTON = 29;
    private static final int R3_BUTTON = 30;
    private static final int ANALOG_BUTTON = 31;
    // DualShock-specific controls, separate from the generic arcade buttons.
    private static final int DS_CROSS = 32;
    private static final int DS_CIRCLE = 33;
    private static final int DS_SQUARE = 34;
    private static final int DS_TRIANGLE = 35;
    private static final int DS_START = 36;
    private static final int DS_SELECT = 37;
    private static final float STEER_MAX_ROTATION_DEGREES = 90.0f;
    private static final long LIGHTGUN_LONG_PRESS_MS = 300L;
    private static final float STICK_DEADZONE = 0.12f;
    private static final float TATACON_ASPECT = 1900.0f / 1216.0f;
    private static final int PRESSED_FILL_COLOR = 0xCCFFD24A;
    private static final int IDLE_FILL_COLOR = 0x59000000;
    private static final int PRESSED_STROKE_COLOR = 0xFFFFFFFF;
    private static final int IDLE_STROKE_COLOR = 0x99FFFFFF;
    private static final float PORTRAIT_DEFAULT_ITEM_SCALE = 1.5f;
    private static final float LANDSCAPE_DEFAULT_ITEM_SCALE = 0.7f;
    private static final float MIN_ITEM_SCALE = 0.4f;
    private static final float MAX_ITEM_SCALE = 2.5f;
    private static final float MAX_TATACON_SCALE = 3.0f;
    private static final float MIN_ITEM_ALPHA = 0.15f;
    private static final float MAX_ITEM_MARGIN = 1.5f;

    private static final class Control {
        static final int MAP_DEFAULT = 0;

        final int button;
        String label;
        final RectF bounds = new RectF();
        boolean circle;
        boolean pressed;
        int pointers;
        float cornerRadius;
        float textSize;
        int mapType = MAP_DEFAULT;
        int mapIndex = -1;
        String mapName;

        Control(int button, String label) {
            this.button = button;
            this.label = label;
        }
    }

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMarginPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mPath = new Path();
    private final RectF mSkinRect = new RectF();
    private final Control[] mControls = new Control[NUM_CONTROLS];
    private final String[] mDefaultLabels = new String[NUM_CONTROLS];
    // 64-bit: control indices go past 31, and Java's int shifts wrap at 32.
    private final Map<Integer, Long> mPointerButtonMasks = new HashMap<>();
    private final Map<Integer, Integer> mPointerDPadMasks = new HashMap<>();

    // Customizable layout: normalized center position and per-control scale.
    private final float[] mNormX = new float[NUM_CONTROLS];
    private final float[] mNormY = new float[NUM_CONTROLS];
    private final float[] mItemScale = new float[NUM_CONTROLS];
    private final boolean[] mItemVisible = new boolean[NUM_CONTROLS];
    private final float[] mItemAlpha = new float[NUM_CONTROLS];
    private final float[] mItemMargin = new float[NUM_CONTROLS];
    private boolean mHasCustomLayout;
    // Set when a saved layout was just loaded: the next preset application keeps the
    // visibility stored in that layout instead of recomputing it from the preset.
    private boolean mPreserveVisibilityOnApply;

    // Edit mode state.
    private boolean mEditMode;
    private boolean mMappingMode;
    private int mEditPreset = -1;
    private int mSelectedButton = -1;
    private EditListener mEditListener;
    private Runnable mAnalogToggleListener;

    // Remappable axes for the controls that produce an analog value.
    private int mSteerAxis = VirtualPad.AXIS_LEFT_X;
    private final int[] mPedalAxis = {VirtualPad.AXIS_RIGHT_TRIGGER, VirtualPad.AXIS_LEFT_TRIGGER};
    private final Map<Integer, Integer> mEditPointerButtons = new HashMap<>();
    private final Map<Integer, float[]> mEditPointerOffsets = new HashMap<>();

    // Analog stick state.
    // Analog sticks: slot 0 is the left stick, slot 1 the right one.
    private static final int STICK_SLOTS = 2;
    private final int[] mStickPointerId = {-1, -1};
    private final float[] mStickKnobX = new float[STICK_SLOTS];
    private final float[] mStickKnobY = new float[STICK_SLOTS];
    private final boolean[] mStickAtEdge = new boolean[STICK_SLOTS];
    private boolean mStickAsDPad;
    private int mStickDigitalMask;

    private static int StickControlFor(int slot) {
        return (slot == 0) ? STICK : STICK_RIGHT;
    }

    private static int StickAxisXFor(int slot) {
        return (slot == 0) ? VirtualPad.AXIS_LEFT_X : VirtualPad.AXIS_RIGHT_X;
    }

    private static int StickAxisYFor(int slot) {
        return (slot == 0) ? VirtualPad.AXIS_LEFT_Y : VirtualPad.AXIS_RIGHT_Y;
    }

    // Taiko drum.
    private TaikoDrum mTaikoDrum;

    // The analog toggle is consumed by one pointer until it lifts, so changing the layout
    // underneath the finger cannot press whatever moves into that spot.
    private int mAnalogPointerId = -1;
    private boolean mPreserveAnalogPointer;
    private boolean mApplyingPadMode;

    // Touch light gun.
    private int mLightgunPointerId = -1;
    private int mLightgunFirePointerId = -1;
    private boolean mLightgunTriggerHeld;
    private boolean mLightgunSecondHeld;
    private boolean mLightgunSecondLatched;
    private final Handler mLightgunHandler = new Handler(Looper.getMainLooper());
    private final Runnable mLightgunLongPress = this::onLightgunLongPress;

    // Steering wheel and pedals.
    private int mSteerPointerId = -1;
    private float mSteerValue;
    private final int[] mPedalPointer = {-1, -1};
    private final float[] mPedalValue = {0.0f, 0.0f};
    private Bitmap mSteeringImage;
    private boolean mSteeringImageLoaded;
    private final Matrix mSteeringMatrix = new Matrix();
    private final Paint mSteeringPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private float mControlScale = 1.0f;
    private float mControlAlpha = 1.0f;

    // Images of the selected button skin, keyed by control name ("button1", "start", ...).
    private Map<String, Bitmap> mSkinImages = Collections.emptyMap();
    private String mSkinFolder;
    private final Paint mSkinPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    public TouchControlsView(Context context) {
        super(context);
        mSkinFolder = Prefs.getButtonSkinFolder(context);
        mSkinImages = ButtonSkinStore.loadSelected(context);
        setWillNotDraw(false);
        setFocusable(false);
        setClickable(false);

        for (int i = 0; i < NUM_CONTROLS; i++) {
            mDefaultLabels[i] = labelForButton(i);
            mControls[i] = new Control(i, mDefaultLabels[i]);
            mItemScale[i] = getDefaultItemScale();
            mItemVisible[i] = (i != LIGHTGUN && i != DRIVE_STEER && i != PEDAL_BRAKE && i != PEDAL_ACCEL &&
                               i != STICK_RIGHT && i != DANCE_LEFT && i != DANCE_DOWN && i != DANCE_UP &&
                               i != DANCE_RIGHT);
            mItemAlpha[i] = 1.0f;
            mItemMargin[i] = defaultMarginFor(i);
        }

        mStrokePaint.setStyle(Paint.Style.STROKE);
        mMarginPaint.setStyle(Paint.Style.STROKE);
        mMarginPaint.setColor(0x88FFC94A);
        mMarginPaint.setStrokeWidth(dp(1.5f));
        mMarginPaint.setPathEffect(new DashPathEffect(new float[]{dp(6), dp(6)}, 0.0f));
        mTextPaint.setTextAlign(Paint.Align.CENTER);
        mTextPaint.setTypeface(Typeface.DEFAULT_BOLD);

        mTaikoDrum = new TaikoDrum(context, (button, pressed) -> {
            if (pressed)
                pressControl(button);
            else
                releaseControl(button);
        });
        mTaikoDrum.setSkinImages(mSkinImages);
    }

    private static float defaultMarginFor(int index) {
        // Reserve some blank space around the six action buttons by default, so
        // overlapping them creates combined-press zones.
        return (index >= VirtualPad.BUTTON_1 && index <= VirtualPad.BUTTON_6) ? 0.4f : 0.0f;
    }

    /** Portrait has room for larger controls; in landscape they cover too much of the picture. */
    private float getDefaultItemScale() {
        return (getHeight() > getWidth()) ? PORTRAIT_DEFAULT_ITEM_SCALE : LANDSCAPE_DEFAULT_ITEM_SCALE;
    }

    private static String labelForButton(int button) {
        if (button == L3_BUTTON)
            return "L3";
        if (button == R3_BUTTON)
            return "R3";
        if (button == ANALOG_BUTTON)
            return "ANALOG";
        if (button == DS_CROSS)
            return "\u2715";
        if (button == DS_CIRCLE)
            return "\u25CB";
        if (button == DS_SQUARE)
            return "\u25A1";
        if (button == DS_TRIANGLE)
            return "\u25B3";
        if (button == DS_START)
            return "START";
        if (button == DS_SELECT)
            return "SELECT";

        switch (button) {
            case VirtualPad.UP:
                return "\u25B2";
            case VirtualPad.DOWN:
                return "\u25BC";
            case VirtualPad.LEFT:
                return "\u25C0";
            case VirtualPad.RIGHT:
                return "\u25B6";
            case VirtualPad.START:
                return "P1 START";
            case VirtualPad.COIN:
                return "P1 COIN";
            case STICK:
                return "";
            case TATACON:
                return "";
            case LIGHTGUN:
                return "";
            case DRIVE_STEER:
                return "STEER";
            case PEDAL_BRAKE:
                return "BRAKE";
            case PEDAL_ACCEL:
                return "GAS";
            case TEST:
                return "TEST";
            case SERVICE:
                return "SERVICE";
            case EXTRA_BUTTON_7:
                return "7";
            case EXTRA_BUTTON_8:
                return "8";
            case START2:
                return "P2 START";
            case COIN2:
                return "P2 COIN";
            case DANCE_LEFT:
                return "\u25C0";
            case DANCE_DOWN:
                return "\u25BC";
            case DANCE_UP:
                return "\u25B2";
            case DANCE_RIGHT:
                return "\u25B6";
            default:
                return Integer.toString(button - VirtualPad.BUTTON_1 + 1);
        }
    }

    /** Human-readable name of a control, used by the layout editor. */
    public static String controlName(int button) {
        if (button <= VirtualPad.RIGHT)
            return "D-pad";

        switch (button) {
            case VirtualPad.START:
                return "Start";
            case VirtualPad.COIN:
                return "Coin";
            case STICK:
                return "Stick";
            case TATACON:
                return "Taiko drum";
            case LIGHTGUN:
                return "Touch lightgun";
            case DRIVE_STEER:
                return "Steering";
            case PEDAL_BRAKE:
                return "Brake pedal";
            case PEDAL_ACCEL:
                return "Throttle pedal";
            case TEST:
                return "Test switch";
            case SERVICE:
                return "Service switch";
            case EXTRA_BUTTON_7:
                return "Button 7";
            case EXTRA_BUTTON_8:
                return "Button 8";
            case START2:
                return "Start (P2)";
            case COIN2:
                return "Coin (P2)";
            case DANCE_LEFT:
                return "Dance pad left";
            case DANCE_DOWN:
                return "Dance pad down";
            case DANCE_UP:
                return "Dance pad up";
            case DANCE_RIGHT:
                return "Dance pad right";
            case L3_BUTTON:
                return "L3";
            case R3_BUTTON:
                return "R3";
            case DS_CROSS:
                return "DS Cross";
            case DS_CIRCLE:
                return "DS Circle";
            case DS_SQUARE:
                return "DS Square";
            case DS_TRIANGLE:
                return "DS Triangle";
            case DS_START:
                return "DS Start";
            case DS_SELECT:
                return "DS Select";
            default:
                return "Button " + (button - VirtualPad.BUTTON_1 + 1);
        }
    }

    /** The D-pad arms are edited as a single control, represented by {@link VirtualPad#UP}. */
    private static int editGroupOf(int button) {
        return (button <= VirtualPad.RIGHT) ? VirtualPad.UP : button;
    }

    public static final int CONTROLLER_DRUM = 0;
    public static final int CONTROLLER_STICK = 1;
    public static final int CONTROLLER_DPAD = 2;
    public static final int CONTROLLER_LIGHTGUN = 3;
    public static final int CONTROLLER_WHEEL = 4;
    public static final int CONTROLLER_TWIN_STICK = 5;
    public static final int CONTROLLER_DANCE_PAD = 6;
    public static final int CONTROLLER_DUALSHOCK = 7;
    public static final int CONTROLLER_CUSTOM = 8;

    // Mapping target types stored in the layout.
    public static final int MAP_BUTTON = 1;
    public static final int MAP_AXIS = 2;

    /** Whether the left stick also presses the digital D-pad, without highlighting it. */
    public void setApplyingPadMode(boolean applying) {
        mApplyingPadMode = applying;
    }

    public void setStickAsDPad(boolean enabled) {
        if (mStickAsDPad == enabled)
            return;
        mStickAsDPad = enabled;
        if (!enabled)
            updateStickDigitalButtons(0);
    }

    public void setMappingMode(boolean enabled) {
        if (mMappingMode == enabled)
            return;
        mMappingMode = enabled;
        invalidate();
    }

    public boolean isMappingMode() {
        return mMappingMode;
    }

    public void setControlMapping(int index, int type, int nativeIndex, String name) {
        final Control control = mControls[index];
        // Drop whatever the old mapping was holding before switching it.
        if (control.mapType == MAP_BUTTON && control.mapIndex >= 0)
            mInputSink.setButton(control.mapIndex, false);
        else if (control.mapType == MAP_AXIS && control.mapIndex >= 0)
            mInputSink.setAxis(control.mapIndex, 0.0f);

        control.mapType = type;
        control.mapIndex = nativeIndex;
        control.mapName = name;

        if (index == DRIVE_STEER && type == MAP_AXIS)
            mSteerAxis = nativeIndex;
        else if (index == PEDAL_BRAKE && type == MAP_AXIS)
            mPedalAxis[0] = nativeIndex;
        else if (index == PEDAL_ACCEL && type == MAP_AXIS)
            mPedalAxis[1] = nativeIndex;

        invalidate();
    }

    /** Controls that can be remapped: plain buttons, the steering strip and the pedals. */
    private boolean isMappable(int index) {
        if (index == STICK || index == STICK_RIGHT || index == TATACON || index == LIGHTGUN)
            return false;
        return true;
    }

    /** Digital mode hides the sticks and L3/R3, matching the 0x41 response. */
    private int mPadMode = Prefs.PAD_MODE_AUTO;
    private int mCurrentPreset = -1;

    public void setPadMode(int mode) {
        if (mPadMode == mode)
            return;
        mPadMode = mode;
        if (!mHasCustomLayout && mCurrentPreset == CONTROLLER_DUALSHOCK)
            layoutControls(getWidth(), getHeight());
        invalidate();
    }

    /**
     * Shows only the controls of one controller type: drum (Tatacon, Start, Coin), arcade stick
     * (analog stick, Start, Coin, buttons 1-6) or D-pad (D-pad, Start, Coin, buttons 1-6).
     */
    public void applyControllerPreset(int preset) {
        mCurrentPreset = preset;
        final boolean[] savedVisibility = mPreserveVisibilityOnApply ? mItemVisible.clone() : null;
        restoreDefaultLabels();
        for (int i = 0; i < NUM_CONTROLS; i++)
            mItemVisible[i] = true;

        final boolean custom = (preset == CONTROLLER_CUSTOM);
        // The separate DualShock buttons belong to the custom layout; the DS preset
        // keeps its labeled generic buttons.
        for (int i = DS_CROSS; i <= DS_SELECT; i++)
            mItemVisible[i] = custom;
        // The aiming surface only belongs to the light gun and custom presets.
        mItemVisible[LIGHTGUN] = (preset == CONTROLLER_LIGHTGUN || custom);
        // Driving controls belong to the steering wheel and custom presets.
        final boolean wheel = (preset == CONTROLLER_WHEEL);
        mItemVisible[DRIVE_STEER] = wheel || custom;
        mItemVisible[PEDAL_BRAKE] = wheel || custom;
        mItemVisible[PEDAL_ACCEL] = wheel || custom;
        // The right stick belongs to the twin stick, DualShock and custom presets.
        mItemVisible[STICK_RIGHT] = (preset == CONTROLLER_TWIN_STICK || preset == CONTROLLER_DUALSHOCK || custom);
        // L3/R3 only exist on the DualShock and custom layouts.
        mItemVisible[L3_BUTTON] = (preset == CONTROLLER_DUALSHOCK || custom);
        mItemVisible[R3_BUTTON] = (preset == CONTROLLER_DUALSHOCK || custom);
        // The Analog toggle is the equivalent of the DualShock's Analog button.
        mItemVisible[ANALOG_BUTTON] = (preset == CONTROLLER_DUALSHOCK);
        // Buttons 7/8 only on the full button panels; P2 start/coin are always available.
        final boolean fullPad = (preset == CONTROLLER_STICK || preset == CONTROLLER_TWIN_STICK ||
                                 preset == CONTROLLER_DPAD || preset == CONTROLLER_WHEEL ||
                                 preset == CONTROLLER_DUALSHOCK || custom);
        mItemVisible[EXTRA_BUTTON_7] = fullPad;
        mItemVisible[EXTRA_BUTTON_8] = fullPad;
        // Dance pad arrows belong to the dance pad and custom presets.
        final boolean dance = (preset == CONTROLLER_DANCE_PAD || custom);
        for (int i = DANCE_LEFT; i <= DANCE_RIGHT; i++)
            mItemVisible[i] = dance;
        if (!mItemVisible[LIGHTGUN]) {
            // Drop any pending long press and held gun buttons.
            mLightgunHandler.removeCallbacks(mLightgunLongPress);
            mLightgunPointerId = -1;
            mLightgunFirePointerId = -1;
            setLightgunTrigger(false);
            setLightgunSecond(false);
            mLightgunSecondLatched = false;
        }

        switch (preset) {
            case CONTROLLER_DRUM:
                // Only the drum plus Start/Coin.
                for (int i = VirtualPad.UP; i <= VirtualPad.BUTTON_6; i++)
                    mItemVisible[editGroupOf(i)] = false;
                mItemVisible[STICK] = false;
                break;

            case CONTROLLER_STICK:
                // Analog stick instead of the D-pad.
                for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++)
                    mItemVisible[editGroupOf(i)] = false;
                mItemVisible[TATACON] = false;
                break;

            case CONTROLLER_DPAD:
                mItemVisible[STICK] = false;
                mItemVisible[TATACON] = false;
                break;

            case CONTROLLER_LIGHTGUN:
                // Only the aiming surface (invisible) plus Start and Coin.
                for (int i = VirtualPad.UP; i <= VirtualPad.BUTTON_6; i++)
                    mItemVisible[editGroupOf(i)] = false;
                mItemVisible[STICK] = false;
                mItemVisible[TATACON] = false;
                break;

            case CONTROLLER_WHEEL:
                // Steering strip and pedals, with buttons 1-6 as spare inputs.
                for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++)
                    mItemVisible[editGroupOf(i)] = false;
                mItemVisible[STICK] = false;
                mItemVisible[TATACON] = false;
                break;

            case CONTROLLER_TWIN_STICK:
                // Both sticks plus buttons 1-6.
                for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++)
                    mItemVisible[editGroupOf(i)] = false;
                mItemVisible[TATACON] = false;
                break;

            case CONTROLLER_DANCE_PAD:
                // Four separate arrows plus Start and Coin.
                for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++)
                    mItemVisible[editGroupOf(i)] = false;
                mItemVisible[STICK] = false;
                mItemVisible[TATACON] = false;
                break;

            case CONTROLLER_DUALSHOCK:
            {
                // D-pad, face buttons, shoulder buttons, Start and Select; the sticks and
                // L3/R3 only exist in analog mode.
                final boolean analog = (mPadMode != Prefs.PAD_MODE_DIGITAL);
                mItemVisible[STICK] = analog;
                mItemVisible[STICK_RIGHT] = analog;
                mItemVisible[L3_BUTTON] = analog;
                mItemVisible[R3_BUTTON] = analog;
                mItemVisible[TATACON] = false;
                mItemVisible[TEST] = false;
                mItemVisible[SERVICE] = false;
                mItemVisible[START2] = false;
                mItemVisible[COIN2] = false;
                mControls[VirtualPad.BUTTON_1].label = "\u2715"; // ✕
                mControls[VirtualPad.BUTTON_2].label = "\u25CB"; // ○
                mControls[VirtualPad.BUTTON_3].label = "\u25A1"; // □
                mControls[VirtualPad.BUTTON_4].label = "\u25B3"; // △
                mControls[VirtualPad.BUTTON_5].label = "L1";
                mControls[VirtualPad.BUTTON_6].label = "R1";
                mControls[EXTRA_BUTTON_7].label = "L2";
                mControls[EXTRA_BUTTON_8].label = "R2";
                mControls[VirtualPad.START].label = "START";
                mControls[VirtualPad.COIN].label = "SELECT";
            }
            break;

            case CONTROLLER_CUSTOM:
                // Everything is available; the user hides what the game does not need.
                break;

            default:
                return;
        }

        if (savedVisibility != null) {
            System.arraycopy(savedVisibility, 0, mItemVisible, 0, NUM_CONTROLS);
            mPreserveVisibilityOnApply = false;
        }

        if (!mHasCustomLayout)
            layoutControls(getWidth(), getHeight());

        releaseAll();
        invalidate();
    }

    /**
     * Switches to a controller type as an explicit user choice: the type's default
     * arrangement and sizes replace whatever layout the previous type left behind.
     * Unlike {@link #applyControllerPreset}, which preserves a saved layout when a game
     * loads, this resets positions, scales, opacity and margins to the new type's
     * defaults. Button mappings are kept. The custom type keeps the current layout.
     */
    public void switchControllerPreset(int preset) {
        if (preset < 0 || preset == CONTROLLER_CUSTOM) {
            applyControllerPreset(preset);
            return;
        }

        mCurrentPreset = preset;
        mHasCustomLayout = false;
        mPreserveVisibilityOnApply = false;
        for (int i = 0; i < NUM_CONTROLS; i++) {
            mItemScale[i] = getDefaultItemScale();
            mItemAlpha[i] = 1.0f;
            mItemMargin[i] = defaultMarginFor(i);
        }
        // With no custom layout, layoutControls applies the new preset's defaults.
        layoutControls(getWidth(), getHeight());
        mHasCustomLayout = true;
        applyControllerPreset(preset);
    }

    private void restoreDefaultLabels() {
        for (int i = 0; i < NUM_CONTROLS; i++)
            mControls[i].label = mDefaultLabels[i];
    }

    /** Releases every pressed control, e.g. when the activity pauses. */
    public void releaseAll() {
        if (!mPreserveAnalogPointer)
            mAnalogPointerId = -1;
        updateStickDigitalButtons(0);
        for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++)
            releaseControlFully(i);
        for (int i : BUTTON_CONTROLS)
            releaseControlFully(i);
        mPointerButtonMasks.clear();
        mPointerDPadMasks.clear();
        mTaikoDrum.reset();

        for (int slot = 0; slot < STICK_SLOTS; slot++) {
            mStickPointerId[slot] = -1;
            mStickKnobX[slot] = 0.0f;
            mStickKnobY[slot] = 0.0f;
            mStickAtEdge[slot] = false;
            // A pad mode change neutralizes the pad natively; do not overwrite that with
            // the touch layer's zero values afterwards.
            if (!mApplyingPadMode) {
                mInputSink.setAxis(StickAxisXFor(slot), 0.0f);
                mInputSink.setAxis(StickAxisYFor(slot), 0.0f);
            }
        }

        mLightgunHandler.removeCallbacks(mLightgunLongPress);
        mLightgunPointerId = -1;
        mLightgunFirePointerId = -1;
        mLightgunTriggerHeld = false;
        mLightgunSecondHeld = false;
        mLightgunSecondLatched = false;

        mSteerPointerId = -1;
        mSteerValue = 0.0f;
        mPedalPointer[0] = -1;
        mPedalPointer[1] = -1;
        mPedalValue[0] = 0.0f;
        mPedalValue[1] = 0.0f;
        pushPedalAxes();

        invalidate();
    }

    /** Scales the controls relative to their default size. */
    public void setControlScale(float scale) {
        scale = Math.max(0.5f, Math.min(2.0f, scale));
        if (mControlScale == scale)
            return;
        mControlScale = scale;
        layoutControls(getWidth(), getHeight());
        invalidate();
    }

    /** Sets the opacity of the controls, from fully transparent to fully opaque. */
    public void setControlAlpha(float alpha) {
        alpha = Math.max(0.1f, Math.min(1.0f, alpha));
        if (mControlAlpha == alpha)
            return;
        mControlAlpha = alpha;
        mTaikoDrum.setAlpha(alpha);
        invalidate();
    }

    /** Applies a button skin folder (null = default drawing); reloads only on a change. */
    public void setButtonSkinFolder(String folder) {
        final String value = (folder == null || folder.isEmpty()) ? null : folder;
        if (value == null ? mSkinFolder == null : value.equals(mSkinFolder))
            return;
        mSkinFolder = value;
        mSkinImages = (value == null) ? Collections.emptyMap() : ButtonSkinStore.load(getContext(), value);
        if (mTaikoDrum != null)
            mTaikoDrum.setSkinImages(mSkinImages);
        invalidate();
    }

    /**
     * Skin image names for a control, in priority order, matching the file names inside a
     * skin zip. The DualShock preset draws its face buttons on BUTTON_1-4, L1/R1 on
     * BUTTON_5/6, L2/R2 on buttons 7/8 and START/SELECT on START/COIN, so the ds-prefixed
     * and shoulder names win there; numbered buttons also fall back to a shared
     * {@code button} image. Outside that preset those controls keep their plain
     * button/start/coin names (the separate DS controls of the custom layout use the
     * ds-prefixed names there).
     */
    private String[] skinNamesFor(int button) {
        final boolean dualShock = (mCurrentPreset == CONTROLLER_DUALSHOCK);
        if (button >= VirtualPad.BUTTON_1 && button <= VirtualPad.BUTTON_6) {
            final String numbered = "button" + (button - VirtualPad.BUTTON_1 + 1);
            if (dualShock) {
                switch (button) {
                    case VirtualPad.BUTTON_1: return new String[]{"ds_cross", numbered, "button"};
                    case VirtualPad.BUTTON_2: return new String[]{"ds_circle", numbered, "button"};
                    case VirtualPad.BUTTON_3: return new String[]{"ds_square", numbered, "button"};
                    case VirtualPad.BUTTON_4: return new String[]{"ds_triangle", numbered, "button"};
                    case VirtualPad.BUTTON_5: return new String[]{"l1", numbered, "button"};
                    case VirtualPad.BUTTON_6: return new String[]{"r1", numbered, "button"};
                    default: break;
                }
            }
            return new String[]{numbered, "button"};
        }
        switch (button) {
            case VirtualPad.START: return dualShock ? new String[]{"ds_start", "start"} :
                                                     new String[]{"start"};
            case VirtualPad.COIN: return dualShock ? new String[]{"ds_select", "coin"} :
                                                    new String[]{"coin"};
            case TEST: return new String[]{"test"};
            case SERVICE: return new String[]{"service"};
            case EXTRA_BUTTON_7: return dualShock ? new String[]{"l2", "button7", "button"} :
                                                   new String[]{"button7", "button"};
            case EXTRA_BUTTON_8: return dualShock ? new String[]{"r2", "button8", "button"} :
                                                   new String[]{"button8", "button"};
            case START2: return new String[]{"start2"};
            case COIN2: return new String[]{"coin2"};
            case DANCE_LEFT: return new String[]{"dance_left"};
            case DANCE_DOWN: return new String[]{"dance_down"};
            case DANCE_UP: return new String[]{"dance_up"};
            case DANCE_RIGHT: return new String[]{"dance_right"};
            case L3_BUTTON: return new String[]{"l3"};
            case R3_BUTTON: return new String[]{"r3"};
            case ANALOG_BUTTON: return new String[]{"analog"};
            case DS_CROSS: return new String[]{"ds_cross"};
            case DS_CIRCLE: return new String[]{"ds_circle"};
            case DS_SQUARE: return new String[]{"ds_square"};
            case DS_TRIANGLE: return new String[]{"ds_triangle"};
            case DS_START: return new String[]{"ds_start"};
            case DS_SELECT: return new String[]{"ds_select"};
            default: return null;
        }
    }

    private Bitmap skinBitmap(String name, boolean pressed) {
        return skinBitmapAny(new String[]{name}, pressed);
    }

    /** First matching skin image among the names; pressed variants win over idle ones. */
    private Bitmap skinBitmapAny(String[] names, boolean pressed) {
        if (names == null)
            return null;
        if (pressed) {
            for (String name : names) {
                final Bitmap bitmap = mSkinImages.get(name + "_pressed");
                if (bitmap != null)
                    return bitmap;
            }
        }
        for (String name : names) {
            final Bitmap bitmap = mSkinImages.get(name);
            if (bitmap != null)
                return bitmap;
        }
        return null;
    }

    /**
     * D-pad skin image for the currently pressed directions, in priority order: the exact
     * diagonal (e.g. {@code dpad_up_left_pressed}), then the single directions, then a generic
     * {@code dpad_pressed}, then the idle {@code dpad}. Opposite directions have no image of
     * their own and fall back to the single-direction images.
     */
    private Bitmap skinBitmapForDPad() {
        final boolean up = mControls[VirtualPad.UP].pressed;
        final boolean down = mControls[VirtualPad.DOWN].pressed;
        final boolean left = mControls[VirtualPad.LEFT].pressed;
        final boolean right = mControls[VirtualPad.RIGHT].pressed;
        final int count = (up ? 1 : 0) + (down ? 1 : 0) + (left ? 1 : 0) + (right ? 1 : 0);

        final List<String> candidates = new ArrayList<>();
        if (count == 0) {
            candidates.add("dpad");
        } else {
            if (up && left)
                candidates.add("dpad_up_left_pressed");
            if (up && right)
                candidates.add("dpad_up_right_pressed");
            if (down && left)
                candidates.add("dpad_down_left_pressed");
            if (down && right)
                candidates.add("dpad_down_right_pressed");
            if (up)
                candidates.add("dpad_up_pressed");
            if (down)
                candidates.add("dpad_down_pressed");
            if (left)
                candidates.add("dpad_left_pressed");
            if (right)
                candidates.add("dpad_right_pressed");
            candidates.add("dpad_pressed");
            candidates.add("dpad");
        }

        for (String name : candidates) {
            final Bitmap bitmap = mSkinImages.get(name);
            if (bitmap != null)
                return bitmap;
        }
        return null;
    }

    /** Draws the skin image for a control into its bounds; false when the skin has none. */
    private boolean drawSkinBitmap(Canvas canvas, Control control, boolean pressed) {
        final Bitmap bitmap = skinBitmapAny(skinNamesFor(control.button), pressed);
        if (bitmap == null)
            return false;
        mSkinPaint.setAlpha(Math.round(255.0f * mControlAlpha * getDrawnAlpha(control.button)));
        canvas.drawBitmap(bitmap, null, control.bounds, mSkinPaint);
        return true;
    }

    /** Selection ring over a skinned control while editing. */
    private void drawSkinSelection(Canvas canvas, Control control) {
        mStrokePaint.setColor(withItemAlpha(0xFFFFC94A, control.button));
        mStrokePaint.setStrokeWidth(dp(3));
        if (control.circle) {
            canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(),
                              control.bounds.width() / 2.0f, mStrokePaint);
        } else {
            canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mStrokePaint);
        }
    }

    public void setEditListener(EditListener listener) {
        mEditListener = listener;
    }

    /** Called when the ANALOG control is pressed, to toggle the pad between digital and analog. */
    public void setAnalogToggleListener(Runnable listener) {
        mAnalogToggleListener = listener;
    }

    /** Restricts the layout editor to the controls of a controller preset (-1 = all). */
    public void setEditPreset(int preset) {
        mEditPreset = preset;
        invalidate();
    }

    /** True if a control can be selected and edited with the current preset. */
    private boolean isEditable(int index) {
        final int group = editGroupOf(index);
        // Operator switches and player 2 start/coin are part of every controller layout except DS.
        if (mEditPreset != CONTROLLER_DUALSHOCK &&
            (group == TEST || group == SERVICE || group == START2 || group == COIN2))
            return true;
        if ((group == EXTRA_BUTTON_7 || group == EXTRA_BUTTON_8) && mEditPreset != CONTROLLER_DRUM &&
            mEditPreset != CONTROLLER_LIGHTGUN)
            return true;

        switch (mEditPreset) {
            case CONTROLLER_DRUM:
                return group == TATACON || group == VirtualPad.START || group == VirtualPad.COIN;

            case CONTROLLER_STICK:
                return group == STICK || group == VirtualPad.START || group == VirtualPad.COIN ||
                       (group >= VirtualPad.BUTTON_1 && group <= VirtualPad.BUTTON_6);

            case CONTROLLER_DPAD:
                return group == VirtualPad.UP || group == VirtualPad.START || group == VirtualPad.COIN ||
                       (group >= VirtualPad.BUTTON_1 && group <= VirtualPad.BUTTON_6);

            case CONTROLLER_LIGHTGUN:
                // Selectable (so it can be seen in the editor), but dragging it is ignored.
                return group == VirtualPad.START || group == VirtualPad.COIN || group == LIGHTGUN;

            case CONTROLLER_WHEEL:
                return group == DRIVE_STEER || group == PEDAL_BRAKE || group == PEDAL_ACCEL ||
                       group == VirtualPad.START || group == VirtualPad.COIN ||
                       (group >= VirtualPad.BUTTON_1 && group <= VirtualPad.BUTTON_6);

            case CONTROLLER_TWIN_STICK:
                return group == STICK || group == STICK_RIGHT || group == VirtualPad.START ||
                       group == VirtualPad.COIN ||
                       (group >= VirtualPad.BUTTON_1 && group <= VirtualPad.BUTTON_6);

            case CONTROLLER_DANCE_PAD:
                return (group >= DANCE_LEFT && group <= DANCE_RIGHT) || group == VirtualPad.START ||
                       group == VirtualPad.COIN ||
                       (group >= VirtualPad.BUTTON_1 && group <= VirtualPad.BUTTON_6);

            case CONTROLLER_DUALSHOCK:
                if (group == STICK || group == STICK_RIGHT || group == L3_BUTTON || group == R3_BUTTON)
                    return mPadMode != Prefs.PAD_MODE_DIGITAL;
                return group == VirtualPad.UP || group == VirtualPad.START || group == VirtualPad.COIN ||
                       (group >= VirtualPad.BUTTON_1 && group <= VirtualPad.BUTTON_6) ||
                       group == EXTRA_BUTTON_7 || group == EXTRA_BUTTON_8 || group == ANALOG_BUTTON;

            default:
                return true;
        }
    }

    public boolean isEditMode() {
        return mEditMode;
    }

    public void setEditMode(boolean enabled) {
        if (mEditMode == enabled)
            return;

        mEditMode = enabled;
        mEditPointerButtons.clear();
        mEditPointerOffsets.clear();
        if (enabled) {
            // Freeze the current layout into the editable model.
            mHasCustomLayout = true;
        } else {
            selectControl(-1);
        }
        invalidate();
    }

    public int getSelectedButton() {
        return mSelectedButton;
    }

    public float getSelectedScale() {
        return (mSelectedButton >= 0) ? mItemScale[mSelectedButton] : 1.0f;
    }

    /** Grows or shrinks the selected control. Returns the new scale. */
    public float adjustSelectedScale(float delta) {
        if (mSelectedButton < 0)
            return 1.0f;

        final int group = editGroupOf(mSelectedButton);
        final float max = getMaxScale(group);
        mItemScale[group] = Math.max(MIN_ITEM_SCALE, Math.min(max, mItemScale[group] + delta));
        layoutControls(getWidth(), getHeight());
        invalidate();
        return mItemScale[group];
    }

    /** The drum can be enlarged further on a portrait screen. */
    private float getMaxScale(int index) {
        return (index == TATACON && getHeight() >= getWidth()) ? MAX_TATACON_SCALE : MAX_ITEM_SCALE;
    }

    public void resetLayout() {
        mHasCustomLayout = false;
        mPreserveVisibilityOnApply = false;
        for (int i = 0; i < NUM_CONTROLS; i++) {
            mItemScale[i] = getDefaultItemScale();
            mItemVisible[i] = true;
            mItemAlpha[i] = 1.0f;
            mItemMargin[i] = defaultMarginFor(i);
            mControls[i].mapType = Control.MAP_DEFAULT;
            mControls[i].mapIndex = -1;
            mControls[i].mapName = null;
        }
        mSteerAxis = VirtualPad.AXIS_LEFT_X;
        mPedalAxis[0] = VirtualPad.AXIS_RIGHT_TRIGGER;
        mPedalAxis[1] = VirtualPad.AXIS_LEFT_TRIGGER;
        layoutControls(getWidth(), getHeight());
        mHasCustomLayout = true;
        invalidate();
    }

    public boolean isControlVisible(int button) {
        return mItemVisible[editGroupOf(button)];
    }

    public void setControlVisible(int button, boolean visible) {
        final int group = editGroupOf(button);
        if (mItemVisible[group] == visible)
            return;

        if (!visible)
            releaseAll();

        mItemVisible[group] = visible;
        invalidate();
    }

    public float getControlAlpha(int button) {
        return mItemAlpha[editGroupOf(button)];
    }

    public float adjustControlAlpha(int button, float delta) {
        final int group = editGroupOf(button);
        mItemAlpha[group] = Math.max(MIN_ITEM_ALPHA, Math.min(1.0f, mItemAlpha[group] + delta));
        invalidate();
        return mItemAlpha[group];
    }

    /** Extra hit area around a control, as a fraction of its size. */
    public float getControlMargin(int button) {
        return mItemMargin[editGroupOf(button)];
    }

    public float adjustControlMargin(int button, float delta) {
        final int group = editGroupOf(button);
        mItemMargin[group] = Math.max(0.0f, Math.min(MAX_ITEM_MARGIN, mItemMargin[group] + delta));
        invalidate();
        return mItemMargin[group];
    }

    /** Serializes the layout for persistence. */
    public String serializeLayout() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < NUM_CONTROLS; i++) {
            if (i > 0)
                sb.append(';');
            // D-pad arms share the group layout stored at the UP index, but keep their own mapping.
            final int source = editGroupOf(i);
            final Control control = mControls[i];
            final String mapping = (control.mapType == MAP_BUTTON) ? ("b" + control.mapIndex) :
                                   (control.mapType == MAP_AXIS)   ? ("a" + control.mapIndex) :
                                                                            "-";
            sb.append(String.format(Locale.ROOT, "%d,%.5f,%.5f,%.3f,%d,%.2f,%.2f,%s", i, mNormX[source],
                                    mNormY[source], mItemScale[source], mItemVisible[source] ? 1 : 0,
                                    mItemAlpha[source], mItemMargin[source], mapping));
        }
        return sb.toString();
    }

    /** Restores a layout produced by {@link #serializeLayout()}, or the default layout for null. */
    public void setLayout(String value) {
        if (value == null || value.isEmpty()) {
            mHasCustomLayout = false;
            mPreserveVisibilityOnApply = false;
            for (int i = 0; i < NUM_CONTROLS; i++) {
                mItemScale[i] = getDefaultItemScale();
                mItemVisible[i] = (i != LIGHTGUN && i != DRIVE_STEER && i != PEDAL_BRAKE && i != PEDAL_ACCEL &&
                               i != STICK_RIGHT && i != DANCE_LEFT && i != DANCE_DOWN && i != DANCE_UP &&
                               i != DANCE_RIGHT);
                mItemAlpha[i] = 1.0f;
                mItemMargin[i] = defaultMarginFor(i);
                mControls[i].mapType = Control.MAP_DEFAULT;
                mControls[i].mapIndex = -1;
                mControls[i].mapName = null;
            }
            mSteerAxis = VirtualPad.AXIS_LEFT_X;
            mPedalAxis[0] = VirtualPad.AXIS_RIGHT_TRIGGER;
            mPedalAxis[1] = VirtualPad.AXIS_LEFT_TRIGGER;
            layoutControls(getWidth(), getHeight());
            invalidate();
        } else {
            deserializeLayout(value);
        }
    }

    /** Restores a layout produced by {@link #serializeLayout()}. */
    public void deserializeLayout(String value) {
        if (value == null || value.isEmpty())
            return;

        // Start from the procedural layout so controls missing from an older saved layout
        // (e.g. ones added later) keep their defaults.
        mHasCustomLayout = false;
        layoutControls(getWidth(), getHeight());

        // Older layouts have no mapping field; start every control from its default.
        for (Control control : mControls) {
            control.mapType = Control.MAP_DEFAULT;
            control.mapIndex = -1;
            control.mapName = null;
        }
        mSteerAxis = VirtualPad.AXIS_LEFT_X;
        mPedalAxis[0] = VirtualPad.AXIS_RIGHT_TRIGGER;
        mPedalAxis[1] = VirtualPad.AXIS_LEFT_TRIGGER;

        boolean any = false;
        for (String entry : value.split(";")) {
            final String[] fields = entry.split(",");
            if (fields.length < 4)
                continue;

            try {
                final int index = Integer.parseInt(fields[0]);
                if (index < 0 || index >= NUM_CONTROLS)
                    continue;

                // D-pad arms share the group geometry, but each arm has its own mapping.
                if (index == editGroupOf(index)) {
                    mNormX[index] = Float.parseFloat(fields[1]);
                    mNormY[index] = Float.parseFloat(fields[2]);
                    mItemScale[index] =
                        Math.max(MIN_ITEM_SCALE, Math.min(getMaxScale(index), Float.parseFloat(fields[3])));
                    mItemVisible[index] = (fields.length < 5) || !"0".equals(fields[4]);
                    mItemAlpha[index] =
                        (fields.length < 6) ? 1.0f : Math.max(MIN_ITEM_ALPHA, Math.min(1.0f, Float.parseFloat(fields[5])));
                    mItemMargin[index] = (fields.length < 7) ? defaultMarginFor(index) :
                                                              Math.max(0.0f, Math.min(MAX_ITEM_MARGIN,
                                                                                      Float.parseFloat(fields[6])));
                    any = true;
                }

                if (fields.length >= 8) {
                    final Control control = mControls[index];
                    final String mapping = fields[7];
                    if (mapping.startsWith("b")) {
                        control.mapType = MAP_BUTTON;
                        control.mapIndex = Integer.parseInt(mapping.substring(1));
                    } else if (mapping.startsWith("a")) {
                        control.mapType = MAP_AXIS;
                        control.mapIndex = Integer.parseInt(mapping.substring(1));
                        if (index == DRIVE_STEER)
                            mSteerAxis = control.mapIndex;
                        else if (index == PEDAL_BRAKE)
                            mPedalAxis[0] = control.mapIndex;
                        else if (index == PEDAL_ACCEL)
                            mPedalAxis[1] = control.mapIndex;
                    } else {
                        control.mapType = Control.MAP_DEFAULT;
                        control.mapIndex = -1;
                        control.mapName = null;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }

        if (any) {
            mHasCustomLayout = true;
            mPreserveVisibilityOnApply = true;
            layoutControls(getWidth(), getHeight());
            invalidate();
        }
    }

    /** Applies geometry and visibility from a saved layout string without touching the mappings. */
    private boolean applyDefaultLayout(String value) {
        if (value == null || value.isEmpty())
            return false;

        boolean any = false;
        for (String entry : value.split(";")) {
            final String[] fields = entry.split(",");
            if (fields.length < 4)
                continue;

            try {
                final int index = Integer.parseInt(fields[0]);
                if (index < 0 || index >= NUM_CONTROLS || index != editGroupOf(index))
                    continue;

                mNormX[index] = Float.parseFloat(fields[1]);
                mNormY[index] = Float.parseFloat(fields[2]);
                mItemScale[index] =
                    Math.max(MIN_ITEM_SCALE, Math.min(getMaxScale(index), Float.parseFloat(fields[3])));
                mItemVisible[index] = (fields.length < 5) || !"0".equals(fields[4]);
                mItemAlpha[index] =
                    (fields.length < 6) ? 1.0f : Math.max(MIN_ITEM_ALPHA, Math.min(1.0f, Float.parseFloat(fields[5])));
                mItemMargin[index] = (fields.length < 7) ? defaultMarginFor(index) :
                                                          Math.max(0.0f, Math.min(MAX_ITEM_MARGIN,
                                                                                  Float.parseFloat(fields[6])));
                any = true;
            } catch (NumberFormatException ignored) {
            }
        }
        return any;
    }

    private void selectControl(int button) {
        if (mSelectedButton == button)
            return;

        mSelectedButton = button;
        if (mEditListener != null)
            mEditListener.onControlSelected(button);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layoutControls(width, height);
    }

    private void layoutControls(int width, int height) {
        if (width == 0 || height == 0)
            return;

        final float scale = Math.min(1.0f, width / (float) dp(900)) * mControlScale;
        final float margin = dp(20) * scale;
        final float cell = dp(58) * scale;
        final float radius = dp(30) * scale;
        final float gap = dp(18) * scale;
        final float pillWidth = dp(92) * scale;
        final float pillHeight = dp(40) * scale;
        final float pillGap = dp(16) * scale;

        if (!mHasCustomLayout) {
            boolean applied = false;
            final boolean portrait = (height >= width);
            switch (mCurrentPreset) {
                case CONTROLLER_DRUM:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.DRUM_PORTRAIT :
                                                            PresetDefaults.DRUM_LANDSCAPE);
                    break;
                case CONTROLLER_STICK:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.STICK_PORTRAIT :
                                                            PresetDefaults.STICK_LANDSCAPE);
                    break;
                case CONTROLLER_TWIN_STICK:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.TWIN_STICK_PORTRAIT :
                                                            PresetDefaults.TWIN_STICK_LANDSCAPE);
                    break;
                case CONTROLLER_DPAD:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.DPAD_PORTRAIT :
                                                            PresetDefaults.DPAD_LANDSCAPE);
                    break;
                case CONTROLLER_DANCE_PAD:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.DANCE_PAD_PORTRAIT :
                                                            PresetDefaults.DANCE_PAD_LANDSCAPE);
                    break;
                case CONTROLLER_WHEEL:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.WHEEL_PORTRAIT :
                                                            PresetDefaults.WHEEL_LANDSCAPE);
                    break;
                case CONTROLLER_LIGHTGUN:
                    applied = applyDefaultLayout(portrait ? PresetDefaults.LIGHTGUN_PORTRAIT :
                                                            PresetDefaults.LIGHTGUN_LANDSCAPE);
                    break;
                case CONTROLLER_DUALSHOCK:
                {
                    final boolean digital = (mPadMode == Prefs.PAD_MODE_DIGITAL);
                    applied = applyDefaultLayout(digital ?
                                                     (portrait ? DualShockDefaults.DIGITAL_PORTRAIT :
                                                                 DualShockDefaults.DIGITAL_LANDSCAPE) :
                                                     (portrait ? DualShockDefaults.ANALOG_PORTRAIT :
                                                                 DualShockDefaults.ANALOG_LANDSCAPE));
                }
                break;
                default:
                    break;
            }

            if (!applied) {
            // D-pad group center: the middle of the bottom-left 3x3 grid.
            mNormX[VirtualPad.UP] = (margin + cell * 1.5f) / width;
            mNormY[VirtualPad.UP] = (height - margin - cell * 1.5f) / height;
            mItemScale[VirtualPad.UP] = getDefaultItemScale();
            for (int i = VirtualPad.DOWN; i <= VirtualPad.RIGHT; i++) {
                mNormX[i] = mNormX[VirtualPad.UP];
                mNormY[i] = mNormY[VirtualPad.UP];
                mItemScale[i] = mItemScale[VirtualPad.UP];
            }

            // Action buttons in the bottom-right corner, two rows of three.
            final float right = width - margin;
            final float bottom = height - margin;
            for (int row = 0; row < 2; row++) {
                for (int col = 0; col < 3; col++) {
                    final int button = VirtualPad.BUTTON_1 + row * 3 + col;
                    mNormX[button] = (right - radius - (2 - col) * (radius * 2.0f + gap)) / width;
                    mNormY[button] = (bottom - radius - row * (radius * 2.0f + gap)) / height;
                    mItemScale[button] = getDefaultItemScale();
                }
            }

            // Start and Coin pills along the top edge.
            final float pillLeft = (width - pillWidth * 2.0f - pillGap) / 2.0f;
            mNormX[VirtualPad.START] = (pillLeft + pillWidth * 0.5f) / width;
            mNormY[VirtualPad.START] = (margin + pillHeight * 0.5f) / height;
            mNormX[VirtualPad.COIN] = (pillLeft + pillWidth * 1.5f + pillGap) / width;
            mNormY[VirtualPad.COIN] = mNormY[VirtualPad.START];
            mItemScale[VirtualPad.START] = getDefaultItemScale();
            mItemScale[VirtualPad.COIN] = getDefaultItemScale();

            // Operator switches, top-left.
            mNormX[TEST] = 0.10f;
            mNormY[TEST] = 0.035f;
            mItemScale[TEST] = getDefaultItemScale();
            mNormX[SERVICE] = 0.25f;
            mNormY[SERVICE] = 0.035f;
            mItemScale[SERVICE] = getDefaultItemScale();

            // Extra buttons and player 2 start/coin.
            mNormX[EXTRA_BUTTON_7] = 0.63f;
            mNormY[EXTRA_BUTTON_7] = 0.94f;
            mItemScale[EXTRA_BUTTON_7] = getDefaultItemScale();
            mNormX[EXTRA_BUTTON_8] = 0.63f;
            mNormY[EXTRA_BUTTON_8] = 0.86f;
            mItemScale[EXTRA_BUTTON_8] = getDefaultItemScale();
            mNormX[L3_BUTTON] = 0.10f;
            mNormY[L3_BUTTON] = 0.55f;
            mItemScale[L3_BUTTON] = getDefaultItemScale();
            mNormX[R3_BUTTON] = 0.90f;
            mNormY[R3_BUTTON] = 0.55f;
            mItemScale[R3_BUTTON] = getDefaultItemScale();
            mNormX[ANALOG_BUTTON] = 0.50f;
            mNormY[ANALOG_BUTTON] = 0.70f;
            mItemScale[ANALOG_BUTTON] = getDefaultItemScale();

            // Separate DualShock buttons for the custom layout.
            mNormX[DS_CROSS] = 0.82f;
            mNormY[DS_CROSS] = 0.58f;
            mNormX[DS_CIRCLE] = 0.90f;
            mNormY[DS_CIRCLE] = 0.50f;
            mNormX[DS_SQUARE] = 0.74f;
            mNormY[DS_SQUARE] = 0.50f;
            mNormX[DS_TRIANGLE] = 0.82f;
            mNormY[DS_TRIANGLE] = 0.42f;
            mNormX[DS_START] = 0.46f;
            mNormY[DS_START] = 0.08f;
            mNormX[DS_SELECT] = 0.54f;
            mNormY[DS_SELECT] = 0.08f;
            for (int i = DS_CROSS; i <= DS_SELECT; i++)
                mItemScale[i] = getDefaultItemScale();
            mNormX[START2] = mNormX[VirtualPad.START] - 0.12f;
            mNormY[START2] = mNormY[VirtualPad.START];
            mItemScale[START2] = getDefaultItemScale();
            mNormX[COIN2] = mNormX[VirtualPad.COIN] + 0.12f;
            mNormY[COIN2] = mNormY[VirtualPad.COIN];
            mItemScale[COIN2] = getDefaultItemScale();

            // Dance pad arrows in a row.
            for (int i = DANCE_LEFT; i <= DANCE_RIGHT; i++) {
                mNormX[i] = 0.30f + (i - DANCE_LEFT) * 0.13f;
                mNormY[i] = 0.80f;
                mItemScale[i] = getDefaultItemScale();
            }

            // Analog stick above the D-pad by default.
            mNormX[STICK] = mNormX[VirtualPad.UP];
            mNormY[STICK] = mNormY[VirtualPad.UP] - (cell * 3.0f) / height;
            mItemScale[STICK] = getDefaultItemScale();

            // Right stick mirrors it on the other side for twin-stick games.
            mNormX[STICK_RIGHT] = 1.0f - mNormX[STICK];
            mNormY[STICK_RIGHT] = mNormY[STICK];
            mItemScale[STICK_RIGHT] = getDefaultItemScale();

            // Taiko drum in the middle of the screen.
            mNormX[TATACON] = 0.5f;
            mNormY[TATACON] = 0.5f;
            mItemScale[TATACON] = getDefaultItemScale();

            // Touch light gun aiming surface: the whole screen by default.
            mNormX[LIGHTGUN] = 0.5f;
            mNormY[LIGHTGUN] = 0.5f;
            mItemScale[LIGHTGUN] = getDefaultItemScale();

            // Steering wheel: steer strip at the bottom, pedals above it.
            mNormX[DRIVE_STEER] = 0.5f;
            mNormY[DRIVE_STEER] = 0.90f;
            mItemScale[DRIVE_STEER] = getDefaultItemScale();
            mNormX[PEDAL_BRAKE] = 0.27f;
            mNormY[PEDAL_BRAKE] = 0.72f;
            mItemScale[PEDAL_BRAKE] = getDefaultItemScale();
            mNormX[PEDAL_ACCEL] = 0.73f;
            mNormY[PEDAL_ACCEL] = 0.72f;
            mItemScale[PEDAL_ACCEL] = getDefaultItemScale();
            }
        }

        // D-pad: the four arms are laid out around one shared center and scale.
        final float dpadScale = mItemScale[VirtualPad.UP];
        final float dpadCell = cell * dpadScale;
        final float dpadCx = mNormX[VirtualPad.UP] * width;
        final float dpadCy = mNormY[VirtualPad.UP] * height;
        setBounds(VirtualPad.UP, dpadCx - dpadCell * 0.5f, dpadCy - dpadCell * 1.5f, dpadCx + dpadCell * 0.5f,
                  dpadCy - dpadCell * 0.5f);
        setBounds(VirtualPad.DOWN, dpadCx - dpadCell * 0.5f, dpadCy + dpadCell * 0.5f, dpadCx + dpadCell * 0.5f,
                  dpadCy + dpadCell * 1.5f);
        setBounds(VirtualPad.LEFT, dpadCx - dpadCell * 1.5f, dpadCy - dpadCell * 0.5f, dpadCx - dpadCell * 0.5f,
                  dpadCy + dpadCell * 0.5f);
        setBounds(VirtualPad.RIGHT, dpadCx + dpadCell * 0.5f, dpadCy - dpadCell * 0.5f, dpadCx + dpadCell * 1.5f,
                  dpadCy + dpadCell * 0.5f);
        for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++) {
            final Control control = mControls[i];
            control.circle = false;
            control.cornerRadius = Math.min(control.bounds.height() / 2.0f, dp(8) * scale * dpadScale);
            control.textSize = dp(18) * scale * Math.max(dpadScale, 0.5f);
        }

        // Action buttons.
        for (int i = VirtualPad.BUTTON_1; i <= VirtualPad.BUTTON_6; i++) {
            final Control control = mControls[i];
            control.circle = true;
            final float itemScale = mItemScale[i];
            final float cx = mNormX[i] * width;
            final float cy = mNormY[i] * height;
            final float half = radius * itemScale;
            control.bounds.set(cx - half, cy - half, cx + half, cy + half);
            control.cornerRadius = 0.0f;
            control.textSize = dp(18) * scale * Math.max(itemScale, 0.5f);
        }

        // Start and Coin pills.
        for (int i = VirtualPad.START; i <= VirtualPad.COIN; i++) {
            final Control control = mControls[i];
            control.circle = false;
            final float itemScale = mItemScale[i];
            final float cx = mNormX[i] * width;
            final float cy = mNormY[i] * height;
            final float halfW = pillWidth * 0.5f * itemScale;
            final float halfH = pillHeight * 0.5f * itemScale;
            control.bounds.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
            control.cornerRadius = Math.min(control.bounds.height() / 2.0f, dp(10) * scale * itemScale);
            control.textSize = dp(14) * scale * Math.max(itemScale, 0.5f);
        }

        // Operator switches, extra buttons and P2 start/coin.
        for (int i : EXTRA_CONTROLS) {
            final Control control = mControls[i];
            final float itemScale = mItemScale[i];
            final float cx = mNormX[i] * width;
            final float cy = mNormY[i] * height;
            if (i == EXTRA_BUTTON_7 || i == EXTRA_BUTTON_8 || i == L3_BUTTON || i == R3_BUTTON ||
                i == ANALOG_BUTTON || (i >= DS_CROSS && i <= DS_TRIANGLE)) {
                control.circle = true;
                final float circleRadius = dp(30) * scale * itemScale;
                control.bounds.set(cx - circleRadius, cy - circleRadius, cx + circleRadius, cy + circleRadius);
                control.cornerRadius = 0.0f;
                control.textSize = dp(18) * scale * Math.max(itemScale, 0.5f);
            } else if (i >= DANCE_LEFT && i <= DANCE_RIGHT) {
                control.circle = false;
                final float halfW = dp(36) * scale * itemScale;
                final float halfH = dp(36) * scale * itemScale;
                control.bounds.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
                control.cornerRadius = dp(10) * scale * itemScale;
                control.textSize = dp(20) * scale * Math.max(itemScale, 0.5f);
            } else {
                control.circle = false;
                final boolean wide = (i == START2 || i == COIN2 || i == DS_START || i == DS_SELECT);
                final float halfW = (wide ? dp(46) : dp(34)) * scale * itemScale;
                final float halfH = (wide ? dp(20) : dp(18)) * scale * itemScale;
                control.bounds.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
                control.cornerRadius = halfH;
                control.textSize = dp(11) * scale * Math.max(itemScale, 0.5f);
            }
        }

        // Analog sticks.
        for (int slot = 0; slot < STICK_SLOTS; slot++) {
            final int index = StickControlFor(slot);
            final Control stick = mControls[index];
            stick.circle = true;
            final float stickScale = mItemScale[index];
            final float stickRadius = dp(52) * scale * stickScale;
            final float stickCx = mNormX[index] * width;
            final float stickCy = mNormY[index] * height;
            stick.bounds.set(stickCx - stickRadius, stickCy - stickRadius, stickCx + stickRadius,
                             stickCy + stickRadius);
            stick.textSize = 0.0f;
        }

        // Taiko drum: a wide oval matching tatacon.png. It is sized relative to the screen, so
        // only the touch-size setting scales it (not the screen-size factor of the other
        // controls); at 100% it keeps the original size.
        final Control tatacon = mControls[TATACON];
        tatacon.circle = false;
        final float tataconScale = mItemScale[TATACON];
        final float tataconHalfWidth = width * 0.45f * mControlScale * tataconScale;
        final float tataconHalfHeight = tataconHalfWidth / TATACON_ASPECT;
        final float tataconCx = mNormX[TATACON] * width;
        final float tataconCy = mNormY[TATACON] * height;
        tatacon.bounds.set(tataconCx - tataconHalfWidth, tataconCy - tataconHalfHeight,
                           tataconCx + tataconHalfWidth, tataconCy + tataconHalfHeight);
        tatacon.textSize = 0.0f;
        mTaikoDrum.setArea(new Rect(Math.round(tatacon.bounds.left), Math.round(tatacon.bounds.top),
                                    Math.round(tatacon.bounds.right), Math.round(tatacon.bounds.bottom)));

        // Touch light gun: an invisible aiming surface, full screen by default.
        final Control lightgun = mControls[LIGHTGUN];
        lightgun.circle = false;
        // The aiming surface is the whole screen; scaling it would skew the crosshair.
        final float lightgunHalfWidth = width * 0.5f;
        final float lightgunHalfHeight = height * 0.5f;
        final float lightgunCx = mNormX[LIGHTGUN] * width;
        final float lightgunCy = mNormY[LIGHTGUN] * height;
        lightgun.bounds.set(lightgunCx - lightgunHalfWidth, lightgunCy - lightgunHalfHeight,
                            lightgunCx + lightgunHalfWidth, lightgunCy + lightgunHalfHeight);
        lightgun.textSize = 0.0f;

        // Steering strip: the wheel image is drawn inside it.
        final Control steer = mControls[DRIVE_STEER];
        steer.circle = false;
        final float steerScale = mItemScale[DRIVE_STEER];
        final float steerHalfWidth = width * 0.45f * steerScale;
        final float steerHalfHeight = dp(70) * scale * steerScale;
        final float steerCx = mNormX[DRIVE_STEER] * width;
        final float steerCy = mNormY[DRIVE_STEER] * height;
        steer.bounds.set(steerCx - steerHalfWidth, steerCy - steerHalfHeight, steerCx + steerHalfWidth,
                         steerCy + steerHalfHeight);
        steer.cornerRadius = steerHalfHeight;
        steer.textSize = 0.0f;

        // Pedals: the brake is a wide pad, the throttle a tall one.
        for (int i = PEDAL_BRAKE; i <= PEDAL_ACCEL; i++) {
            final Control pedal = mControls[i];
            pedal.circle = false;
            final float pedalScale = mItemScale[i];
            final float pedalHalfWidth = ((i == PEDAL_ACCEL) ? dp(34) * scale : width * 0.17f) * pedalScale;
            final float pedalHalfHeight = ((i == PEDAL_ACCEL) ? dp(80) * scale : dp(40) * scale) * pedalScale;
            final float pedalCx = mNormX[i] * width;
            final float pedalCy = mNormY[i] * height;
            pedal.bounds.set(pedalCx - pedalHalfWidth, pedalCy - pedalHalfHeight, pedalCx + pedalHalfWidth,
                             pedalCy + pedalHalfHeight);
            pedal.cornerRadius = dp(14) * scale * pedalScale;
            pedal.textSize = dp(16) * scale * Math.max(pedalScale, 0.5f);
        }
    }

    private int withItemAlpha(int color, int index) {
        return (color & 0x00FFFFFF) |
               (Math.round(Color.alpha(color) * mControlAlpha * getDrawnAlpha(index)) << 24);
    }

    /** Opacity of a control, with hidden controls ghosted while editing. */
    private float getDrawnAlpha(int index) {
        final int group = editGroupOf(index);
        final float alpha = mItemAlpha[group];
        return (mEditMode && !mItemVisible[group]) ? Math.min(alpha, 0.3f) : alpha;
    }

    /** Hidden controls are ghosted while editing so they can be selected and shown again. */
    private boolean isDrawn(int index) {
        return mEditMode || mItemVisible[editGroupOf(index)];
    }

    /** Whether a control is drawn: visible in play, or editable while editing. */
    private boolean isShown(int index) {
        return isDrawn(index) && (!mEditMode || isEditable(index));
    }

    private void setBounds(int button, float left, float top, float right, float bottom) {
        mControls[button].bounds.set(left, top, right, bottom);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        // The drum sits behind the other controls.
        if (mTaikoDrum.isEnabled() && isShown(TATACON)) {
            mTaikoDrum.setAlpha(mControlAlpha * getDrawnAlpha(TATACON));
            mTaikoDrum.draw(canvas);
        }

        if (isShown(VirtualPad.UP))
            drawDPad(canvas);
        for (int slot = 0; slot < STICK_SLOTS; slot++) {
            if (isShown(StickControlFor(slot)))
                drawStick(canvas, slot);
        }

        for (int i = VirtualPad.BUTTON_1; i <= VirtualPad.COIN; i++) {
            if (!isShown(i))
                continue;

            final Control control = mControls[i];
            final boolean selected = mEditMode && control.button == mSelectedButton;
            if (drawSkinBitmap(canvas, control, control.pressed)) {
                if (selected)
                    drawSkinSelection(canvas, control);
                drawMarginOutline(canvas, i);
                continue;
            }
            final int fillColor = selected ? 0x66FFC94A : (control.pressed ? PRESSED_FILL_COLOR : IDLE_FILL_COLOR);
            final int strokeColor =
                selected ? 0xFFFFC94A :
                           (mEditMode ? 0xCCFFFFFF : (control.pressed ? PRESSED_STROKE_COLOR : IDLE_STROKE_COLOR));

            mFillPaint.setColor(withItemAlpha(fillColor, i));
            mStrokePaint.setColor(withItemAlpha(strokeColor, i));
            mStrokePaint.setStrokeWidth(dp(selected ? 3 : 2));

            if (control.circle) {
                final float radius = control.bounds.width() / 2.0f;
                canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, mFillPaint);
                canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, mStrokePaint);
            } else {
                canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mFillPaint);
                canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mStrokePaint);
            }

            drawControlLabel(canvas, control, control.pressed ? Color.BLACK : Color.WHITE);
            drawMarginOutline(canvas, i);
        }

        // Operator switches, extra buttons and P2 start/coin.
        for (int i : EXTRA_CONTROLS) {
            if (!isShown(i))
                continue;

            final Control control = mControls[i];
            final boolean selected = mEditMode && control.button == mSelectedButton;
            if (drawSkinBitmap(canvas, control, control.pressed)) {
                if (selected)
                    drawSkinSelection(canvas, control);
                drawMarginOutline(canvas, i);
                continue;
            }
            mFillPaint.setColor(
                withItemAlpha(selected ? 0x66FFC94A : (control.pressed ? PRESSED_FILL_COLOR : IDLE_FILL_COLOR), i));
            mStrokePaint.setColor(
                withItemAlpha(selected ? 0xFFFFC94A :
                                       (mEditMode ? 0xCCFFFFFF :
                                                    (control.pressed ? PRESSED_STROKE_COLOR : IDLE_STROKE_COLOR)),
                              i));
            mStrokePaint.setStrokeWidth(dp(selected ? 3 : 2));
            if (control.circle) {
                final float radius = control.bounds.width() / 2.0f;
                canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, mFillPaint);
                canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, mStrokePaint);
            } else {
                canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mFillPaint);
                canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mStrokePaint);
            }
            if (i == ANALOG_BUTTON)
                drawAnalogToggleIcon(canvas, control);
            else
                drawControlLabel(canvas, control, control.pressed ? Color.BLACK : Color.WHITE);
            drawMarginOutline(canvas, i);
        }

        if (isShown(DRIVE_STEER))
            drawSteering(canvas);
        if (isShown(PEDAL_BRAKE))
            drawPedal(canvas, PEDAL_BRAKE);
        if (isShown(PEDAL_ACCEL))
            drawPedal(canvas, PEDAL_ACCEL);

        // The aiming surface is invisible during play; outline it while editing.
        if (mEditMode) {
            final Control lightgun = mControls[LIGHTGUN];
            final boolean editable = isEditable(LIGHTGUN);
            final boolean selected = editable && mSelectedButton == LIGHTGUN;
            mStrokePaint.setColor(
                withItemAlpha(selected ? 0xFFFFC94A : (editable ? 0x66FFFFFF : 0x33FFFFFF), LIGHTGUN));
            mStrokePaint.setStrokeWidth(dp(selected ? 3 : 1.5f));
            canvas.drawRect(lightgun.bounds, mStrokePaint);
        }
    }

    /** Edit mode shows the reserved margin around a control as a dashed outline. */
    private void drawMarginOutline(Canvas canvas, int index) {
        if (!mEditMode || mItemMargin[index] <= 0.0f)
            return;

        final Control control = mControls[index];
        if (control.circle) {
            canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(),
                              control.bounds.width() / 2.0f * (1.0f + mItemMargin[index]), mMarginPaint);
        } else {
            final float expand = control.bounds.width() * mItemMargin[index] * 0.5f;
            canvas.drawRect(control.bounds.left - expand, control.bounds.top - expand,
                            control.bounds.right + expand, control.bounds.bottom + expand, mMarginPaint);
        }
    }

    /** Analog toggle: a mini D-pad while analog, a mini stick while digital (the mode it switches to). */
    private void drawAnalogToggleIcon(Canvas canvas, Control control) {
        final float cx = control.bounds.centerX();
        final float cy = control.bounds.centerY();
        final float radius = control.bounds.width() * 0.5f;

        mFillPaint.setColor(withItemAlpha(0x40000000, ANALOG_BUTTON));
        canvas.drawCircle(cx, cy, radius, mFillPaint);
        mStrokePaint.setColor(withItemAlpha(0xCCFFFFFF, ANALOG_BUTTON));
        mStrokePaint.setStrokeWidth(dp(2));
        canvas.drawCircle(cx, cy, radius, mStrokePaint);

        if (mPadMode == Prefs.PAD_MODE_ANALOG) {
            // Mini D-pad: a plus-shaped cross inside the ring.
            final float arm = radius * 0.62f;
            final float half = radius * 0.20f;
            mPath.reset();
            mPath.addRect(cx - half, cy - arm, cx + half, cy + arm, Path.Direction.CW);
            mPath.addRect(cx - arm, cy - half, cx + arm, cy + half, Path.Direction.CW);
            mFillPaint.setColor(withItemAlpha(0xCCFFFFFF, ANALOG_BUTTON));
            canvas.drawPath(mPath, mFillPaint);
        } else {
            // Mini stick: a small knob inside the outer ring.
            mFillPaint.setColor(withItemAlpha(0xCCFFFFFF, ANALOG_BUTTON));
            canvas.drawCircle(cx, cy, radius * 0.42f, mFillPaint);
        }
    }

    /** The D-pad is drawn as one cross; its four arms remain separate press targets. */
    private void drawDPad(Canvas canvas) {
        final Control up = mControls[VirtualPad.UP];
        final float cx = up.bounds.centerX();
        final float cy = mControls[VirtualPad.LEFT].bounds.centerY();
        final float cell = up.bounds.width();

        buildDPadPath(mPath, cx, cy, cell);

        final boolean selected = mEditMode && editGroupOf(mSelectedButton) == VirtualPad.UP;
        final Bitmap dpadBitmap = skinBitmapForDPad();
        if (dpadBitmap != null) {
            mSkinPaint.setAlpha(Math.round(255.0f * mControlAlpha * getDrawnAlpha(VirtualPad.UP)));
            mSkinRect.set(mControls[VirtualPad.LEFT].bounds.left, up.bounds.top,
                          mControls[VirtualPad.RIGHT].bounds.right, mControls[VirtualPad.DOWN].bounds.bottom);
            canvas.drawBitmap(dpadBitmap, null, mSkinRect, mSkinPaint);
            if (selected) {
                mStrokePaint.setColor(withItemAlpha(0xFFFFC94A, VirtualPad.UP));
                mStrokePaint.setStrokeWidth(dp(3));
                canvas.drawPath(mPath, mStrokePaint);
            }
            return;
        }
        mFillPaint.setColor(withItemAlpha(IDLE_FILL_COLOR, VirtualPad.UP));
        canvas.drawPath(mPath, mFillPaint);

        mFillPaint.setColor(withItemAlpha(PRESSED_FILL_COLOR, VirtualPad.UP));
        for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++) {
            if (mControls[i].pressed)
                canvas.drawRect(mControls[i].bounds, mFillPaint);
        }

        mStrokePaint.setColor(withItemAlpha(
            selected ? 0xFFFFC94A : (mEditMode ? 0xCCFFFFFF : IDLE_STROKE_COLOR), VirtualPad.UP));
        mStrokePaint.setStrokeWidth(dp(selected ? 3 : 2));
        canvas.drawPath(mPath, mStrokePaint);

        for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++)
            drawControlLabel(canvas, mControls[i], Color.WHITE);
    }

    // --- Steering wheel and pedals ---

    private void drawSteering(Canvas canvas) {
        final Control control = mControls[DRIVE_STEER];
        final float cx = control.bounds.centerX();
        final float cy = control.bounds.centerY();

        Bitmap wheelImage = skinBitmapAny(new String[]{"steering", "steering_wheel", "wheel"}, false);
        if (wheelImage == null) {
            if (!mSteeringImageLoaded) {
                mSteeringImageLoaded = true;
                mSteeringImage = BitmapFactory.decodeResource(getResources(), R.drawable.steering);
            }
            wheelImage = mSteeringImage;
        }
        if (wheelImage == null)
            return;

        // Rotate the wheel image with the steering value.
        final float diameter = Math.min(control.bounds.height(), control.bounds.width());
        final float scale = diameter / wheelImage.getWidth();
        mSteeringMatrix.reset();
        mSteeringMatrix.postTranslate(-wheelImage.getWidth() * 0.5f, -wheelImage.getHeight() * 0.5f);
        mSteeringMatrix.postRotate(mSteerValue * STEER_MAX_ROTATION_DEGREES);
        mSteeringMatrix.postScale(scale, scale);
        mSteeringMatrix.postTranslate(cx, cy);
        mSteeringPaint.setAlpha(Math.round(255.0f * mControlAlpha * getDrawnAlpha(DRIVE_STEER)));
        canvas.drawBitmap(wheelImage, mSteeringMatrix, mSteeringPaint);
    }

    private void drawPedal(Canvas canvas, int index) {
        final Control control = mControls[index];
        final float level = mPedalValue[index - PEDAL_BRAKE];

        final String[] pedalNames = (index == PEDAL_BRAKE) ? new String[]{"brake", "pedal_brake"} :
                                                           new String[]{"gas", "pedal_accel", "throttle"};
        final Bitmap pedalBitmap = skinBitmapAny(pedalNames, level > 0.1f);
        if (pedalBitmap != null) {
            boolean hasPressedVariant = false;
            if (level > 0.1f) {
                for (String name : pedalNames)
                    hasPressedVariant |= mSkinImages.containsKey(name + "_pressed");
            }
            mSkinPaint.setAlpha(Math.round(255.0f * mControlAlpha * getDrawnAlpha(index)));
            canvas.drawBitmap(pedalBitmap, null, control.bounds, mSkinPaint);
            // Without a pressed image, keep the fill showing how far the pedal is pressed.
            if (level > 0.0f && !hasPressedVariant) {
                mPath.reset();
                mPath.addRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(mPath);
                mFillPaint.setColor(withItemAlpha(0x59FFD24A, index));
                final float top = control.bounds.bottom - control.bounds.height() * level;
                canvas.drawRect(control.bounds.left, top, control.bounds.right, control.bounds.bottom, mFillPaint);
                canvas.restore();
            }
            if (mEditMode && mSelectedButton == index)
                drawSkinSelection(canvas, control);
            drawMarginOutline(canvas, index);
            return;
        }

        mFillPaint.setColor(withItemAlpha(0x40000000, index));
        canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mFillPaint);

        if (level > 0.0f) {
            mPath.reset();
            mPath.addRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(mPath);
            mFillPaint.setColor(withItemAlpha(0x99FFD24A, index));
            final float top = control.bounds.bottom - control.bounds.height() * level;
            canvas.drawRect(control.bounds.left, top, control.bounds.right, control.bounds.bottom, mFillPaint);
            canvas.restore();
        }

        mStrokePaint.setColor(withItemAlpha(IDLE_STROKE_COLOR, index));
        mStrokePaint.setStrokeWidth(dp(2));
        canvas.drawRoundRect(control.bounds, control.cornerRadius, control.cornerRadius, mStrokePaint);
        drawControlLabel(canvas, control, Color.WHITE);
    }

    /** The steering is grabbed on the drawn wheel, not across its whole wide strip. */
    private boolean isInsideSteering(float x, float y) {
        final Control control = mControls[DRIVE_STEER];
        final float radius = Math.min(control.bounds.height(), control.bounds.width()) * 0.5f;
        if (radius <= 0.0f)
            return false;

        final float dx = x - control.bounds.centerX();
        final float dy = y - control.bounds.centerY();
        return (dx * dx + dy * dy) <= (radius * radius);
    }

    private void updateSteering(float x) {        final Control control = mControls[DRIVE_STEER];
        // The range follows the drawn wheel: its centre to its edge is full lock,
        // regardless of how wide the touch strip is.
        final float diameter = Math.min(control.bounds.height(), control.bounds.width());
        final float half = Math.max(1.0f, diameter * 0.5f);

        mSteerValue = clamp((x - control.bounds.centerX()) / half, -1.0f, 1.0f);
        pushSteerAxis();
        invalidate();
    }

    private void pushSteerAxis() {
        final float value = (mSteerAxis >= VirtualPad.AXIS_LEFT_TRIGGER) ? (mSteerValue + 1.0f) * 0.5f : mSteerValue;
        mInputSink.setAxis(mSteerAxis, value);
    }

    private void releaseSteering(int pointerId) {
        if (mSteerPointerId != pointerId)
            return;

        mSteerPointerId = -1;
        mSteerValue = 0.0f;
        pushSteerAxis();
        invalidate();
    }

    private void pressPedal(int slot, int pointerId, float y) {
        mPedalPointer[slot] = pointerId;
        updatePedal(slot, y);
    }

    /** Pedals are absolute: the bottom of the box is 0%, the top is 100%. */
    private void updatePedal(int slot, float y) {
        final Control control = mControls[PEDAL_BRAKE + slot];
        final float height = control.bounds.height();
        if (height <= 0.0f)
            return;

        mPedalValue[slot] = clamp((control.bounds.bottom - y) / height, 0.0f, 1.0f);
        pushPedalAxes();
        invalidate();
    }

    private void pushPedalAxes() {
        for (int slot = 0; slot < 2; slot++) {
            final Control control = mControls[PEDAL_BRAKE + slot];
            if (control.mapType == MAP_BUTTON) {
                // A digital target is pressed while the pedal is meaningfully depressed.
                mInputSink.setButton(control.mapIndex, mPedalValue[slot] > 0.1f);
                continue;
            }

            final int axis = mPedalAxis[slot];
            float value = mPedalValue[slot];
            // Stick axes are centered; trigger axes are unipolar.
            if (axis <= VirtualPad.AXIS_RIGHT_Y)
                value = value * 2.0f - 1.0f;
            mInputSink.setAxis(axis, value);
        }
    }

    private void releasePedals(int pointerId) {
        boolean changed = false;
        for (int i = 0; i < 2; i++) {
            if (mPedalPointer[i] != pointerId)
                continue;
            mPedalPointer[i] = -1;
            mPedalValue[i] = 0.0f;
            changed = true;
        }

        if (!changed)
            return;

        pushPedalAxes();
        invalidate();
    }

    private void drawControlLabel(Canvas canvas, Control control, int color) {
        mTextPaint.setColor(withItemAlpha(color, control.button));
        mTextPaint.setTextSize(control.textSize);
        final Paint.FontMetrics metrics = mTextPaint.getFontMetrics();
        canvas.drawText(control.label, control.bounds.centerX(),
                        control.bounds.centerY() - (metrics.ascent + metrics.descent) / 2.0f, mTextPaint);
    }

    private void drawStick(Canvas canvas, int slot) {
        final int index = StickControlFor(slot);
        final Control stick = mControls[index];
        final float cx = stick.bounds.centerX();
        final float cy = stick.bounds.centerY();
        final float radius = stick.bounds.width() / 2.0f;
        final float knobRadius = radius * 0.63f;
        final boolean selected = mEditMode && mSelectedButton == index;

        mSkinPaint.setAlpha(Math.round(255.0f * mControlAlpha * getDrawnAlpha(index)));
        // The fixed outer ring (track) and the movable knob are skinned separately:
        // track.png replaces the ring, knob.png / stick.png replace the moving knob.
        final Bitmap stickBase = skinBitmapAny(new String[]{"track", "stick_track", "stick_base"}, false);
        if (stickBase != null) {
            canvas.drawBitmap(stickBase, null, stick.bounds, mSkinPaint);
            if (selected) {
                mStrokePaint.setColor(withItemAlpha(0xFFFFC94A, index));
                mStrokePaint.setStrokeWidth(dp(3));
                canvas.drawCircle(cx, cy, radius, mStrokePaint);
            }
        } else {
            mFillPaint.setColor(withItemAlpha(0x40000000, index));
            canvas.drawCircle(cx, cy, radius, mFillPaint);
            mStrokePaint.setColor(withItemAlpha(selected ? 0xFFFFC94A : IDLE_STROKE_COLOR, index));
            mStrokePaint.setStrokeWidth(dp(selected ? 3 : 2));
            canvas.drawCircle(cx, cy, radius, mStrokePaint);
        }

        final float knobX = cx + mStickKnobX[slot] * (radius - knobRadius);
        final float knobY = cy + mStickKnobY[slot] * (radius - knobRadius);
        final boolean knobPressed = mStickPointerId[slot] >= 0;
        final Bitmap stickKnob = skinBitmapAny(new String[]{"knob", "stick_knob", "stick"}, knobPressed);
        if (stickKnob != null) {
            mSkinRect.set(knobX - knobRadius, knobY - knobRadius, knobX + knobRadius, knobY + knobRadius);
            canvas.drawBitmap(stickKnob, null, mSkinRect, mSkinPaint);
        } else {
            mFillPaint.setColor(withItemAlpha(knobPressed ? 0xCCFFD24A : 0x99FFFFFF, index));
            canvas.drawCircle(knobX, knobY, knobRadius, mFillPaint);
            mStrokePaint.setColor(withItemAlpha(0xFFFFFFFF, index));
            canvas.drawCircle(knobX, knobY, knobRadius, mStrokePaint);
        }
    }

    private static void buildDPadPath(Path path, float cx, float cy, float cell) {
        final float h = cell * 0.5f;
        final float t = cell * 1.5f;
        path.reset();
        path.moveTo(cx - h, cy - t);
        path.lineTo(cx + h, cy - t);
        path.lineTo(cx + h, cy - h);
        path.lineTo(cx + t, cy - h);
        path.lineTo(cx + t, cy + h);
        path.lineTo(cx + h, cy + h);
        path.lineTo(cx + h, cy + t);
        path.lineTo(cx - h, cy + t);
        path.lineTo(cx - h, cy + h);
        path.lineTo(cx - t, cy + h);
        path.lineTo(cx - t, cy - h);
        path.lineTo(cx - h, cy - h);
        path.close();
    }

    // This is a game control surface, not a clickable widget; the controls are
    // exposed to assistive technology through the virtual-pad actions instead.
    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mEditMode)
            return handleEditTouch(event);

        // The Taiko drum tracks its own pointers (with its own retrigger logic). It must be
        // invisible to touches as well when hidden, not just skipped while drawing.
        if (mItemVisible[TATACON])
            mTaikoDrum.handleMotion(event, this::isOverControl);

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            {
                final int index = event.getActionIndex();
                if (mTaikoDrum.ownsPointer(event.getPointerId(index)))
                    return true;
                final boolean handled =
                    handlePointer(event.getPointerId(index), event.getX(index), event.getY(index));
                return handled || event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN ||
                       !mPointerButtonMasks.isEmpty() || !mPointerDPadMasks.isEmpty();
            }

            case MotionEvent.ACTION_MOVE:
            {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    if (mTaikoDrum.ownsPointer(event.getPointerId(i)))
                        continue;
                    handlePointer(event.getPointerId(i), event.getX(i), event.getY(i));
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            {
                final int pointerId = event.getPointerId(event.getActionIndex());
                if (mAnalogPointerId == pointerId) {
                    mAnalogPointerId = -1;
                    return true;
                }
                setPointerButtonMask(pointerId, 0);
                releaseDPad(pointerId);
                for (int slot = 0; slot < STICK_SLOTS; slot++)
                    releaseStick(slot, pointerId);
                releaseLightgun(pointerId);
                releaseSteering(pointerId);
                releasePedals(pointerId);
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                return true;

            default:
                return true;
        }
    }

    /** Routes one pointer to a button (or button chord), the analog stick or the D-pad. */
    private boolean handlePointer(int pointerId, float x, float y) {
        if (mAnalogPointerId == pointerId)
            return true;

        // A pointer that is steering a stick keeps doing so until it is released.
        for (int slot = 0; slot < STICK_SLOTS; slot++) {
            if (mStickPointerId[slot] == pointerId) {
                updateStick(slot, x, y);
                return true;
            }
        }

        // A pointer that is aiming the light gun keeps doing so until it is released.
        if (mLightgunPointerId == pointerId) {
            updateLightgun(x, y);
            return true;
        }
        if (mLightgunFirePointerId == pointerId)
            return true;

        // A pointer that is steering or pressing a pedal keeps doing so until released.
        if (mSteerPointerId == pointerId) {
            updateSteering(x);
            return true;
        }
        for (int i = 0; i < 2; i++) {
            if (mPedalPointer[i] == pointerId) {
                updatePedal(i, y);
                return true;
            }
        }

        // A point inside a button's own shape is exclusive: only that button fires.
        final int core = hitTestButtons(x, y);
        if (core >= 0) {
            releaseDPad(pointerId);
            if (core == ANALOG_BUTTON) {
                // Toggle once per touch, on the initial press. The layout changes while
                // the finger is still down, so keep this pointer bound to the toggle.
                setPointerButtonMask(pointerId, 0);
                mAnalogPointerId = pointerId;
                mPreserveAnalogPointer = true;
                if (mAnalogToggleListener != null)
                    mAnalogToggleListener.run();
                mPreserveAnalogPointer = false;
                return true;
            }

            setPointerButtonMask(pointerId, 1L << core);
            return true;
        }

        // Driving controls take priority over other controls' reserved margins.
        // Pedals are checked first: they are small and may sit over the steering strip.
        for (int i = PEDAL_BRAKE; i <= PEDAL_ACCEL; i++) {
            if (!mItemVisible[i] || !mControls[i].bounds.contains(x, y))
                continue;
            setPointerButtonMask(pointerId, 0);
            pressPedal(i - PEDAL_BRAKE, pointerId, y);
            return true;
        }
        if (mItemVisible[DRIVE_STEER] && isInsideSteering(x, y)) {
            setPointerButtonMask(pointerId, 0);
            mSteerPointerId = pointerId;
            updateSteering(x);
            return true;
        }

        // Points in the reserved margin around buttons fire every covered button, which
        // makes overlapping margins a combined-press zone (e.g. two Tekken buttons).
        final long margin = computeButtonMarginMask(x, y);
        if (margin != 0) {
            releaseDPad(pointerId);
            setPointerButtonMask(pointerId, margin);
            return true;
        }

        setPointerButtonMask(pointerId, 0);

        for (int slot = 0; slot < STICK_SLOTS; slot++) {
            if (!isInsideStick(slot, x, y))
                continue;
            releaseDPad(pointerId);
            mStickPointerId[slot] = pointerId;
            updateStick(slot, x, y);
            return true;
        }

        if (isInsideDPad(x, y)) {
            final int mask = computeDPadMask(x, y);
            setDPadMask(pointerId, mask);
            return true;
        }

        // Aiming surface, checked last so real controls stay reachable on top of it.
        if (mItemVisible[LIGHTGUN] && isInsideLightgun(x, y)) {
            setPointerButtonMask(pointerId, 0);

            if (mLightgunPointerId < 0) {
                mLightgunPointerId = pointerId;
                updateLightgun(x, y);
                if (Prefs.getLightgunLongPressMode(getContext()) != Prefs.LIGHTGUN_LONG_PRESS_OFF) {
                    // Tap shoots; a long press engages button two.
                    setLightgunTrigger(true);
                    mLightgunHandler.removeCallbacks(mLightgunLongPress);
                    mLightgunHandler.postDelayed(mLightgunLongPress, LIGHTGUN_LONG_PRESS_MS);
                }
                // Without a long-press mode the aiming finger does not shoot:
                // a second finger on the screen fires instead.
                return true;
            }

            if (Prefs.getLightgunLongPressMode(getContext()) == Prefs.LIGHTGUN_LONG_PRESS_OFF &&
                mLightgunFirePointerId < 0) {
                mLightgunFirePointerId = pointerId;
                setLightgunTrigger(true);
                return true;
            }
        }

        releaseDPad(pointerId);
        return false;
    }

    private boolean handleEditTouch(MotionEvent event) {
        if (mMappingMode) {
            // Map on release so the dialog does not receive the same gesture's ACTION_UP.
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                final int hit = hitTest(event.getX(), event.getY());
                if (hit >= 0 && isMappable(hit)) {
                    mMappingMode = false;
                    if (mEditListener != null)
                        mEditListener.onControlSelectedForMapping(hit);
                }
            }
            return true;
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            {
                final int index = event.getActionIndex();
                final int hit = hitTest(event.getX(index), event.getY(index));
                if (hit < 0)
                    return event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN ||
                           !mEditPointerButtons.isEmpty();

                // The D-pad arms are edited as one group.
                final int group = editGroupOf(hit);
                selectControl(group);
                final float centerX = (group == VirtualPad.UP) ? mNormX[VirtualPad.UP] * getWidth() :
                                                                mControls[hit].bounds.centerX();
                final float centerY = (group == VirtualPad.UP) ? mNormY[VirtualPad.UP] * getHeight() :
                                                                mControls[hit].bounds.centerY();
                mEditPointerButtons.put(event.getPointerId(index), group);
                mEditPointerOffsets.put(event.getPointerId(index),
                                        new float[]{event.getX(index) - centerX, event.getY(index) - centerY});
                return true;
            }

            case MotionEvent.ACTION_MOVE:
            {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    final int pointerId = event.getPointerId(i);
                    final Integer button = mEditPointerButtons.get(pointerId);
                    if (button == null)
                        continue;

                    // The light gun aiming surface must stay full-screen, or the crosshair
                    // no longer matches where the user aims.
                    if (button == LIGHTGUN)
                        continue;

                    final float[] offset = mEditPointerOffsets.get(pointerId);
                    mNormX[button] = clamp((event.getX(i) - offset[0]) / getWidth(), 0.02f, 0.98f);
                    mNormY[button] = clamp((event.getY(i) - offset[1]) / getHeight(), 0.02f, 0.98f);
                }
                layoutControls(getWidth(), getHeight());
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            {
                final int pointerId = event.getPointerId(event.getActionIndex());
                mEditPointerButtons.remove(pointerId);
                mEditPointerOffsets.remove(pointerId);
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                mEditPointerButtons.clear();
                mEditPointerOffsets.clear();
                return true;

            default:
                return true;
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Controls drawn after the main button row (operator switches, extra buttons, P2 start/coin). */
    private static final int[] EXTRA_CONTROLS = {TEST,          SERVICE,   EXTRA_BUTTON_7, EXTRA_BUTTON_8,
                                                 START2,        COIN2,     DANCE_LEFT,    DANCE_DOWN,
                                                 DANCE_UP,      DANCE_RIGHT, L3_BUTTON,  R3_BUTTON,
                                                 ANALOG_BUTTON, DS_CROSS,    DS_CIRCLE,  DS_SQUARE,
                                                 DS_TRIANGLE,   DS_START,    DS_SELECT};

    /** Controls that hold a plain virtual-pad button, including the operator switches. */
    private static final int[] BUTTON_CONTROLS = {
        VirtualPad.BUTTON_1, VirtualPad.BUTTON_2, VirtualPad.BUTTON_3, VirtualPad.BUTTON_4,
        VirtualPad.BUTTON_5, VirtualPad.BUTTON_6, VirtualPad.START,   VirtualPad.COIN,
        TEST,                SERVICE,             EXTRA_BUTTON_7,      EXTRA_BUTTON_8,
        START2,              COIN2,               DANCE_LEFT,          DANCE_DOWN,
        DANCE_UP,            DANCE_RIGHT,         L3_BUTTON,           R3_BUTTON,
        ANALOG_BUTTON,       DS_CROSS,            DS_CIRCLE,           DS_SQUARE,
        DS_TRIANGLE,         DS_START,            DS_SELECT,
    };

    /** Presses/releases the buttons needed for a pointer's desired mask. */
    private void setPointerButtonMask(int pointerId, long mask) {
        final Long previous = mask != 0 ? mPointerButtonMasks.put(pointerId, mask) :
                                         mPointerButtonMasks.remove(pointerId);
        final long oldMask = (previous != null) ? previous : 0;
        final long changed = oldMask ^ mask;
        if (changed == 0)
            return;

        for (int i : BUTTON_CONTROLS) {
            final long bit = 1L << i;
            if ((changed & bit) == 0)
                continue;
            if ((mask & bit) != 0) {
                pressControl(i);
                Haptics.button(getContext());
            } else {
                releaseControl(i);
            }
        }
    }

    private void pressControl(int index) {
        final Control control = mControls[index];
        if (control.pointers++ == 0)
            setPressed(control, true);
    }

    private void releaseControl(int index) {
        final Control control = mControls[index];
        if (control.pointers > 0 && --control.pointers == 0)
            setPressed(control, false);
    }

    private void releaseControlFully(int index) {
        final Control control = mControls[index];
        control.pointers = 0;
        if (!control.pressed)
            return;
        control.pressed = false;
        sendControlState(control, false);
    }

    /**
     * Updates the D-pad directions held by a pointer. The D-pad is directional rather than
     * four separate hit boxes, so diagonals (e.g. up-left) press two directions at once.
     */
    private void setDPadMask(int pointerId, int mask) {
        final Integer previous = mPointerDPadMasks.put(pointerId, mask);
        final int oldMask = (previous != null) ? previous : 0;
        final int changed = oldMask ^ mask;
        if (changed != 0 && mask != 0)
            Haptics.dPad(getContext());
        for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++) {
            final int bit = 1 << i;
            if ((changed & bit) == 0)
                continue;
            if ((mask & bit) != 0)
                pressControl(i);
            else
                releaseControl(i);
        }
        if (mask == 0)
            mPointerDPadMasks.remove(pointerId);
    }

    private void releaseDPad(int pointerId) {
        if (mPointerDPadMasks.containsKey(pointerId))
            setDPadMask(pointerId, 0);
    }

    private boolean isInsideStick(int slot, float x, float y) {
        final int index = StickControlFor(slot);
        if (!mItemVisible[index])
            return false;

        final Control stick = mControls[index];
        final float radius = stick.bounds.width() / 2.0f;
        final float dx = x - stick.bounds.centerX();
        final float dy = y - stick.bounds.centerY();
        return (dx * dx + dy * dy) <= (radius * radius);
    }

    private void updateStick(int slot, float x, float y) {
        final Control stick = mControls[StickControlFor(slot)];
        final float radius = stick.bounds.width() / 2.0f;
        if (radius <= 0.0f)
            return;

        float dx = (x - stick.bounds.centerX()) / radius;
        float dy = (y - stick.bounds.centerY()) / radius;
        float length = (float) Math.sqrt(dx * dx + dy * dy);
        if (length > 1.0f) {
            dx /= length;
            dy /= length;
            length = 1.0f;
        }

        mStickKnobX[slot] = dx;
        mStickKnobY[slot] = dy;

        // Tick once when the stick reaches its outer edge, and re-arm after leaving it.
        if (length >= 0.99f) {
            if (!mStickAtEdge[slot]) {
                mStickAtEdge[slot] = true;
                Haptics.stickEdge(getContext());
            }
        } else if (length < 0.9f) {
            mStickAtEdge[slot] = false;
        }

        // Rescale outside the deadzone so the full range is usable.
        final float magnitude =
            (length <= STICK_DEADZONE) ? 0.0f : (length - STICK_DEADZONE) / (1.0f - STICK_DEADZONE);
        final float unit = (length > 0.0f) ? (1.0f / length) : 0.0f;
        mInputSink.setAxis(StickAxisXFor(slot), dx * unit * magnitude);
        // Positive Y is down, matching Android's MotionEvent and the physical gamepad path.
        mInputSink.setAxis(StickAxisYFor(slot), dy * unit * magnitude);

        // Optionally feed the digital D-pad for games that only read it. This bypasses the
        // on-screen controls on purpose, so the D-pad does not light up.
        if (slot == 0) {
            int digital = 0;
            if (mStickAsDPad && length > 0.35f) {
                if (dy < -0.33f)
                    digital |= 1 << VirtualPad.UP;
                if (dy > 0.33f)
                    digital |= 1 << VirtualPad.DOWN;
                if (dx < -0.33f)
                    digital |= 1 << VirtualPad.LEFT;
                if (dx > 0.33f)
                    digital |= 1 << VirtualPad.RIGHT;
            }
            updateStickDigitalButtons(digital);
        }

        invalidate();
    }

    private void updateStickDigitalButtons(int mask) {
        final int changed = mStickDigitalMask ^ mask;
        if (changed == 0)
            return;

        for (int i = VirtualPad.UP; i <= VirtualPad.RIGHT; i++) {
            final int bit = 1 << i;
            if ((changed & bit) != 0)
                mInputSink.setButton(i, (mask & bit) != 0);
        }
        mStickDigitalMask = mask;
    }

    private void releaseStick(int slot, int pointerId) {
        if (mStickPointerId[slot] != pointerId)
            return;

        mStickPointerId[slot] = -1;
        mStickKnobX[slot] = 0.0f;
        mStickKnobY[slot] = 0.0f;
        mStickAtEdge[slot] = false;
        if (slot == 0)
            updateStickDigitalButtons(0);
        mInputSink.setAxis(StickAxisXFor(slot), 0.0f);
        mInputSink.setAxis(StickAxisYFor(slot), 0.0f);
        invalidate();
    }

    // --- Touch light gun ---
    // Behavior adapted from MAME4droid's TouchLightgun
    // (Copyright (C) David Valdeita (Seleuco), GPL-2.0-or-later).

    private boolean isInsideLightgun(float x, float y) {
        return mControls[LIGHTGUN].bounds.contains(x, y);
    }

    private void updateLightgun(float x, float y) {
        final Control control = mControls[LIGHTGUN];
        if (control.bounds.width() <= 0.0f || control.bounds.height() <= 0.0f)
            return;

        final float nx = clamp((x - control.bounds.left) / control.bounds.width(), 0.0f, 1.0f);
        float ny = clamp((y - control.bounds.top) / control.bounds.height(), 0.0f, 1.0f);
        // Aiming at the bottom edge reloads the gun in games with off-screen reload.
        if (Prefs.getLightgunBottomReload(getContext()) && ny >= 0.85f)
            ny = 1.1f;

        mInputSink.setPointerPosition(nx, ny);
    }

    private void setLightgunTrigger(boolean pressed) {
        if (mLightgunTriggerHeld == pressed)
            return;
        mLightgunTriggerHeld = pressed;
        if (pressed)
            pressControl(VirtualPad.BUTTON_1);
        else
            releaseControl(VirtualPad.BUTTON_1);
    }

    private void setLightgunSecond(boolean pressed) {
        if (mLightgunSecondHeld == pressed)
            return;
        mLightgunSecondHeld = pressed;
        if (pressed)
            pressControl(VirtualPad.BUTTON_2);
        else
            releaseControl(VirtualPad.BUTTON_2);
    }

    private void onLightgunLongPress() {
        if (mLightgunPointerId < 0)
            return;

        if (Prefs.getLightgunLongPressMode(getContext()) == Prefs.LIGHTGUN_LONG_PRESS_HOLD) {
            // While held: button two is held in addition to the trigger, until the finger is released.
            if (!mLightgunSecondHeld)
                setLightgunSecond(true);
            return;
        }

        // Latched: button two stays held after release, another long press closes it.
        if (mLightgunSecondHeld) {
            setLightgunSecond(false);
            mLightgunSecondLatched = false;
        } else {
            setLightgunTrigger(false);
            setLightgunSecond(true);
            mLightgunSecondLatched = true;
        }
    }

    private void releaseLightgun(int pointerId) {
        if (mLightgunFirePointerId == pointerId) {
            mLightgunFirePointerId = -1;
            setLightgunTrigger(false);
            return;
        }

        if (mLightgunPointerId != pointerId)
            return;

        mLightgunHandler.removeCallbacks(mLightgunLongPress);
        mLightgunPointerId = -1;
        setLightgunTrigger(false);
        // A latched second button (scope) stays held until it is toggled off.
        if (!mLightgunSecondLatched)
            setLightgunSecond(false);
    }

    private int computeDPadMask(float x, float y) {
        final float cx = mControls[VirtualPad.UP].bounds.centerX();
        final float cy = mControls[VirtualPad.LEFT].bounds.centerY();
        final float threshold = mControls[VirtualPad.UP].bounds.width() * 0.35f;
        final float dx = x - cx;
        final float dy = y - cy;

        int mask = 0;
        if (dy < -threshold)
            mask |= 1 << VirtualPad.UP;
        if (dy > threshold)
            mask |= 1 << VirtualPad.DOWN;
        if (dx < -threshold)
            mask |= 1 << VirtualPad.LEFT;
        if (dx > threshold)
            mask |= 1 << VirtualPad.RIGHT;
        return mask;
    }

    private boolean isInsideDPad(float x, float y) {
        if (!mItemVisible[VirtualPad.UP])
            return false;

        final float cx = mControls[VirtualPad.UP].bounds.centerX();
        final float cy = mControls[VirtualPad.LEFT].bounds.centerY();
        final float half = mControls[VirtualPad.UP].bounds.width() * 1.5f;
        return x >= (cx - half) && x <= (cx + half) && y >= (cy - half) && y <= (cy + half);
    }

    /** True when a touch at this point belongs to a control other than the drum. */
    private boolean isOverControl(float x, float y) {
        return hitTestButtons(x, y) >= 0 || isInsideStick(0, x, y) || isInsideStick(1, x, y) ||
               isInsideDPad(x, y);
    }

    private void sendControlState(Control control, boolean pressed) {
        // The analog toggle is handled by handlePointer(), once per touch.
        if (control == mControls[ANALOG_BUTTON])
            return;

        if (control.mapType == MAP_AXIS)
            mInputSink.setAxis(control.mapIndex, pressed ? 1.0f : 0.0f);
        else
            mInputSink.setButton(
                control.mapType == MAP_BUTTON ? control.mapIndex : nativeButtonFor(control.button), pressed);
    }

    private void setPressed(Control control, boolean pressed) {
        control.pressed = pressed;
        sendControlState(control, pressed);
        invalidate();
    }

    /** The virtual-pad button index for a control; the operator switches sit at the end. */
    private static int nativeButtonFor(int controlIndex) {
        switch (controlIndex) {
            case TEST:
                return VirtualPad.TEST;
            case SERVICE:
                return VirtualPad.SERVICE;
            case EXTRA_BUTTON_7:
                return VirtualPad.BUTTON_7;
            case EXTRA_BUTTON_8:
                return VirtualPad.BUTTON_8;
            case L3_BUTTON:
                return VirtualPad.L3;
            case R3_BUTTON:
                return VirtualPad.R3;
            case DS_CROSS:
                return VirtualPad.DS_CROSS;
            case DS_CIRCLE:
                return VirtualPad.DS_CIRCLE;
            case DS_SQUARE:
                return VirtualPad.DS_SQUARE;
            case DS_TRIANGLE:
                return VirtualPad.DS_TRIANGLE;
            case DS_START:
                return VirtualPad.DS_START;
            case DS_SELECT:
                return VirtualPad.DS_SELECT;
            case START2:
                return VirtualPad.START2;
            case COIN2:
                return VirtualPad.COIN2;
            case DANCE_LEFT:
                return VirtualPad.LEFT;
            case DANCE_DOWN:
                return VirtualPad.DOWN;
            case DANCE_UP:
                return VirtualPad.UP;
            case DANCE_RIGHT:
                return VirtualPad.RIGHT;
            default:
                return controlIndex;
        }
    }

    /** Mask of all buttons whose reserved margin covers the point, for combined presses. */
    private long computeButtonMarginMask(float x, float y) {
        long mask = 0;
        for (int i = VirtualPad.BUTTON_1; i <= VirtualPad.COIN; i++) {
            if (!mItemVisible[i] || mItemMargin[i] <= 0.0f)
                continue;
            if (isInsideMargin(i, x, y))
                mask |= 1L << i;
        }
        // Extra buttons (L2/R2/L3/R3 and the operator switches) have margins too.
        for (int i : EXTRA_CONTROLS) {
            if (!mItemVisible[i] || mItemMargin[i] <= 0.0f)
                continue;
            if (isInsideMargin(i, x, y))
                mask |= 1L << i;
        }
        return mask;
    }

    private boolean isInsideMargin(int index, float x, float y) {
        final Control control = mControls[index];
        final float margin = mItemMargin[index];
        if (control.circle) {
            final float radius = control.bounds.width() / 2.0f * (1.0f + margin);
            final float dx = x - control.bounds.centerX();
            final float dy = y - control.bounds.centerY();
            return (dx * dx + dy * dy) <= (radius * radius);
        }

        final float expand = control.bounds.width() * margin * 0.5f;
        return x >= (control.bounds.left - expand) && x <= (control.bounds.right + expand) &&
               y >= (control.bounds.top - expand) && y <= (control.bounds.bottom + expand);
    }

    private int hitTestButtons(float x, float y) {
        for (int i = VirtualPad.COIN; i >= VirtualPad.BUTTON_1; i--) {
            if (!mItemVisible[i])
                continue;
            final Control control = mControls[i];
            if (control.circle) {
                final float radius = control.bounds.width() / 2.0f;
                final float dx = x - control.bounds.centerX();
                final float dy = y - control.bounds.centerY();
                if (dx * dx + dy * dy <= radius * radius)
                    return i;
            } else if (control.bounds.contains(x, y)) {
                return i;
            }
        }

        for (int i = EXTRA_CONTROLS.length - 1; i >= 0; i--) {
            final int index = EXTRA_CONTROLS[i];
            if (mItemVisible[index] && mControls[index].bounds.contains(x, y))
                return index;
        }
        return -1;
    }

    private int hitTest(float x, float y) {
        // Small controls first: the drum covers a large area and must not steal
        // touches from buttons placed on top of it.
        for (int i = mControls.length - 1; i >= 0; i--) {
            // The light gun covers the whole screen, so it is checked last below.
            if (i == TATACON || i == LIGHTGUN || i == DRIVE_STEER || !isEditable(i))
                continue;

            final Control control = mControls[i];
            if (control.circle) {
                final float radius = control.bounds.width() / 2.0f;
                final float dx = x - control.bounds.centerX();
                final float dy = y - control.bounds.centerY();
                if (dx * dx + dy * dy <= radius * radius)
                    return i;
            } else if (control.bounds.contains(x, y)) {
                return i;
            }
        }

        // The steering is only grabbed on the drawn wheel.
        if (isEditable(DRIVE_STEER) && isInsideSteering(x, y))
            return DRIVE_STEER;

        // The drum is only grabbed on the drum itself, not on the blank corners of
        // its rectangle.
        if (isEditable(TATACON) && isInsideTataconShape(x, y))
            return TATACON;

        // The aiming surface is the lowest layer.
        if (isEditable(LIGHTGUN) && mControls[LIGHTGUN].bounds.contains(x, y))
            return LIGHTGUN;

        return -1;
    }

    /** Inscribed ellipse of the drum artwork, so its blank corners stay transparent. */
    private boolean isInsideTataconShape(float x, float y) {
        final Control control = mControls[TATACON];
        final float halfWidth = control.bounds.width() / 2.0f;
        final float halfHeight = control.bounds.height() / 2.0f;
        if (halfWidth <= 0.0f || halfHeight <= 0.0f)
            return false;

        final float dx = (x - control.bounds.centerX()) / halfWidth;
        final float dy = (y - control.bounds.centerY()) / halfHeight;
        return (dx * dx + dy * dy) <= 1.0f;
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseAll();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE)
            releaseAll();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
