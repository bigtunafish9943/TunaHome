#!/usr/bin/env bash
# Runs a new TunaHome on an Android TV emulator: installs it, goes through the main screens with
# the remote's buttons, takes a screenshot of each, and fails if TunaHome stopped with an error
# (or stopped answering) at any point.
#
#   check-on-tv.sh <apk> <folder for screenshots and logs>
set -uo pipefail

APK="$1"
OUT="$2"
PKG=com.tunastream.home
mkdir -p "$OUT"

# A screenshot, after waiting for the screen to settle
shot() {
  sleep "${2:-3}"
  adb exec-out screencap -p > "$OUT/$1.png" || echo "No screenshot for $1"
  echo "Screenshot: $1"
}

# Remote buttons, one after another
key() {
  for k in "$@"; do
    adb shell input keyevent "$k"
    sleep 1
  done
}

# Something on the home screen (a shortcut action), the way a shortcut asks for it
home() {
  if [ -n "${2:-}" ]; then
    adb shell am start -n "$PKG/.HomeActivity" --es hotkey_action "$1" --es hotkey_arg "$2" > /dev/null
  else
    adb shell am start -n "$PKG/.HomeActivity" --es hotkey_action "$1" > /dev/null
  fi
}

adb wait-for-device
adb shell settings put global stay_on_while_plugged_in 7 || true
adb logcat -c || true
adb logcat -b crash -c || true

echo "Installing $APK"
adb install -r "$APK" || { echo "Install failed"; exit 1; }

# First start: the welcome
adb shell am start -n "$PKG/.HomeActivity" > /dev/null
shot 01-welcome 12
key KEYCODE_BACK
shot 02-home 5
key KEYCODE_DPAD_RIGHT
shot 03-home-next-app 2

home side_menu
shot 04-side-menu 3
key KEYCODE_BACK

home quick_changes
shot 05-quick-changes 3
key KEYCODE_BACK

home settings_page main
shot 06-settings 4
key KEYCODE_BACK

home settings_page fine
shot 07-fine-tuning 4
key KEYCODE_DPAD_UP
shot 08-fine-tuning-preview 2
# The first row is the ready-made styles: choose Neon (the fourth), then look again
key KEYCODE_DPAD_DOWN KEYCODE_DPAD_CENTER
sleep 1
key KEYCODE_DPAD_DOWN KEYCODE_DPAD_DOWN KEYCODE_DPAD_DOWN KEYCODE_DPAD_CENTER
shot 09-fine-tuning-neon 4
key KEYCODE_DPAD_UP
shot 10-fine-tuning-neon-preview 2
key KEYCODE_BACK

home settings_page pictures
shot 11-icons 4
key KEYCODE_BACK

home settings_page background
shot 12-background 4
key KEYCODE_BACK

home settings_page sections
shot 13-sections 4
key KEYCODE_BACK

home home_top
key KEYCODE_DPAD_RIGHT
shot 14-home-neon 3

home settings_page profiles
shot 15-whos-watching 4
key KEYCODE_BACK

# Snow, through Quick changes: Effect is the 14th entry, Snow the 5th choice
home quick_changes
sleep 2
for i in $(seq 13); do adb shell input keyevent KEYCODE_DPAD_DOWN; done
key KEYCODE_DPAD_CENTER
sleep 1
for i in $(seq 4); do adb shell input keyevent KEYCODE_DPAD_DOWN; done
key KEYCODE_DPAD_CENTER
sleep 4
key KEYCODE_BACK
shot 16-snow 3
# Then autumn leaves: the list opens on the current choice (Snow), three above leaves
home quick_changes
sleep 2
for i in $(seq 13); do adb shell input keyevent KEYCODE_DPAD_DOWN; done
key KEYCODE_DPAD_CENTER
sleep 1
for i in $(seq 3); do adb shell input keyevent KEYCODE_DPAD_DOWN; done
key KEYCODE_DPAD_CENTER
sleep 4
key KEYCODE_BACK
shot 17-leaves 3

