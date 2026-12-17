// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

package org.arcadeduck;

import android.content.res.AssetManager;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Thin Java binding for libarcadeduck.so.
 *
 * <p>The native methods are implemented in {@code src/arcadeduck-android/jni_bridge.cpp} and
 * registered by name from {@code JNI_OnLoad()}. If this class is renamed or moved, update the
 * {@code NATIVE_BRIDGE_CLASS} constant there as well.
 */
public final class NativeBridge {
    static {
        System.loadLibrary("arcadeduck");
    }

    /** Receives messages the native layer wants to show in the UI. */
    public interface HostMessageListener {
        void onHostMessage(String message);
    }

    private static volatile HostMessageListener sHostMessageListener;

    public static void setHostMessageListener(HostMessageListener listener) {
        sHostMessageListener = listener;
    }

    /** Called from JNI_OnLoad()-registered native code. Keep the name and signature. */
    @SuppressWarnings("unused")
    private static void onHostMessage(String message) {
        final HostMessageListener listener = sHostMessageListener;
        if (listener != null)
            listener.onHostMessage(message);
    }

    /** Receives OSD messages: action 0 = add, 1 = remove, 2 = clear. */
    public interface OSDMessageListener {
        void onOSDMessage(int action, String key, String message, float duration);
    }

    private static volatile OSDMessageListener sOSDMessageListener;

    public static void setOSDMessageListener(OSDMessageListener listener) {
        sOSDMessageListener = listener;
    }

    /** Called from JNI_OnLoad()-registered native code. Keep the name and signature. */
    @SuppressWarnings("unused")
    private static void onOSDMessage(int action, String key, String message, float duration) {
        final OSDMessageListener listener = sOSDMessageListener;
        if (listener != null)
            listener.onOSDMessage(action, key, message, duration);
    }

    /** Receives the FPS/speed/CPU/GPU overlay text; null or empty hides it. */
    public interface PerformanceStatsListener {
        void onPerformanceStats(String text);
    }

    private static volatile PerformanceStatsListener sPerformanceStatsListener;

    public static void setPerformanceStatsListener(PerformanceStatsListener listener) {
        sPerformanceStatsListener = listener;
    }

    /** Called from JNI_OnLoad()-registered native code. Keep the name and signature. */
    @SuppressWarnings("unused")
    private static void onPerformanceStats(String text) {
        final PerformanceStatsListener listener = sPerformanceStatsListener;
        if (listener != null)
            listener.onPerformanceStats(text);
    }

    /** Receives DualShock rumble strengths (0-255) for port 1 or 2. */
    public interface RumbleListener {
        void onRumble(int port, int large, int small);
    }

    private static volatile RumbleListener sRumbleListener;

    public static void setRumbleListener(RumbleListener listener) {
        sRumbleListener = listener;
    }

    /** Called from JNI_OnLoad()-registered native code. Keep the name and signature. */
    @SuppressWarnings("unused")
    private static void onRumble(int port, int large, int small) {
        final RumbleListener listener = sRumbleListener;
        if (listener != null)
            listener.onRumble(port, large, small);
    }

    private NativeBridge() {}

    /**
     * Initializes the emulator and starts its CPU thread. Resources are expected to be present
     * in {@code resourcesRoot}.
     *
     * @return true on success; see {@link #getLastError()} on failure.
     */
    public static native boolean init(String dataRoot, String resourcesRoot);

    /**
     * Same as {@link #init}, but extracts the resources bundled in the APK's assets into
     * {@code resourcesRoot} first. Blocks until initialization has finished.
     *
     * @return true on success; see {@link #getLastError()} on failure.
     */
    public static native boolean initWithAssets(String dataRoot, String resourcesRoot, AssetManager assetManager);

    /**
     * Boots an arcade ROM. Blocks until the system has booted, then emulation continues on the
     * native CPU thread.
     *
     * @return true on success; see {@link #getLastError()} on failure.
     */
    public static native boolean bootArcade(String romPath);

    /** Stops the running system. Blocks until the native side has shut it down. */
    public static native void stop();

    /** Stops the running system and tears down the native CPU thread. */
    public static native void shutdown();

