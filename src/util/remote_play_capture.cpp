// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

#include "remote_play_capture.h"
#include "opengl_context.h"
#include "opengl_loader.h"

#include "common/error.h"
#include "common/log.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#endif

Log_SetChannel(RemotePlayCapture);

namespace RemotePlay {
namespace {

std::atomic<bool> s_capture_enabled{false};
std::atomic<u32> s_capture_width{1280};
std::atomic<u32> s_capture_height{720};

u64 NowMicroseconds()
{
  return static_cast<u64>(std::chrono::duration_cast<std::chrono::microseconds>(
                            std::chrono::steady_clock::now().time_since_epoch())
                            .count());
}

#ifdef __ANDROID__

// -------------------------------------------------------------------------------------------------
// CPU readback path
// -------------------------------------------------------------------------------------------------

std::vector<u8> s_source_readback;
std::vector<u8> s_nv12_work;
std::vector<u8> s_nv12_latest;
GLuint s_capture_fbo = 0;
GLuint s_capture_texture = 0;

// Held for the whole capture (readback + conversion), so a mode change cannot
// resize the buffers while they are being written.
std::mutex s_frame_mutex;
std::condition_variable s_frame_cv;
u32 s_frame_width = 1280;
u32 s_frame_height = 720;
u32 s_frame_sequence = 0;
u32 s_polled_sequence = 0;
u64 s_frame_timestamp_us = 0;
u32 s_frame_capture_us = 0;

bool EnsureCaptureTarget()
{
  if (s_capture_fbo != 0)
    return true;

  // Creation happens on the first captured frame; leave the renderer's bindings untouched.
  GLint old_active_texture = GL_TEXTURE0;
  GLint old_texture = 0;
  GLint old_draw_fbo = 0;
  glGetIntegerv(GL_ACTIVE_TEXTURE, &old_active_texture);
  glActiveTexture(GL_TEXTURE0);
  glGetIntegerv(GL_TEXTURE_BINDING_2D, &old_texture);
  glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &old_draw_fbo);

  glGenFramebuffers(1, &s_capture_fbo);
  glGenTextures(1, &s_capture_texture);
  glBindTexture(GL_TEXTURE_2D, s_capture_texture);
  glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, MAX_CAPTURE_DIMENSION, MAX_CAPTURE_DIMENSION, 0, GL_RGBA,
               GL_UNSIGNED_BYTE, nullptr);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, s_capture_fbo);
  glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, s_capture_texture, 0);
  const GLenum status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);

  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, static_cast<GLuint>(old_draw_fbo));
  glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(old_texture));
  glActiveTexture(static_cast<GLenum>(old_active_texture));

  if (status != GL_FRAMEBUFFER_COMPLETE)
  {
    ERROR_LOG("Remote Play capture framebuffer incomplete: 0x{:X}", static_cast<u32>(status));
    glDeleteFramebuffers(1, &s_capture_fbo);
    glDeleteTextures(1, &s_capture_texture);
    s_capture_fbo = 0;
    s_capture_texture = 0;
    return false;
  }
  return true;
}

void ComputeDrawRect(u32 source_width, u32 source_height, u32 target_width, u32 target_height, u32* draw_x,
                     u32* draw_y, u32* draw_width, u32* draw_height)
{
  const float source_aspect = static_cast<float>(source_width) / static_cast<float>(source_height);
  const float target_aspect = static_cast<float>(target_width) / static_cast<float>(target_height);
  if (source_aspect >= target_aspect)
  {
    *draw_width = target_width;
    *draw_height = static_cast<u32>(static_cast<float>(target_width) / source_aspect);
  }
  else
  {
    *draw_height = target_height;
    *draw_width = static_cast<u32>(static_cast<float>(target_height) * source_aspect);
  }
  *draw_x = (target_width - *draw_width) / 2;
  *draw_y = (target_height - *draw_height) / 2;
}

