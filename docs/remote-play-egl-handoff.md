<!-- SPDX-FileCopyrightText: 2026 lim2222 -->
<!-- SPDX-License-Identifier: GPL-3.0-only -->

# Remote Play: EGL capture handoff

Branch `remote-play`, repository `C:\ArcadeDuck`. Work locally, never push.
Submitting identity: `lim2222 <johnlky222@gmail.com>`.
Last commit at handoff: `c994fad Retry encoder tuning one key at a time`.

Do not read or copy `C:\ARMSX1`. DuckStation may only be consulted through
pre-2024-09-01 upstream revisions (for example `0945a9a27`).

## Goal

Make the EGL/second-window capture path usable, or prove it is not worth it and keep the
CPU readback path. The measurable goal is a lower `cap` time in the Remote Play encoder
stats without corrupting the host display.

Current readback path (works, no host corruption):

- `src/util/remote_play_capture.cpp`
  - GPU `glBlitFramebuffer` into a stream-sized FBO
  - `glReadPixels` of the FBO
  - RGBA to NV12 on the CPU
  - newest-frame queue polled by Java (`NativeBridge.pollRemoteVideo`)
- Java `RemotePlayVideoEncoder` encodes NV12 through MediaCodec ByteBuffer input.

Observed stats with the readback path on OnePlus 5 host:

```text
cap = 6-12 ms
enc = 8-9 ms (dual encoder threads)
```

## The EGL problem

The earlier implementation switched the existing GL context from the display
`EGLSurface` to a second `EGLSurface` created from the MediaCodec input Surface,
drew the copied frame there, swapped, and switched back.

Symptoms seen on device:

- The first viewer connection garbled the host picture.
- Disconnecting the viewer restored it.
- Rotation often left the viewer black, green, or with colour speckles.
- Repeated host rotations were needed before the viewer recovered.
- Some attempts made audio sound slowed down ("man voice") because the encoder
  callback size was changed; that was reverted.

Attempts already made, all committed in history:

| Commit | Attempt | Result |
|---|---|---|
| `1e40ea6` | Second EGLSurface blit | Host garbled |
| `5e39b18` | Swap main surface before the capture blit | Still garbled |
| `22d644a` | Invalidate `OpenGLDevice` state cache after capture | Still garbled |
| `19ee413` | Direct `glReadPixels`, no second surface | Clean, slower |
| `83ced72` | GPU scale into a small FBO before readback | Kept |
| `735b6cb` | Explicit save/restore of GL state around capture | Kept |
| `a34700e` | Hold frame mutex and store frame size with data | Fixed a real race |
| `84f0d0b` | Keep viewer decoder alive across stream changes | Rotation stable |

The second EGLSurface path is not present in the current tree. `OpenGLContext` still has the
secondary-surface API (`CreateWindowSurface`, `MakeCurrentSurface`, `SwapSurface`,
`DestroyWindowSurface`, `GetCurrentSurface`) and `OpenGLContextEGL` implements it. Nothing
calls it at the moment.

## What to investigate first

1. Reproduce with both devices connected over USB. Use a game running on the OnePlus 5 host
   (GLES renderer) and the RedMagic as viewer. Watch:
   - host picture
   - `adb logcat -s RemotePlayEncoder RemotePlayViewer RemotePlayCapture`
2. Check whether the garbling is caused by:
   - making a different surface current for the same context,
   - an EGLConfig mismatch between the display Surface and MediaCodec input Surface,
   - losing the display back buffer when switching surfaces,
   - or the GL state/cache left by the blit.
3. Stronger alternative to test: create a **shared context on a dedicated capture thread**
   instead of switching surfaces on the render thread. The render thread keeps its surface
   current; the capture thread has the encoder Surface and a shared texture. Synchronize
   with fences (`EGL_KHR_fence_sync` / `glFenceSync`).
4. Another alternative: capture into an `AHardwareBuffer` on the GPU, create an
   `EGLImage` and import it as a texture in the encoder Surface context. This is the
   ARMSX2 approach and avoids switching the main surface. Only the architecture was
   studied from the allowed ARMSX2 files; write our own implementation.

## Acceptance

- Host display stays correct on first connect and while the viewer streams.
- Rotation in either direction does not require a viewer reconnect.
- `cap` drops meaningfully versus the readback path (report the numbers).
- If the EGL path cannot be made reliable, document why and keep the readback path.

## Useful context

- Renderer present points:
  - GLES: `OpenGLDevice::EndPresent()` in `src/util/opengl_device.cpp`,
    `OpenGLContextEGL::SwapBuffers()` in `src/util/opengl_context_egl.cpp`.
  - Vulkan: `VulkanDevice::EndPresent()` / `SubmitPresent()` in `src/util/vulkan_device.cpp`.
- Stream size: long side 1280/960/720, chosen in the in-game menu.
- Stats are logged by `RemotePlayEncoder` and `RemotePlayViewer`.
- Current viewer decoder teardown is avoided; `mResetAssembly` is handled by the receiver.
- Build: `cd android; .\gradlew.bat assembleDebug`.
- Install: `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`.
- The two test phones switch USB ports often; run `adb devices -l` before each command.
