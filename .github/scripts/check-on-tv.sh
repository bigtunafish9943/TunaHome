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

# Whether a command's output has a line like this: has <pattern> <command...>. (Read whole first:
# "command | grep -q" ends the command early once it's found, which pipefail then counts as failed,
# so something that's there would now and then be taken for missing.)
has() {
  local want=$1 out
  shift
  out=$("$@" 2>/dev/null | tr -d '\r')
  grep -qE "$want" <<< "$out"
}
# Whether Android has a controller of this name for apps (its list of input devices, where two
# taken for one show once; the list of raw devices shows both either way)
app_sees() {
  local out
  out=$(adb shell dumpsys input | tr -d '\r' | sed -n '/^Input Reader State/,$p')
  grep -qF ": $1" <<< "$out" && grep -qE "^ +Device -?[0-9]+: $(sed 's/[()]/\\&/g' <<< "$1")\$" <<< "$out"
}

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
# From here on a failure is TunaHome's (or an emulator app's), not the emulator failing to start
mkdir -p "${2:-tv-check}"; touch "${2:-tv-check}/started"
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
if ! has "WhoActivity" adb shell dumpsys activity activities; then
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
if has "TwoUpAppActivity" adb shell dumpsys activity activities; then echo "Two at once app: opens from its link"; else echo "Two at once app: did NOT open from its link"; fi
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
rep() { echo "{\"id\":\"${2:-1}\",\"command\":\"report\",\"report\":[$1]}"; }
wait_ms() { echo "{\"id\":\"${2:-1}\",\"command\":\"delay\",\"duration\":\"$1\"}"; }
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

# Two adapters at once: two controllers, player 1 and player 2, each its own device to Android,
# and a press on the second reaches only the second
# (the third argument: the id it's made with, each its own as TunaHome's are)
two_pad() {
  local id=${3:-1}
  {
    echo "{\"id\":\"$id\",\"command\":\"register\",\"name\":\"$1\",\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$desc]}"
    wait_ms 9000 $id
    if [ "$2" = press ]; then
      rep '"0x02","0x00","0x08","0x00","0x00","0xff","0xff","0x00","0x00","0xff","0xff","0x00","0x00"' $id
      wait_ms 300 $id
      rep '"0x00","0x00","0x08","0x00","0x00","0xff","0xff","0x00","0x00","0xff","0xff","0x00","0x00"' $id
    fi
    wait_ms 4000 $id
  } | timeout 25 adb shell hid - > /dev/null 2>&1
}
# First, for the record, what two with the same id come to (why each player has its own)
two_pad "Same id A" quiet 1 &
two_pad "Same id B" quiet 1 &
sleep 5
echo "Two with the same id: apps see$(app_sees "Same id A" && echo " A")$(app_sees "Same id B" && echo " B")"
wait
two_pad "Xbox 360 Controller (TunaHome)" quiet 1 &
two_pad "Xbox 360 Controller (TunaHome 2)" press 2 &
sleep 4
two_apps=""
app_sees "Xbox 360 Controller (TunaHome)" && app_sees "Xbox 360 Controller (TunaHome 2)" && two_apps="apps-see-both"
adb shell dumpsys input | tr -d '\r' > "$OUT/two-pads.txt"
# (Android's device list: "  7: <name>", then its Path a few lines on)
n1=$(grep -A10 -E "^ +[0-9]+: Xbox 360 Controller \(TunaHome\)\$" "$OUT/two-pads.txt" | grep -oE "/dev/input/event[0-9]+" | head -1)
n2=$(grep -A10 -E "^ +[0-9]+: Xbox 360 Controller \(TunaHome 2\)\$" "$OUT/two-pads.txt" | grep -oE "/dev/input/event[0-9]+" | head -1)
[ -z "$n1$n2" ] && grep -n "TunaHome" "$OUT/two-pads.txt" | head -8
echo "Two pads: player 1 ${n1:-none}, player 2 ${n2:-none}"
two_check=""
if [ -n "$n1" ] && [ -n "$n2" ] && [ "$n1" != "$n2" ]; then
  two_check="two-devices $two_apps"
  adb shell "timeout 8 getevent -l $n2" 2>/dev/null | tr -d '\r' > "$OUT/two-pads-2.txt" &
  adb shell "timeout 8 getevent -l $n1" 2>/dev/null | tr -d '\r' > "$OUT/two-pads-1.txt" &
