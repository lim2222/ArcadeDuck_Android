// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Oboe-based Android audio output. Oboe can use either AAudio or OpenSL ES.

#include "common/assert.h"
#include "common/error.h"
#include "common/log.h"

#include "util/audio_stream.h"

#include <oboe/Oboe.h>

#include <algorithm>
#include <array>
#include <mutex>

Log_SetChannel(OboeAudioStream);

namespace {

class OboeAudioStream final : public AudioStream,
                              public oboe::AudioStreamDataCallback,
                              public oboe::AudioStreamErrorCallback
{
public:
  OboeAudioStream(u32 sample_rate, const AudioStreamParameters& parameters, bool prefer_aaudio);
  ~OboeAudioStream() override;

  bool OpenDevice(Error* error);
  void CloseDevice();

  void SetPaused(bool paused) override;

  oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audio_data, int32_t num_frames) override;
  void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;

private:
  static const char* GetApiName(oboe::AudioApi api);
  static const char* GetPerformanceModeName(oboe::PerformanceMode mode);
  static const char* GetSharingModeName(oboe::SharingMode mode);

  bool OpenStreamLocked(bool prefer_aaudio, Error* error);

  std::shared_ptr<oboe::AudioStream> m_stream;
  std::mutex m_stream_mutex;
  bool m_prefer_aaudio;
  bool m_closing = false;
};

} // namespace

OboeAudioStream::OboeAudioStream(u32 sample_rate, const AudioStreamParameters& parameters, bool prefer_aaudio)
  : AudioStream(sample_rate, parameters), m_prefer_aaudio(prefer_aaudio)
{
}

OboeAudioStream::~OboeAudioStream()
{
  CloseDevice();
}

std::unique_ptr<AudioStream> AudioStream::CreateOboeAudioStream(u32 sample_rate,
                                                               const AudioStreamParameters& parameters,
                                                               bool prefer_aaudio, Error* error)
{
  std::unique_ptr<OboeAudioStream> stream =
    std::make_unique<OboeAudioStream>(sample_rate, parameters, prefer_aaudio);
  if (!stream->OpenDevice(error))
    stream.reset();

  return stream;
}

const char* OboeAudioStream::GetApiName(oboe::AudioApi api)
{
  switch (api)
  {
    case oboe::AudioApi::AAudio:
      return "AAudio";
    case oboe::AudioApi::OpenSLES:
      return "OpenSL ES";
    default:
      return "Unspecified";
  }
}

const char* OboeAudioStream::GetPerformanceModeName(oboe::PerformanceMode mode)
{
  switch (mode)
  {
    case oboe::PerformanceMode::None:
      return "None";
    case oboe::PerformanceMode::LowLatency:
      return "LowLatency";
    case oboe::PerformanceMode::PowerSaving:
      return "PowerSaving";
    default:
      return "Unknown";
  }
}

const char* OboeAudioStream::GetSharingModeName(oboe::SharingMode mode)
{
  switch (mode)
  {
    case oboe::SharingMode::Exclusive:
      return "Exclusive";
    case oboe::SharingMode::Shared:
      return "Shared";
    default:
      return "Unknown";
  }
}

bool OboeAudioStream::OpenDevice(Error* error)
{
  std::lock_guard lock(m_stream_mutex);
  m_closing = false;
  return OpenStreamLocked(m_prefer_aaudio, error);
}

