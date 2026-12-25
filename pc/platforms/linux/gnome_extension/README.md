# DroidDeck Window Bridge (GNOME Shell 45+ 扩展)

在 GNOME Wayland 下，系统默认限制普通程序读取 `org.gnome.Shell.Introspect.GetWindows()` 且不开放窗口激活接口。
安装本扩展后，会在会话总线注册 `io.droiddeck.WindowBridge`（`/io/droiddeck/WindowBridge`），供 `pc/platforms/linux/windows_gnome.py` 自动调用：

- `GetFocusedWindow() -> s`（含窗口几何与光标坐标，支持点击落点判断）
- `ListWindows() -> s`
- `ActivateWindow(s target) -> b`

## 安装与启用

```bash
mkdir -p ~/.local/share/gnome-shell/extensions
cp -r droiddeck-window-bridge@droiddeck.local ~/.local/share/gnome-shell/extensions/
# Wayland 下注销重新登录后启用：
gnome-extensions enable droiddeck-window-bridge@droiddeck.local
```

## 验证接口

```bash
gdbus call --session \
  --dest io.droiddeck.WindowBridge \
  --object-path /io/droiddeck/WindowBridge \
  --method io.droiddeck.WindowBridge.GetFocusedWindow
```

> 注：本扩展为 GNOME Shell 45+ ESM 骨架，尚未在 GNOME 真机环境验证运行。
