// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// Native AAudio output backend for Android. SDL's Android audio driver depends on
// SDL's Java glue classes, which this frontend does not ship, so the emulator talks
// to AAudio (API 26+) directly.

#include "common/assert.h"
#include "common/error.h"
#include "common/log.h"

#include "util/audio_stream.h"

#include <aaudio/AAudio.h>

#include <array>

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

  AAudioStream* m_stream = nullptr;
};

} // namespace

AndroidAudioStream::AndroidAudioStream(u32 sample_rate, const AudioStreamParameters& parameters)
  : AudioStream(sample_rate, parameters)
{
}

AndroidAudioStream::~AndroidAudioStream()
{
  CloseDevice();
}

std::unique_ptr<AudioStream> AudioStream::CreateAAudioStream(u32 sample_rate,
                                                             const AudioStreamParameters& parameters, Error* error)
{
  std::unique_ptr<AndroidAudioStream> stream = std::make_unique<AndroidAudioStream>(sample_rate, parameters);
  if (!stream->OpenDevice(error))
    stream.reset();

  return stream;
}

bool AndroidAudioStream::OpenDevice(Error* error)
{
  DebugAssert(!m_stream);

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
  AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
  AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
  AAudioStreamBuilder_setDataCallback(builder, &AndroidAudioStream::DataCallback, static_cast<void*>(this));
  AAudioStreamBuilder_setErrorCallback(builder, &AndroidAudioStream::ErrorCallback, static_cast<void*>(this));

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
    // Disabled
    &StereoSampleReaderImpl,
    // StereoLFE
    &SampleReaderImpl<AudioExpansionMode::StereoLFE, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_LFE>,
    // Quadraphonic
    &SampleReaderImpl<AudioExpansionMode::Quadraphonic, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
    // QuadraphonicLFE
    &SampleReaderImpl<AudioExpansionMode::QuadraphonicLFE, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_LFE, READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
    // Surround51
    &SampleReaderImpl<AudioExpansionMode::Surround51, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_FRONT_CENTER, READ_CHANNEL_LFE, READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
    // Surround71
    &SampleReaderImpl<AudioExpansionMode::Surround71, READ_CHANNEL_FRONT_LEFT, READ_CHANNEL_FRONT_RIGHT,
                      READ_CHANNEL_FRONT_CENTER, READ_CHANNEL_LFE, READ_CHANNEL_SIDE_LEFT, READ_CHANNEL_SIDE_RIGHT,
                      READ_CHANNEL_REAR_LEFT, READ_CHANNEL_REAR_RIGHT>,
  }};
  BaseInitialize(sample_readers[static_cast<size_t>(m_parameters.expansion_mode)]);

  result = AAudioStream_requestStart(m_stream);
  if (result != AAUDIO_OK)
  {
    Error::SetStringFmt(error, "AAudioStream_requestStart() failed: {}", AAudio_convertResultToText(result));
    CloseDevice();
    return false;
  }

  return true;
}

void AndroidAudioStream::CloseDevice()
{
  if (!m_stream)
    return;

  AAudioStream_requestStop(m_stream);
  AAudioStream_close(m_stream);
  m_stream = nullptr;
}

void AndroidAudioStream::SetPaused(bool paused)
{
  if (!m_stream || m_paused == paused)
    return;

  const aaudio_result_t result =
    paused ? AAudioStream_requestPause(m_stream) : AAudioStream_requestStart(m_stream);
  if (result != AAUDIO_OK)
    ERROR_LOG("AAudioStream_request{}() failed: {}", paused ? "Pause" : "Start", AAudio_convertResultToText(result));

  m_paused = paused;
}

aaudio_data_callback_result_t AndroidAudioStream::DataCallback(AAudioStream* stream, void* userdata, void* audio_data,
                                                               s32 num_frames)
{
  static_cast<AndroidAudioStream*>(userdata)->ReadFrames(static_cast<SampleType*>(audio_data),
                                                         static_cast<u32>(num_frames));
  return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void AndroidAudioStream::ErrorCallback(AAudioStream* stream, void* userdata, aaudio_result_t error)
{
  ERROR_LOG("AAudio stream error: {}", AAudio_convertResultToText(error));
}
