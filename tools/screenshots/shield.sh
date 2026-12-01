#!/bin/bash
# TEST / DOCS ONLY: drive an Android TV (the SHIELD) for the screenshot rig. See README.md for the whole run.
#
#   SHOTS_HOST=<host>:<port> ./shield.sh start
#                                wake, point the TV's proxy at the rig (saving the old value), install + seed + launch.
#                                SHOTS_HOST: where the TV reaches the rig's proxy (a host port forwarded to dind:8098);
#                                default: the TV's adb peer, port 8098
#   ./shield.sh key DPAD_DOWN 3  press a key (3 times), 2.5 s apart (the SHIELD lags)
#   ./shield.sh text 'abc'       type into the focused field
#   ./shield.sh shot NAME        screenshot -> out/raw/NAME.png (the screen's size, at most 1920 wide)
#   ./shield.sh focus            print the focused view (from dumpsys)
#   ./shield.sh stop             restore the proxy, uninstall com.kruxsys.klex.shots (never the release)
#
# An Android TV emulator instead: TV_ADB='adb -s emulator-5558' TV_EMU=1 SHOTS_HOST=<dind address>:8098 ./shield.sh ...
#   (TV_EMU=1 takes screenshots with `adb emu screenrecord screenshot`, which also shows video surfaces).
# The TV's address is never printed or written anywhere; the rig's address is the TV's adb peer (the Docker host).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
PKG=com.kruxsys.klex.shots
PORT=8098
SAVED="$HERE/out/.proxy-before"
if [ -n "${TV_ADB:-}" ]; then
  A() { $TV_ADB "$@"; }
else
  SER=$(adb devices | awk '/:5555[[:space:]]+device/{print $1; exit}')
  [ -n "$SER" ] || { echo "No TV on adb (adb connect <tv-ip>:5555)" >&2; exit 1; }
  A() { adb -s "$SER" "$@"; }
fi

rig_host() {
  # The adb connection's remote end on port 5555, from the TV's own socket table (little-endian hex).
  A shell cat /proc/net/tcp6 /proc/net/tcp | awk '$2 ~ /:15B3$/ && $3 !~ /^0+:0000$/ {print $3; exit}' |
    python3 -c 'import sys,socket,struct; h=sys.stdin.read().strip().split(":")[0][-8:]; print(socket.inet_ntoa(struct.pack("<I", int(h, 16))))'
}

case "${1:-}" in
  start)
    mkdir -p "$HERE/out/raw"
    A shell input keyevent KEYCODE_WAKEUP
    [ -f "$SAVED" ] || A shell settings get global http_proxy > "$SAVED"
    A shell settings put global http_proxy "${SHOTS_HOST:-$(rig_host):$PORT}"
    A install -r "$HERE/out/klex-shots.apk" >/dev/null
    A shell am force-stop $PKG
    A shell "run-as $PKG sh -c 'mkdir -p shared_prefs; cat > shared_prefs/plex.xml'" <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="plexToken">alice-token-0001</string>
    <string name="lastServerId">0000000000000000000000000000000000000a01</string>
    <int name="menuHintsShown" value="3" />
    <string name="roomName">Living room TV</string>
    <boolean name="syncServerUrlMigrated212" value="true" />
</map>
XML
    A shell am start -n $PKG/com.kruxsys.klex.AuthActivity >/dev/null
    echo "started (proxy saved in out/.proxy-before)"
    ;;
  key)
    n=${3:-1}
    for _ in $(seq "$n"); do A shell input keyevent "KEYCODE_$2"; sleep "${KEY_GAP:-2.5}"; done
    ;;
  hold)
    A shell input keyevent --longpress "KEYCODE_$2"
    ;;
  text)
    A shell input text "$(printf '%s' "$2" | sed 's/ /%s/g')"
    ;;
  shot)
    mkdir -p "$HERE/out/raw"
    if [ -n "${TV_EMU:-}" ]; then
      rm -f "/tmp/tvshot-$2.png"; timeout 90 $TV_ADB emu screenrecord screenshot "/tmp/tvshot-$2.png" >/dev/null
      mv "/tmp/tvshot-$2.png" "$HERE/out/raw/$2.png"
    else
      A exec-out screencap -p > "$HERE/out/raw/$2.png"
    fi
    python3 -c "
from PIL import Image; p='$HERE/out/raw/$2.png'; im=Image.open(p)
if im.width > 1920: im.convert('RGB').resize((1920, im.height * 1920 // im.width), Image.LANCZOS).save(p)  # 4K screencap -> 1080p; never upscaled
print(p, im.size)"
    ;;
  focus)
    A shell dumpsys activity top | grep -E "Focused|isFocused=true| F[.E]" | head -5 || true
    A shell dumpsys window | grep -m1 mCurrentFocus || true
    ;;
  stop)
    if [ -f "$SAVED" ]; then
      old=$(tr -d '\r\n' < "$SAVED")
      if [ -z "$old" ] || [ "$old" = "null" ]; then A shell settings put global http_proxy :0; A shell settings delete global http_proxy >/dev/null
      else A shell settings put global http_proxy "$old"; fi
      rm -f "$SAVED"
    fi
    A shell am force-stop $PKG || true
    A uninstall $PKG >/dev/null 2>&1 || true
    echo "proxy now: $(A shell settings get global http_proxy | tr -d '\r')"
    ;;
  *) sed -n '2,12p' "$0"; exit 1 ;;
esac