    /** Current render surface size as {width, height}, or zeroes before boot. */
    public static native int[] getDisplaySize();

    /**
     * Attaches (or resizes) the renderer's EGL surface for the given Android Surface. Blocks
     * until the renderer has processed the change, so the Surface stays valid for the call.
     * May be called before initialization; the window is picked up when the renderer starts.
     * Returns a generation token to pass to {@link #clearSurface}.
     */
    public static native int setSurface(Surface surface, int width, int height);

    /**
     * Detaches the renderer from the Android Surface identified by the token returned from
     * {@link #setSurface}. Must return before the Surface is destroyed, so it blocks until
     * the EGL surface has been released. Ignored if a newer Surface has replaced it.
     */
    public static native void clearSurface(int generation);

    /** Enables or disables copying presented frames into the Remote Play capture queue. */
    public static native void setRemotePlayCaptureEnabled(boolean enabled, int width, int height);

    /**
     * Attaches the encoder input Surface for GPU capture, or detaches it when {@code surface} is
     * null. Detaching waits for the native capture thread to release its EGL surface, so the
     * Surface must stay valid until this returns. Returns false when the EGL handoff is not
     * available and the CPU readback path should be used instead.
     */
    public static native boolean setRemotePlayCaptureSurface(Surface surface, int width, int height);

    /** Copies the newest captured NV12 frame. info receives width, height and timestamp (us). */
    public static native int pollRemoteVideo(ByteBuffer buffer, long[] info, int timeoutMs);

    /** Enables or disables tapping the audio output for Remote Play. */
    public static native boolean setRemotePlayAudioEnabled(boolean enabled);

    /**
     * Copies queued interleaved stereo PCM frames. info receives {sample rate, timestamp (us)}.
     * Returns the number of frames copied.
     */
    public static native int pollRemoteAudio(ByteBuffer buffer, long[] info, int maxFrames, int timeoutMs);

    /** Sample rate of the audio currently being captured. */
    public static native int getRemotePlayAudioSampleRate();

    // --- netplay ---

    /** Starts the lockstep input exchange as player 1 or 2. */
    public static native void netplayStart(int localPlayer);

    public static native void netplayStop();

    public static native boolean netplayIsActive();

    public static native int netplayLocalPlayer();

    /** Hands the peer's pad state for a frame to the emulation thread. */
    public static native void netplayPushPeerInput(int frame, ByteBuffer data);

    /** Pops the next local pad state to send. Returns its frame, or -1. */
    public static native int netplayPollOutgoingInput(ByteBuffer data);

    public static native void netplayPushPeerCRC(int frame, int crc);

    /** Pops the next local state CRC. out receives {frame, crc}. */
    public static native boolean netplayPollOutgoingCRC(int[] out);

    /** Asks the emulation thread to save the current state at the next frame boundary. */
    public static native boolean netplayRequestStateSave(String path);

    public static native boolean netplayIsStateSaveComplete();

    /** Asks the emulation thread to load a received state and join as player 1 or 2. */
    public static native void netplayRequestStateLoad(String path, int localPlayer, boolean resetFirst);

    /** Lets a host held at the state-handover boundary continue. */
    public static native void netplayReleaseStateHold();

    /** Frames of input delay; absorbs the network round trip instead of stalling every frame. */
    public static native void netplaySetInputDelay(int frames);

    /** Game id of the running arcade set, e.g. "taiko2". */
    public static native String getRunningGameId();

    /** Writes the machine's NVRAM components into a directory as <prefix>.<id>.bin. */
    public static native boolean netplayDumpNVRAM(String directory, String prefix);

    /** Installs one NVRAM component received from the host. */
    public static native boolean netplayInstallNVRAM(String gameId, String componentId, ByteBuffer data);

    /** Selects whether the touch overlay acts as player 1 or player 2. */
    public static native void setTouchPlayer(int player);

    /**
     * Sets the state of a virtual-pad button. Touch controls and physical gamepads both feed
     * the same indices, see {@link VirtualPad}. Queued and delivered on the emulation thread.
     */
    public static native void setButton(int button, boolean pressed);

