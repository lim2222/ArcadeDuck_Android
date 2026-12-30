// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0
//
// Android host implementation for the ArcadeDuck core. This is intentionally a
// thin frontend: the Java/Kotlin activity owns the Surface and lifecycle, while
// this file implements the Host callbacks the core expects and runs the
// emulation on a dedicated CPU thread.

#include "android_host.h"
#include "asset_extractor.h"

#include "core/achievements.h"
#include "core/arcade/arcade_control_registry.h"
#include "core/arcade/arcade_input.h"
#include "core/arcade/arcade_save_state.h"
#include "core/bios.h"
#include "core/cpu_code_cache.h"
#include "core/fullscreen_ui.h"
#include "core/game_list.h"
#include "core/gpu.h"
#include "core/host.h"
#include "core/netplay_spike.h"
#include "custom_driver_android.h"
#include "core/memory_card.h"
#include "core/ps1_pad.h"
#include "core/settings.h"
#include "core/system.h"
#include "core/timing_event.h"

#include "common/crash_handler.h"
#include "common/error.h"
#include "common/file_system.h"
#include "common/log.h"
#include "common/memory_settings_interface.h"
#include "common/path.h"
#include "common/string_util.h"

#include "util/audio_stream.h"
#include "util/gpu_device.h"
#include "util/imgui_fullscreen.h"
#include "util/imgui_manager.h"
#include "util/input_manager.h"
#include "util/platform_misc.h"
#include "util/window_info.h"

#include <android/log.h>

#include <sys/mman.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <future>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>
#include <map>

Log_SetChannel(AndroidHost);

