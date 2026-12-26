#!/usr/bin/env bash
# DroidDeck-Linux one-click checker & installer.
#
# Usage:
#   ./setup.sh                 # Read-only environment, dependency & permission check
#   ./setup.sh --install       # One-click setup: system pkgs (confirm), venv + pip, GNOME ext, udev hint
#   ./setup.sh --with-device   # Also install dist/DroidDeck.apk & start root helper on online ADB device
#   ./setup.sh --all           # Same as --install --with-device
#   ./setup.sh --udev          # Print minimal udev rule for /dev/uinput (PhoneBox-style)
#   ./setup.sh --systemd       # Install & enable systemd --user service (~/.config/systemd/user/droiddeck.service)
#   ./setup.sh --yes           # Skip interactive confirmation prompts

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PC_DIR="$ROOT/pc"
VENV_DIR="$PC_DIR/.venv"
APK_PATH="$ROOT/dist/DroidDeck.apk"
HELPER_PATH="$ROOT/android/droiddeck_helper.sh"
GNOME_EXT_SRC="$PC_DIR/platforms/linux/gnome_extension/droiddeck-window-bridge@droiddeck.local"
GNOME_EXT_DST="$HOME/.local/share/gnome-shell/extensions/droiddeck-window-bridge@droiddeck.local"

DO_INSTALL=0
DO_DEVICE=0
DO_UDEV_ONLY=0
DO_SYSTEMD=0
ASSUME_YES=0

for arg in "$@"; do
  case "$arg" in
    --install) DO_INSTALL=1 ;;
    --with-device) DO_DEVICE=1 ;;
    --all) DO_INSTALL=1; DO_DEVICE=1 ;;
    --udev) DO_UDEV_ONLY=1 ;;
    --systemd) DO_SYSTEMD=1 ;;
    -y|--yes) ASSUME_YES=1 ;;
    -h|--help)
      sed -n '2,12p' "$0"
      exit 0
      ;;
    *)
      echo "未知参数: $arg (支持 --install / --with-device / --all / --udev / --systemd / --yes / --help)" >&2
      exit 2
      ;;
  esac
done

# ---------------------------------------------------------------------------
# Detect distro / session / compositor
# ---------------------------------------------------------------------------
DISTRO="unknown"
DISTRO_LIKE=""
if [ -r /etc/os-release ]; then
  # shellcheck disable=SC1091
  . /etc/os-release
  DISTRO="${ID:-unknown}"
  DISTRO_LIKE="${ID_LIKE:-}"
fi

SESSION="headless"
if [ "${XDG_SESSION_TYPE:-}" = "wayland" ] || [ -n "${WAYLAND_DISPLAY:-}" ]; then
  SESSION="wayland"
elif [ -n "${DISPLAY:-}" ]; then
  SESSION="x11"
fi

COMPOSITOR="unknown"
DE="${XDG_CURRENT_DESKTOP:-}"
if [ -n "${HYPRLAND_INSTANCE_SIGNATURE:-}" ]; then
  COMPOSITOR="hyprland"
elif [ -n "${SWAYSOCK:-}" ]; then
  COMPOSITOR="sway"
elif [ -n "${NIRI_SOCKET:-}" ]; then
  COMPOSITOR="niri"
elif [[ "${DE,,}" == *kde* ]]; then
  COMPOSITOR="kde"
elif [[ "${DE,,}" == *gnome* ]]; then
  COMPOSITOR="gnome"
elif [ -n "$DE" ]; then
  COMPOSITOR="${DE,,}"
fi

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
ok()   { printf "  [OK]   %s\n" "$*"; }
warn() { printf "  [WARN] %s\n" "$*"; }
miss() { printf "  [MISS] %s\n" "$*"; }

confirm() {
  local prompt="$1"
  if [ "$ASSUME_YES" -eq 1 ]; then
    return 0
  fi
  if [ ! -t 0 ]; then
    return 1
  fi
  read -r -p "$prompt [y/N] " ans
  [[ "${ans,,}" == "y" || "${ans,,}" == "yes" ]]
}

