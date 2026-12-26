# DroidDeck-LX04-X

> **跨平台（Linux + Windows）的小米小爱触屏音箱 LX04 副屏控制台增强版** —— 在原版 [`DroidDeck-LX04`](https://github.com/EtherealX2/DroidDeck-LX04) 基础上完成 Linux 移植、离线模式、电脑/本机双源媒体控制、后台常驻与手势拦截、一键安装、安全加固及自动化测试。

[![Platform](https://img.shields.io/badge/Platform-Linux%20%2B%20Windows%20%2B%20LX04-0A84FF?style=flat-square)](#平台兼容矩阵)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(~145KB%20Native%20APK)-34C759?style=flat-square)](#安装与使用)
[![CI](https://img.shields.io/github/actions/workflow/status/xiahaor/DroidDeck-LX04-X/ci.yml?label=CI&style=flat-square)](https://github.com/xiahaor/DroidDeck-LX04-X/actions)
[![License](https://img.shields.io/badge/License-MIT-F59E0B?style=flat-square)](LICENSE)

`DroidDeck-LX04-X` 面向 **小米小爱触屏音箱（LX04，4 英寸 `800×480` 横屏）**：PC 端提供 Python + aiohttp 服务与网页控制台（DroidDeck Studio），音箱端为 **约 145 KB 纯原生 Java APK**（零 WebView，内存优化后冷启动实测 `28.9 MB` PSS）。

> [!IMPORTANT]
> - **强制前提**：设备必须已刷入 **`userdebug` 固件**（`adbd` 具备 root 权限，即 `uid=0`）。`droiddeck_helper.sh` 依赖 root 权限完成未导出系统应用启动（如米家）、`MicoLauncher` 底部上划拦截、进程守护及离线熄屏/导航键；`./setup.sh --with-device` 会在部署前强制校验。
> - 本项目为独立第三方安卓 App，不修改系统固件；可随时正常退出或卸载。

---

## 相对原版（DroidDeck-LX04）的主要增强

- **Linux 完整移植 & 无头服务器原生支持（`pc/platforms/`）**：支持桌面环境（PipeWire/PulseAudio 音量、MPRIS 媒体与歌词、`uinput`/XTEST 快捷键、D-Bus `BecomeMonitor` 通知、GPU/系统监控、`.desktop` 启动与图标提取、单实例锁）以及**无图形界面（Headless）服务器模式**——自动降级不可用桌面能力，把 LX04 变成轻量级服务器监控副屏。
- **一键安装脚本（[`setup.sh`](setup.sh)）**：自动识别发行版（Arch/EndeavourOS、Ubuntu/Debian、Fedora）、会话（Wayland/X11/Headless）与桌面环境；交互确认后安装系统包、`pc/.venv`、GNOME 扩展、最小权限 `/dev/uinput` udev 规则、开机自启 / `systemd --user` 服务，并支持 `--with-device` 部署 APK 与守护脚本。
- **LX04 离线模式完善**：**无需连接电脑即可离线启动本地安卓应用（含米家等未导出系统界面，经本机 root helper 代理）**；内置极简本机 ADB 自举（`LocalAdbBootstrap`，通过 `127.0.0.1:5555`），**音箱离线重启后无需 PC 即可自行拉起 `droiddeck_helper.sh`**；持久化 `kiosk_mode` / 天气 / AI 余额 / 音量；离线整分对齐时钟（含翻页时钟）；离线 25 分钟番茄钟；离线音量直接读 `AudioManager.STREAM_MUSIC`；离线静音适配 LX04 `[1..20]` 音量范围且兼容标准安卓设备；离线熄屏与导航键。
- **电脑 + 本机双源媒体控制（小爱同源封面 + 官方双语歌词 + 预缓存）**：只读接入 `MicoLauncher` 的 `IMicoRemoteService`（零抢占 SystemUI 回调），授权 `READ_EXTERNAL_STORAGE` 直读小爱本地 `audio_info_cache`（增量内存索引）获取精确 `cpID`（`musicid`）、封面与时长；直调 **QQ 音乐官方 `musicu.fcg`（`GetPlayLyricInfo`）** 一次拿齐 **`0ms` 误差**原文与官方中文翻译（支持两行显示与歌名跑马灯），自动降采样 `R300x300` 封面并**后台静默预缓存最近 3 首新歌**至 **5MB LRU 磁盘缓存**（已预缓存切歌 `1ms` 秒出，断线/空元数据自动清旧快照）；经 `droiddeck_helper.sh` 读取 `AudioFlinger` 硬件帧计数（`audiopos`，`2.5s` 超时）并持久化播放进度，**冷启动/重启 `0ms` 恢复当前句（误差 `<100ms`）**；仪表盘与 4 套全屏皮肤均提供大号「电脑 / 本机」切换按钮，支持边缘触发自动切换（双播时优先电脑）及智慧音量路由（一直显示「电脑 / 本机」切换胶囊，双播优先电脑，在线空闲切换不回弹）。
- **后台常驻、弹性动画与零泄漏守护**：采用方案 A 后台保活（退出时真释放进程），搭配单实例 [`android/droiddeck_helper.sh`](android/droiddeck_helper.sh) 与事件驱动 `logcat` 监听（`~0%` CPU）拦截 `MicoLauncher` 底部上划及崩溃重启后弹出的 `LockScreenActivity`（仅亮屏且 `guard=1` 时拉回，毫秒级 `1.5s` 防抖避免重复 `am start`）；应用端区分 `launchedExternalApp` 与 `userExit` 避免与米家/系统设置抢焦点；改用 `toybox nc -l` 循环回收彻底消除僵尸进程，重启用 `SIGTERM` 平滑回收并自动同步脚本 MD5，拆分独立 `18200` 回退端口；**应用启动台（`应用`）同步全屏黑胶同款弹性缩放动画**（按点击控件中心展开/收起）。
- **局域网免 Token 与连接重设计**：支持 `trust_lan`（家庭局域网免填 Token，可选关闭）、广播主机名、USB 有线直连自动建立 `adb reverse`（规避 ADB 37 双连接 bug）。
- **安全加固 & 自动化测试**：修复 DNS Rebinding / 跨端口 CSRF / `Content-Type` 校验、ADB 参数注入与路径穿越、WebUI XSS 转义、root helper 参数校验（兼容 Android 8.1 `mksh`）、`ConfigStore` 原子写入（`0600`）与损坏备份；修复 GTK/GLib 默认 `MainContext` 冲突导致的 200% CPU 与图标提取死锁；新增 `tests/test_smoke.py`（20 项单测）和 Ubuntu + Windows GitHub Actions CI。
- **Windows 端兼容对齐**：补齐 `win32.py` 物理鼠标点击检测（修复自动切页与媒体全屏覆盖），修复 `build_pc.ps1` 打包 `droiddeck_helper.sh` 与延迟导入配置。

---

## 平台兼容矩阵

| 环境 | 状态 | 说明 |
|---|---|---|
| **Linux · KDE Plasma Wayland** | ✅ 已实测 | 全功能（`Gio` + 独立 `GLib.MainContext` KWin 窗口桥、边缘触发自动切页、MPRIS、通知、音量、托盘 `0%` 空载 CPU） |
| **Linux · Headless 无头服务器** | ✅ 已实测 | **Ubuntu 26.04.1 LTS / AMD Ryzen 5 PRO 4650U + Radeon Vega** 实测通过：`./setup.sh --install --yes --systemd` 一键装通（41s 零报错），CPU 压测与 `psutil` 完全一致（`35.3%` vs `35.3%`），AMD GPU 直读 `gpu_busy_percent`（空载 `0%` 与 VAAPI 4K 编码负载 `30%` vs `30%` 均核验一致），LX04 直连与 Nginx 反代正常 |
| **Android · LX04 (Android 8.1)** | ✅ 已实测 | 仪表盘、离线模式、米家/系统应用与上划回跳、双源媒体、USB 直连、单实例 helper（`28.9 MB` PSS） |
| **Windows 10/11** | ⚠️ 代码就绪，未实机测 | `win32.py` 与 `linux` 接口已 100% 对齐，已补点击切页与打包修复（CI 已通过） |
| **Linux · X11 / Sway / Hyprland / Niri** | ⚠️ 代码就绪，未实机测 | 后端已实现并通过语法检查 |
| **Linux · GNOME Wayland** | ⚠️ 扩展骨架就绪，未实机测 | 见 `pc/platforms/linux/gnome_extension/README.md` |
| **macOS** | ❌ 暂不支持 | `pc/platforms/__init__.py` 仅支持 `win32` 与 `linux` |

---

## 安装与使用

### Linux（推荐一键脚本）

```bash
./setup.sh                 # 只读检查系统依赖、venv、权限与桌面环境
./setup.sh --install       # 一键安装 PC 端（交互确认后装系统包 / udev / 开机自启；按需复制 GNOME 扩展）
./setup.sh --with-device   # 在线 ADB 设备装 APK（保留默认桌面）、推单实例 helper、自动建 USB 反向通道
./setup.sh --all           # 等价于 --install --with-device
./setup.sh --udev          # 打印最小权限 /dev/uinput udev 规则
./setup.sh --systemd       # 安装并启用 systemd --user 用户服务
./setup.sh --yes           # 跳过交互确认提示
```

启动 PC 端：

```bash
cd pc && .venv/bin/python main.py
```

控制台地址：`http://127.0.0.1:18191`（同局域网设备打开 `http://<本机IP>:18191`）。常用参数：`--no-browser`、`--no-tray`。

> **GNOME Wayland**：安装脚本复制扩展后，注销重新登录并执行：
> `gnome-extensions enable droiddeck-window-bridge@droiddeck.local`

### 无头服务器部署（Headless 监控模式）

在没有图形界面的 Ubuntu / Debian / Arch 服务器上，同样可以用一条命令部署并由 `systemd --user` 守护：

```bash
./setup.sh --install --yes --systemd
systemctl --user start droiddeck
journalctl --user -u droiddeck -f
```

- 检测到无 `DISPLAY` / `WAYLAND_DISPLAY` 时，会自动以 `session: "headless"` 启动并关闭托盘、窗口检测、快捷键与桌面通知，仅保留 **CPU / 内存 / 磁盘 / GPU / 网速监控、天气、番茄钟、AI 用量与 WebUI 管理**。
- **AMD 核显/独显**：直接读取 `/sys/class/drm/card*/device/gpu_busy_percent`（已在 Ryzen 5 PRO 4650U + Vega 上核验空载与 4/12 核 CPU 压测）。
- **反向代理提示**：若通过 Nginx 对内网反代（需支持 WebSocket 升级），请务必传 `proxy_set_header Host $http_host;` 以兼容服务端的 `Origin` 校验。

### Windows 10/11

```powershell
cd pc
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt
.venv\Scripts\python main.py
```

需自行准备 `adb.exe`、`scrcpy.exe` 并放入 `pc\tools\scrcpy\` 或系统 `PATH`。打包便携版请运行 [`pc/build_pc.ps1`](pc/build_pc.ps1)。

### 安卓端（LX04）

- **推荐方式（直接使用 Release 预编译包）**：前往 [Releases](https://github.com/xiahaor/DroidDeck-LX04-X/releases/latest) 下载 `DroidDeck.apk` 放到 `dist/DroidDeck.apk`，然后运行：
  ```bash
  ./setup.sh --with-device   # 自动校验 userdebug/root、安装 APK（授予 READ_EXTERNAL_STORAGE 并保留默认桌面）、部署 helper 与 USB 反向通道
  ```
  （双连接时优先选 USB，可用 `ADB_SERIAL` 指定；手动安装可执行 `adb -s <serial> install -r DroidDeck.apk && adb -s <serial> shell pm grant com.lx04deck.app android.permission.READ_EXTERNAL_STORAGE`。）
- 打开音箱端 DroidDeck → 点右上角「连」→ 点击「自动搜索电脑」或「USB 有线直连」。
- **备用（开发者从源码手动构建 APK）**：
  ```bash
  cd android
  JAVA_HOME="$PWD/../.android-sdk/jdk-17.0.21.1+2" ANDROID_SDK_ROOT="$PWD/../.android-sdk/sdk" ./build_apk.sh
  ```

> 若要在公共 Wi-Fi 使用，建议在控制台关闭 `trust_lan` 并启用 Token 验证（WebUI 支持 `?token=<令牌>` 启动）。

---

## 界面预览

### 主仪表盘与原生应用抽屉

<table>
  <tr>
    <td align="center" width="50%"><img src="docs/preview-home.png" alt="DroidDeck 主仪表盘" /><br /><sub><b>主仪表盘</b> · 媒体控制（含电脑/本机切换）、时钟、天气、监控与音量</sub></td>
    <td align="center" width="50%"><img src="docs/preview-apps.png" alt="原生应用列表抽屉" /><br /><sub><b>应用抽屉</b> · 动态读取本地应用，支持米家等系统应用</sub></td>
  </tr>
</table>

### 电脑 / 本机双源全屏媒体

<table>
  <tr>
    <td align="center" width="33%"><img src="docs/preview-music-vinyl.png" alt="黑胶模式" /><br /><sub><b>黑胶模式</b> · 电脑播放与同步歌词</sub></td>
    <td align="center" width="33%"><img src="docs/preview-music-lyrics.png" alt="全屏歌词" /><br /><sub><b>全屏歌词</b> · 逐句大字滚动</sub></td>
    <td align="center" width="33%"><img src="docs/preview-music-poster.png" alt="海报模式" /><br /><sub><b>海报模式</b> · 专辑弥散背景</sub></td>
  </tr>
  <tr>
    <td align="center" width="50%" colspan="2"><img src="docs/preview-music-cinema.png" alt="影院视频模式" /><br /><sub><b>影院视频模式</b> · 快退/快进/静音/全屏</sub></td>
    <td align="center" width="50%"><img src="docs/preview-music-local.png" alt="本机播放模式" /><br /><sub><b>本机播放模式</b> · 小爱同源封面、QQ 官方双语歌词与硬件帧对齐</sub></td>
  </tr>
</table>

### PC 端可视化控制台（DroidDeck Studio）

<p align="center">
  <img src="docs/studio-editor.jpg" alt="DroidDeck Studio 可视化排版" width="820" />
</p>

详细移植与技术细节见 [`README-Linux.md`](README-Linux.md) 与 [`HANDOVER.md`](HANDOVER.md)。

---

## 开发与测试

```bash
pc/.venv/bin/python -m unittest discover -s tests -v
```

包含跨平台接口对齐、鉴权与安全中间件、`ScrcpyManager` 参数校验、`ConfigStore` 原子写/备份、helper 协议校验、WebUI JS 语法与脚本完整性检查。

---

## 致谢与协议

- 本项目基于 [`EtherealX2/DroidDeck-LX04`](https://github.com/EtherealX2/DroidDeck-LX04) 开发，感谢原作者的出色设计与实现。
- 采用 [MIT License](LICENSE) 开源。