namespace AndroidHost {

static std::string s_data_root;
static std::string s_resources_root;
static std::string s_last_error;

static JNIEnv* s_init_env = nullptr;
static jobject s_init_asset_manager = nullptr;

static std::unique_ptr<MemorySettingsInterface> s_base_settings_interface;

static std::thread s_cpu_thread;
static std::thread::id s_cpu_thread_id;
static std::mutex s_task_mutex;
static std::condition_variable s_task_cv;
static std::deque<std::function<void()>> s_tasks;
static std::atomic<bool> s_thread_started{false};
static std::atomic<bool> s_thread_exit{false};
static std::atomic<bool> s_stop_emulation{false};
static std::atomic<bool> s_init_complete{false};
static std::atomic<bool> s_init_ok{false};
static std::mutex s_init_mutex;
static std::condition_variable s_init_cv;
static bool s_in_task_pump = false;

static std::mutex s_window_mutex;
static ANativeWindow* s_native_window = nullptr;
static u32 s_surface_width = 0;
static u32 s_surface_height = 0;
static u32 s_window_generation = 0;

static void SetError(std::string message);
static void CPUThreadMain();
static void RunTask(std::function<void()> function, bool block);
static void DrainTasks();
static void InstallDefaultSettings();

// Android may be configured with W^X/SELinux policy that denies anonymous
// read-write-execute mappings, which the recompiler needs for its code buffer.
static bool ProbeJitMemory()
{
  const long page_size = sysconf(_SC_PAGESIZE);
  const size_t probe_size = (page_size > 0) ? static_cast<size_t>(page_size) : 4096;
  void* ptr = mmap(nullptr, probe_size, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (ptr == MAP_FAILED)
    return false;

  munmap(ptr, probe_size);
  return true;
}

void SetFolders(std::string data_root, std::string resources_root)
{
  s_data_root = std::move(data_root);
  s_resources_root = std::move(resources_root);
}

void SetAssetManager(JNIEnv* env, jobject asset_manager)
{
  // Borrowed references: Initialize() consumes them synchronously from the same
  // JNI call that supplied them.
  s_init_env = env;
  s_init_asset_manager = asset_manager;
}

// Returns true if the CPU thread is far enough along to process a queued task.
// Before initialization completes there is no GPU device yet, so surface
// changes only need to be stored: the device picks them up when it is created.
static bool CanRunDisplayTask()
{
  return s_thread_started.load() && !s_thread_exit.load() && s_init_complete.load();
}

u32 SetNativeWindow(ANativeWindow* window, u32 width, u32 height)
{
  if (!window)
    return 0;

  // The Java side normally reports the SurfaceView size, but fall back to the
  // window's own dimensions if it does not.
  if (width == 0 || height == 0)
  {
    width = static_cast<u32>(ANativeWindow_getWidth(window));
    height = static_cast<u32>(ANativeWindow_getHeight(window));
  }

  ANativeWindow* old_window;
  bool changed;
  u32 generation;
  {
    std::lock_guard lock(s_window_mutex);
    old_window = s_native_window;
    changed = (old_window != window || s_surface_width != width || s_surface_height != height);
    s_native_window = window;
    s_surface_width = width;
    s_surface_height = height;
    generation = ++s_window_generation;
  }

  // Ask the emulation thread to detach/reattach its EGL surface before the old
  // window reference is dropped, so EGL is never bound to a released window.
  if (changed && CanRunDisplayTask())
    RunTask([]() { Host::UpdateDisplayWindow(); }, true);

  // Every ANativeWindow_fromSurface() call returns a new reference, even when it
  // yields the same pointer, so always release the reference we are replacing.
  if (old_window)
    ANativeWindow_release(old_window);

  return generation;
}

void ClearNativeWindow(u32 generation)
{
  ANativeWindow* old_window = nullptr;
  bool had_window = false;
  {
    std::lock_guard lock(s_window_mutex);
    // A surface that was already replaced (e.g. by a new activity) must not tear
    // down the newer window.
    if (s_native_window && s_window_generation == generation)
    {
      old_window = s_native_window;
      had_window = true;
      s_native_window = nullptr;
      s_surface_width = 0;
      s_surface_height = 0;
      s_window_generation++;
    }
  }

  if (!had_window)
    return;

  // Destroy the EGL surface before the window can go away. This blocks until the
  // emulation thread has processed the request, as required by surfaceDestroyed().
  if (CanRunDisplayTask())
    RunTask([]() { Host::UpdateDisplayWindow(); }, true);

  ANativeWindow_release(old_window);
}

ANativeWindow* GetNativeWindow()
{
  std::lock_guard lock(s_window_mutex);
  return s_native_window;
}

std::array<u32, 2> GetDisplaySize()
{
  std::array<u32, 2> size = {};
  if (g_gpu_device)
  {
    size[0] = g_gpu_device->GetWindowWidth();
    size[1] = g_gpu_device->GetWindowHeight();
  }
  return size;
}

const std::string& GetLastError()
{
  return s_last_error;
}

bool IsInitialized()
{
  return s_thread_started.load();
}

static void SetError(std::string message)
{
  s_last_error = std::move(message);
}

static void RunTask(std::function<void()> function, bool block)
{
  // Before the CPU thread exists (or when called from it), run inline.
  if (!s_thread_started.load() || std::this_thread::get_id() == s_cpu_thread_id)
  {
    function();
    return;
  }

  if (block)
  {
    auto task = std::make_shared<std::packaged_task<void()>>(std::move(function));
    std::future<void> future = task->get_future();
    {
      std::lock_guard lock(s_task_mutex);
      s_tasks.emplace_back([task]() { (*task)(); });
    }
    s_task_cv.notify_one();
    future.wait();
  }
  else
  {
    {
      std::lock_guard lock(s_task_mutex);
      s_tasks.emplace_back(std::move(function));
    }
    s_task_cv.notify_one();
  }
}

// Executes commands queued by the frontend. Called once per emulated frame from
// PumpMessagesOnCPUThread(), so surface changes and hotkeys are applied without
// having to pause emulation first.
static void DrainTasks()
{
  if (s_in_task_pump)
    return;

  s_in_task_pump = true;
  for (;;)
  {
    std::function<void()> task;
    {
      std::lock_guard lock(s_task_mutex);
      if (s_tasks.empty())
        break;
      task = std::move(s_tasks.front());
      s_tasks.pop_front();
    }

    task();
  }
  s_in_task_pump = false;
}

static void InstallDefaultSettings()
{
  SettingsInterface& si = *s_base_settings_interface.get();

  System::SetDefaultSettings(si);

  // The Android host probes for anonymous RWX mappings before starting the CPU
  // thread. If they are denied (common under W^X policies), fall back to the
  // cached interpreter, which does not need executable memory.
  const bool jit_available = ProbeJitMemory();
  if (!jit_available)
    WARNING_LOG("Anonymous RWX mappings are not permitted; using the cached interpreter.");

  // Present through OpenGL ES. The core falls back to the software renderer if
  // the device cannot create a GLES hardware renderer.
  si.SetStringValue("GPU", "Renderer", Settings::GetRendererName(GPURenderer::HardwareOpenGL));
  si.SetBoolValue("GPU", "DisableShaderCache", true);
  // The console sink is routed to __android_log_print(), so logcat shows the same log as the file.
  si.SetBoolValue("Logging", "LogToConsole", true);
  si.SetBoolValue("Logging", "LogToFile", true);
  si.SetStringValue("Logging", "LogLevel", Settings::GetLogLevelName(LOGLEVEL_INFO));
  si.SetBoolValue("Main", "ApplyGameSettings", false);
  si.SetBoolValue("BIOS", "PatchFastBoot", true);

  // The Android input source receives touch and gamepad events from the Java
  // frontend. The other sources stay off until the shell provides them.
  for (u32 i = 0; i < static_cast<u32>(InputSourceType::Count); i++)
  {
    const InputSourceType type = static_cast<InputSourceType>(i);
    si.SetBoolValue("InputSources", InputManager::InputSourceToString(type),
                    type == InputSourceType::Android);
  }

  // Default controls for the virtual Android pad. The touch overlay and a
  // physical gamepad both feed the same button indices, so these bindings cover
  // either one. Arcade games with a control profile pick the ones they use.
  static constexpr const char* default_arcade_bindings[][2] = {
    {"Up", "Android-0/Button0"},       {"Down", "Android-0/Button1"},
    {"Left", "Android-0/Button2"},     {"Right", "Android-0/Button3"},
    {"Button1", "Android-0/Button4"},  {"Button2", "Android-0/Button5"},
    {"Button3", "Android-0/Button6"},  {"Button4", "Android-0/Button7"},
    {"Button5", "Android-0/Button8"},  {"Button6", "Android-0/Button9"},
    {"Start", "Android-0/Button10"},   {"Coin", "Android-0/Button11"},
    {"TrackballX", "Android-0/+Axis0"}, {"TrackballY", "Android-0/+Axis1"},
    // The right stick also drives the trackball, for twin-stick reels and spinners.
    {"TrackballX", "Android-0/+Axis2"},  {"TrackballY", "Android-0/+Axis3"},
    {"Button7", "Android-0/Button18"},  {"Button8", "Android-0/Button19"},
    // beatmania IIDX panel keys.
    {"Effect", "Android-0/Button19"},  {"VEFX", "Android-0/Button21"},
    {"Steering", "Android-0/+Axis0"},  {"Accelerator", "Android-0/+Axis4"},
    {"Brake", "Android-0/+Axis5"},     {"GunX", "Android-0/+Axis0"},
    {"GunY", "Android-0/+Axis1"},      {"Trigger", "Android-0/Button4"},
    {"Reload", "Android-0/Button5"},   {"Sensor", "Android-0/Button5"},
    {"SelectUp", "Android-0/Button0"}, {"SelectDown", "Android-0/Button1"},
    {"Enter", "Android-0/Button4"},
    // Operator switches, available on every controller layout.
    {"Test", "Android-0/Button16"},    {"Service", "Android-0/Button17"},
    // Twin-stick games (e.g. Gacha Gachamp): the right stick drives the Select directions.
    {"SelectUp", "Android-0/-Axis3"},   {"SelectDown", "Android-0/+Axis3"},
    {"SelectLeft", "Android-0/-Axis2"}, {"SelectRight", "Android-0/+Axis2"},
    // The test menu exit chord needs both at once; one axis cannot be both halves.
    {"SelectLeft", "Android-0/Button18"}, {"SelectRight", "Android-0/Button19"},
    {"SelectLeft", "Android-0/Button14"}, {"SelectRight", "Android-0/Button15"},
    // Driving games: the stick steers on X, accelerates on Y (up) and brakes on Y (down).
    {"Accelerator", "Android-0/-Axis1"}, {"Brake", "Android-0/+Axis1"},
    // Horn / cannon fire on button 3.
    {"Horn", "Android-0/Button6"},
  };
  const auto replace_source = [](const std::string& binding, const char* source) {
    return binding.starts_with("Android-0/") ? (std::string(source) + binding.substr(10)) : binding;
  };

  for (u32 port = 0; port < 2; port++)
  {
    // Port 1: touch P1 (Android-0) and gamepad 1. Port 2: touch P2 (Android-3) and gamepad 2.
    const std::array<const char*, 2> source_prefixes =
      (port == 0) ? std::array<const char*, 2>{"Android-0/", "Android-1/"} :
                    std::array<const char*, 2>{"Android-3/", "Android-2/"};

    std::map<std::string, std::vector<std::string>> grouped_arcade_bindings;
    for (const auto& [key, binding] : default_arcade_bindings)
    {
      const std::string binding_string(binding);
      for (const char* prefix : source_prefixes)
      {
        grouped_arcade_bindings[key].emplace_back(replace_source(binding_string, prefix));

        // The standalone DS Start/Select touch controls also act as arcade Start/Coin.
        if (std::strcmp(key, "Start") == 0)
          grouped_arcade_bindings[key].emplace_back(std::string(prefix) + "Button26");
        else if (std::strcmp(key, "Coin") == 0)
          grouped_arcade_bindings[key].emplace_back(std::string(prefix) + "Button27");
      }
    }

    const std::string section = fmt::format("ArcadeControllerPort{}", port + 1);
    for (const auto& [key, bindings] : grouped_arcade_bindings)
      si.SetStringList(section.c_str(), key.c_str(), bindings);
  }

  // PlayStation DualShock controller for PS1 discs. The DS touch preset provides these
  // buttons, and both virtual-pad indices for L2/R2 are bound so older layouts keep working.
  static constexpr const char* default_pad_bindings[][2] = {
    {"Up", "Android-0/Button0"},       {"Down", "Android-0/Button1"},
    {"Left", "Android-0/Button2"},     {"Right", "Android-0/Button3"},
    {"Cross", "Android-0/Button4"},    {"Cross", "Android-0/Button22"},
    {"Circle", "Android-0/Button5"},   {"Circle", "Android-0/Button23"},
    {"Square", "Android-0/Button6"},   {"Square", "Android-0/Button24"},
    {"Triangle", "Android-0/Button7"}, {"Triangle", "Android-0/Button25"},
    {"L1", "Android-0/Button8"},       {"R1", "Android-0/Button9"},
    {"Start", "Android-0/Button10"},   {"Start", "Android-0/Button26"},
    {"Select", "Android-0/Button11"},  {"Select", "Android-0/Button27"},
    {"L2", "Android-0/Button18"},      {"L2", "Android-0/Button12"},
    {"R2", "Android-0/Button19"},      {"R2", "Android-0/Button13"},
    {"L3", "Android-0/Button14"},      {"R3", "Android-0/Button15"},
    {"LeftX", "Android-0/FullAxis0"},  {"LeftY", "Android-0/FullAxis1"},
    {"RightX", "Android-0/FullAxis2"}, {"RightY", "Android-0/FullAxis3"},
  };
  std::map<std::string, std::vector<std::string>> grouped_pad_bindings;
  for (const auto& [key, binding] : default_pad_bindings)
    grouped_pad_bindings[key].emplace_back(binding);
  for (const auto& [key, bindings] : grouped_pad_bindings)
  {
    si.SetStringList("Pad1", key.c_str(), bindings);

    // The same touch overlay can report as player 2 (Android-3).
    std::vector<std::string> touch2_bindings;
    touch2_bindings.reserve(bindings.size());
    for (const std::string& binding : bindings)
    {
      if (binding.starts_with("Android-0/"))
        touch2_bindings.push_back("Android-3/" + binding.substr(10));
      else
        touch2_bindings.push_back(binding);
    }
    si.SetStringList("Pad2", key.c_str(), touch2_bindings);

    // The physical gamepad shares the virtual indices but is a separate source,
    // so its mappings can be changed without touching the touch overlay.
    std::vector<std::string> gamepad_bindings;
    gamepad_bindings.reserve(bindings.size());
    for (const std::string& binding : bindings)
    {
      if (binding.starts_with("Android-0/"))
        gamepad_bindings.push_back("Android-1/" + binding.substr(10));
      else
        gamepad_bindings.push_back(binding);
    }
    si.SetStringList("Pad1Gamepad", key.c_str(), gamepad_bindings);

    // Second physical controller on SIO0 port 2.
    std::vector<std::string> gamepad2_bindings;
    gamepad2_bindings.reserve(bindings.size());
    for (const std::string& binding : bindings)
    {
      if (binding.starts_with("Android-0/"))
        gamepad2_bindings.push_back("Android-2/" + binding.substr(10));
      else
        gamepad2_bindings.push_back(binding);
    }
    si.SetStringList("Pad2Gamepad", key.c_str(), gamepad2_bindings);
  }

  // Operator switches live in their own section; every controller shows their pills.
  // The touch overlay can report as player 1 or player 2.
  si.SetStringList("ArcadeOperator", "Test", {"Android-0/Button16", "Android-3/Button16"});
  si.SetStringList("ArcadeOperator", "Service", {"Android-0/Button17", "Android-3/Button17"});

  const auto append_binding = [&si](const char* section, const char* key, const char* binding) {
    std::vector<std::string> values = si.GetStringList(section, key);
    if (std::find(values.begin(), values.end(), binding) == values.end())
      values.emplace_back(binding);
    si.SetStringList(section, key, values);
  };

  // Player 2 start/coin, used to leave some test menus.
  append_binding("ArcadeControllerPort1", "Button7", "Android-0/Button18");
  append_binding("ArcadeControllerPort1", "Button8", "Android-0/Button19");
  // The dedicated P2 touch controls belong to port 2 whether the overlay is
  // currently reporting as P1 (Android-0) or P2 (Android-3).
  append_binding("ArcadeControllerPort2", "Start", "Android-0/Button20");
  append_binding("ArcadeControllerPort2", "Start", "Android-3/Button20");
  append_binding("ArcadeControllerPort2", "Start", "Android-2/Button20");
  append_binding("ArcadeControllerPort2", "Coin", "Android-0/Button21");
  append_binding("ArcadeControllerPort2", "Coin", "Android-3/Button21");
  append_binding("ArcadeControllerPort2", "Coin", "Android-2/Button21");

  // Light gun games: draw the built-in crosshair for the first port.
  si.SetBoolValue("ArcadeControllerPort1", "CrosshairEnabled", true);

  EmuFolders::LoadConfig(si);
  EmuFolders::EnsureFoldersExist();

  // Apply this after loading the config so a stale config cannot force a
  // recompiler on a device that forbids executable memory.
  const CPUExecutionMode execution_mode =
    jit_available ? CPUExecutionMode::Recompiler : CPUExecutionMode::CachedInterpreter;
  si.SetStringValue("CPU", "ExecutionMode", Settings::GetCPUExecutionModeName(execution_mode));

  // Keep ImGui from trying to load a font before the UI exists.
  ImGuiManager::SetFontPathAndRange(std::string(), {0x0020, 0x00FF, 0, 0});
}

bool Initialize()
{
  // Consume the borrowed JNI references immediately so they cannot outlive the
  // JNI call that supplied them, regardless of which path returns below.
  JNIEnv* const init_env = s_init_env;
  jobject const init_asset_manager = s_init_asset_manager;
  s_init_env = nullptr;
  s_init_asset_manager = nullptr;

  if (s_thread_started.load())
    return true;

  if (s_data_root.empty())
  {
    SetError("AndroidHost::SetFolders() must be called before Initialize()");
    return false;
  }

  EmuFolders::AppRoot = s_data_root;
  EmuFolders::DataRoot = s_data_root;
  EmuFolders::Resources = s_resources_root.empty() ? Path::Combine(s_data_root, "resources") : s_resources_root;

  // Log to a file in the app data directory. Logcat is not guaranteed to
  // receive stdout/stderr from a native library.
  Log::SetFileOutputParams(true, Path::Combine(EmuFolders::DataRoot, "arcadeduck.log").c_str());
  Log::SetLogLevel(LOGLEVEL_INFO);

  if (init_asset_manager)
  {
    std::string asset_error;
    if (!AndroidAssets::ExtractAll(init_env, init_asset_manager, EmuFolders::Resources, &asset_error))
    {
      SetError("Failed to extract APK assets: " + asset_error);
      return false;
    }
  }

  s_base_settings_interface = std::make_unique<MemorySettingsInterface>();
  Host::Internal::SetBaseSettingsLayer(s_base_settings_interface.get());
  InstallDefaultSettings();

  // The Android frontend has its own OSD; forward core OSD messages to it.
  ImGuiManager::SetOSDMessageCallback(
    [](ImGuiManager::OSDMessageAction action, std::string_view key, std::string_view message, float duration) {
      ReportOSDMessage(static_cast<int>(action), std::string(key), std::string(message), duration);
    });
  // The Java OSD owns the display; do not draw the ImGui OSD on top of it.
  ImGuiManager::SetShowOSDMessages(false);
  ImGuiManager::SetPerformanceOverlayCallback([](const std::vector<std::string>& lines) {
    std::string text;
    for (const std::string& line : lines)
    {
      if (!text.empty())
        text.push_back('\n');
      text += line;
    }
    ReportPerformanceStats(text);
  });
  PS1Pad::SetRumbleCallback([](u32 port, u8 large, u8 small) { ReportRumble(port, large, small); });
  AudioStream::SetBackendFallbackCallback([](AudioBackend requested, AudioBackend used) {
    ReportHostMessage(fmt::format("Audio backend {} unavailable, using {}.", AudioStream::GetBackendName(requested),
                                  AudioStream::GetBackendName(used)));
  });

  CrashHandler::SetWriteDirectory(EmuFolders::DataRoot);

  s_thread_exit.store(false);
  s_stop_emulation.store(false);
  s_init_complete.store(false);
  s_init_ok.store(false);

  s_cpu_thread = std::thread(CPUThreadMain);
  s_cpu_thread_id = s_cpu_thread.get_id();
  s_thread_started.store(true);

  std::unique_lock lock(s_init_mutex);
  s_init_cv.wait(lock, []() { return s_init_complete.load(); });

  if (!s_init_ok.load())
  {
    // Let the thread finish and join before reporting failure.
    s_thread_exit.store(true);
    s_task_cv.notify_all();
    if (s_cpu_thread.joinable())
      s_cpu_thread.join();
    s_thread_started.store(false);
    if (s_last_error.empty())
      SetError("CPU thread initialization failed");
    return false;
  }

  return true;
}

static void CPUThreadMain()
{
  Error startup_error;
  const bool ok = System::Internal::PerformEarlyHardwareChecks(&startup_error) &&
                  System::Internal::ProcessStartup(&startup_error) &&
                  System::Internal::CPUThreadInitialize(&startup_error);
  if (!ok)
    SetError(startup_error.GetDescription());

  {
    std::lock_guard lock(s_init_mutex);
    s_init_ok.store(ok);
    s_init_complete.store(true);
  }
  s_init_cv.notify_all();

  if (ok)
  {
    for (;;)
    {
      std::function<void()> task;
      {
        std::unique_lock lock(s_task_mutex);
        s_task_cv.wait(lock, []() { return s_thread_exit.load() || !s_tasks.empty(); });
        if (s_tasks.empty())
          break;
        task = std::move(s_tasks.front());
        s_tasks.pop_front();
      }

      task();

      // A boot task leaves the system in the Running state. Run it until it
      // stops, pauses, or the frontend asks us to stop. Pausing returns to the
      // task loop so the UI can still deliver commands.
      while (System::IsRunning() && !s_stop_emulation.load())
        System::Execute();
    }
  }

  if (System::IsValid())
    System::ShutdownSystem(false);

  System::Internal::CPUThreadShutdown();
}

static bool IsDiscImagePath(const std::string& path)
{
  const std::string_view extension = Path::GetExtension(path);
  return StringUtil::EqualNoCase(extension, "cue") || StringUtil::EqualNoCase(extension, "chd") ||
         StringUtil::EqualNoCase(extension, "iso") || StringUtil::EqualNoCase(extension, "pbp") ||
         StringUtil::EqualNoCase(extension, "m3u");
}

bool BootArcade(const std::string& rom_path)
{
  if (!s_thread_started.load())
  {
    SetError("Initialize() must be called before BootArcade()");
    return false;
  }

  if (rom_path.empty())
  {
    SetError("No ROM path was supplied");
    return false;
  }

  s_stop_emulation.store(false);

  bool booted = false;
  Error boot_error;
  RunTask(
    [&booted, &boot_error, rom_path]() {
      // The determinism experiment pins settings before the machine is created.
      NetplaySpike::ApplyFixedSettings();

      SystemBootParameters params;
      params.filename = rom_path;
      // Disc images boot as regular PlayStation games; archives use the arcade database.
      if (!IsDiscImagePath(rom_path))
        params.boot_intent = SystemBootIntent::PublicArcade;
      booted = System::BootSystem(std::move(params), &boot_error);
      if (booted)
        NetplaySpike::LogCompatibilitySignature();
    },
    true);

  if (!booted)
  {
    SetError(boot_error.GetDescription());
    return false;
  }

  s_last_error.clear();
  return true;
}

void Stop()
{
  if (!s_thread_started.load())
    return;

  s_stop_emulation.store(true);
  System::InterruptExecution();

  RunTask(
    []() {
      if (System::IsValid())
        System::ShutdownSystem(false);
    },
    true);
}

void SetPaused(bool paused)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  RunTask(
    [paused]() {
      if (System::IsValid())
        System::PauseSystem(paused);
    },
    true);
}

void SetVolume(s32 volume)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  volume = std::clamp<s32>(volume, 0, 200);
  RunTask(
    [volume]() {
      g_settings.audio_output_muted = false;
      g_settings.audio_output_volume = static_cast<u32>(volume);
      g_settings.audio_fast_forward_volume = static_cast<u32>(volume);
      if (System::IsValid())
        System::UpdateVolume();
    },
    true);
}

