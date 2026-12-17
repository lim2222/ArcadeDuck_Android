// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// JNI entry points for libarcadeduck.so. They are registered by name from
// JNI_OnLoad(), so the Kotlin/Java class can be renamed without touching every
// function here.

#include "android_host.h"
#include "android_game_library.h"
#include "android_input_source.h"

#include "util/remote_play_capture.h"
#include "core/netplay_session.h"
#include "core/system.h"

#include "common/file_system.h"
#include "common/path.h"

#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <string>
#include <vector>

// The only place the Java/Kotlin class path is written.
static constexpr const char* NATIVE_BRIDGE_CLASS = "org/arcadeduck/NativeBridge";

namespace {

JavaVM* s_java_vm = nullptr;
jclass s_native_bridge_class = nullptr;
jmethodID s_on_host_message = nullptr;
jmethodID s_on_osd_message = nullptr;
jmethodID s_on_performance_stats = nullptr;
jmethodID s_on_rumble = nullptr;

std::string JStringToStdString(JNIEnv* env, jstring value)
{
  if (!value)
    return {};

  const char* chars = env->GetStringUTFChars(value, nullptr);
  if (!chars)
    return {};

  std::string result(chars);
  env->ReleaseStringUTFChars(value, chars);
  return result;
}

jstring StdStringToJString(JNIEnv* env, const std::string& value)
{
  return env->NewStringUTF(value.c_str());
}

} // namespace

