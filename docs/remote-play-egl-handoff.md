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

## Progress: shared-context capture thread (device-tested)

Instead of resurrecting the second-window-surface path, item 3 above was implemented:

- `remote_play_capture.cpp` no longer touches the render thread's surface. The render thread
  only GPU-blits the presented frame into a shared RGBA texture and inserts a `glFenceSync`.
- A dedicated capture thread creates a shared GL context whose EGL window surface is the
  MediaCodec input `Surface` (`ANativeWindow`), waits on the frame fence, blits the texture
  to the encoder surface, sets `eglPresentationTimeANDROID()` and swaps. The texture is
  protected in both directions: a write fence for the capture thread and a read fence for
  the render thread.
- `OpenGLContext::SetPresentationTime()` exposes `eglPresentationTimeANDROID()`.
- Shared contexts created for a window request `EGL_RECORDABLE_ANDROID` when the extension
  is present.
- `RemotePlayVideoEncoder` tries Surface input first (`COLOR_FormatSurface` +
  `createInputSurface()`), and falls back to the existing ByteBuffer/NV12 readback path if
  `NativeBridge.setRemotePlayCaptureSurface()` fails. The readback path is unchanged.
- `OpenGLDevice::EndPresent()` calls capture unconditionally on Android, so the capture
  module learns the render context even before a viewer connects; the GL state cache is
  invalidated only when capture actually changed state.

Measured on the OnePlus 5 host with the M2007J3SG viewer over Wi-Fi, 720 stream size:

```text
Remote Play EGL stats: cap = 3.1-4.1 ms (blit 0.3-0.4, wait 1.9-2.8, swap 0.7-0.9), dropped = 0
RemotePlayEncoder:     ~60 fps, ~4.9 Mbps (Surface input)
RemotePlayViewer:      ~50 fps decode, 0% loss, RTT 3-13 ms
```

The readback path used to report `cap = 6-12 ms` on the same host. Rotating the host in both
directions reattached the encoder surface (404x720 <-> 720x404) and the viewer kept decoding
without reconnecting. Disconnecting stopped the capture thread cleanly, and reconnecting
started it again. The host picture stayed correct throughout (checked from host screenshots
during streaming).

Remaining work:

- Exercise the readback fallback on device (force `SetCaptureSurface()` to fail) to confirm
  the reorganized Java fallback path.
- If `eglCreateWindowSurface()` rejects the encoder Surface on another device, choose a
  config from the encoder window's native format (`EGL_ANDROID_recordable` is already
  requested when available); otherwise the readback fallback is used.
- Vulkan capture is still not implemented.
- Detaching joins the capture thread. If `eglSwapBuffers()` blocks for more than two
  seconds the thread is detached (and keeps the `ANativeWindow` reference) so the Java
  Surface is never released underneath EGL.

## Progress: Vulkan capture (readback)

The Vulkan renderer now feeds Remote Play through the existing NV12 queue:

- `VulkanSwapChain` requests `VK_IMAGE_USAGE_TRANSFER_SRC_BIT` when the surface supports
  it (`SupportsTransferSrc()`), which is needed to read the presented image.
- `VulkanDevice::EndPresent()` records a capture pass into the same command buffer:
  the swap chain image is transitioned to transfer source, blitted (aspect-preserving)
  into an offscreen RGBA8/BGRA8 image at the stream size, and copied into a host-visible
  staging buffer.
- There are `NUM_COMMAND_BUFFERS` staging buffers, one per frame slot. The buffer for the
  current slot is converted to NV12 (and pushed to the queue) at the start of
  `EndPresent()`, three frames after it was filled. `BeginCommandBuffer()` has already
  waited for that slot's fence, so the CPU never waits on the GPU.
- `RemotePlay::PushCapturedFrame()` does the NV12 conversion for the Vulkan path;
  `RemotePlay::ComputeCaptureDrawRect()` shares the letterbox math with the GL path.
- Under Vulkan `SetCaptureSurface()` fails (there is no GL render context), so
  `RemotePlayVideoEncoder` automatically falls back to ByteBuffer input and enables the
  readback capture. The EGL capture thread is not used.

Measured on the OnePlus 5 host with the M2007J3SG viewer over Wi-Fi, 720 stream size:

```text
VulkanDevice:    Remote Play: Vulkan capture target created at 404x720
RemotePlayEncoder: 30-58 fps depending on scene, ~5 Mbps, enc ~10 ms
RemotePlayViewer:  matching fps, 0% loss, RTT 3-8 ms
```

Rotating the host in both directions recreated the Vulkan capture target
(404x720 <-> 720x404) and restarted the encoder; the viewer kept decoding. The host
picture stayed correct.

Remaining work:

- The ByteBuffer encoder input path caps throughput below the 60 fps the GL Surface
  input path reached. The next step is the GPU handoff for Vulkan: render into an
  `AHardwareBuffer`-backed `VkImage`, import it as an `EGLImage` in the GL capture thread,
  and draw it into the encoder Surface. Synchronization would be a Vulkan fence (or an
  exported sync FD via `EGL_ANDROID_native_fence_sync`) plus a GL read fence.
- `cap` is reported as 0 ms in Java for the Vulkan path (the readback time is not
  measured); add timing if the numbers are needed.
- The Vulkan path needs a swap chain with transfer source support and an RGBA8/BGRA8
  surface format; otherwise capture is disabled with a warning.
- Vulkan capture is CPU-conversion work on the render thread; moving it to a worker
  thread would reduce frame jitter.
