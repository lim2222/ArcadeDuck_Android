// SPDX-FileCopyrightText: 2019-2024 Connor McLaughlin <stenzek@gmail.com>
// SPDX-License-Identifier: (GPL-3.0 OR PolyForm-Strict-1.0.0)

#pragma once

#include "window_info.h"

#include "common/types.h"

#include <memory>
#include <span>

class Error;

class OpenGLContext
{
public:
  OpenGLContext(const WindowInfo& wi);
  virtual ~OpenGLContext();

  enum class Profile
  {
    NoProfile,
    Core,
    ES
  };

  struct Version
  {
    Profile profile;
    int major_version;
    int minor_version;
  };

  ALWAYS_INLINE const WindowInfo& GetWindowInfo() const { return m_wi; }
  ALWAYS_INLINE bool IsGLES() const { return (m_version.profile == Profile::ES); }
  ALWAYS_INLINE u32 GetSurfaceWidth() const { return m_wi.surface_width; }
  ALWAYS_INLINE u32 GetSurfaceHeight() const { return m_wi.surface_height; }
  ALWAYS_INLINE GPUTexture::Format GetSurfaceFormat() const { return m_wi.surface_format; }

  virtual void* GetProcAddress(const char* name) = 0;
  virtual bool ChangeSurface(const WindowInfo& new_wi) = 0;
  virtual void ResizeSurface(u32 new_surface_width = 0, u32 new_surface_height = 0) = 0;
  virtual bool SwapBuffers() = 0;
  virtual bool IsCurrent() const = 0;
  virtual bool MakeCurrent() = 0;
  virtual bool DoneCurrent() = 0;
  virtual bool SupportsNegativeSwapInterval() const = 0;
  virtual bool SetSwapInterval(s32 interval) = 0;
  virtual std::unique_ptr<OpenGLContext> CreateSharedContext(const WindowInfo& wi, Error* error) = 0;

  // Sets the timestamp (nanoseconds) attached to the next buffer swap, where supported.
  virtual bool SetPresentationTime(u64 timestamp_ns) { return false; }

  // Imports an Android hardware buffer as an external texture in the current context.
  // On success, writes the texture name and returns the EGLImage handle, which must stay alive
  // while the texture is used. Returns nullptr on failure.
  virtual void* CreateExternalImageTexture(void* hardware_buffer, u32* texture, Error* error) { return nullptr; }
  virtual void DestroyExternalImage(void* image) {}

  // Optional secondary window surface, used for Remote Play capture.
  virtual void* CreateWindowSurface(void* window, Error* error) { return nullptr; }
  virtual bool MakeCurrentSurface(void* surface) { return false; }
  virtual bool SwapSurface(void* surface) { return false; }
  virtual void DestroyWindowSurface(void* surface) {}
  virtual void* GetCurrentSurface() const { return nullptr; }

  static std::unique_ptr<OpenGLContext> Create(const WindowInfo& wi, Error* error);

protected:
  WindowInfo m_wi;
  Version m_version = {};
};