void ConvertScaledRgbaToNv12(const u8* source, u32 source_width, u32 source_height, u8* destination,
                             u32 target_width, u32 target_height)
{
  const float source_aspect = static_cast<float>(source_width) / static_cast<float>(source_height);
  const float target_aspect = static_cast<float>(target_width) / static_cast<float>(target_height);
  u32 draw_width;
  u32 draw_height;
  if (source_aspect >= target_aspect)
  {
    draw_width = target_width;
    draw_height = static_cast<u32>(static_cast<float>(target_width) / source_aspect);
  }
  else
  {
    draw_height = target_height;
    draw_width = static_cast<u32>(static_cast<float>(target_height) * source_aspect);
  }
  const u32 draw_x = (target_width - draw_width) / 2;
  const u32 draw_y = (target_height - draw_height) / 2;

  u8* const y_plane = destination;
  u8* const uv_plane = destination + target_width * target_height;
  std::memset(uv_plane, 128, target_width * target_height / 2);

  for (u32 y = 0; y < target_height; y++)
  {
    u8* const row = y_plane + static_cast<size_t>(y) * target_width;
    if (y < draw_y || y >= (draw_y + draw_height))
    {
      std::memset(row, 16, target_width);
      continue;
    }

    const u32 source_y = source_height - 1 - ((y - draw_y) * source_height / draw_height);
    const u8* const source_row = source + static_cast<size_t>(source_y) * source_width * 4;
    for (u32 x = 0; x < target_width; x++)
    {
      if (x < draw_x || x >= (draw_x + draw_width))
      {
        row[x] = 16;
        continue;
      }

      const u32 source_x = (x - draw_x) * source_width / draw_width;
      const u8* const pixel = source_row + static_cast<size_t>(source_x) * 4;
      row[x] = static_cast<u8>(((66 * pixel[0] + 129 * pixel[1] + 25 * pixel[2] + 128) >> 8) + 16);
    }
  }

  for (u32 y = 0; y < target_height / 2; y++)
  {
    u8* const row = uv_plane + static_cast<size_t>(y) * target_width;
    const u32 destination_y = y * 2;
    for (u32 x = 0; x < target_width / 2; x++)
    {
      const u32 destination_x = x * 2;
      if (destination_x < draw_x || destination_x >= (draw_x + draw_width) || destination_y < draw_y ||
          destination_y >= (draw_y + draw_height))
      {
        row[x * 2] = 128;
        row[x * 2 + 1] = 128;
        continue;
      }

      const u32 source_x = (destination_x - draw_x) * source_width / draw_width;
      const u32 source_y = source_height - 1 - ((destination_y - draw_y) * source_height / draw_height);
      const u8* const pixel = source + static_cast<size_t>(source_y) * source_width * 4 + source_x * 4;
      const s32 r = pixel[0];
      const s32 g = pixel[1];
      const s32 b = pixel[2];
      row[x * 2] = static_cast<u8>(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
      row[x * 2 + 1] = static_cast<u8>(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
    }
  }
}

void ConvertTopDownRgbaToNv12(const u8* source, u32 stride, CapturedPixelFormat format, u32 width, u32 height,
                              u8* destination)
{
  const bool bgra = (format == CapturedPixelFormat::BGRA8);
  u8* const y_plane = destination;
  u8* const uv_plane = destination + static_cast<size_t>(width) * height;

  for (u32 y = 0; y < height; y++)
  {
    const u8* const source_row = source + static_cast<size_t>(y) * stride;
    u8* const row = y_plane + static_cast<size_t>(y) * width;
    for (u32 x = 0; x < width; x++)
    {
      const u8* const pixel = source_row + static_cast<size_t>(x) * 4;
      const u32 r = bgra ? pixel[2] : pixel[0];
      const u32 g = pixel[1];
      const u32 b = bgra ? pixel[0] : pixel[2];
      row[x] = static_cast<u8>(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
    }
  }

  for (u32 y = 0; y < height / 2; y++)
  {
    const u8* const source_row = source + static_cast<size_t>(y * 2) * stride;
    u8* const row = uv_plane + static_cast<size_t>(y) * width;
    for (u32 x = 0; x < width / 2; x++)
    {
      const u8* const pixel = source_row + static_cast<size_t>(x * 2) * 4;
      const s32 r = bgra ? pixel[2] : pixel[0];
      const s32 g = pixel[1];
      const s32 b = bgra ? pixel[0] : pixel[2];
      row[x * 2] = static_cast<u8>(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
      row[x * 2 + 1] = static_cast<u8>(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
    }
  }
}

bool CaptureReadbackFrame(u32 source_width, u32 source_height)
{
  std::unique_lock lock(s_frame_mutex);
  const u64 capture_start_us = NowMicroseconds();
  const u32 target_width = s_capture_width.load();
  const u32 target_height = s_capture_height.load();

  if (!EnsureCaptureTarget())
    return false;

  const size_t readback_size = static_cast<size_t>(target_width) * target_height * 4;
  if (s_source_readback.size() < readback_size)
    s_source_readback.resize(readback_size);
  {
    const size_t nv12_size = static_cast<size_t>(target_width) * target_height * 3 / 2;
    if (s_nv12_work.size() != nv12_size)
    {
      s_nv12_work.resize(nv12_size);
      s_nv12_latest.resize(nv12_size);
    }
  }

  // Scale on the GPU into a small FBO, then read back at the stream size.
  GLint old_draw_fbo = 0;
  GLint old_read_fbo = 0;
  GLfloat old_clear_color[4] = {};
  const bool scissor_enabled = glIsEnabled(GL_SCISSOR_TEST) != GL_FALSE;
  glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &old_draw_fbo);
  glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &old_read_fbo);
  glGetFloatv(GL_COLOR_CLEAR_VALUE, old_clear_color);

  u32 draw_x;
  u32 draw_y;
  u32 draw_width;
  u32 draw_height;
  ComputeDrawRect(source_width, source_height, target_width, target_height, &draw_x, &draw_y, &draw_width,
                  &draw_height);
  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, s_capture_fbo);
  glDisable(GL_SCISSOR_TEST);
  glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
  glClear(GL_COLOR_BUFFER_BIT);
  glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
  glBlitFramebuffer(0, 0, static_cast<GLint>(source_width), static_cast<GLint>(source_height),
                   static_cast<GLint>(draw_x), static_cast<GLint>(draw_y),
                   static_cast<GLint>(draw_x + draw_width), static_cast<GLint>(draw_y + draw_height),
                   GL_COLOR_BUFFER_BIT, GL_LINEAR);
  glBindFramebuffer(GL_READ_FRAMEBUFFER, s_capture_fbo);
  glReadPixels(0, 0, static_cast<GLsizei>(target_width), static_cast<GLsizei>(target_height), GL_RGBA,
               GL_UNSIGNED_BYTE, s_source_readback.data());
  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, static_cast<GLuint>(old_draw_fbo));
  glBindFramebuffer(GL_READ_FRAMEBUFFER, static_cast<GLuint>(old_read_fbo));
  glClearColor(old_clear_color[0], old_clear_color[1], old_clear_color[2], old_clear_color[3]);
  if (scissor_enabled)
    glEnable(GL_SCISSOR_TEST);
  else
    glDisable(GL_SCISSOR_TEST);

  ConvertScaledRgbaToNv12(s_source_readback.data(), target_width, target_height, s_nv12_work.data(),
                         target_width, target_height);

  s_nv12_work.swap(s_nv12_latest);
  s_frame_width = target_width;
  s_frame_height = target_height;
  s_frame_timestamp_us = NowMicroseconds();
  s_frame_capture_us = static_cast<u32>(s_frame_timestamp_us - capture_start_us);
  s_frame_sequence++;

  lock.unlock();
  s_frame_cv.notify_one();
  return true;
}

// -------------------------------------------------------------------------------------------------
// EGL / encoder surface path
//
// The render thread only blits the presented frame into a shared texture and inserts a fence.
// A dedicated thread owns a shared GL context whose surface is the MediaCodec input Surface, so
// the render thread's surface is never switched (which is what corrupted the host display in the
// earlier attempts).
// -------------------------------------------------------------------------------------------------

struct SurfaceCaptureState
{
  std::mutex mutex;
  std::condition_variable cv;

  ANativeWindow* window = nullptr;
  u32 width = 0;
  u32 height = 0;
  OpenGLContext* render_context = nullptr;

  std::unique_ptr<OpenGLContext> shared_context;
  std::thread thread;

  bool ready = false;
  bool failed = false;
  bool stop_requested = false;
  bool active = false;
  bool producer_active = false;
  bool finished = false;
  bool vulkan_mode = false;

  // Written by the render thread, consumed by the capture thread.
  bool frame_pending = false;
  GLsync fence = nullptr;
  u64 frame_timestamp_us = 0;
  u32 producer_blit_us = 0;

  // Signalled when the capture thread is done reading the texture, so the render thread can
  // safely overwrite it.
  GLsync read_fence = nullptr;

  // The texture is shared between both contexts; the FBOs are per-context.
  GLuint texture = 0;
  GLuint read_fbo = 0;

  // Rolling statistics, owned by the capture thread.
  u32 window_frames = 0;
  u32 window_dropped = 0;
  u64 window_blit_us = 0;
  u64 window_wait_us = 0;
  u64 window_swap_us = 0;
};

std::mutex s_surface_mutex;
std::shared_ptr<SurfaceCaptureState> s_surface_capture;
std::atomic<OpenGLContext*> s_render_context{nullptr};
std::mutex s_render_context_mutex;
GLuint s_surface_write_fbo = 0;

std::shared_ptr<SurfaceCaptureState> GetSurfaceCapture()
{
  std::lock_guard lock(s_surface_mutex);
  return s_surface_capture;
}

void StopSurfaceCapture();
void SignalVulkanCaptureStop();
void ResetVulkanSessionState(bool active);
void RunVulkanCaptureLoop(OpenGLContext* context);

void LogSurfaceStats(SurfaceCaptureState* state)
{
  const u32 frames = state->window_frames;
  if (frames == 0)
    return;

  const double frame_count = static_cast<double>(frames);
  INFO_LOG("Remote Play EGL stats: cap={:.1f} ms (blit={:.1f} wait={:.1f} swap={:.1f}) dropped={}",
           static_cast<double>(state->window_blit_us + state->window_wait_us + state->window_swap_us) / 1000.0 /
             frame_count,
           static_cast<double>(state->window_blit_us) / 1000.0 / frame_count,
           static_cast<double>(state->window_wait_us) / 1000.0 / frame_count,
           static_cast<double>(state->window_swap_us) / 1000.0 / frame_count, state->window_dropped);

  state->window_frames = 0;
  state->window_dropped = 0;
  state->window_blit_us = 0;
  state->window_wait_us = 0;
  state->window_swap_us = 0;
}

void CaptureThreadMain(std::shared_ptr<SurfaceCaptureState> state)
{
  WindowInfo wi;
  wi.type = WindowInfo::Type::Android;
  wi.window_handle = state->window;
  wi.surface_width = 0;
  wi.surface_height = 0;
  wi.surface_format = GPUTexture::Format::Unknown;

  Error error;
  std::unique_ptr<OpenGLContext> context =
    state->render_context ? state->render_context->CreateSharedContext(wi, &error) :
                            OpenGLContext::Create(wi, &error);
  bool ok = false;
  if (!context)
  {
    ERROR_LOG("Remote Play: failed to create the capture context: {}", error.GetDescription());
  }
  else if (!context->MakeCurrent())
  {
    ERROR_LOG("Remote Play: failed to make the capture context current");
    context.reset();
  }
  else if (state->vulkan_mode)
  {
    // The Vulkan handoff draws external textures; the program is created in the capture loop.
    ok = true;
  }
  else
  {
    glGenTextures(1, &state->texture);
    glBindTexture(GL_TEXTURE_2D, state->texture);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, static_cast<GLsizei>(state->width),
                 static_cast<GLsizei>(state->height), 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_2D, 0);

    glGenFramebuffers(1, &state->read_fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, state->read_fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, state->texture, 0);
    const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    if (status != GL_FRAMEBUFFER_COMPLETE)
      ERROR_LOG("Remote Play: capture framebuffer incomplete: 0x{:X}", static_cast<u32>(status));
    else
      ok = true;
  }

  state->shared_context = std::move(context);

  {
    std::lock_guard lock(state->mutex);
    state->ready = ok;
    state->failed = !ok;
    state->active = ok;
  }
  state->cv.notify_all();

  if (ok && state->vulkan_mode)
  {
    RunVulkanCaptureLoop(state->shared_context.get());
  }
  else
  {
    while (ok)
    {
      GLsync fence;
      u64 timestamp_us;
      u32 blit_us;
      {
        std::unique_lock lock(state->mutex);
        state->cv.wait(lock, [&state] {
          return state->stop_requested || (state->frame_pending && state->fence != nullptr);
        });
        if (state->stop_requested)
          break;

        fence = state->fence;
        state->fence = nullptr;
        timestamp_us = state->frame_timestamp_us;
        blit_us = state->producer_blit_us;
      }

      const u64 wait_start_us = NowMicroseconds();
      const GLenum wait_result = glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, 1000000000ull);
      glDeleteSync(fence);
      const u64 wait_us = NowMicroseconds() - wait_start_us;

      u64 swap_us = 0;
      GLsync read_fence = nullptr;
      if (wait_result == GL_ALREADY_SIGNALED || wait_result == GL_CONDITION_SATISFIED)
      {
        state->shared_context->SetPresentationTime(timestamp_us * 1000);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, state->read_fbo);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        glBlitFramebuffer(0, 0, static_cast<GLint>(state->width), static_cast<GLint>(state->height), 0, 0,
                         static_cast<GLint>(state->width), static_cast<GLint>(state->height),
                         GL_COLOR_BUFFER_BIT, GL_NEAREST);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);

        // Tell the render thread when it may reuse the texture.
        read_fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();

        const u64 swap_start_us = NowMicroseconds();
        const bool swapped = state->shared_context->SwapBuffers();
        swap_us = NowMicroseconds() - swap_start_us;
        if (!swapped)
        {
          ERROR_LOG("Remote Play: eglSwapBuffers() failed; stopping the capture thread");
          ok = false;
        }
      }
      else
      {
        WARNING_LOG("Remote Play: timed out waiting for the capture fence");
      }

      std::lock_guard lock(state->mutex);
      state->read_fence = read_fence;
      state->frame_pending = false;
      state->window_frames++;
      state->window_blit_us += blit_us;
      state->window_wait_us += wait_us;
      state->window_swap_us += swap_us;
      if (state->window_frames >= 60)
        LogSurfaceStats(state.get());
    }
  }

  // Let an in-flight render-thread blit finish before deleting its texture.
  {
    std::unique_lock lock(state->mutex);
    state->active = false;
    state->cv.wait_for(lock, std::chrono::seconds(1), [&state] { return !state->producer_active; });
    if (state->fence)
    {
      glDeleteSync(state->fence);
      state->fence = nullptr;
    }
    if (state->read_fence)
    {
      glDeleteSync(state->read_fence);
      state->read_fence = nullptr;
    }
    state->frame_pending = false;
  }

  if (state->shared_context)
  {
    if (state->read_fbo != 0)
      glDeleteFramebuffers(1, &state->read_fbo);
    if (state->texture != 0)
      glDeleteTextures(1, &state->texture);
    state->read_fbo = 0;
    state->texture = 0;
    state->shared_context->DoneCurrent();
    state->shared_context.reset();
  }

  if (state->window)
  {
    ANativeWindow_release(state->window);
    state->window = nullptr;
  }

  {
    std::lock_guard lock(state->mutex);
    state->finished = true;
  }
  state->cv.notify_all();
}

