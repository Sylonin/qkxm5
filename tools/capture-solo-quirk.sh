#!/usr/bin/env bash
# Captures one play/pause session from a phone over adb for the WF-1000XM6 solo-bud problem.
# What to look for in the output: ../xm6-solo-playpause.org
set -uo pipefail

APP_ID=red.piper.wfanc
MARK_TAG=QUIRK

# qkxm5's own tags, then the Bluetooth stack and system tags that show where each play/pause
# came from. Names checked against AOSP android16-release and android17-release. The full
# logcat is saved next to the filtered one, so a wrong tag name loses nothing.
APP_TAGS=(EarbudsRepository EarbudsConnection TapActionService TapActionBootReceiver)
STACK_TAGS=(
  AvrcpTargetService AvrcpNativeInterface avrcp
  MediaControlProfile MediaControlGattService
  MediaPlayerWrapper A2dpStateMachine A2dpService ActiveDeviceManager LeAudioService
  MediaSessionService MediaFocusControl
  AS.AudioDeviceBroker AS.AudioDeviceInventory AS.BtHelper
)

usage() {
  cat <<EOF
Usage: ${0##*/} [-s SERIAL]
       ${0##*/} --summarize CAPTURE_LOG

Captures logcat from the attached phone into \${QUIRK_OUT:-/tmp}/solo-quirk-<time>/.
Press Enter, with an optional note, to put a marker into the log. Press Ctrl-C to stop; the
script then saves dumpsys output and prints a time-ordered summary.
--summarize prints the summary of an earlier capture.log again.
EOF
}

no_device_help() {
  cat >&2 <<'EOF'
No adb device found.

USB: turn on Developer options and USB debugging on the phone, plug it in, accept the
"Allow USB debugging" prompt, then check that `adb devices` lists it as "device".

Wireless debugging (Android 11 or newer, phone and this computer on the same network):
  1. Phone: Settings > Developer options > Wireless debugging > on.
  2. Tap "Pair device with pairing code". The phone shows an IP:port and a six-digit code.
  3. On this computer: adb pair IP:PAIRING_PORT    (type the code when asked)
  4. Back on the Wireless debugging screen, note the IP address and port. This port differs
     from the pairing port.
  5. adb connect IP:PORT
  6. adb devices    (the phone must be listed as "device")

Then run this script again.
EOF
}

# Prints a time-ordered summary of one capture.log. Needs no device.
summarize() {
  local file=$1
  LC_ALL=C sort -s -k1,2 "$file" | LC_ALL=C awk '
function hexval(h) {
  return (index("0123456789abcdef", substr(h, 1, 1)) - 1) * 16 + index("0123456789abcdef", substr(h, 2, 1)) - 1
}
function yn(x) { return x ? "yes" : "no" }
function ascii(b, from, n,   i, v, s) {
  s = ""
  for (i = from; i <= n; i++) {
    v = hexval(b[i])
    s = s ((v >= 32 && v <= 126) ? sprintf("%c", v) : " ")
  }
  gsub(/ +/, " ", s); sub(/^ /, "", s); sub(/ $/, "", s)
  return s
}
function pname(h) {
  if (h == "00") return "AMBIENT_SOUND_CONTROL(00)"
  if (h == "10") return "VOLUME_CONTROL(10)"
  if (h == "20") return "PLAYBACK_CONTROL(20)"
  if (h == "21") return "TRACK_CONTROL(21)"
  if (h == "22") return "PLAYBACK_VOICE_ASSISTANT_LIMITED(22)"
  if (h == "35") return "AMBIENT_QUICK_ACCESS(35)"
  if (h == "ff") return "NO_FUNCTION(ff)"
  return "other(" h ")"
}
function keyname(k) {
  if (k == 68) return "PLAY"
  if (k == 69) return "STOP"
  if (k == 70) return "PAUSE"
  if (k == 75) return "FORWARD"
  if (k == 76) return "BACKWARD"
  if (k == 65) return "VOL_UP"
  if (k == 66) return "VOL_DOWN"
  return "?"
}
function emit(cat, text) {
  printf "%s  %-13s %s\n", ts, cat, substr(text, 1, 240)
  count[cat]++
}
function raw(m,   p, n, b, op, a, name, cat, i, cnt, fn, list) {
  p = m
  sub(/^raw COMMAND1 payload=/, "", p)
  n = split(p, b, " ")
  nraw++
  op = b[1]
  if (op == "c9") {
    a = ascii(b, 3, n)
    name = a
    sub(/ .*/, "", name)
    cat = "TELEM"
    if (name ~ /^key/) cat = "TELEM-KEY"
    else if (name ~ /^op/) cat = "TELEM-OP"
    else if (name ~ /[Uu]nit(Wear|Remove)/) cat = "TELEM-WEAR"
    emit(cat, a)
  } else if ((op == "23" || op == "25") && n >= 6) {
    if (b[2] == "0a")
      emit("BATT-CASE", sprintf("%s type=0a case=%d%% chg=%d", op, hexval(b[3]), hexval(b[4])))
    else
      emit("BATT-RAW", sprintf("%s type=%s L=%d%% chg=%d  R=%d%% chg=%d", op, b[2], hexval(b[3]), hexval(b[4]), hexval(b[5]), hexval(b[6])))
  } else if (op == "07" && b[2] == "00" && n >= 3) {
    cnt = hexval(b[3]); list = ""; split("", fn)
    for (i = 0; i < cnt && 4 + 2 * i <= n; i++) { fn[b[4 + 2 * i]] = 1; list = list b[4 + 2 * i] " " }
    emit("SUPPORT", "function types: " list)
    emit("SUPPORT", sprintf("f3 (preset record 03)=%s  fe (preset record 0e)=%s  f1 (pause when removed)=%s  29=%s  21=%s  6d=%s", yn(fn["f3"]), yn(fn["fe"]), yn(fn["f1"]), yn(fn["29"]), yn(fn["21"]), yn(fn["6d"])))
  } else if ((op == "f7" || op == "f9") && (b[2] == "03" || b[2] == "0e") && n >= 5) {
    emit(op == "f7" ? "PRESET-READ" : "PRESET-NOTIFY", sprintf("record %s  L=%s  R=%s%s", b[2], pname(b[4]), pname(b[5]), op == "f9" ? "   (the app ignores this frame)" : ""))
  } else if ((op == "f3" || op == "f5") && (b[2] == "03" || b[2] == "0e")) {
    emit("KEYSTATUS", p)
  }
}
{
  if ($1 !~ /^[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]$/) next
  nlines++
  if (!match($0, /^[^ ]+ +[^ ]+ +[0-9]+ +[0-9]+ +[VDIWEF] +/)) next
  lvl = $5
  rest = substr($0, RLENGTH + 1)
  i = index(rest, ": ")
  if (i == 0) next
  tag = substr(rest, 1, i - 1)
  sub(/ +$/, "", tag)
  msg = substr(rest, i + 2)
  ts = substr($2, 1, 12)
  if (msg ~ /^[ \t]*at / || msg ~ /^Caused by/) next

  if (tag == "QUIRK") emit("MARK", msg)
  else if (tag == "TapActionService") {
    if (msg ~ /^gesture received:/) emit("GESTURE", msg)
    else if (msg ~ /^gesture .* -> action/) emit("APP-ACT", msg)
    else if (lvl == "W" || lvl == "E") emit("APP-WARN", msg)
  } else if (tag == "TapActionBootReceiver") emit("APP-WARN", msg)
  else if (tag == "EarbudsRepository") {
    if (msg ~ /^payload received: BatteryLevel/) { sub(/^payload received: /, "", msg); emit("BATT-APP", msg) }
    else if (msg ~ /^payload received: AssignablePresetsStatus/) { sub(/^payload received: /, "", msg); emit("PRESET-APP", msg) }
    else if (lvl == "W" || lvl == "E" || msg ~ /^connected to/) emit("APP-LOG", msg)
  } else if (tag == "EarbudsConnection") {
    if (msg ~ /^raw COMMAND1 payload=/) raw(msg)
  } else if (tag == "AvrcpTargetService") {
    if (msg ~ /^sendMediaKeyEvent:/) {
      if (match(msg, /key=[0-9]+/)) msg = msg "   [AVRCP " keyname(substr(msg, RSTART + 4, RLENGTH - 4) + 0) "]"
      emit("AVRCP-KEY", msg)
    } else if (msg ~ /setActiveDevice|Sending play event directly|KeyEvent dispatched/) emit("AVRCP", msg)
  } else if (tag == "AvrcpNativeInterface") {
    if (msg ~ /sendMediaKeyEvent|setActiveDevice/) emit("AVRCP-NATIVE", msg)
  } else if (tag == "avrcp") {
    if (msg ~ /active device|sendKeyEvent|[Pp]ass ?[Tt]hrough/) emit("AVRCP-NATIVE", msg)
  } else if (tag == "MediaControlProfile" || tag == "MediaControlGattService") {
    if (msg ~ /onMediaControlRequest|handleMediaControlPointRequest|send media key|no active MediaPlayer/) emit("MCP", msg)
  } else if (tag == "MediaPlayerWrapper") {
    if (msg ~ /^onPlaybackStateChanged\(\)/ && match(msg, /state=[A-Z_]+\([0-9]+\)/)) {
      who = msg
      sub(/^onPlaybackStateChanged\(\): /, "", who)
      sub(/ :.*/, "", who)
      emit("PLAYER", who "  " substr(msg, RSTART, RLENGTH))
    }
  } else if (tag == "A2dpStateMachine") {
    if (msg ~ /started playing|stopped playing/) emit("A2DP-STREAM", msg)
  } else if (tag == "A2dpService" || tag == "ActiveDeviceManager" || tag == "LeAudioService") {
    if (msg ~ /[Aa]ctiveDevice|active device/) emit("ROUTE", tag ": " msg)
  } else if (tag == "AS.AudioDeviceBroker" || tag == "AS.AudioDeviceInventory") {
    if (msg ~ /NOISY/) emit("NOISY", msg)
  } else if (tag == "MediaSessionService") {
    if (msg ~ /dispatchMediaKeyEvent,|Media button session is changed|to the media key listener/) emit("MSESSION", msg)
  } else if (tag == "MediaFocusControl") {
    if (msg ~ /requestAudioFocus|abandonAudioFocus|removeFocusStackEntry client/) emit("FOCUS", msg)
  }
}
END {
  printf "\n-- %d log lines read.", nlines
  printf "  Categories:"
  for (c in count) printf " %s=%d", c, count[c]
  printf "\n"
  if (nraw == 0)
    print "-- No \"raw COMMAND1\" lines. Debug logging in qkxm5 was off, or the app never held the control channel."
  if (count["TELEM-KEY"] > 0 && count["GESTURE"] == 0)
    print "-- Key records arrived but TapActionService logged no gesture: custom tap actions are off or the service was stopped."
}'
}

dump_excerpts() {
  local dir=$1
  echo
  echo "== dumpsys bluetooth_manager: BTAudio Media Key Events (last 20, with times) =="
  grep -h -A22 'BTAudio Media Key Events' "$dir/dumpsys-bluetooth_manager.txt" 2>/dev/null | head -30
  echo
  echo "== dumpsys audio: player state and becoming-noisy events (last 40) =="
  grep -hE 'player piid:[0-9]+ event:(started|paused|stopped)|BECOMING_NOISY' "$dir/dumpsys-audio.txt" 2>/dev/null | tail -40
  echo
  echo "== dumpsys media_session: media button session and player state =="
  grep -hE 'Last MediaButtonReceiver|Media key listener:|PlaybackState \{' "$dir/dumpsys-media_session.txt" 2>/dev/null | head -12
  return 0
}

check_device() {
  if ! command -v adb >/dev/null 2>&1; then
    echo "adb not found. Run: nix shell nixpkgs#android-tools -c ${0##*/}" >&2
    exit 1
  fi
  adb start-server >/dev/null 2>&1
  local serial state ready=() unauthorized=0
  while read -r serial state _; do
    case $state in
      device) ready+=("$serial") ;;
      unauthorized) unauthorized=1 ;;
    esac
  done < <(adb devices | tail -n +2)

  if [[ -n ${ANDROID_SERIAL:-} ]]; then
    local found=0 s
    for s in "${ready[@]}"; do [[ $s == "$ANDROID_SERIAL" ]] && found=1; done
    ready=()
    ((found)) && ready=("$ANDROID_SERIAL")
  fi

  if ((${#ready[@]} == 0)); then
    if ((unauthorized)); then
      echo "A device is attached but unauthorized. Accept the USB debugging prompt on the phone." >&2
    fi
    no_device_help
    exit 1
  fi
  if ((${#ready[@]} > 1)); then
    echo "Several devices are attached. Pick one with -s SERIAL:" >&2
    printf '  %s\n' "${ready[@]}" >&2
    exit 1
  fi
  export ANDROID_SERIAL=${ready[0]}
}

mark() {
  adb shell "log -t $MARK_TAG -p i '$1'" >/dev/null 2>&1
}

write_info() {
  local prop
  {
    echo "pear_utc=$(date -u +%FT%TZ)"
    echo "phone_utc=$(adb shell date -u +%FT%TZ | tr -d '\r')"
    echo "serial=$ANDROID_SERIAL"
    for prop in ro.product.model ro.build.version.release ro.build.version.sdk ro.build.fingerprint persist.sys.timezone; do
      echo "$prop=$(adb shell getprop "$prop" | tr -d '\r')"
    done
    adb shell dumpsys package "$APP_ID" | grep -m1 versionName | tr -d '\r'
  } >"$1" 2>&1
}

capture() {
  check_device

  local stamp dir log full tags pid_log pid_full stop=0 n=0 note
  stamp=$(date +%Y%m%d-%H%M%S)
  dir=${QUIRK_OUT:-/tmp}/solo-quirk-$stamp
  mkdir -p "$dir"
  log=$dir/capture.log
  full=$dir/full.log
  tags=("${APP_TAGS[@]}" "${STACK_TAGS[@]}" "$MARK_TAG")

  write_info "$dir/info.txt"
  adb logcat -c
  adb logcat -v threadtime -v year -v usec -s "${tags[@]}" >"$log" 2>&1 &
  pid_log=$!
  adb logcat -v threadtime -v year -v usec >"$full" 2>&1 &
  pid_full=$!
  sleep 1
  mark "START"

  trap 'stop=1' INT TERM
  echo "Capturing from $ANDROID_SERIAL into $dir"
  echo "Is Debug logging on in qkxm5 (main screen)? Without it the app logs no frames or gestures."
  echo "Press Enter, with an optional note, to log a marker. Ctrl-C stops and prints the summary."
  while ((!stop)) && IFS= read -r -p "note> " note; do
    if ! kill -0 "$pid_log" 2>/dev/null; then
      echo "adb logcat ended. The phone probably disconnected." >&2
      break
    fi
    n=$((n + 1))
    note=$(printf '%s' "$note" | tr -c 'A-Za-z0-9 ._,:;+=@()-' '_')
    mark "MARK $n $note"
    echo "  marker $n logged at $(date +%T)"
  done
  trap - INT TERM

  echo
  echo "Stopping. Saving dumpsys output, this takes a few seconds."
  mark "STOP"
  sleep 1
  kill "$pid_log" "$pid_full" 2>/dev/null
  wait "$pid_log" "$pid_full" 2>/dev/null
  local svc
  for svc in bluetooth_manager media_session audio; do
    adb shell dumpsys "$svc" >"$dir/dumpsys-$svc.txt" 2>&1
  done

  {
    summarize "$log"
    dump_excerpts "$dir"
  } | tee "$dir/summary.txt"
  echo
  echo "Saved in $dir: capture.log (filtered), full.log (everything), dumpsys-*.txt, info.txt, summary.txt"
}

case ${1:-} in
  -h | --help)
    usage
    ;;
  --summarize)
    [[ -r ${2:-} ]] || { usage >&2; exit 2; }
    summarize "$2"
    dump_excerpts "$(dirname "$2")"
    ;;
  -s)
    [[ -n ${2:-} ]] || { usage >&2; exit 2; }
    export ANDROID_SERIAL=$2
    capture
    ;;
  "")
    capture
    ;;
  *)
    usage >&2
    exit 2
    ;;
esac
