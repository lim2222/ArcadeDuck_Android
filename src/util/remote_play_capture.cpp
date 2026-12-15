// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#include "remote_play_capture.h"
#include "opengl_context.h"
#include "opengl_loader.h"

#include "common/log.h"

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <vector>

Log_SetChannel(RemotePlayCapture);

namespace RemotePlay {
namespace {

std::atomic<bool> s_capture_enabled{false};

#ifdef __ANDROID__
GLuint s_fbo = 0;
GLuint s_capture_texture = 0;
std::vector<u8> s_readback;
std::vector<u8> s_nv12_work;
std::vector<u8> s_nv12_latest;

std::mutex s_frame_mutex;
std::condition_variable s_frame_cv;
u32 s_frame_sequence = 0;
u32 s_polled_sequence = 0;
u64 s_frame_timestamp_us = 0;

u64 NowMicroseconds()
{
  return static_cast<u64>(std::chrono::duration_cast<std::chrono::microseconds>(
                            std::chrono::steady_clock::now().time_since_epoch())
                            .count());
}

bool EnsureCaptureTarget()
{
  if (s_fbo != 0)
    return true;

  glGenFramebuffers(1, &s_fbo);
  glGenTextures(1, &s_capture_texture);
  glBindTexture(GL_TEXTURE_2D, s_capture_texture);
  glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, CAPTURE_WIDTH, CAPTURE_HEIGHT, 0, GL_RGBA, GL_UNSIGNED_BYTE,
               nullptr);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
  glBindTexture(GL_TEXTURE_2D, 0);

  glBindFramebuffer(GL_FRAMEBUFFER, s_fbo);
  glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, s_capture_texture, 0);
  const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  if (status != GL_FRAMEBUFFER_COMPLETE)
  {
    ERROR_LOG("Remote Play capture framebuffer is incomplete: 0x{:X}", static_cast<u32>(status));
    glDeleteFramebuffers(1, &s_fbo);
    glDeleteTextures(1, &s_capture_texture);
    s_fbo = 0;
    s_capture_texture = 0;
    return false;
  }

  s_readback.resize(CAPTURE_WIDTH * CAPTURE_HEIGHT * 4);
  s_nv12_work.resize(CAPTURE_WIDTH * CAPTURE_HEIGHT * 3 / 2);
  s_nv12_latest.resize(CAPTURE_WIDTH * CAPTURE_HEIGHT * 3 / 2);
  return true;
}