void StopSurfaceCapture()
{
  std::shared_ptr<SurfaceCaptureState> state;
  {
    std::lock_guard lock(s_surface_mutex);
    state = std::move(s_surface_capture);
    s_surface_capture.reset();
  }
  if (!state)
    return;

  // Wake the Vulkan handoff loop as well, in case it is waiting for frames.
  SignalVulkanCaptureStop();

  {
    std::unique_lock lock(state->mutex);
    state->stop_requested = true;
    state->active = false;
    state->cv.notify_all();
    if (!state->cv.wait_for(lock, std::chrono::seconds(2), [&state] { return state->finished; }))
    {
      // eglSwapBuffers() can block when the encoder stops consuming buffers. Keep the state (and
      // the ANativeWindow reference) alive in the detached thread instead of tearing it down.
      WARNING_LOG("Remote Play: capture thread did not stop in time; leaving it detached");
      if (state->thread.joinable())
        state->thread.detach();
      return;
    }
  }

  if (state->thread.joinable())
    state->thread.join();

  // The thread is gone, so nothing can be reading the Vulkan slots anymore.
  if (state->vulkan_mode)
    ResetVulkanSessionState(false);
}

bool ProduceSurfaceFrame(u32 source_width, u32 source_height)
{
  const std::shared_ptr<SurfaceCaptureState> state = GetSurfaceCapture();
  if (!state)
    return false;

  GLsync read_fence = nullptr;
  {
    std::lock_guard lock(state->mutex);
    if (!state->active || state->stop_requested)
      return false;
    if (state->frame_pending)
    {
      state->window_dropped++;
      return false;
    }
    read_fence = state->read_fence;
    state->read_fence = nullptr;
    state->producer_active = true;
  }

  // Wait until the capture thread's draw from the previous frame has finished reading the
  // texture. This is a GPU-side wait, so the render thread does not stall on the capture.
  if (read_fence)
  {
    glWaitSync(read_fence, 0, GL_TIMEOUT_IGNORED);
    glDeleteSync(read_fence);
  }

  const u64 blit_start_us = NowMicroseconds();
  GLint old_draw_fbo = 0;
  GLint old_read_fbo = 0;
  GLfloat old_clear_color[4] = {};
  const bool scissor_enabled = glIsEnabled(GL_SCISSOR_TEST) != GL_FALSE;
  glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &old_draw_fbo);
  glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &old_read_fbo);
  glGetFloatv(GL_COLOR_CLEAR_VALUE, old_clear_color);

  if (s_surface_write_fbo == 0)
    glGenFramebuffers(1, &s_surface_write_fbo);

  u32 draw_x;
  u32 draw_y;
  u32 draw_width;
  u32 draw_height;
  ComputeDrawRect(source_width, source_height, state->width, state->height, &draw_x, &draw_y, &draw_width,
                  &draw_height);

  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, s_surface_write_fbo);
  glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, state->texture, 0);
  glDisable(GL_SCISSOR_TEST);
  glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
  glClear(GL_COLOR_BUFFER_BIT);
  glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
  glBlitFramebuffer(0, 0, static_cast<GLint>(source_width), static_cast<GLint>(source_height),
                   static_cast<GLint>(draw_x), static_cast<GLint>(draw_y),
                   static_cast<GLint>(draw_x + draw_width), static_cast<GLint>(draw_y + draw_height),
                   GL_COLOR_BUFFER_BIT, GL_LINEAR);
  glBindFramebuffer(GL_DRAW_FRAMEBUFFER, static_cast<GLuint>(old_draw_fbo));
  glBindFramebuffer(GL_READ_FRAMEBUFFER, static_cast<GLuint>(old_read_fbo));
  glClearColor(old_clear_color[0], old_clear_color[1], old_clear_color[2], old_clear_color[3]);
  if (scissor_enabled)
    glEnable(GL_SCISSOR_TEST);
  else
    glDisable(GL_SCISSOR_TEST);

  const GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
  glFlush();

  {
    std::lock_guard lock(state->mutex);
    state->producer_active = false;
    if (fence == nullptr)
    {
      WARNING_LOG("Remote Play: glFenceSync() failed; dropping the captured frame");
    }
    else
    {
      state->fence = fence;
      state->frame_pending = true;
      state->frame_timestamp_us = NowMicroseconds();
      state->producer_blit_us = static_cast<u32>(state->frame_timestamp_us - blit_start_us);
    }
  }
  state->cv.notify_all();
  return true;
}

