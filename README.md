# ArcadeDuck Android (unofficial)

An unofficial Android port of [ArcadeDuck](https://github.com/StillJC/ArcadeDuck), which is itself based on the final GPL-3.0-era codebase of [DuckStation](https://github.com/stenzek/duckstation).

> **This project is not affiliated with, endorsed by, or supported by StillJC (ArcadeDuck) or the DuckStation authors.** Please do not report problems with this app to them. Use this repository's issue tracker instead.

## What this is

An Android (ARM64) frontend and native layer for the ArcadeDuck emulation core. The Android app, native layer and build system are new code written for this project; the emulation core comes from ArcadeDuck and DuckStation.

It also **adds PS BIOS loading, DualShock controller support and PS1 game playback**, which the upstream ArcadeDuck desktop build does not provide. PS1 controller and memory card support was re-implemented with reference to the last GPL-era DuckStation sources (GPL-3.0).

The Android app's screens, controls, settings, LAN Play and build details are documented in [android/README.md](android/README.md).

## Features

- Game library with in-place ROM folder scanning (arcade and PS1)
- Renderers: OpenGL ES, Vulkan, software; optional custom Vulkan driver loading (experimental, verified on Adreno only)
- PS1: PS BIOS, two memory card slots, DualShock touch controller, PGXP
- Touch controls with layout editing, arcade peripheral mappings, touch "play as P2"
- Physical gamepads on port 1 and 2, per-game mapping, rumble and haptics
- LAN Play (arcade only): two devices run the same game frame-synchronously over the local network, exchanging only pad input; both must use the same MAME ROM set version
- VSync, frame pacing, on-screen display
- Remote Play (experimental): stream the running game to a second device

## Requirements

- `arm64-v8a` device, Android 8.0 (API 26) or newer, OpenGL ES 3.1 (Vulkan optional)
- Your own ROMs and PS BIOS files

## Building

No prebuilt binaries are distributed; build from source. The first build downloads and compiles all dependencies and takes a while. See [android/README.md](android/README.md) for the full steps.

## Status

A personal project, tested on a handful of Adreno devices only. Other GPUs are unverified. Expect rough edges.

## Development and AI assistance

This project was developed with heavy use of AI coding assistants. It has been tested on real hardware, but review the code before trusting it.

## What is not included

No ROMs, game images, PS BIOS files, or GPU driver packages are bundled or distributed. Supply your own, from sources you are legally entitled to use.

## License

Licensed under the **GNU General Public License v3.0 only**, the same as ArcadeDuck. Original copyright notices from ArcadeDuck, DuckStation and third-party components are kept in the source files, in `NOTICE` and in `THIRD-PARTY-LICENSES.txt`. Modified files carry modification notices.

## Credits

- **StillJC**: [ArcadeDuck](https://github.com/StillJC/ArcadeDuck)
- **Connor McLaughlin (stenzek) and DuckStation contributors**: [DuckStation](https://github.com/stenzek/duckstation)
- Third-party libraries: SDL2, zstd, libwebp, libpng, libjpeg-turbo, FreeType, cpuinfo, SoundTouch, Shaderc (with glslang, SPIRV-Tools, SPIRV-Headers), SPIRV-Cross, [libadrenotools](https://github.com/bylaws/libadrenotools), and others listed in `THIRD-PARTY-LICENSES.txt`.
