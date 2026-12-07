// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.DocumentsContract;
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
import android.window.OnBackInvokedDispatcher;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Android frontend: a game library backed by the native arcade database, a settings screen,
 * and the SurfaceView lifecycle used by the emulator renderer.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "ArcadeDuck";
    private static final int REQUEST_OPEN_ROM_FOLDER = 1;
    private static final int QUICK_STATE_SLOT = 1;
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
    private TextView mMenuButton;
    private FrameLayout mMenuOverlay;
    private TextView mMenuStatusView;
    private TextView mVolumeView;
    private TextView mMuteButton;
    private LibraryView mLibraryView;
    private SettingsView mSettingsView;
    private LinearLayout mEditBar;
    private TextView mEditSizeLabel;

    private int mVolume;
    private boolean mMuted;
    private boolean mPausedForBackground;
    private int mHatX;
    private int mHatY;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildLayout();
        hideSystemUi();
        registerBackHandling();

        nativeHandler().post(this::initializeNative);
        handleLaunchIntent(getIntent());
        refreshLibrary();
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

        // Don't burn battery while the app is not visible. The menu already pauses
        // the machine, so only pause here when it is closed.
        if (sBooted && Prefs.getPauseOnBackground(this) && mMenuOverlay != null &&
            mMenuOverlay.getVisibility() != View.VISIBLE) {
            mPausedForBackground = true;
            nativeHandler().post(() -> ArcadeDuckNative.setPaused(true));
        }

        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyTouchSettings();
        if (mPausedForBackground) {
            mPausedForBackground = false;
            nativeHandler().post(() -> ArcadeDuckNative.setPaused(false));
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
        if (mEditBar.getVisibility() != View.VISIBLE) {
            mTouchControls.setLayout(
                Prefs.getTouchLayout(this, newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE));
        }
        applyTouchSettings();
    }

    private boolean isLandscape() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    // --- Screens ---

    private void buildLayout() {
        final FrameLayout root = new FrameLayout(this);

        mSurfaceView = new SurfaceView(this);
        mSurfaceView.getHolder().addCallback(this);
        mSurfaceView.setFocusable(false);
        root.addView(mSurfaceView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        mTouchControls = new TouchControlsView(this);
        mTouchControls.setVisibility(View.GONE);
        mTouchControls.setEditListener(button -> updateEditSizeLabel());
        mTouchControls.setLayout(Prefs.getTouchLayout(this, isLandscape()));
        root.addView(mTouchControls, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                  FrameLayout.LayoutParams.MATCH_PARENT));

        mEditBar = buildEditBar();
        mEditBar.setVisibility(View.GONE);
        final FrameLayout.LayoutParams editBarParams =
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT);
        editBarParams.gravity = Gravity.BOTTOM;
        root.addView(mEditBar, editBarParams);

        mMenuButton = makePill(getString(R.string.menu), false);
        mMenuButton.setVisibility(View.GONE);
        mMenuButton.setOnClickListener(v -> openMenu());
        final FrameLayout.LayoutParams menuButtonParams =
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT);
        menuButtonParams.gravity = Gravity.TOP | Gravity.END;
        menuButtonParams.topMargin = dp(8);
        menuButtonParams.rightMargin = dp(8);
        root.addView(mMenuButton, menuButtonParams);

        mLibraryView = new LibraryView(this, new LibraryView.Listener() {
            @Override
            public void onGameSelected(GameInfo game) {
                bootRomFile(new File(game.path));
            }

            @Override
            public void onAddRom() {
                openRomFolderPicker();
            }

            @Override
            public void onRefresh() {
                refreshLibraryFromSource();
            }

            @Override
            public void onOpenSettings() {
                showSettings();
            }
        });
        root.addView(mLibraryView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        mSettingsView = new SettingsView(this, this::showLibrary);
        mSettingsView.setVisibility(View.GONE);
        root.addView(mSettingsView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                FrameLayout.LayoutParams.MATCH_PARENT));

        mMenuOverlay = buildMenuOverlay();
        root.addView(mMenuOverlay, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                               FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void showLibrary() {
        mLibraryView.setVisibility(View.VISIBLE);
        mSettingsView.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.GONE);
        mMenuButton.setVisibility(View.GONE);
        mMenuOverlay.setVisibility(View.GONE);
        if (mEditBar != null)
            mEditBar.setVisibility(View.GONE);
        mTouchControls.setEditMode(false);
        applyTouchSettings();
        refreshLibrary();
    }

    private void showSettings() {
        mLibraryView.setVisibility(View.GONE);
        mSettingsView.setVisibility(View.VISIBLE);
    }

    private void enterGame() {
        mLibraryView.setVisibility(View.GONE);
        mSettingsView.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.VISIBLE);
        mMenuButton.setVisibility(View.VISIBLE);
        mMenuOverlay.setVisibility(View.GONE);
        applyTouchSettings();
    }

    private void applyTouchSettings() {
        mTouchControls.setControlScale(Prefs.getTouchScale(this) / 100.0f);
        mTouchControls.setControlAlpha(Prefs.getTouchAlpha(this) / 100.0f);
    }

    private void refreshLibrary() {
        final String romsDirectory = new File(getFilesDir(), "roms").getAbsolutePath();
        nativeHandler().post(() -> {
            final String[] records = ArcadeDuckNative.getGameLibrary(romsDirectory);
            final List<GameInfo> games = new ArrayList<>();
            if (records != null) {
                for (String record : records) {
                    final GameInfo game = GameInfo.parse(record);
                    if (game != null)
                        games.add(game);
                }
            }
            runOnUiThread(() -> mLibraryView.setGames(games));
        });
    }

    // --- Game lifecycle ---

    private void bootRomFile(File romFile) {
        // Runs on the UI thread: update the screen first, then boot on the native thread.
        enterGame();
        Toast.makeText(this, getString(R.string.status_booting, romFile.getName()), Toast.LENGTH_SHORT).show();

        nativeHandler().post(() -> {
            applyNativePreferences();
            if (sBooted) {
                ArcadeDuckNative.stop();
                sBooted = false;
            }

            final boolean booted = ArcadeDuckNative.bootArcade(romFile.getAbsolutePath());
            sBooted = booted;
            if (!booted) {
                final String error = ArcadeDuckNative.getLastError();
                runOnUiThread(() -> {
                    Toast.makeText(this, getString(R.string.status_boot_failed, error), Toast.LENGTH_LONG).show();
                    showLibrary();
                });
            }
        });
    }

    private void exitGame() {
        mMenuOverlay.setVisibility(View.GONE);
        nativeHandler().post(() -> {
            ArcadeDuckNative.stop();
            sBooted = false;
            runOnUiThread(this::showLibrary);
        });
    }

    private void initializeNative() {
        final boolean ok = ArcadeDuckNative.initWithAssets(getFilesDir().getAbsolutePath(),
                                                          new File(getFilesDir(), "resources").getAbsolutePath(),
                                                          getAssets());
        sInitialized = ok;
        if (ok) {
            applyNativePreferences();
        } else {
            final String error = ArcadeDuckNative.getLastError();
            runOnUiThread(() -> Toast.makeText(this, getString(R.string.status_init_failed, error),
                                              Toast.LENGTH_LONG).show());
        }
    }

    /** Applies the persisted settings to the native layer. Must run on the native thread. */
    private void applyNativePreferences() {
        ArcadeDuckNative.setRendererPreference(Prefs.getSoftwareRenderer(this));
        ArcadeDuckNative.setResolutionScale(Prefs.getResolutionScale(this));
        ArcadeDuckNative.setVolume(Prefs.getVolume(this));
        ArcadeDuckNative.setMuted(Prefs.getMuted(this));
    }

    private static synchronized Handler nativeHandler() {
        if (sNativeHandler == null) {
            sNativeThread = new HandlerThread("ArcadeDuckNative");
            sNativeThread.start();
            sNativeHandler = new Handler(sNativeThread.getLooper());
        }
        return sNativeHandler;
    }

    // --- In-game menu ---

    private FrameLayout buildMenuOverlay() {
        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.argb(230, 14, 16, 20));
        root.setClickable(true);
        root.setVisibility(View.GONE);

        final ScrollView scroll = new ScrollView(this);
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(32), dp(24), dp(32), dp(24));
        scroll.addView(content);

        final TextView title = Ui.text(this, getString(R.string.menu_title), 26.0f, Ui.TEXT, true);
        title.setGravity(Gravity.CENTER);
        content.addView(title);

        mMenuStatusView = Ui.text(this, "", 14.0f, Ui.PRIMARY, false);
        mMenuStatusView.setGravity(Gravity.CENTER);
        mMenuStatusView.setPadding(0, dp(8), 0, dp(8));
        content.addView(mMenuStatusView);

        addMenuAction(content, R.string.menu_resume, true, v -> closeMenu());
        addMenuAction(content, R.string.menu_save_state, false, v -> saveState());
        addMenuAction(content, R.string.menu_load_state, false, v -> loadState());
        addMenuAction(content, R.string.menu_edit_controls, false, v -> startEditingControls());

        final LinearLayout volumeRow = new LinearLayout(this);
        volumeRow.setOrientation(LinearLayout.HORIZONTAL);
        volumeRow.setGravity(Gravity.CENTER);
        volumeRow.setPadding(0, dp(8), 0, 0);
        final TextView volumeDown = makePill("-", false);
        volumeDown.setPadding(dp(20), dp(10), dp(20), dp(10));
        volumeDown.setOnClickListener(v -> adjustVolume(-10));
        volumeRow.addView(volumeDown);
        mVolumeView = Ui.text(this, "", 16.0f, Ui.TEXT, true);
        mVolumeView.setGravity(Gravity.CENTER);
        mVolumeView.setMinWidth(dp(140));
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

        updateVolumeViews();
        root.addView(scroll, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                         FrameLayout.LayoutParams.MATCH_PARENT));
        return root;
    }

    private void addMenuAction(LinearLayout parent, int textRes, boolean primary,
                               View.OnClickListener listener) {
        final TextView button = makePill(getString(textRes), primary);
        button.setMinWidth(dp(240));
        button.setOnClickListener(listener);
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        parent.addView(button, params);
    }

    private void openMenu() {
        if (mMenuOverlay.getVisibility() == View.VISIBLE)
            return;

        mTouchControls.releaseAll();
        ArcadeDuckNative.releaseAllInputs();
        mVolume = Prefs.getVolume(this);
        mMuted = Prefs.getMuted(this);
        mMenuStatusView.setText("");
        updateVolumeViews();
        mMenuOverlay.setVisibility(View.VISIBLE);
        mMenuButton.setVisibility(View.GONE);
        nativeHandler().post(() -> ArcadeDuckNative.setPaused(true));
    }

    private void closeMenu() {
        if (mMenuOverlay.getVisibility() != View.VISIBLE)
            return;

        mMenuOverlay.setVisibility(View.GONE);
        if (sBooted)
            mMenuButton.setVisibility(View.VISIBLE);
        nativeHandler().post(() -> ArcadeDuckNative.setPaused(false));
    }

    private void saveState() {
        nativeHandler().post(() -> {
            final boolean ok = ArcadeDuckNative.saveState(QUICK_STATE_SLOT);
            final String error = ok ? null : ArcadeDuckNative.getLastError();
            runOnUiThread(() -> mMenuStatusView.setText(
                            ok ? getString(R.string.state_saved) : getString(R.string.state_save_failed, error)));
        });
    }

    private void loadState() {
        nativeHandler().post(() -> {
            final boolean ok = ArcadeDuckNative.loadState(QUICK_STATE_SLOT);
            final String error = ok ? null : ArcadeDuckNative.getLastError();
            runOnUiThread(() -> mMenuStatusView.setText(
                            ok ? getString(R.string.state_loaded) : getString(R.string.state_load_failed, error)));
        });
    }

    private void adjustVolume(int delta) {
        mVolume = Math.max(0, Math.min(200, mVolume + delta));
        mMuted = false;
        final int volume = mVolume;
        Prefs.setVolume(this, volume);
        Prefs.setMuted(this, false);
        nativeHandler().post(() -> ArcadeDuckNative.setVolume(volume));
        updateVolumeViews();
    }

    private void toggleMute() {
        mMuted = !mMuted;
        final boolean muted = mMuted;
        Prefs.setMuted(this, muted);
        nativeHandler().post(() -> ArcadeDuckNative.setMuted(muted));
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
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xE6171A21);
        bar.setPadding(dp(12), dp(8), dp(12), dp(8));

        // The bar can be dragged out of the way so it never blocks a control.
        final View.OnTouchListener dragListener = createEditBarDragListener();
        final TextView handle = Ui.text(this, "\u2261", 16.0f, Ui.TEXT_SECONDARY, true);
        handle.setPadding(dp(8), dp(4), dp(8), dp(4));
        handle.setOnTouchListener(dragListener);
        bar.addView(handle);
        bar.setOnTouchListener(dragListener);

        mEditSizeLabel = Ui.text(this, "", 13.0f, Ui.TEXT, true);
        bar.addView(mEditSizeLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        bar.addView(editBarButton("-", false, v -> adjustEditingScale(-0.1f)), editBarParams());
        bar.addView(editBarButton("+", false, v -> adjustEditingScale(0.1f)), editBarParams());
        bar.addView(editBarButton(getString(R.string.edit_reset), false, v -> resetEditingControls()),
                    editBarParams());
        bar.addView(editBarButton(getString(R.string.done), true, v -> finishEditingControls()), editBarParams());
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
        mTouchControls.setEditMode(true);
        mEditBar.setVisibility(View.VISIBLE);
        updateEditSizeLabel();
    }

    private void finishEditingControls() {
        Prefs.setTouchLayout(this, isLandscape(), mTouchControls.serializeLayout());
        mTouchControls.setEditMode(false);
        mEditBar.setVisibility(View.GONE);

        // Return to the still-paused in-game menu.
        mMenuOverlay.setVisibility(View.VISIBLE);
        mMenuButton.setVisibility(View.GONE);
    }

    private void resetEditingControls() {
        mTouchControls.resetLayout();
        updateEditSizeLabel();
    }

    private void adjustEditingScale(float delta) {
        mTouchControls.adjustSelectedScale(delta);
        updateEditSizeLabel();
    }

    private void updateEditSizeLabel() {
        final int button = mTouchControls.getSelectedButton();
        mEditSizeLabel.setText(button < 0 ?
                                 getString(R.string.edit_select_hint) :
                                 getString(R.string.edit_size_label, TouchControlsView.controlName(button),
                                           Math.round(mTouchControls.getSelectedScale() * 100.0f)));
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

    // --- ROM import ---

    private void openRomFolderPicker() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_OPEN_ROM_FOLDER);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode != REQUEST_OPEN_ROM_FOLDER || resultCode != RESULT_OK || data == null)
            return;

        final Uri treeUri = data.getData();
        if (treeUri == null)
            return;

        if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
            try {
                getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException e) {
                // Not every provider offers persistable grants; the transient grant is
                // enough for the copy that follows.
                Log.w(TAG, "Could not persist read permission for " + treeUri, e);
            }
        }

        Toast.makeText(this, R.string.importing_roms, Toast.LENGTH_SHORT).show();
        Prefs.setRomTree(this, treeUri.toString());
        nativeHandler().post(() -> importRomTree(treeUri));
    }

    /**
     * Re-imports from the last picked folder (if any) and rescans, so newly added ROMs or
     * CHDs show up without opening the folder picker again.
     */
    private void refreshLibraryFromSource() {
        final String tree = Prefs.getRomTree(this);
        Toast.makeText(this, R.string.refreshing_roms, Toast.LENGTH_SHORT).show();
        nativeHandler().post(() -> {
            if (tree != null && !tree.isEmpty())
                importRomTree(Uri.parse(tree));
            else
                refreshLibrary();
        });
    }

    /**
     * Recursively copies supported ROM archives (and the CHD media of known sets) from a
     * Storage Access Framework tree into filesDir/roms, preserving relative paths so
     * companion media stays next to its set.
     */
    private void importRomTree(Uri treeUri) {
        final File destination = new File(getFilesDir(), "roms");
        final int[] counts = new int[3]; // archives copied, media copied, already present
        walkRomTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri), "", destination, counts,
                    new HashSet<>(), 0);

        final int copied = counts[0];
        final int media = counts[1];
        final int existing = counts[2];
        runOnUiThread(() -> {
            final CharSequence message;
            if (copied > 0)
                message = getResources().getQuantityString(R.plurals.imported_roms, copied, copied, media);
            else if (existing > 0)
                message = getString(R.string.roms_up_to_date);
            else
                message = getString(R.string.no_roms_found);

            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            refreshLibrary();
        });
    }

    private static final int MAX_ROM_TREE_DEPTH = 16;

    private void walkRomTree(Uri treeUri, String documentId, String relativeDirectory, File destination,
                             int[] counts, Set<String> visited, int depth) {
        if (depth > MAX_ROM_TREE_DEPTH) {
            Log.w(TAG, "ROM folder nesting too deep at " + relativeDirectory);
            return;
        }
        if (!visited.add(documentId)) {
            Log.w(TAG, "Skipping already visited ROM folder " + relativeDirectory);
            return;
        }

        final String[] columns = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        };

        // A document URI describes a single document; listing a directory requires the
        // dedicated children URI.
        final Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId);
        try (Cursor cursor = getContentResolver().query(childrenUri, columns, null, null, null)) {
            if (cursor == null)
                return;

            Log.d(TAG, "ROM tree depth=" + depth + " dir='" + relativeDirectory + "' children=" + cursor.getCount());
            while (cursor.moveToNext()) {
                final String childDocumentId = cursor.getString(0);
                final String name = cursor.getString(1);
                final String mimeType = cursor.getString(2);
                final long size = cursor.isNull(3) ? -1 : cursor.getLong(3);
                if (childDocumentId == null || name == null)
                    continue;

                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType)) {
                    walkRomTree(treeUri, childDocumentId, relativeDirectory + name + "/", destination, counts,
                                 visited, depth + 1);
                } else {
                    final Uri childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocumentId);
                    importDocument(childUri, name, relativeDirectory, destination, counts, size);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not list " + childrenUri, e);
        }
    }

    private void importDocument(Uri documentUri, String name, String relativeDirectory, File destination,
                                int[] counts, long size) {
        final int dot = name.lastIndexOf('.');
        final String extension = (dot >= 0) ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        final int counter;
        if (extension.equals("zip") || extension.equals("7z")) {
            if (!ArcadeDuckNative.isKnownRomFile(name))
                return;
            counter = 0;
        } else if (extension.equals("chd")) {
            // Companion media lives in a directory named after its set, e.g. taiko2/nm-002.chd.
            final String setId = parentDirectoryName(relativeDirectory);
            if (setId.isEmpty() ||
                (!ArcadeDuckNative.isKnownGame(setId) && !ArcadeDuckNative.isKnownRomFile(setId + ".zip")))
            {
                return;
            }
            counter = 1;
        } else {
            return;
        }

        final File output = new File(destination, relativeDirectory + name);
        if (size >= 0 && output.isFile() && output.length() == size) {
            counts[2]++;
            return;
        }

        if (!copyDocument(documentUri, output)) {
            Log.w(TAG, "Failed to copy " + documentUri);
            return;
        }
        counts[counter]++;
    }

    private static String parentDirectoryName(String relativeDirectory) {
        if (relativeDirectory.isEmpty())
            return "";
        final String trimmed =
            relativeDirectory.endsWith("/") ? relativeDirectory.substring(0, relativeDirectory.length() - 1) :
                                              relativeDirectory;
        final int slash = trimmed.lastIndexOf('/');
        return (slash >= 0) ? trimmed.substring(slash + 1) : trimmed;
    }

    private boolean copyDocument(Uri uri, File output) {
        final File parent = output.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            return false;

        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null)
                return false;

            try (FileOutputStream out = new FileOutputStream(output)) {
                final byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1)
                    out.write(buffer, 0, read);
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Failed to copy " + uri, e);
            //noinspection ResultOfMethodCallIgnored
            output.delete();
            return false;
        }
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null)
            return;

        final String romPath = intent.getStringExtra(EXTRA_ROM_PATH);
        if (romPath == null || romPath.isEmpty())
            return;

        // Intent handling may run on any thread; the boot sequence updates the UI.
        runOnUiThread(() -> bootRomFile(new File(romPath)));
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
        if (mEditBar.getVisibility() == View.VISIBLE) {
            finishEditingControls();
        } else if (mMenuOverlay.getVisibility() == View.VISIBLE) {
            closeMenu();
        } else if (mSettingsView.getVisibility() == View.VISIBLE) {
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