// -------------------------------------------------------------------------------------------------
// Vulkan GPU handoff
//
// The Vulkan renderer writes presented frames into AHardwareBuffers. The GL capture thread
// imports them as EGLImage external textures and draws them into the encoder surface, so the
// frame never touches the CPU. The buffer pool lives for the process lifetime, so VkImages
// cached by the renderer can never outlive their buffers.
// -------------------------------------------------------------------------------------------------

// The Vulkan renderer holds a slot for NUM_COMMAND_BUFFERS frames before handing it to the
// capture thread, which keeps it a little longer; leave headroom so no frame is dropped.
constexpr u32 VULKAN_CAPTURE_SLOT_COUNT = 5;

struct VulkanCaptureSlot
{
  AHardwareBuffer* buffer = nullptr;
  // Only touched by the capture thread.
  void* egl_image = nullptr;
  GLuint texture = 0;
};

std::mutex s_vulkan_mutex;
std::condition_variable s_vulkan_cv;
std::atomic<bool> s_vulkan_renderer_active{false};
std::atomic<bool> s_vulkan_hardware_buffer_supported{false};
std::atomic<u32> s_vulkan_generation{0};
VulkanCaptureSlot s_vulkan_slots[VULKAN_CAPTURE_SLOT_COUNT];
bool s_vulkan_pool_created = false;
bool s_vulkan_session_active = false;
bool s_vulkan_stop = false;
std::vector<u32> s_vulkan_free_slots;
std::vector<u32> s_vulkan_in_flight_slots;
std::deque<std::pair<u32, u64>> s_vulkan_ready_frames;

bool EnsureVulkanCapturePool()
{
  std::lock_guard lock(s_vulkan_mutex);
  if (s_vulkan_pool_created)
    return true;

  for (u32 i = 0; i < VULKAN_CAPTURE_SLOT_COUNT; i++)
  {
    AHardwareBuffer_Desc desc = {};
    desc.width = MAX_CAPTURE_DIMENSION;
    desc.height = MAX_CAPTURE_DIMENSION;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;
    const int res = AHardwareBuffer_allocate(&desc, &s_vulkan_slots[i].buffer);
    if (res != 0)
    {
      ERROR_LOG("Remote Play: AHardwareBuffer_allocate() failed: {}", res);
      for (u32 j = 0; j < i; j++)
      {
        AHardwareBuffer_release(s_vulkan_slots[j].buffer);
        s_vulkan_slots[j].buffer = nullptr;
      }
      return false;
    }
  }

  INFO_LOG("Remote Play: created {} AHardwareBuffers at {}x{}", VULKAN_CAPTURE_SLOT_COUNT,
           MAX_CAPTURE_DIMENSION, MAX_CAPTURE_DIMENSION);
  s_vulkan_pool_created = true;
  return true;
}