# Rain, then a storm: the list opens on Leaves, rain is two above it and storm one below rain
home quick_changes
sleep 2
for i in $(seq 13); do adb shell input keyevent KEYCODE_DPAD_DOWN; done
key KEYCODE_DPAD_CENTER
sleep 1
key KEYCODE_DPAD_UP KEYCODE_DPAD_UP KEYCODE_DPAD_CENTER
sleep 4
key KEYCODE_BACK
shot 17b-rain 3
home quick_changes
sleep 2
for i in $(seq 13); do adb shell input keyevent KEYCODE_DPAD_DOWN; done
key KEYCODE_DPAD_CENTER
sleep 1
key KEYCODE_DPAD_DOWN KEYCODE_DPAD_CENTER
sleep 4
key KEYCODE_BACK
shot 17c-storm 3

# Set up from your phone: the TV screen, and its web page answering
home phone_setup
shot 18-phone-setup 4
adb forward tcp:8686 tcp:8686 || true
page=$(curl -s -o /dev/null -w "%{http_code}" --max-time 10 http://127.0.0.1:8686/ || echo none)
denied=$(curl -s -o /dev/null -w "%{http_code}" --max-time 10 -X POST -d '{"code":"000000"}' http://127.0.0.1:8686/api/login || echo none)
echo "Phone page: $page, wrong code: $denied"
phone_ok=1
if [ "$page" != "200" ] || [ "$denied" != "403" ]; then
  echo "The phone setup page didn't answer as it should"
  phone_ok=0
fi
key KEYCODE_BACK

# Who's watching: start it with "Sam" (this setup) and add "Kids" as a copy, then switch to Kids
home settings_page profiles
sleep 3
key KEYCODE_DPAD_CENTER
sleep 2
adb shell input text Sam
key KEYCODE_ENTER
sleep 2
adb shell input text Kids
key KEYCODE_ENTER
sleep 2
key KEYCODE_DPAD_CENTER
shot 20-people 5
key KEYCODE_BACK
home whos_watching
shot 21-whos-watching 4
# The chooser only stays open when there are two people or more
switched=1
if ! adb shell dumpsys activity activities | grep -q "WhoActivity"; then
  echo "Who's watching wasn't set up as expected"
  switched=0
fi
key KEYCODE_DPAD_RIGHT KEYCODE_DPAD_CENTER
# TunaHome starts again in Kids' setup
sleep 10
adb shell am start -n "$PKG/.HomeActivity" > /dev/null
shot 22-as-kids 6

# Guest mode on (private rows hidden, a Guest chip at the top) and off again
home guest
shot 23-guest 5
home guest
shot 24-guest-off 4

# Two at once: two of the TV's apps in windows, with the two developer settings on for this
# check only. Reported, not failed: the settings are the viewer's to turn on. Each way of moving
# an app in and out of a window is tried, and where each app ended up is printed.
tasks() {
  adb shell dumpsys activity activities | tr -d '\r' | grep -E '^    \* Task\{' | sed 's/^ *\* //' | head -8
}
clear_tasks() {
  for id in $(adb shell dumpsys activity activities | tr -d '\r' | grep -E '^    \* Task\{' \
      | grep -E "$1" | grep -oE 'StackId=[0-9]+' | cut -d= -f2 | sort -u); do
    adb shell am stack remove "$id" > /dev/null 2>&1 || true
  done
}
adb shell settings put global enable_freeform_support 1
adb shell settings put global force_resizable_activities 1
sleep 2
two_apps=$(adb shell cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER \
  | tr -d '\r' | grep -oE '[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+' | cut -d/ -f1 | grep -v "^$PKG\$" | sort -u | head -2 | paste -sd, -)
echo "Two at once with: $two_apps"
two_up="not tried (fewer than two apps)"
if [ "$(echo "$two_apps" | tr ',' '\n' | grep -c .)" -ge 2 ]; then
  # Settings allows copies of itself; the Play Store allows only one (singleTask)
  app1=${two_apps%%,*}
  app2=${two_apps##*,}
  pat="$app1|$app2"
  echo "== Two at once, fresh ($app1 big, $app2 small):"; home two_at_once "$app1,$app2,0"; shot 25-two-at-once 6; tasks
  if tasks | grep -q "mode=freeform"; then two_up="opened in windows"; else two_up="did not open in windows"; fi
  echo "== Back to one:"; home two_at_once end; sleep 6; tasks
  shot 26-two-at-once-end 2
  if tasks | head -3 | grep "$app1" | grep -q "mode=fullscreen"; then two_up="$two_up; back to one worked"; else two_up="$two_up; back to one did NOT work"; fi
  echo "== The one-copy app opened again from TunaHome (expected: still in its window):"; home open_app "$app2"; sleep 5; tasks
  clear_tasks "$pat"; sleep 2
  echo "== Already open full screen, then Two at once:"
  adb shell monkey -p "$app1" -c android.intent.category.LEANBACK_LAUNCHER 1 > /dev/null 2>&1; sleep 4; tasks
  home two_at_once "$app1,$app2,0"; sleep 6; tasks
  if tasks | head -3 | grep "$app1" | grep -q "mode=freeform"; then two_up="$two_up; an open app went into a window"; else two_up="$two_up; an open app did NOT go into a window"; fi
  home open_app "$app1"; sleep 5; tasks
  if tasks | head -3 | grep "$app1" | grep -q "mode=fullscreen"; then two_up="$two_up; reopening full screen worked"; else two_up="$two_up; reopening full screen did NOT work"; fi
  clear_tasks "$pat"

  clear_tasks "$pat"
fi
echo "Two at once: $two_up"

# The Two at once app: from the TV's apps, and from its card's link
adb shell am start -n "$PKG/.TwoUpAppActivity" > /dev/null; shot 29-two-at-once-app 4
key KEYCODE_BACK
adb shell am start -a android.intent.action.VIEW -d "tunahome://two-at-once" > /dev/null; sleep 4
if adb shell dumpsys activity activities | tr -d '\r' | grep -q "TwoUpAppActivity"; then echo "Two at once app: opens from its link"; else echo "Two at once app: did NOT open from its link"; fi
key KEYCODE_BACK
# A saved pair's card whose pair is gone: says so, without stopping
adb shell am start -a android.intent.action.VIEW -d "tunahome://two-at-once?pair=gone" > /dev/null; sleep 3

# TunaHome's helper inside the TV's debugging shell: an app already open full screen (one that
# allows only one copy of itself) into a window, placed, and back to full screen
apk=$(adb shell pm path "$PKG" | tr -d '\r' | sed 's/^package://' | head -1)
helper() { printf '%s\n' "$@" quit | adb shell "CLASSPATH=$apk app_process /system/bin com.tunastream.home.ShellTool serve" 2>&1 | tr -d '\r'; }
helper_check="not tried"
if [ -n "${app2:-}" ]; then
  adb shell monkey -p "$app2" -c android.intent.category.LEANBACK_LAUNCHER 1 > /dev/null 2>&1; sleep 4
  echo "== Helper: tasks"; helper tasks | tee "$OUT/helper-tasks.txt"
  tid=$(grep -E "^task [0-9]+ $app2 " "$OUT/helper-tasks.txt" | head -1 | cut -d' ' -f2)
  if [ -n "$tid" ]; then
    echo "== Helper: $app2 (task $tid) into a window at 960,270-1920,810, then back"
    helper "mode $tid 5" "place $tid 960 270 1920 810" tasks | tee "$OUT/helper-window.txt"
    echo "== Fit: the window's room at the screen's own density, then at half"
    adb shell wm density | tr -d '\r'
    adb shell dumpsys activity activities | tr -d '\r' | grep -oE "w[0-9]+dp h[0-9]+dp" | sort | uniq -c | sort -rn | head -4
    adb shell wm density 160; sleep 4
    adb shell dumpsys activity activities | tr -d '\r' | grep -oE "w[0-9]+dp h[0-9]+dp" | sort | uniq -c | sort -rn | head -4
    adb shell wm density reset; sleep 3
    helper "mode $tid 1" tasks | tee "$OUT/helper-full.txt"
    if grep -qE "^task $tid $app2 5 960 270 1920 810" "$OUT/helper-window.txt" && grep -qE "^task $tid $app2 1 " "$OUT/helper-full.txt"; then
      helper_check="an open one-copy app went into a window, was placed exactly, and went back full screen"
    else
      helper_check="did NOT move the window as asked (see helper-*.txt)"
    fi
  else
    helper_check="couldn't find $app2's task"
  fi
  clear_tasks "$pat"
fi
echo "Helper: $helper_check"
adb shell settings put global enable_freeform_support 0
adb shell settings put global force_resizable_activities 0

# The controller TunaHome hands Android for an adapter in Xbox mode: registered through the TV's
# own hid tool with TunaHome's descriptor, it must be an Xbox 360 gamepad to Android
desc='"0x05","0x01","0x09","0x05","0xa1","0x01","0x05","0x09","0x19","0x01","0x29","0x10","0x15","0x00","0x25","0x01","0x75","0x01","0x95","0x10","0x81","0x02","0x05","0x01","0x09","0x39","0x15","0x00","0x25","0x07","0x35","0x00","0x46","0x3b","0x01","0x65","0x14","0x75","0x04","0x95","0x01","0x81","0x42","0x65","0x00","0x45","0x00","0x75","0x04","0x95","0x01","0x81","0x03","0x09","0x30","0x09","0x31","0x09","0x33","0x09","0x34","0x16","0x00","0x80","0x26","0xff","0x7f","0x75","0x10","0x95","0x04","0x81","0x02","0x09","0x32","0x09","0x35","0x15","0x00","0x26","0xff","0x00","0x75","0x08","0x95","0x02","0x81","0x02","0xc0"'
rep() { echo "{\"id\":\"1\",\"command\":\"report\",\"report\":[$1]}"; }
wait_ms() { echo "{\"id\":\"1\",\"command\":\"delay\",\"duration\":\"$1\"}"; }
{
  echo "{\"id\":\"1\",\"command\":\"register\",\"name\":\"Xbox 360 Controller (TunaHome)\",\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$desc]}"
  wait_ms 6000
  # A pressed and let go, the left stick full right, the left trigger all the way (as XboxReport makes them)
  rep '"0x01","0x00","0x08","0x00","0x00","0xff","0xff","0x00","0x00","0xff","0xff","0x00","0x00"'
  wait_ms 300
  rep '"0x00","0x00","0x08","0x00","0x00","0xff","0xff","0x00","0x00","0xff","0xff","0x00","0x00"'
  wait_ms 300
  rep '"0x00","0x00","0x08","0xff","0x7f","0xff","0xff","0x00","0x00","0xff","0xff","0xff","0x00"'
  wait_ms 300
  rep '"0x00","0x00","0x02","0x00","0x00","0xff","0xff","0x00","0x00","0xff","0xff","0x00","0x00"'
  wait_ms 4000
} | timeout 25 adb shell hid - > "$OUT/hid.txt" 2>&1 &
sleep 4
adb shell dumpsys input | tr -d '\r' | grep -A40 "Xbox 360 Controller (TunaHome)" | head -60 > "$OUT/pad.txt"
node=$(grep -oE "/dev/input/event[0-9]+" "$OUT/pad.txt" | head -1)
echo "Pad device: ${node:-none}"
[ -n "$node" ] && adb shell "timeout 8 getevent -l $node" 2>/dev/null | tr -d '\r' > "$OUT/pad-events.txt"
wait
pad_check=""
grep -q "Vendor_045e_Product_028e.kl" "$OUT/pad.txt" && pad_check="$pad_check xbox-layout"
grep -qiE "Sources: .*GAMEPAD|Sources: 0x0100[0-9a-f]*" "$OUT/pad.txt" && pad_check="$pad_check gamepad"
grep -q "LTRIGGER" "$OUT/pad.txt" && grep -q "RTRIGGER" "$OUT/pad.txt" && pad_check="$pad_check triggers"
grep -qE "(BTN_SOUTH|BTN_A|BTN_GAMEPAD) +DOWN" "$OUT/pad-events.txt" && grep -qE "(BTN_SOUTH|BTN_A|BTN_GAMEPAD) +UP" "$OUT/pad-events.txt" && pad_check="$pad_check A-press"
grep -qE "ABS_X +00007fff" "$OUT/pad-events.txt" && pad_check="$pad_check stick"
grep -qE "ABS_Z +000000ff" "$OUT/pad-events.txt" && pad_check="$pad_check left-trigger"
grep -qE "ABS_HAT0X +00000001" "$OUT/pad-events.txt" && pad_check="$pad_check d-pad"
echo "== What the pad sent Android:"; head -30 "$OUT/pad-events.txt"
echo "Xbox pad:${pad_check:- NOT recognised}"
adb shell settings put global enable_freeform_support 0
adb shell settings put global force_resizable_activities 0

adb shell am start -n "$PKG/.HomeActivity" > /dev/null
sleep 2

# How quickly TunaHome starts from nothing, before and after the start-up profile is used
start_time() {
  adb shell am force-stop $PKG
  sleep 2
  adb shell am start -W -n "$PKG/.HomeActivity" | tr -d '\r' | awk -F': ' '/TotalTime/ {print $2}'
}
before=$(start_time); sleep 3; before2=$(start_time)
adb shell cmd package compile -m speed-profile -f $PKG > /dev/null 2>&1 || true
sleep 3
after=$(start_time); sleep 3; after2=$(start_time)
echo "Cold start: ${before}ms, ${before2}ms without the profile; ${after}ms, ${after2}ms with it"
sleep 3

# The screen saver, as the TV would start it
adb shell settings put secure screensaver_components "$PKG/.Screensaver" || true
if adb shell am start -n com.android.systemui/.Somnambulator > /dev/null 2>&1; then
  shot 19-screen-saver 8
  key KEYCODE_BACK
fi

# Anything TunaHome said while it ran, for reading if something looks wrong
adb logcat -d > "$OUT/logcat.txt" || true
adb logcat -d -b crash > "$OUT/crash.txt" || true

problems=0
if grep -q "Process: $PKG" "$OUT/crash.txt"; then
  echo "TunaHome stopped with an error:"
  grep -A 30 "Process: $PKG" "$OUT/crash.txt" | head -60
  problems=1
fi
if grep -q "ANR in $PKG" "$OUT/logcat.txt"; then
  echo "TunaHome stopped answering:"
  grep -A 10 "ANR in $PKG" "$OUT/logcat.txt" | head -30
  problems=1
fi
if [ "$phone_ok" = 0 ]; then
  problems=1
fi
if [ "$switched" = 0 ]; then
  problems=1
fi
# The controller and the window helper must work exactly, or there's no release
for want in xbox-layout gamepad triggers A-press stick left-trigger d-pad; do
  case " $pad_check " in
    *" $want "*) ;;
    *) echo "Xbox pad: $want did NOT work"; problems=1 ;;
  esac
done
case "$helper_check" in
  "an open one-copy app went into a window"*) ;;
  *) echo "Window helper: $helper_check"; problems=1 ;;
