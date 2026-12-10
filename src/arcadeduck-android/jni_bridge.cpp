// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// JNI entry points for libarcadeduck.so. The Java/Kotlin side is expected to
// declare a class named org.arcadeduck.ArcadeDuckNative with static native
// methods matching the names below.

#include "android_host.h"
#include "android_game_library.h"
#include "android_input_source.h"
#include <android/native_window_jni.h>
#include <jni.h>

#include <string>

namespace {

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

// JNI_OnLoad is provided by SDL2's Android core, which is linked statically.
// It caches the JavaVM and registers SDL's Java methods; defining our own here
// would be a duplicate symbol.

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_init(JNIEnv* env, jclass clazz,
                                                                                jstring data_root,
                                                                                jstring resources_root)
{
  AndroidHost::SetFolders(JStringToStdString(env, data_root), JStringToStdString(env, resources_root));
  return AndroidHost::Initialize() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_arcadeduck_ArcadeDuckNative_initWithAssets(JNIEnv* env, jclass clazz, jstring data_root,
                                                    jstring resources_root, jobject asset_manager)
{
  AndroidHost::SetFolders(JStringToStdString(env, data_root), JStringToStdString(env, resources_root));
  AndroidHost::SetAssetManager(env, asset_manager);
  return AndroidHost::Initialize() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_bootArcade(JNIEnv* env, jclass clazz,
                                                                                      jstring rom_path)
{
  return AndroidHost::BootArcade(JStringToStdString(env, rom_path)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_stop(JNIEnv* env, jclass clazz)
{
  AndroidHost::Stop();
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_shutdown(JNIEnv* env, jclass clazz)
{
  AndroidHost::Shutdown();
}

extern "C" JNIEXPORT jint JNICALL Java_org_arcadeduck_ArcadeDuckNative_setSurface(JNIEnv* env, jclass clazz,
                                                                              jobject surface, jint width,
                                                                              jint height)
{
  ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
  return static_cast<jint>(AndroidHost::SetNativeWindow(window, static_cast<u32>(width), static_cast<u32>(height)));
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_clearSurface(JNIEnv* env, jclass clazz,
                                                                                  jint generation)
{
  AndroidHost::ClearNativeWindow(static_cast<u32>(generation));
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setButton(JNIEnv* env, jclass clazz,
                                                                               jint button, jboolean pressed)
{
  AndroidInput::PushButtonEvent(static_cast<u32>(button), pressed == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setAxis(JNIEnv* env, jclass clazz, jint axis,
                                                                             jfloat value)
{
  AndroidInput::PushAxisEvent(static_cast<u32>(axis), value);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_releaseAllInputs(JNIEnv* env, jclass clazz)
{
  AndroidInput::ReleaseAllEvents();
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setPaused(JNIEnv* env, jclass clazz,
                                                                               jboolean paused)
{
  AndroidHost::SetPaused(paused == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setVolume(JNIEnv* env, jclass clazz,
                                                                               jint volume)
{
  AndroidHost::SetVolume(volume);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setMuted(JNIEnv* env, jclass clazz,
                                                                              jboolean muted)
{
  AndroidHost::SetMuted(muted == JNI_TRUE);
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_saveState(JNIEnv* env, jclass clazz,
                                                                                   jint slot)
{
  return AndroidHost::SaveState(slot) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_loadState(JNIEnv* env, jclass clazz,
                                                                                   jint slot)
{
  return AndroidHost::LoadState(slot) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setRendererPreference(
  JNIEnv* env, jclass clazz, jint renderer)
{
  AndroidHost::SetRendererPreference(renderer);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setResolutionScale(JNIEnv* env, jclass clazz,
                                                                                        jint scale)
{
  AndroidHost::SetResolutionScale(scale);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setDisplayAlignment(JNIEnv* env,
                                                                                          jclass clazz,
                                                                                          jboolean top)
{
  AndroidHost::SetDisplayAlignment(top == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setPointerPosition(JNIEnv* env,
                                                                                          jclass clazz,
                                                                                          jfloat x, jfloat y)
{
  AndroidHost::SetPointerPosition(x, y);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setDisplayAspectRatio(JNIEnv* env,
                                                                                            jclass clazz,
                                                                                            jint index)
{
  AndroidHost::SetDisplayAspectRatio(index);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setBiosFolder(JNIEnv* env, jclass clazz,
                                                                                    jstring path)
{
  AndroidHost::SetBiosFolder(JStringToStdString(env, path));
}

extern "C" JNIEXPORT jobjectArray JNICALL Java_org_arcadeduck_ArcadeDuckNative_listBiosImages(JNIEnv* env,
                                                                                              jclass clazz,
                                                                                              jstring folder)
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

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setBiosImage(JNIEnv* env, jclass clazz,
                                                                                   jint region,
                                                                                   jstring filename)
{
  AndroidHost::SetBiosImage(region, JStringToStdString(env, filename));
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setMemoryCardPaths(JNIEnv* env, jclass clazz,
                                                                                          jstring slot1,
                                                                                          jstring slot2)
{
  AndroidHost::SetMemoryCardPaths(JStringToStdString(env, slot1), JStringToStdString(env, slot2));
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setPadMode(JNIEnv* env, jclass clazz,
                                                                                  jint mode)
{
  AndroidHost::SetPadMode(mode);
}

extern "C" JNIEXPORT void JNICALL Java_org_arcadeduck_ArcadeDuckNative_setCoreSettings(JNIEnv* env, jclass clazz,
                                                                                        jobjectArray records)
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

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_createMemoryCard(JNIEnv* env, jclass clazz,
                                                                                            jstring path)
{
  return AndroidHost::CreateMemoryCardFile(JStringToStdString(env, path)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_importMemoryCard(JNIEnv* env, jclass clazz,
                                                                                            jstring source,
                                                                                            jstring destination)
{
  return AndroidHost::ImportMemoryCardFile(JStringToStdString(env, source),
                                           JStringToStdString(env, destination)) ?
           JNI_TRUE :
           JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_validateMemoryCard(JNIEnv* env, jclass clazz,
                                                                                              jstring path)
{
  return AndroidHost::ValidateMemoryCardFile(JStringToStdString(env, path)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobjectArray JNICALL Java_org_arcadeduck_ArcadeDuckNative_getArcadeInputTargets(
  JNIEnv* env, jclass clazz)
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

extern "C" JNIEXPORT jobjectArray JNICALL Java_org_arcadeduck_ArcadeDuckNative_getGameLibrary(
  JNIEnv* env, jclass clazz, jstring roms_directory)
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

extern "C" JNIEXPORT jobjectArray JNICALL Java_org_arcadeduck_ArcadeDuckNative_getPS1Library(
  JNIEnv* env, jclass clazz, jstring games_directory)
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

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_isKnownRomFile(JNIEnv* env,
                                                                                        jclass clazz,
                                                                                        jstring file_name)
{
  return AndroidGameLibrary::IsKnownArchive(JStringToStdString(env, file_name)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_arcadeduck_ArcadeDuckNative_isKnownGame(JNIEnv* env, jclass clazz,
                                                                                      jstring game_id)
{
  return AndroidGameLibrary::IsKnownGame(JStringToStdString(env, game_id)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL Java_org_arcadeduck_ArcadeDuckNative_getGameId(JNIEnv* env, jclass clazz,
                                                                                  jstring path)
{
  return StdStringToJString(env, AndroidGameLibrary::GetGameId(JStringToStdString(env, path)));
}

extern "C" JNIEXPORT jstring JNICALL Java_org_arcadeduck_ArcadeDuckNative_getLastError(JNIEnv* env, jclass clazz)
{
  return StdStringToJString(env, AndroidHost::GetLastError());
}