pkg_cmd() {
  case "$DISTRO $DISTRO_LIKE" in
    *arch*)
      echo "sudo pacman -S --needed python python-gobject python-dbus python-evdev libappindicator libayatana-appindicator librsvg android-tools scrcpy wireplumber zenity"
      ;;
    *ubuntu*|*debian*)
      echo "sudo apt update && sudo apt install -y python3 python3-venv python3-gi python3-dbus python3-evdev gir1.2-ayatanaappindicator3-0.1 librsvg2-bin adb scrcpy pipewire-bin zenity"
      ;;
    *fedora*)
      echo "sudo dnf install -y python3 python3-gobject python3-dbus python3-evdev libappindicator-gtk3 librsvg2-tools android-tools wireplumber zenity"
      ;;
    *)
      echo ""
      ;;
  esac
}

print_udev_hint() {
  cat <<'EOF'

建议的最小权限 udev 规则（仅开放 /dev/uinput 给独立 uinput 组，避免直接加入高权限 input 组）:

  # /etc/udev/rules.d/70-droiddeck-uinput.rules
  KERNEL=="uinput", MODE="0660", GROUP="uinput", OPTIONS+="static_node=uinput"

应用步骤:
  sudo groupadd -f uinput
  sudo usermod -aG uinput "$USER"
  echo 'KERNEL=="uinput", MODE="0660", GROUP="uinput", OPTIONS+="static_node=uinput"' \
    | sudo tee /etc/udev/rules.d/70-droiddeck-uinput.rules
  sudo udevadm control --reload-rules && sudo udevadm trigger /dev/uinput
  # 注销重新登录后生效

提示: 若需要物理鼠标点击自动切页 (evdev 只读监听 /dev/input/event*)，
      仍需对目标设备有读权限（通常为 input 组；不启用自动切页可不加）。
EOF
}

apply_udev_rule() {
  sudo groupadd -f uinput
  sudo usermod -aG uinput "$USER"
  echo 'KERNEL=="uinput", MODE="0660", GROUP="uinput", OPTIONS+="static_node=uinput"' \
    | sudo tee /etc/udev/rules.d/70-droiddeck-uinput.rules >/dev/null
  sudo udevadm control --reload-rules
  sudo udevadm trigger /dev/uinput || true
  ok "已写入 /etc/udev/rules.d/70-droiddeck-uinput.rules（注销重新登录后生效）"
}

install_systemd_user() {
  local cfg_home="${XDG_CONFIG_HOME:-$HOME/.config}"
  local svc_dir="$cfg_home/systemd/user"
  local svc_file="$svc_dir/droiddeck.service"
  mkdir -p "$svc_dir"
  cat > "$svc_file" <<EOF
[Unit]
Description=DroidDeck PC Server
After=graphical-session.target

[Service]
Type=simple
WorkingDirectory=$PC_DIR
ExecStart="$VENV_DIR/bin/python" "$PC_DIR/main.py" --no-browser
Restart=on-failure
RestartSec=3

[Install]
WantedBy=graphical-session.target
EOF
  if command -v systemctl >/dev/null 2>&1; then
    if systemctl --user daemon-reload 2>/dev/null && systemctl --user enable droiddeck.service 2>/dev/null; then
      ok "已安装并启用 systemd 用户服务: $svc_file"
      echo "   启动: systemctl --user start droiddeck | 查看日志: journalctl --user -u droiddeck -f"
    else
      warn "已写入服务文件: $svc_file，但当前会话无法连接 systemd --user 总线，请在桌面终端运行: systemctl --user daemon-reload && systemctl --user enable --now droiddeck"
    fi
  else
    ok "已写入服务文件: $svc_file（未检测到 systemctl，未自动启用）"
  fi
}

if [ "$DO_UDEV_ONLY" -eq 1 ]; then
  print_udev_hint
  exit 0
fi

if [ "$DO_SYSTEMD" -eq 1 ] && [ "$DO_INSTALL" -eq 0 ] && [ "$DO_DEVICE" -eq 0 ]; then
  install_systemd_user
  exit 0
fi

# ---------------------------------------------------------------------------
# Diagnostics
# ---------------------------------------------------------------------------
echo "=== DroidDeck-Linux 环境检查 ==="
echo "  发行版:      $DISTRO ${DISTRO_LIKE:+($DISTRO_LIKE)}"
echo "  会话类型:    $SESSION"
echo "  桌面/合成器: $COMPOSITOR ${DE:+(XDG_CURRENT_DESKTOP=$DE)}"
echo

echo "=== 系统命令 ==="
for cmd in python3 adb scrcpy; do
  if command -v "$cmd" >/dev/null 2>&1; then ok "$cmd ($(command -v "$cmd"))"; else miss "$cmd"; fi
