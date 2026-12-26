#!/system/bin/sh
# DroidDeck root helper: listens on 127.0.0.1:18199 for "package|activity" launch requests
# (runs am start as root, bypassing the exported check), and keeps DroidDeck alive when
# it is the device's default Home app (MicoLauncher force-stops/bypasses us on the home gesture).
#
# Protocol: one request per connection: "package|activity\n" -> "OK\n" / "ERR <msg>\n"

STATE=/data/local/tmp/droiddeck_guard
ALLOWED=/data/local/tmp/droiddeck_allowed
PIDFILE=/data/local/tmp/droiddeck_helper.pid
LAUNCH_TS=/data/local/tmp/droiddeck_last_launch

# Single-instance guard: avoid stacking duplicate watcher loops
if [ -f "$PIDFILE" ]; then
  OLD_PID=$(cat "$PIDFILE" 2>/dev/null)
  if [ -n "$OLD_PID" ] && [ "$OLD_PID" != "$$" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    CMDLINE=$(tr '\0' ' ' < "/proc/$OLD_PID/cmdline" 2>/dev/null)
    case "$CMDLINE" in
      *droiddeck_helper*) exit 0 ;;
    esac
  fi
fi
echo $$ > "$PIDFILE"
WATCHER_PID=""
LOGCAT_PID=""
NC_PID=""
cleanup() {
  [ -n "$WATCHER_PID" ] && kill "$WATCHER_PID" 2>/dev/null
  if [ -n "$LOGCAT_PID" ]; then
    pkill -P "$LOGCAT_PID" 2>/dev/null
    kill "$LOGCAT_PID" 2>/dev/null
  fi
  if [ -n "$NC_PID" ]; then
    pkill -P "$NC_PID" 2>/dev/null
    kill "$NC_PID" 2>/dev/null
  fi
  pkill -P $$ 2>/dev/null
  if [ "$(cat "$PIDFILE" 2>/dev/null)" = "$$" ]; then
    rm -f "$PIDFILE"
  fi
}
trap cleanup EXIT INT TERM

echo 1 > $STATE   # 1 = guard enabled; the app writes 0 before a deliberate exit
touch $ALLOWED && chmod 666 $STATE $ALLOWED   # app uid 需要写这两个文件

(
  # Option A keep-alive: guard=1 keeps DroidDeck alive when on Home/fallback,
  # but yields while the user is actively inside another app (e.g. Mi Home MiotMainActivity,
  # which force-stops com.lx04deck.app on entry).
  while true; do
    G=$(cat $STATE 2>/dev/null)
    if [ "$G" = "1" ]; then
      PID=$(toybox pidof com.lx04deck.app 2>/dev/null)
      if [ -z "$PID" ]; then
        SHOULD_RELAUNCH=1
        LAST_L=$(cat "$LAUNCH_TS" 2>/dev/null)
        case "$LAST_L" in ''|*[!0-9]*) LAST_L=0 ;; esac
        NOW_S=$(date +%s 2>/dev/null || echo 0)
        DIFF_L=$((NOW_S - LAST_L))
        if [ "$LAST_L" -gt 0 ] && [ "$DIFF_L" -ge 0 ] && [ "$DIFF_L" -lt 1 ]; then
          SHOULD_RELAUNCH=0
        else
          RESUMED=$(dumpsys activity activities 2>/dev/null | grep -m1 "mResumedActivity")
          case "$RESUMED" in
            ""|*"com.xiaomi.micolauncher/.Launcher"*|*"com.xiaomi.micolauncher/com.xiaomi.micolauncher.Launcher"*|*"module.lockscreen.LockScreenActivity"*|*"com.xiaomi.mico.fallbackhome"*)
              SHOULD_RELAUNCH=1 ;;
            *)
              SHOULD_RELAUNCH=0 ;;
          esac
        fi
        if [ "$SHOULD_RELAUNCH" = "1" ]; then
          am start -a android.intent.action.MAIN -c android.intent.category.HOME -n com.lx04deck.app/.MainActivity >/dev/null 2>&1
          sleep 0.9
        else
          sleep 0.2
        fi
        continue
      fi
    fi
    sleep 0.4
  done
) &
WATCHER_PID=$!