fi
wait
[ -n "$two_check" ] && grep -qE "(BTN_EAST|BTN_B) +DOWN" "$OUT/two-pads-2.txt" && two_check="$two_check second-press"
[ -n "$two_check" ] && ! grep -qE "BTN_" "$OUT/two-pads-1.txt" && two_check="$two_check first-quiet"
echo "Two Xbox pads:${two_check:- NOT working}"

# A controller left over from before TunaHome restarted is removed by what TunaHome runs for it
{ echo "{\"id\":\"1\",\"command\":\"register\",\"name\":\"Xbox 360 Controller (TunaHome)\",\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$desc]}"; sleep 40; } | timeout 45 adb shell hid - > /dev/null 2>&1 &
ghost_feed=$!
ghost_check=""
for i in $(seq 1 24); do
  sleep 0.5
  has "^ +[0-9]+: Xbox 360 Controller \(TunaHome\)\$" adb shell dumpsys input && { ghost_check="left-over"; break; }
done
adb shell pkill -f com.android.commands.hid
sleep 2
has "^ +[0-9]+: Xbox 360 Controller \(TunaHome" adb shell dumpsys input || ghost_check="$ghost_check removed"
kill $ghost_feed 2>/dev/null; wait $ghost_feed 2>/dev/null
echo "Left-over controller:${ghost_check:- NOT made}"

# When TunaHome ends a controller (its input to the hid tool ends), Android loses it: no ghost
{ echo "{\"id\":\"1\",\"command\":\"register\",\"name\":\"Xbox 360 Controller (TunaHome 3)\",\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$desc]}"; sleep 7; } | timeout 30 adb shell hid - > /dev/null 2>&1 &
end_feed=$!
end_check=""
for i in $(seq 1 10); do
  sleep 0.5
  has "^ +[0-9]+: Xbox 360 Controller \(TunaHome 3\)\$" adb shell dumpsys input && { end_check="made"; break; }
done
sleep 8
has "^ +[0-9]+: Xbox 360 Controller \(TunaHome 3\)\$" adb shell dumpsys input || end_check="$end_check gone"
wait $end_feed 2>/dev/null
echo "Ended controller:${end_check:- NOT made}"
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

# Photos from an Immich server: a stand-in for one runs here (the emulator reaches it at 10.0.2.2),
# connected and an album chosen through the phone page as someone would, on each version's way of
# listing an album. Photos outside the album must never be asked for, whatever the server answers.
here=$(dirname "$0")
python3 "$here/fake-immich.py" 2283 > "$OUT/fake-immich.txt" 2>&1 &
immich_server=$!
trap 'kill $immich_server 2>/dev/null' EXIT
fake() { curl -s --max-time 10 "http://127.0.0.1:2283/$1"; }
immich() { curl -s --max-time 60 -X POST -H "X-Token: $token" -d "$1" http://127.0.0.1:8686/api/immich; }
# What's on screen, looked at a few times (lightning or a fade can be in the way): green is the album
album_shows() {
  local c=""
  for i in 1 2 3 4 5; do
    c=$(adb exec-out screencap | python3 "$here/screen-colours.py")
    echo "  screen: $c" >&2
    [ "$(sed -E 's/green=([0-9]+).*/\1/' <<< "$c")" -ge "${1:-25}" ] && [ "$(sed -E 's/.*magenta=([0-9]+)/\1/' <<< "$c")" -lt 5 ] && return 0
    sleep 3
  done
  return 1
}
immich_failed=0
im() {
  if [ "$2" = ok ]; then echo "IMMICH ok:     $1"; else echo "IMMICH FAILED: $1: $2"; immich_failed=1; fi
}
album=11111111-1111-4111-8111-111111111111
home phone_setup; sleep 5
adb shell uiautomator dump /sdcard/phone.xml > /dev/null 2>&1
code=$(adb shell cat /sdcard/phone.xml | tr -d '\r' | grep -oE 'text="[0-9]{6}"' | grep -oE "[0-9]{6}" | head -1)
adb forward tcp:8686 tcp:8686 > /dev/null || true
token=$(curl -s --max-time 10 -X POST -d "{\"code\":\"$code\"}" http://127.0.0.1:8686/api/login | sed -E 's/.*"token":"([^"]+)".*/\1/')
[ -n "$code" ] && [ -n "$token" ] && im "the phone page signs in" ok || im "the phone page signs in" "code '$code'"
r=$(immich '{"do":"connect","address":"10.0.2.2","key":"no-such-key"}'); grep -q "know that API key" <<< "$r" && im "a wrong key is said to be wrong" ok || im "a wrong key is said to be wrong" "$r"
r=$(immich '{"do":"connect","address":"10.0.2.2:1","key":"good-key"}'); grep -q "answer" <<< "$r" && im "no server there is said" ok || im "no server there is said" "$r"
for v in 2.7 3.0 3.4 4.0; do
  fake "__set?version=$v" > /dev/null
  # (typed without http or the port on one, pasted from a browser on another)
  case $v in 2.7) typed="10.0.2.2" ;; 3.0) typed="http://10.0.2.2:2283/photos" ;; *) typed="10.0.2.2:2283" ;; esac
  r=$(immich "{\"do\":\"connect\",\"address\":\"$typed\",\"key\":\"good-key\"}")
  if grep -q '"TV wall"' <<< "$r" && grep -q '"Shared with me"' <<< "$r" && ! grep -q "good-key" <<< "$r"; then im "Immich $v: connects and lists the albums" ok; else im "Immich $v: connects and lists the albums" "$r"; fi
  r=$(immich "{\"do\":\"pick\",\"ids\":[\"$album\"]}")
  grep -q '"photos":3[,}]' <<< "$r" && im "Immich $v: the album's 3 photos, not its video" ok || im "Immich $v: the album's 3 photos, not its video" "$r"