done
if command -v wpctl >/dev/null 2>&1 || command -v pactl >/dev/null 2>&1; then
  ok "音频工具 ($(command -v wpctl || command -v pactl))"
else
  miss "wpctl / pactl（音量与静音控制需要）"
fi
if command -v gio >/dev/null 2>&1; then ok "gio（.desktop 启动）"; else warn "gio 缺失（已支持解析 Exec= 回退）"; fi
if command -v zenity >/dev/null 2>&1 || command -v kdialog >/dev/null 2>&1 || command -v yad >/dev/null 2>&1; then
  ok "文件选择框 ($(command -v zenity || command -v kdialog || command -v yad))"
else
  warn "zenity/kdialog/yad 均缺失（可选，WebUI 选择本地文件需要）"
fi
if [ "$COMPOSITOR" = "sway" ]; then
  command -v swaymsg >/dev/null 2>&1 && ok "swaymsg" || miss "swaymsg"
elif [ "$COMPOSITOR" = "hyprland" ]; then
  command -v hyprctl >/dev/null 2>&1 && ok "hyprctl" || miss "hyprctl"
elif [ "$COMPOSITOR" = "niri" ]; then
  command -v niri >/dev/null 2>&1 && ok "niri" || miss "niri"
fi
echo

echo "=== Python 与虚拟环境 ==="
PY_BIN="python3"
if [ -x "$VENV_DIR/bin/python" ]; then
  PY_BIN="$VENV_DIR/bin/python"
  ok "已存在 venv: $VENV_DIR"
else
  warn "未找到 venv: $VENV_DIR（运行 ./setup.sh --install 自动创建）"
fi
for mod in aiohttp PIL psutil pystray Xlib evdev gi dbus; do
  if "$PY_BIN" -c "import $mod" >/dev/null 2>&1; then
    ok "Python 模块: $mod"
  else
    miss "Python 模块: $mod"
  fi
done
echo

echo "=== 设备权限 ==="
if [ "$SESSION" = "wayland" ]; then
  if [ -w /dev/uinput ]; then
    ok "/dev/uinput 可写（Wayland 快捷键注入可用）"
  else
    warn "/dev/uinput 不可写（运行 ./setup.sh --udev 查看规则）"
  fi
fi
if compgen -G "/dev/input/event*" >/dev/null 2>&1; then
  if "$PY_BIN" -c "import glob,os; exit(0 if any(os.access(p, os.R_OK) for p in glob.glob('/dev/input/event*')) else 1)" 2>/dev/null; then
    ok "/dev/input/event* 可读（物理点击自动切页可用）"
  else
    warn "/dev/input/event* 不可读（物理点击自动切页将被禁用）"
  fi
else
  warn "未发现 /dev/input/event*"
fi

if [ "$COMPOSITOR" = "gnome" ] && [ "$SESSION" = "wayland" ]; then
  echo
  echo "=== GNOME Wayland 扩展 ==="
  if [ -d "$GNOME_EXT_DST" ]; then
    ok "已安装: $GNOME_EXT_DST"
  else
    warn "未安装 droiddeck-window-bridge 扩展（运行 ./setup.sh --install 可安装）"
  fi
fi

INSTALL_CMD="$(pkg_cmd)"
echo
echo "=== 参考系统包安装命令 ==="
if [ -n "$INSTALL_CMD" ]; then
  echo "  $INSTALL_CMD"
else
  echo "  请安装对应系统包: python3, PyGObject(gi), dbus-python, libappindicator-gtk3, librsvg, adb, scrcpy, wpctl/pactl, zenity/kdialog"
fi

