#!/usr/bin/env bash
# The app on an emulator with two paired PCs (real PC servers with a stand-in voice, on the runner): the main one is stopped
# and started again while a chapter is read, then both are stopped. Settings screenshots too. Results: the pcs-test release.
T=$(mktemp -d); mkdir -p shots; R=results.md; bad=0
declare -A PORT=([main]=8791 [backup]=8795) PID
start() { LOUDBOOK_STATE=$T/$1 LOUDBOOK_BOOKS=$T/$1-books LOUDBOOK_PORT=${PORT[$1]} python3 -u pc-server/loudbook_server.py serve --fake > "$T/$1.log" 2>&1 & PID[$1]=$!
  for i in $(seq 1 60); do sleep 0.3; grep -q "ready on port" "$T/$1.log" && return; done; echo "the $1 server didn't start"; cat "$T/$1.log"; }
stop() { kill -9 "${PID[$1]}"; wait "${PID[$1]}" 2>/dev/null; }
code() { LOUDBOOK_STATE=$T/$1 LOUDBOOK_PORT=${PORT[$1]} python3 -u pc-server/loudbook_server.py pair > "$T/$1-pair.log" 2>&1 &
  for i in $(seq 1 40); do sleep 0.3; grep -q "Code:" "$T/$1-pair.log" && break; done; sed -n 's/.*Code:[[:space:]]*\([A-Z0-9-]*\).*/\1/p' "$T/$1-pair.log"; }