void ResetVulkanSessionState(bool active)
{
  std::lock_guard lock(s_vulkan_mutex);
  s_vulkan_generation.fetch_add(1, std::memory_order_acq_rel);
  s_vulkan_session_active = active;
  s_vulkan_stop = false;
  s_vulkan_ready_frames.clear();
  s_vulkan_in_flight_slots.clear();
  s_vulkan_free_slots.clear();
  for (u32 i = 0; i < VULKAN_CAPTURE_SLOT_COUNT; i++)
    s_vulkan_free_slots.push_back(i);
}

void SignalVulkanCaptureStop()
{
  std::lock_guard lock(s_vulkan_mutex);
  s_vulkan_stop = true;
  s_vulkan_cv.notify_all();
}

GLuint CompileShaderSource(GLenum type, const char* source)
{
  const GLuint shader = glCreateShader(type);
  glShaderSource(shader, 1, &source, nullptr);
  glCompileShader(shader);

  GLint ok = GL_FALSE;
  glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
  if (!ok)
  {
    char log[512] = {};
    glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
    ERROR_LOG("Remote Play: shader compile failed: {}", log);
    glDeleteShader(shader);
    return 0;
  }
  return shader;
}

bool CreateVulkanCaptureProgram(GLuint* program, GLuint* vbo, GLint* tex_location, GLint* uv_scale_location,
                                GLint* flip_location)
{
  static constexpr char VERTEX_SHADER[] = R"(
attribute vec2 a_pos;
varying vec2 v_uv;
void main()
{
  v_uv = a_pos * 0.5 + 0.5;
  gl_Position = vec4(a_pos, 0.0, 1.0);
})";

  static constexpr char FRAGMENT_SHADER[] = R"(
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 v_uv;
uniform samplerExternalOES u_tex;
uniform vec2 u_uv_scale;
uniform float u_flip;
void main()
{
  vec2 uv = v_uv * u_uv_scale;
  if (u_flip > 0.5)
    uv.y = 1.0 - uv.y;
  gl_FragColor = texture2D(u_tex, uv);
})";

  const GLuint vs = CompileShaderSource(GL_VERTEX_SHADER, VERTEX_SHADER);
  const GLuint fs = CompileShaderSource(GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
  if (vs == 0 || fs == 0)
  {
    if (vs != 0)
      glDeleteShader(vs);
    if (fs != 0)
      glDeleteShader(fs);
    return false;
  }

  *program = glCreateProgram();
  glAttachShader(*program, vs);
  glAttachShader(*program, fs);
  glBindAttribLocation(*program, 0, "a_pos");
  glLinkProgram(*program);
  glDeleteShader(vs);
  glDeleteShader(fs);

  GLint ok = GL_FALSE;
  glGetProgramiv(*program, GL_LINK_STATUS, &ok);
  if (!ok)
  {
    char log[512] = {};
    glGetProgramInfoLog(*program, sizeof(log), nullptr, log);
    ERROR_LOG("Remote Play: program link failed: {}", log);
    glDeleteProgram(*program);
    *program = 0;
    return false;
  }

  *tex_location = glGetUniformLocation(*program, "u_tex");
  *uv_scale_location = glGetUniformLocation(*program, "u_uv_scale");
  *flip_location = glGetUniformLocation(*program, "u_flip");

  static constexpr float QUAD[] = {-1.0f, -1.0f, 1.0f, -1.0f, -1.0f, 1.0f, 1.0f, 1.0f};
  glGenBuffers(1, vbo);
  glBindBuffer(GL_ARRAY_BUFFER, *vbo);
  glBufferData(GL_ARRAY_BUFFER, sizeof(QUAD), QUAD, GL_STATIC_DRAW);
  glBindBuffer(GL_ARRAY_BUFFER, 0);
  return true;
}