esac
if [ -z "$(adb shell pidof $PKG | tr -d '\r')" ]; then
  echo "TunaHome isn't running at the end of the check"
  problems=1
fi

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  if [ "$problems" = 0 ]; then
    echo "TunaHome ran on an Android TV emulator through every main screen without a problem." >> "$GITHUB_STEP_SUMMARY"
    echo "" >> "$GITHUB_STEP_SUMMARY"
    echo "Two at once on the emulator: $two_up." >> "$GITHUB_STEP_SUMMARY"
    echo "" >> "$GITHUB_STEP_SUMMARY"
    echo "Window helper: $helper_check. Xbox pad:${pad_check:- not recognised}." >> "$GITHUB_STEP_SUMMARY"
    echo "" >> "$GITHUB_STEP_SUMMARY"
    echo "Start from nothing: ${before}ms and ${before2}ms before the start-up profile, ${after}ms and ${after2}ms after." >> "$GITHUB_STEP_SUMMARY"
  else
    echo "TunaHome had a problem on the Android TV emulator: see this job's log and the tv-check files." >> "$GITHUB_STEP_SUMMARY"
  fi
fi
# Last, as it may restart the emulator's adb: reported, not failed
# TunaHome's own connection to the TV's debugging shell, as a viewer sets it up: Control the TV,
# Connect, then the TV's "Always allow". On the emulator the shell's port is reached through adb.
tap_text() {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  local b
  b=$(adb shell cat /sdcard/ui.xml | tr -d '\r' | tr '>' '\n' | grep -iE "text=\"($1)\"" | head -1 \
    | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | grep -oE '[0-9]+' | paste -sd' ')
  if [ -n "$b" ]; then
    set -- $b
    adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 ))
    echo "tapped"
  else
    echo "not found"
  fi
}
control_check="not tried"
ui_texts() {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  adb shell cat /sdcard/ui.xml | tr -d '\r' | grep -oE 'text="[^"]+"' | head -20 | paste -sd'|'
}
# The Controller page and its self-test (on the emulator: no adapter, no debugging connection)
home controller; sleep 4
echo "Controller page: $(ui_texts 2>/dev/null || true)"
echo "Self-test: $(tap_text 'Self-test')"; sleep 12
adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
echo "Self-test said: $(adb shell cat /sdcard/ui.xml | tr -d '\r' | grep -oE 'text="[^"]*[✓✗][^"]*"' | head -3)"
key KEYCODE_BACK; key KEYCODE_BACK
try_connect() {
  home tv_control; sleep 4
  echo "Screen: $(ui_texts)"
  echo "Connect: $(tap_text 'Connect')"; sleep 4
  echo "Screen: $(ui_texts)"
  echo "Always allow: $(tap_text 'Always allow.*')"; sleep 1
  echo "OK: $(tap_text 'OK|Allow')"; sleep 6
  adb logcat -d | grep -E "TunaHome.*TV (shell|control)" | tail -6
  [ "$(adb shell settings get global enable_freeform_support | tr -d '\r')" = "1" ]
}
adb shell settings put global enable_freeform_support 0
connected=0
echo "== Control the TV, through adb reverse:"
if adb reverse tcp:5555 tcp:5555 > /dev/null && try_connect; then connected=1; fi
if [ "$connected" = 0 ]; then
  adb reverse --remove-all || true
  echo "== Control the TV, with adbd listening on the network (adb tcpip):"
  timeout 20 adb tcpip 5555; sleep 8; timeout 30 adb wait-for-device
  echo "nc: $(adb shell 'nc -z 127.0.0.1 5555 && echo open || echo closed' | tr -d '\r')"
  if try_connect; then connected=1; fi
