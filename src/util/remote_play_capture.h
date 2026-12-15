// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#pragma once

#include "common/types.h"

class OpenGLContext;

namespace RemotePlay {

constexpr u32 CAPTURE_WIDTH = 1280;
constexpr u32 CAPTURE_HEIGHT = 720;

/// Enables or disables copying presented GL frames into the capture queue.
void SetCaptureEnabled(bool enabled);
bool IsCaptureEnabled();

/// Copies the newest captured NV12 frame. info receives the timestamp in microseconds.
/// Returns the number of bytes written, or 0 on timeout.
u32 PollVideoFrame(u8* buffer, u32 buffer_size, u32* width, u32* height, u64* timestamp_us,
                   u32 timeout_ms);

/// Called by OpenGLDevice::EndPresent() before the main surface is swapped.
void CaptureOpenGLFrame(OpenGLContext* context, u32 source_width, u32 source_height);

} // namespace RemotePlay