void RunVulkanCaptureLoop(OpenGLContext* context)
{
  GLuint program = 0;
  GLuint vbo = 0;
  GLint tex_location = -1;
  GLint uv_scale_location = -1;
  GLint flip_location = -1;
  const bool program_ok =
    CreateVulkanCaptureProgram(&program, &vbo, &tex_location, &uv_scale_location, &flip_location);

  // The read fence of the previous frame is waited on lazily, at the start of the next
  // iteration: the GPU then has a whole frame time to finish sampling the buffer.
  GLsync pending_fence = nullptr;
  u32 pending_slot = 0;

  if (program_ok)
  {
    u32 window_frames = 0;
    u64 window_draw_us = 0;
    u64 window_swap_us = 0;
    u64 window_fence_us = 0;

    for (;;)
    {
      if (pending_fence)
      {
        const u64 fence_start_us = NowMicroseconds();
        const GLenum result = glClientWaitSync(pending_fence, GL_SYNC_FLUSH_COMMANDS_BIT, 1000000000ull);
        const bool signaled = (result == GL_ALREADY_SIGNALED || result == GL_CONDITION_SATISFIED);
        glDeleteSync(pending_fence);
        pending_fence = nullptr;
        window_fence_us += NowMicroseconds() - fence_start_us;

        std::lock_guard lock(s_vulkan_mutex);
        if (signaled)
          s_vulkan_free_slots.push_back(pending_slot);
        else
          WARNING_LOG("Remote Play: GL read fence timed out, leaking a Vulkan capture slot");
      }

      u32 slot;
      u64 timestamp_us;
      {
        std::unique_lock lock(s_vulkan_mutex);
        s_vulkan_cv.wait(lock, [] { return (s_vulkan_stop || !s_vulkan_ready_frames.empty()); });
        if (s_vulkan_ready_frames.empty())
          break;

        // Newest frame wins; give the older ones back immediately.
        while (s_vulkan_ready_frames.size() > 1)
        {
          s_vulkan_free_slots.push_back(s_vulkan_ready_frames.front().first);
          s_vulkan_ready_frames.pop_front();
        }
        slot = s_vulkan_ready_frames.front().first;
        timestamp_us = s_vulkan_ready_frames.front().second;
        s_vulkan_ready_frames.pop_front();
      }

      VulkanCaptureSlot& capture_slot = s_vulkan_slots[slot];
      if (capture_slot.texture == 0)
      {
        Error error;
        capture_slot.egl_image =
          context->CreateExternalImageTexture(capture_slot.buffer, &capture_slot.texture, &error);
        if (!capture_slot.egl_image)
        {
          ERROR_LOG("Remote Play: failed to import the Vulkan frame: {}", error.GetDescription());
          std::lock_guard lock(s_vulkan_mutex);
          s_vulkan_free_slots.push_back(slot);
          continue;
        }
      }

      const u32 target_width = s_capture_width.load();
      const u32 target_height = s_capture_height.load();

      const u64 draw_start_us = NowMicroseconds();
      glBindFramebuffer(GL_FRAMEBUFFER, 0);
      glViewport(0, 0, static_cast<GLsizei>(target_width), static_cast<GLsizei>(target_height));
      glDisable(GL_SCISSOR_TEST);
      glDisable(GL_DEPTH_TEST);
      glDisable(GL_BLEND);
      glDisable(GL_CULL_FACE);
      glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
      glClear(GL_COLOR_BUFFER_BIT);

      glUseProgram(program);
      glActiveTexture(GL_TEXTURE0);
      glBindTexture(GL_TEXTURE_EXTERNAL_OES, capture_slot.texture);
      glUniform1i(tex_location, 0);
      glUniform2f(uv_scale_location, static_cast<float>(target_width) / static_cast<float>(MAX_CAPTURE_DIMENSION),
                  static_cast<float>(target_height) / static_cast<float>(MAX_CAPTURE_DIMENSION));
      glUniform1f(flip_location, 0.0f);
      glBindBuffer(GL_ARRAY_BUFFER, vbo);
      glEnableVertexAttribArray(0);
      glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
      glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

      static bool s_logged_gl_error = false;
      if (!s_logged_gl_error)
      {
        const GLenum gl_error = glGetError();
        if (gl_error != GL_NO_ERROR)
        {
          ERROR_LOG("Remote Play: GL error 0x{:X} while capturing the Vulkan frame",
                    static_cast<u32>(gl_error));
          s_logged_gl_error = true;
        }
      }
      glDisableVertexAttribArray(0);
      glBindBuffer(GL_ARRAY_BUFFER, 0);
      glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
      glUseProgram(0);
      const u64 draw_us = NowMicroseconds() - draw_start_us;

      context->SetPresentationTime(timestamp_us * 1000);
      const u64 swap_start_us = NowMicroseconds();
      context->SwapBuffers();
      const u64 swap_us = NowMicroseconds() - swap_start_us;

      // Do not let Vulkan reuse the buffer before the GPU has finished sampling it; the
      // wait itself is moved to the next iteration.
      pending_fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
      glFlush();
      pending_slot = slot;

      window_frames++;
      window_draw_us += draw_us;
      window_swap_us += swap_us;
      if (window_frames >= 60)
      {
        const double count = static_cast<double>(window_frames);
        INFO_LOG("Remote Play Vulkan stats: draw={:.2f} ms swap={:.2f} ms fence={:.2f} ms",
                 static_cast<double>(window_draw_us) / 1000.0 / count,
                 static_cast<double>(window_swap_us) / 1000.0 / count,
                 static_cast<double>(window_fence_us) / 1000.0 / count);
        window_frames = 0;
        window_draw_us = 0;
        window_swap_us = 0;
        window_fence_us = 0;
      }
    }

    if (pending_fence)
    {
      glClientWaitSync(pending_fence, GL_SYNC_FLUSH_COMMANDS_BIT, 1000000000ull);
      glDeleteSync(pending_fence);
      std::lock_guard lock(s_vulkan_mutex);
      s_vulkan_free_slots.push_back(pending_slot);
    }
  }

  // The context dies with this thread, so its external textures and images must go too.
  for (VulkanCaptureSlot& capture_slot : s_vulkan_slots)
  {
    if (capture_slot.texture != 0)
    {
      glDeleteTextures(1, &capture_slot.texture);
      capture_slot.texture = 0;
    }
    if (capture_slot.egl_image)
    {
      context->DestroyExternalImage(capture_slot.egl_image);
      capture_slot.egl_image = nullptr;
    }
  }

  if (vbo != 0)
    glDeleteBuffers(1, &vbo);
  if (program != 0)
    glDeleteProgram(program);
}

#endif // __ANDROID__

// -------------------------------------------------------------------------------------------------
// Audio capture
//
// The audio output callback copies the final mixed stereo frames here; Java polls them and
// sends them to the viewer as PCM packets.
// -------------------------------------------------------------------------------------------------

constexpr u32 AUDIO_RING_FRAMES = 32768; // ~740 ms at 44.1 kHz stereo

std::atomic<bool> s_audio_capture_enabled{false};
std::mutex s_audio_mutex;
std::condition_variable s_audio_cv;
std::vector<s16> s_audio_ring;
u32 s_audio_read_pos = 0;
u32 s_audio_write_pos = 0;
u32 s_audio_buffered_frames = 0;
u32 s_audio_sample_rate = 44100;
u64 s_audio_last_push_us = 0;

} // namespace

void SetCaptureEnabled(bool enabled, u32 width, u32 height)
{
#ifdef __ANDROID__
  const u32 new_width = std::max(2u, width) & ~1u;
  const u32 new_height = std::max(2u, height) & ~1u;

  {
    std::lock_guard lock(s_frame_mutex);
    const bool changed = (s_capture_width.load() != new_width || s_capture_height.load() != new_height);
    s_capture_width.store(new_width);
    s_capture_height.store(new_height);

    if (changed || !enabled)
    {
      // Do not hand a frame captured for the old size to the new encoder.
      s_frame_width = new_width;
      s_frame_height = new_height;
      s_frame_sequence = 0;
      s_polled_sequence = 0;
      s_nv12_latest.assign(static_cast<size_t>(new_width) * new_height * 3 / 2, 0);
    }
  }

  const bool was_enabled = s_capture_enabled.exchange(enabled);
  if (was_enabled != enabled)
    INFO_LOG("Remote Play capture {} at {}x{}", enabled ? "enabled" : "disabled", new_width, new_height);
#else
  (void)enabled;
  (void)width;
  (void)height;
#endif
}

bool IsCaptureEnabled()
{
  return s_capture_enabled.load(std::memory_order_relaxed);
}

u32 PollVideoFrame(u8* buffer, u32 buffer_size, u32* width, u32* height, u64* timestamp_us,
                   u32* capture_us, u32 timeout_ms)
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
    *width = s_frame_width;
  if (height)
    *height = s_frame_height;
  if (timestamp_us)
    *timestamp_us = s_frame_timestamp_us;
  if (capture_us)
    *capture_us = s_frame_capture_us;
  s_polled_sequence = s_frame_sequence;
  return size;