fi
if [ "$connected" = 0 ]; then
  # This emulator has no "Allow" prompt to answer: put TunaHome's key among the trusted ones
  # (as Always allow does), which also proves the key and its signature are right
  echo "== Control the TV, with TunaHome's key trusted the way Always allow would:"
  timeout 30 adb root; sleep 4; timeout 30 adb wait-for-device
  adb shell "cat /data/data/$PKG/files/tv_shell/key.adb >> /data/misc/adb/adb_keys; chmod 644 /data/misc/adb/adb_keys; wc -c /data/misc/adb/adb_keys"
  timeout 20 adb tcpip 5555; sleep 8; timeout 30 adb wait-for-device
  if try_connect; then connected=1; control_check_how="with the key trusted"; fi
fi
if [ "$connected" = 1 ]; then
  control_check="connected ${control_check_how:-} (it turned the window settings on itself)"
  if [ -n "${app2:-}" ]; then
    adb shell monkey -p "$app2" -c android.intent.category.LEANBACK_LAUNCHER 1 > /dev/null 2>&1; sleep 4
    echo "== Two at once through the connection, $app2 already open full screen:"
    home two_at_once "$app1,$app2,1"; sleep 10; tasks
    shot 28-two-at-once-controlled 1
    if [ "$(tasks | grep -E "$app1|$app2" | grep -c 'mode=freeform')" -ge 2 ]; then
      control_check="$control_check; both apps in windows"
    else
      control_check="$control_check; NOT both in windows"
    fi
    home two_at_once end; sleep 8; tasks
    if tasks | grep -E "$app1|$app2" | grep -q 'mode=freeform'; then
      control_check="$control_check; turning off did NOT put both back full screen"
    else
      control_check="$control_check; turning off put both back full screen"
    fi
    clear_tasks "$pat"
  fi
else
  control_check="NOT connected"
fi
echo "Control the TV: $control_check"
adb reverse --remove-all || true
adb shell settings put global enable_freeform_support 0
adb shell settings put global force_resizable_activities 0
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && echo "Control the TV on the emulator: $control_check." >> "$GITHUB_STEP_SUMMARY"
exit "$problems"
