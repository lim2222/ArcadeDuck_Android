// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedDispatcher;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.arcadeduck.remote.LocalNetworkPermission;
import org.arcadeduck.remote.NetplayDiscovery;
import org.arcadeduck.remote.NetplayPeer;
import org.arcadeduck.remote.RemotePlayAudioStreamer;
import org.arcadeduck.remote.RemotePlayHost;
import org.arcadeduck.remote.RemotePlayVideoEncoder;
import org.arcadeduck.remote.RemotePlayViewerActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android frontend: a game library backed by the native arcade database, a settings screen,
 * and the SurfaceView lifecycle used by the emulator renderer.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "ArcadeDuck";
    private static final int REQUEST_STORAGE_PERMISSION = 2;
    private static final int REQUEST_SETUP_APP_FOLDER = 3;
    private static final int REQUEST_SETUP_BIOS_FOLDER = 4;
    private static final int REQUEST_SETUP_ARCADE_FOLDER = 5;
    private static final int REQUEST_SETUP_PS1_FOLDER = 6;
    private static final int REQUEST_IMPORT_MEMORY_CARD = 7;
    private static final int REQUEST_CUSTOM_COVER = 8;
    private static final int REQUEST_IMPORT_DRIVER = 9;
    private static final int REQUEST_LOCAL_NETWORK_PERMISSION = 10;
    private static final int REQUEST_IMPORT_BUTTON_SKIN = 11;
    private static final int REQUEST_IMPORT_BACKGROUND = 12;
    private static final int QUICK_STATE_SLOT = 1;
    /** Developer/automation hook: boot this path (in app storage) at startup. */
    private static final String EXTRA_ROM_PATH = "rom_path";
    /** Automation hooks: start a netplay role directly, without tapping the UI. */
    private static final String EXTRA_NETPLAY_HOST = "netplay_host";
    private static final String EXTRA_NETPLAY_JOIN = "netplay_join";
    private static final String EXTRA_NETPLAY_CODE = "netplay_code";
    private static final String EXTRA_NETPLAY_GAME = "netplay_game";
    private static final String EXTRA_NETPLAY_DELAY = "netplay_delay";

    // The native emulator state is process-wide, so the worker thread and flags are shared
    // between activity instances. Serializing every native call on one thread avoids races
    // between a stop from an old activity and a boot from a new one.
    private static HandlerThread sNativeThread;
    private static Handler sNativeHandler;
    private static volatile boolean sInitialized;
    private static volatile boolean sBooted;
    private static volatile String sCurrentGameId;

    private FrameLayout mRoot;
    private SurfaceView mSurfaceView;
    private BackgroundView mBackgroundView;
    private String mBackgroundName;
    private TouchControlsView mTouchControls;
    private FrameLayout mMenuOverlay;
    private LinearLayout mOsdContainer;
    private TextView mPerformanceView;
    private final Map<String, TextView> mOsdViews = new HashMap<>();
    private final Handler mOsdHandler = new Handler(Looper.getMainLooper());
    private final Handler mTouchHideHandler = new Handler(Looper.getMainLooper());
    private final Runnable mHideTouchControls = () -> {
        if (mTouchControls != null) {
            Log.i(TAG, "Touch controls auto-hidden");
            mTouchControls.setVisibility(View.INVISIBLE);
        }
    };
    private int mStreamWidth;
    private int mStreamHeight;
    private final Runnable mRestartRemoteVideo = this::restartRemoteVideoIfNeeded;
    private int mOsdCounter;
    private int mUiStickDirection = -1;
    private int mUiHatDirection = -1;
    private int mLastUiDirection = -1;
    private long mLastUiDirectionTime;
    private TextView mOsdButton;
    private TextView mTouchSizeView;
    private TextView mRemotePlayButton;
    private TextView mSettingsMenuButton;
    private boolean mSettingsFromGame;
    private TextView mRemotePlayInfoView;
    private TextView mRemotePlaySizeButton;
    private RemotePlayVideoEncoder mVideoEncoder;
    private RemotePlayAudioStreamer mAudioStreamer;
    private NetplayPeer mNetplayPeer;
    private TextView mNetplayInfoView;
    // Pending netplay actions that complete once the game has booted.
    private volatile NetplayPeer mPendingJoinPeer;
    private volatile boolean mPendingNetplayHost;
    private volatile boolean mPendingRemotePlayHost;
    private volatile int mPendingNetplayDelay = -1;
    /** Local player slot for the physical pads in LAN Play (0 none, 1 host, 2 guest). */
    private volatile int mLocalPadSlot;
    /** Slot the touch overlay is pinned to while a session runs (0 = follow the preference). */
    private volatile int mTouchPadSlot;
    private String mPendingNetplayCode;
    private Runnable mPendingLocalNetworkAction;
    private final Vibrator[] mGamepadVibrators = new Vibrator[2];
    private final int[] mLastRumbleAmplitude = {-1, -1};
    private final long[] mLastRumbleTime = {0, 0};
    private View mEdgeSwipeZone;
    private LinearLayout mMenuPanel;
    private View mMenuScrim;
    private TextView mMenuStatusView;
    private TextView mVolumeView;
    private TextView mMuteButton;
    private LibraryView mLibraryView;
    private SettingsView mSettingsView;
    private SetupView mSetupView;
    private LinearLayout mEditBar;
    private ScreenEditView mScreenEditor;
    private LinearLayout mScreenEditBar;
    private TextView mScreenMoveButton;
    private TextView mScreenSizeButton;
    private boolean mScreenEditDirty;
    private boolean mScreenEditCleared;
    private int mScreenRectAppliedWidth;
    private int mScreenRectAppliedHeight;
    private TextView mEditSizeLabel;
    private TextView mEditVisibilityButton;
    private TextView mEditMapButton;
    private TextView mControllerDrumButton;
    private TextView mControllerStickButton;
    private TextView mControllerTwinStickButton;
    private TextView mControllerDpadButton;
    private TextView mControllerDanceButton;
    private TextView mControllerLightgunButton;
    private TextView mControllerWheelButton;
    private TextView mControllerDsButton;
    private TextView mControllerCustomButton;
    private TextView mPadModeAutoButton;
    private TextView mPadModeDigitalButton;
    private TextView mPadModeAnalogButton;
    private TextView mStickAsDpadButton;
    private TextView mPlayAsP2Button;
    private TextView mLightgunHoldButton;
    private TextView mLightgunLatchButton;
    private TextView mLightgunBottomReloadButton;
    private TextView mHapticsButton;

    private int mVolume;
    private boolean mMuted;
    private boolean mPausedForBackground;
    private boolean mPendingNativeInit;
    private int mPendingSetupStep = -1;
    private int mSetupStep;
    private int mSurfaceGeneration;
    // Per controller: a shared hat state made one pad's release clear the other pad.
    private final int[] mHatX = new int[2];
    private final int[] mHatY = new int[2];
    private int mPendingMemoryCardSlot = -1;
    private GameInfo mPendingCoverGame;
    private String mGameSettingsId;
    private String mCaptureBindingKey;
    private boolean mCaptureMenuButton;
    private int mCaptureExpectedSign;
    private AlertDialog mMappingDialog;
    private ArrayAdapter<String> mMappingAdapter;
    private final List<String> mMappingItems = new ArrayList<>();
    private final Runnable mCancelCapture = this::cancelMappingCapture;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final Handler mainHandler = new Handler(getMainLooper());
        final Context appContext = getApplicationContext();
        NativeBridge.setHostMessageListener(
            message -> mainHandler.post(() -> Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()));
        NativeBridge.setOSDMessageListener(
            (action, key, message, duration) -> mainHandler.post(
                () -> handleOSDMessage(action, key, message, duration)));
        NativeBridge.setPerformanceStatsListener(
            text -> mainHandler.post(() -> updatePerformanceStats(text)));
        NativeBridge.setRumbleListener(
            (port, large, small) -> mainHandler.post(() -> handleRumble(port, large, small)));



        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildLayout();
        hideSystemUi();
        registerBackHandling();

        checkCustomDriverCrashMarker();
        if (needsStorageAccessForAppFolder()) {
            // The application folder is outside app-private storage; initialize after the grant.
            mPendingNativeInit = true;
            requestStorageAccess();
        } else {
            nativeHandler().post(this::initializeNative);
            refreshLibrary();
        }
        applyDisplayAlignment();
        handleLaunchIntent(getIntent());
        migrateLegacyRomTree();

        // Emulation keeps running across activity recreation; show it again.
        if (sBooted) {
            enterGame();
            applyTouchLayout();
        } else if (!Prefs.isSetupCompleted(this) && Prefs.getRomFolder(this) == null) {
            // First run: existing installs (already have a ROM folder) are not interrupted.
            showSetup();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    @Override
    protected void onDestroy() {
        // The handler thread outlives the activity (the native state does too), so just queue
        // the stop; a later activity's boot task will run after it on the same thread. This is
        // a no-op when nothing is running. Clear sBooted once it is done, otherwise a reopened
        // activity shows the game surface and touch controls over a stopped machine.
        RemotePlayHost.getInstance().stop();
        nativeHandler().post(() -> {
            NativeBridge.stop();
            sBooted = false;
            Prefs.clearOverrides();
        });

        super.onDestroy();
    }

    @Override
    protected void onPause() {
        cancelTouchAutoHide();
        // Do not leave buttons held while the app is in the background.
        if (mTouchControls != null)
            mTouchControls.releaseAll();
        NativeBridge.releaseAllInputs();
        for (int i = 0; i < mHatX.length; i++) {
            mHatX[i] = 0;
            mHatY[i] = 0;
        }
        mUiStickDirection = -1;
        mUiHatDirection = -1;
        for (Vibrator vibrator : mGamepadVibrators) {
            if (vibrator != null)
                vibrator.cancel();
        }

        // Don't burn battery while the app is not visible. The menu already pauses
        // the machine, so only pause here when it is closed.
        if (sBooted && Prefs.getPauseOnBackground(this) && mMenuOverlay != null &&
            mMenuOverlay.getVisibility() != View.VISIBLE) {
            mPausedForBackground = true;
            nativeHandler().post(() -> NativeBridge.setPaused(true));
        }

        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyTouchSettings();
        restartTouchAutoHide();

        // The user may have just granted storage access in the system settings.
        if (mPendingNativeInit && hasStorageAccess()) {
            mPendingNativeInit = false;
            nativeHandler().post(this::initializeNative);
            refreshLibrary();
        }
        if (mPendingSetupStep >= 0 && hasStorageAccess()) {
            final int step = mPendingSetupStep;
            mPendingSetupStep = -1;
            launchSetupFolderPicker(step);
        }

        if (mPausedForBackground) {
            mPausedForBackground = false;
            nativeHandler().post(() -> NativeBridge.setPaused(false));
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus)
            hideSystemUi();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        // Each orientation has its own layout. Ignore the change while editing, since the
        // edit session belongs to the orientation it started in.
        if (mEditBar.getVisibility() != View.VISIBLE &&
            (mScreenEditor == null || mScreenEditor.getVisibility() != View.VISIBLE))
            applyTouchLayout();
        applyTouchSettings();
        applyDisplayAlignment();
        applyDisplayAspectRatio();

        // The encoder size follows the render surface, which settles after the rotation.
        if (mVideoEncoder != null) {
            mRoot.removeCallbacks(mRestartRemoteVideo);
            mRoot.postDelayed(mRestartRemoteVideo, 500);
        }
    }

    /** The picture sits at the top in portrait and is centered in landscape. */
    private void applyDisplayAlignment() {
        final boolean portrait = !isLandscape();
        nativeHandler().post(() -> NativeBridge.setDisplayAlignment(portrait));
    }

    /** Aspect ratio choice applies to landscape only; portrait always uses 4:3. */
    private void applyDisplayAspectRatio() {
        // A custom screen rectangle is filled by stretching, whatever the aspect choice.
        final boolean custom = (mScreenEditor != null && mScreenEditor.getVisibility() == View.VISIBLE) ||
                               Prefs.getScreenRect(this, sCurrentGameId, isLandscape()) != null;
        final int index = custom ? 2 : (isLandscape() ? Prefs.getAspectRatio(this) : 0);
        nativeHandler().post(() -> NativeBridge.setDisplayAspectRatio(index));
    }

    private void applyTouchLayout() {
        mTouchControls.setPadMode(Prefs.getPadMode(this));
        mTouchControls.setStickAsDPad(Prefs.getStickAsDPad(this));
        // Re-reads scale/alpha/skin/background: at boot this runs after the game's
        // overrides were loaded, whereas enterGame applied the previous game's values.
        applyTouchSettings();
        updateTouchSizeView();
        applyCustomScreenRect();
        mTouchControls.setLayout(Prefs.getTouchLayout(this, sCurrentGameId, isLandscape()));
        final int preset = Prefs.getControllerPreset(this, sCurrentGameId);
        if (preset >= 0)
            mTouchControls.applyControllerPreset(preset);
        updateControllerButtons();
        updateControllerDependentOptions();
    }

    private void setPadMode(int mode) {
        Prefs.setPadMode(this, mode);
        mTouchControls.setApplyingPadMode(true);
        applyTouchLayout();
        mTouchControls.setApplyingPadMode(false);
        updatePadModeButtons();
        nativeHandler().post(() -> NativeBridge.setPadMode(mode));
    }

    private boolean isDualShockPreset() {
        return Prefs.getControllerPreset(this, sCurrentGameId) == TouchControlsView.CONTROLLER_DUALSHOCK;
    }

    private boolean isLightgunPreset() {
        return Prefs.getControllerPreset(this, sCurrentGameId) == TouchControlsView.CONTROLLER_LIGHTGUN;
    }

    private void styleSubOption(TextView button, boolean enabled, boolean selected) {
        if (button == null)
            return;

        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1.0f : 0.35f);
        if (enabled) {
            stylePresetButton(button, selected);
        } else {
            button.setTextColor(Ui.TEXT_SECONDARY);
            button.setBackground(Ui.roundedStroke(this, Ui.SURFACE_RAISED, Ui.DIVIDER, 24.0f, 1.0f));
        }
    }

    private void updatePadModeButtons() {
        final boolean enabled = isDualShockPreset();
        final int mode = Prefs.getPadMode(this);
        styleSubOption(mPadModeAutoButton, enabled, enabled && mode == Prefs.PAD_MODE_AUTO);
        styleSubOption(mPadModeDigitalButton, enabled, enabled && mode == Prefs.PAD_MODE_DIGITAL);
        styleSubOption(mPadModeAnalogButton, enabled, enabled && mode == Prefs.PAD_MODE_ANALOG);
    }

    private void toggleStickAsDpad() {
        final boolean enabled = !Prefs.getStickAsDPad(this);
        Prefs.setStickAsDPad(this, enabled);
        mTouchControls.setStickAsDPad(enabled);
        updateStickAsDpadButton();
    }

    private void updateStickAsDpadButton() {
        if (mStickAsDpadButton == null)
            return;
        mStickAsDpadButton.setText(
            Prefs.getStickAsDPad(this) ? R.string.stick_as_dpad_on : R.string.stick_as_dpad_off);
    }

    private void adjustTouchSize(int delta) {
        final int value = Math.max(50, Math.min(150, Prefs.getTouchScale(this) + delta));
        Prefs.setTouchScale(this, value);
        Prefs.recordGameSettingValue(this, sCurrentGameId, Prefs.touchScaleKey(isLandscape()),
                                     Integer.toString(value));
        mTouchControls.setControlScale(value / 100.0f);
        updateTouchSizeView();
    }

    private void updateTouchSizeView() {
        if (mTouchSizeView != null)
            mTouchSizeView.setText(getString(R.string.menu_touch_size, Prefs.getTouchScale(this)));
    }

    private void toggleRemotePlay() {
        if (RemotePlayHost.getInstance().isRunning()) {
            stopRemotePlay();
            stopNetplay();
            return;
        }

        if (LocalNetworkPermission.request(this, REQUEST_LOCAL_NETWORK_PERMISSION))
            return;
        startRemotePlay();
    }

    private void startRemotePlay() {
        if (RemotePlayHost.getInstance().isRunning())
            return;

        // The host plays player 1 and the viewer player 2, whatever the touch overlay
        // preference says; the physical pads keep their own slots (pad 1 = port 1, pad 2 =
        // port 2) so a second pad still lands on the second PS1 controller port.
        mTouchPadSlot = 1;
        applyTouchPlayer();
        Prefs.setRemotePlayEnabled(this, true);
        RemotePlayHost.getInstance().start(this, Prefs.getRemotePlayPort(this), new RemotePlayHost.Listener() {
            @Override
            public void onRemotePlayStatus(String message) {
                runOnUiThread(() -> {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                    handleOSDMessage(0, "remote_play", message, 6.0f);
                });
            }

            @Override
            public void onKeyFrameRequested() {
                runOnUiThread(() -> {
                    if (mVideoEncoder != null)
                        mVideoEncoder.requestKeyFrame();
                });
            }

            @Override
            public void onViewerConnected(boolean connected) {
                runOnUiThread(() -> {
                    Toast.makeText(MainActivity.this,
                                   connected ? R.string.remote_play_viewer_connected :
                                               R.string.remote_play_viewer_disconnected,
                                   Toast.LENGTH_SHORT)
                        .show();
                    if (connected)
                        startRemoteVideo();
                    else {
                        stopRemoteVideo();
                        // The viewer may have disconnected while holding a button.
                        NativeBridge.releaseAllInputs();
                    }
                });
            }

            @Override
            public void onViewerKeyEvent(int controller, int keyCode, boolean pressed) {
                final int button = gamepadButtonForKeyCode(keyCode);
                if (button >= 0)
                    NativeBridge.setGamepadButton(controller, button, pressed);
            }

            @Override
            public void onViewerAxes(int controller, float[] values) {
                // Order matches the viewer: X, Y, Z, RZ, LTRIGGER, RTRIGGER.
                final float deadzone = 0.08f;
                if (values.length > 0)
                    NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_LEFT_X,
                                                applyDeadzone(values[0], deadzone));
                if (values.length > 1)
                    NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_LEFT_Y,
                                                applyDeadzone(values[1], deadzone));
                if (values.length > 2)
                    NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_RIGHT_X,
                                                applyDeadzone(values[2], deadzone));
                if (values.length > 3)
                    NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_RIGHT_Y,
                                                applyDeadzone(values[3], deadzone));
                if (values.length > 4)
                    NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_LEFT_TRIGGER,
                                                Math.max(0.0f, values[4]));
                if (values.length > 5)
                    NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_RIGHT_TRIGGER,
                                                Math.max(0.0f, values[5]));
            }

            @Override
            public void onViewerPadButton(int controller, int button, boolean pressed) {
                NativeBridge.setGamepadButton(controller, button, pressed);
            }

            @Override
            public void onViewerPadAxis(int controller, int axis, float value) {
                NativeBridge.setGamepadAxis(controller, axis, value);
            }

            @Override
            public void onViewerPointer(float x, float y) {
                NativeBridge.setPointerPosition(x, y);
            }
        });
        updateRemotePlayButton();
    }

    private void stopRemotePlay() {
        Prefs.setRemotePlayEnabled(this, false);
        stopRemoteVideo();
        RemotePlayHost.getInstance().stop();
        mTouchPadSlot = 0;
        applyTouchPlayer();
        updateRemotePlayButton();
    }

    private void startRemoteVideo() {
        if (mVideoEncoder != null)
            return;

        final int[] streamSize = computeStreamSize();
        final int width = streamSize[0];
        final int height = streamSize[1];
        mStreamWidth = width;
        mStreamHeight = height;

        mVideoEncoder = new RemotePlayVideoEncoder();
        if (!mVideoEncoder.start(
                width, height, Prefs.getRemotePlayBitrate(this), 60,
                (data, offset, size, pts, keyFrame, codecConfig) -> RemotePlayHost.getInstance().sendVideo(
                    data, offset, size, keyFrame, codecConfig, pts))) {
            mVideoEncoder = null;
            Toast.makeText(this, "Could not start the video encoder", Toast.LENGTH_LONG).show();
        } else {
            mAudioStreamer = new RemotePlayAudioStreamer();
            mAudioStreamer.start();
            RemotePlayHost.getInstance().sendStreamInfo(width, height, NativeBridge.getRemotePlayAudioSampleRate(),
                                                        Prefs.getControllerPreset(this, sCurrentGameId));
        }
    }

    private int[] computeStreamSize() {
        final int[] display = NativeBridge.getDisplaySize();
        final int source_width = Math.max(display[0], 2);
        final int source_height = Math.max(display[1], 2);
        final int max_dimension = Math.max(320, Prefs.getRemotePlayMaxDimension(this));
        int width;
        int height;
        if (source_width >= source_height) {
            width = max_dimension;
            height = Math.max(2, Math.round((float) max_dimension * source_height / source_width));
        } else {
            height = max_dimension;
            width = Math.max(2, Math.round((float) max_dimension * source_width / source_height));
        }
        return new int[]{width & ~1, height & ~1};
    }

    private void cycleRemotePlaySize() {
        final int current = Prefs.getRemotePlayMaxDimension(this);
        final int next = (current == 1280) ? 960 : (current == 960) ? 720 : 1280;
        Prefs.setRemotePlayMaxDimension(this, next);
        updateRemotePlaySizeButton();
        if (mVideoEncoder != null) {
            stopRemoteVideo();
            startRemoteVideo();
        }
    }

    private void updateRemotePlaySizeButton() {
        if (mRemotePlaySizeButton != null)
            mRemotePlaySizeButton.setText(getString(R.string.menu_stream_size, Prefs.getRemotePlayMaxDimension(this)));
    }

    private void restartRemoteVideoIfNeeded() {
        if (mVideoEncoder == null)
            return;

        final int[] size = computeStreamSize();
        if (size[0] == mStreamWidth && size[1] == mStreamHeight)
            return;

        stopRemoteVideo();
        startRemoteVideo();
    }

    private void stopRemoteVideo() {
        if (mAudioStreamer != null) {
            mAudioStreamer.stop();
            mAudioStreamer = null;
        }
        if (mVideoEncoder == null)
            return;
        mVideoEncoder.stop();
        mVideoEncoder = null;
    }

    private java.io.File getNetplayStateFile() {
        return new java.io.File(getCacheDir(), "netplay-state.sav");
    }

    private TextView addMenuTextAction(LinearLayout parent, String label, View.OnClickListener listener) {
        final TextView button = makePill(label, false);
        button.setMinWidth(dp(240));
        button.setOnClickListener(listener);
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        parent.addView(button, params);
        return button;
    }

    private NetplayPeer.Listener createNetplayListener(NetplayPeer peer) {
        return new NetplayPeer.Listener() {
            @Override
            public void onNetplayStatus(String message) {
                Log.i(TAG, "Netplay status: " + message);
                runOnUiThread(() -> {
                    if (mNetplayPeer != peer)
                        return;
                    // Keep the last status visible in the menu, like Remote Play's info line.
                    if (mNetplayInfoView != null) {
                        mNetplayInfoView.setText(message);
                        mNetplayInfoView.setVisibility(View.VISIBLE);
                    }
                    // The OSD is hidden on the library screen, so progress and errors are also
                    // shown as toasts until the game is running.
                    if (!sBooted)
                        Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                    handleOSDMessage(0, "netplay", message, message.startsWith("LAN Play host") ? 120.0f : 6.0f);
                });
            }

            @Override
            public void onNetplayStopped() {
                runOnUiThread(() -> {
                    // A newer peer may already have replaced this one.
                    if (mNetplayPeer != peer)
                        return;
                    mNetplayPeer = null;
                    mPendingJoinPeer = null;
                    mPendingNetplayHost = false;
                    if (mNetplayInfoView != null) {
                        mNetplayInfoView.setText("");
                        mNetplayInfoView.setVisibility(View.GONE);
                    }
                });
            }
        };
    }

    private void startNetplayHostNow() {
        if (!sBooted) {
            Toast.makeText(this, "Start a game first", Toast.LENGTH_SHORT).show();
            return;
        }

        stopNetplay();
        mLocalPadSlot = 1;
        mTouchPadSlot = 1;
        NativeBridge.setTouchPlayer(1);
        mNetplayPeer = new NetplayPeer();
        updateSettingsMenuButton();
        mNetplayPeer.startHost(getNetplayStateFile(), mPendingNetplayCode,
                               createNetplayListener(mNetplayPeer));
        mPendingNetplayCode = null;
    }

    /** Hosts from a library card: boots the game first when it is not already running. */
    private void startNetplayHostFor(GameInfo game) {
        if (game.isPS1()) {
            Toast.makeText(this, "LAN Play is arcade only", Toast.LENGTH_SHORT).show();
            return;
        }
        runWithLocalNetworkPermission(() -> beginNetplayHostFor(game));
    }

    private void beginNetplayHostFor(GameInfo game) {
        if (sBooted && game.id.equalsIgnoreCase(sCurrentGameId)) {
            startNetplayHostNow();
            return;
        }

        mPendingNetplayHost = true;
        bootRomFile(new File(game.path));
    }

    /** Hosts Remote Play from a library card, booting the game first when it is not running. */
    private void startRemotePlayHostFor(GameInfo game) {
        runWithLocalNetworkPermission(() -> beginRemotePlayHostFor(game));
    }

    private void beginRemotePlayHostFor(GameInfo game) {
        if (sBooted && game.id.equalsIgnoreCase(sCurrentGameId)) {
            startRemotePlay();
            return;
        }

        mPendingRemotePlayHost = true;
        bootRomFile(new File(game.path));
    }

    private void showNetplayJoinDialog(GameInfo game) {
        if (game.isPS1()) {
            Toast.makeText(this, "LAN Play is arcade only", Toast.LENGTH_SHORT).show();
            return;
        }
        showNetplayJoinDialog(game.id, game.path);
    }

    /** Broadcasts a discovery probe and joins the host it finds, or falls back to the form. */
    private void autoJoinNetplay(GameInfo game) {
        if (game.isPS1()) {
            Toast.makeText(this, "LAN Play is arcade only", Toast.LENGTH_SHORT).show();
            return;
        }

        Toast.makeText(this, "Searching for a host...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final List<NetplayDiscovery.HostInfo> hosts = new ArrayList<>();
            // A single broadcast can be lost (WiFi power save, or the host still booting),
            // so probe a few times before falling back to the manual form.
            for (int attempt = 0; attempt < 3 && hosts.isEmpty(); attempt++) {
                for (NetplayDiscovery.HostInfo host : NetplayDiscovery.probe(1500)) {
                    if (host.game.equalsIgnoreCase(game.id))
                        hosts.add(host);
                }
            }

            runOnUiThread(() -> {
                if (hosts.isEmpty()) {
                    Toast.makeText(this, "No host found - start LAN Play Host there, or enter the address manually",
                                   Toast.LENGTH_LONG)
                        .show();
                    showNetplayJoinDialog(game.id, game.path);
                } else if (hosts.size() == 1) {
                    final NetplayDiscovery.HostInfo host = hosts.get(0);
                    Toast.makeText(this, "Found " + host.address + ", joining...", Toast.LENGTH_SHORT).show();
                    joinNetplay(game.id, game.path, host.address, host.port, host.code);
                } else {
                    final String[] names = new String[hosts.size()];
                    for (int i = 0; i < hosts.size(); i++)
                        names[i] = hosts.get(i).displayName();
                    new AlertDialog.Builder(this)
                        .setTitle("Choose a host")
                        .setItems(names, (dialog, which) -> {
                            final NetplayDiscovery.HostInfo host = hosts.get(which);
                            joinNetplay(game.id, game.path, host.address, host.port, host.code);
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
                }
            });
        }, "NetplayProbe").start();
    }

    private void showNetplayJoinDialog(String gameId, String romPath) {
        final EditText address = new EditText(this);
        address.setHint("Host IP address");
        address.setSingleLine(true);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT |
                             android.text.InputType.TYPE_TEXT_VARIATION_URI);
        final EditText code = new EditText(this);
        code.setHint("Pairing code");
        code.setSingleLine(true);
        code.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);

        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(address);
        layout.addView(code);
        layout.addView(Ui.text(this, "Port is fixed at " + NetplayPeer.DEFAULT_PORT, 12.0f, Ui.TEXT_SECONDARY,
                               false));

        new AlertDialog.Builder(this)
            .setTitle("LAN Play Join")
            .setView(layout)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                String host = address.getText().toString().trim();
                int port = NetplayPeer.DEFAULT_PORT;
                final int colon = host.indexOf(':');
                if (colon > 0) {
                    try {
                        port = Integer.parseInt(host.substring(colon + 1));
                    } catch (NumberFormatException ignored) {
                    }
                    host = host.substring(0, colon);
                }
                if (host.isEmpty()) {
                    Toast.makeText(this, "Enter the host's IP address (its menu shows it)", Toast.LENGTH_LONG)
                        .show();
                    return;
                }

                final String joinHost = host;
                final int joinPort = port;
                runWithLocalNetworkPermission(
                    () -> joinNetplay(gameId, romPath, joinHost, joinPort, code.getText().toString().trim()));
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    /**
     * Joins a host. The game is (re)booted with the host's NVRAM before the state is loaded,
     * which is the only order that makes the restore see the same persistent devices.
     */
    private void joinNetplay(String gameId, String romPath, String host, int port, String code) {
        if (romPath == null) {
            Toast.makeText(this, "Open the game from the library to join", Toast.LENGTH_LONG).show();
            return;
        }

        stopNetplay();
        mLocalPadSlot = 2;
        mTouchPadSlot = 2;
        NativeBridge.setTouchPlayer(2);
        final NetplayPeer peer = new NetplayPeer();
        peer.setInputDelayOverride(mPendingNetplayDelay);
        mPendingNetplayDelay = -1;
        mNetplayPeer = peer;
        updateSettingsMenuButton();
        mPendingJoinPeer = peer;
        peer.join(host, port, code, gameId, getNetplayStateFile(), createNetplayListener(peer),
                  hostGameId -> {
                      runOnUiThread(() -> bootRomFile(new File(romPath)));
                      return true;
                  });
    }

    private void stopNetplay() {
        mPendingNetplayHost = false;
        mLocalPadSlot = 0;
        mTouchPadSlot = 0;
        final NetplayPeer peer = mNetplayPeer;
        final NetplayPeer joinPeer = mPendingJoinPeer;
        mPendingJoinPeer = null;
        mNetplayPeer = null;
        if (peer != null)
            peer.stop();
        if (joinPeer != null && joinPeer != peer)
            joinPeer.notifyGameBooted(false);
        NativeBridge.setTouchPlayer(Prefs.getPlayAsP2(this) ? 2 : 1);
        updateSettingsMenuButton();
    }

    /** Runs the action now, or once the local-network permission is granted. Returns true if it ran now. */
    private boolean runWithLocalNetworkPermission(Runnable action) {
        if (LocalNetworkPermission.has(this)) {
            action.run();
            return true;
        }

        mPendingLocalNetworkAction = action;
        LocalNetworkPermission.request(this, REQUEST_LOCAL_NETWORK_PERMISSION);
        return false;
    }

    private void updateRemotePlayButton() {
        if (mRemotePlayButton == null)
            return;

        final RemotePlayHost host = RemotePlayHost.getInstance();
        final boolean running = host.isRunning();
        mRemotePlayButton.setText(running ? R.string.menu_remote_play_on : R.string.menu_remote_play_off);
        if (mRemotePlayInfoView != null) {
            if (running) {
                mRemotePlayInfoView.setText(getString(R.string.remote_play_info, host.getLocalAddress(),
                                                    host.getPort(), host.getPairingCode()));
                mRemotePlayInfoView.setVisibility(View.VISIBLE);
            } else {
                mRemotePlayInfoView.setVisibility(View.GONE);
            }
        }
        updateSettingsMenuButton();
    }

    private void togglePlayAsP2() {
        Prefs.setPlayAsP2(this, !Prefs.getPlayAsP2(this));
        updatePlayAsP2Button();
        applyTouchPlayer();
    }

    private void updatePlayAsP2Button() {
        if (mPlayAsP2Button != null)
            mPlayAsP2Button.setText(Prefs.getPlayAsP2(this) ? R.string.menu_play_as_p2_on :
                                                              R.string.menu_play_as_p2_off);
    }

    private void applyTouchPlayer() {
        // A LAN Play session owns the touch overlay: it reports as the local player.
        final int player = (mTouchPadSlot != 0) ? mTouchPadSlot : (Prefs.getPlayAsP2(this) ? 2 : 1);
        NativeBridge.setTouchPlayer(player);
    }

    private void setControllerPreset(int preset) {
        final int previous = Prefs.getControllerPreset(this, sCurrentGameId);
        Prefs.setControllerPreset(this, sCurrentGameId, preset);
        if (preset != TouchControlsView.CONTROLLER_CUSTOM && preset != previous) {
            // Loading the new type's defaults must survive the next game load, so store
            // them now and clear the other orientation's old layout.
            mTouchControls.switchControllerPreset(preset);
            Prefs.setTouchLayout(this, sCurrentGameId, true, null);
            Prefs.setTouchLayout(this, sCurrentGameId, false, null);
            Prefs.setTouchLayout(this, sCurrentGameId, isLandscape(), mTouchControls.serializeLayout());
        } else {
            mTouchControls.applyControllerPreset(preset);
        }
        updateControllerButtons();
        updateControllerDependentOptions();
    }

    /** The DS pad-mode and light gun options only apply to their own preset. */
    private void updateControllerDependentOptions() {
        updatePadModeButtons();
        updateLightgunButtons();
    }

    private void toggleHaptics() {
        Prefs.setHaptics(this, !Prefs.getHaptics(this));
        updateHapticsButton();
    }

    private void updateHapticsButton() {
        if (mHapticsButton == null)
            return;
        mHapticsButton.setText(Prefs.getHaptics(this) ? R.string.menu_haptics_on : R.string.menu_haptics_off);
    }

    private void toggleOsd() {
        final boolean enabled = !Prefs.getOsdEnabled(this);
        Prefs.setOsdEnabled(this, enabled);
        updateOsdButton();
        if (mOsdContainer != null)
            mOsdContainer.setVisibility(enabled ? View.VISIBLE : View.GONE);
        if (enabled)
            handleOSDMessage(0, "osd_toggle", getString(R.string.osd_test_message), 3.0f);
    }

    private void updateOsdButton() {
        if (mOsdButton != null)
            mOsdButton.setText(Prefs.getOsdEnabled(this) ? R.string.menu_osd_on : R.string.menu_osd_off);
    }

    private void applyOsdSettings() {
        if (mOsdContainer == null)
            return;
        applyOsdPosition();
        mOsdContainer.setVisibility(Prefs.getOsdEnabled(this) ? View.VISIBLE : View.GONE);
    }

    private void applyOsdPosition() {
        if (mOsdContainer == null)
            return;

        final boolean right = Prefs.getOsdPosition(this) == Prefs.OSD_POSITION_TOP_RIGHT;
        final FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) mOsdContainer.getLayoutParams();
        params.gravity = Gravity.TOP | (right ? Gravity.END : Gravity.START);
        mOsdContainer.setLayoutParams(params);
        mOsdContainer.setGravity(right ? Gravity.END : Gravity.START);
    }

    /** Called on the UI thread from the native OSD callback. */
    private void handleOSDMessage(int action, String key, String message, float duration) {
        if (mOsdContainer == null)
            return;

        // 0 = add, 1 = remove, 2 = clear.
        if (action == 2) {
            mOsdHandler.removeCallbacksAndMessages(null);
            for (int i = mOsdContainer.getChildCount() - 1; i >= 0; i--) {
                if (mOsdContainer.getChildAt(i) != mPerformanceView)
                    mOsdContainer.removeViewAt(i);
            }
            mOsdViews.clear();
            return;
        }
        if (action == 1) {
            final TextView view = (key != null) ? mOsdViews.remove(key) : null;
            if (view != null) {
                final Object tag = view.getTag();
                if (tag instanceof Runnable)
                    mOsdHandler.removeCallbacks((Runnable) tag);
                mOsdContainer.removeView(view);
            }
            return;
        }

        if (!Prefs.getOsdEnabled(this) || message == null)
            return;

        final String entryKey = (key == null || key.isEmpty()) ? ("@osd" + (++mOsdCounter)) : key;
        TextView view = mOsdViews.get(entryKey);
        if (view == null) {
            // Keep a short stack so simultaneous messages do not fill the screen.
            // The performance view stays at index 0.
            while (mOsdViews.size() >= 4) {
                final TextView oldest = (TextView) mOsdContainer.getChildAt(1);
                final Object tag = oldest.getTag();
                if (tag instanceof Runnable)
                    mOsdHandler.removeCallbacks((Runnable) tag);
                mOsdContainer.removeView(oldest);
                mOsdViews.values().remove(oldest);
            }

            view = new TextView(this);
            view.setTextColor(Color.WHITE);
            view.setTextSize(12.0f);
            view.setBackground(Ui.rounded(this, 0x99000000, 8.0f));
            final int padding = dp(8);
            view.setPadding(padding, dp(4), padding, dp(4));
            view.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.72f));
            final LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                               LinearLayout.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(2);
            mOsdContainer.addView(view, params);
            mOsdViews.put(entryKey, view);
        }

        view.setText(message);
        final Object oldTag = view.getTag();
        if (oldTag instanceof Runnable)
            mOsdHandler.removeCallbacks((Runnable) oldTag);

        final TextView target = view;
        final String targetKey = entryKey;
        final Runnable hide = () -> {
            mOsdContainer.removeView(target);
            mOsdViews.remove(targetKey);
        };
        view.setTag(hide);
        mOsdHandler.postDelayed(hide, Math.max(500L, (long) ((duration > 0.0f ? duration : 2.0f) * 1000.0f)));
    }

    private void handleRumble(int port, int large, int small) {
        // Per-device vibrators are only exposed from Android 12.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
            return;

        final int controller = (port == 0) ? 1 : 2;
        final int slot = controller - 1;
        final int amplitude = Math.max(Math.max(0, large), Math.max(0, small));
        final long now = SystemClock.uptimeMillis();
        if (amplitude == mLastRumbleAmplitude[slot] && (now - mLastRumbleTime[slot]) < 40L)
            return;
        mLastRumbleAmplitude[slot] = amplitude;
        mLastRumbleTime[slot] = now;

        final Vibrator vibrator = findGamepadVibrator(controller);
        if (vibrator == null) {
            Log.w("ArcadeDuckRumble", "No gamepad vibrator for controller " + controller);
            return;
        }

        if (amplitude == 0) {
            vibrator.cancel();
            return;
        }

        // Short repeated one-shots follow the game's changing motor strength.
        final int duration = 100;
        vibrator.vibrate(vibrator.hasAmplitudeControl() ?
                             VibrationEffect.createOneShot(duration, Math.max(1, amplitude)) :
                             VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    private Vibrator findGamepadVibrator(int controller) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
            return null;

        final int slot = controller - 1;
        if (mGamepadVibrators[slot] != null && mGamepadVibrators[slot].hasVibrator())
            return mGamepadVibrators[slot];

        // Prefer the device's own controller number; it is stable across reconnects.
        for (int id : InputDevice.getDeviceIds()) {
            final InputDevice device = InputDevice.getDevice(id);
            if (device == null || device.getControllerNumber() != controller)
                continue;
            final Vibrator vibrator = device.getVibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                mGamepadVibrators[slot] = vibrator;
                return vibrator;
            }
        }

        // Fallback for devices that do not report a controller number.
        int index = 0;
        for (int id : InputDevice.getDeviceIds()) {
            final InputDevice device = InputDevice.getDevice(id);
            if (device == null)
                continue;
            final int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD) == 0 && (sources & InputDevice.SOURCE_JOYSTICK) == 0)
                continue;
            index++;
            if (index != controller)
                continue;
            final Vibrator vibrator = device.getVibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                mGamepadVibrators[slot] = vibrator;
                return vibrator;
            }
        }
        return null;
    }

    private void updatePerformanceStats(String text) {
        if (mPerformanceView == null)
            return;

        if (text == null || text.isEmpty()) {
            mPerformanceView.setText("");
            mPerformanceView.setVisibility(View.GONE);
            return;
        }

        mPerformanceView.setText(text);
        mPerformanceView.setVisibility(View.VISIBLE);
    }

    private void updateControllerButtons() {
        final int preset = Prefs.getControllerPreset(this, sCurrentGameId);
        stylePresetButton(mControllerDrumButton, preset == TouchControlsView.CONTROLLER_DRUM);
        stylePresetButton(mControllerStickButton, preset == TouchControlsView.CONTROLLER_STICK);
        stylePresetButton(mControllerTwinStickButton, preset == TouchControlsView.CONTROLLER_TWIN_STICK);
        stylePresetButton(mControllerDpadButton, preset == TouchControlsView.CONTROLLER_DPAD);
        stylePresetButton(mControllerDanceButton, preset == TouchControlsView.CONTROLLER_DANCE_PAD);
        stylePresetButton(mControllerLightgunButton, preset == TouchControlsView.CONTROLLER_LIGHTGUN);
        stylePresetButton(mControllerWheelButton, preset == TouchControlsView.CONTROLLER_WHEEL);
        stylePresetButton(mControllerDsButton, preset == TouchControlsView.CONTROLLER_DUALSHOCK);
        stylePresetButton(mControllerCustomButton, preset == TouchControlsView.CONTROLLER_CUSTOM);
    }

    private void toggleLightgunHold() {
        final int mode = Prefs.getLightgunLongPressMode(this);
        Prefs.setLightgunLongPressMode(
            this, (mode == Prefs.LIGHTGUN_LONG_PRESS_HOLD) ? Prefs.LIGHTGUN_LONG_PRESS_OFF :
                                                             Prefs.LIGHTGUN_LONG_PRESS_HOLD);
        updateLightgunButtons();
    }

    private void toggleLightgunLatch() {
        final int mode = Prefs.getLightgunLongPressMode(this);
        Prefs.setLightgunLongPressMode(
            this, (mode == Prefs.LIGHTGUN_LONG_PRESS_LATCH) ? Prefs.LIGHTGUN_LONG_PRESS_OFF :
                                                              Prefs.LIGHTGUN_LONG_PRESS_LATCH);
        updateLightgunButtons();
    }

    private void toggleLightgunBottomReload() {
        Prefs.setLightgunBottomReload(this, !Prefs.getLightgunBottomReload(this));
        updateLightgunButtons();
    }

    private void updateLightgunButtons() {
        final int mode = Prefs.getLightgunLongPressMode(this);
        final boolean enabled = isLightgunPreset();
        if (mLightgunHoldButton != null) {
            mLightgunHoldButton.setText(getString(
                R.string.lightgun_option, (mode == Prefs.LIGHTGUN_LONG_PRESS_HOLD) ? "\u2611" : "\u2610",
                getString(R.string.lightgun_long_press_hold)));
            setSubOptionEnabled(mLightgunHoldButton, enabled);
        }
        if (mLightgunLatchButton != null) {
            mLightgunLatchButton.setText(getString(
                R.string.lightgun_option, (mode == Prefs.LIGHTGUN_LONG_PRESS_LATCH) ? "\u2611" : "\u2610",
                getString(R.string.lightgun_long_press)));
            setSubOptionEnabled(mLightgunLatchButton, enabled);
        }
        if (mLightgunBottomReloadButton != null) {
            mLightgunBottomReloadButton.setText(getString(
                R.string.lightgun_option,
                Prefs.getLightgunBottomReload(this) ? "\u2611" : "\u2610",
                getString(R.string.lightgun_bottom_reload)));
            setSubOptionEnabled(mLightgunBottomReloadButton, enabled);
        }
    }

    private void setSubOptionEnabled(TextView button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1.0f : 0.35f);
    }

    private void stylePresetButton(TextView button, boolean active) {
        if (button == null)
            return;

        button.setTextColor(active ? Ui.ON_PRIMARY : Ui.TEXT);
        button.setBackground(active ? Ui.rounded(this, Ui.PRIMARY, 24.0f) :
                                      Ui.roundedStroke(this, Ui.SURFACE_RAISED, Ui.DIVIDER, 24.0f, 1.0f));
    }

    private boolean isLandscape() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    // --- Screens ---

    private void buildLayout() {
        final FrameLayout root = new FrameLayout(this);
        mRoot = root;
        // A rotation resizes the root only after onConfigurationChanged ran, so recompute
        // any custom screen rectangle once the new size is actually applied.
        root.addOnLayoutChangeListener(
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> reapplyScreenRectIfNeeded());

        mSurfaceView = new SurfaceView(this);
        mSurfaceView.getHolder().addCallback(this);
        mSurfaceView.setFocusable(false);
        root.addView(mSurfaceView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        // Bezel background: above the game surface, below the touch overlay.
        mBackgroundView = new BackgroundView(this);
        mBackgroundView.setClickable(false);
        mBackgroundView.setFocusable(false);
        root.addView(mBackgroundView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                   FrameLayout.LayoutParams.MATCH_PARENT));

        mTouchControls = new TouchControlsView(this);
        mTouchControls.setVisibility(View.GONE);
        mTouchControls.setAnalogToggleListener(() -> {
            final int mode = (Prefs.getPadMode(this) == Prefs.PAD_MODE_ANALOG) ? Prefs.PAD_MODE_DIGITAL :
                                                                               Prefs.PAD_MODE_ANALOG;
            setPadMode(mode);
        });
        mTouchControls.setEditListener(new TouchControlsView.EditListener() {
            @Override
            public void onControlSelected(int button) {
                updateEditSizeLabel();
            }

            @Override
            public void onControlSelectedForMapping(int button) {
                MainActivity.this.onControlSelectedForMapping(button);
            }
        });
        mTouchControls.setLayout(Prefs.getTouchLayout(this, null, isLandscape()));
        root.addView(mTouchControls, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                  FrameLayout.LayoutParams.MATCH_PARENT));

        mOsdContainer = new LinearLayout(this);
        mOsdContainer.setOrientation(LinearLayout.VERTICAL);
        mOsdContainer.setPadding(0, 0, 0, 0);
        mOsdContainer.setClickable(false);
        mOsdContainer.setFocusable(false);
        final FrameLayout.LayoutParams osdParams =
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT);
        osdParams.gravity = Gravity.TOP | Gravity.START;
        root.addView(mOsdContainer, osdParams);

        mPerformanceView = new TextView(this);
        mPerformanceView.setTextColor(Color.WHITE);
        mPerformanceView.setTextSize(11.0f);
        mPerformanceView.setBackground(Ui.rounded(this, 0x99000000, 8.0f));
        final int performancePadding = dp(8);
        mPerformanceView.setPadding(performancePadding, dp(4), performancePadding, dp(4));
        mPerformanceView.setVisibility(View.GONE);
        final LinearLayout.LayoutParams performanceParams =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        performanceParams.topMargin = 0;
        mOsdContainer.addView(mPerformanceView, performanceParams);
        applyOsdPosition();
        mOsdContainer.setVisibility(View.GONE);

        mEditBar = buildEditBar();
        mEditBar.setVisibility(View.GONE);
        final FrameLayout.LayoutParams editBarParams =
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT);
        editBarParams.gravity = Gravity.BOTTOM;
        root.addView(mEditBar, editBarParams);

        mScreenEditor = new ScreenEditView(this);
        mScreenEditor.setVisibility(View.GONE);
        mScreenEditor.setRectListener(() -> {
            mScreenEditDirty = true;
            mScreenEditCleared = false;
            applyScreenRectNow(mScreenEditor.getRect());
        });
        root.addView(mScreenEditor, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                 FrameLayout.LayoutParams.MATCH_PARENT));

        mScreenEditBar = buildScreenEditBar();
        mScreenEditBar.setVisibility(View.GONE);
        final FrameLayout.LayoutParams screenEditBarParams =
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT);
        screenEditBarParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        screenEditBarParams.topMargin = dp(12);
        root.addView(mScreenEditBar, screenEditBarParams);

        // Swiping in from the left edge opens the in-game menu.
        mEdgeSwipeZone = new View(this);
        mEdgeSwipeZone.setVisibility(View.GONE);
        mEdgeSwipeZone.setClickable(true);
        mEdgeSwipeZone.setOnTouchListener(createEdgeSwipeListener());
        final FrameLayout.LayoutParams edgeParams =
            new FrameLayout.LayoutParams(dp(20), FrameLayout.LayoutParams.MATCH_PARENT);
        edgeParams.gravity = Gravity.START;
        root.addView(mEdgeSwipeZone, edgeParams);

        // Keep the system back gesture from stealing the left edge on Android 10+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mEdgeSwipeZone.post(() -> mEdgeSwipeZone.setSystemGestureExclusionRects(
                java.util.Collections.singletonList(
                    new Rect(0, 0, mEdgeSwipeZone.getWidth(), mEdgeSwipeZone.getHeight()))));
        }

        mLibraryView = new LibraryView(this, new LibraryView.Listener() {
            @Override
            public void onGameSelected(GameInfo game) {
                // A join in progress boots the game itself; a manual start would race with it.
                if (mPendingJoinPeer != null) {
                    Toast.makeText(MainActivity.this, "LAN Play is syncing - the game will start automatically",
                                   Toast.LENGTH_SHORT)
                        .show();
                    return;
                }
                bootRomFile(new File(game.path));
            }

            @Override
            public void onCustomCover(GameInfo game) {
                pickCustomCover(game);
            }

            @Override
            public void onRemoveCover(GameInfo game) {
                removeCustomCover(game);
            }

            @Override
            public void onGameSettings(GameInfo game) {
                openGameSettings(game);
            }

            @Override
            public void onNetplayHost(GameInfo game) {
                startNetplayHostFor(game);
            }

            @Override
            public void onNetplayJoin(GameInfo game) {
                showNetplayJoinDialog(game);
            }

            @Override
            public void onNetplayAutoJoin(GameInfo game) {
                autoJoinNetplay(game);
            }

            @Override
            public void onRemotePlayHost(GameInfo game) {
                startRemotePlayHostFor(game);
            }

            @Override
            public void onRefresh() {
                refreshLibraryFromSource();
            }

            @Override
            public void onOpenSettings() {
                showSettings();
            }

            @Override
            public void onOpenRemotePlay() {
                startActivity(new Intent(MainActivity.this, RemotePlayViewerActivity.class));
            }

            @Override
            public void onExitApp() {
                exitApp();
            }
        });
        root.addView(mLibraryView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        mSetupView = new SetupView(this, new SetupView.Listener() {
            @Override
            public void onChooseFolder(int step) {
                chooseSetupFolder(step);
            }

            @Override
            public void onNext() {
                mSetupStep = Math.min(2, mSetupStep + 1);
                mSetupView.setStep(mSetupStep);
            }

            @Override
            public void onBack() {
                mSetupStep = Math.max(0, mSetupStep - 1);
                mSetupView.setStep(mSetupStep);
            }

            @Override
            public void onFinish() {
                finishSetup();
            }
        });
        mSetupView.setVisibility(View.GONE);
        root.addView(mSetupView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                             FrameLayout.LayoutParams.MATCH_PARENT));

        mMenuOverlay = buildMenuOverlay();
        root.addView(mMenuOverlay, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void showLibrary() {
        cancelTouchAutoHide();
        mPendingRemotePlayHost = false;
        if (RemotePlayHost.getInstance().isRunning())
            stopRemotePlay();
        stopNetplay();
        mLibraryView.setVisibility(View.VISIBLE);
        if (mSettingsView != null)
            mSettingsView.setVisibility(View.GONE);
        if (mSetupView != null)
            mSetupView.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.GONE);
        mEdgeSwipeZone.setVisibility(View.GONE);
        mMenuOverlay.setVisibility(View.GONE);
        if (mEditBar != null)
            mEditBar.setVisibility(View.GONE);
        if (mOsdContainer != null)
            mOsdContainer.setVisibility(View.GONE);
        mTouchControls.setEditMode(false);
        applyTouchSettings();
        refreshLibrary();
    }

    private void showSettings() {
        showSettings(false);
    }

    private void showSettings(boolean perGame) {
        showSettings(perGame, false);
    }

    private void showSettings(boolean perGame, boolean restoreScroll) {
        final int scrollPosition = (restoreScroll && mSettingsView != null) ?
                                       mSettingsView.getScrollPosition() : 0;
        if (mSettingsView != null && mSettingsView.getParent() == mRoot)
            mRoot.removeView(mSettingsView);

        mSettingsView = new SettingsView(this, new SettingsView.Listener() {
            @Override
            public void onClose() {
                if (mSettingsFromGame) {
                    finishInGameSettings();
                    return;
                }
                if (mGameSettingsId != null) {
                    final java.util.Map<String, String> values = Prefs.endOverrideSession();
                    GameSettingsStore.save(MainActivity.this, mGameSettingsId, values);
                    mGameSettingsId = null;
                }
                showLibrary();
            }

            @Override
            public void onOpenSetup() {
                showSetup();
            }

            @Override
            public void onCreateMemoryCard(int slot, String name) {
                createMemoryCard(slot, name);
            }

            @Override
            public void onImportMemoryCard(int slot) {
                importMemoryCard(slot);
            }

            @Override
            public void onEraseMemoryCard(int slot) {
                eraseMemoryCard(slot);
            }

            @Override
            public void onImportDriver() {
                importDriver();
            }

            @Override
            public void onSelectDriver() {
                selectDriver();
            }

            @Override
            public void onDeleteDriver() {
                deleteDriver();
            }

            @Override
            public void onSelectButtonSkin() {
                selectButtonSkin();
            }

            @Override
            public void onImportButtonSkin() {
                importButtonSkin();
            }

            @Override
            public void onDeleteButtonSkin() {
                deleteButtonSkin();
            }

            @Override
            public void onSelectBackground(boolean landscape) {
                selectBackground(landscape);
            }

            @Override
            public void onImportBackground() {
                importBackground();
            }

            @Override
            public void onDeleteBackground(boolean landscape) {
                deleteBackground(landscape);
            }

            @Override
            public void onResetRenderingSettings() {
                new AlertDialog.Builder(MainActivity.this)
                    .setTitle(R.string.reset_rendering)
                    .setMessage(R.string.reset_rendering_confirm)
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                        Prefs.resetRenderingSettings(MainActivity.this);
                        refreshSettingsView();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            }

            @Override
            public void onMapGamepad() {
                showGamepadMappingDialog();
            }

            @Override
            public void onAutoMapGamepad() {
                autoMapGamepad();
            }

            @Override
            public void onResetTouchMapping() {
                resetTouchMapping();
            }

            @Override
            public void onExtraButtonMapping() {
                beginMenuButtonCapture();
            }

        }, perGame);

        mRoot.addView(mSettingsView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                 FrameLayout.LayoutParams.MATCH_PARENT));
        mSettingsView.restoreScrollPosition(scrollPosition);
        mLibraryView.setVisibility(View.GONE);
        if (mSetupView != null)
            mSetupView.setVisibility(View.GONE);
        mMenuOverlay.setVisibility(View.GONE);
        if (mOsdContainer != null)
            mOsdContainer.setVisibility(View.GONE);
    }

    private void openGameSettings(GameInfo game) {
        if (mGameSettingsId != null)
            Prefs.endOverrideSession();

        mGameSettingsId = game.id;
        Prefs.beginOverrideSession(GameSettingsStore.load(this, game.id));
        showSettings(true);
    }

    private void showSetup() {
        mLibraryView.setVisibility(View.GONE);
        if (mSettingsView != null)
            mSettingsView.setVisibility(View.GONE);
        if (mOsdContainer != null)
            mOsdContainer.setVisibility(View.GONE);
        mSetupView.setVisibility(View.VISIBLE);
        mSetupStep = 0;
        mSetupView.setStep(0);
    }

    private void chooseSetupFolder(int step) {
        // The chosen folder is used as a plain path later, so the SAF grant is not enough:
        // the app also needs real storage access on the device.
        if (!hasStorageAccess()) {
            mPendingSetupStep = step;
            requestStorageAccess();
            return;
        }

        launchSetupFolderPicker(step);
    }

    private void launchSetupFolderPicker(int step) {
        final int request;
        switch (step) {
            case 0:
                request = REQUEST_SETUP_APP_FOLDER;
                break;
            case 1:
                request = REQUEST_SETUP_BIOS_FOLDER;
                break;
            case 2:
                request = REQUEST_SETUP_ARCADE_FOLDER;
                break;
            default:
                request = REQUEST_SETUP_PS1_FOLDER;
                break;
        }

        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, request);
    }

    private void finishSetup() {
        Prefs.setSetupCompleted(this, true);
        mSetupView.setVisibility(View.GONE);

        // The BIOS folder can be applied right away; the application folder takes effect
        // on the next launch (it is the data root passed to the native layer).
        final String biosFolder = Prefs.getBiosFolder(this);
        if (biosFolder != null && !biosFolder.isEmpty())
            nativeHandler().post(() -> NativeBridge.setBiosFolder(biosFolder));
        final String biosImage = Prefs.getBiosImageName(this);
        if (biosImage != null && !biosImage.isEmpty())
        {
            final int region = Prefs.getBiosImageRegion(this);
            nativeHandler().post(() -> NativeBridge.setBiosImage(region, biosImage));
        }

        Toast.makeText(this, R.string.setup_finished, Toast.LENGTH_LONG).show();
        final String appFolder = Prefs.getApplicationFolder(this);
        if (appFolder != null && !appFolder.isEmpty() && !appFolder.equals(getFilesDir().getAbsolutePath()))
            Toast.makeText(this, R.string.setup_app_folder_restart, Toast.LENGTH_LONG).show();
        showLibrary();
    }

    private void enterGame() {
        mLibraryView.setVisibility(View.GONE);
        if (mSettingsView != null)
            mSettingsView.setVisibility(View.GONE);
        applyOsdSettings();
        mTouchControls.setVisibility(View.VISIBLE);
        mEdgeSwipeZone.setVisibility(View.VISIBLE);
        mMenuOverlay.setVisibility(View.GONE);
        applyTouchSettings();
        restartTouchAutoHide();
    }

    /**
     * (Re)starts the idle timer that hides the touch overlay. The overlay comes back on the
     * next touch; the in-game menu and the editor do not keep it awake, since a gamepad user
     * never touches the screen. 0 seconds (Never) disables it.
     */
    private void restartTouchAutoHide() {
        mTouchHideHandler.removeCallbacks(mHideTouchControls);
        final int seconds = Prefs.getTouchAutoHideSeconds(this);
        if (seconds <= 0 || !sBooted)
            return;
        mTouchHideHandler.postDelayed(mHideTouchControls, seconds * 1000L);
    }

    private void cancelTouchAutoHide() {
        mTouchHideHandler.removeCallbacks(mHideTouchControls);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (mTouchControls != null && mTouchControls.getVisibility() != View.VISIBLE &&
                (mScreenEditor == null || mScreenEditor.getVisibility() != View.VISIBLE)) {
                Log.i(TAG, "Touch controls shown on touch");
                mTouchControls.setVisibility(View.VISIBLE);
            }
            restartTouchAutoHide();
        }
        return super.dispatchTouchEvent(event);
    }

    private void applyTouchSettings() {
        mTouchControls.setControlScale(Prefs.getTouchScale(this) / 100.0f);
        mTouchControls.setControlAlpha(Prefs.getTouchAlpha(this) / 100.0f);
        mTouchControls.setButtonSkinFolder(Prefs.getButtonSkinFolder(this));
        applyBackgroundImage();
    }

    /** Shows the selected background behind the touch overlay; reloads only on a change. */
    private void applyBackgroundImage() {
        if (mBackgroundView == null)
            return;
        mBackgroundView.setGameAspectRatio(currentGameAspectRatio());
        mBackgroundView.setGameCentered(isLandscape());
        final String name = Prefs.getBackgroundImage(this, isLandscape());
        final String cacheKey = (isLandscape() ? "landscape:" : "portrait:") + name;
        if (cacheKey.equals(mBackgroundName))
            return;
        mBackgroundName = cacheKey;
        mBackgroundView.setBackgroundBitmap(BackgroundStore.load(this, name));
    }

    /** Aspect the game image is fitted into, mirroring applyDisplayAspectRatio(). */
    private float currentGameAspectRatio() {
        final int index = isLandscape() ? Prefs.getAspectRatio(this) : 0;
        if (index == 2)
            return 0.0f;
        if (index == 1)
            return 16.0f / 9.0f;
        // The core widens a 4:3 image to 16:9 under the widescreen hack.
        return Boolean.parseBoolean(Prefs.getCoreSetting(this, "GPU", "WidescreenHack", "false")) ?
                   16.0f / 9.0f : 4.0f / 3.0f;
    }

    private void refreshLibrary() {
        final String romFolder = Prefs.getRomFolder(this);
        final String ps1Folder = Prefs.getPs1Folder(this);
        if ((romFolder == null || romFolder.isEmpty()) && (ps1Folder == null || ps1Folder.isEmpty())) {
            mLibraryView.setGames(Collections.emptyList());
            return;
        }

        nativeHandler().post(() -> {
            final List<GameInfo> games = new ArrayList<>();
            if (romFolder != null && !romFolder.isEmpty())
                addLibraryRecords(games, NativeBridge.getGameLibrary(romFolder));
            if (ps1Folder != null && !ps1Folder.isEmpty())
                addLibraryRecords(games, NativeBridge.getPS1Library(ps1Folder));
            runOnUiThread(() -> mLibraryView.setGames(games));
        });
    }

    private static void addLibraryRecords(List<GameInfo> games, String[] records) {
        if (records == null)
            return;

        for (String record : records) {
            final GameInfo game = GameInfo.parse(record);
            if (game != null)
                games.add(game);
        }
    }

    // --- Game lifecycle ---

    private void bootRomFile(File romFile) {
        // Runs on the UI thread: update the screen first, then boot on the native thread.
        enterGame();
        Toast.makeText(this, getString(R.string.status_booting, romFile.getName()), Toast.LENGTH_SHORT).show();

        nativeHandler().post(() -> {
            // Each game has its own touch layout, per orientation. PS1 discs are not in the
            // arcade database, so use the same ps1:<full path> identity as the library.
            String gameId = NativeBridge.getGameId(romFile.getAbsolutePath());
            if ((gameId == null || gameId.isEmpty()) && isDiscImagePath(romFile.getName()))
                gameId = "ps1:" + romFile.getAbsolutePath();
            final String resolvedGameId = gameId;

            // Per-game overrides shadow the global preferences for this boot.
            Prefs.loadOverrides(GameSettingsStore.load(this, resolvedGameId));
            runOnUiThread(() -> {
                sCurrentGameId = resolvedGameId;
                applyTouchLayout();
                // Per-game OSD settings are only loaded just above.
                applyOsdSettings();
            });

            applyNativePreferences();
            if (sBooted) {
                NativeBridge.stop();
                sBooted = false;
            }

            // If the process dies while the custom driver is starting, this marker
            // disables it on the next launch.
            final boolean usingCustomDriver =
                Prefs.getRenderer(this) == Prefs.RENDERER_VULKAN_CUSTOM && DriverStore.getSelected(this) != null;
            final File driverMarker = new File(DriverStore.activeMarkerPath(this));
            if (usingCustomDriver) {
                try {
                    //noinspection ResultOfMethodCallIgnored
                    driverMarker.getParentFile().mkdirs();
                    try (FileOutputStream output = new FileOutputStream(driverMarker)) {
                        output.write(Prefs.getCustomDriverFolder(this).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                } catch (IOException e) {
                    Log.w(TAG, "Could not write the custom driver marker", e);
                }
            }

            final boolean booted = NativeBridge.bootArcade(romFile.getAbsolutePath());
            sBooted = booted;
            if (usingCustomDriver) {
                // We're still alive, so the driver did not take the process down.
                //noinspection ResultOfMethodCallIgnored
                driverMarker.delete();
            }
            if (!booted) {
                final String error = NativeBridge.getLastError();
                Log.w(TAG, "Boot failed: " + error);
                Prefs.clearOverrides();
                mPendingNetplayHost = false;
                mPendingRemotePlayHost = false;
                final NetplayPeer joinPeer = mPendingJoinPeer;
                mPendingJoinPeer = null;
                runOnUiThread(() -> {
                    Toast.makeText(this, getString(R.string.status_boot_failed, error), Toast.LENGTH_LONG).show();
                    showLibrary();
                });
                if (joinPeer != null)
                    joinPeer.notifyGameBooted(false);
                return;
            }

            // Netplay actions that were queued until the game was running.
            Log.i(TAG, "boot finished: netplayHost=" + mPendingNetplayHost + " joinPeer=" + (mPendingJoinPeer != null));
            if (mPendingNetplayHost) {
                mPendingNetplayHost = false;
                runOnUiThread(this::startNetplayHostNow);
            }
            if (mPendingRemotePlayHost) {
                mPendingRemotePlayHost = false;
                runOnUiThread(this::startRemotePlay);
            }
            final NetplayPeer joinPeer = mPendingJoinPeer;
            if (joinPeer != null) {
                mPendingJoinPeer = null;
                joinPeer.notifyGameBooted(true);
            }

            // The game is running now; start the touch auto-hide timer even if nothing is touched.
            runOnUiThread(this::restartTouchAutoHide);
        });
    }

    private static boolean isDiscImagePath(String path) {
        final int dot = path.lastIndexOf('.');
        if (dot < 0)
            return false;

        final String extension = path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        return extension.equals("cue") || extension.equals("chd") || extension.equals("iso") ||
               extension.equals("pbp") || extension.equals("m3u");
    }

    private void exitGame() {
        mMenuOverlay.setVisibility(View.GONE);
        nativeHandler().post(() -> {
            NativeBridge.stop();
            sBooted = false;
            Prefs.clearOverrides();
            runOnUiThread(this::showLibrary);
        });
    }

    /** Closes the app; the native thread is stopped from onDestroy(). */
    private void exitApp() {
        // Do not show the game screen again if the activity is reopened before the queued
        // stop task has completed.
        sBooted = false;
        finishAndRemoveTask();
    }

    /** The application data root passed to the native layer. */
    private String getDataRoot() {
        final String appFolder = Prefs.getApplicationFolder(this);
        return (appFolder != null && !appFolder.isEmpty()) ? appFolder : getFilesDir().getAbsolutePath();
    }

    private void initializeNative() {
        final String dataRoot = getDataRoot();
        final boolean ok = NativeBridge.initWithAssets(dataRoot, new File(dataRoot, "resources").getAbsolutePath(),
                                                          getAssets());
        sInitialized = ok;
        if (ok) {
            applyNativePreferences();
        } else {
            final String error = NativeBridge.getLastError();
            runOnUiThread(() -> Toast.makeText(this, getString(R.string.status_init_failed, error),
                                              Toast.LENGTH_LONG).show());
        }
    }

    /** Applies the persisted settings to the native layer. Must run on the native thread. */
    private void applyNativePreferences() {
        NativeBridge.setRendererPreference(Prefs.getRenderer(this));
        applyCustomDriver();
        NativeBridge.setResolutionScale(Prefs.getResolutionScale(this));
        NativeBridge.setVolume(Prefs.getVolume(this));
        NativeBridge.setMuted(Prefs.getMuted(this));
        NativeBridge.setMemoryCardPaths(getMemoryCardPath(0), getMemoryCardPath(1));
        NativeBridge.setPadMode(Prefs.getPadMode(this));
        applyTouchPlayer();
        final String[] coreSettings = Prefs.getCoreSettingRecords(this);
        if (coreSettings.length > 0)
            NativeBridge.setCoreSettings(coreSettings);
        final String biosFolder = Prefs.getBiosFolder(this);
        if (biosFolder != null && !biosFolder.isEmpty())
            NativeBridge.setBiosFolder(biosFolder);
        final String biosImage = Prefs.getBiosImageName(this);
        if (biosImage != null && !biosImage.isEmpty())
            NativeBridge.setBiosImage(Prefs.getBiosImageRegion(this), biosImage);
        applyDisplayAspectRatio();
    }

    private void applyCustomDriver() {
        // A selected driver is used automatically by Vulkan; there is no separate mode.
        final boolean custom = Prefs.getRenderer(this) == Prefs.RENDERER_VULKAN;
        final DriverInfo driver = custom ? DriverStore.getSelected(this) : null;
        final boolean enabled = driver != null;
        final String driverDir =
            enabled ? new File(DriverStore.getDirectory(this), driver.folder).getAbsolutePath() : "";

        NativeBridge.setCustomDriver(enabled, driverDir, enabled ? driver.libraryName : "",
                                     getApplicationInfo().nativeLibraryDir, getCacheDir().getAbsolutePath(),
                                     enabled ? driver.name : "", enabled ? driver.version : "");
    }

    /** A marker left from the previous run means the custom driver crashed the app. */
    private void checkCustomDriverCrashMarker() {
        final File marker = new File(DriverStore.activeMarkerPath(this));
        if (!marker.isFile())
            return;

        //noinspection ResultOfMethodCallIgnored
        marker.delete();
        if (Prefs.getCustomDriverFolder(this) != null) {
            // Keep Vulkan selected; fall back to the system driver instead.
            Prefs.setCustomDriverFolder(this, null);
            Toast.makeText(this, R.string.custom_driver_crash, Toast.LENGTH_LONG).show();
        }
    }

    private void refreshSettingsView() {
        // Rebuilding the screen after a change (skin, background, driver, ...)
        // keeps the list where the user left it instead of jumping to the top.
        showSettings(mGameSettingsId != null, true);
    }

    private void importDriver() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_IMPORT_DRIVER);
    }

    private void selectDriver() {
        final List<DriverInfo> drivers = DriverStore.list(this);
        final String[] names = new String[drivers.size() + 1];
        names[0] = getString(R.string.system_driver);

        final String selected = Prefs.getCustomDriverFolder(this);
        int selectedIndex = 0;
        for (int i = 0; i < drivers.size(); i++) {
            names[i + 1] = drivers.get(i).displayName();
            if (drivers.get(i).folder.equals(selected))
                selectedIndex = i + 1;
        }

        new AlertDialog.Builder(this)
            .setTitle(R.string.select_driver)
            .setSingleChoiceItems(names, selectedIndex, (dialog, which) -> {
                Prefs.setCustomDriverFolder(this, which == 0 ? null : drivers.get(which - 1).folder);
                dialog.dismiss();
                refreshSettingsView();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void deleteDriver() {
        final DriverInfo driver = DriverStore.getSelected(this);
        if (driver == null)
            return;

        new AlertDialog.Builder(this)
            .setTitle(R.string.delete_driver)
            .setMessage(driver.displayName())
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                DriverStore.delete(this, driver);
                Toast.makeText(this, R.string.driver_deleted, Toast.LENGTH_SHORT).show();
                refreshSettingsView();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void importButtonSkin() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_IMPORT_BUTTON_SKIN);
    }

    private void selectButtonSkin() {
        final List<String> skins = ButtonSkinStore.list(this);
        final String[] names = new String[skins.size() + 1];
        names[0] = getString(R.string.button_skin_default);

        final String selected = Prefs.getButtonSkinFolder(this);
        int selectedIndex = 0;
        for (int i = 0; i < skins.size(); i++) {
            names[i + 1] = skins.get(i);
            if (skins.get(i).equals(selected))
                selectedIndex = i + 1;
        }

        new AlertDialog.Builder(this)
            .setTitle(R.string.select_button_skin)
            .setSingleChoiceItems(names, selectedIndex, (dialog, which) -> {
                final String folder = (which == 0) ? null : skins.get(which - 1);
                Prefs.setButtonSkinFolder(this, folder);
                mTouchControls.setButtonSkinFolder(folder);
                dialog.dismiss();
                refreshSettingsView();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void deleteButtonSkin() {
        final String skin = Prefs.getButtonSkinFolder(this);
        if (skin == null || skin.isEmpty())
            return;

        new AlertDialog.Builder(this)
            .setTitle(R.string.delete_button_skin)
            .setMessage(skin)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                ButtonSkinStore.delete(this, skin);
                mTouchControls.setButtonSkinFolder(null);
                Toast.makeText(this, R.string.button_skin_deleted, Toast.LENGTH_SHORT).show();
                refreshSettingsView();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void importBackground() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        startActivityForResult(intent, REQUEST_IMPORT_BACKGROUND);
    }

    private void selectBackground(boolean landscape) {
        final List<String> backgrounds = BackgroundStore.list(this);
        final String[] names = new String[backgrounds.size() + 1];
        names[0] = getString(R.string.background_none);

        final String selected = Prefs.getBackgroundImage(this, landscape);
        int selectedIndex = 0;
        for (int i = 0; i < backgrounds.size(); i++) {
            names[i + 1] = backgrounds.get(i);
            if (backgrounds.get(i).equals(selected))
                selectedIndex = i + 1;
        }

        new AlertDialog.Builder(this)
            .setTitle(landscape ? R.string.select_background_landscape :
                                  R.string.select_background_portrait)
            .setSingleChoiceItems(names, selectedIndex, (dialog, which) -> {
                Prefs.setBackgroundImage(this, landscape,
                                         which == 0 ? null : backgrounds.get(which - 1));
                applyBackgroundImage();
                dialog.dismiss();
                refreshSettingsView();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void deleteBackground(boolean landscape) {
        final String background = Prefs.getBackgroundImage(this, landscape);
        if (background == null || background.isEmpty())
            return;

        new AlertDialog.Builder(this)
            .setTitle(landscape ? R.string.delete_background_landscape :
                                  R.string.delete_background_portrait)
            .setMessage(background)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                BackgroundStore.delete(this, background);
                applyBackgroundImage();
                Toast.makeText(this, R.string.background_deleted, Toast.LENGTH_SHORT).show();
                refreshSettingsView();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private static synchronized Handler nativeHandler() {
        if (sNativeHandler == null) {
            sNativeThread = new HandlerThread("NativeBridge");
            sNativeThread.start();
            sNativeHandler = new Handler(sNativeThread.getLooper());
        }
        return sNativeHandler;
    }

    // --- In-game menu ---

    private FrameLayout buildMenuOverlay() {
        final FrameLayout root = new FrameLayout(this);
        root.setVisibility(View.GONE);

        // Dimmed background; tapping it closes the menu.
        mMenuScrim = new View(this);
        mMenuScrim.setBackgroundColor(0xB3000000);
        mMenuScrim.setClickable(true);
        mMenuScrim.setOnClickListener(v -> closeMenu());
        root.addView(mMenuScrim, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                              FrameLayout.LayoutParams.MATCH_PARENT));

        // Left drawer.
        mMenuPanel = new LinearLayout(this);
        mMenuPanel.setOrientation(LinearLayout.VERTICAL);
        mMenuPanel.setBackgroundColor(0xFF171A21);
        mMenuPanel.setPadding(dp(20), dp(24), dp(20), dp(24));
        final FrameLayout.LayoutParams panelParams =
            new FrameLayout.LayoutParams(dp(320), FrameLayout.LayoutParams.MATCH_PARENT);
        panelParams.gravity = Gravity.START;
        root.addView(mMenuPanel, panelParams);

        final ScrollView scroll = new ScrollView(this);
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.START);
        scroll.addView(content);
        mMenuPanel.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        final TextView title = Ui.text(this, getString(R.string.menu_title), 26.0f, Ui.TEXT, true);
        content.addView(title);

        mMenuStatusView = Ui.text(this, "", 14.0f, Ui.PRIMARY, false);
        mMenuStatusView.setPadding(0, dp(8), 0, dp(8));
        content.addView(mMenuStatusView);

        addMenuAction(content, R.string.menu_resume, true, v -> closeMenu());
        addMenuAction(content, R.string.menu_save_state, false, v -> saveState());
        addMenuAction(content, R.string.menu_load_state, false, v -> loadState());
        addMenuAction(content, R.string.menu_edit_controls, false, v -> startEditingControls());
        addMenuAction(content, R.string.menu_edit_screen, false, v -> startEditingScreen());
        mSettingsMenuButton = addMenuAction(content, R.string.menu_settings, false, v -> openInGameSettings());
        updateSettingsMenuButton();
        mHapticsButton = addMenuAction(content, R.string.menu_haptics_on, false, v -> toggleHaptics());
        updateHapticsButton();
        mOsdButton = addMenuAction(content, R.string.menu_osd_on, false, v -> toggleOsd());
        updateOsdButton();
        mStickAsDpadButton = addMenuAction(content, R.string.stick_as_dpad_off, false, v -> toggleStickAsDpad());
        updateStickAsDpadButton();
        mPlayAsP2Button = addMenuAction(content, R.string.menu_play_as_p2_off, false, v -> togglePlayAsP2());
        updatePlayAsP2Button();

        final LinearLayout touchSizeRow = new LinearLayout(this);
        touchSizeRow.setOrientation(LinearLayout.HORIZONTAL);
        touchSizeRow.setGravity(Gravity.CENTER_VERTICAL);
        touchSizeRow.setPadding(0, dp(8), 0, 0);
        final TextView touchSizeDown = makePill("-", false);
        touchSizeDown.setPadding(dp(20), dp(10), dp(20), dp(10));
        touchSizeDown.setOnClickListener(v -> adjustTouchSize(-10));
        touchSizeRow.addView(touchSizeDown);
        mTouchSizeView = Ui.text(this, "", 16.0f, Ui.TEXT, true);
        mTouchSizeView.setGravity(Gravity.CENTER);
        mTouchSizeView.setMinWidth(dp(160));
        touchSizeRow.addView(mTouchSizeView);
        final TextView touchSizeUp = makePill("+", false);
        touchSizeUp.setPadding(dp(20), dp(10), dp(20), dp(10));
        touchSizeUp.setOnClickListener(v -> adjustTouchSize(10));
        touchSizeRow.addView(touchSizeUp);
        content.addView(touchSizeRow);
        updateTouchSizeView();
        mRemotePlayButton = addMenuAction(content, R.string.menu_remote_play_off, false, v -> toggleRemotePlay());
        mRemotePlayInfoView = Ui.text(this, "", 12.0f, Ui.TEXT_SECONDARY, false);
        mRemotePlayInfoView.setPadding(0, dp(4), 0, dp(4));
        mRemotePlayInfoView.setVisibility(View.GONE);
        content.addView(mRemotePlayInfoView);
        mRemotePlaySizeButton = addMenuAction(content, R.string.menu_stream_size_1280, false,
                                              v -> cycleRemotePlaySize());
        updateRemotePlaySizeButton();
        updateRemotePlayButton();

        mNetplayInfoView = Ui.text(this, "", 12.0f, Ui.TEXT_SECONDARY, false);
        mNetplayInfoView.setPadding(0, dp(4), 0, dp(4));
        mNetplayInfoView.setVisibility(View.GONE);
        content.addView(mNetplayInfoView);
        addMenuTextAction(content, "LAN Play Host",
                          v -> runWithLocalNetworkPermission(this::startNetplayHostNow));
        addMenuTextAction(content, "LAN Play Stop", v -> stopNetplay());

        final TextView controllerTitle = Ui.text(this, getString(R.string.menu_controller), 13.0f, Ui.TEXT_SECONDARY,
                                                 true);
        controllerTitle.setPadding(0, dp(16), 0, 0);
        content.addView(controllerTitle);
        mControllerDrumButton =
            addMenuAction(content, R.string.controller_drum, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_DRUM));
        mControllerStickButton =
            addMenuAction(content, R.string.controller_stick, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_STICK));
        mControllerTwinStickButton =
            addMenuAction(content, R.string.controller_twin_stick, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_TWIN_STICK));
        mControllerDpadButton =
            addMenuAction(content, R.string.controller_dpad, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_DPAD));
        mControllerDanceButton =
            addMenuAction(content, R.string.controller_dance_pad, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_DANCE_PAD));
        mControllerLightgunButton =
            addMenuAction(content, R.string.controller_lightgun, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_LIGHTGUN));
        // The light gun options belong directly under the light gun preset.
        mLightgunHoldButton =
            addMenuAction(content, R.string.lightgun_long_press_hold, false, v -> toggleLightgunHold());
        mLightgunLatchButton =
            addMenuAction(content, R.string.lightgun_long_press, false, v -> toggleLightgunLatch());
        mLightgunBottomReloadButton =
            addMenuAction(content, R.string.lightgun_bottom_reload, false, v -> toggleLightgunBottomReload());
        updateLightgunButtons();
        mControllerWheelButton =
            addMenuAction(content, R.string.controller_wheel, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_WHEEL));
        mControllerDsButton =
            addMenuAction(content, R.string.controller_ds, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_DUALSHOCK));
        mPadModeAutoButton = addMenuAction(content, R.string.pad_mode_auto, false, v -> setPadMode(Prefs.PAD_MODE_AUTO));
        mPadModeDigitalButton =
            addMenuAction(content, R.string.pad_mode_digital, false, v -> setPadMode(Prefs.PAD_MODE_DIGITAL));
        mPadModeAnalogButton =
            addMenuAction(content, R.string.pad_mode_analog, false, v -> setPadMode(Prefs.PAD_MODE_ANALOG));
        updatePadModeButtons();
        mControllerCustomButton =
            addMenuAction(content, R.string.controller_custom, false, v -> setControllerPreset(TouchControlsView.CONTROLLER_CUSTOM));

        final LinearLayout volumeRow = new LinearLayout(this);
        volumeRow.setOrientation(LinearLayout.HORIZONTAL);
        volumeRow.setGravity(Gravity.CENTER_VERTICAL);
        volumeRow.setPadding(0, dp(8), 0, 0);
        final TextView volumeDown = makePill("-", false);
        volumeDown.setPadding(dp(20), dp(10), dp(20), dp(10));
        volumeDown.setOnClickListener(v -> adjustVolume(-10));
        volumeRow.addView(volumeDown);
        mVolumeView = Ui.text(this, "", 16.0f, Ui.TEXT, true);
        mVolumeView.setGravity(Gravity.CENTER);
        mVolumeView.setMinWidth(dp(120));
        volumeRow.addView(mVolumeView);
        final TextView volumeUp = makePill("+", false);
        volumeUp.setPadding(dp(20), dp(10), dp(20), dp(10));
        volumeUp.setOnClickListener(v -> adjustVolume(10));
        volumeRow.addView(volumeUp);
        content.addView(volumeRow);

        mMuteButton = makePill("", false);
        mMuteButton.setMinWidth(dp(240));
        mMuteButton.setOnClickListener(v -> toggleMute());
        final LinearLayout.LayoutParams muteParams =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        muteParams.topMargin = dp(8);
        content.addView(mMuteButton, muteParams);

        addMenuAction(content, R.string.menu_exit_game, false, v -> exitGame());
        addMenuAction(content, R.string.menu_exit_app, false, v -> exitApp());

        updateVolumeViews();
        return root;
    }

    private TextView addMenuAction(LinearLayout parent, int textRes, boolean primary,
                                   View.OnClickListener listener) {
        final TextView button = makePill(getString(textRes), primary);
        button.setMinWidth(dp(240));
        button.setOnClickListener(listener);
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        parent.addView(button, params);
        return button;
    }

    /** LAN Play and Remote Play own every input on this device, so settings are locked then. */
    private boolean isSessionActiveForSettings() {
        return RemotePlayHost.getInstance().isRunning() || mNetplayPeer != null || mPendingJoinPeer != null;
    }

    private void updateSettingsMenuButton() {
        if (mSettingsMenuButton != null)
            setSubOptionEnabled(mSettingsMenuButton, !isSessionActiveForSettings());
    }

    /** Opens this game's settings while the game stays paused behind them. */
    private void openInGameSettings() {
        if (isSessionActiveForSettings() || sCurrentGameId == null)
            return;

        if (mGameSettingsId != null)
            Prefs.endOverrideSession();
        mGameSettingsId = sCurrentGameId;
        Prefs.beginOverrideSession(GameSettingsStore.load(this, sCurrentGameId));
        mSettingsFromGame = true;
        showSettings(true);
    }

    /** Ends an in-game settings session: saves, reloads the game's values and resumes. */
    private void finishInGameSettings() {
        java.util.Map<String, String> values = null;
        if (mGameSettingsId != null) {
            values = Prefs.endOverrideSession();
            GameSettingsStore.save(this, mGameSettingsId, values);
            mGameSettingsId = null;
        }
        mSettingsFromGame = false;
        if (values != null)
            Prefs.loadOverrides(values);

        if (mSettingsView != null)
            mSettingsView.setVisibility(View.GONE);
        nativeHandler().post(() -> applyNativePreferences());
        applyTouchLayout();
        applyTouchSettings();
        applyOsdSettings();
        applyDisplayAspectRatio();
        applyDisplayAlignment();

        mTouchControls.setVisibility(View.VISIBLE);
        if (sBooted)
            mEdgeSwipeZone.setVisibility(View.VISIBLE);
        nativeHandler().post(() -> NativeBridge.setPaused(false));
        restartTouchAutoHide();
    }

    private void openMenu() {
        if (mMenuOverlay.getVisibility() == View.VISIBLE)
            return;

        mTouchControls.releaseAll();
        NativeBridge.releaseAllInputs();
        mVolume = Prefs.getVolume(this);
        mMuted = Prefs.getMuted(this);
        mMenuStatusView.setText("");
        updateSettingsMenuButton();
        updateVolumeViews();
        mEdgeSwipeZone.setVisibility(View.GONE);
        showMenuDrawer(true);
        nativeHandler().post(() -> NativeBridge.setPaused(true));
    }

    private void closeMenu() {
        if (mMenuOverlay.getVisibility() != View.VISIBLE)
            return;

        showMenuDrawer(false);
        if (sBooted)
            mEdgeSwipeZone.setVisibility(View.VISIBLE);
        nativeHandler().post(() -> NativeBridge.setPaused(false));
        restartTouchAutoHide();
    }

    /** Slides the menu drawer in from the left, or out again. */
    private void showMenuDrawer(boolean show) {
        final int panelWidth = mMenuPanel.getWidth() > 0 ? mMenuPanel.getWidth() : dp(320);
        if (show) {
            mMenuOverlay.setVisibility(View.VISIBLE);
            mMenuPanel.setTranslationX(-panelWidth);
            mMenuScrim.setAlpha(0.0f);
            mMenuPanel.animate().translationX(0.0f).setDuration(200).start();
            mMenuScrim.animate().alpha(1.0f).setDuration(200).start();
        } else {
            mMenuPanel.animate()
                .translationX(-panelWidth)
                .setDuration(180)
                .withEndAction(() -> mMenuOverlay.setVisibility(View.GONE))
                .start();
            mMenuScrim.animate().alpha(0.0f).setDuration(180).start();
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private View.OnTouchListener createEdgeSwipeListener() {
        return new View.OnTouchListener() {
            private float mStartX;
            private float mStartY;
            private boolean mTriggered;

            @Override
            public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        mStartX = event.getRawX();
                        mStartY = event.getRawY();
                        mTriggered = false;
                        return true;

                    case MotionEvent.ACTION_MOVE:
                    {
                        if (mTriggered)
                            return true;

                        final float dx = event.getRawX() - mStartX;
                        final float dy = event.getRawY() - mStartY;
                        if (dx > dp(32) && dx > Math.abs(dy) * 1.5f) {
                            mTriggered = true;
                            openMenu();
                        }
                        return true;
                    }

                    default:
                        return true;
                }
            }
        };
    }

    private void saveState() {
        nativeHandler().post(() -> {
            final boolean ok = NativeBridge.saveState(QUICK_STATE_SLOT);
            final String error = ok ? null : NativeBridge.getLastError();
            runOnUiThread(() -> mMenuStatusView.setText(
                            ok ? getString(R.string.state_saved) : getString(R.string.state_save_failed, error)));
        });
    }

    private void loadState() {
        nativeHandler().post(() -> {
            final boolean ok = NativeBridge.loadState(QUICK_STATE_SLOT);
            final String error = ok ? null : NativeBridge.getLastError();
            runOnUiThread(() -> mMenuStatusView.setText(
                            ok ? getString(R.string.state_loaded) : getString(R.string.state_load_failed, error)));
        });
    }

    private void adjustVolume(int delta) {
        mVolume = Math.max(0, Math.min(200, mVolume + delta));
        mMuted = false;
        final int volume = mVolume;
        Prefs.setVolume(this, volume);
        Prefs.recordGameSettingValue(this, sCurrentGameId, "volume", Integer.toString(volume));
        Prefs.setMuted(this, false);
        Prefs.recordGameSettingValue(this, sCurrentGameId, "muted", Boolean.toString(false));
        nativeHandler().post(() -> NativeBridge.setVolume(volume));
        updateVolumeViews();
    }

    private void toggleMute() {
        mMuted = !mMuted;
        final boolean muted = mMuted;
        Prefs.setMuted(this, muted);
        Prefs.recordGameSettingValue(this, sCurrentGameId, "muted", Boolean.toString(muted));
        nativeHandler().post(() -> NativeBridge.setMuted(muted));
        updateVolumeViews();
    }

    private void updateVolumeViews() {
        mVolumeView.setText(getString(R.string.menu_volume, mVolume));
        mMuteButton.setText(mMuted ? R.string.menu_unmute : R.string.menu_mute);
    }

    // --- Touch control layout editor ---

    @SuppressLint("ClickableViewAccessibility")
    private LinearLayout buildEditBar() {
        final LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xE6171A21);
        bar.setPadding(dp(12), dp(6), dp(12), dp(6));

        // The bar can be dragged out of the way so it never blocks a control.
        final View.OnTouchListener dragListener = createEditBarDragListener();
        final TextView handle = Ui.text(this, "\u2261", 16.0f, Ui.TEXT_SECONDARY, true);
        handle.setPadding(dp(8), dp(4), dp(8), dp(4));
        handle.setOnTouchListener(dragListener);
        bar.setOnTouchListener(dragListener);

        // Row 1: handle, selected control, hide/show, done.
        final LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        row1.addView(handle);

        mEditSizeLabel = Ui.text(this, "", 13.0f, Ui.TEXT, true);
        mEditSizeLabel.setSingleLine(true);
        mEditSizeLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row1.addView(mEditSizeLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        mEditVisibilityButton = editBarButton(getString(R.string.edit_hide), false, v -> toggleEditingVisibility());
        row1.addView(mEditVisibilityButton, editBarParams());
        mEditMapButton = editBarButton(getString(R.string.edit_map), false, v -> toggleMappingMode());
        row1.addView(mEditMapButton, editBarParams());
        row1.addView(editBarButton(getString(R.string.done), true, v -> finishEditingControls()), editBarParams());
        bar.addView(row1, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                       LinearLayout.LayoutParams.WRAP_CONTENT));

        // Row 2: size and opacity.
        final LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        row2.addView(Ui.text(this, getString(R.string.edit_size), 12.0f, Ui.TEXT_SECONDARY, true), editBarParams());
        row2.addView(editBarButton("-", false, v -> adjustEditingScale(-0.1f)), editBarParams());
        row2.addView(editBarButton("+", false, v -> adjustEditingScale(0.1f)), editBarParams());
        row2.addView(Ui.text(this, getString(R.string.edit_opacity), 12.0f, Ui.TEXT_SECONDARY, true),
                     editBarParams());
        row2.addView(editBarButton("-", false, v -> adjustEditingAlpha(-0.1f)), editBarParams());
        row2.addView(editBarButton("+", false, v -> adjustEditingAlpha(0.1f)), editBarParams());
        bar.addView(row2, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                       LinearLayout.LayoutParams.WRAP_CONTENT));

        // Row 3: reserved margin around the control (overlapping margins press both).
        final LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        row3.addView(Ui.text(this, getString(R.string.edit_margin), 12.0f, Ui.TEXT_SECONDARY, true),
                     editBarParams());
        row3.addView(editBarButton("-", false, v -> adjustEditingMargin(-0.1f)), editBarParams());
        row3.addView(editBarButton("+", false, v -> adjustEditingMargin(0.1f)), editBarParams());
        row3.addView(editBarButton(getString(R.string.edit_reset), false, v -> resetEditingControls()),
                     editBarParams());
        bar.addView(row3, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                       LinearLayout.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    @SuppressLint("ClickableViewAccessibility")
    private View.OnTouchListener createEditBarDragListener() {
        return new View.OnTouchListener() {
            private float mStartY;
            private float mStartTranslationY;

            @Override
            public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        mStartY = event.getRawY();
                        mStartTranslationY = mEditBar.getTranslationY();
                        return true;

                    case MotionEvent.ACTION_MOVE:
                    {
                        // Only vertical movement matters: the bar spans the screen width.
                        final float minY = -Math.max(0, mEditBar.getTop());
                        final float y = mStartTranslationY + (event.getRawY() - mStartY);
                        mEditBar.setTranslationY(Math.max(minY, Math.min(0.0f, y)));
                        return true;
                    }

                    default:
                        return false;
                }
            }
        };
    }

    private TextView editBarButton(String text, boolean primary, View.OnClickListener listener) {
        final TextView button = makePill(text, primary);
        button.setTextSize(13.0f);
        button.setPadding(dp(14), dp(6), dp(14), dp(6));
        button.setOnClickListener(listener);
        return button;
    }

    private LinearLayout.LayoutParams editBarParams() {
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.leftMargin = dp(6);
        return params;
    }

    private void startEditingControls() {
        mMenuOverlay.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.VISIBLE);
        // Only the controls of the current controller preset are editable.
        mTouchControls.setEditPreset(Prefs.getControllerPreset(this, sCurrentGameId));
        mTouchControls.setMappingMode(false);
        stylePresetButton(mEditMapButton, false);
        mTouchControls.setEditMode(true);
        mEditBar.setVisibility(View.VISIBLE);
        updateEditSizeLabel();
    }

    private void finishEditingControls() {
        Prefs.setTouchLayout(this, sCurrentGameId, isLandscape(), mTouchControls.serializeLayout());
        mTouchControls.setEditMode(false);
        mEditBar.setVisibility(View.GONE);

        // Return to the still-paused in-game menu.
        openMenu();
    }

    private void resetEditingControls() {
        mTouchControls.resetLayout();
        // resetLayout() makes every control visible again; restore the selected
        // preset so the layout does not turn into an all-controls custom layout.
        final int preset = Prefs.getControllerPreset(this, sCurrentGameId);
        if (preset >= 0)
            mTouchControls.applyControllerPreset(preset);
        updateEditSizeLabel();
    }

    // --- Screen layout editor ---

    @SuppressLint("ClickableViewAccessibility")
    private LinearLayout buildScreenEditBar() {
        final LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(Ui.rounded(this, 0xE6171A21, 16.0f));
        bar.setPadding(dp(10), dp(6), dp(10), dp(6));

        final View.OnTouchListener dragListener = createScreenEditBarDragListener();
        final TextView handle = Ui.text(this, "\u2261", 16.0f, Ui.TEXT_SECONDARY, true);
        handle.setPadding(dp(8), dp(4), dp(8), dp(4));
        handle.setOnTouchListener(dragListener);
        bar.setOnTouchListener(dragListener);
        bar.addView(handle);

        mScreenMoveButton = editBarButton(getString(R.string.edit_screen_move), false, v -> {
            mScreenEditor.setMode(ScreenEditView.MODE_MOVE);
            updateScreenEditModeButtons();
        });
        bar.addView(mScreenMoveButton, editBarParams());
        mScreenSizeButton = editBarButton(getString(R.string.edit_screen_size), false, v -> {
            mScreenEditor.setMode(ScreenEditView.MODE_SIZE);
            updateScreenEditModeButtons();
        });
        bar.addView(mScreenSizeButton, editBarParams());
        bar.addView(editBarButton(getString(R.string.edit_reset), false, v -> resetEditingScreen()),
                    editBarParams());
        bar.addView(editBarButton(getString(R.string.done), true, v -> finishEditingScreen()),
                    editBarParams());
        return bar;
    }

    @SuppressLint("ClickableViewAccessibility")
    private View.OnTouchListener createScreenEditBarDragListener() {
        return new View.OnTouchListener() {
            private float mStartX;
            private float mStartY;
            private float mStartTranslationX;
            private float mStartTranslationY;

            @Override
            public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        mStartX = event.getRawX();
                        mStartY = event.getRawY();
                        mStartTranslationX = mScreenEditBar.getTranslationX();
                        mStartTranslationY = mScreenEditBar.getTranslationY();
                        return true;

                    case MotionEvent.ACTION_MOVE: {
                        final float minX = -mScreenEditBar.getLeft();
                        final float maxX = Math.max(minX,
                                                    mRoot.getWidth() - mScreenEditBar.getLeft() -
                                                        mScreenEditBar.getWidth());
                        final float minY = -mScreenEditBar.getTop();
                        final float maxY = Math.max(minY,
                                                    mRoot.getHeight() - mScreenEditBar.getTop() -
                                                        mScreenEditBar.getHeight());
                        mScreenEditBar.setTranslationX(
                            Math.max(minX, Math.min(maxX, mStartTranslationX + (event.getRawX() - mStartX))));
                        mScreenEditBar.setTranslationY(
                            Math.max(minY, Math.min(maxY, mStartTranslationY + (event.getRawY() - mStartY))));
                        return true;
                    }

                    default:
                        return false;
                }
            }
        };
    }

    private void startEditingScreen() {
        if (mRoot.getWidth() == 0 || mRoot.getHeight() == 0)
            return;

        mMenuOverlay.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.INVISIBLE);
        mEdgeSwipeZone.setVisibility(View.GONE);

        final float[] saved = Prefs.getScreenRect(this, sCurrentGameId, isLandscape());
        final RectF start = (saved != null) ? normalizedScreenRect(saved) : fittedScreenRect();
        mScreenEditDirty = false;
        mScreenEditCleared = false;
        mScreenEditor.setMode(ScreenEditView.MODE_MOVE);
        updateScreenEditModeButtons();
        mScreenEditor.setRect(start);
        mScreenEditBar.setTranslationX(0.0f);
        mScreenEditBar.setTranslationY(0.0f);
        mScreenEditor.setVisibility(View.VISIBLE);
        mScreenEditBar.setVisibility(View.VISIBLE);
        applyScreenRectNow(start);
    }

    private void finishEditingScreen() {
        if (mScreenEditCleared) {
            Prefs.setScreenRect(this, sCurrentGameId, isLandscape(), null);
            setSurfaceFrame(null);
            mBackgroundView.setGameRect(null);
            applyDisplayAspectRatio();
        } else if (mScreenEditDirty) {
            Prefs.setScreenRect(this, sCurrentGameId, isLandscape(),
                                screenRectNormalized(mScreenEditor.getRect()));
        }
        mScreenEditor.setVisibility(View.GONE);
        mScreenEditBar.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.VISIBLE);

        // Return to the still-paused in-game menu.
        openMenu();
    }

    private void resetEditingScreen() {
        final RectF fitted = fittedScreenRect();
        mScreenEditor.setRect(fitted);
        mScreenEditCleared = true;
        mScreenEditDirty = false;
        applyScreenRectNow(fitted);
    }

    private void updateScreenEditModeButtons() {
        stylePresetButton(mScreenMoveButton, mScreenEditor.getMode() == ScreenEditView.MODE_MOVE);
        stylePresetButton(mScreenSizeButton, mScreenEditor.getMode() == ScreenEditView.MODE_SIZE);
    }

    /** Applies a saved custom rectangle for this game/orientation, if there is one. */
    private void applyCustomScreenRect() {
        if (mSurfaceView == null)
            return;
        final float[] saved = Prefs.getScreenRect(this, sCurrentGameId, isLandscape());
        if (saved == null) {
            setSurfaceFrame(null);
            if (mBackgroundView != null)
                mBackgroundView.setGameRect(null);
            applyDisplayAspectRatio();
        } else if (mRoot.getWidth() > 0 && mRoot.getHeight() > 0) {
            applyScreenRectNow(normalizedScreenRect(saved));
        }
    }

    /** Shows a game rectangle (pixels): sizes the surface to it and stretches to fill it. */
    private void applyScreenRectNow(RectF pixelRect) {
        setSurfaceFrame(pixelRect);
        if (mBackgroundView != null)
            mBackgroundView.setGameRect(pixelRect);
        mScreenRectAppliedWidth = mRoot.getWidth();
        mScreenRectAppliedHeight = mRoot.getHeight();
        nativeHandler().post(() -> NativeBridge.setDisplayAspectRatio(2));
    }

    /**
     * Re-applies the screen rectangle after the window settled at a new size, e.g. after a
     * rotation: the saved normalized rectangle is relative to the window, so the pixel
     * rectangle must be recomputed for the new dimensions. Without this, rotating back
     * would keep a rectangle computed for the other orientation and stretch the image.
     */
    private void reapplyScreenRectIfNeeded() {
        if (mSurfaceView == null || mScreenEditor == null)
            return;
        if (mRoot.getWidth() == 0 || mRoot.getHeight() == 0)
            return;
        if (mRoot.getWidth() == mScreenRectAppliedWidth && mRoot.getHeight() == mScreenRectAppliedHeight)
            return;

        if (mScreenEditor.getVisibility() == View.VISIBLE) {
            // Scale the rectangle being edited along with the window, so an orientation
            // change mid-session keeps the edited proportions.
            if (mScreenRectAppliedWidth > 0 && mScreenRectAppliedHeight > 0) {
                final RectF old = mScreenEditor.getRect();
                final float scaleX = mRoot.getWidth() / (float) mScreenRectAppliedWidth;
                final float scaleY = mRoot.getHeight() / (float) mScreenRectAppliedHeight;
                final RectF scaled = new RectF(old.left * scaleX, old.top * scaleY, old.right * scaleX,
                                               old.bottom * scaleY);
                mScreenEditor.setRect(scaled);
                applyScreenRectNow(scaled);
            }
            return;
        }

        if (Prefs.getScreenRect(this, sCurrentGameId, isLandscape()) != null)
            applyCustomScreenRect();
    }

    private void setSurfaceFrame(RectF pixelRect) {
        final FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) mSurfaceView.getLayoutParams();
        if (pixelRect == null) {
            params.width = FrameLayout.LayoutParams.MATCH_PARENT;
            params.height = FrameLayout.LayoutParams.MATCH_PARENT;
            params.leftMargin = 0;
            params.topMargin = 0;
        } else {
            params.width = Math.max(1, Math.round(pixelRect.width()));
            params.height = Math.max(1, Math.round(pixelRect.height()));
            params.leftMargin = Math.round(pixelRect.left);
            params.topMargin = Math.round(pixelRect.top);
        }
        params.gravity = Gravity.TOP | Gravity.START;
        mSurfaceView.setLayoutParams(params);
    }

    /** The default fitted game rectangle in pixels (centred landscape, top in portrait). */
    private RectF fittedScreenRect() {
        final float width = mRoot.getWidth();
        final float height = mRoot.getHeight();
        final RectF rect = new RectF(0.0f, 0.0f, width, height);
        final float aspect = currentGameAspectRatio();
        if (aspect <= 0.0f || width == 0.0f || height == 0.0f)
            return rect;

        final float viewAspect = width / height;
        final float gameWidth = (viewAspect > aspect) ? height * aspect : width;
        final float gameHeight = (viewAspect > aspect) ? height : width / aspect;
        if (isLandscape()) {
            rect.set((width - gameWidth) * 0.5f, (height - gameHeight) * 0.5f,
                     (width + gameWidth) * 0.5f, (height + gameHeight) * 0.5f);
        } else {
            rect.set(0.0f, 0.0f, gameWidth, gameHeight);
        }
        return rect;
    }

    private RectF normalizedScreenRect(float[] normalized) {
        return new RectF(normalized[0] * mRoot.getWidth(), normalized[1] * mRoot.getHeight(),
                         (normalized[0] + normalized[2]) * mRoot.getWidth(),
                         (normalized[1] + normalized[3]) * mRoot.getHeight());
    }

    private float[] screenRectNormalized(RectF pixelRect) {
        return new float[]{pixelRect.left / mRoot.getWidth(), pixelRect.top / mRoot.getHeight(),
                           pixelRect.width() / mRoot.getWidth(), pixelRect.height() / mRoot.getHeight()};
    }

    private void adjustEditingScale(float delta) {
        mTouchControls.adjustSelectedScale(delta);
        updateEditSizeLabel();
    }

    private void adjustEditingAlpha(float delta) {
        final int button = mTouchControls.getSelectedButton();
        if (button < 0)
            return;
        mTouchControls.adjustControlAlpha(button, delta);
        updateEditSizeLabel();
    }

    private void adjustEditingMargin(float delta) {
        final int button = mTouchControls.getSelectedButton();
        if (button < 0)
            return;
        mTouchControls.adjustControlMargin(button, delta);
        updateEditSizeLabel();
    }

    private void toggleEditingVisibility() {
        final int button = mTouchControls.getSelectedButton();
        if (button < 0)
            return;
        mTouchControls.setControlVisible(button, !mTouchControls.isControlVisible(button));
        // Visibility is stored in the saved layout; the controller type stays selected,
        // like it does when a control is moved or resized.
        updateControllerButtons();
        updateEditSizeLabel();
    }

    private void updateEditSizeLabel() {
        final int button = mTouchControls.getSelectedButton();
        if (button < 0) {
            mEditSizeLabel.setText(R.string.edit_select_hint);
            mEditVisibilityButton.setEnabled(false);
            return;
        }

        mEditSizeLabel.setText(getString(R.string.edit_size_label, TouchControlsView.controlName(button),
                                        Math.round(mTouchControls.getSelectedScale() * 100.0f),
                                        Math.round(mTouchControls.getControlAlpha(button) * 100.0f),
                                        Math.round(mTouchControls.getControlMargin(button) * 100.0f)));
        mEditVisibilityButton.setEnabled(true);
        mEditVisibilityButton.setText(mTouchControls.isControlVisible(button) ? R.string.edit_hide :
                                                                                R.string.edit_show);
    }

    private void toggleMappingMode() {
        final boolean enable = !mTouchControls.isMappingMode();
        mTouchControls.setMappingMode(enable);
        stylePresetButton(mEditMapButton, enable);
        if (enable)
            mEditSizeLabel.setText(R.string.edit_map_hint);
        else
            updateEditSizeLabel();
    }

    private void onControlSelectedForMapping(int control) {
        mTouchControls.setMappingMode(false);
        stylePresetButton(mEditMapButton, false);

        final Map<String, List<MapTarget>> groups = buildMapTargets();
        final String[] groupNames = groups.keySet().toArray(new String[0]);
        new AlertDialog.Builder(this)
            .setTitle(getString(R.string.edit_map_title, TouchControlsView.controlName(control)))
            .setItems(groupNames, (dialog, which) -> showMapTargetDialog(control, groups.get(groupNames[which])))
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener(d -> updateEditSizeLabel())
            .show();
    }

    private void showMapTargetDialog(int control, List<MapTarget> targets) {
        final String[] names = new String[targets.size()];
        for (int i = 0; i < targets.size(); i++)
            names[i] = targets.get(i).name;

        final int[] selected = {-1};
        final AlertDialog dialog =
            new AlertDialog.Builder(this)
                .setTitle(getString(R.string.edit_map_title, TouchControlsView.controlName(control)))
                .setSingleChoiceItems(names, -1, (d, which) -> {
                    selected[0] = which;
                    ((AlertDialog) d).getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                })
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    if (selected[0] < 0)
                        return;

                    final MapTarget target = targets.get(selected[0]);
                    mTouchControls.setControlMapping(control, target.type, target.index, target.name);
                    updateEditSizeLabel();
                    Toast.makeText(this,
                                   getString(R.string.edit_map_done, TouchControlsView.controlName(control),
                                             target.name),
                                   Toast.LENGTH_SHORT)
                        .show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> updateEditSizeLabel())
                .create();
        dialog.show();
        // Nothing is mapped until an entry is highlighted and confirmed.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
    }

    private static final class MapTarget {
        final String name;
        final int type;
        final int index;

        MapTarget(String name, int type, int index) {
            this.name = name;
            this.type = type;
            this.index = index;
        }
    }

    private Map<String, List<MapTarget>> buildMapTargets() {
        final Map<String, List<MapTarget>> groups = new LinkedHashMap<>();

        // DualShock targets first.
        final List<MapTarget> ds = new ArrayList<>();
        for (int i = 0; i < BUTTON_TARGET_NAMES.length; i++)
            ds.add(new MapTarget(BUTTON_TARGET_NAMES[i], TouchControlsView.MAP_BUTTON, i));
        for (int i = 0; i < AXIS_TARGET_NAMES.length; i++)
            ds.add(new MapTarget(AXIS_TARGET_NAMES[i], TouchControlsView.MAP_AXIS, i));
        groups.put("DS Controller", ds);

        // Arcade controls, already resolved to a virtual button and classified by the driver.
        final Map<String, List<MapTarget>> arcade = new HashMap<>();
        final String[] arcadeTargets = NativeBridge.getArcadeInputTargets();
        if (arcadeTargets != null) {
            for (String record : arcadeTargets) {
                final String[] fields = record.split("\t", -1);
                if (fields.length < 4 || !"b".equals(fields[2]))
                    continue;
                try {
                    final int index = Integer.parseInt(fields[3]);
                    final String name = cleanMapAction(fields[1]) + " → " + shortButtonName(index);
                    arcade.computeIfAbsent(fields[0], k -> new ArrayList<>())
                        .add(new MapTarget(name, TouchControlsView.MAP_BUTTON, index));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        for (String category : ARCADE_CATEGORY_ORDER) {
            final List<MapTarget> targets = arcade.remove(category);
            if (targets == null)
                continue;
            targets.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
            groups.put(category, targets);
        }
        for (Map.Entry<String, List<MapTarget>> entry : arcade.entrySet()) {
            entry.getValue().sort((a, b) -> a.name.compareToIgnoreCase(b.name));
            groups.put(entry.getKey(), entry.getValue());
        }

        return groups;
    }

    /** "Button 1 - Left Punch" becomes "Left Punch". */
    private static String cleanMapAction(String value) {
        String text = value.trim();
        text = text.replaceFirst("(?i)^Button\\s*\\d+\\s*[-–—]\\s*", "");
        int dash = text.indexOf(" - ");
        if (dash < 0)
            dash = text.indexOf(" – ");
        if (dash < 0)
            dash = text.indexOf(" — ");
        if (dash >= 0)
            text = text.substring(dash + 3).trim();
        return text.isEmpty() ? value : text;
    }

    private static String shortButtonName(int index) {
        return (index >= 0 && index < BUTTON_SHORT_NAMES.length) ? BUTTON_SHORT_NAMES[index] :
                                                                  ("Button " + index);
    }

    private static final String[] ARCADE_CATEGORY_ORDER = {
        "Drums", "Guitar", "Fishing", "DIP Switches", "Test / Service",
        "Punching", "Light Gun", "Mahjong", "Dance", "Other",
    };

    private static final String[] BUTTON_TARGET_NAMES = {
        "D-Pad Up",         "D-Pad Down",       "D-Pad Left",       "D-Pad Right",
        "Button 1 (Cross)", "Button 2 (Circle)", "Button 3 (Square)", "Button 4 (Triangle)",
        "Button 5 (L1)",    "Button 6 (R1)",    "Start",            "Select / Coin",
        "L2",               "R2",               "L3",               "R3",
        "Test",             "Service",          "Button 7",         "Button 8",
        "P2 Start",         "P2 Coin",          "DS Cross",         "DS Circle",
        "DS Square",        "DS Triangle",      "DS Start",         "DS Select",
    };

    private static final String[] BUTTON_SHORT_NAMES = {
        "D-Pad Up",   "D-Pad Down", "D-Pad Left", "D-Pad Right",
        "Button 1",   "Button 2",   "Button 3",   "Button 4",
        "Button 5",   "Button 6",   "Start",      "Select/Coin",
        "L2",         "R2",         "L3",         "R3",
        "Test",       "Service",    "Button 7",   "Button 8",
        "P2 Start",   "P2 Coin",    "DS Cross",   "DS Circle",
        "DS Square",  "DS Triangle", "DS Start",   "DS Select",
    };

    private static final String[] AXIS_TARGET_NAMES = {
        "DS Analog: Left X",  "DS Analog: Left Y",  "DS Analog: Right X", "DS Analog: Right Y",
        "Left Trigger",      "Right Trigger",
    };

    // --- Surface lifecycle ---

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        // surfaceChanged() always follows with the dimensions, so attach there.
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        final Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid())
            return;

        // Blocks until the render thread has switched to this Surface. Running it on the UI
        // thread keeps the Surface alive for the whole call.
        mSurfaceGeneration = NativeBridge.setSurface(surface, width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        // Android requires that we do not return while the renderer can still use the Surface;
        // clearSurface() blocks until the EGL surface has been released. The generation makes
        // sure a finishing activity cannot tear down a Surface that a newer one installed.
        NativeBridge.clearSurface(mSurfaceGeneration);
        mSurfaceGeneration = 0;
    }

    // --- Storage access ---

    /** Storage access needed to read game folders and write the application folder. */
    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
               checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                         Uri.parse("package:" + getPackageName())));
            } catch (ActivityNotFoundException e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(
                new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE},
                REQUEST_STORAGE_PERMISSION);
        }
    }

    /** True if the configured application folder is outside app-private storage and is not writable yet. */
    private boolean needsStorageAccessForAppFolder() {
        final String appFolder = Prefs.getApplicationFolder(this);
        if (appFolder == null || appFolder.isEmpty() || hasStorageAccess())
            return false;

        final String filesFolder = getFilesDir().getAbsolutePath();
        if (isWithinFolder(appFolder, filesFolder))
            return false;

        final File externalFiles = getExternalFilesDir(null);
        return externalFiles == null || !isWithinFolder(appFolder, externalFiles.getAbsolutePath());
    }

    private static boolean isWithinFolder(String path, String folder) {
        return path.equals(folder) || path.startsWith(folder + File.separator);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_LOCAL_NETWORK_PERMISSION) {
            final Runnable action = mPendingLocalNetworkAction;
            mPendingLocalNetworkAction = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (action != null)
                    action.run();
                else
                    startRemotePlay();
            } else {
                Toast.makeText(this, R.string.remote_play_permission, Toast.LENGTH_LONG).show();
            }
            return;
        }

        if (requestCode != REQUEST_STORAGE_PERMISSION)
            return;

        boolean granted = grantResults.length > 0;
        for (int result : grantResults) {
            if (result != PackageManager.PERMISSION_GRANTED)
                granted = false;
        }

        if (mPendingSetupStep >= 0) {
            final int step = mPendingSetupStep;
            mPendingSetupStep = -1;
            if (granted)
                launchSetupFolderPicker(step);
            else
                Toast.makeText(this, R.string.rom_folder_permission, Toast.LENGTH_LONG).show();
            return;
        }

        if (mPendingNativeInit) {
            mPendingNativeInit = false;
            if (granted) {
                nativeHandler().post(this::initializeNative);
                refreshLibrary();
            } else {
                Toast.makeText(this, R.string.rom_folder_permission, Toast.LENGTH_LONG).show();
            }
            return;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode >= REQUEST_SETUP_APP_FOLDER && requestCode <= REQUEST_SETUP_PS1_FOLDER) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null)
                return;

            final String path = treeUriToPath(data.getData());
            if (path == null) {
                Toast.makeText(this, R.string.rom_folder_unsupported, Toast.LENGTH_LONG).show();
                return;
            }

            switch (requestCode) {
                case REQUEST_SETUP_APP_FOLDER:
                    Prefs.setApplicationFolder(this, path);
                    break;
                case REQUEST_SETUP_BIOS_FOLDER:
                    Prefs.setBiosFolder(this, path);
                    break;
                case REQUEST_SETUP_ARCADE_FOLDER:
                    Prefs.setRomFolder(this, path);
                    break;
                default:
                    Prefs.setPs1Folder(this, path);
                    break;
            }
            mSetupView.setStep(mSetupStep);
            return;
        }

        if (requestCode == REQUEST_IMPORT_DRIVER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try {
                    final DriverInfo info = DriverStore.importFromUri(this, data.getData());
                    Toast.makeText(this, getString(R.string.driver_imported, info.displayName()), Toast.LENGTH_LONG)
                        .show();
                    refreshSettingsView();
                } catch (Exception e) {
                    Log.w(TAG, "Driver import failed", e);
                    Toast.makeText(this, getString(R.string.driver_import_failed, e.getMessage()), Toast.LENGTH_LONG)
                        .show();
                }
            }
            return;
        }

        if (requestCode == REQUEST_IMPORT_BUTTON_SKIN) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try {
                    final String skin = ButtonSkinStore.importFromUri(this, data.getData());
                    Prefs.setButtonSkinFolder(this, skin);
                    mTouchControls.setButtonSkinFolder(skin);
                    Toast.makeText(this, getString(R.string.button_skin_imported, skin), Toast.LENGTH_LONG).show();
                    refreshSettingsView();
                } catch (Exception e) {
                    Log.w(TAG, "Button skin import failed", e);
                    Toast.makeText(this, getString(R.string.button_skin_import_failed, e.getMessage()),
                                   Toast.LENGTH_LONG).show();
                }
            }
            return;
        }

        if (requestCode == REQUEST_IMPORT_BACKGROUND) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try {
                    final String background = BackgroundStore.importFromUri(this, data.getData());
                    Prefs.setBackgroundImage(this, false, background);
                    Prefs.setBackgroundImage(this, true, background);
                    applyBackgroundImage();
                    Toast.makeText(this, getString(R.string.background_imported, background), Toast.LENGTH_LONG)
                        .show();
                    refreshSettingsView();
                } catch (Exception e) {
                    Log.w(TAG, "Background import failed", e);
                    Toast.makeText(this, getString(R.string.background_import_failed, e.getMessage()),
                                   Toast.LENGTH_LONG).show();
                }
            }
            return;
        }

        if (requestCode == REQUEST_CUSTOM_COVER) {
            final GameInfo game = mPendingCoverGame;
            mPendingCoverGame = null;
            if (game != null && resultCode == RESULT_OK && data != null && data.getData() != null)
                importCustomCover(game, data.getData());
            return;
        }

        if (requestCode == REQUEST_IMPORT_MEMORY_CARD) {
            final int slot = mPendingMemoryCardSlot;
            mPendingMemoryCardSlot = -1;
            if (slot < 0 || resultCode != RESULT_OK || data == null || data.getData() == null)
                return;

            importMemoryCardFromUri(slot, data.getData());
            return;
        }
    }

    /** Maps a SAF tree URI from the external storage provider to a filesystem path. */
    private static String treeUriToPath(Uri treeUri) {
        if (!DocumentsContract.isTreeUri(treeUri))
            return null;

        final String documentId;
        try {
            documentId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (IllegalArgumentException e) {
            return null;
        }

        final int colon = documentId.indexOf(':');
        if (colon < 0)
            return null;

        final String volume = documentId.substring(0, colon);
        final String relative = documentId.substring(colon + 1);
        final String root;
        if (volume.equalsIgnoreCase("primary"))
            root = Environment.getExternalStorageDirectory().getAbsolutePath();
        else
            root = "/storage/" + volume;

        return relative.isEmpty() ? root : (root + "/" + relative);
    }

    /** Older builds stored a SAF tree URI; convert it to a folder path once. */
    private void migrateLegacyRomTree() {
        if (Prefs.getRomFolder(this) != null)
            return;

        final String legacy = Prefs.getLegacyRomTree(this);
        if (legacy == null || legacy.isEmpty())
            return;

        final String path = treeUriToPath(Uri.parse(legacy));
        if (path != null)
            Prefs.setRomFolder(this, path);
    }

    private void refreshLibraryFromSource() {
        Toast.makeText(this, R.string.refreshing_roms, Toast.LENGTH_SHORT).show();
        refreshLibrary();
    }

    // --- Custom covers ---

    private void pickCustomCover(GameInfo game) {
        mPendingCoverGame = game;
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/png", "image/jpeg"});
        startActivityForResult(intent, REQUEST_CUSTOM_COVER);
    }

    private static boolean ensureDirectory(File directory) {
        return directory.isDirectory() || directory.mkdirs();
    }

    private static void copyCover(Context context, Uri uri, File destination) throws IOException {
        try (InputStream input = context.getContentResolver().openInputStream(uri);
             OutputStream output = new FileOutputStream(destination)) {
            if (input == null)
                throw new IOException("No stream");

            final byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = input.read(buffer)) > 0)
                output.write(buffer, 0, count);
        }
    }

    private String getCoverExtension(Uri uri) {
        final String mimeType = getContentResolver().getType(uri);
        if ("image/jpeg".equals(mimeType))
            return "jpg";
        if ("image/png".equals(mimeType))
            return "png";

        final String displayName = queryDisplayName(uri);
        if (displayName != null) {
            final int dot = displayName.lastIndexOf('.');
            if (dot >= 0) {
                final String suffix = displayName.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                if (suffix.equals("jpg") || suffix.equals("jpeg"))
                    return "jpg";
            }
        }
        return "png";
    }

    private void importCustomCover(GameInfo game, Uri uri) {
        final String extension = getCoverExtension(uri);
        final String cover_name = GameCoverView.getCoverKey(game);

        File directory = GameCoverView.getCoverDirectory(this);
        if (!ensureDirectory(directory)) {
            directory = new File(getFilesDir(), "covers");
            if (!ensureDirectory(directory)) {
                Toast.makeText(this, getString(R.string.custom_cover_failed, directory.getAbsolutePath()),
                               Toast.LENGTH_LONG)
                    .show();
                return;
            }
        }

        File destination = new File(directory, cover_name + "." + extension);
        try {
            copyCover(this, uri, destination);
        } catch (IOException e) {
            Log.w(TAG, "Cover import failed, retrying in internal storage", e);
            //noinspection ResultOfMethodCallIgnored
            destination.delete();

            // External storage may be read-only for the app; the internal covers folder is read too.
            directory = new File(getFilesDir(), "covers");
            destination = new File(directory, cover_name + "." + extension);
            try {
                if (!ensureDirectory(directory))
                    throw e;
                copyCover(this, uri, destination);
            } catch (IOException retry_error) {
                //noinspection ResultOfMethodCallIgnored
                destination.delete();
                Toast.makeText(this, getString(R.string.custom_cover_failed, retry_error.getMessage()),
                               Toast.LENGTH_LONG)
                    .show();
                return;
            }
        }

        final BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(destination.getAbsolutePath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            //noinspection ResultOfMethodCallIgnored
            destination.delete();
            Toast.makeText(this, R.string.custom_cover_invalid, Toast.LENGTH_LONG).show();
            return;
        }

        // One cover per game: drop the previous image whatever its format, name or location.
        for (File coverDirectory : new File[]{GameCoverView.getCoverDirectory(this),
                                              new File(getFilesDir(), "covers")}) {
            for (String name : new String[]{cover_name, game.id}) {
                for (String other : new String[]{"png", "jpg", "jpeg", "webp"}) {
                    final File old = new File(coverDirectory, name + "." + other);
                    if (old.equals(destination))
                        continue;
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
            }
        }

        GameCoverView.invalidateCover(game.id);
        mLibraryView.refreshCovers();
        Toast.makeText(this, R.string.custom_cover_updated, Toast.LENGTH_SHORT).show();
    }

    private void removeCustomCover(GameInfo game) {
        final String cover_name = GameCoverView.getCoverKey(game);
        for (File directory : new File[]{GameCoverView.getCoverDirectory(this),
                                         new File(getFilesDir(), "covers")}) {
            for (String name : new String[]{cover_name, game.id}) {
                for (String extension : new String[]{"png", "jpg", "jpeg", "webp"}) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(directory, name + "." + extension).delete();
                }
            }
        }

        GameCoverView.invalidateCover(game.id);
        mLibraryView.refreshCovers();
        Toast.makeText(this, R.string.cover_removed, Toast.LENGTH_SHORT).show();
    }

    // --- Memory cards ---

    private File getMemoryCardDirectory() {
        final File directory = new File(getDataRoot(), "memcards");
        if (!directory.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            directory.mkdirs();
        }
        return directory;
    }

    private String getMemoryCardPath(int slot) {
        final String name = Prefs.getMemoryCard(this, slot);
        return (name == null || name.isEmpty()) ? "" : new File(getMemoryCardDirectory(), name).getAbsolutePath();
    }

    private void applyMemoryCardPathsToNative() {
        nativeHandler().post(
            () -> NativeBridge.setMemoryCardPaths(getMemoryCardPath(0), getMemoryCardPath(1)));
    }

    private static String sanitizeMemoryCardName(String rawName) {
        String name = rawName.trim().replace('/', '_').replace('\\', '_');
        if (!name.isEmpty() && name.indexOf('.') < 0)
            name += ".mcd";
        return name;
    }

    private void createMemoryCard(int slot, String rawName) {
        final String name = sanitizeMemoryCardName(rawName);
        if (name.isEmpty())
            return;

        final File file = new File(getMemoryCardDirectory(), name);
        if (file.exists()) {
            Toast.makeText(this, R.string.memory_card_exists, Toast.LENGTH_LONG).show();
            return;
        }

        if (!NativeBridge.createMemoryCard(file.getAbsolutePath())) {
            Toast.makeText(this, getString(R.string.memory_card_create_failed, NativeBridge.getLastError()),
                           Toast.LENGTH_LONG)
                .show();
            return;
        }

        Prefs.setMemoryCard(this, slot, name);
        mSettingsView.refreshMemoryCards();
        applyMemoryCardPathsToNative();
        Toast.makeText(this, getString(R.string.memory_card_created, name), Toast.LENGTH_SHORT).show();
    }

    private void importMemoryCard(int slot) {
        mPendingMemoryCardSlot = slot;
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_IMPORT_MEMORY_CARD);
    }

    private void importMemoryCardFromUri(int slot, Uri uri) {
        final String displayName = queryDisplayName(uri);
        final String baseName = sanitizeMemoryCardName(displayName != null ? displayName : "imported.mcd");
        final File directory = getMemoryCardDirectory();
        // Importing replaces a same-named card in place instead of leaving
        // " (2)", " (3)", ... behind on every import. The source has been fully
        // copied to the temporary file below by the time the destination is
        // written, so importing a file from this very folder is safe too.
        final File destination = new File(directory, baseName);

        final File temporary = new File(getCacheDir(), "memory-card-import.tmp");
        try (InputStream input = getContentResolver().openInputStream(uri);
             OutputStream output = new FileOutputStream(temporary)) {
            if (input == null)
                throw new IOException("No stream");

            final byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = input.read(buffer)) > 0)
                output.write(buffer, 0, count);
        } catch (IOException e) {
            Toast.makeText(this, getString(R.string.memory_card_import_failed, e.getMessage()), Toast.LENGTH_LONG)
                .show();
            return;
        }

        final boolean imported = NativeBridge.importMemoryCard(
            temporary.getAbsolutePath(), destination.getAbsolutePath());
        //noinspection ResultOfMethodCallIgnored
        temporary.delete();
        if (!imported) {
            Toast.makeText(this, getString(R.string.memory_card_import_failed, NativeBridge.getLastError()),
                           Toast.LENGTH_LONG)
                .show();
            return;
        }

        Prefs.setMemoryCard(this, slot, destination.getName());
        mSettingsView.refreshMemoryCards();
        applyMemoryCardPathsToNative();
        Toast.makeText(this, getString(R.string.memory_card_imported, destination.getName()), Toast.LENGTH_SHORT)
            .show();
    }

    private String queryDisplayName(Uri uri) {
        try (android.database.Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                final int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0)
                    return cursor.getString(index);
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private void eraseMemoryCard(int slot) {
        final String name = Prefs.getMemoryCard(this, slot);
        if (name == null || name.isEmpty())
            return;

        //noinspection ResultOfMethodCallIgnored
        new File(getMemoryCardDirectory(), name).delete();
        Prefs.setMemoryCard(this, slot, null);
        mSettingsView.refreshMemoryCards();
        applyMemoryCardPathsToNative();
        Toast.makeText(this, getString(R.string.memory_card_erased, name), Toast.LENGTH_SHORT).show();
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null)
            return;

        final String romPath = intent.getStringExtra(EXTRA_ROM_PATH);

        // Automation hooks: start a netplay role directly instead of tapping the UI.
        Log.i(TAG, "handleLaunchIntent: host=" + intent.hasExtra(EXTRA_NETPLAY_HOST) + " join=" +
                       intent.hasExtra(EXTRA_NETPLAY_JOIN) + " rom=" + romPath);
        if (intent.hasExtra(EXTRA_NETPLAY_HOST)) {
            if (romPath == null || romPath.isEmpty())
                return;
            final String code = intent.getStringExtra(EXTRA_NETPLAY_CODE);
            runOnUiThread(() -> {
                mPendingNetplayCode = code;
                mPendingNetplayHost = true;
                bootRomFile(new File(romPath));
            });
            return;
        }

        if (intent.hasExtra(EXTRA_NETPLAY_JOIN)) {
            final String host = intent.getStringExtra(EXTRA_NETPLAY_JOIN);
            final String code = intent.getStringExtra(EXTRA_NETPLAY_CODE);
            final String game = intent.getStringExtra(EXTRA_NETPLAY_GAME);
            if (romPath == null || romPath.isEmpty() || host == null || host.isEmpty() ||
                game == null || game.isEmpty())
                return;
            mPendingNetplayDelay = intent.getIntExtra(EXTRA_NETPLAY_DELAY, -1);
            nativeHandler().post(() -> joinNetplay(game, romPath, host, NetplayPeer.DEFAULT_PORT, code));
            return;
        }

        if (romPath == null || romPath.isEmpty())
            return;

        // Intent handling may run on any thread; the boot sequence updates the UI.
        runOnUiThread(() -> bootRomFile(new File(romPath)));
    }

    // --- Gamepad mapping ---

    private static final String[] PAD_BINDING_KEYS = {
        "Up",    "Down",  "Left",  "Right", "Triangle", "Circle", "Cross",  "Square",
        "L1",    "L2",    "L3",    "R1",    "R2",       "R3",     "Start",  "Select",
        "LeftX", "LeftX", "LeftY", "LeftY", "RightX",   "RightX", "RightY", "RightY",
    };

    private static final String[] PAD_BINDING_NAMES = {
        "Up",               "Down",             "Left",             "Right",
        "Triangle",         "Circle",           "Cross",            "Square",
        "L1",               "L2",               "L3",               "R1",
        "R2",               "R3",               "Start",            "Select",
        "Left Analog X ←",  "Left Analog X →",  "Left Analog Y ↑",  "Left Analog Y ↓",
        "Right Analog X ←", "Right Analog X →", "Right Analog Y ↑", "Right Analog Y ↓",
    };

    // 0 for buttons, -1/+1 for the direction each analog row expects.
    private static final int[] PAD_BINDING_EXPECTED = {
        0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0,
        -1, 1, -1, 1, -1, 1, -1, 1,
    };

    private String getDefaultPadBinding(String key) {
        final String binding = getBasePadBinding(key);
        return (Prefs.getMappingPort(this) == 2) ? binding.replace("Android-1/", "Android-2/") : binding;
    }

    private static String getBasePadBinding(String key) {
        switch (key) {
            case "Up": return "Android-1/Button0";
            case "Down": return "Android-1/Button1";
            case "Left": return "Android-1/Button2";
            case "Right": return "Android-1/Button3";
            case "Triangle": return "Android-1/Button7";
            case "Circle": return "Android-1/Button5";
            case "Cross": return "Android-1/Button4";
            case "Square": return "Android-1/Button6";
            case "L1": return "Android-1/Button8";
            case "L2": return "Android-1/Button18";
            case "L3": return "Android-1/Button14";
            case "R1": return "Android-1/Button9";
            case "R2": return "Android-1/Button19";
            case "R3": return "Android-1/Button15";
            case "Start": return "Android-1/Button10";
            case "Select": return "Android-1/Button11";
            case "LeftX": return "Android-1/FullAxis0";
            case "LeftY": return "Android-1/FullAxis1";
            case "RightX": return "Android-1/FullAxis2";
            case "RightY": return "Android-1/FullAxis3";
            default: return "";
        }
    }

    private String getMappingSection() {
        final int port = Math.max(1, Math.min(2, Prefs.getMappingPort(this)));
        return "Pad" + port + "Gamepad";
    }

    private String getEffectivePadBinding(String key) {
        return Prefs.getCoreSetting(this, getMappingSection(), key, getDefaultPadBinding(key));
    }

    private String buildMappingItem(int index) {
        final String key = PAD_BINDING_KEYS[index];
        final boolean inherited =
            mGameSettingsId != null && !Prefs.hasOverride("core." + getMappingSection() + "/" + key);
        return PAD_BINDING_NAMES[index] + ": " + getEffectivePadBinding(key) + (inherited ? " (global)" : "");
    }

    private void refreshMappingItems() {
        mMappingItems.clear();
        for (int i = 0; i < PAD_BINDING_KEYS.length; i++)
            mMappingItems.add(buildMappingItem(i));
        if (mMappingAdapter != null)
            mMappingAdapter.notifyDataSetChanged();
    }

    private void showGamepadMappingDialog() {
        refreshMappingItems();
        mMappingAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, mMappingItems);
        mMappingDialog = new AlertDialog.Builder(this)
                             .setTitle(getString(R.string.map_gamepad_port, Prefs.getMappingPort(this)))
                             .setAdapter(mMappingAdapter, null)
                             .setNeutralButton(R.string.auto_map_gamepad, null)
                             .setPositiveButton(R.string.done, null)
                             .create();
        mMappingDialog.show();
        // Replace the default item listener so choosing a row does not close the list.
        mMappingDialog.getListView().setOnItemClickListener(
            (parent, view, position, id) -> beginMappingCapture(position));
        // Auto-map must not dismiss the list either.
        mMappingDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> autoMapGamepad());
    }

    private void beginMappingCapture(int position) {
        mCaptureBindingKey = PAD_BINDING_KEYS[position];
        mCaptureExpectedSign = PAD_BINDING_EXPECTED[position];
        mOsdHandler.removeCallbacks(mCancelCapture);
        mOsdHandler.postDelayed(mCancelCapture, 10000);

        final String display_name = PAD_BINDING_NAMES[position];
        Toast.makeText(this, getString(R.string.map_waiting_title, display_name) + "\n" +
                                getString(R.string.map_waiting_message),
                       Toast.LENGTH_LONG)
            .show();
        handleOSDMessage(0, "gamepad_capture",
                         getString(R.string.map_waiting_title, display_name) + "\n" +
                             getString(R.string.map_waiting_message),
                         10.0f);

        mMappingDialog.setOnKeyListener((dialog, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (keyCode == KeyEvent.KEYCODE_BACK) {
                    cancelMappingCapture();
                } else {
                    final int captured = gamepadButtonForKeyCode(keyCode);
                    if (captured >= 0)
                        finishGamepadCapture("Android-1/Button" + captured, false, 0.0f);
                }
            }
            return true;
        });
        mMappingDialog.getWindow().getDecorView().setOnGenericMotionListener((view, event) -> {
            if (event.getAction() == MotionEvent.ACTION_MOVE)
                captureGamepadAxis(event);
            return true;
        });
    }

    private void beginMenuButtonCapture() {
        mCaptureBindingKey = null;
        mCaptureMenuButton = true;
        mOsdHandler.removeCallbacks(mCancelCapture);
        mOsdHandler.postDelayed(mCancelCapture, 10000);
        Toast.makeText(this, R.string.extra_button_waiting, Toast.LENGTH_LONG).show();
    }

    private void cancelMappingCapture() {
        mCaptureBindingKey = null;
        mCaptureMenuButton = false;
        mOsdHandler.removeCallbacks(mCancelCapture);
        clearMappingCaptureListeners();
    }

    private void clearMappingCaptureListeners() {
        if (mMappingDialog == null)
            return;
        mMappingDialog.setOnKeyListener(null);
        mMappingDialog.getWindow().getDecorView().setOnGenericMotionListener(null);
    }

    private void finishGamepadCapture(String binding, boolean axis, float axis_value) {
        final String key = mCaptureBindingKey;
        mOsdHandler.removeCallbacks(mCancelCapture);
        if (key == null)
            return;

        if (axis) {
            if (mCaptureExpectedSign == 0) {
                Toast.makeText(this, R.string.map_wrong_input, Toast.LENGTH_SHORT).show();
                return;
            }

            // The row already says which direction it means; invert silently if the user
            // pushed the other way, instead of asking a confusing keep/invert question.
            final int direction = (axis_value < 0.0f) ? -1 : 1;
            applyGamepadBinding(key, (direction == mCaptureExpectedSign) ? binding : (binding + "~"));
        } else {
            if (mCaptureExpectedSign != 0) {
                Toast.makeText(this, R.string.map_wrong_input, Toast.LENGTH_SHORT).show();
                return;
            }
            applyGamepadBinding(key, binding);
        }
    }

    private void applyGamepadBinding(String key, String binding) {
        Prefs.setCoreSetting(this, getMappingSection(), key, binding);
        mCaptureBindingKey = null;
        clearMappingCaptureListeners();
        refreshMappingItems();
    }

    private void clearMappingSection(String section) {
        Prefs.clearCoreSection(this, section);

        // Also drop it from every INI variant for this game, otherwise the stale override
        // returns on the next boot. In per-game settings sCurrentGameId is not set yet.
        final String gameId =
            (sCurrentGameId != null && !sCurrentGameId.isEmpty()) ? sCurrentGameId : mGameSettingsId;
        if (gameId != null && !gameId.isEmpty())
            GameSettingsStore.removeKeys(this, gameId, "core." + section + "/");
    }

    private void autoMapGamepad() {
        final String section = getMappingSection();
        if (mGameSettingsId != null) {
            // Per-game settings inherit the global value when unset. Write the defaults
            // explicitly so a strange global mapping cannot leak into this game.
            for (int i = 0; i < PAD_BINDING_KEYS.length; i++)
                Prefs.setCoreSetting(this, section, PAD_BINDING_KEYS[i], getDefaultPadBinding(PAD_BINDING_KEYS[i]));
        } else {
            clearMappingSection(section);
        }

        Toast.makeText(this, R.string.map_auto_done, Toast.LENGTH_SHORT).show();
        refreshMappingItems();
    }

    private void resetTouchMapping() {
        clearMappingSection("Pad1");
        Toast.makeText(this, R.string.touch_mapping_reset, Toast.LENGTH_SHORT).show();
    }

    // --- Gamepad input ---

    /** True when the gamepad should drive the Android UI instead of the emulated pad. */
    private boolean isUiGamepadMode() {
        if (!sBooted)
            return true;
        if (mMenuOverlay != null && mMenuOverlay.getVisibility() == View.VISIBLE)
            return true;
        if (mEditBar != null && mEditBar.getVisibility() == View.VISIBLE)
            return true;
        if (mScreenEditor != null && mScreenEditor.getVisibility() == View.VISIBLE)
            return true;
        return mSettingsView != null && mSettingsView.getVisibility() == View.VISIBLE;
    }

    private void ensureUiFocus() {
        final View current = getCurrentFocus();
        if (current != null && current.isShown())
            return;
        if (current != null)
            current.clearFocus();

        if (mMenuOverlay != null && mMenuOverlay.getVisibility() == View.VISIBLE)
            focusFirst(mMenuPanel);
        else if (mSettingsView != null && mSettingsView.getVisibility() == View.VISIBLE)
            focusFirst(mSettingsView);
        else if (mLibraryView != null)
            focusFirst(mLibraryView);
    }

    private static boolean focusFirst(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE)
            return false;
        if (view.isFocusable() && view.requestFocus())
            return true;
        if (view instanceof ViewGroup) {
            final ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (focusFirst(group.getChildAt(i)))
                    return true;
            }
        }
        return false;
    }

    private boolean dispatchUiGamepadKey(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN)
            ensureUiFocus();

        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_START:
            {
                // Drop auto-repeat so holding the button does not confirm multiple items.
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0)
                    return true;

                // Let the focused Android view handle it as a normal confirm key.
                final KeyEvent confirm =
                    new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(),
                                 KeyEvent.KEYCODE_DPAD_CENTER, event.getRepeatCount());
                return super.dispatchKeyEvent(confirm);
            }

            case KeyEvent.KEYCODE_BUTTON_B:
            {
                if (event.getAction() == KeyEvent.ACTION_UP)
                    handleBackPressed();
                return true;
            }

            default:
            {
                final int direction = (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP) ? VirtualPad.UP :
                                      (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN) ? VirtualPad.DOWN :
                                      (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT) ? VirtualPad.LEFT :
                                      (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT) ? VirtualPad.RIGHT :
                                                                                          -1;
                if (direction >= 0) {
                    // One move per press, not one per auto-repeat event.
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                        sendUiDirection(direction);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (mCaptureMenuButton) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    cancelMappingCapture();
                } else {
                    Prefs.setMenuButtonKeycode(this, event.getKeyCode());
                    if (mSettingsView != null)
                        mSettingsView.updateExtraButtonSummary(event.getKeyCode());
                    mCaptureMenuButton = false;
                    mOsdHandler.removeCallbacks(mCancelCapture);
                    Toast.makeText(this,
                                   getString(R.string.extra_button_set,
                                             KeyEvent.keyCodeToString(event.getKeyCode())),
                                   Toast.LENGTH_LONG)
                        .show();
                }
            }
            return true;
        }

        final int menu_button_keycode = Prefs.getMenuButtonKeycode(this);
        if (sBooted && menu_button_keycode >= 0 && event.getKeyCode() == menu_button_keycode) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (mMenuOverlay.getVisibility() == View.VISIBLE)
                    closeMenu();
                else
                    openMenu();
            }
            return true;
        }

        final int gamepad_button = gamepadButtonForKeyCode(event.getKeyCode());
        if (gamepad_button >= 0 && isUiGamepadMode())
            return dispatchUiGamepadKey(event);

        // Only capture gamepad keys while a game is running, so the rest of the
        // UI keeps normal focus navigation.
        final int button = sBooted ? gamepad_button : -1;
        if (button >= 0) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0)
                    NativeBridge.setGamepadButton(getGamepadSlot(event.getDeviceId()), button, true);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                NativeBridge.setGamepadButton(getGamepadSlot(event.getDeviceId()), button, false);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean moveUiFocus(int focusDirection) {
        // Hat axes and sticks arrive as motion events, which do not leave touch mode on
        // their own; until something does, the focus system ignores the views that are not
        // focusable in touch mode. (A key press such as L3 used to do this by accident.)
        final View decor = getWindow().getDecorView();
        if (decor.isInTouchMode())
            decor.requestFocusFromTouch();

        ensureUiFocus();
        final View focused = getCurrentFocus();
        if (focused != null) {
            final View next = focused.focusSearch(focusDirection);
            if (next != null && next != focused && next.requestFocus())
                return true;
        }

        // Direct focus search can hit a dead end inside a scroll container; let
        // Android's own key navigation try as well.
        final int keyCode = (focusDirection == View.FOCUS_UP) ? KeyEvent.KEYCODE_DPAD_UP :
                            (focusDirection == View.FOCUS_DOWN) ? KeyEvent.KEYCODE_DPAD_DOWN :
                            (focusDirection == View.FOCUS_LEFT) ? KeyEvent.KEYCODE_DPAD_LEFT :
                                                                 KeyEvent.KEYCODE_DPAD_RIGHT;
        final long now = SystemClock.uptimeMillis();
        super.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        super.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        return true;
    }

    private void sendUiDirection(int direction) {
        // With multiple pads connected, Android can deliver the same direction
        // several times for one press. Debounce identical moves.
        final long now = SystemClock.uptimeMillis();
        if (direction == mLastUiDirection && (now - mLastUiDirectionTime) < 100L)
            return;
        mLastUiDirection = direction;
        mLastUiDirectionTime = now;

        final int focusDirection = (direction == VirtualPad.UP) ? View.FOCUS_UP :
                                   (direction == VirtualPad.DOWN) ? View.FOCUS_DOWN :
                                   (direction == VirtualPad.LEFT) ? View.FOCUS_LEFT :
                                                                   View.FOCUS_RIGHT;
        moveUiFocus(focusDirection);
    }

    private void handleUiStick(MotionEvent event) {
        if (event.getAction() != MotionEvent.ACTION_MOVE)
            return;

        // D-pads are often reported as a hat axis rather than key events.
        final float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        final float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        int hatDirection = -1;
        if (Math.abs(hatX) >= 0.5f)
            hatDirection = (hatX < 0.0f) ? VirtualPad.LEFT : VirtualPad.RIGHT;
        else if (Math.abs(hatY) >= 0.5f)
            hatDirection = (hatY < 0.0f) ? VirtualPad.UP : VirtualPad.DOWN;

        if (hatDirection >= 0) {
            if (mUiHatDirection != hatDirection) {
                mUiHatDirection = hatDirection;
                sendUiDirection(hatDirection);
            }
            return;
        }
        mUiHatDirection = -1;

        final float x = event.getAxisValue(MotionEvent.AXIS_X);
        final float y = event.getAxisValue(MotionEvent.AXIS_Y);
        final float press = 0.5f;
        final float release = 0.3f;

        int direction = -1;
        if (Math.abs(x) >= Math.abs(y)) {
            if (x <= -press)
                direction = VirtualPad.LEFT;
            else if (x >= press)
                direction = VirtualPad.RIGHT;
        } else {
            if (y <= -press)
                direction = VirtualPad.UP;
            else if (y >= press)
                direction = VirtualPad.DOWN;
        }

        if (direction < 0) {
            if (Math.abs(x) < release && Math.abs(y) < release)
                mUiStickDirection = -1;
            return;
        }
        if (mUiStickDirection == direction)
            return;

        // One focus move per push; the stick must return near center first.
        mUiStickDirection = direction;
        sendUiDirection(direction);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (isUiGamepadMode()) {
            final int sources = event.getSource();
            if ((sources & InputDevice.SOURCE_JOYSTICK) != 0 || (sources & InputDevice.SOURCE_GAMEPAD) != 0) {
                handleUiStick(event);
                return true;
            }

            // Mouse/touchpad and other pointer sources still move the cursor.
            return super.onGenericMotionEvent(event);
        }

        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            event.getAction() == MotionEvent.ACTION_MOVE) {
            handleJoystickAxes(event);
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    private void captureGamepadAxis(MotionEvent event) {
        // D-pads often arrive as a hat axis rather than key events.
        final float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        final float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (Math.abs(hatX) > 0.5f) {
            finishGamepadCapture("Android-1/Button" + (hatX < 0.0f ? VirtualPad.LEFT : VirtualPad.RIGHT), false, 0.0f);
            return;
        }
        if (Math.abs(hatY) > 0.5f) {
            finishGamepadCapture("Android-1/Button" + (hatY < 0.0f ? VirtualPad.UP : VirtualPad.DOWN), false, 0.0f);
            return;
        }

        // Capture the stick that moved the most, as a full axis so it can be inverted later.
        final int[] axes = {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ};
        final int[] virtual = {VirtualPad.AXIS_LEFT_X, VirtualPad.AXIS_LEFT_Y, VirtualPad.AXIS_RIGHT_X,
                               VirtualPad.AXIS_RIGHT_Y};
        int best = -1;
        float best_value = 0.0f;
        for (int i = 0; i < axes.length; i++) {
            final float value = event.getAxisValue(axes[i]);
            if (Math.abs(value) > 0.5f && Math.abs(value) > Math.abs(best_value)) {
                best = i;
                best_value = value;
            }
        }
        if (best >= 0)
            finishGamepadCapture("Android-1/FullAxis" + virtual[best], true, best_value);
    }

    private static int gamepadButtonForKeyCode(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                return VirtualPad.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return VirtualPad.DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return VirtualPad.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return VirtualPad.RIGHT;
            case KeyEvent.KEYCODE_BUTTON_A:
                return VirtualPad.BUTTON_1;
            case KeyEvent.KEYCODE_BUTTON_B:
                return VirtualPad.BUTTON_2;
            case KeyEvent.KEYCODE_BUTTON_X:
                return VirtualPad.BUTTON_3;
            case KeyEvent.KEYCODE_BUTTON_Y:
                return VirtualPad.BUTTON_4;
            case KeyEvent.KEYCODE_BUTTON_L1:
                return VirtualPad.BUTTON_5;
            case KeyEvent.KEYCODE_BUTTON_R1:
                return VirtualPad.BUTTON_6;
            case KeyEvent.KEYCODE_BUTTON_START:
                return VirtualPad.START;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                return VirtualPad.COIN;
            case KeyEvent.KEYCODE_BUTTON_L2:
                return VirtualPad.L2;
            case KeyEvent.KEYCODE_BUTTON_R2:
                return VirtualPad.R2;
            case KeyEvent.KEYCODE_BUTTON_THUMBL:
                return VirtualPad.L3;
            case KeyEvent.KEYCODE_BUTTON_THUMBR:
                return VirtualPad.R3;
            default:
                return -1;
        }
    }

    private int getGamepadSlot(int deviceId) {
        // While a LAN Play or Remote Play session runs, every pad on this device belongs to
        // the local player (the other player's input arrives over the network). Without this
        // a single gamepad would feed slot 1 even when the local player is player 2.
        if (mLocalPadSlot != 0)
            return mLocalPadSlot;

        final InputDevice inputDevice = InputDevice.getDevice(deviceId);
        if (inputDevice != null) {
            final int controller = inputDevice.getControllerNumber();
            if (controller > 0)
                return Math.min(controller, 2);
        }

        final int[] ids = InputDevice.getDeviceIds();
        int slot = 0;
        for (int id : ids) {
            final InputDevice device = InputDevice.getDevice(id);
            if (device == null)
                continue;
            final int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD) == 0 && (sources & InputDevice.SOURCE_JOYSTICK) == 0)
                continue;
            slot++;
            if (id == deviceId)
                return slot;
        }
        return 1;
    }

    private void handleJoystickAxes(MotionEvent event) {
        final int controller = getGamepadSlot(event.getDeviceId());
        final float deadzone = 0.08f;
        NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_LEFT_X,
                                    applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X), deadzone));
        NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_LEFT_Y,
                                    applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y), deadzone));
        NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_RIGHT_X,
                                    applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z), deadzone));
        NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_RIGHT_Y,
                                    applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ), deadzone));
        NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_LEFT_TRIGGER,
                                    Math.max(0.0f, event.getAxisValue(MotionEvent.AXIS_LTRIGGER)));
        NativeBridge.setGamepadAxis(controller, VirtualPad.AXIS_RIGHT_TRIGGER,
                                    Math.max(0.0f, event.getAxisValue(MotionEvent.AXIS_RTRIGGER)));

        // Some pads report the D-pad as a hat axis instead of key events.
        updateHat(controller, Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X)),
                  Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y)));
    }

    private void updateHat(int controller, int hatX, int hatY) {
        final int slot = Math.max(0, Math.min(mHatX.length - 1, controller - 1));
        if (hatX == mHatX[slot] && hatY == mHatY[slot])
            return;

        if (mHatX[slot] != 0)
            NativeBridge.setGamepadButton(controller, mHatX[slot] < 0 ? VirtualPad.LEFT : VirtualPad.RIGHT, false);
        if (mHatY[slot] != 0)
            NativeBridge.setGamepadButton(controller, mHatY[slot] < 0 ? VirtualPad.UP : VirtualPad.DOWN, false);
        if (hatX != 0)
            NativeBridge.setGamepadButton(controller, hatX < 0 ? VirtualPad.LEFT : VirtualPad.RIGHT, true);
        if (hatY != 0)
            NativeBridge.setGamepadButton(controller, hatY < 0 ? VirtualPad.UP : VirtualPad.DOWN, true);

        mHatX[slot] = hatX;
        mHatY[slot] = hatY;
    }

    private static float applyDeadzone(float value, float deadzone) {
        if (Math.abs(value) < deadzone)
            return 0.0f;
        return value;
    }

    // --- Back handling ---

    @Override
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackPressed();
    }

    private void registerBackHandling() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBackPressed);
        }
    }

    private void handleBackPressed() {
        if (mScreenEditor != null && mScreenEditor.getVisibility() == View.VISIBLE) {
            finishEditingScreen();
        } else if (mEditBar.getVisibility() == View.VISIBLE) {
            finishEditingControls();
        } else if (mMenuOverlay.getVisibility() == View.VISIBLE) {
            closeMenu();
        } else if (mSettingsView != null && mSettingsView.getVisibility() == View.VISIBLE && mSettingsFromGame) {
            finishInGameSettings();
        } else if (mSettingsView != null && mSettingsView.getVisibility() == View.VISIBLE) {
            // Leaving without Done discards the per-game edits.
            if (mGameSettingsId != null) {
                Prefs.endOverrideSession();
                mGameSettingsId = null;
            }
            showLibrary();
        } else if (sBooted) {
            openMenu();
        } else {
            finish();
        }
    }

    // --- Window ---

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        final Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            // getInsetsController() requires the decor view; it does not exist before
            // setContentView() and can still be null during teardown.
            final WindowInsetsController controller =
                (window.getDecorView() != null) ? window.getInsetsController() : null;
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                                                        View.SYSTEM_UI_FLAG_FULLSCREEN |
                                                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                                                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                                                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                                                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    // --- Helpers ---

    private TextView makePill(CharSequence text, boolean primary) {
        final TextView view = Ui.text(this, text, 15.0f, primary ? Ui.ON_PRIMARY : Ui.TEXT, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(24), dp(10), dp(24), dp(10));
        view.setBackground(Ui.ripple(primary ? 0x44000000 : Ui.RIPPLE,
                                    primary ? Ui.rounded(this, Ui.PRIMARY, 24.0f) :
                                              Ui.roundedStroke(this, Ui.SURFACE_RAISED, Ui.DIVIDER, 24.0f, 1.0f)));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }
}
