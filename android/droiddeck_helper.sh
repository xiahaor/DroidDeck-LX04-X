#!/system/bin/sh
# DroidDeck root helper: listens on 127.0.0.1:18199 for "package|activity" launch requests
# (runs am start as root, bypassing the exported check), and keeps DroidDeck alive when
# it is the device's default Home app (MicoLauncher force-stops/bypasses us on the home gesture).
#
# Protocol: one request per connection: "package|activity\n" -> "OK\n" / "ERR <msg>\n"

STATE=/data/local/tmp/droiddeck_guard
ALLOWED=/data/local/tmp/droiddeck_allowed
PIDFILE=/data/local/tmp/droiddeck_helper.pid
RECLAIM_TS=/data/local/tmp/droiddeck_last_reclaim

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
INFO_NC_PID=""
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
  if [ -n "$INFO_NC_PID" ]; then
    pkill -P "$INFO_NC_PID" 2>/dev/null
    kill "$INFO_NC_PID" 2>/dev/null
  fi
  pkill -P $$ 2>/dev/null
  if [ "$(cat "$PIDFILE" 2>/dev/null)" = "$$" ]; then
    rm -f "$PIDFILE"
  fi
}
trap cleanup EXIT INT TERM

echo 1 > $STATE   # 1 = guard enabled; the app writes 0 before a deliberate exit
touch $ALLOWED && chmod 666 $STATE $ALLOWED   # app uid 需要写这两个文件

# Shared reclaim helper keeps system transition animations untouched while avoiding
# duplicate `am start` races between WATCHER_PID and LOGCAT_PID.
reclaim_home() {
  # Re-check guard state right before reclaiming to close the exit race where WATCHER_PID
  # observed guard=1 just before MainActivity wrote 0 during Exit.
  [ "$(cat "$STATE" 2>/dev/null)" = "1" ] || return 0
  FORCE_R="$1"
  NOW_R=$(date +%s%3N 2>/dev/null || echo 0)
  case "$NOW_R" in ''|*[!0-9]*) NOW_R=0 ;; esac
  if [ "$FORCE_R" != "force" ]; then
    LAST_R=$(cat "$RECLAIM_TS" 2>/dev/null)
    case "$LAST_R" in ''|*[!0-9]*) LAST_R=0 ;; esac
    DIFF_R=$((NOW_R - LAST_R))
    if [ "$LAST_R" -gt 0 ] && [ "$DIFF_R" -ge 0 ] && [ "$DIFF_R" -lt 1500 ]; then
      return 0
    fi
  fi
  echo "$NOW_R" > "$RECLAIM_TS" 2>/dev/null
  am start -a android.intent.action.MAIN -c android.intent.category.HOME -n com.lx04deck.app/.MainActivity >/dev/null 2>&1
}

(
  # Option A keep-alive: guard=1 keeps DroidDeck alive when on Home/fallback,
  # but yields while the user is actively inside another app (e.g. Mi Home MiotMainActivity,
  # which force-stops com.lx04deck.app on entry).
  while true; do
    G=$(cat $STATE 2>/dev/null)
    if [ "$G" = "1" ]; then
      PID=$(toybox pidof com.lx04deck.app 2>/dev/null)
      if [ -z "$PID" ]; then
        RESUMED=$(dumpsys activity activities 2>/dev/null | grep -m1 "mResumedActivity")
        case "$RESUMED" in
          ""|*"com.xiaomi.micolauncher/.Launcher"*|*"com.xiaomi.micolauncher/com.xiaomi.micolauncher.Launcher"*|*"module.lockscreen.LockScreenActivity"*|*"com.xiaomi.mico.fallbackhome"*)
            reclaim_home
            sleep 0.6 ;;
          *)
            sleep 0.25 ;;
        esac
        continue
      fi
    fi
    sleep 0.3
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
          reclaim_home force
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
                reclaim_home ;;
            esac
          fi
        fi ;;
    esac
  done
) &
LOGCAT_PID=$!

# Dedicated fast listener on 127.0.0.1:18200 for read-only micoinfo lookups
# so track switches never stall behind 500-800ms `dumpsys media.audio_flinger` on 18199.
(
  while true; do
    toybox nc -s 127.0.0.1 -p 18200 -l /system/bin/sh -c '
      IFS= read -r req || exit 0
      case "$req" in
        __shell__\|micoinfo\|*)
          extra=$(printf "%s\n" "$req" | cut -d"|" -f3-)
          DIR=/sdcard/Android/data/com.xiaomi.micolauncher/cache/audio_info_cache
          case "$extra" in
            ""|*[!A-Za-z0-9+/=]*) ;;
            *)
              NEEDLE=$(printf "%s" "$extra" | toybox base64 -d 2>/dev/null)
              if [ -n "$NEEDLE" ] && [ -d "$DIR" ]; then
                RECENT=$(ls -t "$DIR"/*.1 2>/dev/null | head -n 15)
                HITS=""
                [ -n "$RECENT" ] && HITS=$(grep -lF -- "$NEEDLE" $RECENT 2>/dev/null | head -n 8)
                [ -z "$HITS" ] && HITS=$(grep -lF -- "$NEEDLE" "$DIR"/*.1 2>/dev/null | head -n 8)
                for f in $HITS; do
                  echo "__FILE__"
                  toybox base64 "$f" 2>/dev/null
                done
              fi ;;
          esac
          echo "__END__" ;;
        *) echo "ERR not allowed" ;;
      esac
    ' >/dev/null 2>&1 || sleep 0.1
  done
) &
INFO_NC_PID=$!

# Use single-shot `-l` in a wait loop instead of `-L`: Android 8.1's toybox nc `-L`
# never reaps forked child handlers, leaking zombie `[sh]` processes on every request.
while true; do
  toybox nc -s 127.0.0.1 -p 18199 -l /system/bin/sh -c '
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
        "micoinfo")
          DIR=/sdcard/Android/data/com.xiaomi.micolauncher/cache/audio_info_cache
          case "$extra" in
            ""|*[!A-Za-z0-9+/=]*) ;;
            *)
              NEEDLE=$(printf "%s" "$extra" | toybox base64 -d 2>/dev/null)
              if [ -n "$NEEDLE" ] && [ -d "$DIR" ]; then
                RECENT=$(ls -t "$DIR"/*.1 2>/dev/null | head -n 15)
                HITS=""
                [ -n "$RECENT" ] && HITS=$(grep -lF -- "$NEEDLE" $RECENT 2>/dev/null | head -n 8)
                [ -z "$HITS" ] && HITS=$(grep -lF -- "$NEEDLE" "$DIR"/*.1 2>/dev/null | head -n 8)
                for f in $HITS; do
                  echo "__FILE__"
                  toybox base64 "$f" 2>/dev/null
                done
              fi ;;
          esac
          echo "__END__" ;;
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
    am start -n "$pkg/$act" >/dev/null 2>&1 && echo OK || echo ERR "am start failed"
  ' &
  NC_PID=$!
  wait "$NC_PID" 2>/dev/null
  NC_RC=$?
  NC_PID=""
  [ "$NC_RC" -ne 0 ] && sleep 0.2
done