# ---------------------------------------------------------------------------
# --install: system packages (confirmed), venv + pip, GNOME ext, udev
# ---------------------------------------------------------------------------
if [ "$DO_INSTALL" -eq 1 ]; then
  echo
  echo "=== 开始一键安装 ==="

  if [ -n "$INSTALL_CMD" ] && confirm "1) 是否使用包管理器安装/补齐系统依赖 ($INSTALL_CMD)?"; then
    # Use bash -c instead of eval to avoid unintended expansion inside caller env
    bash -c "$INSTALL_CMD"
  fi

  if [ ! -x "$VENV_DIR/bin/python" ]; then
    echo "2) 创建 venv (--system-site-packages): $VENV_DIR"
    python3 -m venv --system-site-packages "$VENV_DIR"
  else
    echo "2) 复用已有 venv: $VENV_DIR"
  fi
  echo "3) 安装 Python 依赖: pc/requirements-linux.txt"
  "$VENV_DIR/bin/pip" install -r "$PC_DIR/requirements-linux.txt"

  if [ "$COMPOSITOR" = "gnome" ] && [ "$SESSION" = "wayland" ] && [ -d "$GNOME_EXT_SRC" ]; then
    echo "4) 安装 GNOME Wayland 窗口桥扩展"
    mkdir -p "$(dirname "$GNOME_EXT_DST")"
    rm -rf "$GNOME_EXT_DST"
    cp -r "$GNOME_EXT_SRC" "$GNOME_EXT_DST"
    ok "已复制扩展至: $GNOME_EXT_DST"
    echo "   注销重新登录后执行: gnome-extensions enable droiddeck-window-bridge@droiddeck.local"
  fi

  if [ "$SESSION" = "wayland" ] && [ ! -w /dev/uinput ]; then
    if confirm "5) /dev/uinput 不可写，是否配置最小权限 udev 规则（需要 sudo）?"; then
      apply_udev_rule
    else
      print_udev_hint
    fi
  fi

  if [ "$DO_SYSTEMD" -eq 1 ]; then
    install_systemd_user
  elif confirm "6) 是否创建桌面开机自启项 (~/.config/autostart/droiddeck.desktop)?"; then
    AUTOSTART_FILE="${XDG_CONFIG_HOME:-$HOME/.config}/autostart/droiddeck.desktop"
    mkdir -p "$(dirname "$AUTOSTART_FILE")"
    cat > "$AUTOSTART_FILE" <<EOF
[Desktop Entry]
Type=Application
Name=DroidDeck
Comment=DroidDeck LX04 控制台
Exec="$VENV_DIR/bin/python" "$PC_DIR/main.py" --no-browser
Terminal=false
X-GNOME-Autostart-enabled=true
EOF
    ok "已写入自启项: $AUTOSTART_FILE"
  elif command -v systemctl >/dev/null 2>&1 && confirm "   改为安装 systemd --user 用户服务（支持日志与崩溃自动重启）?"; then
    install_systemd_user
  fi

  echo
  ok "PC 端安装完成。启动命令:"
  echo "   cd \"$PC_DIR\" && .venv/bin/python main.py"
fi

