#!/bin/bash
# Several paired PCs: two real PC servers (with a stand-in voice) are stopped, frozen and started again while the app's own
# voice code reads (SeveralTest.java). Needs python3 with cryptography and numpy, and Java.
set -u
cd "$(dirname "$0")/../.."
T=$(mktemp -d); PY=${PYTHON:-python3}
S=app/src/com/loudbook/app
javac -nowarn -d "$T/out" -sourcepath pc-server/test/fake:test/jvm:app/src pc-server/test/SeveralTest.java test/unit/com/loudbook/app/BuildInfo.java 2>"$T/javac.log" || { cat "$T/javac.log"; exit 1; }
declare -A PORT=([main]=8791 [backup]=8795) PID
start() { LOUDBOOK_STATE=$T/$1 LOUDBOOK_BOOKS=$T/$1-books LOUDBOOK_PORT=${PORT[$1]} $PY -u pc-server/loudbook_server.py serve --fake > "$T/$1.log" 2>&1 & PID[$1]=$!
  for i in $(seq 1 60); do sleep 0.2; grep -q "ready on port" "$T/$1.log" && return; done; echo "the $1 server didn't start"; cat "$T/$1.log"; exit 1; }
code() { LOUDBOOK_STATE=$T/$1 LOUDBOOK_PORT=${PORT[$1]} $PY -u pc-server/loudbook_server.py pair > "$T/$1-pair.log" 2>&1 & PAIRS="${PAIRS:-} $!"
  for i in $(seq 1 40); do sleep 0.25; grep -q "Code:" "$T/$1-pair.log" && break; done
  sed -n 's/.*Code:[[:space:]]*\([A-Z0-9-]*\).*/\1/p' "$T/$1-pair.log"; }
start main; start backup
code main > "$T/c1"; code backup > "$T/c2"
timeout 400 java -cp "$T/out" com.loudbook.app.SeveralTest "$T" 8791 "$(cat "$T/c1")" 8795 "$(cat "$T/c2")" & J=$!
while kill -0 $J 2>/dev/null; do
  if [ -f "$T/cmd" ]; then
    read -r who what < "$T/cmd"
    case $what in
      stop) kill -9 "${PID[$who]}" 2>/dev/null; wait "${PID[$who]}" 2>/dev/null;;
      start) start "$who";;
      freeze) kill -STOP "${PID[$who]}";;
      thaw) kill -CONT "${PID[$who]}";;
    esac
    rm -f "$T/cmd"
  fi
  sleep 0.05
done
wait $J; rc=$?
grep -q "started reading for a phone" "$T/backup.log" && echo "ok   the backup says in its log when a phone starts reading with it" || { echo "FAIL the backup's log does not say that a phone started reading"; rc=1; }
kill -CONT "${PID[main]}" "${PID[backup]}" 2>/dev/null; kill "${PID[main]}" "${PID[backup]}" ${PAIRS:-} 2>/dev/null
[ $rc -eq 0 ] || for l in main backup; do echo "--- $l server"; tail -20 "$T/$l.log"; done
exit $rc