(
  # Event-driven foreground interceptor:
  # 1) MicoLauncher's bottom gesture bypasses KEYCODE_HOME and explicitly starts
  #    com.xiaomi.micolauncher/.Launcher from uid 10032.
  # 2) When MicoLauncher crashes & restarts (or goes idle), it can raise
  #    LockScreenActivity on top of DroidDeck; reclaim focus only while screen is ON.
  # Stream only new ActivityManager:I lines (-T 1) with builtin case matching (~0% CPU).
  LAST_LOCK_RECLAIM=0
  logcat -T 1 -v brief -s ActivityManager:I 2>/dev/null | while IFS= read -r line; do
    case "$line" in
      *"START u0 {"*"cmp=com.xiaomi.micolauncher/.Launcher"*"from uid 10032"*)
        if [ "$(cat $STATE 2>/dev/null)" = "1" ]; then
          am start -a android.intent.action.MAIN -c android.intent.category.HOME -n com.lx04deck.app/.MainActivity >/dev/null 2>&1
        fi ;;
      *"START u0 {"*"cmp=com.xiaomi.micolauncher/"*".module.lockscreen.LockScreenActivity"*"from uid 10032"*|*"START u0 {"*"cmp=com.xiaomi.micolauncher/"*".module.lockscreen.LockScreenActivity"*"from uid 0"*)
        if [ "$(cat $STATE 2>/dev/null)" = "1" ]; then
          NOW=$(date +%s 2>/dev/null || echo 0)
          DIFF=$((NOW - LAST_LOCK_RECLAIM))
          if [ "$DIFF" -ge 2 ] || [ "$DIFF" -lt 0 ]; then
            DP=$(dumpsys power 2>/dev/null | grep -m1 "Display Power")
            case "$DP" in
              *"state=ON"*)
                LAST_LOCK_RECLAIM=$NOW
                am start -a android.intent.action.MAIN -c android.intent.category.HOME -n com.lx04deck.app/.MainActivity >/dev/null 2>&1 ;;
            esac
          fi
        fi ;;
    esac
  done
) &
LOGCAT_PID=$!

while true; do
  toybox nc -s 127.0.0.1 -p 18199 -L /system/bin/sh -c '
    IFS= read -r req || exit 0
    case "$req" in
      *"|"*) ;;
      *) echo "ERR bad format"; exit 0 ;;
    esac
    pkg=$(printf "%s\n" "$req" | cut -d"|" -f1)
    act=$(printf "%s\n" "$req" | cut -d"|" -f2)
    extra=$(printf "%s\n" "$req" | cut -d"|" -f3-)
    if [ -n "$extra" ] && [ "$pkg" != "__shell__" ]; then echo "ERR bad format"; exit 0; fi
    if [ "$pkg" = "__shell__" ]; then
      case "$act" in
        "screenoff")
          ST=$(dumpsys power 2>/dev/null | grep -m1 "Display Power" | grep -oE "state=(ON|OFF)")
          if [ "$ST" = "state=ON" ]; then
            input keyevent KEYCODE_POWER >/dev/null 2>&1 && echo OK || echo ERR "failed"
          else
            echo OK
          fi ;;
        "input keyevent KEYCODE_APP_SWITCH")
          input keyevent KEYCODE_APP_SWITCH >/dev/null 2>&1 && echo OK || echo ERR "cmd failed" ;;
        "input keyevent KEYCODE_BACK")
          input keyevent KEYCODE_BACK >/dev/null 2>&1 && echo OK || echo ERR "cmd failed" ;;
        "input keyevent KEYCODE_HOME")
          input keyevent KEYCODE_HOME >/dev/null 2>&1 && echo OK || echo ERR "cmd failed" ;;
        "audiopos")
          MPID=$(toybox pidof com.xiaomi.micolauncher 2>/dev/null)
          if [ -n "$MPID" ]; then
            RAW=$(dumpsys media.audio_flinger 2>/dev/null | grep " $MPID " | grep -v "removeTrack_l" | grep -E " (44100|48000|32000|22050|88200|96000) +3 ")
            LINE=$(printf "%s\n" "$RAW" | grep -m1 " yes ")
            [ -z "$LINE" ] && LINE=$(printf "%s\n" "$RAW" | head -n 1)
            [ -n "$LINE" ] && printf "%s\n" "$LINE"
          fi
          echo "__END__" ;;
        *) echo ERR "not allowed" ;;
      esac
      exit 0
    fi
    if [ -z "$pkg" ] || [ -z "$act" ]; then echo "ERR empty"; exit 0; fi
    case "$pkg" in
      -*|*[!a-zA-Z0-9._]*) echo "ERR bad pkg"; exit 0 ;;
    esac
    case "$act" in
      -*|*[!a-zA-Z0-9._\$]*) echo "ERR bad act"; exit 0 ;;
    esac
    if [ "$pkg" != "com.lx04deck.app" ]; then
      date +%s > /data/local/tmp/droiddeck_last_launch 2>/dev/null
    fi
    am start -n "$pkg/$act" >/dev/null 2>&1 && echo OK || echo ERR "am start failed"
  ' &
  NC_PID=$!
  wait "$NC_PID" 2>/dev/null
  NC_PID=""
  sleep 0.2
done
