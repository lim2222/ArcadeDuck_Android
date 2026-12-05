// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0

#include "http_downloader.h"

#include "common/log.h"

Log_SetChannel(HTTPDownloader);

// Android support for libcurl is deferred until after the initial native
// milestones. Achievements and cover downloads check for a null downloader and
// report a normal error, so return null rather than pulling in a TLS stack.
#if defined(__ANDROID__)
std::unique_ptr<HTTPDownloader> HTTPDownloader::Create(std::string user_agent)
{
  ERROR_LOG("HTTP downloads are not available in this Android build");
  return nullptr;
}
#endif