done
fake "__set?rogue=1" > /dev/null
r=$(immich "{\"do\":\"pick\",\"ids\":[\"$album\"]}"); grep -q "outside the album" <<< "$r" && im "a server that ignores the album: nothing of it used" ok || im "a server that ignores the album: nothing of it used" "$r"
fake "__set?rogue=0" > /dev/null
immich '{"do":"connect","address":"10.0.2.2","key":"small-key"}' > /dev/null
r=$(immich "{\"do\":\"pick\",\"ids\":[\"$album\"]}"); grep -q "asset.read" <<< "$r" && im "a key that may not list photos: which permission is missing" ok || im "a key that may not list photos: which permission is missing" "$r"
immich '{"do":"connect","address":"10.0.2.2","key":"good-key"}' > /dev/null
immich "{\"do\":\"pick\",\"ids\":[\"$album\"]}" > /dev/null
key KEYCODE_BACK
adb shell am start -n "$PKG/.HomeActivity" > /dev/null
shot 30-immich-home 8
album_shows && im "the album is behind the home screen" ok || im "the album is behind the home screen" "not on screen"
# The settings for it, and the key nowhere to be read
home settings_page background; shot 31-immich-settings 4
adb shell uiautomator dump /sdcard/immich.xml > /dev/null 2>&1
has "TV wall" adb shell cat /sdcard/immich.xml && im "settings show the album" ok || im "settings show the album" "not there"
key KEYCODE_BACK
has "good-key" adb logcat -d && im "the key isn't in the TV's log" "it is" || im "the key isn't in the TV's log" ok
# A photo added to the album: on the TV without anyone touching it
fake "__set?add=77" > /dev/null
adb shell am force-stop "$PKG"; sleep 2
adb shell am start -n "$PKG/.HomeActivity" > /dev/null
arrived="didn't come in 100 seconds"
for i in $(seq 20); do sleep 5; has "aaaaaaaa-0000-4000-8000-000000000077/thumbnail" fake __log && { arrived=ok; break; }; done
im "a photo added to the album comes up by itself" "$arrived"
fake __log > "$OUT/immich-asked.txt"
grep -q "bbbbbbbb" "$OUT/immich-asked.txt" && im "no photo outside the album was ever asked for" "$(grep -m1 bbbbbbbb "$OUT/immich-asked.txt")" || im "no photo outside the album was ever asked for" ok

# The screen saver, as the TV would start it
adb shell settings put secure screensaver_components "$PKG/.Screensaver" || true
if adb shell am start -n com.android.systemui/.Somnambulator > /dev/null 2>&1; then
  shot 19-screen-saver 8
  album_shows 50 && im "the album is on the screen saver" ok || im "the album is on the screen saver" "not on screen"
  key KEYCODE_BACK
fi

# The server switched off: the photos already on the TV go on
kill $immich_server 2>/dev/null; wait $immich_server 2>/dev/null
adb shell am force-stop "$PKG"; sleep 2
adb shell am start -n "$PKG/.HomeActivity" > /dev/null; sleep 12
album_shows && im "with the server off, photos on the TV still show" ok || im "with the server off, photos on the TV still show" "not on screen"
shot 32-immich-server-off 1
# Many photos one after another, as a screen saver left on all night shows them: the ones already
# seen are let go of (each is about 12 MB)
memory() { adb shell dumpsys meminfo "$PKG" | tr -d '\r' | grep -m1 -oE "TOTAL( PSS)?:? +[0-9]+" | grep -oE "[0-9]+$"; }
m1=$(memory)
for i in $(seq 30); do home next_background 2>/dev/null; sleep 1.3; done
sleep 4
m2=$(memory)
echo "  memory: ${m1:-?} KB, after 30 more photos ${m2:-?} KB"
if [ -n "$m1" ] && [ -n "$m2" ] && [ $((m2 - m1)) -lt 120000 ]; then im "photos already shown don't pile up in memory" ok; else im "photos already shown don't pile up in memory" "$m1 KB, then $m2 KB"; fi
album_shows && im "and the album is still showing" ok || im "and the album is still showing" "not on screen"

