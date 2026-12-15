// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#include "remote_play_capture.h"
#include "opengl_context.h"
#include "opengl_loader.h"

#include "common/error.h"
#include "common/log.h"

#include <mutex>

#ifdef __ANDROID__
#include <android/native_window.h>
#endif

Log_SetChannel(RemotePlayCapture);

namespace RemotePlay {
namespace {

std::mutex s_window_mutex;
#ifdef __ANDROID__
ANativeWindow* s_window = nullptr;
OpenGLContext* s_surface_context = nullptr;
void* s_surface = nullptr;
ANativeWindow* s_surface_window = nullptr;
GLuint s_texture = 0;
GLuint s_program = 0;
GLuint s_vbo = 0;
u32 s_texture_width = 0;
u32 s_texture_height = 0;
u32 s_last_source_width = 0;
u32 s_last_source_height = 0;

GLuint CompileShader(GLenum type, const char* source)
{
  const GLuint shader = glCreateShader(type);
  glShaderSource(shader, 1, &source, nullptr);
  glCompileShader(shader);
  GLint ok = GL_FALSE;
  glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
  if (!ok)
  {
    char log[512];
    glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
    ERROR_LOG("Remote Play shader compile failed: {}", log);
    glDeleteShader(shader);
    return 0;
  }
  return shader;
}

bool EnsureProgram()
{
  if (s_program != 0)
    return true;

  static constexpr char VERTEX_SHADER[] = R"(
attribute vec2 a_pos;
varying vec2 v_uv;
void main()
{
  v_uv = vec2(a_pos.x * 0.5 + 0.5, 0.5 - a_pos.y * 0.5);
  gl_Position = vec4(a_pos, 0.0, 1.0);
})";

  static constexpr char FRAGMENT_SHADER[] = R"(
precision mediump float;
varying vec2 v_uv;
uniform sampler2D u_tex;
void main()
{
  gl_FragColor = texture2D(u_tex, v_uv);
})";

  const GLuint vs = CompileShader(GL_VERTEX_SHADER, VERTEX_SHADER);
  const GLuint fs = CompileShader(GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
  if (vs == 0 || fs == 0)
  {
    if (vs != 0)
      glDeleteShader(vs);
    if (fs != 0)
      glDeleteShader(fs);
    return false;
  }

  s_program = glCreateProgram();
  glAttachShader(s_program, vs);
  glAttachShader(s_program, fs);
  glBindAttribLocation(s_program, 0, "a_pos");
  glLinkProgram(s_program);
  glDeleteShader(vs);
  glDeleteShader(fs);

  GLint ok = GL_FALSE;
  glGetProgramiv(s_program, GL_LINK_STATUS, &ok);
  if (!ok)
  {
    char log[512];
    glGetProgramInfoLog(s_program, sizeof(log), nullptr, log);
    ERROR_LOG("Remote Play program link failed: {}", log);
    glDeleteProgram(s_program);
    s_program = 0;
    return false;
  }

  static constexpr float QUAD[] = {-1.0f, -1.0f, 1.0f, -1.0f, -1.0f, 1.0f, 1.0f, 1.0f};
  glGenBuffers(1, &s_vbo);
  glBindBuffer(GL_ARRAY_BUFFER, s_vbo);
  glBufferData(GL_ARRAY_BUFFER, sizeof(QUAD), QUAD, GL_STATIC_DRAW);
  glBindBuffer(GL_ARRAY_BUFFER, 0);
  return true;
}

void DestroySurfaceResources()
{
  if (s_program != 0)
  {
    glDeleteProgram(s_program);
    s_program = 0;
  }
  if (s_texture != 0)
  {
    glDeleteTextures(1, &s_texture);
    s_texture = 0;
  }
  if (s_vbo != 0)
  {
    glDeleteBuffers(1, &s_vbo);
    s_vbo = 0;
  }
  s_texture_width = 0;
  s_texture_height = 0;
}
#endif
} // namespace

