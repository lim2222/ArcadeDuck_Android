# Android 分支 · 交接说明

给接手的 agent 的开工引导。

## 1. 项目与环境

- 仓库：`C:\ArcadeDuck`，分支 **android**，工作区应保持干净。
- PSX 血统的街机模拟器（ArcadeDuck）的原生 Android 前端移植。
- 原生构建在 **WSL Ubuntu**：

  ```sh
  wsl -d Ubuntu -e bash -lc "cd /mnt/c/ArcadeDuck && bash scripts/build-android.sh"
  ```

  - NDK r27c：`/home/acer/android-ndk-r27c-linux`
  - 依赖前缀：`/home/acer/arcadeduck-android-deps`
  - 产物：`build-android/src/arcadeduck-android/libarcadeduck.so`、`build-android/jniLibs/arm64-v8a/libshaderc_shared.so`
- APK：`android/` Gradle 工程（Gradle 8.13，wrapper 已提交），SDK 在 `C:\Users\Acer\AppData\Local\Android\Sdk`，产物 `android/app/build/outputs/apk/debug/app-debug.apk`。
- 真机：`adb devices` 常有**两台手机**（NX809J/RedMagic 与 M2007J3SG/小米）来回切换，USB 不稳，命令之间设备可能变，每次都要先查。安装后可用 SHA-256 对比确认装的是最新 APK。

## 2. 硬性规则

- **绝不 `git push` / 改远端**，只做本地提交。
- **绝不读取或复制 `C:\ARMSX1`**（专有代码）。
- DuckStation 参考只允许 **2024-09-01 之前**的上游版本；MAME 等官方源码可作参考。
- 许可证 **GPL-3.0**；新文件带 `SPDX-License-Identifier: GPL-3.0`；第三方代码保留原声明并更新 `THIRD-PARTY-LICENSES.txt`。
- 每个里程碑一个提交，消息带 `Signed-off-by: lim2222 <johnlky222@gmail.com>`。
- 对 `src/core` 的 `#ifdef __ANDROID__` 改动必须在回复中报告。

## 3. 架构速览

- `src/arcadeduck-android/`：原生 Android 层
  - `android_host.cpp`：Host 回调、CPU/任务线程、设置默认值
  - `jni_bridge.cpp`：JNI 入口
  - `android_input_source.cpp`：触屏/手柄输入源
  - `android_audio_stream.cpp`：AAudio 输出
  - `android_game_library.cpp`：游戏库扫描（街机 + PS1）
  - `asset_extractor.cpp`：APK 资源解压
- `android/app/src/main/java/org/arcadeduck/`：Java UI（`MainActivity`、`LibraryView`、`SettingsView`、`SetupView`、`TouchControlsView`、`TaikoDrum`、`Haptics`、`Prefs` 等）。
- `src/core/`：模拟器核心与街机系统（`arcade/systems/konami/{gq,gv,system573,twinkle}`、`namco/system{10,11,12}`、`sony/zn`）。
- `src/util/`：GPU（OpenGL/Vulkan）、音频、输入等抽象。

## 4. 已完成的大项

- M1–M5：原生层、无头启动、GLES 呈现、Android 壳/APK、触屏+手柄输入。
- 合并上游 System 10；之后合并 dev（**System 573**、Twinkle、DAT 导出、pl_mpeg 等）。
- Vulkan 渲染器（打包 shaderc）、AAudio 音频、游戏内左侧抽屉菜单。
- 游戏库 UI、设置页、安装向导（应用目录/BIOS/游戏目录）、PS1 游戏入库与 Arcade/PS1/All 过滤。
- 触屏控件编辑器：每控件位置/缩放/透明度/可见性/余量，按游戏+横竖屏保存；控制器预设（Drum、Stick、Twin Stick、D-Pad、Dance Pad、Wheel、Lightgun）。
- Tatacon、模拟摇杆、光枪瞄准、方向盘+踏板、震动反馈、TEST/SERVICE 键等。

## 5. 当前状态 / 下一步

- **下一步：PS1 记忆卡**。本仓库里**没有** DuckStation 的通用记忆卡设备（`src` 下无 `memory_card*` 文件），需要先移植设备（128KB raw 镜像、目录/扇区校验、SIO 协议）并接到 PS1 串口，再做 Settings 里 Slot 1/2 的 Create/Import/Erase UI（Create 弹窗命名，Import 选 `.mcd`，Erase 删除已加载的卡）。
- 已知限制：卡拉 OK 控制面板（mode/level/telop/coin box）未模拟（MAME 也没有）；`ddrkara2` 的 boot check 仍需更多子板追踪。
- 最近提交：`9806bd7`。

## 6. 常用命令

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb devices -l
& $adb install -r C:\ArcadeDuck\android\app\build\outputs\apk\debug\app-debug.apk
& $adb shell am start -W -n org.arcadeduck/.MainActivity --es rom_path /storage/emulated/0/roms/arcade2/<game>.zip
& $adb logcat -d | Select-String 'ArcadeDuck'
& $adb shell run-as org.arcadeduck cat files/arcadeduck.log
& $adb shell run-as org.arcadeduck ls files/nvram
```

- UI 抓取（对系统文件选择器不稳定）：`adb shell uiautomator dump /sdcard/ui.xml`
- 存储权限：Android 11+ 需要 `MANAGE_EXTERNAL_STORAGE`；Android 10 用 `READ_EXTERNAL_STORAGE` + legacy storage。

## 7. 踩坑记录

- 修改 `data/resources/` 或固件后要**升 `ASSET_CACHE_VERSION`**，否则设备继续用旧资源。
- **不要直接改 `shared_prefs/arcadeduck.xml`**（曾因编码问题清空用户设置且无备份）。
- GLES 不支持 `GL_UNPACK_ROW_LENGTH`，上传需紧凑行宽并注意 `GL_UNPACK_ALIGNMENT`（否则画面斜切）。
- Vulkan 旋转后要检查 swap chain extent 是否与 surface 同步。
- `input` 注入在部分 MIUI 需要开启“USB 调试（安全设置）”。
- 编辑模式下大控件（鼓、光枪、方向盘）要最后命中，否则会挡住小按键。
- 注入坐标是屏幕坐标，控件坐标相对内容区（注意状态栏偏移）。
