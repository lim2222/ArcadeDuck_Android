// SPDX-FileCopyrightText: 2026 StillJC
// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Modified for ArcadeDuck by lim2222, 2026.
//
// Native AAudio output backend for Android. SDL's Android audio driver depends on
// SDL's Java glue classes, which this frontend does not ship, so the emulator talks
// to AAudio (API 26+) directly.

#include "common/assert.h"
#include "common/error.h"
#include "common/log.h"

#include "util/audio_stream.h"
#include "util/remote_play_capture.h"

#include <aaudio/AAudio.h>

#include <algorithm>
#include <array>
#include <condition_variable>
#include <mutex>
#include <thread>

Log_SetChannel(AndroidAudioStream);

namespace {

class AndroidAudioStream final : public AudioStream
{
public:
  AndroidAudioStream(u32 sample_rate, const AudioStreamParameters& parameters);
  ~AndroidAudioStream() override;

  bool OpenDevice(Error* error);
  void CloseDevice();

  void SetPaused(bool paused) override;

protected:
  static aaudio_data_callback_result_t DataCallback(AAudioStream* stream, void* userdata, void* audio_data,
                                                    s32 num_frames);
  static void ErrorCallback(AAudioStream* stream, void* userdata, aaudio_result_t error);

private:
  bool OpenStreamLocked(Error* error);
  void ReopenAfterDisconnect();
  void StopWatchdog();

  AAudioStream* m_stream = nullptr;
  std::mutex m_stream_mutex;
  std::thread m_watchdog_thread;
  std::mutex m_watchdog_mutex;
  std::condition_variable m_watchdog_cv;
  bool m_watchdog_exit = false;
  bool m_reconnect_requested = false;
  bool m_closing = false;
};

} // namespace

AndroidAudioStream::AndroidAudioStream(u32 sample_rate, const AudioStreamParameters& parameters)
  : AudioStream(sample_rate, parameters)
{
  // AAudio's error callback must not close/reopen the stream itself, so hand that
  // work to this thread.
  m_watchdog_thread = std::thread([this]() {
    std::unique_lock lock(m_watchdog_mutex);
    for (;;)
    {
      m_watchdog_cv.wait(lock, [this]() { return m_watchdog_exit || m_reconnect_requested; });
      if (m_watchdog_exit)
        break;

      m_reconnect_requested = false;
      lock.unlock();
      ReopenAfterDisconnect();
      lock.lock();
    }
  });
}

AndroidAudioStream::~AndroidAudioStream()
{
  CloseDevice();
}

std::unique_ptr<AudioStream> AudioStream::CreateAAudioStream(u32 sample_rate,
                                                             const AudioStreamParameters& parameters,
                                                             Error* error)
{
  std::unique_ptr<AndroidAudioStream> stream = std::make_unique<AndroidAudioStream>(sample_rate, parameters);
  if (!stream->OpenDevice(error))
    stream.reset();

  return stream;
}

bool AndroidAudioStream::OpenDevice(Error* error)
{
  std::lock_guard lock(m_stream_mutex);
  m_closing = false;
  return OpenStreamLocked(error);
}