# (written down as it comes: "adb logcat -d" sometimes came back without a single Loudbook line, see test/chapters/run.sh)
log() { cat "$T/app.log"; }
# wait_for SECONDS PATTERN WHAT: a new log line since the last mark
mark() { FROM=$(log | wc -l); }
wait_for() { for i in $(seq 1 "$1"); do if log | tail -n +$((FROM + 1)) | grep -q "$2"; then echo "ok    $3 (${i} s)" | tee -a $R; return; fi; sleep 1; done; echo "FAIL  $3" | tee -a $R; bad=1; }
shot() { adb shell screencap -p /sdcard/s.png; adb pull /sdcard/s.png "shots/$1.png" > /dev/null; }
# tap_on TEXT: taps the first thing on screen whose text starts so
dump() { adb shell uiautomator dump /sdcard/u.xml > /dev/null 2>&1; adb shell cat /sdcard/u.xml > "$T/u.xml"; }
tap_on() { XY=$(python3 - "$T/u.xml" "$1" <<'P'
import re, sys, html
for t, b in re.findall(r'text="([^"]*)"[^>]*?bounds="([^"]*)"', open(sys.argv[1], encoding="utf-8").read()):
    if sys.argv[2] in html.unescape(t):
        x = list(map(int, re.findall(r'\d+', b))); print((x[0] + x[2]) // 2, (x[1] + x[3]) // 2); break
P
); [ -n "$XY" ] && adb shell input tap $XY; }
# settings NAME TEXT: opens the PC part of Settings, and TEXT must be in it
settings() { adb shell am start -n com.loudbook.app/.MainActivity --ez settings true > /dev/null; sleep 5
  SIZE=$(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1); W=${SIZE%x*}; H=${SIZE#*x}
  for i in $(seq 1 12); do dump; grep -q "Voice on your PC" "$T/u.xml" && break; adb shell input swipe $((W/2)) $((H*7/10)) $((W/2)) $((H*3/10)) 500; sleep 1; done
  grep -q "▾  Voice on your PC" "$T/u.xml" || tap_on "Voice on your PC"     # (the app remembers an open part)
  sleep 2; dump; seen=0
  for i in 1 2 3 4 5; do
    shot "$1-$i"; grep -q "$2" "$T/u.xml" && seen=1
    adb shell input swipe $((W/2)) $((H*6/10)) $((W/2)) $((H*4/10)) 600; sleep 1; dump
  done
  if [ $seen = 1 ]; then echo "ok    settings: $2" | tee -a $R; else echo "FAIL  settings: $2" | tee -a $R; bad=1; fi
  dump; adb shell input keyevent KEYCODE_BACK; sleep 1; }

echo '## Several PCs on the emulator' > $R; echo '```' >> $R
start main; start backup
javac -nowarn -d "$T/out" app/src/com/loudbook/app/PcLink.java app/src/com/loudbook/app/PcPick.java test/pcs/Pair.java
java -cp "$T/out" com.loudbook.app.Pair 8791 "$(code main)" 8795 "$(code backup)" > "$T/lb.xml"
adb root; sleep 3; adb wait-for-device; adb reverse tcp:8000 tcp:8000; adb logcat -G 16M
adb logcat -c; adb logcat -v time 'LoudbookTest:V' 'Loudbook:V' 'AndroidRuntime:E' 'chromium:E' '*:S' > "$T/app.log" 2>/dev/null &
adb install -r build/Loudbook.apk; adb shell pm grant com.loudbook.app android.permission.POST_NOTIFICATIONS
D=/data/data/com.loudbook.app; U=$(adb shell stat -c %u $D | tr -d '\r')
adb shell mkdir -p $D/shared_prefs; adb push "$T/lb.xml" $D/shared_prefs/lb.xml; adb shell "chown -R $U:$U $D/shared_prefs; chmod 771 $D/shared_prefs; chmod 660 $D/shared_prefs/lb.xml; restorecon -R $D/shared_prefs"
READ=(adb shell am start -n com.loudbook.app/.MainActivity -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "http://localhost:8000/pcs.html" --ez play true)
for n in $(seq 1 12); do
  adb uninstall com.loudbook.app > /dev/null; adb install -r build/Loudbook.apk > /dev/null; adb shell pm grant com.loudbook.app android.permission.POST_NOTIFICATIONS
  U=$(adb shell stat -c %u $D | tr -d '\r'); adb shell mkdir -p $D/shared_prefs; adb push "$T/lb.xml" $D/shared_prefs/lb.xml > /dev/null
  adb shell "chown -R $U:$U $D/shared_prefs; chmod 771 $D/shared_prefs; chmod 660 $D/shared_prefs/lb.xml; restorecon -R $D/shared_prefs" > /dev/null
  mark; "${READ[@]}" > /dev/null; wait_for 40 "voice: .* letters in" "fresh install ($n): it reads"
  log | tail -n +$((FROM + 1)) | grep -q "voice: .* letters in" || { shot 0-fresh-$n; { echo "--- log of that start:"; log | tail -n +$((FROM + 1)) | head -60; adb logcat -d -v time | grep -iE "loudbook|ActivityTaskManager|chromium|ANR" | tail -40; } >> $R; }
done
echo '```' >> $R; exit $bad
if log | grep -q "reading on MAINPC"; then echo "ok    the main PC reads, from the old pairing" | tee -a $R; else echo "FAIL  the main PC reads, from the old pairing" | tee -a $R; bad=1; fi
sleep 15; settings 1-main "MAINPC (main PC): in use"
mark; stop main; wait_for 60 "reading on HOMELAB now" "main PC paused: the home lab takes over"
sleep 5; settings 2-backup "HOMELAB (backup): in use"
mark; start main; wait_for 150 "reading on MAINPC now" "main PC back: it takes over again"
mark; stop main; stop backup; wait_for 240 "reading on\|Kokoro loaded" "both off: the phone gets its own voice ready"
wait_for 60 "voice: .* letters in" "and goes on reading"
settings 3-phone "This phone's own voice"
echo '```' >> $R
if log | grep -q "FATAL EXCEPTION"; then echo "FAIL  the app crashed" | tee -a $R; bad=1; fi
{ echo '```'; log | grep -E "PC voice|pc slow|FATAL|AndroidRuntime" | tail -80; echo '```'; } >> $R
kill "${PID[main]}" "${PID[backup]}" 2>/dev/null
exit $bad
