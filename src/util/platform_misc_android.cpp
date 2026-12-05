// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#include "platform_misc.h"

#include "common/error.h"

#include <cerrno>
#include <csignal>
#include <unistd.h>

namespace PlatformMisc {

bool InitializeSocketSupport(Error* error)
{
  // Android delivers SIGPIPE for sockets just like Linux; ignore it and let the
  // socket calls return errors instead.
  if (signal(SIGPIPE, SIG_IGN) == SIG_ERR)
  {
    Error::SetErrno(error, "signal(SIGPIPE, SIG_IGN) failed: ", errno);
    return false;
  }

  return true;
}

void SuspendScreensaver()
{
  // The Android frontend keeps the screen on through the window/activity flags.
}

void ResumeScreensaver()
{
}

size_t GetRuntimePageSize()
{
  const long res = sysconf(_SC_PAGESIZE);
  return (res > 0) ? static_cast<size_t>(res) : 0;
}

bool PlaySoundAsync(const char* path)
{
  return false;
}

} // namespace PlatformMisc
