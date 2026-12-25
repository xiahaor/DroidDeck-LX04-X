import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';

const BUS_NAME = 'io.droiddeck.WindowBridge';
const OBJECT_PATH = '/io/droiddeck/WindowBridge';

const IFACE_XML = `
<node>
  <interface name="${BUS_NAME}">
    <method name="GetFocusedWindow">
      <arg type="s" direction="out" name="json"/>
    </method>
    <method name="ListWindows">
      <arg type="s" direction="out" name="json"/>
    </method>
    <method name="ActivateWindow">
      <arg type="s" direction="in" name="target"/>
      <arg type="b" direction="out" name="ok"/>
    </method>
  </interface>
</node>
`;

function serializeWindow(win) {
    const rect = win.get_frame_rect();
    const wmClass = win.get_wm_class() || '';
    const appId = win.get_gtk_application_id() || wmClass;
    return {
        wm_class: wmClass,
        app_id: appId,
        title: win.get_title() || '',
        pid: win.get_pid() || 0,
        focused: Boolean(win.has_focus()),
        minimized: Boolean(win.minimized),
        hidden: Boolean(win.is_hidden()),
        x: rect.x,
        y: rect.y,
        w: rect.width,
        h: rect.height,
    };
}

function getCursorPos() {
    try {
        const [x, y] = global.get_pointer();
        return {cursor_x: x, cursor_y: y};
    } catch (_e) {
        return {cursor_x: -1, cursor_y: -1};
    }
}

export default class DroidDeckWindowBridgeExtension extends Extension {
    enable() {
        this._dbusImpl = Gio.DBusExportedObject.wrapJSObject(IFACE_XML, this);
        this._dbusImpl.export(Gio.DBus.session, OBJECT_PATH);
        this._ownerId = Gio.bus_own_name_on_connection(
            Gio.DBus.session,
            BUS_NAME,
            Gio.BusNameOwnerFlags.NONE,
            null,
            null
        );
    }

    disable() {
        if (this._ownerId) {
            Gio.bus_unown_name(this._ownerId);
            this._ownerId = 0;
        }
        if (this._dbusImpl) {
            this._dbusImpl.unexport();
            this._dbusImpl = null;
        }
    }

    GetFocusedWindow() {
        const win = global.display.get_focus_window();
        if (!win) {
            return JSON.stringify(getCursorPos());
        }
        return JSON.stringify({...serializeWindow(win), ...getCursorPos()});
    }

    ListWindows() {
        const out = [];
        for (const actor of global.get_window_actors()) {
            const win = actor.get_meta_window();
            if (!win || win.is_skip_taskbar()) continue;
            out.push(serializeWindow(win));
        }
        return JSON.stringify(out);
    }

    ActivateWindow(target) {
        const want = String(target || '').trim().toLowerCase();
        if (!want) return false;
        const stem = want.endsWith('.desktop') ? want.slice(0, -8) : want;
        for (const actor of global.get_window_actors()) {
            const win = actor.get_meta_window();
            if (!win || win.is_skip_taskbar()) continue;
            const wm = (win.get_wm_class() || '').toLowerCase();
            const appId = (win.get_gtk_application_id() || '').toLowerCase();
            if (wm === want || appId === want || wm === stem || appId === stem) {
                Main.activateWindow(win, global.get_current_time());
                return true;
            }
        }
        return false;
    }
}
