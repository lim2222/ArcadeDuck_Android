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

/// Copies the current default framebuffer into a texture. Call before swapping the main surface.
void CopyOpenGLFrameToTexture(OpenGLContext* context, u32 source_width, u32 source_height);

/// Draws the copied texture into the capture window and presents it. Call after swapping
/// the main surface, so the main back buffer is not touched.
void PresentCapturedTexture(OpenGLContext* context);

} // namespace RemotePlay