void SetMuted(bool muted)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  RunTask(
    [muted]() {
      g_settings.audio_output_muted = muted;
      if (System::IsValid())
        System::UpdateVolume();
    },
    true);
}

bool SaveState(s32 slot)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return false;

  bool result = false;
  Error error;
  RunTask(
    [slot, &result, &error]() {
      if (!System::IsValid())
      {
        error.SetStringView("No game is running.");
        return;
      }

      const std::string path = System::GetGameSaveStateFileName(System::GetGameSerial(), slot);
      result = System::SaveStateWhenReady(path.c_str(), &error, true);
    },
    true);

  if (!result)
    SetError(error.GetDescription());
  return result;
}

bool LoadState(s32 slot)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return false;

  bool result = false;
  Error error;
  RunTask(
    [slot, &result, &error]() {
      if (!System::IsValid())
      {
        error.SetStringView("No game is running.");
        return;
      }

      const std::string path = System::GetGameSaveStateFileName(System::GetGameSerial(), slot);
      if (!FileSystem::FileExists(path.c_str()))
      {
        error.SetStringView("No save state in this slot.");
        return;
      }

      result = System::LoadState(path.c_str(), &error, true);
    },
    true);

  if (!result)
    SetError(error.GetDescription());
  return result;
}

void SetRendererPreference(s32 renderer)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  const GPURenderer gpu_renderer = (renderer == 1 || renderer == 3) ? GPURenderer::HardwareVulkan :
                                   (renderer == 2) ? GPURenderer::Software :
                                                     GPURenderer::HardwareOpenGL;
  RunTask(
    [gpu_renderer]() {
      s_base_settings_interface->SetStringValue("GPU", "Renderer", Settings::GetRendererName(gpu_renderer));
    },
    true);
}

