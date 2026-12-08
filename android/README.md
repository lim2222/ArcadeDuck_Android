# ArcadeDuck Android frontend

This is the Android app shell for the native layer in `src/arcadeduck-android`. It hosts a
`SurfaceView`, drives the JNI entry points in `libarcadeduck.so`, and provides a game library,
settings and in-game menu backed by the native arcade database.

## Requirements

- Android SDK with platform 36 (`compileSdk 36`) and matching build-tools
- JDK 17
- Gradle 8.13 or newer (the build uses Android Gradle Plugin 8.13.2)
- An `arm64-v8a` device running Android 8.0 (API 26) or newer with OpenGL ES 3.1
  (Vulkan is supported as an alternative renderer on devices that provide it)

## Building

1. Build the native layer first (Linux/WSL with the NDK, see `scripts/build-android.sh`):

   ```sh
   bash scripts/build-android.sh
   ```

   This produces `build-android/src/arcadeduck-android/libarcadeduck.so`.

2. Point the app at your SDK, either with `ANDROID_HOME` or with `android/local.properties`:

   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```

3. Build the APK:

   ```sh
   cd android
   gradle :app:assembleDebug
   ```

   The APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`.

4. Install and run on a connected device:

   ```sh
   adb install -r android/app/build/outputs/apk/debug/app-debug.apk
   ```

Then push a ROM folder (for example `adb push roms /sdcard/Download/`), open ArcadeDuck, tap **+**
and pick the folder. It is scanned in place and its games appear in the library; tap a card to
boot one. Nothing is copied into app storage.

## Layout

- `app/src/main/java/org/arcadeduck/ArcadeDuckNative.java` – JNI declarations matching
  `src/arcadeduck-android/jni_bridge.cpp`.
- `app/src/main/java/org/arcadeduck/MainActivity.java` – Surface lifecycle, ROM import, gamepad
  events, in-game menu, screen switching.
- `app/src/main/java/org/arcadeduck/LibraryView.java` – game grid with add-ROM and settings
  actions.
- `app/src/main/java/org/arcadeduck/GameCoverView.java` – generated gradient covers, or a user
  image from `filesDir/covers/<game id>.png` (`.jpg`/`.webp` also work).
- `app/src/main/java/org/arcadeduck/SettingsView.java` – audio, display and emulation settings.
- `app/src/main/java/org/arcadeduck/GameInfo.java` / `Prefs.java` / `Ui.java` – library model,
  persisted settings and the shared design tokens.
- `app/src/main/java/org/arcadeduck/TouchControlsView.java` – on-screen D-pad, action buttons,
  Start and Coin.
- `app/src/main/java/org/arcadeduck/VirtualPad.java` – button/axis indices shared with
  `src/arcadeduck-android/android_input_source.h`.
- `app/build.gradle` – packages `libarcadeduck.so` from `build-android/` and the resources from
  `data/resources/` into the APK.

## How it works

- `surfaceChanged()` calls `setSurface()`, `surfaceDestroyed()` calls `clearSurface()`. Both
  block until the render thread has processed the change, as the Android Surface lifecycle
  requires.
- On first launch the native layer extracts the APK assets into `filesDir/resources`.
- The ROM folder picker selects a directory. Android 11+ needs "All files access"
  (`MANAGE_EXTERNAL_STORAGE`) to read it; Android 10 and older use the read-storage permission.
- The library scans that directory (recursively) in place through the native arcade database and
  shows each game's title, system and year. Nothing is copied into app storage, and companion
  CHD media is resolved next to its set. Games whose required ROMs, BIOS or media are missing
  are hidden.
- All native calls are serialized on one `ArcadeDuckNative` worker thread, so a stop from an old
  activity always completes before a boot from a new one.
- Output is rendered with OpenGL ES 3.1 through EGL into the Surface, or with Vulkan
  when selected in the settings. The software renderer presents through the same GPU device.
- Audio output uses the native AAudio API. SDL's Android audio driver is not used, because it
  depends on SDL's Java glue classes, which this frontend does not ship.
- Input comes from the touch overlay and from physical gamepads (key, hat and axis events).
  Both feed the `Android` input source through JNI; the Android host installs default
  `ArcadeControllerPort1` bindings for them.
- While a game is running, the MENU button opens an in-game menu that pauses emulation and
  offers save/load state, volume and mute controls, resume, and exiting back to the ROM picker.
  Backgrounding the app pauses emulation until it returns.

## Developer hooks

`MainActivity` accepts an optional `rom_path` string extra that boots a ROM already in the
app's storage (used for automation; the normal flow is the ROM picker):

```sh
adb shell am start -n org.arcadeduck/.MainActivity \
  --es rom_path /data/user/0/org.arcadeduck/files/roms/game.zip
```

## Limitations

- Only `arm64-v8a` is supported.
- There is no audio-device selection UI yet.
- The ROM folder is read in place, so the app needs broad storage access on Android 11+. Older
  builds copied ROMs into app storage; Settings → "Clear imported ROMs" deletes those copies.
- A Surface change that happens while a ROM is still booting can block the UI thread until boot
  finishes. Normal play and rotation are handled per frame.
- ROMs are user-supplied and are not bundled with the app.