void AndroidHost::ReportHostMessage(const std::string& message)
{
  if (!s_java_vm || !s_native_bridge_class || !s_on_host_message)
    return;

  JNIEnv* env = nullptr;
  bool attached = false;
  if (s_java_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
  {
    if (s_java_vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
      return;
    attached = true;
  }

  jstring jmessage = env->NewStringUTF(message.c_str());
  env->CallStaticVoidMethod(s_native_bridge_class, s_on_host_message, jmessage);
  env->DeleteLocalRef(jmessage);
  if (env->ExceptionCheck())
    env->ExceptionClear();
  if (attached)
    s_java_vm->DetachCurrentThread();
}

void AndroidHost::ReportOSDMessage(int action, const std::string& key, const std::string& message, float duration)
{
  if (!s_java_vm || !s_native_bridge_class || !s_on_osd_message)
    return;

  JNIEnv* env = nullptr;
  bool attached = false;
  if (s_java_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
  {
    if (s_java_vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
      return;
    attached = true;
  }

  jstring jkey = env->NewStringUTF(key.c_str());
  jstring jmessage = env->NewStringUTF(message.c_str());
  env->CallStaticVoidMethod(s_native_bridge_class, s_on_osd_message, static_cast<jint>(action), jkey, jmessage,
                           static_cast<jfloat>(duration));
  env->DeleteLocalRef(jkey);
  env->DeleteLocalRef(jmessage);
  if (env->ExceptionCheck())
    env->ExceptionClear();
  if (attached)
    s_java_vm->DetachCurrentThread();
}

void AndroidHost::ReportPerformanceStats(const std::string& text)
{
  if (!s_java_vm || !s_native_bridge_class || !s_on_performance_stats)
    return;

  JNIEnv* env = nullptr;
  bool attached = false;
  if (s_java_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
  {
    if (s_java_vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
      return;
    attached = true;
  }

  jstring jtext = env->NewStringUTF(text.c_str());
  env->CallStaticVoidMethod(s_native_bridge_class, s_on_performance_stats, jtext);
  env->DeleteLocalRef(jtext);
  if (env->ExceptionCheck())
    env->ExceptionClear();
  if (attached)
    s_java_vm->DetachCurrentThread();
}

void AndroidHost::ReportRumble(u32 port, u8 large, u8 small)
{
  if (!s_java_vm || !s_native_bridge_class || !s_on_rumble)
    return;

  JNIEnv* env = nullptr;
  bool attached = false;
  if (s_java_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
  {
    if (s_java_vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
      return;
    attached = true;
  }

  env->CallStaticVoidMethod(s_native_bridge_class, s_on_rumble, static_cast<jint>(port),
                           static_cast<jint>(large), static_cast<jint>(small));
  if (env->ExceptionCheck())
    env->ExceptionClear();
  if (attached)
    s_java_vm->DetachCurrentThread();
}

static jboolean JNI_init(JNIEnv* env, jclass clazz, jstring data_root, jstring resources_root)
{
  AndroidHost::SetFolders(JStringToStdString(env, data_root), JStringToStdString(env, resources_root));
  return AndroidHost::Initialize() ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNI_initWithAssets(JNIEnv* env, jclass clazz, jstring data_root, jstring resources_root,
                                   jobject asset_manager)
{
  AndroidHost::SetFolders(JStringToStdString(env, data_root), JStringToStdString(env, resources_root));
  AndroidHost::SetAssetManager(env, asset_manager);
  return AndroidHost::Initialize() ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNI_bootArcade(JNIEnv* env, jclass clazz, jstring rom_path)
{
  return AndroidHost::BootArcade(JStringToStdString(env, rom_path)) ? JNI_TRUE : JNI_FALSE;
}

static void JNI_stop(JNIEnv* env, jclass clazz)
{
  AndroidHost::Stop();
}

static void JNI_shutdown(JNIEnv* env, jclass clazz)
{
  AndroidHost::Shutdown();
}

static jintArray JNI_getDisplaySize(JNIEnv* env, jclass clazz)
{
  const std::array<u32, 2> size = AndroidHost::GetDisplaySize();
  const jint values[2] = {static_cast<jint>(size[0]), static_cast<jint>(size[1])};
  jintArray result = env->NewIntArray(2);
  env->SetIntArrayRegion(result, 0, 2, values);
  return result;
}

static jint JNI_setSurface(JNIEnv* env, jclass clazz, jobject surface, jint width, jint height)
{
  ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
  return static_cast<jint>(AndroidHost::SetNativeWindow(window, static_cast<u32>(width), static_cast<u32>(height)));
}

static void JNI_clearSurface(JNIEnv* env, jclass clazz, jint generation)
{
  AndroidHost::ClearNativeWindow(static_cast<u32>(generation));
}

static void JNI_setRemotePlayCaptureEnabled(JNIEnv* env, jclass clazz, jboolean enabled, jint width,
                                            jint height)
{
  RemotePlay::SetCaptureEnabled(enabled == JNI_TRUE, static_cast<u32>(std::max<jint>(width, 2)),
                                static_cast<u32>(std::max<jint>(height, 2)));
}

static jboolean JNI_setRemotePlayCaptureSurface(JNIEnv* env, jclass clazz, jobject surface, jint width,
                                                jint height)
{
  ANativeWindow* const window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
  const bool result = RemotePlay::SetCaptureSurface(
    window, static_cast<u32>(std::max<jint>(width, 2)), static_cast<u32>(std::max<jint>(height, 2)));
  if (window)
    ANativeWindow_release(window);
  return result ? JNI_TRUE : JNI_FALSE;
}

static jint JNI_pollRemoteVideo(JNIEnv* env, jclass clazz, jobject buffer, jlongArray info, jint timeout_ms)
{
  u8* const dst = static_cast<u8*>(env->GetDirectBufferAddress(buffer));
  const jlong capacity = env->GetDirectBufferCapacity(buffer);
  if (!dst || capacity <= 0 || !info || env->GetArrayLength(info) < 4)
    return 0;

  u32 width = 0;
  u32 height = 0;
  u64 timestamp_us = 0;
  u32 capture_us = 0;
  const u32 size = RemotePlay::PollVideoFrame(dst, static_cast<u32>(capacity), &width, &height,
                                             &timestamp_us, &capture_us,
                                             static_cast<u32>(std::max<jint>(timeout_ms, 0)));
  if (size == 0)
    return 0;

  const jlong values[4] = {static_cast<jlong>(width), static_cast<jlong>(height),
                           static_cast<jlong>(timestamp_us), static_cast<jlong>(capture_us)};
  env->SetLongArrayRegion(info, 0, 4, values);
  return static_cast<jint>(size);
}

static jboolean JNI_setRemotePlayAudioEnabled(JNIEnv* env, jclass clazz, jboolean enabled)
{
  RemotePlay::SetAudioCaptureEnabled(enabled == JNI_TRUE);
  return JNI_TRUE;
}

static jint JNI_pollRemoteAudio(JNIEnv* env, jclass clazz, jobject buffer, jlongArray info, jint max_frames,
                                jint timeout_ms)
{
  s16* const dst = static_cast<s16*>(env->GetDirectBufferAddress(buffer));
  const jlong capacity = env->GetDirectBufferCapacity(buffer);
  if (!dst || capacity < 4 || !info || env->GetArrayLength(info) < 2)
    return 0;

  const u32 frames_limit =
    std::min<u32>(static_cast<u32>(std::max<jint>(max_frames, 0)), static_cast<u32>(capacity / 4));
  u32 sample_rate = 0;
  u64 timestamp_us = 0;
  const u32 frames = RemotePlay::PollAudioFrames(dst, frames_limit, &sample_rate, &timestamp_us,
                                                static_cast<u32>(std::max<jint>(timeout_ms, 0)));
  if (frames == 0)
    return 0;

  const jlong values[2] = {static_cast<jlong>(sample_rate), static_cast<jlong>(timestamp_us)};
  env->SetLongArrayRegion(info, 0, 2, values);
  return static_cast<jint>(frames);
}

static jint JNI_getRemotePlayAudioSampleRate(JNIEnv* env, jclass clazz)
{
  return static_cast<jint>(RemotePlay::GetAudioSampleRate());
}

// --- netplay ---

static constexpr size_t NETPLAY_SOURCE_SIZE = sizeof(u32) + NetplaySession::AXIS_COUNT * sizeof(float);
static constexpr size_t NETPLAY_PACKET_SIZE = NetplaySession::SOURCES_PER_PLAYER * NETPLAY_SOURCE_SIZE;

static void JNI_netplayStart(JNIEnv* env, jclass clazz, jint local_player)
{
  NetplaySession::Start(static_cast<u32>(local_player));
}

static void JNI_netplayStop(JNIEnv* env, jclass clazz)
{
  NetplaySession::Stop();
}

static jboolean JNI_netplayIsActive(JNIEnv* env, jclass clazz)
{
  return NetplaySession::IsActive() ? JNI_TRUE : JNI_FALSE;
}

static jint JNI_netplayLocalPlayer(JNIEnv* env, jclass clazz)
{
  return static_cast<jint>(NetplaySession::GetLocalPlayer());
}

static void JNI_netplayPushPeerInput(JNIEnv* env, jclass clazz, jint frame, jobject buffer)
{
  const u8* const data = static_cast<const u8*>(env->GetDirectBufferAddress(buffer));
  const jlong capacity = env->GetDirectBufferCapacity(buffer);
  if (!data || capacity < static_cast<jlong>(NETPLAY_PACKET_SIZE))
    return;

  NetplaySession::FramePacket packet;
  packet.frame = static_cast<u32>(frame);
  for (u32 i = 0; i < NetplaySession::SOURCES_PER_PLAYER; i++)
  {
    const u8* const source_data = data + i * NETPLAY_SOURCE_SIZE;
    NetplaySession::SourceState& source = packet.sources[i];
    std::memcpy(&source.buttons, source_data, sizeof(source.buttons));
    std::memcpy(source.axes.data(), source_data + sizeof(source.buttons),
                NetplaySession::AXIS_COUNT * sizeof(float));
  }
  NetplaySession::PushPeerPacket(packet);
}

static jint JNI_netplayPollOutgoingInput(JNIEnv* env, jclass clazz, jobject buffer)
{
  u8* const data = static_cast<u8*>(env->GetDirectBufferAddress(buffer));
  const jlong capacity = env->GetDirectBufferCapacity(buffer);
  if (!data || capacity < static_cast<jlong>(NETPLAY_PACKET_SIZE))
    return -1;

  NetplaySession::FramePacket packet;
  if (!NetplaySession::PollOutgoingPacket(&packet))
    return -1;

  for (u32 i = 0; i < NetplaySession::SOURCES_PER_PLAYER; i++)
  {
    u8* const source_data = data + i * NETPLAY_SOURCE_SIZE;
    const NetplaySession::SourceState& source = packet.sources[i];
    std::memcpy(source_data, &source.buttons, sizeof(source.buttons));
    std::memcpy(source_data + sizeof(source.buttons), source.axes.data(),
                NetplaySession::AXIS_COUNT * sizeof(float));
  }
  return static_cast<jint>(packet.frame);
}

static void JNI_netplayPushPeerCRC(JNIEnv* env, jclass clazz, jint frame, jint crc)
{
  NetplaySession::PushPeerCRC(static_cast<u32>(frame), static_cast<u32>(crc));
}

static jboolean JNI_netplayPollOutgoingCRC(JNIEnv* env, jclass clazz, jintArray out)
{
  u32 frame = 0;
  u32 crc = 0;
  if (!NetplaySession::PollOutgoingCRC(&frame, &crc))
    return JNI_FALSE;

  const jint values[2] = {static_cast<jint>(frame), static_cast<jint>(crc)};
  env->SetIntArrayRegion(out, 0, 2, values);
  return JNI_TRUE;
}

static jboolean JNI_netplayRequestStateSave(JNIEnv* env, jclass clazz, jstring path)
{
  NetplaySession::RequestStateSave(JStringToStdString(env, path));
  return JNI_TRUE;
}

static jboolean JNI_netplayIsStateSaveComplete(JNIEnv* env, jclass clazz)
{
  return NetplaySession::IsStateSaveComplete() ? JNI_TRUE : JNI_FALSE;
}

static void JNI_netplayRequestStateLoad(JNIEnv* env, jclass clazz, jstring path, jint local_player,
                                              jboolean reset_first)
{
  NetplaySession::RequestStateLoad(JStringToStdString(env, path), static_cast<u32>(local_player),
                                   reset_first == JNI_TRUE);
}

static void JNI_netplayReleaseStateHold(JNIEnv* env, jclass clazz)
{
  NetplaySession::ReleaseStateHold();
}

static void JNI_netplaySetInputDelay(JNIEnv* env, jclass clazz, jint frames)
{
  NetplaySession::SetInputDelay(static_cast<u32>(frames));
}

static jstring JNI_getRunningGameId(JNIEnv* env, jclass clazz)
{
  return StdStringToJString(env, System::GetGameSerial());
}

static jboolean JNI_netplayDumpNVRAM(JNIEnv* env, jclass clazz, jstring directory, jstring prefix)
{
  return System::DumpArcadeNVRAM(JStringToStdString(env, directory), JStringToStdString(env, prefix)) ? JNI_TRUE :
                                                                                                      JNI_FALSE;
}

static jboolean JNI_netplayInstallNVRAM(JNIEnv* env, jclass clazz, jstring game_id, jstring component_id,
                                        jobject buffer)
{
  const void* const data = env->GetDirectBufferAddress(buffer);
  const jlong size = env->GetDirectBufferCapacity(buffer);
  if (!data || size < 0)
    return JNI_FALSE;

  // The game id is passed explicitly because the peer installs the host's NVRAM before its own
  // game is booted, when no running serial is available.
  const std::string game(JStringToStdString(env, game_id));
  if (game.empty())
    return JNI_FALSE;

  const std::string path =
    Path::Combine(Path::Combine(EmuFolders::NVRAM, game), JStringToStdString(env, component_id));
  const std::string directory(Path::GetDirectory(path));
  if (!FileSystem::CreateDirectory(directory.c_str(), false))
    return JNI_FALSE;

  return FileSystem::WriteBinaryFile(path.c_str(), data, static_cast<size_t>(size)) ? JNI_TRUE : JNI_FALSE;
}

static void JNI_setTouchPlayer(JNIEnv* env, jclass clazz, jint player)
{
  AndroidInput::SetTouchSource((player == 2) ? 3 : 0);
}

static void JNI_setButton(JNIEnv* env, jclass clazz, jint button, jboolean pressed)
{
  AndroidInput::PushButtonEvent(static_cast<u32>(button), pressed == JNI_TRUE);
}

static void JNI_setAxis(JNIEnv* env, jclass clazz, jint axis, jfloat value)
{
  AndroidInput::PushAxisEvent(static_cast<u32>(axis), value);
}

static void JNI_setGamepadButton(JNIEnv* env, jclass clazz, jint controller, jint button, jboolean pressed)
{
  AndroidInput::PushGamepadButtonEvent(static_cast<u32>(controller), static_cast<u32>(button),
                                       pressed == JNI_TRUE);
}

static void JNI_setGamepadAxis(JNIEnv* env, jclass clazz, jint controller, jint axis, jfloat value)
{
  AndroidInput::PushGamepadAxisEvent(static_cast<u32>(controller), static_cast<u32>(axis), value);
}

static void JNI_releaseAllInputs(JNIEnv* env, jclass clazz)
{
  AndroidInput::ReleaseAllEvents();
}

static void JNI_setPaused(JNIEnv* env, jclass clazz, jboolean paused)
{
  AndroidHost::SetPaused(paused == JNI_TRUE);
}

static void JNI_setVolume(JNIEnv* env, jclass clazz, jint volume)
{
  AndroidHost::SetVolume(volume);
}

static void JNI_setMuted(JNIEnv* env, jclass clazz, jboolean muted)
{
  AndroidHost::SetMuted(muted == JNI_TRUE);
}

static jboolean JNI_saveState(JNIEnv* env, jclass clazz, jint slot)
{
  return AndroidHost::SaveState(slot) ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNI_loadState(JNIEnv* env, jclass clazz, jint slot)
{
  return AndroidHost::LoadState(slot) ? JNI_TRUE : JNI_FALSE;
}

static void JNI_setRendererPreference(JNIEnv* env, jclass clazz, jint renderer)
{
  AndroidHost::SetRendererPreference(renderer);
}

static void JNI_setResolutionScale(JNIEnv* env, jclass clazz, jint scale)
{
  AndroidHost::SetResolutionScale(scale);
}

static void JNI_setDisplayAlignment(JNIEnv* env, jclass clazz, jboolean top)
{
  AndroidHost::SetDisplayAlignment(top == JNI_TRUE);
}

static void JNI_setPointerPosition(JNIEnv* env, jclass clazz, jfloat x, jfloat y)
{
  AndroidHost::SetPointerPosition(x, y);
}

static void JNI_setDisplayAspectRatio(JNIEnv* env, jclass clazz, jint index)
{
  AndroidHost::SetDisplayAspectRatio(index);
}

static void JNI_setBiosFolder(JNIEnv* env, jclass clazz, jstring path)
{
  AndroidHost::SetBiosFolder(JStringToStdString(env, path));
}

static jobjectArray JNI_listBiosImages(JNIEnv* env, jclass clazz, jstring folder)
{
  const std::vector<std::string> images = AndroidHost::ListBiosImages(JStringToStdString(env, folder));

  jclass string_class = env->FindClass("java/lang/String");
  jobjectArray result = env->NewObjectArray(static_cast<jsize>(images.size()), string_class, nullptr);
  for (jsize i = 0; i < static_cast<jsize>(images.size()); i++)
  {
    jstring value = env->NewStringUTF(images[static_cast<size_t>(i)].c_str());
    env->SetObjectArrayElement(result, i, value);
    env->DeleteLocalRef(value);
  }
  env->DeleteLocalRef(string_class);
  return result;
}

static void JNI_setBiosImage(JNIEnv* env, jclass clazz, jint region, jstring filename)
{
  AndroidHost::SetBiosImage(region, JStringToStdString(env, filename));
}

static void JNI_setMemoryCardPaths(JNIEnv* env, jclass clazz, jstring slot1, jstring slot2)
{
  AndroidHost::SetMemoryCardPaths(JStringToStdString(env, slot1), JStringToStdString(env, slot2));
}

static void JNI_setPadMode(JNIEnv* env, jclass clazz, jint mode)
{
  AndroidHost::SetPadMode(mode);
}

static void JNI_setCustomDriver(JNIEnv* env, jclass clazz, jboolean enabled, jstring driver_dir,
                                jstring driver_name, jstring hook_dir, jstring tmp_dir, jstring display_name,
                                jstring version)
{
  AndroidHost::SetCustomDriver(enabled == JNI_TRUE, JStringToStdString(env, driver_dir),
                               JStringToStdString(env, driver_name), JStringToStdString(env, hook_dir),
                               JStringToStdString(env, tmp_dir), JStringToStdString(env, display_name),
                               JStringToStdString(env, version));
}

static void JNI_setCoreSettings(JNIEnv* env, jclass clazz, jobjectArray records)
{
  std::vector<std::string> values;
  const jsize count = records ? env->GetArrayLength(records) : 0;
  values.reserve(static_cast<size_t>(count));
  for (jsize i = 0; i < count; i++)
  {
    jstring record = static_cast<jstring>(env->GetObjectArrayElement(records, i));
    values.push_back(JStringToStdString(env, record));
    if (record)
      env->DeleteLocalRef(record);
  }
  AndroidHost::SetCoreSettings(values);
}

static jboolean JNI_createMemoryCard(JNIEnv* env, jclass clazz, jstring path)
{
  return AndroidHost::CreateMemoryCardFile(JStringToStdString(env, path)) ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNI_importMemoryCard(JNIEnv* env, jclass clazz, jstring source, jstring destination)
{
  return AndroidHost::ImportMemoryCardFile(JStringToStdString(env, source),
                                           JStringToStdString(env, destination)) ?
           JNI_TRUE :
           JNI_FALSE;
}

static jboolean JNI_validateMemoryCard(JNIEnv* env, jclass clazz, jstring path)
{
  return AndroidHost::ValidateMemoryCardFile(JStringToStdString(env, path)) ? JNI_TRUE : JNI_FALSE;
}

static jobjectArray JNI_getArcadeInputTargets(JNIEnv* env, jclass clazz)
{
  const std::vector<std::string> records = AndroidHost::GetArcadeInputTargets();

  jclass string_class = env->FindClass("java/lang/String");
  jobjectArray result = env->NewObjectArray(static_cast<jsize>(records.size()), string_class, nullptr);
  for (jsize i = 0; i < static_cast<jsize>(records.size()); i++)
  {
    jstring record = env->NewStringUTF(records[static_cast<size_t>(i)].c_str());
    env->SetObjectArrayElement(result, i, record);
    env->DeleteLocalRef(record);
  }
  env->DeleteLocalRef(string_class);
  return result;
}

static jobjectArray JNI_getGameLibrary(JNIEnv* env, jclass clazz, jstring roms_directory)
{
  const std::vector<std::string> records =
    AndroidGameLibrary::Scan(JStringToStdString(env, roms_directory));

  jclass string_class = env->FindClass("java/lang/String");
  jobjectArray result = env->NewObjectArray(static_cast<jsize>(records.size()), string_class, nullptr);
  for (jsize i = 0; i < static_cast<jsize>(records.size()); i++)
  {
    jstring record = env->NewStringUTF(records[static_cast<size_t>(i)].c_str());
    env->SetObjectArrayElement(result, i, record);
    env->DeleteLocalRef(record);
  }
  env->DeleteLocalRef(string_class);
  return result;
}

static jobjectArray JNI_getPS1Library(JNIEnv* env, jclass clazz, jstring games_directory)
{
  const std::vector<std::string> records = AndroidGameLibrary::ScanPS1(JStringToStdString(env, games_directory));

  jclass string_class = env->FindClass("java/lang/String");
  jobjectArray result = env->NewObjectArray(static_cast<jsize>(records.size()), string_class, nullptr);
  for (jsize i = 0; i < static_cast<jsize>(records.size()); i++)
  {
    jstring record = env->NewStringUTF(records[static_cast<size_t>(i)].c_str());
    env->SetObjectArrayElement(result, i, record);
    env->DeleteLocalRef(record);
  }
  env->DeleteLocalRef(string_class);
  return result;
}

static jboolean JNI_isKnownRomFile(JNIEnv* env, jclass clazz, jstring file_name)
{
  return AndroidGameLibrary::IsKnownArchive(JStringToStdString(env, file_name)) ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNI_isKnownGame(JNIEnv* env, jclass clazz, jstring game_id)
{
  return AndroidGameLibrary::IsKnownGame(JStringToStdString(env, game_id)) ? JNI_TRUE : JNI_FALSE;
}

static jstring JNI_getGameId(JNIEnv* env, jclass clazz, jstring path)
{
  return StdStringToJString(env, AndroidGameLibrary::GetGameId(JStringToStdString(env, path)));
}

static jstring JNI_getLastError(JNIEnv* env, jclass clazz)
{
  return StdStringToJString(env, AndroidHost::GetLastError());
}

static const JNINativeMethod s_native_methods[] = {
  {const_cast<char*>("init"), const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_init)},
  {const_cast<char*>("initWithAssets"),
   const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;Landroid/content/res/AssetManager;)Z"),
   reinterpret_cast<void*>(JNI_initWithAssets)},
  {const_cast<char*>("bootArcade"), const_cast<char*>("(Ljava/lang/String;)Z"), reinterpret_cast<void*>(JNI_bootArcade)},
  {const_cast<char*>("stop"), const_cast<char*>("()V"), reinterpret_cast<void*>(JNI_stop)},
  {const_cast<char*>("shutdown"), const_cast<char*>("()V"), reinterpret_cast<void*>(JNI_shutdown)},
  {const_cast<char*>("getDisplaySize"), const_cast<char*>("()[I"), reinterpret_cast<void*>(JNI_getDisplaySize)},
  {const_cast<char*>("setSurface"), const_cast<char*>("(Landroid/view/Surface;II)I"),
   reinterpret_cast<void*>(JNI_setSurface)},
  {const_cast<char*>("clearSurface"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(JNI_clearSurface)},
  {const_cast<char*>("setRemotePlayCaptureEnabled"), const_cast<char*>("(ZII)V"),
   reinterpret_cast<void*>(JNI_setRemotePlayCaptureEnabled)},
  {const_cast<char*>("setRemotePlayCaptureSurface"), const_cast<char*>("(Landroid/view/Surface;II)Z"),
   reinterpret_cast<void*>(JNI_setRemotePlayCaptureSurface)},
  {const_cast<char*>("pollRemoteVideo"), const_cast<char*>("(Ljava/nio/ByteBuffer;[JI)I"),
   reinterpret_cast<void*>(JNI_pollRemoteVideo)},
  {const_cast<char*>("setRemotePlayAudioEnabled"), const_cast<char*>("(Z)Z"),
   reinterpret_cast<void*>(JNI_setRemotePlayAudioEnabled)},
  {const_cast<char*>("pollRemoteAudio"), const_cast<char*>("(Ljava/nio/ByteBuffer;[JII)I"),
   reinterpret_cast<void*>(JNI_pollRemoteAudio)},
  {const_cast<char*>("getRemotePlayAudioSampleRate"), const_cast<char*>("()I"),
   reinterpret_cast<void*>(JNI_getRemotePlayAudioSampleRate)},
  {const_cast<char*>("netplayStart"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(JNI_netplayStart)},
  {const_cast<char*>("netplayStop"), const_cast<char*>("()V"), reinterpret_cast<void*>(JNI_netplayStop)},
  {const_cast<char*>("netplayIsActive"), const_cast<char*>("()Z"), reinterpret_cast<void*>(JNI_netplayIsActive)},
  {const_cast<char*>("netplayLocalPlayer"), const_cast<char*>("()I"),
   reinterpret_cast<void*>(JNI_netplayLocalPlayer)},
  {const_cast<char*>("netplayPushPeerInput"), const_cast<char*>("(ILjava/nio/ByteBuffer;)V"),
   reinterpret_cast<void*>(JNI_netplayPushPeerInput)},
  {const_cast<char*>("netplayPollOutgoingInput"), const_cast<char*>("(Ljava/nio/ByteBuffer;)I"),
   reinterpret_cast<void*>(JNI_netplayPollOutgoingInput)},
  {const_cast<char*>("netplayPushPeerCRC"), const_cast<char*>("(II)V"),
   reinterpret_cast<void*>(JNI_netplayPushPeerCRC)},
  {const_cast<char*>("netplayPollOutgoingCRC"), const_cast<char*>("([I)Z"),
   reinterpret_cast<void*>(JNI_netplayPollOutgoingCRC)},
  {const_cast<char*>("netplayRequestStateSave"), const_cast<char*>("(Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_netplayRequestStateSave)},
  {const_cast<char*>("netplayIsStateSaveComplete"), const_cast<char*>("()Z"),
   reinterpret_cast<void*>(JNI_netplayIsStateSaveComplete)},
  {const_cast<char*>("netplayRequestStateLoad"), const_cast<char*>("(Ljava/lang/String;IZ)V"),
   reinterpret_cast<void*>(JNI_netplayRequestStateLoad)},
  {const_cast<char*>("netplayReleaseStateHold"), const_cast<char*>("()V"),
   reinterpret_cast<void*>(JNI_netplayReleaseStateHold)},
  {const_cast<char*>("netplaySetInputDelay"), const_cast<char*>("(I)V"),
   reinterpret_cast<void*>(JNI_netplaySetInputDelay)},
  {const_cast<char*>("getRunningGameId"), const_cast<char*>("()Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_getRunningGameId)},
  {const_cast<char*>("netplayDumpNVRAM"), const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_netplayDumpNVRAM)},
  {const_cast<char*>("netplayInstallNVRAM"),
   const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;Ljava/nio/ByteBuffer;)Z"),
   reinterpret_cast<void*>(JNI_netplayInstallNVRAM)},
  {const_cast<char*>("setTouchPlayer"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(JNI_setTouchPlayer)},
  {const_cast<char*>("setButton"), const_cast<char*>("(IZ)V"), reinterpret_cast<void*>(JNI_setButton)},
  {const_cast<char*>("setAxis"), const_cast<char*>("(IF)V"), reinterpret_cast<void*>(JNI_setAxis)},
  {const_cast<char*>("setGamepadButton"), const_cast<char*>("(IIZ)V"),
   reinterpret_cast<void*>(JNI_setGamepadButton)},
  {const_cast<char*>("setGamepadAxis"), const_cast<char*>("(IIF)V"),
   reinterpret_cast<void*>(JNI_setGamepadAxis)},
  {const_cast<char*>("releaseAllInputs"), const_cast<char*>("()V"), reinterpret_cast<void*>(JNI_releaseAllInputs)},
  {const_cast<char*>("setPaused"), const_cast<char*>("(Z)V"), reinterpret_cast<void*>(JNI_setPaused)},
  {const_cast<char*>("setVolume"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(JNI_setVolume)},
  {const_cast<char*>("setMuted"), const_cast<char*>("(Z)V"), reinterpret_cast<void*>(JNI_setMuted)},
  {const_cast<char*>("saveState"), const_cast<char*>("(I)Z"), reinterpret_cast<void*>(JNI_saveState)},
  {const_cast<char*>("loadState"), const_cast<char*>("(I)Z"), reinterpret_cast<void*>(JNI_loadState)},
  {const_cast<char*>("setRendererPreference"), const_cast<char*>("(I)V"),
   reinterpret_cast<void*>(JNI_setRendererPreference)},
  {const_cast<char*>("setResolutionScale"), const_cast<char*>("(I)V"),
   reinterpret_cast<void*>(JNI_setResolutionScale)},
  {const_cast<char*>("setDisplayAlignment"), const_cast<char*>("(Z)V"),
   reinterpret_cast<void*>(JNI_setDisplayAlignment)},
  {const_cast<char*>("setPointerPosition"), const_cast<char*>("(FF)V"),
   reinterpret_cast<void*>(JNI_setPointerPosition)},
  {const_cast<char*>("setDisplayAspectRatio"), const_cast<char*>("(I)V"),
   reinterpret_cast<void*>(JNI_setDisplayAspectRatio)},
  {const_cast<char*>("setBiosFolder"), const_cast<char*>("(Ljava/lang/String;)V"),
   reinterpret_cast<void*>(JNI_setBiosFolder)},
  {const_cast<char*>("listBiosImages"), const_cast<char*>("(Ljava/lang/String;)[Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_listBiosImages)},
  {const_cast<char*>("setBiosImage"), const_cast<char*>("(ILjava/lang/String;)V"),
   reinterpret_cast<void*>(JNI_setBiosImage)},
  {const_cast<char*>("setMemoryCardPaths"), const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;)V"),
   reinterpret_cast<void*>(JNI_setMemoryCardPaths)},
  {const_cast<char*>("setPadMode"), const_cast<char*>("(I)V"), reinterpret_cast<void*>(JNI_setPadMode)},
  {const_cast<char*>("setCustomDriver"),
   const_cast<char*>(
     "(ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"),
   reinterpret_cast<void*>(JNI_setCustomDriver)},
  {const_cast<char*>("setCoreSettings"), const_cast<char*>("([Ljava/lang/String;)V"),
   reinterpret_cast<void*>(JNI_setCoreSettings)},
  {const_cast<char*>("getArcadeInputTargets"), const_cast<char*>("()[Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_getArcadeInputTargets)},
  {const_cast<char*>("createMemoryCard"), const_cast<char*>("(Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_createMemoryCard)},
  {const_cast<char*>("importMemoryCard"), const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_importMemoryCard)},
  {const_cast<char*>("validateMemoryCard"), const_cast<char*>("(Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_validateMemoryCard)},
  {const_cast<char*>("getGameLibrary"), const_cast<char*>("(Ljava/lang/String;)[Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_getGameLibrary)},
  {const_cast<char*>("getPS1Library"), const_cast<char*>("(Ljava/lang/String;)[Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_getPS1Library)},
  {const_cast<char*>("isKnownRomFile"), const_cast<char*>("(Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_isKnownRomFile)},
  {const_cast<char*>("isKnownGame"), const_cast<char*>("(Ljava/lang/String;)Z"),
   reinterpret_cast<void*>(JNI_isKnownGame)},
  {const_cast<char*>("getGameId"), const_cast<char*>("(Ljava/lang/String;)Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_getGameId)},
  {const_cast<char*>("getLastError"), const_cast<char*>("()Ljava/lang/String;"),
   reinterpret_cast<void*>(JNI_getLastError)},
};

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved)
{
  JNIEnv* env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
    return JNI_ERR;

  jclass native_bridge = env->FindClass(NATIVE_BRIDGE_CLASS);
  if (!native_bridge)
    return JNI_ERR;

  const jint result =
    env->RegisterNatives(native_bridge, s_native_methods,
                         static_cast<jint>(sizeof(s_native_methods) / sizeof(s_native_methods[0])));
  if (result != JNI_OK)
  {
    env->DeleteLocalRef(native_bridge);
    return JNI_ERR;
  }

  s_java_vm = vm;
  s_native_bridge_class = static_cast<jclass>(env->NewGlobalRef(native_bridge));
  s_on_host_message = env->GetStaticMethodID(native_bridge, "onHostMessage", "(Ljava/lang/String;)V");
  s_on_osd_message =
    env->GetStaticMethodID(native_bridge, "onOSDMessage", "(ILjava/lang/String;Ljava/lang/String;F)V");
  s_on_performance_stats =
    env->GetStaticMethodID(native_bridge, "onPerformanceStats", "(Ljava/lang/String;)V");
  s_on_rumble = env->GetStaticMethodID(native_bridge, "onRumble", "(III)V");
  env->DeleteLocalRef(native_bridge);
  if (!s_on_host_message || !s_on_osd_message || !s_on_performance_stats || !s_on_rumble)
    return JNI_ERR;

  return JNI_VERSION_1_6;
}