// BT.601 limited range, with each chroma sample from its 2x2 block average.
void ConvertRgbaToNv12(const u8* rgba, u8* nv12)
{
  u8* const y_plane = nv12;
  u8* const uv_plane = nv12 + CAPTURE_WIDTH * CAPTURE_HEIGHT;

  for (u32 row = 0; row < CAPTURE_HEIGHT; row++)
  {
    const u8* src = rgba + static_cast<size_t>(row) * CAPTURE_WIDTH * 4;
    u8* dst = y_plane + static_cast<size_t>(row) * CAPTURE_WIDTH;
    for (u32 x = 0; x < CAPTURE_WIDTH; x++)
    {
      const s32 r = src[x * 4];
      const s32 g = src[x * 4 + 1];
      const s32 b = src[x * 4 + 2];
      dst[x] = static_cast<u8>(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
    }
  }

  for (u32 row = 0; row < CAPTURE_HEIGHT / 2; row++)
  {
    const u8* top = rgba + static_cast<size_t>(row * 2) * CAPTURE_WIDTH * 4;
    const u8* bottom = top + CAPTURE_WIDTH * 4;
    u8* dst = uv_plane + static_cast<size_t>(row) * CAPTURE_WIDTH;
    for (u32 x = 0; x < CAPTURE_WIDTH / 2; x++)
    {
      const u32 i = x * 8;
      const s32 r = (top[i] + top[i + 4] + bottom[i] + bottom[i + 4] + 2) >> 2;
      const s32 g = (top[i + 1] + top[i + 5] + bottom[i + 1] + bottom[i + 5] + 2) >> 2;
      const s32 b = (top[i + 2] + top[i + 6] + bottom[i + 2] + bottom[i + 6] + 2) >> 2;
      dst[x * 2] = static_cast<u8>(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
      dst[x * 2 + 1] = static_cast<u8>(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
    }
  }
}
#endif
} // namespace

void SetCaptureEnabled(bool enabled)
{
#ifdef __ANDROID__
  if (s_capture_enabled.exchange(enabled) == enabled)
    return;

  if (!enabled)
  {
    std::lock_guard lock(s_frame_mutex);
    s_frame_sequence = 0;
    s_polled_sequence = 0;
  }
  INFO_LOG("Remote Play capture {}", enabled ? "enabled" : "disabled");
#else
  (void)enabled;
#endif
}

bool IsCaptureEnabled()
{
  return s_capture_enabled.load(std::memory_order_relaxed);
}

u32 PollVideoFrame(u8* buffer, u32 buffer_size, u32* width, u32* height, u64* timestamp_us,
                   u32 timeout_ms)
{
#ifdef __ANDROID__
  if (!buffer)
    return 0;

  std::unique_lock lock(s_frame_mutex);
  if (!s_frame_cv.wait_for(lock, std::chrono::milliseconds(timeout_ms),
                           []() { return s_frame_sequence != s_polled_sequence; }))
  {
    return 0;
  }

  const u32 size = static_cast<u32>(s_nv12_latest.size());
  if (buffer_size < size)
    return 0;

  std::memcpy(buffer, s_nv12_latest.data(), size);
  if (width)
    *width = CAPTURE_WIDTH;
  if (height)
    *height = CAPTURE_HEIGHT;
  if (timestamp_us)
    *timestamp_us = s_frame_timestamp_us;
  s_polled_sequence = s_frame_sequence;
  return size;
#else
  (void)buffer;
  (void)buffer_size;
  (void)width;
  (void)height;
  (void)timestamp_us;
  (void)timeout_ms;
  return 0;
#endif
}

void CaptureOpenGLFrame(OpenGLContext* context, u32 source_width, u32 source_height)
{
#ifdef __ANDROID__
  if (!s_capture_enabled.load(std::memory_order_relaxed) || !context || source_width == 0 || source_height == 0)
    return;
  if (!EnsureCaptureTarget())
    return;

  const float source_aspect = static_cast<float>(source_width) / static_cast<float>(source_height);
  const float target_aspect = static_cast<float>(CAPTURE_WIDTH) / static_cast<float>(CAPTURE_HEIGHT);
  u32 draw_width;
  u32 draw_height;
  if (source_aspect >= target_aspect)
  {
    draw_width = CAPTURE_WIDTH;
    draw_height = static_cast<u32>(static_cast<float>(CAPTURE_WIDTH) / source_aspect);
  }
  else
  {
    draw_height = CAPTURE_HEIGHT;
    draw_width = static_cast<u32>(static_cast<float>(CAPTURE_HEIGHT) * source_aspect);
  }
  const u32 draw_x = (CAPTURE_WIDTH - draw_width) / 2;
  const u32 draw_y = (CAPTURE_HEIGHT - draw_height) / 2;

  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, s_fbo);
  glDisable(GL_SCISSOR_TEST);
  glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
  glClear(GL_COLOR_BUFFER_BIT);
  glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
  glBlitFramebuffer(0, 0, static_cast<GLint>(source_width), static_cast<GLint>(source_height),
                    static_cast<GLint>(draw_x), static_cast<GLint>(draw_y),
                    static_cast<GLint>(draw_x + draw_width), static_cast<GLint>(draw_y + draw_height),
                    GL_COLOR_BUFFER_BIT, GL_LINEAR);
  glBindFramebuffer(GL_READ_FRAMEBUFFER, s_fbo);
  glReadPixels(0, 0, CAPTURE_WIDTH, CAPTURE_HEIGHT, GL_RGBA, GL_UNSIGNED_BYTE, s_readback.data());
  glBindFramebuffer(GL_FRAMEBUFFER, 0);

  ConvertRgbaToNv12(s_readback.data(), s_nv12_work.data());

  {
    std::lock_guard lock(s_frame_mutex);
    s_nv12_work.swap(s_nv12_latest);
    s_frame_timestamp_us = NowMicroseconds();
    s_frame_sequence++;
  }
  s_frame_cv.notify_one();
#else
  (void)context;
  (void)source_width;
  (void)source_height;
#endif
}

} // namespace RemotePlay