void SetCaptureWindow(void* native_window)
{
  std::lock_guard lock(s_window_mutex);
#ifdef __ANDROID__
  ANativeWindow* const window = static_cast<ANativeWindow*>(native_window);
  if (window)
    ANativeWindow_acquire(window);
  if (s_window)
    ANativeWindow_release(s_window);
  s_window = window;
  INFO_LOG("Remote Play capture window {}", s_window ? "set" : "released");
#endif
}

void ReleaseCaptureWindow()
{
  SetCaptureWindow(nullptr);
}

bool HasCaptureWindow()
{
  std::lock_guard lock(s_window_mutex);
#ifdef __ANDROID__
  return s_window != nullptr;
#else
  return false;
#endif
}

void CopyOpenGLFrameToTexture(OpenGLContext* context, u32 source_width, u32 source_height)
{
#ifdef __ANDROID__
  if (!context || source_width == 0 || source_height == 0)
    return;

  s_last_source_width = source_width;
  s_last_source_height = source_height;

  if (s_texture == 0)
    glGenTextures(1, &s_texture);
  glBindTexture(GL_TEXTURE_2D, s_texture);
  if (s_texture_width != source_width || s_texture_height != source_height)
  {
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, static_cast<GLsizei>(source_width),
                 static_cast<GLsizei>(source_height), 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    s_texture_width = source_width;
    s_texture_height = source_height;
  }

  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, static_cast<GLsizei>(source_width),
                      static_cast<GLsizei>(source_height));
  glBindTexture(GL_TEXTURE_2D, 0);
#endif
}

void PresentCapturedTexture(OpenGLContext* context)
{
#ifdef __ANDROID__
  if (!context || s_texture == 0)
    return;

  ANativeWindow* window;
  {
    std::lock_guard lock(s_window_mutex);
    window = s_window;
    if (window)
      ANativeWindow_acquire(window);
  }

  if (!window)
  {
    if (s_surface && s_surface_context)
    {
      s_surface_context->DestroyWindowSurface(s_surface);
      s_surface = nullptr;
      s_surface_context = nullptr;
      s_surface_window = nullptr;
      DestroySurfaceResources();
    }
    return;
  }

  if (s_surface_window != window || s_surface_context != context)
  {
    if (s_surface && s_surface_context)
      s_surface_context->DestroyWindowSurface(s_surface);
    s_surface = nullptr;
    s_surface_context = context;
    s_surface_window = window;

    Error error;
    s_surface = context->CreateWindowSurface(window, &error);
    if (!s_surface)
      WARNING_LOG("Failed to create Remote Play capture surface: {}", error.GetDescription());
  }
  ANativeWindow_release(window);

  if (!s_surface || !EnsureProgram())
    return;

  void* const original_surface = context->GetCurrentSurface();
  if (!original_surface)
    return;

  if (!context->MakeCurrentSurface(s_surface))
  {
    context->MakeCurrentSurface(original_surface);
    return;
  }

  const u32 destination_width = static_cast<u32>(ANativeWindow_getWidth(s_surface_window));
  const u32 destination_height = static_cast<u32>(ANativeWindow_getHeight(s_surface_window));
  glViewport(0, 0, static_cast<GLsizei>(destination_width), static_cast<GLsizei>(destination_height));
  glDisable(GL_SCISSOR_TEST);
  glDisable(GL_DEPTH_TEST);
  glDisable(GL_BLEND);
  glDisable(GL_CULL_FACE);
  glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
  glClear(GL_COLOR_BUFFER_BIT);

  glUseProgram(s_program);
  glActiveTexture(GL_TEXTURE0);
  glBindTexture(GL_TEXTURE_2D, s_texture);
  glUniform1i(glGetUniformLocation(s_program, "u_tex"), 0);
  glBindBuffer(GL_ARRAY_BUFFER, s_vbo);
  glEnableVertexAttribArray(0);
  glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
  glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
  glDisableVertexAttribArray(0);
  glBindBuffer(GL_ARRAY_BUFFER, 0);
  glUseProgram(0);

  context->SwapSurface(s_surface);
  context->MakeCurrentSurface(original_surface);
  glViewport(0, 0, static_cast<GLsizei>(s_last_source_width), static_cast<GLsizei>(s_last_source_height));
#endif
}
} // namespace RemotePlay
