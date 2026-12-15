// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#pragma once

#include "common/types.h"

class OpenGLContext;

namespace RemotePlay {

/// Sets the ANativeWindow that receives a copy of each presented GL frame.
/// Pass nullptr to release it. Only used on Android.
void SetCaptureWindow(void* native_window);
void ReleaseCaptureWindow();
bool HasCaptureWindow();

/// Copies the current default framebuffer into the capture window and presents it.
/// Must be called on the thread with the GL context current.
void CaptureOpenGLFrame(OpenGLContext* context, u32 source_width, u32 source_height);

} // namespace RemotePlay