void SetResolutionScale(s32 scale)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  scale = std::clamp<s32>(scale, 1, 16);
  RunTask([scale]() { s_base_settings_interface->SetIntValue("GPU", "ResolutionScale", scale); }, true);
}

void SetMemoryCardPaths(const std::string& slot1, const std::string& slot2)
{
  if (!s_thread_started.load() || s_thread_exit.load() || !s_base_settings_interface)
    return;

  RunTask(
    [slot1, slot2]() {
      s_base_settings_interface->SetStringValue("MemoryCard", "Slot1", slot1.c_str());
      s_base_settings_interface->SetStringValue("MemoryCard", "Slot2", slot2.c_str());
    },
    true);
}

void SetPadMode(s32 mode)
{
  if (!s_thread_started.load() || s_thread_exit.load() || !s_base_settings_interface)
    return;

  static constexpr const char* MODE_NAMES[] = {"auto", "digital", "analog"};
  const std::string mode_name = MODE_NAMES[(mode >= 0 && mode <= 2) ? static_cast<size_t>(mode) : 0];
  RunTask(
    [mode_name]() {
      s_base_settings_interface->SetStringValue("Pad1", "Mode", mode_name.c_str());
      PS1Pad::ReloadModeFromSettings();
    },
    true);
}

void SetCustomDriver(bool enabled, const std::string& driver_dir, const std::string& driver_name,
                     const std::string& hook_dir, const std::string& tmp_dir, const std::string& display_name,
                     const std::string& version)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  RunTask(
    [enabled, driver_dir, driver_name, hook_dir, tmp_dir, display_name, version]() {
      CustomDriver::Configure(enabled, driver_dir, driver_name, hook_dir, tmp_dir, display_name, version);
    },
    true);
}