#else
  (void)buffer;
  (void)buffer_size;
  (void)width;
  (void)height;
  (void)timestamp_us;
  (void)capture_us;
  (void)timeout_ms;
  return 0;
#endif
}

u32 GetCaptureWidth()
{
  return s_capture_width.load(std::memory_order_relaxed);
}

u32 GetCaptureHeight()
{
  return s_capture_height.load(std::memory_order_relaxed);
}

bool ComputeCaptureDrawRect(u32 source_width, u32 source_height, u32* draw_x, u32* draw_y, u32* draw_width,
                            u32* draw_height)
{
#ifdef __ANDROID__
  const u32 target_width = s_capture_width.load(std::memory_order_relaxed);
  const u32 target_height = s_capture_height.load(std::memory_order_relaxed);
  if (source_width == 0 || source_height == 0 || target_width == 0 || target_height == 0)
    return false;

  ComputeDrawRect(source_width, source_height, target_width, target_height, draw_x, draw_y, draw_width,
                  draw_height);
  return true;
#else
  (void)source_width;
  (void)source_height;
  (void)draw_x;
  (void)draw_y;
  (void)draw_width;
  (void)draw_height;
  return false;
#endif
}

bool PushCapturedFrame(const u8* pixels, u32 stride, CapturedPixelFormat format, u32 width, u32 height,
                       u64 timestamp_us)
{
#ifdef __ANDROID__
  if (!pixels || !s_capture_enabled.load(std::memory_order_relaxed))
    return false;

  const u32 target_width = s_capture_width.load(std::memory_order_relaxed);
  const u32 target_height = s_capture_height.load(std::memory_order_relaxed);
  if (width != target_width || height != target_height)
    return false;

  std::unique_lock lock(s_frame_mutex);
  const size_t nv12_size = static_cast<size_t>(target_width) * target_height * 3 / 2;
  if (s_nv12_latest.size() != nv12_size)
    s_nv12_latest.resize(nv12_size);
  if (s_nv12_work.size() != nv12_size)
    s_nv12_work.resize(nv12_size);

  ConvertTopDownRgbaToNv12(pixels, stride, format, target_width, target_height, s_nv12_work.data());

  s_nv12_work.swap(s_nv12_latest);
  s_frame_width = target_width;
  s_frame_height = target_height;
  s_frame_timestamp_us = timestamp_us;
  s_frame_capture_us = 0;
  s_frame_sequence++;

  lock.unlock();
  s_frame_cv.notify_one();
  return true;
#else
  (void)pixels;
  (void)stride;
  (void)format;
  (void)width;
  (void)height;
  (void)timestamp_us;
  return false;
#endif
}

bool SetCaptureSurface(void* native_window, u32 width, u32 height)
{
#ifdef __ANDROID__
  if (!native_window)
  {
    StopSurfaceCapture();
    return true;
  }

  const u32 target_width = std::max(2u, width) & ~1u;
  const u32 target_height = std::max(2u, height) & ~1u;

  // Both the readback and the hardware buffer paths capture at this size.
  s_capture_width.store(target_width);
  s_capture_height.store(target_height);

  StopSurfaceCapture();

  std::lock_guard context_lock(s_render_context_mutex);
  OpenGLContext* const render_context = s_render_context.load(std::memory_order_acquire);
  const bool vulkan_mode =
    (!render_context && s_vulkan_renderer_active.load(std::memory_order_acquire) &&
     s_vulkan_hardware_buffer_supported.load(std::memory_order_acquire));
  if (!render_context && !vulkan_mode)
  {
    WARNING_LOG("Remote Play: no render context yet, cannot capture into the encoder surface");
    return false;
  }
  if (vulkan_mode && !EnsureVulkanCapturePool())
  {
    WARNING_LOG("Remote Play: could not allocate the Vulkan capture buffers");
    return false;
  }

  ANativeWindow* const window = static_cast<ANativeWindow*>(native_window);
  ANativeWindow_acquire(window);

  const std::shared_ptr<SurfaceCaptureState> state = std::make_shared<SurfaceCaptureState>();
  state->window = window;
  state->width = target_width;
  state->height = target_height;
  state->render_context = render_context;
  state->vulkan_mode = vulkan_mode;

  if (vulkan_mode)
    ResetVulkanSessionState(true);

  {
    std::lock_guard lock(s_surface_mutex);
    s_surface_capture = state;
  }

  state->thread = std::thread(CaptureThreadMain, state);

  std::unique_lock lock(state->mutex);
  if (!state->cv.wait_for(lock, std::chrono::seconds(5), [&state] { return state->ready || state->failed; }) ||
      !state->ready)
  {
    lock.unlock();
    WARNING_LOG("Remote Play: EGL capture surface unavailable, keeping the readback path");
    StopSurfaceCapture();
    return false;
  }

  INFO_LOG("Remote Play: {} capture surface ready at {}x{}", vulkan_mode ? "Vulkan" : "EGL", target_width,
           target_height);
  return true;
#else
  (void)native_window;
  (void)width;
  (void)height;
  return false;
#endif
}

bool IsCaptureSurfaceActive()
{
#ifdef __ANDROID__
  const std::shared_ptr<SurfaceCaptureState> state = GetSurfaceCapture();
  if (!state)
    return false;

  std::lock_guard lock(state->mutex);
  return state->active;
#else
  return false;
#endif
}

void SetVulkanRendererActive(bool active, bool supports_hardware_buffer)
{
  s_vulkan_hardware_buffer_supported.store(supports_hardware_buffer, std::memory_order_release);
  s_vulkan_renderer_active.store(active, std::memory_order_release);
}

void OnVulkanDeviceDestroyed()
{
  // The capture thread may be reading hardware buffers; stop it before the caller frees them.
  StopSurfaceCapture();
  s_vulkan_hardware_buffer_supported.store(false, std::memory_order_release);
  s_vulkan_renderer_active.store(false, std::memory_order_release);
}

bool IsVulkanCaptureActive()
{
#ifdef __ANDROID__
  const std::shared_ptr<SurfaceCaptureState> state = GetSurfaceCapture();
  if (!state)
    return false;

  std::lock_guard lock(state->mutex);
  return state->active && state->vulkan_mode;
#else
  return false;
#endif
}

bool AcquireVulkanCaptureBuffer(void** hardware_buffer, s32* slot)
{
#ifdef __ANDROID__
  std::lock_guard lock(s_vulkan_mutex);
  if (!s_vulkan_session_active || s_vulkan_free_slots.empty())
    return false;

  const u32 index = s_vulkan_free_slots.back();
  s_vulkan_free_slots.pop_back();
  s_vulkan_in_flight_slots.push_back(index);
  *hardware_buffer = s_vulkan_slots[index].buffer;
  *slot = static_cast<s32>(index);
  return true;
#else
  (void)hardware_buffer;
  (void)slot;
  return false;
#endif
}

