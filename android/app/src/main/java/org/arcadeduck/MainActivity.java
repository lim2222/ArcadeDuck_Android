// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Minimal Android frontend: a SurfaceView for the emulator output, a ROM picker backed by the
 * Storage Access Framework, and the lifecycle glue that keeps the native EGL surface in sync
 * with the Android Surface.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "ArcadeDuck";
    private static final int REQUEST_OPEN_ROM = 1;
    private static final long OVERLAY_HIDE_DELAY_MS = 2500;
    /** Developer/automation hook: boot this path (in app storage) at startup. */
    private static final String EXTRA_ROM_PATH = "rom_path";

    // The native emulator state is process-wide, so the worker thread and flags are shared
    // between activity instances. Serializing every native call on one thread avoids races
    // between a stop from an old activity and a boot from a new one.
    private static HandlerThread sNativeThread;
    private static Handler sNativeHandler;
    private static volatile boolean sInitialized;
    private static volatile boolean sBooted;

    private SurfaceView mSurfaceView;
    private TouchControlsView mTouchControls;
    private LinearLayout mOverlay;
    private TextView mStatusView;
    private Button mLoadButton;

    private final Runnable mHideOverlay = this::hideOverlay;
    private int mHatX;
    private int mHatY;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildLayout();
        hideSystemUi();

        nativeHandler().post(this::initializeNative);
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null)
            return;

        final String romPath = intent.getStringExtra(EXTRA_ROM_PATH);
        if (romPath == null || romPath.isEmpty())
            return;

        nativeHandler().post(() -> bootRomFile(new File(romPath)));
    }

    @Override
    protected void onDestroy() {
        // The handler thread outlives the activity (the native state does too), so just queue
        // the stop; a later activity's boot task will run after it on the same thread. This is
        // a no-op when nothing is running.
        nativeHandler().post(ArcadeDuckNative::stop);

        super.onDestroy();
    }

    @Override
    protected void onPause() {
        // Do not leave buttons held while the app is in the background.
        if (mTouchControls != null)
            mTouchControls.releaseAll();
        ArcadeDuckNative.releaseAllInputs();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus)
            hideSystemUi();
    }

    // --- Gamepad input ---

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Only capture gamepad keys while a game is running, so the rest of the
        // UI keeps normal focus navigation.
        final int button = sBooted ? gamepadButtonForKeyCode(event.getKeyCode()) : -1;
        if (button >= 0) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0)
                    ArcadeDuckNative.setButton(button, true);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                ArcadeDuckNative.setButton(button, false);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            event.getAction() == MotionEvent.ACTION_MOVE) {
            handleJoystickAxes(event);
            return true;
        }
        return super.onGenericMotionEvent(event);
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

    private void handleJoystickAxes(MotionEvent event) {
        final float deadzone = 0.08f;
        ArcadeDuckNative.setAxis(VirtualPad.AXIS_LEFT_X, applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X), deadzone));
        ArcadeDuckNative.setAxis(VirtualPad.AXIS_LEFT_Y, applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y), deadzone));
        ArcadeDuckNative.setAxis(VirtualPad.AXIS_RIGHT_X, applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z), deadzone));
        ArcadeDuckNative.setAxis(VirtualPad.AXIS_RIGHT_Y, applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ), deadzone));
        ArcadeDuckNative.setAxis(VirtualPad.AXIS_LEFT_TRIGGER,
                                 Math.max(0.0f, event.getAxisValue(MotionEvent.AXIS_LTRIGGER)));
        ArcadeDuckNative.setAxis(VirtualPad.AXIS_RIGHT_TRIGGER,
                                 Math.max(0.0f, event.getAxisValue(MotionEvent.AXIS_RTRIGGER)));

        // Some pads report the D-pad as a hat axis instead of key events.
        updateHat(Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X)),
                  Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y)));
    }

    private void updateHat(int hatX, int hatY) {
        if (hatX == mHatX && hatY == mHatY)
            return;

        if (mHatX != 0)
            ArcadeDuckNative.setButton(mHatX < 0 ? VirtualPad.LEFT : VirtualPad.RIGHT, false);
        if (mHatY != 0)
            ArcadeDuckNative.setButton(mHatY < 0 ? VirtualPad.UP : VirtualPad.DOWN, false);
        if (hatX != 0)
            ArcadeDuckNative.setButton(hatX < 0 ? VirtualPad.LEFT : VirtualPad.RIGHT, true);
        if (hatY != 0)
            ArcadeDuckNative.setButton(hatY < 0 ? VirtualPad.UP : VirtualPad.DOWN, true);

        mHatX = hatX;
        mHatY = hatY;
    }

    private static float applyDeadzone(float value, float deadzone) {
        if (Math.abs(value) < deadzone)
            return 0.0f;
        return value;
    }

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
        ArcadeDuckNative.setSurface(surface, width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        // Android requires that we do not return while the renderer can still use the Surface;
        // clearSurface() blocks until the EGL surface has been released.
        ArcadeDuckNative.clearSurface();
    }

    // --- Native calls ---

    private void initializeNative() {
        final boolean ok = ArcadeDuckNative.initWithAssets(getFilesDir().getAbsolutePath(),
                                                          new File(getFilesDir(), "resources").getAbsolutePath(),
                                                          getAssets());
        sInitialized = ok;

        runOnUiThread(() -> {
            if (ok) {
                mStatusView.setText(R.string.status_ready);
                mLoadButton.setEnabled(true);
            } else {
                mStatusView.setText(getString(R.string.status_init_failed, ArcadeDuckNative.getLastError()));
            }
        });
    }

    private void importAndBoot(Uri uri) {
        final File romFile = copyRomToFilesDir(uri);
        if (romFile == null) {
            runOnUiThread(() -> {
                showOverlay();
                mStatusView.setText(R.string.status_rom_copy_failed);
                mLoadButton.setEnabled(true);
            });
            return;
        }

        bootRomFile(romFile);
    }

    /** Boots a ROM that is already on the app's filesystem. Runs on the native thread. */
    private void bootRomFile(File romFile) {
        runOnUiThread(() -> {
            showOverlay();
            mStatusView.setText(getString(R.string.status_booting, romFile.getName()));
        });

        if (sBooted) {
            ArcadeDuckNative.stop();
            sBooted = false;
        }

        final boolean booted = ArcadeDuckNative.bootArcade(romFile.getAbsolutePath());
        sBooted = booted;

        runOnUiThread(() -> {
            mLoadButton.setEnabled(true);
            if (booted) {
                mTouchControls.setVisibility(View.VISIBLE);
                mStatusView.setText(getString(R.string.status_running, romFile.getName()));
                mOverlay.postDelayed(mHideOverlay, OVERLAY_HIDE_DELAY_MS);
            } else {
                mTouchControls.setVisibility(View.GONE);
                showOverlay();
                mStatusView.setText(getString(R.string.status_boot_failed, ArcadeDuckNative.getLastError()));
            }
        });
    }

    private static synchronized Handler nativeHandler() {
        if (sNativeHandler == null) {
            sNativeThread = new HandlerThread("ArcadeDuckNative");
            sNativeThread.start();
            sNativeHandler = new Handler(sNativeThread.getLooper());
        }
        return sNativeHandler;
    }

    // --- ROM picker ---

    private void openRomPicker() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_OPEN_ROM);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode != REQUEST_OPEN_ROM || resultCode != RESULT_OK || data == null)
            return;

        final Uri uri = data.getData();
        if (uri == null)
            return;

        if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException e) {
                // Not every provider offers persistable grants; the transient grant is
                // enough for the copy that follows.
                Log.w(TAG, "Could not persist read permission for " + uri, e);
            }
        }

        mLoadButton.setEnabled(false);
        mStatusView.setText(R.string.status_copying_rom);
        nativeHandler().post(() -> importAndBoot(uri));
    }

    private File copyRomToFilesDir(Uri uri) {
        final File romsDir = new File(getFilesDir(), "roms");
        if (!romsDir.isDirectory() && !romsDir.mkdirs()) {
            Log.e(TAG, "Could not create ROM directory " + romsDir);
            return null;
        }

        String displayName = queryDisplayName(uri);
        if (displayName == null || displayName.isEmpty())
            displayName = "rom";
        displayName = new File(displayName).getName();
        if (displayName.isEmpty() || displayName.equals(".") || displayName.equals(".."))
            displayName = "rom";

        final File outFile = new File(romsDir, displayName);
        final ContentResolver resolver = getContentResolver();
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) {
                Log.e(TAG, "No input stream for " + uri);
                return null;
            }

            try (FileOutputStream out = new FileOutputStream(outFile)) {
                final byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1)
                    out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to copy ROM " + uri, e);
            //noinspection ResultOfMethodCallIgnored
            outFile.delete();
            return null;
        }

        return outFile;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                                                      new String[]{OpenableColumns.DISPLAY_NAME},
                                                      null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                final int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0)
                    return cursor.getString(index);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not query the display name for " + uri, e);
        }
        return null;
    }

    // --- UI ---

    private void buildLayout() {
        final FrameLayout root = new FrameLayout(this);

        mSurfaceView = new SurfaceView(this);
        mSurfaceView.getHolder().addCallback(this);
        mSurfaceView.setOnClickListener(v -> toggleOverlay());
        mSurfaceView.setFocusable(false);
        root.addView(mSurfaceView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        // Touch controls sit above the emulator output but below the status overlay. They are
        // only shown while a game is running; empty areas still reach the SurfaceView.
        mTouchControls = new TouchControlsView(this);
        mTouchControls.setVisibility(sBooted ? View.VISIBLE : View.GONE);
        root.addView(mTouchControls, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                  FrameLayout.LayoutParams.MATCH_PARENT));

        mOverlay = new LinearLayout(this);
        mOverlay.setOrientation(LinearLayout.VERTICAL);
        mOverlay.setGravity(Gravity.CENTER_HORIZONTAL);
        mOverlay.setPadding(dp(24), dp(16), dp(24), dp(16));
        mOverlay.setBackgroundColor(Color.argb(200, 16, 19, 24));

        mStatusView = new TextView(this);
        mStatusView.setTextColor(Color.WHITE);
        mStatusView.setTextSize(16.0f);
        mStatusView.setText(sInitialized ? R.string.status_ready : R.string.status_starting);
        mOverlay.addView(mStatusView);

        mLoadButton = new Button(this);
        mLoadButton.setText(R.string.load_rom);
        mLoadButton.setEnabled(sInitialized);
        mLoadButton.setOnClickListener(v -> openRomPicker());
        final LinearLayout.LayoutParams buttonParams =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        buttonParams.topMargin = dp(12);
        mOverlay.addView(mLoadButton, buttonParams);

        final FrameLayout.LayoutParams overlayParams =
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT);
        overlayParams.gravity = Gravity.BOTTOM;
        root.addView(mOverlay, overlayParams);

        setContentView(root);
    }

    private void toggleOverlay() {
        if (mOverlay.getVisibility() == View.VISIBLE)
            hideOverlay();
        else
            showOverlay();
    }

    private void showOverlay() {
        mOverlay.removeCallbacks(mHideOverlay);
        mOverlay.setVisibility(View.VISIBLE);
    }

    private void hideOverlay() {
        mOverlay.setVisibility(View.GONE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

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
}