bool OboeAudioStream::OpenStreamLocked(bool prefer_aaudio, Error* error)
{
  if (m_stream)
  {
    m_stream->requestStop();
    m_stream->close();
    m_stream.reset();
  }

  const bool low_latency_mode = (m_parameters.stretch_mode == AudioStretchMode::LowLatency);
  const u32 target_latency_ms =
    low_latency_mode ? m_parameters.low_latency_buffer_ms : m_parameters.output_latency_ms;
  const bool minimal_latency = m_parameters.output_latency_minimal;

  const s32 requested_capacity =
    (!minimal_latency && target_latency_ms > 0) ?
      static_cast<s32>(std::max<u32>(1, (m_sample_rate * target_latency_ms) / 1000)) :
      0;
  if (requested_capacity > 0)
  {
    INFO_LOG("Oboe requested latency: {} ms ({} frames, {})", target_latency_ms, requested_capacity,
             low_latency_mode ? "low latency" : "output");
  }

  const auto open_stream = [&](s32 buffer_capacity) {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
      ->setFormat(oboe::AudioFormat::I16)
      ->setSampleRate(static_cast<s32>(m_sample_rate))
      ->setChannelCount(static_cast<s32>(m_output_channels))
      ->setDataCallback(this)
      ->setErrorCallback(this)
      ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
      ->setSharingMode(oboe::SharingMode::Shared)
      ->setAudioApi(prefer_aaudio ? oboe::AudioApi::AAudio : oboe::AudioApi::OpenSLES);
    if (buffer_capacity > 0)
      builder.setBufferCapacityInFrames(buffer_capacity);
    return builder.openStream(m_stream);
  };

  oboe::Result result = open_stream(requested_capacity);
  if (result != oboe::Result::OK)
  {
    Error::SetStringFmt(error, "Oboe openStream() failed: {}", oboe::convertToText(result));
    m_stream.reset();
    return false;
  }

  // Bluetooth and other high-latency outputs glitch with a very small queue. Keep at
  // least four bursts of headroom, still well below the native AAudio default.
  static constexpr s32 MIN_BUFFER_BURSTS = 4;
  const s32 burst = m_stream->getFramesPerBurst();
  if (burst > 0 && m_stream->getBufferCapacityInFrames() < burst * MIN_BUFFER_BURSTS)
  {
    const s32 new_capacity = burst * MIN_BUFFER_BURSTS;
    WARNING_LOG("Oboe buffer capacity {} is below {} bursts, reopening with {}",
                m_stream->getBufferCapacityInFrames(), MIN_BUFFER_BURSTS, new_capacity);
    m_stream->close();
    m_stream.reset();

    result = open_stream(new_capacity);
    if (result != oboe::Result::OK)
    {
      Error::SetStringFmt(error, "Oboe openStream() failed: {}", oboe::convertToText(result));
      m_stream.reset();
      return false;
    }
  }

  // The low-latency target must be at least a couple of hardware bursts, otherwise
  // every callback starts from an underrun on high-latency outputs (Bluetooth).
  const s32 final_burst = m_stream->getFramesPerBurst();
  const u32 burst_ms = (static_cast<u64>(std::max<s32>(final_burst, 1)) * 1000u + m_sample_rate - 1u) / m_sample_rate;
  if (m_parameters.stretch_mode == AudioStretchMode::LowLatency &&
      m_parameters.low_latency_buffer_ms < burst_ms * 2u)
  {
    const u32 old_target = m_parameters.low_latency_buffer_ms;
    m_parameters.low_latency_buffer_ms = burst_ms * 2u;
    INFO_LOG("Oboe burst is {} frames ({} ms), raising low-latency target from {} to {} ms", final_burst,
             burst_ms, old_target, m_parameters.low_latency_buffer_ms);
  }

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
  SetBackendPeriodFrames(static_cast<u32>(m_stream->getFramesPerBurst()));

  INFO_LOG("Opened Oboe stream: API={}, rate={}, channels={} (requested {}), framesPerBurst={}, bufferSize={}, "
           "bufferCapacity={}, performanceMode={}, sharingMode={}",
           GetApiName(m_stream->getAudioApi()), m_stream->getSampleRate(), m_stream->getChannelCount(),
           m_output_channels, m_stream->getFramesPerBurst(), m_stream->getBufferSizeInFrames(),
           m_stream->getBufferCapacityInFrames(), GetPerformanceModeName(m_stream->getPerformanceMode()),
           GetSharingModeName(m_stream->getSharingMode()));

  m_prefer_aaudio = prefer_aaudio;
  const oboe::Result start_result = m_stream->requestStart();
  if (start_result != oboe::Result::OK)
  {
    Error::SetStringFmt(error, "Oboe requestStart() failed: {}", oboe::convertToText(start_result));
    m_stream->close();
    m_stream.reset();
    return false;
  }

  return true;
}

void OboeAudioStream::CloseDevice()
{
  std::lock_guard lock(m_stream_mutex);
  if (!m_stream)
    return;

  m_closing = true;
  m_stream->requestStop();
  m_stream->close();
  m_stream.reset();
  m_closing = false;
}

void OboeAudioStream::SetPaused(bool paused)
{
  std::lock_guard lock(m_stream_mutex);
  if (!m_stream)
  {
    if (!paused)
    {
      Error error;
      if (!OpenStreamLocked(m_prefer_aaudio, &error))
        ERROR_LOG("Failed to reopen Oboe stream: {}", error.GetDescription());
      else
        m_paused = false;
    }
    return;
  }

  if (m_paused == paused)
    return;

  const oboe::Result result = paused ? m_stream->requestPause() : m_stream->requestStart();
  if (result != oboe::Result::OK)
    ERROR_LOG("Oboe request{}() failed: {}", paused ? "Pause" : "Start", oboe::convertToText(result));
  else
    m_paused = paused;
}

oboe::DataCallbackResult OboeAudioStream::onAudioReady(oboe::AudioStream* stream, void* audio_data,
                                                       int32_t num_frames)
{
  ReadFrames(static_cast<SampleType*>(audio_data), static_cast<u32>(num_frames));
  return oboe::DataCallbackResult::Continue;
}

void OboeAudioStream::onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error)
{
  ERROR_LOG("Oboe stream error after close: {}", oboe::convertToText(error));
  if (error != oboe::Result::ErrorDisconnected)
    return;

  std::lock_guard lock(m_stream_mutex);
  if (m_closing)
    return;

  // The old stream is already closed by Oboe. Try the same API, then the other one.
  m_stream.reset();
  Error reopen_error;
  if (!OpenStreamLocked(m_prefer_aaudio, &reopen_error) &&
      !OpenStreamLocked(!m_prefer_aaudio, &reopen_error))
  {
    ERROR_LOG("Failed to reopen Oboe stream after disconnect: {}", reopen_error.GetDescription());
    return;
  }

  m_paused = false;
}