void SubmitVulkanCaptureBuffer(s32 slot, u64 timestamp_us)
{
#ifdef __ANDROID__
  std::lock_guard lock(s_vulkan_mutex);
  const auto it =
    std::find(s_vulkan_in_flight_slots.begin(), s_vulkan_in_flight_slots.end(), static_cast<u32>(slot));
  if (it != s_vulkan_in_flight_slots.end())
    s_vulkan_in_flight_slots.erase(it);

  if (s_vulkan_session_active)
    s_vulkan_ready_frames.emplace_back(static_cast<u32>(slot), timestamp_us);
  else
    s_vulkan_free_slots.push_back(static_cast<u32>(slot));

  s_vulkan_cv.notify_all();
#else
  (void)slot;
  (void)timestamp_us;
#endif
}

void ReleaseVulkanCaptureBuffer(s32 slot)
{
#ifdef __ANDROID__
  std::lock_guard lock(s_vulkan_mutex);
  const auto it =
    std::find(s_vulkan_in_flight_slots.begin(), s_vulkan_in_flight_slots.end(), static_cast<u32>(slot));
  if (it != s_vulkan_in_flight_slots.end())
    s_vulkan_in_flight_slots.erase(it);
  s_vulkan_free_slots.push_back(static_cast<u32>(slot));
#else
  (void)slot;
#endif
}

u32 GetVulkanCaptureGeneration()
{
  return s_vulkan_generation.load(std::memory_order_acquire);
}

bool CaptureOpenGLFrame(OpenGLContext* context, u32 source_width, u32 source_height)
{
#ifdef __ANDROID__
  if (context)
    s_render_context.store(context, std::memory_order_release);

  if (source_width == 0 || source_height == 0)
    return false;

  if (ProduceSurfaceFrame(source_width, source_height))
    return true;

  if (!s_capture_enabled.load(std::memory_order_relaxed))
    return false;

  return CaptureReadbackFrame(source_width, source_height);
#else
  (void)context;
  (void)source_width;
  (void)source_height;
  return false;
#endif
}

void OnRenderContextDestroyed(OpenGLContext* context)
{
#ifdef __ANDROID__
  if (!context)
    return;

  std::lock_guard lock(s_render_context_mutex);
  if (s_render_context.load(std::memory_order_acquire) != context)
    return;

  StopSurfaceCapture();
  s_surface_write_fbo = 0;
  s_render_context.store(nullptr, std::memory_order_release);
#else
  (void)context;
#endif
}

void SetAudioCaptureEnabled(bool enabled)
{
  std::lock_guard lock(s_audio_mutex);
  s_audio_capture_enabled.store(enabled, std::memory_order_relaxed);
  s_audio_read_pos = 0;
  s_audio_write_pos = 0;
  s_audio_buffered_frames = 0;
  s_audio_cv.notify_all();
}

bool IsAudioCaptureEnabled()
{
  return s_audio_capture_enabled.load(std::memory_order_relaxed);
}

void PushAudioFrames(const s16* samples, u32 frames, u32 channels, u32 sample_rate)
{
  if (!samples || frames == 0 || channels == 0 || !s_audio_capture_enabled.load(std::memory_order_relaxed))
    return;

  std::lock_guard lock(s_audio_mutex);
  if (s_audio_ring.empty())
    s_audio_ring.resize(AUDIO_RING_FRAMES * 2);
  if (sample_rate > 0)
    s_audio_sample_rate = sample_rate;

  if (frames > AUDIO_RING_FRAMES)
  {
    samples += static_cast<size_t>(frames - AUDIO_RING_FRAMES) * channels;
    frames = AUDIO_RING_FRAMES;
  }

  const u32 free_frames = AUDIO_RING_FRAMES - s_audio_buffered_frames;
  if (frames > free_frames)
  {
    // Drop the oldest audio rather than the newest.
    const u32 drop = frames - free_frames;
    s_audio_read_pos = (s_audio_read_pos + drop) % AUDIO_RING_FRAMES;
    s_audio_buffered_frames -= drop;
  }

  for (u32 i = 0; i < frames; i++)
  {
    const u32 pos = (s_audio_write_pos + i) % AUDIO_RING_FRAMES;
    const s16* const frame = samples + static_cast<size_t>(i) * channels;
    s_audio_ring[static_cast<size_t>(pos) * 2] = frame[0];
    s_audio_ring[static_cast<size_t>(pos) * 2 + 1] = (channels >= 2) ? frame[1] : frame[0];
  }
  s_audio_write_pos = (s_audio_write_pos + frames) % AUDIO_RING_FRAMES;
  s_audio_buffered_frames += frames;
  s_audio_last_push_us = NowMicroseconds();
  s_audio_cv.notify_one();
}

u32 PollAudioFrames(s16* buffer, u32 max_frames, u32* sample_rate, u64* timestamp_us, u32 timeout_ms)
{
  if (!buffer || max_frames == 0)
    return 0;

  std::unique_lock lock(s_audio_mutex);
  if (!s_audio_cv.wait_for(lock, std::chrono::milliseconds(timeout_ms), []() {
        return s_audio_buffered_frames > 0 || !s_audio_capture_enabled.load(std::memory_order_relaxed);
      }) ||
      s_audio_buffered_frames == 0)
  {
    return 0;
  }

  const u32 frames = std::min(max_frames, s_audio_buffered_frames);
  for (u32 i = 0; i < frames; i++)
  {
    const u32 pos = (s_audio_read_pos + i) % AUDIO_RING_FRAMES;
    buffer[i * 2] = s_audio_ring[static_cast<size_t>(pos) * 2];
    buffer[i * 2 + 1] = s_audio_ring[static_cast<size_t>(pos) * 2 + 1];
  }
  s_audio_read_pos = (s_audio_read_pos + frames) % AUDIO_RING_FRAMES;
  s_audio_buffered_frames -= frames;

  if (sample_rate)
    *sample_rate = s_audio_sample_rate;
  if (timestamp_us)
  {
    // Roughly when the oldest remaining frame was played.
    const u64 buffered_us =
      static_cast<u64>(s_audio_buffered_frames) * 1000000u / std::max<u32>(s_audio_sample_rate, 1);
    *timestamp_us = (s_audio_last_push_us > buffered_us) ? (s_audio_last_push_us - buffered_us) : 0;
  }
  return frames;
}

u32 GetAudioSampleRate()
{
  std::lock_guard lock(s_audio_mutex);
  return s_audio_sample_rate;
}

} // namespace RemotePlay
