// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#include "opengl_context_egl_android.h"

#include "common/error.h"
#include "common/log.h"

#include <android/native_window.h>

Log_SetChannel(OpenGLContext);

OpenGLContextEGLAndroid::OpenGLContextEGLAndroid(const WindowInfo& wi) : OpenGLContextEGL(wi)
{
}

OpenGLContextEGLAndroid::~OpenGLContextEGLAndroid() = default;

std::unique_ptr<OpenGLContext> OpenGLContextEGLAndroid::Create(const WindowInfo& wi,
                                                               std::span<const Version> versions_to_try, Error* error)
{
  std::unique_ptr<OpenGLContextEGLAndroid> context = std::make_unique<OpenGLContextEGLAndroid>(wi);
  if (!context->Initialize(versions_to_try, error))
    return nullptr;

  return context;
}

std::unique_ptr<OpenGLContext> OpenGLContextEGLAndroid::CreateSharedContext(const WindowInfo& wi, Error* error)
{
  std::unique_ptr<OpenGLContextEGLAndroid> context = std::make_unique<OpenGLContextEGLAndroid>(wi);
  context->m_display = m_display;
  context->m_use_recordable_config = (wi.window_handle != nullptr);

  if (!context->CreateContextAndSurface(m_version, m_context, false))
  {
    Error::SetStringView(error, "Failed to create Android shared context/surface");
    return nullptr;
  }

  return context;
}

EGLDisplay OpenGLContextEGLAndroid::GetPlatformDisplay(Error* error)
{
  // Android always exposes a default display; EGL_EXT_platform_base is not
  // required and eglGetDisplay(EGL_DEFAULT_DISPLAY) is the portable path.
  return eglGetDisplay(EGL_DEFAULT_DISPLAY);
}

EGLSurface OpenGLContextEGLAndroid::CreatePlatformSurface(EGLConfig config, void* win, Error* error)
{
  ANativeWindow* window = static_cast<ANativeWindow*>(win);
  if (!window)
  {
    Error::SetStringView(error, "No ANativeWindow was supplied");
    return EGL_NO_SURFACE;
  }

  // Make the buffer size match the SurfaceView dimensions. The app may change
  // this later through surfaceChanged(), which reconfigures the window.
  if (m_wi.surface_width > 0 && m_wi.surface_height > 0)
  {
    ANativeWindow_setBuffersGeometry(window, static_cast<int32_t>(m_wi.surface_width),
                                     static_cast<int32_t>(m_wi.surface_height), WINDOW_FORMAT_RGBA_8888);
  }

  const EGLSurface surface = eglCreateWindowSurface(m_display, config, window, nullptr);
  if (surface == EGL_NO_SURFACE)
  {
    const EGLint err = eglGetError();
    Error::SetStringFmt(error, "eglCreateWindowSurface() failed: {} (0x{:X})", err, err);
    return EGL_NO_SURFACE;
  }

  EGLint native_visual = 0;
  eglGetConfigAttrib(m_display, config, EGL_NATIVE_VISUAL_ID, &native_visual);
  INFO_LOG("Remote Play: encoder window format {}, size {}x{}, EGL visual 0x{:X}",
           ANativeWindow_getFormat(window), ANativeWindow_getWidth(window), ANativeWindow_getHeight(window),
           static_cast<u32>(native_visual));

  return surface;
}