void SetCoreSettings(const std::vector<std::string>& records)
{
  if (!s_thread_started.load() || s_thread_exit.load() || !s_base_settings_interface)
    return;

  RunTask(
    [records]() {
      for (const std::string& record : records)
      {
        const size_t tab = record.find('\t');
        const size_t slash = record.find('/');
        if (tab == std::string::npos || slash == std::string::npos || slash == 0 || slash > tab)
          continue;

        s_base_settings_interface->SetStringValue(record.substr(0, slash).c_str(),
                                                 record.substr(slash + 1, tab - slash - 1).c_str(),
                                                 record.substr(tab + 1).c_str());
      }
    },
    true);
}

bool CreateMemoryCardFile(const std::string& path)
{
  Error error;
  if (!MemoryCard::CreateBlankFile(path, &error))
  {
    SetError(error.GetDescription());
    return false;
  }

  return true;
}

bool ImportMemoryCardFile(const std::string& source, const std::string& destination)
{
  Error error;
  if (!MemoryCard::ImportFile(source, destination, &error))
  {
    SetError(error.GetDescription());
    return false;
  }

  return true;
}

bool ValidateMemoryCardFile(const std::string& path)
{
  Error error;
  if (!MemoryCard::ValidateFile(path, &error))
  {
    SetError(error.GetDescription());
    return false;
  }

  return true;
}

