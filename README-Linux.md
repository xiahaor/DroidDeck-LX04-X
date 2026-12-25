# DroidDeck-Linux 移植说明

这是 `DroidDeck-LX04` 的 Linux 移植版：PC 端（`pc/`）可在 Linux 桌面上运行，Android 端（`android/`）和 Web 控制台（`pc/static/`）保持不变。

## 运行

```bash
cd pc
python3 -m venv --system-site-packages .venv
.venv/bin/pip install -r requirements-linux.txt
.venv/bin/python main.py
```

系统依赖（Debian/Ubuntu）：

```bash
sudo apt install python3-gi python3-dbus python3-evdev gir1.2-ayatanaappindicator3-0.1 \
  pipewire-bin adb scrcpy zenity
```

Arch：

```bash
sudo pacman -S python-gobject python-dbus python-evdev libappindicator libayatana-appindicator adb scrcpy zenity
```

运行后控制台在 `http://127.0.0.1:18191`，托盘图标常驻。`--no-browser`、`--no-tray` 参数与 Windows 版一致。

## 移植改动一览

| 模块 | Windows 实现 | Linux 实现 |
|---|---|---|
| `actions.py` 快捷键 | `SendInput` + VK 表 | X11 XTEST（`python-xlib`），键名映射到 keysym（`ctrl/shift/alt/win`、F1–F12、方向键、媒体键） |
| `actions.py` 音量 | `pycaw` CoreAudio | `wpctl`（PipeWire）优先，`pactl`（PulseAudio）兜底；静音/加减 5% |
| `actions.py` 媒体控制 | SMTC / 媒体键 | MPRIS（D-Bus `org.mpris.MediaPlayer2.Player`），失败再退回媒体键 |
| `actions.py` 启动程序 | `os.startfile` / `subprocess` | `.desktop` 走 `gio launch`；可执行文件直接跑；普通文件 `xdg-open`；裸命令名带常见替代（systemmonitor、终端） |
| `actions.py` 呼出窗口 | `EnumWindows` + `SwitchToThisWindow` | X11 `_NET_CLIENT_LIST` 找 PID，发 `_NET_ACTIVE_WINDOW` |
| `actions.py` 锁屏/睡眠 | `LockWorkStation` / `SetSuspendState` | `loginctl lock-session` / `systemctl suspend` |
| `window_watcher.py` 前台窗口 | `GetForegroundWindow` | X11 `_NET_ACTIVE_WINDOW` → `_NET_WM_PID` → 进程名 + `_NET_WM_NAME` |
| `window_watcher.py` 应用列表 | 枚举进程 / `.lnk` | X11 顶层窗口列表；`.desktop` 文件（桌面、`~/.local/share/applications`、`/usr/share/applications`、Flatpak） |
| `icon_helper.py` 图标 | `SHGetFileInfoW` + GDI | Gtk IconTheme 查找（支持 SVG），回退到主题目录扫描；`.desktop` 的 `Icon=` / 按 `Exec` 反查 |
| `icon_helper.py` 文件选择 | `GetOpenFileNameW` | `zenity` / `kdialog` / `yad` |
| `autostart.py` 自启 | 注册表 Run 键 | `~/.config/autostart/droiddeck.desktop` |
| `media_tracker.py` | WinRT SMTC | D-Bus MPRIS：元数据、播放状态、进度、`mpris:artUrl` 封面；歌词匹配逻辑不变 |
| `notification_tracker.py` | 读 `wpndatabase.db` | D-Bus Monitoring（`BecomeMonitor`）订阅 `org.freedesktop.Notifications.Notify`，直接读取结构化参数，走同一套品牌映射、隐私模式、屏蔽词 |
| `monitor.py` | `nvidia-smi` / PowerShell GPU 计数器 / `C:\` | `nvidia-smi`、AMD `/sys/class/drm/card*/device/gpu_busy_percent`、Intel 首选 DRM fdinfo 引擎忙占比，回退 `nvtop -s` JSON / `intel_gpu_top -J` / 频率估算；磁盘用 `/` |
| `scrcpy_manager.py` | 找 `adb.exe` / `scrcpy.exe` | 找 `adb` / `scrcpy`，并回退到 `PATH` |
| `main.py` | `CreateMutexW` 单实例 | `flock` 锁文件 |
| `config_store.py` | 默认"任务管理"是 `ctrl+shift+esc` | Linux 默认改为启动 `plasma-systemmonitor`（找不到时自动换 `gnome-system-monitor` / `ksysguard` / `qps`） |
| `static/index.html` | "Windows 开机自启"等文案 | 改为通用文案 |

## 已验证

在本机（KDE Plasma / X11 + PipeWire + D-Bus）实际跑过：

- 启动、托盘（AppIndicator）、单实例锁、`/api/*` 与 `/ws` 全部正常
- 音量读取/设置（`wpctl`）
- XTEST 快捷键发送
- 前台窗口检测（用 zenity 窗口实测拿到进程名与标题）
- 应用列表（X11 窗口 + 226 个 `.desktop`）
- 图标提取（chromium.svg → 96×96 PNG）
- 通知监听（`notify-send` → `/api/notifications/recent` 能读到）
- MPRIS（自建 mock player：元数据/播放状态/进度/封面、`PlayPause` 控制）
- 自启文件写入/删除（用临时 HOME 测试，未动真实 `~/.config/autostart`）

## 已知限制

- **Wayland 支持范围**：Linux 默认走 Wayland 路径——输入用 `uinput` 虚拟键盘（内核级，不依赖 XWayland）。窗口能力按合成器分 backend：
  - **KDE Plasma / KWin**：KWin D-Bus 脚本桥，列表 + 前台 + 聚焦
  - **GNOME / Mutter**：`org.gnome.Shell.Introspect`，列表 + 前台（只读；聚焦需要 GNOME Shell 扩展）
  - **Sway / Hyprland**：分别通过 `swaymsg` / `hyprctl`，列表 + 前台 + 聚焦
  - **其他 / X11**：回退 X11 EWMH（仅 XWayland 应用）
- **MPRIS 依赖播放器实现**：Chromium/Electron 类（如 Spotify、网易云 Linux 版）支持；mpv 需要 `mpv-mpris` 插件；VLC 自带。
- **通知监听是 D-Bus Monitoring**：需要通过 session bus 的监控授权；部分沙箱化应用或关闭总线的桌面可能抓不到。已不再依赖 `dbus-monitor` 子进程和文本解析。
- **`scrcpy` 需自行安装**：发行版包或官方 Linux release，放到 `pc/tools/scrcpy/` 或 `PATH`。
- **未做**：Wayland 原生输入注入、`playerctl` 风格进度插值（当前直接读 MPRIS `Position`，播放中每 1 秒刷新）、Linux 打包脚本（`build_pc.ps1` 是 Windows 专用，Linux 下可用 `--no-tray` 直接跑源码）。


## v2 修复记录

- 媒体控制无 MPRIS 播放器时返回明确提示，不再抛 `不支持的按键名称`（回退到 `XF86Audio*` 媒体键）
- 媒体应用名优先读取 MPRIS root 接口的 `Identity`，Electron 播放器不再显示成 `Chromium`（例如 Folia 显示为 Folia）
- 通知监听：已从 `dbus-monitor` 文本解析改为 D-Bus Monitoring 结构化参数（v3）
- 自启 `Exec=` 保留 venv 解释器路径（不再 `resolve()` 到系统 Python）
- 启动目录走 `xdg-open`，不再尝试直接执行目录
- X11 可用但无窗口时应用列表返回空，不再退化成全部系统进程
- `pystray` 延迟导入，无头环境 `--no-tray` 可用
- X11 顶层窗口 / 图标反查支持 `Exec=env ...` 与带引号路径
- GPU 用 `glob` 枚举所有 `card*`
- 前端去掉 `wt.exe` / `calc.exe` / `C:\` 等 Windows 占位符
- 安全：`/api/*` 与 `/ws` 加中间件 —— 跨源 Origin 直接 403、写接口要求 `application/json`、非回环来源要求 `X-DroidDeck-Token`（启动时自动生成）；控制台自动带上 token
- `requirements.txt` 改为平台标记（Windows-only / Linux-only 分开）

## 跨平台架构（v3）

平台相关代码已全部收进 `pc/platforms/`，业务模块（`actions.py`、`window_watcher.py`、`icon_helper.py`、`media_tracker.py`、`notification_tracker.py`、`main.py` 等）只调用统一接口：

```
pc/platforms/
├── __init__.py          # 根据 sys.platform 选择 backend
├── common.py            # 封面处理、icons 目录、通用 run
├── win32.py             # 完整 Windows 实现（WinRT / pycaw / SendInput / SHGetFileInfo）
└── linux/
    ├── session.py       # wayland / x11 / headless 探测
    ├── input_wayland.py # uinput 虚拟键盘（Wayland 主路径）
    ├── input_events.py  # evdev 只读监听鼠标左键点击（自动切页触发）
    ├── input_x11.py     # XTEST（X11 兼容）
    ├── wayland_kwin.py  # KWin D-Bus 脚本桥：窗口快照、聚焦
    ├── windows_x11.py   # EWMH 窗口列表/前台/聚焦（X11 兼容）
    ├── windows_gnome.py # GNOME org.gnome.Shell.Introspect（只读）
    ├── windows_wlroots.py# Sway / Hyprland IPC
    ├── windows_wayland.py# 按会话选择 KWin / GNOME / wlroots / X11
    ├── audio.py         # wpctl / pactl
    ├── media.py         # MPRIS
    ├── notifications.py # D-Bus Monitoring (BecomeMonitor) 订阅 Notify
    ├── icons.py         # XDG Icon Theme
    ├── autostart.py     # XDG autostart
    ├── monitor.py       # GPU sysfs / nvidia-smi
    ├── instance.py      # flock 单实例
    └── desktop.py       # .desktop 应用、启动、锁屏/睡眠
```

**业务模块**现在只是薄封装：`actions.py` 只负责动作分发，`window_watcher.py` / `icon_helper.py` / `autostart.py` 只剩转发，`media_tracker.py` 只保留歌词/时间轴逻辑，`notification_tracker.py` 只保留品牌映射与隐私过滤。Windows 与 Linux 的行为分别由两个 backend 实现，互不影响。

### Wayland 具体做法

- **输入**：`evdev.UInput` 创建虚拟键盘（`DroidDeck Virtual Keyboard`），通过 `/dev/uinput` 注入按键。不依赖 XWayland，KWin 和 wlroots 都能收到。
- **前台窗口 / 窗口列表**：加载持久 KWin 脚本（`~/.cache/droiddeck/kwin_bridge.js`），通过 `callDBus` 把 `workspace.windowList()` 与 `workspace.activeWindow` 推送到应用内的 D-Bus 服务（`org.droiddeck.LX04`）。
- **聚焦窗口**：临时加载一个 KWin 脚本，设置 `workspace.activeWindow`，随后卸载。
- **音量 / 媒体 / 通知**：仍然是 PipeWire/PulseAudio、MPRIS、D-Bus 监听，与 Wayland/X11 无关。

### 验证环境

- KDE Plasma 6 Wayland（无 `DISPLAY`、`XDG_SESSION_TYPE=wayland`）：托盘、uinput 输入、KWin 窗口快照、聚焦窗口、MPRIS、通知、图标均实测通过。
- X11 会话语义用 `XDG_SESSION_TYPE=x11` + `DISPLAY` 验证了 backend 选择与输入路径。
- Windows 侧代码已整理到 `platforms/win32.py`，行为与原 Windows 版保持一致（本机无 Windows，未实跑，仅语法检查）。

## 无头（headless）模式

`platforms/linux/session.py` 在 `DISPLAY`、`WAYLAND_DISPLAY` 都不存在时判定为 `headless`，此时：

- 不加载 KWin 脚本、不启动 D-Bus 通知监听线程
- `main.py` 跳过托盘，即使没带 `--no-tray` 也以无托盘方式运行
- `GET /api/info` 返回：
  - `session: "headless"`
  - `capabilities: { input:false, windows:false, media:false, notifications:false, audio:true, tray:false }`
- 前端在顶部显示 **无头模式** 胶囊和提示条，并自动置灰依赖输入/窗口/通知的按钮（测试动作、通知开关、自动切页绑定等）

其余能力（HTTP/WS 控制台、设备面板推送、CPU/内存/磁盘监控、天气、AI 余额、ADB/scrcpy）仍可正常工作。


## GPU 监控支持

`platforms/linux/monitor.py` 的 `gpu_percent()` 依次尝试：

1. `nvidia-smi`（NVIDIA 独立显卡）
2. `/sys/class/drm/card*/device/gpu_busy_percent`（AMD amdgpu）
3. **Intel GPU PMU（KDE `ksystemstats_xe_helper` / `ksystemstats_intel_helper`）**（首选）：
   以常驻子进程调用带 `CAP_PERFMON` 的 KDE helper，解析 `Render|N` 作为全卡渲染引擎忙碌率，
   与 KDE 系统监视器的 GPU 用量一致。后台线程自动重启 helper，退出时清理。
   早先的 fdinfo 方案读不到 `kwin_wayland`（non-dumpable）的 DRM 计数器，会漏算合成器，空载偏低约 8 个百分点。
4. **DRM fdinfo 引擎忙占比**（无 KDE helper 时的回退）：
   读取 `/proc/*/fdinfo/*` 中的 `drm-cycles-*` / `drm-total-cycles-*`（xe、i915、amdgpu 都提供），
   对每个 DRM client 计算 Δbusy / Δtotal，再按引擎累加各 client 的占比，取最忙引擎。
   同一 client 的多个 fd 会重复上报同一组计数，按 client-id 去重只取最大样本。
5. `nvtop -s` JSON 快照的 `gpu_util`（支持 Xe/Arc；同样不含合成器）
6. `intel_gpu_top -J`（intel-gpu-tools，部分系统需要 root/CAP_PERFMON）
7. 最后兜底：Xe（`tile*/gt*/freq*/act_freq`）或 i915 频率估算（近似值，不推荐）

多 GPU 时取各来源最大值。GPU 采样间隔 1.5 秒（切换负载后读数滞后明显）。

> 验证方式：`vkmark --run-forever` 满载时 `/api/metrics` 的 `gpu_percent` 与 `ksystemstats_xe_helper` 的 Render、KDE 系统监视器同步到 80% 以上；Folia 播放音乐时约 30%。


## 窗口 backend 选择顺序

`platforms/linux/windows_wayland.py` 在 Wayland 会话下按以下顺序探测并缓存结果：

1. KWin（`org.kde.KWin` 在 session bus）→ `window_backend = "kwin"`
2. GNOME（`org.gnome.Shell` + `org.gnome.Shell.Introspect.GetWindows`）→ `"gnome"`
3. Sway（`SWAYSOCK` + `swaymsg`）或 Hyprland（`HYPRLAND_INSTANCE_SIGNATURE` + `hyprctl`）→ `"sway"` / `"hyprland"`
4. 有 `DISPLAY` 时回退 X11 → `"x11"`
5. 否则 `"none"`

`/api/info` 的 `capabilities` 现在额外包含 `focus`（能否激活已有窗口）和 `window_backend`。


## 配对令牌（LAN 认证）

非本机访问 `/api/*` 与 `/ws` 必须提供 `X-DroidDeck-Token`（或 `?token=`），loopback 豁免。`server.require_token`（默认开启）控制是否强制校验：关闭后局域网内任何设备无需令牌即可连接——控制台「服务与面板设置」里有开关。

安卓端按 **主机名记忆令牌**：`host:port` → token 存在独立的 `lx04deck_tokens` 偏好文件。连接成功过的电脑（`saveAndConnect` 携带非空 token）会按主机记录；下次冷启动连同一台电脑时自动取用对应令牌，多台电脑（不同 IP/主机名）各自持各自的 token，不再互相覆盖。手动填写的 token 仍然优先。

PC 端启动时会在 `config.json` 的 `server.token` 自动生成 32 字节随机令牌；非回环来源访问 `/api/*` 和 `/ws` 必须带：

- HTTP：`X-DroidDeck-Token: <token>` 或 `?token=<token>`
- WebSocket：握手请求头 `X-DroidDeck-Token: <token>`

控制台「连接与设置」里新增 **设备配对令牌** 一栏：显示当前令牌、一键复制、重新生成。

Android 端：

- `SimpleWebSocket` 构造函数支持传入 token，握手时加 `X-DroidDeck-Token` 头
- `MainActivity` 的「连接电脑」对话框新增令牌输入框，与 host/port 一起保存到 SharedPreferences
- 收到 401 时不再无限重连，而是提示「需要配对令牌 · 点右上角『连』重新连接」
- USB 有线直连（`127.0.0.1`）属于回环来源，令牌可留空

## 本地 Android SDK / 构建 APK（不污染系统）

工具链全部装在仓库内的 `.android-sdk/`（已被 `.gitignore` 忽略），不动系统目录、不装 pacman 包、不改全局 PATH：

```
.android-sdk/
├── jdk-17.0.21.1+2/     # Temurin JDK 17（解压自官方 tarball）
├── cmdline-tools/       # Android command-line tools
└── sdk/                 # platform-tools + platforms/android-34 + build-tools/35.0.0
```

构建：

```bash
cd android
export JAVA_HOME="$PWD/../.android-sdk/jdk-17.0.21.1+2"
export ANDROID_SDK_ROOT="$PWD/../.android-sdk/sdk"
./build_apk.sh
```

产物：`dist/DroidDeck.apk`（约 85 KB，含 `X-DroidDeck-Token` 握手支持）。

重新下载工具链（换机器时）：

```bash
mkdir -p .android-sdk && cd .android-sdk
curl -L -o jdk17.tar.gz "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse"
tar xzf jdk17.tar.gz
curl -L -o cmdline.zip "https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip"
unzip -q cmdline.zip
yes | ./cmdline-tools/bin/sdkmanager --sdk_root="$PWD/sdk" --licenses
yes | ./cmdline-tools/bin/sdkmanager --sdk_root="$PWD/sdk" "platform-tools" "platforms;android-34" "build-tools;35.0.0"
```

说明：`sdkmanager` 会在 `~/.android/cache/` 写包索引缓存（约 3.7MB），这是 SDK 工具的默认行为；可用 `ANDROID_USER_HOME=.android-sdk/home` 重定向。系统里没有安装任何 JDK / Android 包。

### 安卓端原生应用启动器

设备端内置原生应用启动器（`PackageManager` 驱动）。**未连接电脑时显示 3 个本地页面**（主页 / 工具 / 系统，本地 seed 配置）：主页是媒体卡 + 时钟 + 连接电脑磁贴 + 应用入口；工具页有翻页时钟/夜间模式/亮度；系统页有熄屏/音量滑块/最近任务/返回键/Home键。本地磁贴全部离线可用（翻页时钟、夜间模式、亮度走应用内逻辑；熄屏/系统键经 root helper 白名单命令执行），「连接电脑」磁贴点击直接弹出连接对话框。连接电脑后由服务器配置覆盖本地页面。


- **顶栏「应用」按钮**：打开全屏应用抽屉（5 列网格、图标 + 名称，按名称排序，1 分钟缓存），点击图标直接 `startActivity` 启动对应应用；「‹ 返回」或左右滑页退出。
- **`app_launcher` 卡片**：新增组件类型。`app_package` 为空时点击打开应用抽屉；填了包名则直接启动该应用。控制台组件属性面板会拉取设备端已装应用下拉选择（`/api/device/apps`，设备离线时回退 ADB `query-activities`）。
- **设备应用清单**：应用在 `hello` 握手里附带 `apps` 列表（包名/Activity/标签），服务端聚合并去重后供控制台使用。
- **隐藏系统应用**：`EXTRA_HIDDEN_APPS` 登记没有 LAUNCHER 入口的应用。当前两条：`com.xiaomi.micolauncher/.module.miot.MiotMainActivity`（**米家**，LX04 壳内的设备面板，显示温湿度/设备列表——这才是真正可用的米家界面）和 `com.xiaomi.smarthome/...MIUI10CardActivity`（米家(系统)，触屏上提示不支持操作，仅作后备）。设备端直接 `startActivity` 会被「not exported」拒绝。绕过链路：LX04 是 userdebug 固件（adbd 常驻 root），PC 端在设备连接时自动往 `/data/local/tmp/droiddeck_helper.sh` 推一个 root helper 守护进程（监听 127.0.0.1:18199，收到 `包名|Activity` 就以 root 身份 `am start`）。设备端点「米家」时优先连本地 helper 启动——**不依赖 PC 在线**；helper 不在时回退到 startActivity，再不行才走 PC 中继。设备重启后 PC 一连上就会自动重装 helper。手动装：`POST /api/device/helper`。
**启动优化**：隐藏应用（米家）的启动走异步 fire-and-forget（不等 helper 回包），点击后立即关闭抽屉显示「正在启动 · 米家」反馈，米家页面约 1.5 秒覆盖（原 3 秒，瓶颈在 Miot 页面自身加载）。
**Home 手势守护**：MicoLauncher（系统壳）在底部上划手势时会 `force stop` DroidDeck 并抢占前台（日志实锤 `MICO.ActivityUtil: force stop package com.lx04deck.app`）。helper 内置守护循环：以 100ms 间隔用 `pidof` 监测进程存活（避免昂贵的 dumpsys 轮询），发现进程被杀立即冷启动拉回——实测恢复耗时 ~1.1-1.4s，其中 ~0.9s 是应用自身冷启动的硬件下限。守护**只按进程存活判断、不看前台归属**：打开米家等应用时 DroidDeck 进程仍活着，不会被守护循环顶掉（最早版本按前台判断，打开米家会被顶回，1.1.6 优化时顺带修复）。**让位模式（guard=2）**：启动第三方应用（抽屉/卡片）时写 `guard=2` 并 `finishAffinity` 彻底退出——第三方运行期间 DroidDeck 不占任何资源；helper 检测到第三方退出（前台回到桌面壳）自动写回 `guard=1` 并冷启动 DroidDeck（实测米家退出后 ~2.5s 自动回仪表盘）。「退出」按钮写 `guard=0` 彻底退出且不自动重启（Home 角色不受影响，再按 Home 冷启动 ~1 秒回到仪表盘）。回到前台时守护写回 1。注意：彻底退出后按 Home 可能弹出"选择主屏幕应用"，选 DroidDeck + 始终即可（系统偶发丢失默认偏好）。米家条目（设备抽屉与 `app_launcher` 卡片）使用从 `MicoLauncher.apk` 提取的 `icon_app_miot` 图标（APK 内打包 `ic_mijia.png`，透明底原图重采样，Web 端通过 `/api/device/app-icon/<包名>` 提供，且被 `device_app_icons_pinned` 钉住不被自动刷新覆盖），不再显示通用四宫格。1.0.8 修复：卡片图标逻辑里 bundled 分支是死代码（`bundledCard != null` 时直接掉进 else 渲染四宫格），已修正；卡片图标 dp(56)、抽屉图标 dp(60)。
- **网页端真图标**：`POST /api/device/apps/icons` 会从设备拉取 APK 并提取 `ic_launcher`（最高密度 PNG，排除通知图标）缓存到本地图标库，`GET /api/device/app-icon/<包名>` 提供；控制台 `app_launcher` 磁贴与抽屉预览会自动使用真图标，失败回退通用四宫格。
- **当作系统桌面（可选）**：APK 的 `MainActivity` 带 `HOME` category（intent-filter priority=1、`stateNotNeeded`），完整的系统桌面能力。**离线界面就是连接后的仪表盘**：服务器下发的 deck 配置持久化到本地（`deck_json`），冷启动/掉线时先恢复并渲染上次的页面（`restorePersistedConfig` → `renderCurrentView`），标题栏提示连接状态；仅当从未连接过时才显示一页本地兜底（媒体卡+时钟+连接电脑磁贴+应用入口，「连接电脑」点击直接弹连接对话框）。熄屏等系统键经 root helper 白名单命令执行（`__shell__|` 协议，仅允许 4 条固定命令）。

- **设为/恢复桌面**：`POST /api/device/home`（`{"enabled": true/false}`）走 `cmd package set-home-activity`；恢复时用 `query-activities` 枚举所有 Home 候选（`resolve-activity` 只返回当前首选），优先选 MicoLauncher。`GET /api/device/home` 查询当前默认桌面与是否为 DroidDeck。
- **Home 键行为**：按 Home 直接进 DroidDeck 仪表盘（singleTask 复用已有实例）；`onNewIntent` 退出抽屉/全屏层。
- **BACK 键行为**（Home 应用不能被 BACK 杀掉）：抽屉/全屏/文件夹 → 逐层返回；非首页 → 回第一页；已在主仪表盘 → 吞掉 BACK 不退出。
- **持久性**：`set-home-activity` 写入系统设置，设备重启后依然生效；home 应用崩溃由系统自动重启。
- **控制台**：「已连接的 Android / ADB 设备」面板新增「📺 设备系统桌面」区块，一键设为/恢复，实时显示当前默认桌面。
- **锁定模式（kiosk）**：控制台同一区块的「🔒 锁定模式」开关（`server.kiosk_mode`），通过 WS `init`/`config` 的 `kiosk` 字段同步到设备。开启后设备顶栏显示「退出」胶囊：点击弹出确认框，确认后 `moveTaskToBack` 回到系统桌面（进程与 Home 角色保留，再按 Home 直接回仪表盘）；BACK 键任何情况下都不会退出应用。关闭开关则隐藏「退出」。默认关闭。kiosk 标志在 `init` 与全部 `config` 广播中下发，设备被守护循环冷启动拉回后也会正确显示「退出」。

### 单实例

`AndroidManifest.xml` 的 `MainActivity` 设置为 `launchMode="singleTask"`：
- 重复执行 `am start -n com.lx04deck.app/.MainActivity`（PC 端「唤醒并启动」、投屏、任务栏入口）只会把已有任务提到前台，不再压入第二个 `MainActivity`，`dumpsys activity` 里 `Hist` 始终只有 1 条；
- `hello` 消息额外带 `instance`（进程内随机 8 位标签）。服务端遇到同一 `remote` + 同一 `instance` 的新连接时，会主动关掉旧 socket（关闭码 `4001 superseded`），避免旧进程/旧连接留下僵尸客户端；
- 端上 `connectToHost` 维护 `wsGen` 世代号，旧 socket 的 `onOpen/onMessage/onClose` 回调一律丢弃，不会把新连接状态改坏；
- `onDestroy` 先递增世代再关闭 socket，退出时不会触发「3 秒后重连」。


## 自动切页（auto switch）

`server.py` 的 `_window_loop`（每 0.45s）读取前台应用后：

1. **媒体自动全屏**：同样只在用户点击鼠标时判定——点击时前台进程命中 `server.media_auto_apps` → 广播 `client_action: fullscreen_media`；点击时前台换成其他软件 → 广播 `exit_fullscreen`。
2. **页面绑定**：遍历 `deck.pages[].bind_apps`，匹配规则为规范化后的名称相等，或按 `-` `_` `.` 空格边界前缀匹配（如 `folia` 可匹配 `folia-major`），忽略大小写、路径、`.exe` / `.desktop` 后缀。
   **只有点击到绑定了页面的软件才下发 `switch_page`**（`platforms/linux/input_events.py` 用 evdev 只读监听鼠标左键，不 grab 设备）。点击发生时先等 0.12 秒让合成器完成焦点切换，再取当前前台应用：它命中某个页面的 `bind_apps` 就切到该页。
   点击**未绑定**的软件（Chromium、终端等）、任务栏、托盘、桌面、DroidDeck 自己时，设备**保持当前页面不动**，不再回落到第一页。
   点击点还会校对指针是否真的落在当前前台窗口的 `frameGeometry` 内（KWin 桥每 0.45s 随窗口快照一起推送 `cursorPos`，另带 80ms 节流的 `UpdateCursor`）。点任务栏图标、窗口最小化按钮、标题栏之外区域时，虽然焦点会顺带切换到被露出的窗口，但指针不在该窗口矩形内，因此**不会**触发切页——例如浏览器全屏、Folia 在它后面时，点浏览器的最小化按钮露出 Folia，页面不会自动跳到 Folia 的绑定页。
   窗口只是被显示、恢复、通过 API 呼出而没有点击时**不会**切页；应用一直保持前台且没有新点击时也不会覆盖手动翻页。
   媒体自动全屏（`server.media_auto_apps`）同样只在点击时判定：点击媒体软件 → `fullscreen_media`；点击其他软件时若正在自动全屏则 `exit_fullscreen`。
   新设备连接时不强制同步任何视图（页面与全屏媒体都保持设备当前状态），服务端也不再向新连接推送 `fullscreen_media`。
**注意**：默认配置的三个页面都没有 `bind_apps`，所以默认情况下自动切页不会触发；需要在控制台选中页面，在「⚡ 自动切页绑定」输入进程名，或从「+ 从运行中软件选择」下拉里选。

修复记录：自动切页的触发条件最终定为「物理鼠标左键点击」（`click_seq` 递增），且**只有命中绑定的点击才切页**。最新一处修复：判断改为「点击点落在当前前台窗口矩形内」，避免点浏览器最小化按钮/任务栏露出后面的 Folia 时被误判成点了 Folia。实测：仅聚焦/呼出 Folia 不切页；在 Folia 窗口内点击 → 切到绑定页；在未绑定 Chromium 点击 → 页面保持不变；点任务栏、最小化按钮 → 页面不变（即使焦点切到 Folia）；手动翻页后不点击则保持原页；空闲时不会重复切页。

页面标签上现在会显示绑定数量（如 `效率与媒体 · 1`），悬停可看绑定的进程名。

---

# 当前进度总览（2026-12-25）

> 交接细节见 [HANDOVER.md](HANDOVER.md)（设备恢复步骤、root helper 架构、已知问题收尾方案）。


## 已完成并验证的功能

| 模块 | 状态 | 说明 |
|---|---|---|
| Linux 移植（Wayland 优先） | ✅ | KWin 为主，GNOME/Sway/Hyprland/X11 有 backend；通知走 D-Bus Monitoring、媒体走 MPRIS、GPU 走 Intel fdinfo/AMD/nvidia；托盘、自启、flock 单实例 |
| 本地 Android 构建链 | ✅ | `.android-sdk/`（JDK 17 + SDK 34 + build-tools 35），`android/build_apk.sh` 一键出包，不污染系统 |
| 智能自动切页 | ✅ | 只在物理点击绑定软件时切页；点击落点须在前台窗口 `frameGeometry` 内（点最小化按钮露出 Folia 不误切） |
| 单实例 | ✅ | `launchMode=singleTask`；服务端按 `instance` 标签去重旧连接（关闭码 4001） |
| 令牌可选 + 按主机记忆 | ✅ | `server.require_token`（默认开）；安卓端 `lx04deck_tokens` 以 `host:port` 记忆各主机令牌 |
| 安卓原生应用启动器 | ✅ | 抽屉（PackageManager）+ `app_launcher` 卡片 + 控制台设备应用下拉；隐藏系统应用（米家）可启动 |
| 图标体系 | ✅ | 米家用 `MicoLauncher.apk` 的透明底青色 `icon_app_miot`（APK 内打包 `ic_mijia.png`，网页同源）；其他应用 ADB 提取 `ic_launcher` + 钉住机制防覆盖 |
| 系统桌面能力 | ✅ | 设为/恢复 Home（`set-home-activity`）、BACK 键按 Home 规范、锁定模式（顶栏「退出」胶囊 + 二次确认） |
| 离线界面 | ✅ | 不设独立离线页：服务器配置持久化到 `deck_json`，冷启动/掉线时恢复渲染上次的页面 |
| root helper 守护 | ✅ | 利用 LX04 的 userdebug 固件（adbd 常驻 root）：`guard=1` 抗杀（100ms pidof 检测，~1.1s 冷启动拉回）、`guard=0` 彻底退出 |
| 上划手势对抗 | ✅ | MicoLauncher 会 `force stop` DroidDeck（logcat 实锤 `MICO.ActivityUtil: force stop package`），root helper 接管复活 |
| 启动第三方后自动让位 | ⚠️ | 见下方「已知问题」 |

## 已知问题

### 让位模式（guard=2）不稳定 —— 未完成

需求是「启动第三方 app 时自动结束 DroidDeck，退出第三方后再重启」。当前实现链路：

1. 安卓端点第三方 → 写 `guard=2` + `allowed=<包名>` → 异步经 root helper `am start` 启动 → helper 回 OK 后延迟 1.5s `finishAffinity`
2. helper 的 `guard=2` 分支检测前台：等于 `allowed` 包名则不干预；回到桌面壳则写回 `guard=1` 并重启 DroidDeck

实际观察到的三个竞态：

- **app → helper socket 偶发失败**：helper 的 `nc -L` 串行处理连接，watcher 循环的 `dumpsys`（~500ms）会占住通道，导致启动请求超时。已在 `sendHelperCommandAsync` 加 3 次重试（间隔 300ms）。
- **TOP 回落到桌面壳的窗口**：`am start` 发出后、`finishAffinity` 生效前，前台任务可能短暂回到桌面壳 → watcher 立刻判定「第三方已退出」并把 DroidDeck 拉回。已在 helper 加宽限分支（TOP 为空或仍是 deck 自身时跳过），并增加「`allowed` 包进程仍存活则不恢复」的判断。
- **文件权限**：`/data/local/tmp` 属 `shell:shell 770`，app uid 无法新建文件 → `droiddeck_allowed` 写失败 → 让位状态丢失。已让 helper 启动时 `touch` 两个状态文件并 `chmod 666`。

即使如此，端到端仍不稳定（米家启动后 DroidDeck 有时会被抢回前台）。**建议**：若要稳定，让位模式应改为「第三方启动时 DroidDeck 保持后台运行」——无竞态、无额外权限，代价只是后台多占一点内存（退出时已用 `finishAffinity` 彻底释放，见下）。当前 `guard=2` 分支保留在 `android/droiddeck_helper.sh` 中，如需启用需再验证。

### 设备状态（写本文档时）

- `com.lx04deck.app` 已被卸载且重装卡住（`pm install` 会话不返回，`pm list packages` 查不到包），需重启设备或重启 package manager 恢复
- root helper watcher 已停止（`guard=0`）
- 恢复步骤：装回 APK → `nohup /data/local/tmp/droiddeck_helper.sh &` → 配对 token → 重新设为默认桌面

## 一键安装（推荐）

仓库根目录已提供 [setup.sh](setup.sh)：

```bash
./setup.sh                 # 只读检查系统依赖、venv、权限与桌面环境
./setup.sh --install       # 一键安装 PC 端（确认后执行 sudo 装包 / udev / 开机自启；可选 GNOME 扩展）
./setup.sh --with-device   # 在线 ADB 设备部署 APK（保留默认桌面）、守护脚本与 USB 反向通道
./setup.sh --all           # 等价于 --install --with-device
./setup.sh --udev          # 仅打印最小权限 /dev/uinput udev 规则
./setup.sh --systemd       # 安装并启用 systemd --user 用户服务
./setup.sh --yes           # 跳过交互确认提示
```

## 近期更新（2026-12-25 ~ 12-26）

- **多桌面支持**：除 KDE Plasma / KWin（已实测）与 X11 / Sway / Hyprland 外，新增 **GNOME Shell 45+ 窗口桥扩展骨架**（`pc/platforms/linux/gnome_extension/`）与 **Niri 后端骨架**（`pc/platforms/linux/windows_niri.py`）；注：GNOME/Sway/Hyprland/Niri 仅通过静态与语法检查，未在对应合成器实测。
- **D-Bus 与线程安全**：`wayland_kwin.py` 改用 `Gio.DBusConnection` + 独立 `GLib.MainContext` 线程（不再争抢默认 `MainContext`）；`media.py` 与 `windows_gnome.py` 为 `dbus.SessionBus()` 调用与封面缓存加锁；`notifications.py` 改用 `GLib.idle_add(quit)` 且不再跨线程关闭连接。
- **守护脚本与安全**：`android/droiddeck_helper.sh` 采用 PID 单例锁、`NC_PID` 清理、严格 `pkg`/`act` 校验（兼容 Android 8.1 `mksh`）、事件驱动 `logcat` 拦截底部上划，并移除已废弃的 `guard=2` 分支；PC 端与 WebUI 同步完成 DNS Rebinding/CSRF/路径穿越/XSS/原子配置写入等修复。
- **Windows 兼容对齐**：`pc/platforms/win32.py` 补齐物理点击检测接口（修复自动切页与媒体全屏覆盖），`pc/build_pc.ps1` 补齐 `droiddeck_helper.sh` 资源与延迟导入配置。
- **离线与媒体体验**：离线整分对齐时钟、离线音量读取 `STREAM_MUSIC`、动态天气图标与空状态清理、电脑/本机双源媒体控制、WebUI `Agent API` 列表防抖。

## 尚未开始的项目

1. **跨环境实机验证**：Windows 10/11、GNOME Wayland、Sway、Hyprland、Niri
2. **Android 14+ 兼容**：`HomeGuardService` 补充 `foregroundServiceType`

## 环境速查

```bash
# 服务端（Wayland 环境）
cd pc && .venv/bin/python main.py --no-browser --no-tray

# 设备端
export ANDROID_ADB_SERVER_PORT=15037
adb -s 21065/C0VN50957 shell am start -n com.lx04deck.app/.MainActivity

# 设备上的 root helper（守护 + 启动代理）
adb -s 21065/C0VN50957 push android/droiddeck_helper.sh /data/local/tmp/
adb -s 21065/C0VN50957 shell "chmod 755 /data/local/tmp/droiddeck_helper.sh && nohup /data/local/tmp/droiddeck_helper.sh &"

# 构建 APK
cd android && JAVA_HOME="$PWD/../.android-sdk/jdk-17.0.21.1+2" ANDROID_SDK_ROOT="$PWD/../.android-sdk/sdk" ./build_apk.sh
```

## 关键设计备忘

- **守护只看进程存活，不看前台归属**：只在 DroidDeck 进程死亡时才拉回，因此打开米家等应用不会被顶掉（最早按前台判断会抢界面，1.1.6 优化时已修）
- **点击判定**：物理鼠标左键（evdev 只读监听）+ 落点必须在前台窗口矩形内
- **令牌**：非本机访问 `/api/*` 与 `/ws` 必须带 `X-DroidDeck-Token`（或 `?token=`）；loopback 豁免
- **系统桌面**：`set-home-activity` 持久生效；彻底退出（`finishAffinity`）后按 Home 可能弹「选择主屏幕应用」，选 DroidDeck + 始终
