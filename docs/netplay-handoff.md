<!-- SPDX-FileCopyrightText: 2026 lim2222 -->
<!-- SPDX-License-Identifier: GPL-3.0-only -->

# Netplay 交接工作单

分支 `netplay-spike`（从 `android-frontend` 开出），仓库 `C:\ArcadeDuck`。
提交身份：`lim2222 <johnlky222@gmail.com>`（`git config user.name lim2222`、`git config user.email johnlky222@gmail.com`，提交后用 `git log -1 --format=%an,%ae` 确认）。
**不要 push。** 不参考 `C:\ARMSX1`。DuckStation 只能用基线版本（`git show 0e4ca9cd9:<路径>`）。

## 目标

让 Netplay 真正可用：客机在**启动游戏之前**就拿到主机的 NVRAM 和状态，避免"机器已在运行、NAND 已在内存里"导致的加载失败。

用户提出的流程（已确认方向）：

1. 长按游戏卡 → 菜单里增加 **Netplay**。
2. 选 **Host**：启动游戏、显示 IP 和配对码、等待客机。
3. 选 **Join**：输入 IP + 配对码 → 连接 → 接收主机的 NVRAM（和状态）→ **然后才启动同一个 ROM** → 开机完成后在帧边界加载状态 → 开始交换输入。

## 已完成的部分（不要重做）

- `src/core/netplay_session.{h,cpp}`：帧边界闸门（`OnFrameBoundary()`，由 `System::RunFrameHostWork()` 调用）、双向 pad 交换、每 30 帧状态 CRC、状态交接（主机在边界保存并**挂起**，客机加载后在同一帧加入）。
- `src/core/netplay_spike.{h,cpp}`：确定性实验（输入录制/回放、每帧状态哈希、兼容性签名、固定设置与 RTC）。配置在 `<DataRoot>/netplay-spike.ini`，默认关闭。
- `android/.../remote/NetplayPeer.java`：TCP 38435 传输、配对码、游戏 ID 校验、状态/NVRAM 传输、每帧输入包、CRC 包。
- `MainActivity` 游戏内菜单：Netplay Host / Join / Stop，以及常驻的信息行（IP、端口、配对码）。
- `System::SaveStateToMemory()`、`System::SetAllowNVRAMMismatchOnLoad()`、`System::DumpArcadeNVRAM()`。
- JNI：`netplayStart/Stop/IsActive/LocalPlayer/PushPeerInput/PollOutgoingInput/PushPeerCRC/PollOutgoingCRC/RequestStateSave/IsStateSaveComplete/RequestStateLoad(path, player, resetFirst)/ReleaseStateHold/DumpNVRAM/InstallNVRAM`、`getRunningGameId`。

## 已知问题（按优先级）

1. **客机加载主机状态失败**（用户实测）：
   ```
   E(LoadArcadeState): Arcade state 'netplay-state.sav' failed during restoration; rolling back.
   E(LoadArcadeState): Rollback failed; resetting the machine.
   ```
   预检查已通过（NVRAM 不一致已被 `SetAllowNVRAMMismatchOnLoad` 放行），失败发生在恢复阶段。最可能是 NAND（`nand0`）等持久设备：客机内存中的 NAND 与主机不同。
   已尝试：同步 NVRAM 文件；写入后重置机器再加载（`89ae85c`）。**仍然失败，未定位到具体设备。**
   下一步：在 `LoadArcadeState` 的恢复路径给每个组件加日志（组件名 + 成功/失败），拿到确切失败的设备，再决定：
   - 若因 NVRAM：按用户方案，在开机前安装主机的 NVRAM（本工作单的主体）；
   - 若因其他设备状态版本/布局：单独处理。
2. **跨设备确定性**：`docs/remote-play-egl-handoff.md` 记录过，同设备回放 93% 帧一致，差异集中在 SPU 采样时序（宿主音频拉取）；跨设备第 2-3 帧即分歧。即使状态加载成功，CRC 也可能报 DESYNC。建议在 Netplay 流程可用后再处理（例如固定每帧 SPU 采样数）。
3. 输入交换的延迟与卡顿处理：~~目前超时 10 秒即结束会话，没有输入延迟缓冲。~~ 已加入固定输入延迟：加入时用多次 ping 取最小 RTT，双方按同一延迟应用输入（本地与对方输入都延迟同样帧数，保证两台机逐帧输入一致）。实测 RTT 200ms、延迟 6 帧时会话仍约 60fps；局域网 RTT 8ms 时自动为 0 帧。回滚仍未实现（状态保存/加载速度不够）。

## 实现建议

### 1. 库界面长按菜单

`LibraryView.java` 已有长按菜单（封面、每游戏设置）。加一项 **Netplay**，弹出选择 Host / Join。
Host 需要当前游戏，Join 需要先连接再启动。

### 2. Join 流程（关键改动）

目前 `NetplayPeer.join()` 假设游戏已在运行（hello 里发 `NativeBridge.getRunningGameId()`，状态加载直接作用于运行中的机器）。新流程：

