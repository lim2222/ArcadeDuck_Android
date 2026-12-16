// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#pragma once

#include "common/types.h"

class OpenGLContext;

namespace RemotePlay {

constexpr u32 MAX_CAPTURE_DIMENSION = 1280;

/// Enables or disables copying presented GL frames into the capture queue, at width x height.
void SetCaptureEnabled(bool enabled, u32 width, u32 height);
bool IsCaptureEnabled();

/// Copies the newest captured NV12 frame. info receives the timestamp in microseconds.
/// Returns the number of bytes written, or 0 on timeout.
u32 PollVideoFrame(u8* buffer, u32 buffer_size, u32* width, u32* height, u64* timestamp_us,
                   u32* capture_us, u32 timeout_ms);

/// Current capture target size, as set by SetCaptureEnabled().
u32 GetCaptureWidth();
u32 GetCaptureHeight();
/// Computes the aspect-preserving letterbox rectangle for a source frame in the capture target.
/// Returns false when no capture size is available.
bool ComputeCaptureDrawRect(u32 source_width, u32 source_height, u32* draw_x, u32* draw_y, u32* draw_width,
                            u32* draw_height);

enum class CapturedPixelFormat
{
  RGBA8,
  BGRA8,
};

/// Pushes a top-down frame, already scaled to the capture target size, into the NV12 queue.
/// Used by renderers which read frames back themselves (Vulkan). Returns false if capture is
/// disabled or the frame does not match the current target size.
bool PushCapturedFrame(const u8* pixels, u32 stride, CapturedPixelFormat format, u32 width, u32 height,
                       u64 timestamp_us);

/// Attaches an encoder input Surface (ANativeWindow) for GPU capture. The capture thread renders
/// the frames straight into it through a shared GL context, so no readback is needed. Pass nullptr
/// to detach; detaching waits (briefly) for the capture thread to release the EGL surface.
/// Returns false when the EGL handoff could not be set up, in which case the readback path
/// should be used instead.
bool SetCaptureSurface(void* native_window, u32 width, u32 height);
bool IsCaptureSurfaceActive();

// --- Vulkan GPU handoff ---

/// Notifies the capture module that the Vulkan renderer is the active GPU backend.
void SetVulkanRendererActive(bool active, bool supports_hardware_buffer);

/// Stops any running handoff capture when the Vulkan device is destroyed.
void OnVulkanDeviceDestroyed();

/// True when the encoder surface is attached and the capture thread runs in Vulkan handoff mode.
bool IsVulkanCaptureActive();

/// Acquires a free AHardwareBuffer for the Vulkan renderer. Returns false if all are busy.
bool AcquireVulkanCaptureBuffer(void** hardware_buffer, s32* slot);

/// Hands a GPU-complete buffer to the capture thread.
void SubmitVulkanCaptureBuffer(s32 slot, u64 timestamp_us);

/// Gives a buffer back without capturing it (teardown or dropped frame).
void ReleaseVulkanCaptureBuffer(s32 slot);

/// Incremented whenever the handoff session is reset, so the renderer can drop stale state.
u32 GetVulkanCaptureGeneration();

// --- Audio capture ---

/// Enables or disables tapping the host audio output for Remote Play.
void SetAudioCaptureEnabled(bool enabled);
bool IsAudioCaptureEnabled();

/// Called from the audio output callback with interleaved frames. Only the first two
/// channels are kept, so surround expansion cannot scramble the stereo stream.
void PushAudioFrames(const s16* samples, u32 frames, u32 channels, u32 sample_rate);

/// Copies queued interleaved stereo frames. Returns the number of frames copied.
u32 PollAudioFrames(s16* buffer, u32 max_frames, u32* sample_rate, u64* timestamp_us, u32 timeout_ms);

/// Sample rate of the audio being captured (updated as frames arrive).
u32 GetAudioSampleRate();


/// Called by OpenGLDevice::EndPresent() before the main surface is swapped.
/// Returns true if GL state was changed behind the renderer's cache.
bool CaptureOpenGLFrame(OpenGLContext* context, u32 source_width, u32 source_height);

/// Called before the render context is destroyed, so the capture thread can be stopped while
/// its shared context is still valid.
void OnRenderContextDestroyed(OpenGLContext* context);

} // namespace RemotePlay
