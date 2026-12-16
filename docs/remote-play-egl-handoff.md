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
- Vulkan capture is implemented below (AHB handoff, with the readback fallback).
- Detaching joins the capture thread. If `eglSwapBuffers()` blocks for more than two
  seconds the thread is detached (and keeps the `ANativeWindow` reference) so the Java
  Surface is never released underneath EGL.

## Progress: Vulkan capture (AHB handoff, readback fallback)

Vulkan feeds Remote Play in two ways.

Readback (fallback, used when the hardware buffer handoff is unavailable):

- `VulkanSwapChain` requests `VK_IMAGE_USAGE_TRANSFER_SRC_BIT` when the surface supports
  it (`SupportsTransferSrc()`), which is needed to read the presented image.
- `VulkanDevice::EndPresent()` blits the presented image (aspect-preserving) into an
  offscreen RGBA8/BGRA8 image at the stream size and copies it into a host-visible staging
  buffer. There is one staging buffer per command buffer slot; it is converted to NV12
  three frames later, after that slot's fence has been waited on, so the CPU never waits
  on the GPU.
- `RemotePlay::PushCapturedFrame()` does the NV12 conversion for this path.

Hardware buffer handoff (preferred, used when the device supports it):

- `SetCaptureSurface()` also works without a GL render context: the capture thread creates
  a standalone GL context on the encoder Surface (the Vulkan renderer has no GL context to
  share with).
- `VulkanDevice` renders the presented image into one of three `AHardwareBuffer`s
  (1280x1280, RGBA8, GPU sampled + framebuffer usage) imported as `VkImage`s through
  `VK_ANDROID_external_memory_android_hardware_buffer`. Queue family ownership is
  transferred from `VK_QUEUE_FAMILY_FOREIGN_EXT` for each use.
- The capture thread imports each buffer as an `EGLImage` external texture
  (`eglGetNativeClientBufferANDROID` + `eglCreateImageKHR` +
  `glEGLImageTargetTexture2DOES`) and draws it into the encoder Surface. A GL fence is
  waited on before the buffer is handed back to Vulkan.
- The hardware buffer is written through a render pass (a fullscreen triangle sampling the
  intermediate image), not with `vkCmdBlitImage`/`vkCmdCopyImage`: on the Adreno 840 test
  device those transfer writes into the imported buffer were dropped (a clear worked, the
  blit and copy did not), while the 3D engine path works.
- The buffer pool lives for the process lifetime, so cached `VkImage`s can never outlive
  their buffers.
- A buffer is handed to the capture thread as soon as its Vulkan fence signals (queried
  every frame) instead of after a fixed three-frame delay, which keeps the end-to-end
  latency low.

Measured on the NX809J host with the M2007J3SG viewer over Wi-Fi, 720 stream size:

```text
OpenGL renderer (shared GL capture):  cap = 2.3 ms, 60 fps, ~4.7 Mbps, viewer 0% loss
Vulkan renderer (AHB handoff):        draw+swap+fence ~2.5 ms, 60 fps, ~4.7 Mbps,
                                     viewer ~60 fps, 0% loss, RTT 6-10 ms, dec ~17 ms
```

The host picture stayed correct in both cases, and rotation recreated the capture target
(404x720 <-> 720x404) while the viewer kept decoding without reconnecting.

Remaining work:

- The GL read fence is still a CPU wait (about 1.8 ms), but it is now overlapped with the
  next frame, so it does not limit throughput. A native fence FD
  (`EGL_ANDROID_native_fence_sync` -> `VK_KHR_external_fence_fd`) would remove it entirely.
- The Vulkan path records two passes (blit into an intermediate image, then a render pass
  into the AHB). Sampling the swap chain image directly in the render pass would remove
  the intermediate blit.
- `cap` is reported as 0 ms in Java for the Vulkan paths; the native stats cover it.
- Test the readback fallback on a device without AHB support after the
  `RecordSwapChainCapture()` refactor.

## Progress: audio streaming