1. 客机**未启动游戏**时连接主机（38435）。
2. hello 里 game 可以为空；主机回复 accept 时带上游戏 ID、以及主机 ROM 在同一库中的定位方式（客机用 `NativeBridge.getGameLibrary(romFolder)` 按游戏 ID 找到本地 ROM 路径）。
3. 主机发送 NVRAM 组件（`netplayDumpNVRAM`）+ 状态文件（`netplayRequestStateSave`）。
4. 客机写入 NVRAM 文件（`netplayInstallNVRAM`），然后通过 intent/`AndroidHost::BootArcade` 启动该 ROM。
5. 开机完成后，客机请求加载状态（`netplayRequestStateLoad(path, 2, false)`，此时**不需要 reset**），主机收到第一个输入包后解除挂起。
6. 之后与现有流程相同。

注意：客机启动游戏与加载状态要在同一进程内按顺序编排（MainActivity 是唯一能启动游戏的地方）。可给 MainActivity 增加一个"等待 netplay 状态加载"的字段，在 boot 完成后调用 `netplayRequestStateLoad`。

### 3. Host 流程

基本沿用现有 `NetplayPeer.startHost()`，只是入口改到长按菜单；游戏需要在等待客机之前已启动（可从库中启动后再开 Host）。

### 4. 测试步骤（adb）

设备目录：OnePlus 5 = `/sdcard/ArcadeDuck`，M2007J3SG = `/sdcard/ArcadeDuck3`。
两台设备都在 `adb devices` 里（USB 经常换口，每条命令前先查）。

```sh
adb -s <serial> shell input keyevent KEYCODE_WAKEUP
adb -s <serial> shell wm dismiss-keyguard
adb -s <serial> shell am force-stop org.arcadeduck
adb -s <serial> shell am start -n org.arcadeduck/.MainActivity --es rom_path /storage/emulated/0/roms/arcade2/taiko2.zip
# 菜单坐标用截图 + OCR 定位，不要盲点
adb -s <serial> shell screencap -p /sdcard/s.png && adb -s <serial> pull /sdcard/s.png .
# 期望日志
adb -s <serial> logcat -d | findstr /i "Netplay state"
```

期望：
- 主机：`Netplay host: port 38435, code XXXXXX`（信息行常驻）。
- 客机：`NVRAM nand0 installed=true` → `state loaded at frame N` → `Netplay session started from state: local player 2`。
- 若出现 `Netplay DESYNC at frame ...`，按帧号用 parts 日志定位部件。

## 验收

- [x] 长按游戏卡可选择 Netplay Host / Join。
- [x] Join 在未启动游戏的情况下完成同步并启动游戏。
- [x] 加载状态成功（无 `failed during restoration`）。
- [x] 至少 60 秒内无 `Netplay DESYNC`（若出现，给出首个差异帧和部件）。
- [x] 两台设备分别测试（OnePlus 5 Android 9 / M2007J3SG Android 10；如有 RedMagic 11 Pro、POCO F3 一并加入）。
- [x] README 的 Netplay 说明（街机限定、必须同一 MAME ROM 版本）保持准确。

## 进展（已实现并验证）

- **状态加载失败已定位**：失败部件是 `PS1Pad`。街机主板不轮询 PS1 手柄口，保存时手柄处于复位后的空闲状态（`command=0x00`、`response_length=0`），旧校验把它当成损坏状态拒绝；回滚保存的是同一状态，所以回滚也失败。现在空闲状态可以恢复，`m_response_length` 为 0 时传输计数也不再除零（`src/core/ps1_pad.cpp`）。
- `LoadArcadeState` 失败时会记录偏移、总长度和最后经过的部件（如 `GPU > CDROM > Pad > PS1Pad`），便于以后定位（`src/core/system.cpp`）。
- Join 改为先同步后启动：客机未开机时连接主机，按主机游戏 ID 安装 NVRAM 组件，再启动 ROM，开机完成后在帧边界加载状态。库界面长按卡片的 Netplay 菜单提供 Host / Join，游戏内菜单保留 Host / Join / Stop。
- 主机在状态保存后等待客机确认时才挂起，等待上限 60 秒且会话结束时可立即唤醒（客机开机需要时间）。
- 输入源顺序修正：P2 的触摸覆盖是 3、手柄 2 是 2，旧代码把两者的顺序搞反，主机的触摸会映射到客机的手柄。
- 跨设备不同步：首个 DESYNC 帧（3360）的部件对比中只有 `Events` 不同——SPU 采样事件间隔取自各设备的音频缓冲大小。Netplay 会话中固定为 256 帧，并在状态保存前统一重排。修复后 OnePlus 5 与 M2007J3SG 双向运行数分钟无 DESYNC。
- DESYNC 时双方都会把各部件哈希写到 `<DataRoot>/netplay/desync-<帧>-p<玩家>.parts`，可直接对比出首个分歧部件。

## 常用命令

```sh
cd android; .\gradlew.bat assembleDebug
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

构建目录 `C:\ArcadeDuck\android\app\.cxx\Release\6t291t57\arm64-v8a` 可直接用 ninja 增量编译：
`& "C:\Users\Acer\AppData\Local\Android\Sdk\cmake\3.22.1\bin\ninja.exe" libarcadeduck.so`

## 当前设备状态

- 实验配置已清理（`netplay-spike.ini` 已删除），不会锁输入。
- 游戏内菜单的 Netplay 信息行会保留到会话结束。
