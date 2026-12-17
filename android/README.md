# <App name>

An unofficial Android port of [ArcadeDuck](https://github.com/StillJC/ArcadeDuck), which is itself based on the final GPL-3.0-era codebase of [DuckStation](https://github.com/stenzek/duckstation).

> **This project is not affiliated with, endorsed by, or supported by StillJC (ArcadeDuck) or the DuckStation authors.** Please do not report problems with this app to them. Use this repository's issue tracker instead.

## What this is

- An Android (ARM64) frontend and native layer for the ArcadeDuck emulation core, with OpenGL ES, Vulkan and software renderers, optional custom Vulkan driver loading, touch and gamepad controls, and a game library.
- It also **adds PS BIOS loading, DualShock controller support and PS1 game playback**, which the upstream ArcadeDuck desktop build does not provide. PS1 controller and memory card support was re-implemented with reference to the last GPL-era DuckStation sources (GPL-3.0). These additions are specific to this port.
- The native layer, Android app and build system are new code written for this project. The emulation core comes from ArcadeDuck and DuckStation.

## Development and AI assistance

This project was developed with heavy use of AI coding assistants. It has been tested on real hardware (Adreno), but expect rough edges and review the code before trusting it.

## What is not included

No ROMs, game images, PS BIOS files, or GPU driver packages are bundled or distributed. You must supply your own, from sources you are legally entitled to use.

## License

Licensed under the **GNU General Public License v3.0 only**, the same as ArcadeDuck. Original copyright notices from ArcadeDuck, DuckStation and third-party components are kept in the source files, in `NOTICE` and in `THIRD-PARTY-LICENSES.txt`. Modified files carry modification notices. This repository is the corresponding source for any build of this app; prebuilt binaries are not distributed.

## Credits

- **StillJC** – [ArcadeDuck](https://github.com/StillJC/ArcadeDuck)
- **Connor McLaughlin (stenzek) and DuckStation contributors** – [DuckStation](https://github.com/stenzek/duckstation)
- Third-party libraries: SDL2, zstd, libwebp, libpng, libjpeg-turbo, FreeType, cpuinfo, SoundTouch, Shaderc (with glslang, SPIRV-Tools, SPIRV-Headers), SPIRV-Cross, [libadrenotools](https://github.com/bylaws/libadrenotools), and others listed in `THIRD-PARTY-LICENSES.txt`.

## Features

- **Game library**: arcade sets and PS1 disc images (`.cue`, `.chd`, `.iso`, `.pbp`, `.m3u`), All/Arcade/PS1 filters, title search, custom covers, and long-press actions for covers and per-game settings.
- **PS1 support (added by this port)**: PS BIOS selection, two memory-card slots (create, import, erase), DualShock pads on both SIO0 controller ports, disc playback, per-game settings, and rumble on gamepads that Android exposes a vibrator for.
- **Renderers**: OpenGL ES, Vulkan (including a user-imported Vulkan driver) and software; resolution scale, aspect ratio, display alignment, deinterlacing, crop, scaling, texture filtering, PGXP, true colour and the other core rendering options.
- **Touch controls**: editable on-screen layout with per-game and per-orientation positions, sizes, opacity, visibility and margins; presets for Taiko Drum, Arcade Stick, Twin Stick, D-Pad, Dance Pad, Touch Lightgun, Steering Wheel, DS Controller and Custom Controller; a Map tool for assigning any target, including arcade control names and DS analog axes.
- **Physical controllers**: two gamepads with separate P1/P2 mappings (`Pad1Gamepad`/`Pad2Gamepad`), manual capture or auto-map, per-game configuration, UI navigation, rumble, and an extra button for the in-game menu.
- **Arcade peripherals**: control layouts for drums, guitar, dance pads, fishing reels, steering wheels and pedals, light guns, punch pads, mahjong panels and other cabinet controls.
- **Audio**: AAudio output, volume/mute, surround expansion, time-stretch mode, buffer and latency targets, fast-forward volume and arcade gain.
- **In-game menu**: resume, save/load state, controller preset and pad mode, analog toggle, stick as D-pad, Play As P2 for the touch overlay, OSD on/off, haptics, volume/mute and exit.
- **LAN Play (arcade only)**: two players over the local network, each phone running the game locally in lockstep and exchanging only pad input. Both players must use the same MAME ROM set version (identical ROM CRCs), the same core build and the same emulation settings.
- **OSD**: performance statistics (FPS, speed, CPU/GPU, frame times, resolution, latency), top-left/top-right position and an on/off toggle.
- **Hotkeys**: the extra in-game-menu button is configurable; the rest of the core hotkey list is not exposed in the Android UI yet.
- **Other**: per-game settings saved as INI in the application folder, custom Vulkan driver management with crash protection, portrait/landscape layouts, and pause-on-background.

## Android frontend details

This is the Android app shell for the native layer in `src/arcadeduck-android`. It hosts a
`SurfaceView`, drives the JNI entry points in `libarcadeduck.so`, and provides a game library,
settings and in-game menu backed by the native arcade database.

## LAN Play

LAN Play keeps two ArcadeDuck instances on the same emulated frame and exchanges only pad
input, in the spirit of MAME's netplay: lockstep with a start-of-session state handover
from the host and a periodic state CRC to detect desyncs.

- **Arcade only.** PS1 games cannot use LAN Play: disc images are matched by a whole-image
  hash, and different dumps of the same game (or different cue sheets) would either be
  refused or silently desync.
- **Both players must use the same MAME ROM set version.** Arcade sets are identified by
  their ROM CRCs, so a set built from a different MAME release usually contains different
  ROMs even when the game still boots, which desyncs immediately.
- Both phones need the same game in their library, the same BIOS files and the same
  emulation settings. The state handover is refused when the ROM, BIOS, media, machine
  configuration, CPU execution mode or clock settings differ; matching the remaining
  settings (renderer options, audio buffer sizes) is up to the players.
- **Joining syncs before boot.** Long-press a game card and pick LAN Play: the host starts
  the game and shows its IP and pairing code; the guest enters them, receives the host's
  NVRAM components, boots the same game with them installed and only then loads the host's
  save state at a frame boundary. Loading a state into a machine that booted with
  different persistent devices (NAND, EEPROM) fails, which is why NVRAM is installed
  first.
- Because both machines run the game, each player sees their own local picture and hears
  their own local audio; only inputs travel over the network.
- **Input delay is chosen automatically.** At join time the client measures the round trip
  with a few probes and both machines delay every pad input by the same number of frames,
  so frames do not stall waiting for the peer (0 frames on a fast local network).
- When a desync is detected, each side writes its per-section state hashes to
  `<DataRoot>/netplay/desync-<frame>-p<player>.parts` so the first diverging component can
  be identified.

## Requirements

- Android Studio (with SDK platform 36)
- Git
- JDK 17 (Android Studio's bundled JBR works)
- An `arm64-v8a` device running Android 8.0 (API 26) or newer with OpenGL ES 3.1
  (Vulkan is supported as an alternative renderer on devices that provide it)

The Android SDK, NDK and CMake are downloaded automatically by the Android Gradle
Plugin. The Gradle wrapper is committed, so no Gradle installation is needed.

## Building from source (Android)

1. Clone the repository:

   ```sh
   git clone -b android-frontend https://github.com/lim2222/ArcadeDuck_Android.git
   ```

   在 Windows 上请克隆到较短的路径（例如 `C:\`），避免长路径问题。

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
  "name": "Example Driver",
  "description": "Example custom Vulkan driver package",
  "author": "Example Author",
  "packageVersion": "example",
  "vendor": "example",
  "driverVersion": "1.2.3-example",
  "minApi": 27,
  "libraryName": "vulkan.example.so"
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

Attach `adb logcat` output filtered for `ArcadeDuck` (or `arcadeduck.log` in the
application data folder). Useful lines
include `Custom Vulkan driver ...`, `Graphics Driver Info`, `Vendor ID`, `deviceName`,
`driverVersion` and `Enabled device extensions`. If the app crashed while starting the
driver, the next launch automatically switches back to the system Vulkan driver and shows
a toast.

Shader and pipeline caches are separated by driver name and version, so switching drivers
does not reuse stale caches.

## Layout

- `app/src/main/java/org/arcadeduck/NativeBridge.java` – JNI declarations registered by
  `src/arcadeduck-android/jni_bridge.cpp`.
- `app/src/main/java/org/arcadeduck/MainActivity.java` – Surface lifecycle, library/settings
  screens, gamepad events, in-game menu and screen switching.
- `app/src/main/java/org/arcadeduck/LibraryView.java` – game grid with add-ROM and settings
  actions.
- `app/src/main/java/org/arcadeduck/GameCoverView.java` – generated gradient covers, or a user
  image from `<application folder>/covers/<game id>.png` (`.jpg`/`.webp` also work).
- `app/src/main/java/org/arcadeduck/SettingsView.java` – audio, display and emulation settings.
- `app/src/main/java/org/arcadeduck/GameInfo.java` / `Prefs.java` / `Ui.java` – library model,
  persisted settings and the shared design tokens.
- `app/src/main/java/org/arcadeduck/TouchControlsView.java` – editable on-screen controls:
  D-pad, action buttons, Start/Coin, sticks, light gun, drum, wheel/pedals, dance pad and the
  DS-specific buttons.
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
  when selected in the settings. Vulkan uses the system driver unless a custom driver is
  selected. The software renderer presents through the same GPU device.
- Audio output uses the native AAudio API (or the null backend). SDL's Android audio driver is
  not used, because it depends on SDL's Java glue classes, which this frontend does not ship.
- Input comes from the touch overlay and from up to two physical gamepads (key, hat and axis
  events). They feed separate `Android` input sources through JNI: `Android-0` for touch P1,
  `Android-1/2` for gamepads 1/2 and `Android-3` for touch P2. The Android host installs
  default arcade and PS1 pad bindings for each.
- Gamepads also navigate the Android UI while the library, settings, control editor or
  in-game menu is open: D-pad moves focus, A/Start confirms and B goes back.
- The in-game menu opens from the left-edge swipe, the Back button, or the mapped extra
  gamepad button. It pauses emulation and offers save/load state, controller presets, pad
  mode, OSD/haptics toggles, volume/mute, resume and exit. Backgrounding the app pauses
  emulation until it returns.

## Developer hooks

`MainActivity` accepts an optional `rom_path` string extra that boots a ROM or disc image
directly (used for automation; the normal flow is the library). It is handled in release
builds as well, not only in debug builds:

```sh
adb shell am start -n org.arcadeduck/.MainActivity \
  --es rom_path /storage/emulated/0/roms/arcade2/taiko2.zip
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