The host's final mixed audio output is tapped in the AAudio callback
(`AndroidAudioStream::DataCallback`) and copied into a native ring buffer
(`RemotePlay::PushAudioFrames`). A Java thread pulls it with `pollRemoteAudio`
(`RemotePlayAudioStreamer`) and sends it to the viewer as PCM packets on the same UDP
socket as the video (`RemotePlayHost.sendAudio`, `RemotePlayProtocol.encodeAudio`: 12-byte
header, interleaved stereo 16-bit).

The viewer handles audio packets in its receive loop and plays them through a low-latency
`AudioTrack` (`RemotePlayAudioPlayer`) with an 80 ms jitter target and a 400 ms cap. The
stream message carries the audio sample rate.

Measured on NX809J -> M2007J3SG: ~250 packets/s at 44.1 kHz (the poll splits the AAudio
bursts), RMS ~2600-4100, zero AudioTrack underruns, and video stays at 60 fps.

The AAudio output buffer is interleaved with the configured channel count, which is more
than two when surround expansion is enabled. The tap keeps only the first two channels,
using the real stride. With "Stereo with LFE" (3 channels) the viewer receives 44104
frames/s, matching the 44.1 kHz source, instead of scrambled samples with LFE mixed into
voices.

Remaining work:

- A/V sync: the audio path has an 80 ms jitter target plus the AudioTrack buffer, while
  video decode is much shorter, so audio lags video. Align by delaying video or trimming
  the audio buffer.
- Opus encoding would cut the ~1.4 Mbps PCM rate if the network needs it.
- The host volume/mute also affects the streamed audio, since the tap is the final output.

## Progress: viewer input and player slot negotiation

- The host sends its own "Play as P2" state in the accept message. The viewer sets its
  Play-as-P2 to the opposite (on by default, off when the host is already player 2) and
  shows which player it controls.
- The viewer forwards gamepad key and joystick axis events over the existing TCP control
  channel (`{"t":"key"...}`, `{"t":"axes"...}`). A dedicated sender thread does the writes,
  because Android forbids network I/O on the UI thread. The host maps the events through
  the same gamepad mapping as local pads and injects them into controller 1 or 2
  depending on the viewer's Play-as-P2 state.
- Held viewer buttons are released when the viewer disconnects.
- The viewer overlays the same `TouchControlsView` on the video. Its pad events go through an
  `InputSink` (default: local native input) which the viewer replaces with a network sink, so
  buttons and axes arrive as `{"t":"pad"...}` / `{"t":"paxis"...}` messages with
  `VirtualPad` indices. The host's controller preset is sent in the stream info and applied
  on the viewer; light gun aim is forwarded as `{"t":"pointer"...}`.
- A Controls side menu on the viewer (button over the video) lists the controller presets,
  a touch size slider (50-300%) and a haptics toggle. A preset picked there wins over the
  host's preset for the rest of the session.

Verified on NX809J -> M2007J3SG: host P2 off -> viewer as player 2, host P2 on -> viewer
as player 1, `input keyevent BUTTON_A` on the viewer reaches the host as the mapped pad
button, and tapping the on-screen drum reaches the host as player 2 pad button events.

Remaining work:

- Axis forwarding sends all six axes on every motion event; sending only changes would
  cut the control traffic.
- The viewer has no touch layout editor; it uses its own saved layout and the host's preset.

## Progress: viewer discovery fallback

- DNS-SD discovery is complemented by a UDP broadcast probe on the control port: the
  viewer broadcasts `ADUCKRP1` to 255.255.255.255 and to every interface broadcast
  address, and the host answers with its port. This finds hosts on networks where mDNS
  multicast does not traverse, such as a phone hotspot.
- Results from both paths share the same host list, deduplicated by address and port.

Verified on a hotspot network (host `10.41.98.212`, viewer `10.41.98.244`): DNS-SD found
nothing, and the broadcast probe logged `Broadcast host: 10.41.98.212:38434`.
