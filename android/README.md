# ArcadeDuck Android frontend

This is the Android app shell for the native layer in `src/arcadeduck-android`. It hosts a
`SurfaceView`, drives the JNI entry points in `libarcadeduck.so`, and provides a game library,
settings and in-game menu backed by the native arcade database.

## Requirements

- Android Studio (with SDK platform 36)
- Git
- JDK 17 (Android Studio's bundled JBR works)
- An `arm64-v8a` device running Android 8.0 (API 26) or newer with OpenGL ES 3.1
  (Vulkan is supported as an alternative renderer on devices that provide it)

The Android SDK, NDK and CMake are downloaded automatically by the Android Gradle
Plugin. The Gradle wrapper is committed, so no Gradle installation is needed.

## Building from source (Android)

1. Clone the repository (a short path such as `C:\ArcadeDuck` avoids Windows long-path
   problems):

   ```sh
   git clone <repository> ArcadeDuck
   ```

2. Open the `android/` directory in Android Studio, or build from a terminal:

   ```sh
   cd android
   ./gradlew assembleDebug
   ```

   On Windows PowerShell, `.\gradlew.bat assembleDebug` works as well.

3. The first build needs internet access: it downloads Gradle, the Android Gradle
   Plugin, NDK `27.2.12479018`, CMake `3.22.1`, and every third-party dependency
   (SDL2, zstd, libwebp, libpng, libjpeg-turbo, freetype, cpuinfo, SoundTouch,
   Shaderc and its SPIR-V dependencies), then builds them from source. Expect roughly
   30-40 minutes on an 8-core machine. Later builds are incremental (about a minute).

4. The APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`.
   Install it on a connected device with:

   ```sh
   adb install -r android/app/build/outputs/apk/debug/app-debug.apk
   ```

Dependency sources are cached in `build/android-deps`. Delete that directory to force a
clean dependency download/build. The native object files live in `android/app/.cxx`.

`scripts/build-android.sh` and `scripts/deps/build-dependencies-android.sh` are kept as
optional manual/WSL build helpers; they are no longer required to build the APK.

### Common errors

- **Path too long (Windows)**: enable long paths (`HKLM\SYSTEM\CurrentControlSet\Control\FileSystem\LongPathsEnabled=1`)
  or clone to a short path. The dependency sources use `build/android-deps`, but the
  `.cxx` output tree is still deep.
- **`gradlew` will not run**: line endings are normalized by `.gitattributes`
  (`gradlew` LF, `gradlew.bat` CRLF). If your checkout is old, run
  `git config core.autocrlf` and re-checkout.
- **NDK/CMake not found**: Android Studio downloads them automatically. If not, install
  NDK `27.2.12479018` and CMake `3.22.1` from the SDK Manager.
- **Dependency download fails**: the first build needs access to GitHub,
  sourceforge, savannah and codeberg. A proxy or offline machine will fail in
  `FetchContent`.

Then push a ROM folder (for example `adb push roms /sdcard/Download/`), open ArcadeDuck, tap **+**
and pick the folder. It is scanned in place and its games appear in the library; tap a card to
boot one. Nothing is copied into app storage.

## Changing the applicationId or package name

`applicationId` is the install identity and `namespace` is the Java package used for
`R` and relative manifest names. They are independent:

- `android/app/build.gradle`: `namespace` is set once at the top of the `android`
  block, and `applicationId` is set only in `defaultConfig`.
- `android/app/src/main/java/<package>/`: move the Java sources and update every
  `package` declaration.
- `android/app/src/main/AndroidManifest.xml`: activity names are relative
  (`.MainActivity`) and follow `namespace`; explicit names must be updated.
- `src/arcadeduck-android/jni_bridge.cpp`: `NATIVE_BRIDGE_CLASS` is the only
  hard-coded JNI class path. Update it when the class or package moves.
- `android/app/src/main/java/org/arcadeduck/NativeBridge.java`: keep the class name
  in sync with `NATIVE_BRIDGE_CLASS`.
- `android/app/proguard-rules.pro`: the `-keepclasseswithmembernames` rule is
  package-agnostic, but keep it so R8 cannot rename the native methods.

Changing `applicationId` creates a new app identity: existing SharedPreferences
(including the external application folder), covers and memory-card settings are not
inherited. Resource files and the native library name do not need changes.

## Custom Vulkan drivers

The renderer can load a user-supplied Vulkan driver through libadrenotools. This is
experimental. It has been verified on Adreno (Snapdragon, Adreno 650); Mali, PowerVR and
other GPUs are unverified. No driver is bundled with the app.

Open **Settings → Custom Vulkan Driver** to import, select or delete a driver.
**Renderer → Vulkan** then uses the selected driver automatically, falling back to the
system Vulkan driver if it cannot be loaded (and to OpenGL ES if Vulkan itself fails).
The driver takes effect on the next game launch.

### Driver package format

A `.zip` (any extension is fine, the picker accepts everything and the importer
validates it) with `meta.json` at the root:

```json
{
  "schemaVersion": 1,
  "name": "Custom Android 10 @24.1.0",
  "description": "Custom Mesa Compatibility Driver for Android 10",
  "author": "example",
  "packageVersion": "Commit #177b4c8",
  "vendor": "(11/1/23)",
  "driverVersion": "24.1.0-devel",
  "minApi": 27,
  "libraryName": "vulkan.adtunip.so"
}
```

- Required by the importer: `name` and `libraryName`.
- `libraryName` must name a `.so` present in the zip.
- `driverVersion` (or `packageVersion`) is shown in the UI.
- `minApi` is checked against the device API level.
- Any other `.so` in the package is extracted next to the driver so its dependencies can be found.

Drivers are extracted into app-private storage (`files/drivers/<name>`), never into the
APK. The libadrenotools hook libraries (`libhook_impl.so`, `libmain_hook.so`,
`libfile_redirect_hook.so`) are packaged in the APK and extracted to `nativeLibraryDir`,
which requires `useLegacyPackaging = true`.

### Reporting driver problems

Attach `adb logcat` output filtered for `ArcadeDuck` (or the app log file). Useful lines
include `Custom Vulkan driver ...`, `Graphics Driver Info`, `Vendor ID`, `deviceName`,
`driverVersion` and `Enabled device extensions`. If the app crashed while starting the
driver, the next launch automatically switches back to the system Vulkan driver and shows
a toast.

Shader and pipeline caches are separated by driver name and version, so switching drivers
does not reuse stale caches.

## Layout

- `app/src/main/java/org/arcadeduck/NativeBridge.java` – JNI declarations registered by
  `src/arcadeduck-android/jni_bridge.cpp`.
- `app/src/main/java/org/arcadeduck/MainActivity.java` – Surface lifecycle, ROM import, gamepad
  events, in-game menu, screen switching.
- `app/src/main/java/org/arcadeduck/LibraryView.java` – game grid with add-ROM and settings
  actions.
- `app/src/main/java/org/arcadeduck/GameCoverView.java` – generated gradient covers, or a user
  image from `<application folder>/covers/<game id>.png` (`.jpg`/`.webp` also work).
- `app/src/main/java/org/arcadeduck/SettingsView.java` – audio, display and emulation settings.
- `app/src/main/java/org/arcadeduck/GameInfo.java` / `Prefs.java` / `Ui.java` – library model,
  persisted settings and the shared design tokens.
- `app/src/main/java/org/arcadeduck/TouchControlsView.java` – on-screen D-pad, action buttons,
  Start and Coin.
- `app/src/main/java/org/arcadeduck/VirtualPad.java` – button/axis indices shared with
  `src/arcadeduck-android/android_input_source.h`.
- `app/build.gradle` – builds the native layer with `externalNativeBuild` and packages the
  resources from `data/resources/` into the APK.

## How it works

- `surfaceChanged()` calls `setSurface()`, `surfaceDestroyed()` calls `clearSurface()`. Both
  block until the render thread has processed the change, as the Android Surface lifecycle
  requires.
- On first launch the native layer extracts the APK assets into the application data
  folder's `resources` directory.
- The ROM folder picker selects a directory. Android 11+ needs "All files access"
  (`MANAGE_EXTERNAL_STORAGE`) to read it; Android 10 and older use the read-storage permission.
- The library scans that directory (recursively) in place through the native arcade database and
  shows each game's title, system and year. Nothing is copied into app storage, and companion
  CHD media is resolved next to its set. Games whose required ROMs, BIOS or media are missing
  are hidden.
- All native calls are serialized on one `NativeBridge` worker thread, so a stop from an old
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
- The ROM folder is read in place, so the app needs broad storage access on Android 11+.
  Very old builds copied ROMs into app storage; delete any leftovers through Android's
  app storage settings.
- A Surface change that happens while a ROM is still booting can block the UI thread until boot
  finishes. Normal play and rotation are handled per frame.
- ROMs are user-supplied and are not bundled with the app.