std::vector<std::string> GetArcadeInputTargets()
{
  std::vector<std::string> targets;

  const auto to_lower = [](std::string_view value) {
    std::string ret(value);
    std::transform(ret.begin(), ret.end(), ret.begin(),
                   [](unsigned char ch) { return static_cast<char>(std::tolower(ch)); });
    return ret;
  };

  const auto classify = [&to_lower](std::string_view layout_name, std::string_view binding_name) {
    const std::string layout = to_lower(layout_name);
    const std::string binding = to_lower(binding_name);
    const auto has = [](const std::string& text, const char* word) {
      return text.find(word) != std::string::npos;
    };

    if (has(binding, "dip") || has(layout, "dip"))
      return "DIP Switches";
    if (has(binding, "test") || has(binding, "service") || has(layout, "test"))
      return "Test / Service";
    if (has(layout, "guitar") || has(binding, "guitar") || has(binding, "pick") || has(binding, "fret"))
      return "Guitar";
    if (has(layout, "drum") || has(layout, "taiko") || has(binding, "drum") || has(binding, "drumhead"))
      return "Drums";
    if (has(layout, "fish") || has(binding, "reel") || has(binding, "rod"))
      return "Fishing";
    if (has(layout, "mahjong"))
      return "Mahjong";
    if (has(layout, "dance"))
      return "Dance";
    if (has(layout, "gun") || has(binding, "gun") || has(binding, "trigger"))
      return "Light Gun";
    if (has(layout, "punch") || has(binding, "punch"))
      return "Punching";
    return "Other";
  };

  for (const Arcade::ArcadeControlLayoutInfo& layout : Arcade::GetArcadeControlLayoutInfos())
  {
    for (const Arcade::ArcadeControlLayoutBindingInfo& binding : layout.bindings)
    {
      const std::string key(binding.binding_key);
      for (const std::string& binding_string :
           Host::GetStringListSetting("ArcadeControllerPort1", key.c_str()))
      {
        const std::optional<InputBindingKey> parsed = InputManager::ParseInputBindingKey(binding_string);
        if (!parsed.has_value() || parsed->source_type != InputSourceType::Android ||
            parsed->source_subtype != InputSubclass::ControllerButton)
        {
          continue;
        }

        // Several layouts reuse the same key with different names; keep every name.
        const std::string record = fmt::format("{}\t{}\tb\t{}", classify(layout.display_name, binding.display_name),
                                               binding.display_name, parsed->data);
        if (std::find(targets.begin(), targets.end(), record) == targets.end())
          targets.push_back(record);
        break;
      }
    }
  }

  std::sort(targets.begin(), targets.end());
  return targets;
}

void SetDisplayAlignment(bool top)
{  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  RunTask(
    [top]() {
      const DisplayAlignment alignment = top ? DisplayAlignment::LeftOrTop : DisplayAlignment::Center;
      g_settings.display_alignment = alignment;
      // Keep it across boots too: LoadSettings() re-reads the base layer.
      s_base_settings_interface->SetStringValue("Display", "Alignment",
                                                Settings::GetDisplayAlignmentName(alignment));
    },
    true);
}

void SetPointerPosition(float x, float y)
{
  // ArcadeInput guards its state with its own mutex, so this is safe from the UI thread.
  ArcadeInput::SetPointerAbsolutePosition(0, x, y);
}

void SetBiosFolder(const std::string& path)
{
  if (!s_thread_started.load() || s_thread_exit.load() || path.empty())
    return;

  RunTask(
    [path]() {
      EmuFolders::Bios = path;
      s_base_settings_interface->SetStringValue("BIOS", "SearchDirectory", path.c_str());
    },
    true);
}

std::vector<std::string> ListBiosImages(const std::string& folder)
{
  std::vector<std::string> images;
  if (folder.empty())
    return images;

  for (const auto& [path, info] : BIOS::FindBIOSImagesInDirectory(folder.c_str()))
  {
    if (info)
    {
      images.push_back(
        fmt::format("{}\t{}\t{}", Path::GetFileName(path), static_cast<int>(info->region), info->description));
    }
  }
  return images;
}