# ---------------------------------------------------------------------------
# --with-device: install APK + push/start singleton helper on online ADB device
# ---------------------------------------------------------------------------
if [ "$DO_DEVICE" -eq 1 ]; then
  echo
  echo "=== 设备端部署 ==="
  if ! command -v adb >/dev/null 2>&1; then
    miss "未找到 adb，跳过设备部署"
    exit 1
  fi
  ADB_PORT="${ANDROID_ADB_SERVER_PORT:-15037}"
  export ANDROID_ADB_SERVER_PORT="$ADB_PORT"
  if [ -n "${ADB_SERIAL:-}" ]; then
    SERIAL="$ADB_SERIAL"
  else
    # Prefer USB transport (no ':') when both USB and Wi-Fi ADB are attached
    SERIAL="$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /:/ {print $1; exit}')"
    if [ -z "$SERIAL" ]; then
      SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
    fi
  fi
  if [ -z "$SERIAL" ]; then
    warn "未检测到在线 ADB 设备（ADB 端口 $ADB_PORT），跳过设备部署"
  else
    echo "目标设备: $SERIAL (ADB 端口 $ADB_PORT)"
    BUILD_TYPE="$(adb -s "$SERIAL" shell "getprop ro.build.type" 2>/dev/null | tr -d '\r\n')"
    if ! adb -s "$SERIAL" shell id 2>/dev/null | grep -q "uid=0"; then
      if [ "$BUILD_TYPE" = "userdebug" ] || [ "$BUILD_TYPE" = "eng" ]; then
        warn "检测到 $BUILD_TYPE 固件但 adbd 当前非 root，尝试执行 adb root..."
        adb -s "$SERIAL" root >/dev/null 2>&1 || true
        sleep 1.2
      fi
    fi
    if ! adb -s "$SERIAL" shell id 2>/dev/null | grep -q "uid=0"; then
      miss "设备不是 root adbd（ro.build.type=${BUILD_TYPE:-unknown}）。DroidDeck-LX04-X 强制要求已刷入 userdebug 固件以运行 root helper（米家等系统应用代理、底部上划拦截、进程守护、离线熄屏与导航键）。"
      exit 1
    fi
    ok "已验证 root adbd (ro.build.type=${BUILD_TYPE:-unknown})"
    WAS_HOME=0
    if adb -s "$SERIAL" shell "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME" 2>/dev/null | grep -q "com.lx04deck.app"; then
      WAS_HOME=1
    fi
    if [ -f "$APK_PATH" ]; then
      adb -s "$SERIAL" install -r "$APK_PATH"
      adb -s "$SERIAL" shell "pm grant com.lx04deck.app android.permission.READ_EXTERNAL_STORAGE" >/dev/null 2>&1 || true
      ok "已安装 APK: $APK_PATH"
      if [ "$WAS_HOME" -eq 1 ]; then
        adb -s "$SERIAL" shell "cmd package set-home-activity com.lx04deck.app/.MainActivity" >/dev/null 2>&1 || true
        ok "已恢复 DroidDeck 为默认桌面"
      fi
    else
      warn "未找到 $APK_PATH（可先在 android/ 运行 ./build_apk.sh）"
    fi
    if [ -f "$HELPER_PATH" ]; then
      # Persist TCP ADB port in /data/property (does not touch /system) so the app can
      # self-bootstrap droiddeck_helper.sh via 127.0.0.1:5555 after an offline reboot.
      adb -s "$SERIAL" shell "setprop persist.adb.tcp.port 5555" >/dev/null 2>&1 || true
      adb -s "$SERIAL" push "$HELPER_PATH" /data/local/tmp/droiddeck_helper.sh >/dev/null
      adb -s "$SERIAL" shell "chmod 755 /data/local/tmp/droiddeck_helper.sh"
      adb -s "$SERIAL" shell "echo 1 > /data/local/tmp/droiddeck_guard"
      # Stop by exact pidfile (TERM first so trap cleanup reaps subshells/logcat) and clear orphan 18199/18200 listeners
      adb -s "$SERIAL" shell 'OLD=$(cat /data/local/tmp/droiddeck_helper.pid 2>/dev/null); if [ -n "$OLD" ]; then kill -TERM "$OLD" 2>/dev/null || true; sleep 0.25; pkill -9 -P "$OLD" 2>/dev/null || true; kill -9 "$OLD" 2>/dev/null || true; fi; for p in $(ps -ef 2>/dev/null | grep "logcat -T 1 -v brief -s ActivityManager:I" | grep -v grep | sed -n "s/^[^ ]* *\([0-9][0-9]*\).*/\1/p"); do kill -9 "$p" 2>/dev/null || true; done; for p in $(netstat -tlnp 2>/dev/null | grep -E ":(18199|18200) " | grep -oE "[0-9]+/toybox" | cut -d/ -f1); do kill -9 "$p" 2>/dev/null || true; done; rm -f /data/local/tmp/droiddeck_helper.pid; sleep 0.3' >/dev/null 2>&1 || true
      # Separate adb shell call for nohup so chmod/&& doesn't inherit adbd FDs and hang
      adb -s "$SERIAL" shell "nohup /data/local/tmp/droiddeck_helper.sh >/dev/null 2>&1 &"
      ok "已推送并启动单实例守护脚本"
    fi
    # Best-effort USB reverse tunnel (works around adb 37 dual-transport error)
    if [[ "$SERIAL" != *:* ]]; then
      REV_OUT=""
      if REV_OUT="$(adb -s "$SERIAL" reverse tcp:18191 tcp:18191 2>&1)"; then
        ok "已建立 USB 有线通道 (127.0.0.1:18191)"
      elif echo "$REV_OUT" | grep -qi "more than one device"; then
        WIFI_LIST="$(adb devices | awk -v s="$SERIAL" 'NR>1 && $2=="device" && $1!=s && $1 ~ /:/ {print $1}')"
        for ws in $WIFI_LIST; do adb disconnect "$ws" >/dev/null 2>&1 || true; done
        if adb -s "$SERIAL" reverse tcp:18191 tcp:18191 >/dev/null 2>&1; then
          ok "已建立 USB 有线通道 (127.0.0.1:18191)"
        fi
        for ws in $WIFI_LIST; do adb connect "$ws" >/dev/null 2>&1 || true; done
      fi
    fi
    if [ "$WAS_HOME" -eq 1 ]; then
      adb -s "$SERIAL" shell "am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1 || true"
    else
      adb -s "$SERIAL" shell "am start -n com.lx04deck.app/.MainActivity >/dev/null 2>&1 || true"
    fi
    ok "已在设备上拉起 DroidDeck"
  fi
fi