bool AndroidAudioStream::OpenStreamLocked(Error* error)
{
  if (m_stream)
  {
    AAudioStream_requestStop(m_stream);
    AAudioStream_close(m_stream);
    m_stream = nullptr;
  }

  AAudioStreamBuilder* builder = nullptr;
  aaudio_result_t result = AAudio_createStreamBuilder(&builder);
  if (result != AAUDIO_OK)
  {
    Error::SetStringFmt(error, "AAudio_createStreamBuilder() failed: {}", AAudio_convertResultToText(result));
    return false;
  }

  AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
  AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
  AAudioStreamBuilder_setSampleRate(builder, static_cast<s32>(m_sample_rate));
  AAudioStreamBuilder_setChannelCount(builder, m_output_channels);

  const bool low_latency_mode = (m_parameters.stretch_mode == AudioStretchMode::LowLatency);
  const u32 target_latency_ms =
    low_latency_mode ? m_parameters.low_latency_buffer_ms : m_parameters.output_latency_ms;
  const bool minimal_latency = m_parameters.output_latency_minimal;

  AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
  AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
  AAudioStreamBuilder_setDataCallback(builder, &AndroidAudioStream::DataCallback, static_cast<void*>(this));
  AAudioStreamBuilder_setErrorCallback(builder, &AndroidAudioStream::ErrorCallback, static_cast<void*>(this));

  if (!minimal_latency && target_latency_ms > 0)
  {
    const u32 target_frames = std::max<u32>(1, (m_sample_rate * target_latency_ms) / 1000);
    // Only the capacity is requested; AAudio keeps choosing a burst-sized callback.
    AAudioStreamBuilder_setBufferCapacityInFrames(builder, static_cast<s32>(target_frames));
    INFO_LOG("AAudio requested latency: {} ms ({} frames, {})", target_latency_ms, target_frames,
             low_latency_mode ? "low latency" : "output");
  }

  result = AAudioStreamBuilder_openStream(builder, &m_stream);
  AAudioStreamBuilder_delete(builder);
  if (result != AAUDIO_OK)
  {
    Error::SetStringFmt(error, "AAudioStreamBuilder_openStream() failed: {}", AAudio_convertResultToText(result));
    m_stream = nullptr;
    return false;
  }

  INFO_LOG("Opened AAudio stream: rate={} channels={} frames_per_burst={} buffer_capacity={}",
           AAudioStream_getSampleRate(m_stream), AAudioStream_getChannelCount(m_stream),
           AAudioStream_getFramesPerBurst(m_stream), AAudioStream_getBufferCapacityInFrames(m_stream));

  // The low-latency buffer logic sizes itself from the hardware period.
  SetBackendPeriodFrames(static_cast<u32>(AAudioStream_getFramesPerBurst(m_stream)));

  static constexpr const std::array<SampleReader, static_cast<size_t>(AudioExpansionMode::Count)> sample_readers = {{
    &StereoSampleReaderImpl,
    &SampleReaderImpl<AudioExpansionMode::StereoLFE, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_LFE>,
    &SampleReaderImpl<AudioExpansionMode::Quadraphonic, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
    &SampleReaderImpl<AudioExpansionMode::QuadraphonicLFE, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_LFE, READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
    &SampleReaderImpl<AudioExpansionMode::Surround51, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_FRONT_CENTER, READ_CHANNEL_LFE, READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
    &SampleReaderImpl<AudioExpansionMode::Surround71, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_FRONT_CENTER, READ_CHANNEL_LFE, READ_CHANNEL_SIDE_LEFT, READ_CHANNEL_SIDE_RIGHT,
                      READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
  }};
  BaseInitialize(sample_readers[static_cast<size_t>(m_parameters.expansion_mode)]);

  result = AAudioStream_requestStart(m_stream);
  if (result != AAUDIO_OK)
  {
    Error::SetStringFmt(error, "AAudioStream_requestStart() failed: {}", AAudio_convertResultToText(result));
    AAudioStream_close(m_stream);
    m_stream = nullptr;
    return false;
  }

  return true;
}

void AndroidAudioStream::CloseDevice()
{
  {
    std::lock_guard lock(m_stream_mutex);
    m_closing = true;
    if (m_stream)
    {
      AAudioStream_requestStop(m_stream);
      AAudioStream_close(m_stream);
      m_stream = nullptr;
    }
  }

  {
    std::lock_guard lock(m_watchdog_mutex);
    m_watchdog_exit = true;
  }
  m_watchdog_cv.notify_all();
  if (m_watchdog_thread.joinable())
    m_watchdog_thread.join();
}

void AndroidAudioStream::SetPaused(bool paused)
{
  std::lock_guard lock(m_stream_mutex);
  if (!m_stream || m_paused == paused)
    return;

  const aaudio_result_t result =
    paused ? AAudioStream_requestPause(m_stream) : AAudioStream_requestStart(m_stream);
  if (result != AAUDIO_OK)
    ERROR_LOG("AAudioStream_request{}() failed: {}", paused ? "Pause" : "Start", AAudio_convertResultToText(result));
  else
    m_paused = paused;
}

aaudio_data_callback_result_t AndroidAudioStream::DataCallback(AAudioStream* stream, void* userdata,
                                                               void* audio_data, s32 num_frames)
{
  AndroidAudioStream* const self = static_cast<AndroidAudioStream*>(userdata);
  const u32 frames = static_cast<u32>(num_frames);
  self->ReadFrames(static_cast<SampleType*>(audio_data), frames);

  // Tap the final mixed output for Remote Play; a no-op unless a viewer enabled it.
  RemotePlay::PushAudioFrames(static_cast<const s16*>(audio_data), frames, self->m_output_channels,
                             self->GetSampleRate());
  return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void AndroidAudioStream::ErrorCallback(AAudioStream* stream, void* userdata, aaudio_result_t error)
{
  ERROR_LOG("AAudio stream error: {}", AAudio_convertResultToText(error));
  if (error != AAUDIO_ERROR_DISCONNECTED)
    return;

  AndroidAudioStream* const self = static_cast<AndroidAudioStream*>(userdata);
  {
    std::lock_guard lock(self->m_watchdog_mutex);
    self->m_reconnect_requested = true;
  }
  self->m_watchdog_cv.notify_one();
}

void AndroidAudioStream::ReopenAfterDisconnect()
{
  std::lock_guard lock(m_stream_mutex);
  if (m_closing)
    return;

  WARNING_LOG("AAudio device disconnected, reopening stream");
  Error error;
  if (!OpenStreamLocked(&error))
  {
    ERROR_LOG("Failed to reopen AAudio stream: {}", error.GetDescription());
    return;
  }

  m_paused = false;
}