void SetBiosImage(s32 region, const std::string& filename)
{
  if (!s_thread_started.load() || s_thread_exit.load() || filename.empty())
    return;

  const char* key = (region == static_cast<s32>(ConsoleRegion::NTSC_J)) ? "PathNTSCJ" :
                    (region == static_cast<s32>(ConsoleRegion::PAL))   ? "PathPAL" :
                                                                         "PathNTSCU";
  RunTask(
    [key = std::string(key), filename]() {
      s_base_settings_interface->SetStringValue("BIOS", key.c_str(), filename.c_str());
    },
    true);
}

void SetDisplayAspectRatio(s32 index)
{
  if (!s_thread_started.load() || s_thread_exit.load())
    return;

  const DisplayAspectRatio ratio = (index == 1) ? DisplayAspectRatio::R16_9 :
                                   (index == 2) ? DisplayAspectRatio::MatchWindow :
                                                 DisplayAspectRatio::R4_3;
  RunTask(
    [ratio]() {
      g_settings.display_aspect_ratio = ratio;
      // Keep it across boots too: LoadSettings() re-reads the base layer.
      s_base_settings_interface->SetStringValue("Display", "AspectRatio",
                                                Settings::GetDisplayAspectRatioName(ratio));
    },
    true);
}

void Shutdown()
{
  if (!s_thread_started.load())
    return;

  Stop();

  s_thread_exit.store(true);
  s_task_cv.notify_all();
  if (s_cpu_thread.joinable())
    s_cpu_thread.join();

  s_thread_started.store(false);
  s_cpu_thread_id = std::thread::id();

  PS1Pad::SetRumbleCallback({});
  System::Internal::ProcessShutdown();

  s_base_settings_interface.reset();
  Host::Internal::SetBaseSettingsLayer(nullptr);
}

} // namespace AndroidHost

void Host::ReportFatalError(std::string_view title, std::string_view message)
{
  ERROR_LOG("ReportFatalError: {}: {}", title, message);
  AndroidHost::SetError(std::string(message));
  abort();
}

void Host::ReportErrorAsync(std::string_view title, std::string_view message)
{
  if (!title.empty() && !message.empty())
  {
    ERROR_LOG("ReportErrorAsync: {}: {}", title, message);
    AndroidHost::ReportHostMessage(fmt::format("{}: {}", title, message));
  }
  else if (!message.empty())
  {
    ERROR_LOG("ReportErrorAsync: {}", message);
    AndroidHost::ReportHostMessage(std::string(message));
  }
}

bool Host::ConfirmMessage(std::string_view title, std::string_view message)
{
  if (!title.empty() && !message.empty())
    ERROR_LOG("ConfirmMessage: {}: {}", title, message);
  else if (!message.empty())
    ERROR_LOG("ConfirmMessage: {}", message);
  return true;
}

void Host::ReportDebuggerMessage(std::string_view message)
{
  ERROR_LOG("ReportDebuggerMessage: {}", message);
}

std::span<const std::pair<const char*, const char*>> Host::GetAvailableLanguageList()
{
  return {};
}

std::vector<std::string> Host::GetDisplayMonitorNames()
{
  // Android emulation uses the app's surface rather than a separate desktop LED window.
  // Keep the fullscreen UI's default-monitor option available and return no extra choices.
  return {};
}

bool Host::ChangeLanguage(const char* new_language)
{
  return false;
}

s32 Host::Internal::GetTranslatedStringImpl(std::string_view context, std::string_view msg, char* tbuf,
                                            size_t tbuf_space)
{
  if (msg.size() > tbuf_space)
    return -1;
  else if (msg.empty())
    return 0;

  std::memcpy(tbuf, msg.data(), msg.size());
  return static_cast<s32>(msg.size());
}

std::string Host::TranslatePluralToString(const char* context, const char* msg, const char* disambiguation, int count)
{
  std::string ret(msg);
  const std::string count_str = std::to_string(count);
  for (;;)
  {
    const std::string::size_type pos = ret.find("%n");
    if (pos == std::string::npos)
      break;
    ret.replace(pos, 2, count_str);
  }
  return ret;
}

SmallString Host::TranslatePluralToSmallString(const char* context, const char* msg, const char* disambiguation,
                                               int count)
{
  SmallString ret(msg);
  ret.replace("%n", TinyString::from_format("{}", count));
  return ret;
}

void Host::LoadSettings(SettingsInterface& si, std::unique_lock<std::mutex>& lock)
{
}

void Host::CheckForSettingsChanges(const Settings& old_settings)
{
}

void Host::CommitBaseSettingChanges()
{
  // Settings are in memory until persistence is implemented for Android.
}

bool Host::ResourceFileExists(std::string_view filename, bool allow_override)
{
  const std::string path(Path::Combine(EmuFolders::Resources, filename));
  return FileSystem::FileExists(path.c_str());
}

std::optional<DynamicHeapArray<u8>> Host::ReadResourceFile(std::string_view filename, bool allow_override)
{
  const std::string path(Path::Combine(EmuFolders::Resources, filename));
  std::optional<DynamicHeapArray<u8>> ret(FileSystem::ReadBinaryFile(path.c_str()));
  if (!ret.has_value())
    ERROR_LOG("Failed to read resource file '{}'", filename);
  return ret;
}

std::optional<std::string> Host::ReadResourceFileToString(std::string_view filename, bool allow_override)
{
  const std::string path(Path::Combine(EmuFolders::Resources, filename));
  std::optional<std::string> ret(FileSystem::ReadFileToString(path.c_str()));
  if (!ret.has_value())
    ERROR_LOG("Failed to read resource file to string '{}'", filename);
  return ret;
}

std::optional<std::time_t> Host::GetResourceFileTimestamp(std::string_view filename, bool allow_override)
{
  const std::string path(Path::Combine(EmuFolders::Resources, filename));
  FILESYSTEM_STAT_DATA sd;
  if (!FileSystem::StatFile(path.c_str(), &sd))
  {
    ERROR_LOG("Failed to stat resource file '{}'", filename);
    return std::nullopt;
  }
  return sd.ModificationTime;
}

void Host::OnSystemStarting()
{
}

void Host::OnSystemStarted()
{
}

void Host::OnSystemDestroyed()
{
}

