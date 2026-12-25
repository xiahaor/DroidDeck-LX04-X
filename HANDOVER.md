# DroidDeck-Linux 交接文档

> 交接日期：2026-12-26　项目阶段：功能完成、完成代码审查加固与 Windows/Linux 兼容对齐
> 当前设备已切换为方案 A（后台保活，优化后实测仅 `28.9 MB` PSS），无阻塞性已知问题。

---

## 1. 项目是什么

把 Windows 版的 [DroidDeck-LX04](https://github.com/EtherealX2/DroidDeck-LX04) 移植到 Linux：
PC 端（Python 服务 + 网页控制台）跑在 KDE Plasma Wayland 上，安卓端是原生 Java APK，
装在小米小爱触屏音箱 **LX04**（Android 8.1，800×480）上当作仪表盘/桌面使用。

**项目根目录**：`/home/xiahaoran/文档/deepseek-harness/default-workspace/DroidDeck-Linux`
（同目录下的 `DroidDeck-LX04/` 是未改动的上游克隆，仅作对照）

**详细文档**：[README-Linux.md](README-Linux.md) —— 移植细节 + 进度总览，本文档只讲「怎么接手」。

---

## 2. 目录速查

```
DroidDeck-Linux/
├── pc/                        PC 服务端（Python 3.14 + aiohttp）
│   ├── server.py              主服务：HTTP/WS、配置、广播、鉴权中间件
│   ├── main.py                入口（--no-browser --no-tray）
│   ├── config_store.py        配置读写 + 默认配置 + 迁移逻辑
│   ├── actions.py             快捷键/音量/媒体/启动程序（跨平台）
│   ├── media_tracker.py       MPRIS 媒体跟踪
│   ├── monitor.py             CPU/内存/磁盘/GPU 指标
│   ├── notification_tracker.py D-Bus 通知监听
│   ├── scrcpy_manager.py      ADB/scrcpy 封装 + 设备应用列表/图标/桌面设置
│   ├── window_watcher.py      前台窗口/点击监听的薄封装（转口到 platforms.backend）
│   ├── static/index.html      网页控制台（单文件，5613 行）
│   ├── config.json            运行期配置（token、页面绑定、kiosk 等）
│   └── platforms/             跨平台抽象层
│       ├── __init__.py        backend 选择（Windows/Linux）
│       ├── win32.py           Windows 原生实现
│       └── linux/             Linux 实现
│           ├── wayland_kwin.py    KWin D-Bus 脚本桥（窗口/前台/指针位置）
│           ├── input_events.py    evdev 只读监听物理鼠标点击
│           ├── windows_wayland.py 统一入口 + guard 逻辑
│           └── windows_x11.py / windows_gnome.py / windows_wlroots.py
├── android/                   安卓端（纯 Java，无第三方依赖）
│   ├── AndroidManifest.xml
│   ├── build_apk.sh           本地构建（需 .android-sdk/）
│   ├── droiddeck_helper.sh    root helper 守护脚本（关键！见第 5 节）
│   ├── res/drawable/ic_mijia.png  米家图标
│   └── src/com/lx04deck/app/
│       ├── MainActivity.java  主界面（3738+ 行，大部分 UI 在这）
│       ├── BentoWidgets.java  自绘控件（图表/环形/图标）
│       ├── DeckModels.java    配置数据模型
│       ├── SimpleWebSocket.java 极简 WS 客户端（手写 RFC6455）
│       ├── DiscoveryClient.java UDP 局域网发现
│       └── HomeGuardService.java 前台服务（保活）
├── dist/DroidDeck.apk         构建产物
├── .android-sdk/              本地 JDK17 + Android SDK（771MB，gitignore）
└── README-Linux.md            详细说明 + 进度总览
```

---

## 3. 环境与运行

### 3.1 PC 端

```bash
cd pc
.venv/bin/python main.py --no-browser --no-tray
```

**必须带的环境变量**（Wayland 环境，否则窗口/GPU/通知都瞎）：

```bash
XDG_RUNTIME_DIR=/run/user/1000
WAYLAND_DISPLAY=wayland-1
DISPLAY=:0
XAUTHORITY=/run/user/1000/xauth_OvLFuR
DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus
XDG_SESSION_TYPE=wayland
XDG_CURRENT_DESKTOP=KDE
ANDROID_ADB_SERVER_PORT=15037
```

当前实例由 `setsid env ... .venv/bin/python main.py --no-browser --no-tray` 启动（重启时需带上上述环境变量）。

### 3.2 安卓端构建

```bash
cd android
JAVA_HOME="$PWD/../.android-sdk/jdk-17.0.21.1+2" \
ANDROID_SDK_ROOT="$PWD/../.android-sdk/sdk" \
./build_apk.sh          # 产物在 ../dist/DroidDeck.apk
```

### 3.3 ADB

```bash
export ANDROID_ADB_SERVER_PORT=15037
adb -s 21065/C0VN50957 ...      # USB
adb -s 192.168.31.53:5555 ...   # Wi-Fi（自动连）
```

---

## 4. 设备状态与恢复步骤

**当前设备状态（2026-12-25 已验证正常）**：
- `com.lx04deck.app` 已安装并设为系统桌面（`isDefault=true`）
- 单实例 `droiddeck_helper.sh` 正在监听 `127.0.0.1:18199`，`droiddeck_guard=1`
- 已连接 PC（`192.168.31.219:18191`），锁定模式与仪表盘同步正常

### 若以后再次出现卡死/需重装时的恢复顺序

```bash
export ANDROID_ADB_SERVER_PORT=15037; D=21065/C0VN50957

# 1) 如有卡死的 adb/pm install，先杀掉 PC 端残留再重启设备
adb -s $D reboot
adb -s $D shell "pm list packages | wc -l"   # 验证 pm 恢复响应
adb -s $D uninstall com.lx04deck.app 2>/dev/null
adb -s $D install -r dist/DroidDeck.apk

# 2) 装单实例 helper（root 守护脚本）
adb -s $D push android/droiddeck_helper.sh /data/local/tmp/
adb -s $D shell "chmod 755 /data/local/tmp/droiddeck_helper.sh"
adb -s $D shell "nohup /data/local/tmp/droiddeck_helper.sh </dev/null >/dev/null 2>&1 &"
adb -s $D shell "netstat -tln | grep 18199"   # 确认监听中

# 3) 拉起 app 并配对（token 在 pc/config.json 的 server.token）
adb -s $D shell am start -n com.lx04deck.app/.MainActivity
# 设备右上角「连」→ 填 IP + token；
# 若需手动写 prefs，必须是合法 Android SharedPreferences XML 并 chown 为 app uid（不能直接 echo token）：
#   /data/data/com.lx04deck.app/shared_prefs/lx04deck_prefs.xml
#   /data/data/com.lx04deck.app/shared_prefs/lx04deck_tokens.xml

# 4) 设为系统桌面（可选）
curl -s -X POST http://127.0.0.1:18191/api/device/home \
  -H 'Content-Type: application/json' -d '{"enabled": true}'
```

**注意**：
- helper 启动时会自动检查 `/data/local/tmp/droiddeck_helper.pid` 防止重复拉起（此前曾叠加 13 个并发 watcher 导致严重竞态与卡顿），并自动 `touch` + `chmod 666` 两个状态文件。
- `pc/scrcpy_manager.py` 的 `pkill` 已改为 `pkill -f '[d]roiddeck_helper'`，避免匹配到自身 `sh -c`。

---

## 5. root helper 守护脚本（架构核心，必读）

`android/droiddeck_helper.sh` 通过 PC 的 ADB 推送到设备 `/data/local/tmp/`，以 root 常驻。
**LX04 是 userdebug 固件（adbd 常驻 root），这是整套方案的基础。**

三个状态（现仅保留 `1`/`0`，方案 A 下已移除旧的 `guard=2` 让位分支；文件 `/data/local/tmp/droiddeck_guard`）：

| 值 | 含义 | 行为 |
|---|---|---|
| `1` | 常驻 | DroidDeck 进程死亡 → 检测到并拉回；同时通过事件驱动 `logcat` 拦截 `MicoLauncher` 底部上划 |
| `0` | 彻底退出 | 完全放行（用户点「退出」时写） |

helper 还提供两个能力：

- **启动代理**：设备 app 连 `127.0.0.1:18199` 发 `包名|Activity` → helper 以 root 执行 `am start`（绕过 Android 的 exported 限制，这是米家能启动的唯一原因）
- **系统键白名单**：`__shell__|screenoff` / `input keyevent KEYCODE_HOME|BACK|APP_SWITCH`（**只有这 4 条**，防止任意命令注入）

### 关键设计约定（改代码前务必理解）

1. **守护只看进程存活，不看前台归属** —— 只在 `pidof com.lx04deck.app` 为空时才拉回。
   早期版本按前台判断，导致「打开米家被 DroidDeck 顶掉」，1.1.6 优化时改成 pidof 顺便修掉。
2. **app 写状态文件的时机**：
   - `onWindowFocusChanged(true)` → 若当前不是 `2`（让位中）则写 `1`
   - 启动第三方 → 写 `allowed=<pkg>` + `guard=2`
   - 用户点「退出」→ 写 `0` + `finishAffinity()`（彻底释放内存）
3. **app 不能自己新建 `/data/local/tmp` 下的文件**（目录是 `shell:shell 770`），
   只能写 helper 预先创建并 chmod 666 的文件。

---

## 6. 已解决：启动第三方 app 策略（采用方案 A）

实测 `dumpsys meminfo com.lx04deck.app`：DroidDeck 实际占用 **Total PSS 仅 `37.2 MB`**（Java Heap `1.8 MB`、Native Heap `5.8 MB`、Graphics `15.4 MB`，`RES` 里的 `71 MB` 是共享库）；对比 `com.xiaomi.micolauncher` 为 `121.9 MB`。早先的卡顿主要是 13 个并发 `droiddeck_helper.sh` 叠加导致，并非 DroidDeck 常驻内存过高。

同时验证出旧 `guard=2` 让位模式的多个真 bug（米家寄生在常驻的 `com.xiaomi.micolauncher` 内无法用 `pidof` 判退出、按 `HOME` 返回后 `guard` 卡死在 `2`、正则只匹配 `com.` 漏判 `tv.danmaku.bili` 等）。经用户确认，已落地 **方案 A**：

- `MainActivity.launchLocalApp`：启动第三方 app（无论显式 `activity` 如米家，还是普通 app 如 B 站）统一设 `userExit=true`，不再写 `guard=2`、不再 `finishAffinity()`，保留 `HomeGuardService` 让进程稳驻后台（`guard=1` 仍有效）。
- `MainActivity.onWindowFocusChanged`：获焦时总是把 `guard` 写回 `1` 并清 `userExit=false`；失焦时仅在 `!userExit` 才拉 `HomeGuardService` 与 `reFrontCheck`。
- `AndroidManifest.xml` 改用 `launchMode="singleInstance"`；手动点「退出」时 `guard=0` + `stopHomeGuard()` + `finishAndRemoveTask()` + `killProcess(myPid())`（真释放进程与内存；规避 Android 8.1 上 `StackId=0`/`StackId=1` 双任务叠放问题）。
- `droiddeck_helper.sh` 已加 PID 单例锁、通用包名正则与 `toybox pidof "$ALLOWED_PKG"` 判空/引号。
- **底部上划拦截（事件驱动 `logcat`）**：LX04 固件的底部上划由 `MicoLauncher`（`uid 10032`）硬编码启动 `com.xiaomi.micolauncher/.Launcher (has extras)`，不走 `KEYCODE_HOME`。helper 新增 `logcat -T 1 -v brief -s ActivityManager:I` 监听（纯 `case` 匹配，平时 `0%` CPU），仅在 `guard=1` 且匹配 `cmp=com.xiaomi.micolauncher/.Launcher (has extras)` + `from uid 10032` 时立刻拉回 DroidDeck；抽屉主动打开 `MicoLauncher` 或手动「退出」（`guard=0`）均正常放行。

---

## 7. 已完成功能清单（都已真机验证）

| 功能 | 关键实现位置 | 备注 |
|---|---|---|
| 自动切页（点击绑定软件才切） | `pc/server.py::_window_loop` + `platforms/linux/input_events.py` | 落点须在前台窗口 `frameGeometry` 内（`wayland_kwin.py` 推 `cursorPos`） |
| 单实例 | `AndroidManifest.xml` `launchMode=singleTask` + 服务端按 `instance` 去重 | 旧连接关闭码 4001 |
| 令牌可选 | `server.require_token` + 网页控制台开关 | 非本机访问需 token，loopback 豁免 |
| 按主机记忆令牌 | `lx04deck_tokens`（`host:port` → token） | 多台电脑各持各的 token |
| 原生应用启动器 | `MainActivity.renderAppDrawer` / `buildAppLauncherCard` | PackageManager 驱动，隐藏系统应用（米家）通过 `EXTRA_HIDDEN_APPS` 登记 |
| 应用图标 | `scrcpy_manager.pull_app_icons`（拉 APK 提 `ic_launcher`）+ `device_app_icons_pinned` | 米家用打包的 `ic_mijia.png` |
| 系统桌面 | `/api/device/home`（设/恢复/查询） | `set-home-activity` 持久生效 |
| 锁定模式 | `server.kiosk_mode` → 顶栏「退出」胶囊 | `init`/`config` 都带 kiosk 字段，冷启动拉回后状态正确 |
| 离线界面 | `deck_json` 持久化 + `restorePersistedConfig` | 掉线/冷启动显示上次的仪表盘，不是独立离线页 |
| 抗杀守护 | helper `guard=1` | MicoLauncher 上划手势会 `force stop` 我们（logcat 实锤） |
| 退出释放内存 | 退出按钮 → `guard=0` + `finishAffinity` | 后台常驻会让 1GB 内存的设备卡顿 |

---

## 8. 近期已完成更新（2026-12-25 ~ 12-26）

- **一键安装脚本 [setup.sh](setup.sh)**：支持只读检查、`--install`、`--with-device`（优先 USB、保留默认桌面、按 PID 重启 helper、自动建 `adb reverse`）、`--all`、`--udev`、`--systemd`（用户服务）、`--yes`。
- **离线与媒体体验**：持久化 `kiosk_mode`/天气/AI 余额/音量；本地整分对齐时钟（含翻页时钟）；离线 25 分钟番茄钟；离线音量直接读 `AudioManager.STREAM_MUSIC`；离线静音适配 LX04 `[1..20]` 范围且不误伤标准安卓取消静音；直连 `MICO AudioPlayerService` 控制本机音乐；电脑/本机双源切换 pill + 边缘触发自动切换（双播时电脑优先）；天气图标随状态动态更新且无数据时清空预报列。
- **连接与内存**：`trust_lan: true` 局域网免 token（可选）、广播主机名、连接弹窗重设计、双连接下 `adb reverse` 自动断开/重连 Wi-Fi ADB；`activeInstance` + `instance_id` 消除双设备在线；内存优化至 `28.9 MB` PSS。
- **代码审查与加固**：修复 `onWindowFocusChanged(true)` 退出竞态、离线 `local_screenoff`/导航键 `NetworkOnMainThreadException`、`_origin_allowed` DNS Rebinding/跨端口 CSRF、`Content-Type` 校验、`scrcpy_manager.py` 参数校验与路径穿越、`ConfigStore` 原子写（`0600`）与损坏备份、WebUI `innerHTML` XSS 转义 / 串行保存 / `poll()` 防重入 / `Agent API` 列表防抖、`SimpleWebSocket` 顺序队列/帧上限/`setSoTimeout`、`droiddeck_helper.sh` 参数校验（兼容 Android 8.1 `mksh`）与 `NC_PID` 清理、`wayland_kwin.py` 独立 `Gio` `GLib.MainContext`、`media.py`/`windows_gnome.py` D-Bus 加锁。
- **多桌面与 Windows 兼容**：新增 GNOME Shell 45+ 窗口桥扩展骨架（`pc/platforms/linux/gnome_extension/`）与 Niri 后端骨架（`windows_niri.py`）；修复 `win32.py` 缺失物理点击检测（`get_click_seq` 等）、`build_pc.ps1` 打包 `droiddeck_helper.sh` 与隐藏导入（Windows 及 GNOME/Sway/Hyprland/Niri 尚未实机测试）。

## 9. 接下来可以做的事

1. **跨环境实机验证** —— Windows（含 `build_pc.ps1` 打包）、GNOME Wayland、Sway / Hyprland / Niri
2. **Android 14+ 兼容** —— 如需安装到新手机，给 `HomeGuardService` 补 `foregroundServiceType`
3. **git 整理与提交** —— 当前改动按约定均未 commit/push，确认后可整理提交

---

## 9. 注意事项

- **所有改动都未提交**（`git status` 有 27 个修改 + 7 个新文件），用户明确要求先不 commit/push
- **不要动 `pc/platforms/` 以外的跨平台抽象**：业务层统一 `from platforms import backend`，
  改抽象要同步所有 backend
- **安全中间件必须保留**：`pc/server.py::_auth_middleware` 里的 Origin 检查、JSON Content-Type
  强制、token 校验
- **测试设备的坑**：
  - Sogou 输入法会破坏 `adb shell input text`（中文乱码），自动化前先切输入法
  - `uiautomator dump` 在有持续动画的页面会 "could not get idle state"，改用 `adb exec-out screencap`
  - `pgrep -f "main.py"` 会匹配到自己的 bash 命令行，kill 时要按 `ps -ef | grep` 的精确 PID
  - `adb -s` 参数不能省（同时连着 USB 和 Wi-Fi 两台）
- **上游原版**在 `../DroidDeck-LX04/`，改动前可对照