echo "== Immich, as TunaHome said it:"; adb logcat -d -s TunaHome | grep -E "Immich|Background" | tail -12 | cut -c1-200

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
if [ "$immich_failed" = 1 ]; then
  echo "Photos from Immich: something did NOT work (see IMMICH FAILED above)"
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
case " $end_check " in *" made gone "*) ;; *) echo "Ended controller: Android kept it ($end_check)"; problems=1 ;; esac
case " $ghost_check " in *" left-over removed "*) ;; *) echo "Left-over controller: NOT removed ($ghost_check)"; problems=1 ;; esac
for want in two-devices apps-see-both second-press first-quiet; do
  case " $two_check " in
    *" $want "*) ;;
    *) echo "Two Xbox pads: $want did NOT work"; problems=1 ;;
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
# ---------------------------------------------------------------------------------------------
# Every Two at once and controller scenario, through TunaHome's own code. The emulator's debugging
# connection doesn't listen on the network, so a stand-in for it (TunaHome's helper, run as the
# shell) does; everything else is TunaHome as it runs on a TV. Each scenario checks what the TV
# really did (window modes and places, muting, the TV's size) and any failure stops the release.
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
ui_all() {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  adb shell cat /sdcard/ui.xml | tr -d '\r' | grep -oE 'text="[^"]+"' | paste -sd'|'
}
scenarios_failed=0
scenarios_skipped=0
scen() {
  if [ "$2" = ok ]; then
    echo "SCENARIO ok:     $1"
  elif [ -n "${app1:-}" ] && [ "${3:-}" != strict ] && { [ -z "$(place_of "$app1")" ] || [ -z "$(place_of "$app2")" ] \
      || has "Force stopping ($app1|$app2) .*(pkg removed|start failure)|Force finishing activity ($app1|$app2)|Process ($app1|$app2) .*has died" adb logcat -d; }; then
    # One of the emulator's own apps closed itself or stopped (they do, in windows): nothing of
    # TunaHome's to judge. Counted, and said, never passed off as ok.
    echo "SCENARIO skipped: $1 (an app closed itself, stopped, or was being updated: $2)"; scenarios_skipped=$((scenarios_skipped + 1))
    adb logcat -d | grep -E "Force finishing|has died|Force stopping" | grep -E "$app1|$app2" | tail -2 | cut -c1-200 | sed 's/^/    /'
  else
    echo "SCENARIO FAILED: $1: $2"; scenarios_failed=1
    # What was on the screen, and what TunaHome said, to see why
    echo "  tasks now:"; helper tasks | grep "^task" | head -6 | sed 's/^/    /'
    echo "  TunaHome said:"; adb logcat -d -s TunaHome:V | tail -15 | sed 's/^/    /'
    echo "  Android said:"; adb logcat -d | grep -E "ActivityTaskManager|ActivityManager" | grep -E "$app1|$app2" | grep -vE "START u0|Displayed" | tail -12 | cut -c1-260 | sed 's/^/    /'
    echo "  stopped apps:"; adb logcat -d -b crash | grep -E "Process: |FATAL" | tail -4 | sed 's/^/    /'
  fi
}
# A task's mode and place from the helper: "<mode> <l> <t> <r> <b>"
place_of() { helper tasks | grep -E "^task [0-9]+ $1 " | head -1 | cut -d' ' -f4-8; }
# Which of the two is in front (has the remote)
front_of() { helper tasks | grep -E "^task [0-9]+ ($app1|$app2) " | head -1 | cut -d' ' -f3; }
muted() { adb shell appops get "$1" PLAY_AUDIO | tr -d '\r' | grep -q "PLAY_AUDIO: ignore"; }
override() { adb shell wm density | tr -d '\r' | grep -oE "Override density: [0-9]+" | grep -oE "[0-9]+"; }
# Straight to the see-through Two at once menu, as the remote's shortcuts do (the home screen
# would cover both windows, and some apps close when covered)
two() {
  local IFS_=$IFS
  # Each step judged by what happened during it (an app stopped earlier doesn't excuse a later step)
  adb logcat -c || true
  case "$1" in
    end) adb shell am start -n "$PKG/.TwoUpActivity" --ez two_up_end true > /dev/null ;;
    *,*) IFS=, read -r a b l <<< "$1"; IFS=$IFS_
         adb shell am start -n "$PKG/.TwoUpActivity" --es two_up_first "$a" --es two_up_second "$b" --ei two_up_layout "${l:-0}" > /dev/null ;;
    *) adb shell am start -n "$PKG/.TwoUpActivity" --es two_up_command "$1" > /dev/null ;;
  esac
  sleep "${2:-6}"
}
# Windows of the two, as Android has them now (finishing tasks left out)
windows_left() { helper tasks | grep -E "^task [0-9]+ ($app1|$app2) 5 " | head -1; }