void Host::OnSystemPaused()
{
}

void Host::OnSystemResumed()
{
}

void Host::OnIdleStateChanged()
{
}

void Host::OnPerformanceCountersUpdated()
{
}

void Host::OnGameChanged(const std::string& disc_path, const std::string& game_serial, const std::string& game_name)
{
  INFO_LOG("Disc Path: {}", disc_path);
  INFO_LOG("Game Serial: {}", game_serial);
  INFO_LOG("Game Name: {}", game_name);
}

void Host::OnMediaCaptureStarted()
{
}

void Host::OnMediaCaptureStopped()
{
}

void Host::PumpMessagesOnCPUThread()
{
  // Apply frontend commands queued while emulation is running (for example,
  // Android Surface changes). Without this, a blocking RunOnCPUThread() from the
  // UI thread would not complete until the system paused or stopped.
  AndroidHost::DrainTasks();
}

void Host::RunOnCPUThread(std::function<void()> function, bool block /* = false */)
{
  if (block)
    AndroidHost::RunTask(std::move(function), true);
  else
    AndroidHost::RunTask(std::move(function), false);
}

void Host::RequestResizeHostDisplay(s32 width, s32 height)
{
}

void Host::RequestExitApplication(bool save_state_if_running)
{
}

void Host::RequestExitBigPicture()
{
}

void Host::RequestSystemShutdown(bool allow_confirm, bool save_state)
{
}

bool Host::IsFullscreen()
{
  return true;
}

void Host::SetFullscreen(bool enabled)
{
}

std::optional<WindowInfo> Host::AcquireRenderWindow(bool recreate_window)
{
  WindowInfo wi;
  std::lock_guard lock(AndroidHost::s_window_mutex);
  if (AndroidHost::s_native_window)
  {
    wi.type = WindowInfo::Type::Android;
    wi.window_handle = AndroidHost::s_native_window;
    wi.surface_width = AndroidHost::s_surface_width;
    wi.surface_height = AndroidHost::s_surface_height;
    if (wi.surface_width == 0 || wi.surface_height == 0)
    {
      wi.surface_width = static_cast<u32>(ANativeWindow_getWidth(AndroidHost::s_native_window));
      wi.surface_height = static_cast<u32>(ANativeWindow_getHeight(AndroidHost::s_native_window));
    }
    wi.surface_format = GPUTexture::Format::RGBA8;
    wi.surface_scale = 1.0f;
    if (wi.surface_refresh_rate <= 0.0f)
      wi.surface_refresh_rate = WindowInfo::QueryRefreshRateForWindow(wi).value_or(60.0f);
  }
  else
  {
    wi.SetSurfaceless();
  }
  return wi;
}

void Host::ReleaseRenderWindow()
{
}

void Host::FrameDone()
{
}

void Host::OpenURL(std::string_view url)
{
}

bool Host::CopyTextToClipboard(std::string_view text)
{
  return false;
}

void Host::SetMouseMode(bool relative, bool hide_cursor)
{
}

void Host::OnAchievementsLoginRequested(Achievements::LoginRequestReason reason)
{
}

void Host::OnAchievementsLoginSuccess(const char* username, u32 points, u32 sc_points, u32 unread_messages)
{
}

void Host::OnAchievementsRefreshed()
{
}

void Host::OnAchievementsHardcoreModeChanged(bool enabled)
{
}

void Host::OnCoverDownloaderOpenRequested()
{
}

bool Host::ShouldPreferHostFileSelector()
{
  return false;
}

void Host::OpenHostFileSelectorAsync(std::string_view title, bool select_directory, FileSelectorCallback callback,
                                     FileSelectorFilters filters /* = FileSelectorFilters() */,
                                     std::string_view initial_directory /* = std::string_view() */)
{
  callback(std::string());
}

static constexpr std::array<std::string_view, 24> s_android_key_names = {
  {"Up", "Down", "Left", "Right", "Enter", "Space", "F1", "F2", "F3", "F4", "F5", "F6",
   "1",  "2",    "3",    "4",     "5",     "6",     "A",  "B",  "C",  "D",  "E",  "F"}};

std::optional<u32> InputManager::ConvertHostKeyboardStringToCode(std::string_view str)
{
  for (size_t i = 0; i < s_android_key_names.size(); i++)
  {
    if (s_android_key_names[i] == str)
      return static_cast<u32>(i + 1);
  }
  return std::nullopt;
}

std::optional<std::string> InputManager::ConvertHostKeyboardCodeToString(u32 code)
{
  if (code == 0 || code > s_android_key_names.size())
    return std::nullopt;
  return std::string(s_android_key_names[code - 1]);
}

const char* InputManager::ConvertHostKeyboardCodeToIcon(u32 code)
{
  return nullptr;
}

void Host::AddFixedInputBindings(SettingsInterface& si)
{
  SettingsInterface* const game_si = Host::Internal::GetGameSettingsLayer();
  const std::string game_id = System::GetGameSerial();
  if (game_si && !game_id.empty())
  {
    if (const Arcade::ArcadeGameControlProfile* const profile = Arcade::GetArcadeGameControlProfile(game_id);
        profile)
    {
      ArcadeInput::NormalizeGameControllerConfiguration(*game_si, *profile);
      ArcadeInput::CopyControllerConfiguration(game_si, *AndroidHost::s_base_settings_interface, profile);
    }
  }
  ArcadeInput::RegisterBindings(si, *AndroidHost::s_base_settings_interface, game_id, game_si);
}

void Host::OnInputDeviceConnected(std::string_view identifier, std::string_view device_name)
{
}

void Host::OnInputDeviceDisconnected(InputBindingKey key, std::string_view identifier)
{
}

std::optional<WindowInfo> Host::GetTopLevelWindowInfo()
{
  return AcquireRenderWindow(false);
}

void Host::RefreshGameListAsync(bool invalidate_cache)
{
}

void Host::CancelGameListRefresh()
{
}

BEGIN_HOTKEY_LIST(g_host_hotkeys)
END_HOTKEY_LIST()