    /** Sets a virtual-pad axis value, see {@link VirtualPad}. */
    public static native void setAxis(int axis, float value);

    /** Physical gamepad button (controller 1 or 2), kept separate from the touch overlay mappings. */
    public static native void setGamepadButton(int controller, int button, boolean pressed);

    /** Physical gamepad axis (controller 1 or 2), kept separate from the touch overlay mappings. */
    public static native void setGamepadAxis(int controller, int axis, float value);

    /** Releases all held buttons and re-centers all axes, e.g. when the app loses focus. */
    public static native void releaseAllInputs();

    /** Pauses or resumes emulation. Blocks until the change has been applied. */
    public static native void setPaused(boolean paused);

    /** Sets the audio output volume (0-200) and unmutes. */
    public static native void setVolume(int volume);

    /** Mutes or unmutes audio output. */
    public static native void setMuted(boolean muted);

    /** Saves the running game's state to the given slot. */
    public static native boolean saveState(int slot);

    /** Loads the given slot's state into the running game. */
    public static native boolean loadState(int slot);

    /** Selects the GPU renderer used by the next boot: 0 = OpenGL ES, 1 = Vulkan, 2 = software. */
    public static native void setRendererPreference(int renderer);

    /** Sets the GPU resolution scale used by the next boot (1-16). */
    public static native void setResolutionScale(int scale);

    /** Aligns the game picture to the top of the window (true) or centers it (false). */
    public static native void setDisplayAlignment(boolean top);

    /** Sets the absolute light gun aim position, normalized to the game window. */
    public static native void setPointerPosition(float x, float y);

    /** Sets the picture aspect: 0 = 4:3, 1 = 16:9, 2 = fill the window. */
    public static native void setDisplayAspectRatio(int index);

    /** Changes the BIOS search directory (PS1 BIOS and arcade firmware archives). */
    public static native void setBiosFolder(String path);

    /** Lists PS1 BIOS images in a folder as "filename\tregion\tdescription". */
    public static native String[] listBiosImages(String folder);

    /** Forces a BIOS image (file name inside the BIOS folder) for a console region. */
    public static native void setBiosImage(int region, String filename);

    /** Sets the memory card image used in each controller port for the next boot. Empty ejects. */
    public static native void setMemoryCardPaths(String slot1, String slot2);

    /** Selects the PS1 pad type: 0 = auto, 1 = digital (0x41), 2 = analog DualShock (0x73). */
    public static native void setPadMode(int mode);

    /** Applies generic core settings. Each record is "section/key\tvalue". */
    public static native void setCoreSettings(String[] records);

    /** Configures the custom Vulkan driver; empty paths/names disable it. */
    public static native void setCustomDriver(boolean enabled, String driverDir, String driverName,
                                             String hookDir, String tempDir, String displayName, String version);

    /**
     * Arcade control names from the driver, resolved to the virtual button each one uses.
     * Each record is "display name\tb\tbutton index".
     */
    public static native String[] getArcadeInputTargets();

    /** Creates a formatted 128 KiB memory card image at the given path. */
    public static native boolean createMemoryCard(String path);

    /** Validates a raw memory card image and copies it to the destination. */
    public static native boolean importMemoryCard(String source, String destination);

    /** Checks that a file is a valid raw memory card image. */
    public static native boolean validateMemoryCard(String path);

    /**
     * Scans a directory for recognized ROM archives. Each record is tab-separated:
     * path, id, title, system, manufacturer, year, genre, status.
     */
    public static native String[] getGameLibrary(String romsDirectory);

    /** Scans a folder tree for PlayStation disc images, same record format as getGameLibrary(). */
    public static native String[] getPS1Library(String gamesDirectory);

    /** Returns true if the database recognizes this archive file name (e.g. "tekken.zip"). */
    public static native boolean isKnownRomFile(String fileName);

    /** Returns true if the database has a game with this id (e.g. "taiko2"). */
    public static native boolean isKnownGame(String gameId);

    /** Returns the database id for a ROM path, or an empty string if it is not recognized. */
    public static native String getGameId(String path);

    /** Returns the message for the most recent native failure, or an empty string. */
    public static native String getLastError();
}