if [ -n "${app2:-}" ]; then
  # Apps that stay open when covered (the TV's own Settings and Play Store close themselves)
  all_apps=$(adb shell cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER \
    | tr -d '\r' | grep -oE '[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+' | cut -d/ -f1 | grep -v "^$PKG\$" | sort -u)
  echo "TV apps: $(echo $all_apps)"
  if echo "$all_apps" | grep -q "^com.google.android.youtube.tv$"; then
    app1=com.google.android.youtube.tv
    app2=$(echo "$all_apps" | grep -vE "^(com.google.android.youtube.tv|com.android.tv.settings)$" | head -1)
    [ -z "$app2" ] && app2=com.android.tv.settings
  fi
  pat="$app1|$app2"
  echo "Scenarios with: $app1 and $app2"
  adb shell settings put secure enabled_accessibility_services "$PKG/$PKG.HomeButtonService"
  adb shell settings put secure accessibility_enabled 1
  adb shell settings put global enable_freeform_support 0
  adb shell settings put global force_resizable_activities 0
  adb logcat -c || true
  adb shell "CLASSPATH=$apk nohup app_process /system/bin com.tunastream.home.ShellTool test-adbd 5555 > /data/local/tmp/test-adbd.log 2>&1 &"
  sleep 4
  echo "Stand-in: $(adb shell cat /data/local/tmp/test-adbd.log | tr -d '\r' | head -2)"

  # 1. Control the TV sees the connection
  home tv_control; sleep 5
  if ui_all | grep -q "TunaHome can control the TV"; then scen "Control the TV connects" ok; else scen "Control the TV connects" "$(ui_all | cut -c1-200)" strict; fi
  key KEYCODE_BACK

  # 2. Side by side, with the second already open full screen
  adb shell monkey -p "$app2" -c android.intent.category.LEANBACK_LAUNCHER 1 > /dev/null 2>&1; sleep 4
  two "$app1,$app2,1" 14
  [ "$(adb shell settings get global enable_freeform_support | tr -d '\r')" = 1 ] && scen "it turns the window settings on" ok || scen "it turns the window settings on" "still off" strict
  t=$(adb shell settings get global adb_allowed_connection_time | tr -d '\r')
  [ "$t" = 0 ] && scen "the TV stops forgetting TunaHome after a week" ok || scen "the TV stops forgetting TunaHome after a week" "adb_allowed_connection_time=$t" strict
  p1=$(place_of "$app1"); p2=$(place_of "$app2")
  [ "$p1" = "5 0 273 948 806" ] && scen "side by side: first window" ok || scen "side by side: first window" "$p1"
  [ "$p2" = "5 972 273 1920 806" ] && scen "side by side: second (was open) window" ok || scen "side by side: second (was open) window" "$p2"
  [ "$(override)" = 160 ] && scen "fit: drawn at 160 dpi" ok || scen "fit: drawn at 160 dpi" "override $(override)"
  shot 30-scenario-side-by-side 1

  # 3. Sound
  two sound:1 5
  if ! muted "$app1" && muted "$app2"; then scen "sound from the first only" ok; else scen "sound from the first only" "wrong apps muted"; fi
  two sound:2 5
  if muted "$app1" && ! muted "$app2"; then scen "sound from the second only" ok; else scen "sound from the second only" "wrong apps muted"; fi
  two sound:0 5
  if ! muted "$app1" && ! muted "$app2"; then scen "sound from both" ok; else scen "sound from both" "still muted"; fi

  # 4. Swapping the remote, from the menu and with Back held on a remote (a stand-in remote button)
  # Judged by what TunaHome says it did (from one app to the other) and whether that one is then in front
  sleep 3; two switch 6; after=$(front_of)
  said=$(adb logcat -d -s TunaHome:I | grep -oE "the remote from [a-z0-9.]+ to [a-z0-9.]+" | tail -1)
  from=$(echo "$said" | awk '{print $4}'); to=$(echo "$said" | awk '{print $6}')
  [ -n "$to" ] && [ "$from" != "$to" ] && [ "$after" = "$to" ] && scen "swap the remote" ok || scen "swap the remote" "said '$said', in front after: $after"
  {
    echo '{"id":"7","command":"register","name":"Remote for the check","vid":"0x18d1","pid":"0x7777","bus":"usb","descriptor":["0x05","0x0c","0x09","0x01","0xa1","0x01","0x0a","0x24","0x02","0x15","0x00","0x25","0x01","0x75","0x01","0x95","0x01","0x81","0x02","0x75","0x07","0x95","0x01","0x81","0x03","0xc0"]}'
    echo '{"id":"7","command":"delay","duration":"3000"}'
    echo '{"id":"7","command":"report","report":["0x01"]}'
    echo '{"id":"7","command":"delay","duration":"900"}'
    echo '{"id":"7","command":"report","report":["0x00"]}'
    echo '{"id":"7","command":"delay","duration":"3000"}'
  } | timeout 15 adb shell hid - > /dev/null 2>&1
  held=$(front_of)
  [ -n "$after" ] && [ "$held" != "$after" ] && scen "holding Back swaps the remote" ok || scen "holding Back swaps the remote" "$after then $held"

  # 4b. Sound follows the remote: after a swap, only the one that got the remote has sound
  two sound:3 5; two switch 6
  to=$(adb logcat -d -s TunaHome:I | grep -oE "the remote from [a-z0-9.]+ to [a-z0-9.]+" | tail -1 | awk '{print $6}')
  other=$app1; [ "$to" = "$app1" ] && other=$app2
  if [ -n "$to" ] && ! muted "$to" && muted "$other"; then scen "sound follows the remote" ok; else scen "sound follows the remote" "remote to '$to'; muted: $(muted "$app1" && echo first) $(muted "$app2" && echo second)"; fi
  # 4c. Swap the sound: it moves to the one that hadn't got it, and stays there
  two soundswap 5
  if muted "$to" && ! muted "$other"; then scen "swap the sound" ok; else scen "swap the sound" "muted: $(muted "$app1" && echo first) $(muted "$app2" && echo second)"; fi
  two soundswap 5
  if ! muted "$to" && muted "$other"; then scen "swap the sound back" ok; else scen "swap the sound back" "muted: $(muted "$app1" && echo first) $(muted "$app2" && echo second)"; fi
  two sound:0 4

  # 5. In a corner: the first full screen, the second in the top right (medium), then bottom right (small)
  two layout:3 8
  p1=$(place_of "$app1"); p2=$(place_of "$app2")
  [ "${p1%% *}" = 1 ] && scen "corner: the big one full screen" ok || scen "corner: the big one full screen" "$p1"
  [ "$p2" = "5 1239 48 1872 404" ] && scen "corner: top right, medium" ok || scen "corner: top right, medium" "$p2"
  [ "$(front_of)" = "$app2" ] && scen "corner: the corner one on top" ok || scen "corner: the corner one on top" "$(front_of)"
  # The remote to the big one, and back
  focus_on() { adb shell dumpsys window | tr -d '\r' | grep -E "mCurrentFocus=" | head -1; }
  # Which of the two is drawn on top (Android lists windows top first; the task list is by use, not by order on screen)
  top_window() { adb shell dumpsys window windows | tr -d '\r' | grep -oE "Window #[0-9]+ Window\{[0-9a-f]+ u0 [a-zA-Z0-9_.]+" | grep -E " ($app1|$app2)\$" | head -1 | awk '{print $NF}'; }
  two switch 6
  echo "  focus: $(focus_on)"
  top=$(top_window); f=$(focus_on)
  shot 31b-scenario-corner-remote-on-big 1
  echo "$f" | grep -q "$app1" && scen "corner: remote to the big one" ok || scen "corner: remote to the big one" "on top: $top; $f"
  [ "$top" = "$app1" ] && scen "corner: the one with the remote in front" ok || scen "corner: the one with the remote in front" "on top: $top"
  two switch 6
  top=$(top_window); f=$(focus_on)
  [ "$top" = "$app2" ] && echo "$f" | grep -q "$app2" && scen "corner: remote back to the corner one" ok \
    || scen "corner: remote back to the corner one" "on top: $top; $f"
  two corner:2:0 6
  p2=$(place_of "$app2")
  [ "$p2" = "5 1392 762 1872 1032" ] && scen "corner: bottom right, small" ok || scen "corner: bottom right, small" "$p2"
  shot 31-scenario-corner 1

  # 6. Swap places: the first goes in the corner
  two swap 8
  p1=$(place_of "$app1"); p2=$(place_of "$app2")
  [ "$p1" = "5 1392 762 1872 1032" ] && [ "${p2%% *}" = 1 ] && scen "swap places" ok || scen "swap places" "$p1 / $p2"
  two swap 8

  # 7. Fit off and on again
  two fit:0 5
  [ -z "$(override)" ] && scen "fit off: the TV's own size" ok || scen "fit off: the TV's own size" "override $(override)"
  two fit:1 5
  [ -n "$(override)" ] && scen "fit on again" ok || scen "fit on again" "no override"

  # 8. Turn off: every window full screen, the TV's own size, all sound back
  two sound:1 4
  two end 10
  if [ -n "$(windows_left)" ]; then scen "turn off: all full screen" "a window is left: $(windows_left)"; else scen "turn off: all full screen" ok; fi
  [ -z "$(override)" ] && scen "turn off: the TV's own size" ok || scen "turn off: the TV's own size" "override $(override)"
  if ! muted "$app1" && ! muted "$app2"; then scen "turn off: sound back" ok; else scen "turn off: sound back" "still muted"; fi

  # 9. A third app opened while it's on ends it
  third=$(adb shell cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER \
    | tr -d '\r' | grep -oE '[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+' | cut -d/ -f1 | grep -vE "^($PKG|$app1|$app2)\$" | sort -u | head -1)
  if [ -n "$third" ]; then
    two "$app1,$app2,1" 14
    adb shell monkey -p "$third" -c android.intent.category.LEANBACK_LAUNCHER 1 > /dev/null 2>&1; sleep 10
    if [ -n "$(windows_left)" ]; then scen "another app ($third) ends it" "windows left: $(windows_left)"; else scen "another app ($third) ends it" ok; fi
    [ -z "$(override)" ] && scen "another app: the TV's own size" ok || scen "another app: the TV's own size" "override $(override)"
  else
    echo "SCENARIO skipped: another app ends it (no third app on this emulator)"
  fi

  # 9b. A pair started while another is on (as a saved pair's card does): the app that isn't in the
  # new pair gets its sound back, though it filled the screen, and its going away ends nothing
  if [ -n "$third" ]; then
    clear_tasks "$third"
    two "$app1,$app2,3" 14
    two sound:2 5
    before=$(muted "$app1" && echo muted || echo "not muted")
    two "$app2,$third,1" 16
    sleep 3
    if [ "$before" = muted ] && ! muted "$app1"; then scen "a pair replaced by another: its sound back" ok; else scen "a pair replaced by another: its sound back" "$before before; $(muted "$app1" && echo "still muted after" || echo "not muted after")"; fi
    if has "Two at once: $app1 opened on top" adb logcat -d -s TunaHome:I; then scen "a pair replaced by another: stays on" "the old app ended it" strict; else scen "a pair replaced by another: stays on" ok; fi
    p1=$(place_of "$app2")
    [ "${p1%% *}" = 5 ] && scen "a pair replaced by another: in its window" ok || scen "a pair replaced by another: in its window" "$p1"
    two end 10
    two sound:0 4
    if muted "$app1" || muted "$app2" || muted "$third"; then scen "a pair replaced by another: all sound back at the end" "still muted: $(for x in "$app1" "$app2" "$third"; do muted "$x" && echo "$x"; done)" strict; else scen "a pair replaced by another: all sound back at the end" ok; fi
  fi

  # 9c. The TV's size changing while the see-through menu is up (starting Two at once does that):
  # the menu stays the one it was, instead of being made again over the apps
  adb logcat -b events -c > /dev/null 2>&1 || true
  adb shell am start -n "$PKG/.TwoUpActivity" > /dev/null; sleep 5
  adb shell wm density 200; sleep 4
  again=$(adb logcat -d -b events | tr -d '\r' | grep -E "relaunch" | grep "TwoUpActivity" | head -1)
  shown=$(ui_all)
  key KEYCODE_BACK
  adb shell wm density reset; sleep 3
  if [ -n "$again" ]; then scen "the menu stays through a change of size" "made again: $again" strict
  elif [ -z "$shown" ]; then scen "the menu stays through a change of size" "nothing on screen" strict
  else scen "the menu stays through a change of size" ok; fi

  # 10. One big and one small (the third app closed first, so it can't come back to the front)
  [ -n "$third" ] && clear_tasks "$third"
  two "$app1,$app2,0" 14
  p1=$(place_of "$app1")
  [ "${p1%% *}" = 5 ] && scen "one big, one small" ok || scen "one big, one small" "$p1"
  # The Two at once app opened while it's on leaves both windows on screen (see-through)
  adb shell am start -n "$PKG/.TwoUpAppActivity" > /dev/null; sleep 6
  shot 32-scenario-app-over-windows 1
  v1=$(place_of "$app1"); v2=$(place_of "$app2")
  [ "${v1%% *}" = 5 ] && [ "${v2%% *}" = 5 ] && scen "the Two at once app over both windows" ok || scen "the Two at once app over both windows" "$v1 / $v2"
  key KEYCODE_BACK
  two end 10

  # 11. The self-test, on the Controller page
  home controller; sleep 4
  tap_text 'Self-test' > /dev/null; sleep 14
  said=$(ui_all)
  echo "$said" | grep -q "✓ The TV's debugging connection answers" && scen "self-test: connection" ok || scen "self-test: connection" "$(echo "$said" | grep -oE '[✓✗][^&|]*' | head -4 | paste -sd';')"
  echo "$said" | grep -q "✓ The TV makes the controller TunaHome hands it" && scen "self-test: the TV makes a controller" ok || scen "self-test: the TV makes a controller" "not shown"
  echo "$said" | grep -q "✓ The TV can have two controllers at once" && scen "self-test: two controllers at once" ok || scen "self-test: two controllers at once" "not shown" strict
  echo "$said" | grep -q "✓ The window helper for Two at once answers" && scen "self-test: window helper" ok || scen "self-test: window helper" "not shown"
  # USB access without a question: the TV's USB service answers the helper as the shell (no
  # adapters on the emulator, so none to give access to, but the way there must work)
  uid=$(adb shell dumpsys package $PKG | tr -d '\r' | grep -oE "userId=[0-9]+" | head -1 | cut -d= -f2)
  grant=$(helper "usb-grant $PKG $uid" | tail -1)
  [ "$grant" = ok ] && scen "USB access through the TV" ok || scen "USB access through the TV" "$grant" strict
  key KEYCODE_BACK; key KEYCODE_BACK

  adb shell "pkill -f test-adbd" > /dev/null 2>&1 || true
  adb shell settings put global enable_freeform_support 0
  adb shell settings put global force_resizable_activities 0
  adb shell wm density reset
  # Nothing stopped along the way
  adb logcat -d -b crash > "$OUT/crash-scenarios.txt" || true
  if grep -q "Process: $PKG" "$OUT/crash-scenarios.txt"; then
    echo "TunaHome stopped with an error during the scenarios:"; grep -A 30 "Process: $PKG" "$OUT/crash-scenarios.txt" | head -60
    scenarios_failed=1
  fi

  # 12. Stopped (on purpose here) while running with no screen at all, started by a controller's
  # message: the reason is still on file afterwards. Last, as it leaves a stop in the log.
  adb shell input keyevent KEYCODE_HOME; sleep 2
  adb shell am force-stop "$PKG"; sleep 3
  adb shell am broadcast --include-stopped-packages -n "$PKG/.XboxPadReceiver" -a "$PKG.CONTROLLER_TAKE_BACK" > /dev/null; sleep 3
  if [ -z "$(adb shell pidof $PKG | tr -d '\r')" ]; then
    echo "SCENARIO FAILED: a stop with no screen open is on file: TunaHome didn't start for the message"; scenarios_failed=1
  else
    screens=$(adb shell dumpsys activity activities | tr -d '\r' | grep -cE "\* Hist .*$PKG/")
    adb logcat -c || true
    adb shell am crash "$PKG"; sleep 6
    adb shell am start -n "$PKG/.TwoUpAppActivity" > /dev/null; sleep 6
    if has "Last problem on file: .*thread main" adb logcat -d -s TunaHome:I; then scen "a stop with no screen open is on file" ok; else scen "a stop with no screen open is on file" "nothing noted ($screens screens were open)" strict; fi
  fi
fi
echo "Scenarios: failed=$scenarios_failed skipped=$scenarios_skipped"
[ "$scenarios_failed" = 0 ] || problems=1
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && echo "Scenarios: $( [ "$scenarios_failed" = 0 ] && echo "none failed ($scenarios_skipped skipped: an emulator app closed itself)" || echo 'some FAILED, see the log' )." >> "$GITHUB_STEP_SUMMARY"
exit "$problems"
