#!/usr/bin/env bash
# Tests that a classic scripts/takx-session.sh session leaves plugins/ as it found it (#244), with no TAKX: a fake
# install in a temp dir (baseline jars plus two of "the owner's own" jars with old mtimes), a fake TAKX that records the
# jars it saw and writes the probe's results, and a stub systemd-run for the owner's restart. Every exit path is
# driven end to end: pass, fail, cap, interrupt (SIGTERM), a session SIGKILLed mid-run and put right by the next
# session, one SIGKILLed and put right by --hold, and a session whose owner's jar was changed while set aside (no
# restart of the owner's TAKX with a different plugin set). Recoveries also sort unknown jars by the killed session's
# heartbeat (#249): what its --cmd dropped into plugins/ is quarantined, what the owner added after the kill stays. After each, plugins/ must equal its listing from before
# (names, sizes, mtimes, sha256s, read here with find/sha256sum, not with the script's own code), and the owner's TAKX
# must have been restarted with the owner's plugins.
# Without the owner's display (#256), --hold, a classic session due to restart the owner's TAKX, and a waiter giving up
# refuse before anything is stopped: the owner's fake TAKX stays the same process.
#
# The script runs as a copy whose classic TAKX pattern matches only this test's fake TAKX (its argv[0] in the temp
# dir), so the machine's real TAKX is never counted, stopped or restarted, whatever runs here.
#
#   scripts/test/takx-session-owner-plugins.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/takx-owner-plugins.XXXXXX")
T=$WORK/takx
# Only processes whose command line is this test's fake TAKX are ever signalled.
ours() { pgrep -u "$(id -u)" -f -- "^$WORK/takx/jre/bin/java " || true; }
BG=()
cleanup() {
  local p
  for p in "${BG[@]+"${BG[@]}"}"; do kill -KILL "$p" 2>/dev/null; done
  for p in $(ours); do kill -KILL "$p" 2>/dev/null; done
  rm -rf "$WORK"
}
trap cleanup EXIT

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; [ -n "${LAST:-}" ] && sed 's/^/     | /' "$LAST" 2>/dev/null | tail -12; }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }

# The real TAKX on this machine, if any (by its executable): it must be the same process at the end.
REAL_BEFORE=""
for p in $(pgrep -x java); do [ "$(readlink "/proc/$p/exe" 2>/dev/null)" = /opt/TAKX/jre/bin/java ] && REAL_BEFORE="$REAL_BEFORE $p"; done

# --- the fake install
mkdir -p "$T/plugins" "$T/conf" "$T/jre/bin" "$WORK/owner/ProjectData" "$WORK/bin" "$WORK/jars"
echo '<preferences/>' >"$T/conf/DefaultProgramProperties.xml"
echo "-Dprojectdata.dir=$WORK/owner" >"$T/common.vmoptions"
echo '<owner prefs/>' >"$WORK/owner/ProjectData/ProgramProperties.xml"
: >"$WORK/baseline.txt"
for n in stock-a stock-b stock-c; do
  head -c 2048 /dev/urandom >"$T/plugins/plugin.$n.jar"
  echo "$(sha256sum "$T/plugins/plugin.$n.jar" | cut -d' ' -f1) plugin.$n.jar" >>"$WORK/baseline.txt"
done
touch -d '2025-06-01 10:00:00' "$T/plugins"/plugin.stock-*.jar
# The owner's own jars: not in the baseline, with old mtimes (nanoseconds too) the restore must keep.
head -c 3000 /dev/urandom >"$T/plugins/plugin.owner-a-0.1.0.jar"; touch -d '2026-01-02 03:04:05.123456789' "$T/plugins/plugin.owner-a-0.1.0.jar"
head -c 5000 /dev/urandom >"$T/plugins/plugin.owner-b-0.1.0.jar"; touch -d '2026-02-03 04:05:06.987654321' "$T/plugins/plugin.owner-b-0.1.0.jar"
cp -p "$T/plugins/plugin.owner-a-0.1.0.jar" "$WORK/owner-a.orig"; cp -p "$T/plugins/plugin.owner-b-0.1.0.jar" "$WORK/owner-b.orig"
# Jars under test: one new, one with the name of an owner's jar but other bytes.
head -c 1000 /dev/urandom >"$WORK/jars/plugin.probe-0.1.0.jar"
head -c 1500 /dev/urandom >"$WORK/jars/plugin.owner-a-0.1.0.jar"

# The fake TAKX: the launcher execs a JVM stand-in whose argv[0] is <install>/jre/bin/java and whose command line has
# TAKX's main class. It records the jars it saw (sha256 name), writes "Loaded core services" to takx.log, and a
# session's TAKX writes the probe's results as $T/mode says (pass, fail, or nothing).
cat >"$T/TAKX" <<'EOF'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
pd=owner
for a in "$@"; do case $a in -J-Dprojectdata.dir=*) pd=${a#-J-Dprojectdata.dir=} ;; esac; done
exec -a "$D/jre/bin/java" bash "$D/jvm.sh" "-Dprojectdata.dir=$pd" install4j.org.jboss.modules.Main_TAKX
EOF
cat >"$T/jvm.sh" <<'EOF'
D="$(cd "$(dirname "$0")" && pwd)"
kind=session; [ "$1" = -Dprojectdata.dir=owner ] && kind=owner
(cd "$D/plugins" && sha256sum -- *.jar) >"$D/seen.$kind.$$"
trap 'exit 0' TERM
echo "$(date) Loaded core services" >>"$D/takx.log"
if [ "$kind" = session ] && [ -n "${TAKX_REACTIVE_RESULTS_DIR:-}" ]; then
  m=$(cat "$D/mode" 2>/dev/null)
  if [ "$m" = pass ] || [ "$m" = fail ]; then
    printf '{"plugin":"p","checks":[{"id":"a","status":"%s"}]}' "$m" >"$TAKX_REACTIVE_RESULTS_DIR/p.json.tmp" &&
      mv "$TAKX_REACTIVE_RESULTS_DIR/p.json.tmp" "$TAKX_REACTIVE_RESULTS_DIR/p.json"
  fi
fi
while :; do sleep 1 & wait $!; done
EOF
chmod +x "$T/TAKX"

# The stub systemd-run (the owner's restart, #233): runs the command detached, in the working directory, with only the
# -E variables and default signal dispositions (as a unit starts; the session calls it from cleanup, where it ignores
# SIGTERM), and records each call.
cat >"$WORK/bin/systemd-run" <<'STUB'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
printf '%s\n' "$*" >>"$D/systemd-run.calls"
envs=(PATH=/usr/bin:/bin) wd=/
while [ $# -gt 0 ]; do
  case $1 in --) shift; break ;; -E) envs+=("$2"); shift 2 ;; -p) shift 2 ;; --working-directory=*) wd=${1#*=}; shift ;; *) shift ;; esac
done
setsid bash -c 'cd "$1" && shift && exec env --default-signal=INT,TERM,HUP -i "$@"' unit "$wd" "${envs[@]}" "$@" </dev/null >/dev/null 2>&1 &
exit 0
STUB
# A display that "answers" (unless $WORK/display-dead exists, #256): the fake TAKX opens no window, and the real display is
# never probed.
printf '#!/bin/sh\n[ -e "%s/display-dead" ] && exit 1\nexit 0\n' "$WORK" >"$WORK/bin/xdpyinfo"
chmod +x "$WORK/bin/systemd-run" "$WORK/bin/xdpyinfo"
# A stub Xvfb (only on PATH where a case says so, #256): writes its display number to the -displayfd fd and runs, as in
# takx-session-display.test.sh; records each start. With xvfb-bin/start-owner it first starts the fake owner's TAKX, as
# an owner starting TAKX by hand between a session's first check and its stop would (review round 1 on PR #258).
# xauth succeeds without an X server.
mkdir -p "$WORK/xvfb-bin"
cat >"$WORK/xvfb-bin/Xvfb.in" <<'EOF'
#!/usr/bin/env bash
W=@WORK@
echo "$$" >>"$W/xvfb-bin/started"
if [ -e "$W/xvfb-bin/start-owner" ]; then
  (cd "$W/takx" && setsid ./TAKX </dev/null >/dev/null 2>&1 3>&- &)
  for _ in $(seq 50); do pgrep -f -- "^$W/takx/jre/bin/java " >/dev/null && break; sleep 0.1; done
fi
d=""; for a in "$@"; do case $a in :*) d=${a#:} ;; esac; done
echo "$d" >&3; exec sleep 600
EOF
W=$WORK awk '{ gsub("@WORK@", ENVIRON["W"]); print }' "$WORK/xvfb-bin/Xvfb.in" >"$WORK/xvfb-bin/Xvfb" && rm -f "$WORK/xvfb-bin/Xvfb.in"
printf '#!/bin/sh\nexit 0\n' >"$WORK/xvfb-bin/xauth"
chmod +x "$WORK/xvfb-bin/Xvfb" "$WORK/xvfb-bin/xauth"

# The script under test, with only its classic TAKX pattern narrowed to this test's fake.
mkdir -p "$WORK/script"
WRE=$(printf '%s' "$WORK" | sed 's/[][\.*^$+?(){}|]/\\&/g')
PAT_LINE="readonly TAKX_PATTERN='^$WRE/takx/jre/bin/java .*install4j\\.org\\.jboss\\.modules\\.Main_TAKX'"
PAT_LINE=$PAT_LINE awk '/^readonly TAKX_PATTERN=/ { print ENVIRON["PAT_LINE"]; next } { print }' "$REPO/scripts/takx-session.sh" >"$WORK/script/takx-session.sh"
chmod +x "$WORK/script/takx-session.sh"
S=$WORK/script/takx-session.sh
[ "$(diff "$REPO/scripts/takx-session.sh" "$S" | grep -c '^[<>]')" = 2 ] && grep -qF "readonly TAKX_PATTERN='^$WRE/takx/jre/bin/java " "$S" &&
  ok "the copy differs from the script in its TAKX pattern only" || { bad "script copy: $(diff "$REPO/scripts/takx-session.sh" "$S")"; exit 1; }

export TAKX_HOME=$T TAKX_BASELINE=$WORK/baseline.txt TAKX_STATE_DIR=$WORK/state TAKX_OWNER_STATE_DIR=$WORK/ownerstate TAKX_LOCK_FILE=$WORK/lock \
  TAKX_SESSION_ROOT=$WORK/sessions TAKX_QUARANTINE_DIR=$WORK/quarantine TAKX_HANDOVER_DIR=$WORK/handover \
  TAKX_SPIKE_HOME=$WORK/spike TAKX_SLOTS_DIR=$WORK/slots TAKX_SESSION_DISPLAY=real TAKX_SYSTEMD_RUN=$WORK/bin/systemd-run \
  TAKX_HEARTBEAT_SECS=1 TAKX_HEARTBEAT_MARGIN=2 TAKX_LOCK_WAIT=20 TAKX_SESSION_CAP=60 TAKX_START_TIMEOUT=20 TAKX_OWNER_DISPLAY_WAIT=1 DISPLAY=:199 PATH=$WORK/bin:$PATH
unset XAUTHORITY
ARGS=(--jar "$WORK/jars/plugin.probe-0.1.0.jar" --jar "$WORK/jars/plugin.owner-a-0.1.0.jar" --app 'a.b/C' --expect p)

# plugins/ as the test reads it: name, size, mtime (ns), sha256 of every entry.
listing() { (cd "$T/plugins" && find . -mindepth 1 -maxdepth 1 -printf '%f %s %T@ ' -exec sha256sum {} \; | awk '{print $1, $2, $3, $4}' | LC_ALL=C sort); }
BEFORE=$(listing)
[ "$(wc -l <<<"$BEFORE")" = 5 ] || { bad "fake install: $BEFORE"; exit 1; }
OWNER_SET=$(cd "$T/plugins" && sha256sum -- *.jar)

start_owner() { (cd "$T" && setsid ./TAKX </dev/null >/dev/null 2>&1 &); for _ in $(seq 50); do [ -n "$(ours)" ] && break; sleep 0.1; done; }
owner_pid() { local p; for p in $(ours); do grep -qa -- '-Dprojectdata.dir=owner' "/proc/$p/cmdline" && echo "$p"; done; }
wait_owner() { for _ in $(seq 100); do [ -n "$(owner_pid)" ] && [ -n "$(ls "$T"/seen.owner.* 2>/dev/null)" ] && return 0; sleep 0.1; done; return 1; }
reset_seen() { rm -f "$T"/seen.*; }
seen_session() { cat "$(ls -t "$T"/seen.session.* 2>/dev/null | head -n1)" 2>/dev/null; }
seen_owner() { cat "$(ls -t "$T"/seen.owner.* 2>/dev/null | head -n1)" 2>/dev/null; }
# The heartbeat of a session (#249) whose record is in this test's dirs (never another's: its arguments name $WORK).
heartbeat_pids() { pgrep -u "$(id -u)" -f -- "takx-session-heartbeat [0-9]+:[0-9]+ $WORK/ownerstate/owner-plugins " || true; }
wait_log() { local t=0; until grep -q -- "$2" "$1" 2>/dev/null; do sleep 0.2; t=$((t + 1)); [ $t -ge $(($3 * 5)) ] && return 1; done; return 0; }

# What must hold after every session that ends with the owner's TAKX restarted.
restored() { # restored NAME OUT
  local now; now=$(listing)
  [ "$now" = "$BEFORE" ] && ok "$1: plugins/ equals its listing from before (names, sizes, mtimes, sha256s)" || bad "$1: plugins/ differs: $(diff <(echo "$BEFORE") <(echo "$now") | grep '^[<>]' | tr '\n' ';')"
  [ ! -e "$WORK/ownerstate/owner-plugins" ] && [ -z "$(ls -d "$WORK"/quarantine/*-owner-plugins-* 2>/dev/null)" ] && ok "$1: record removed, nothing left set aside" || bad "$1: leftovers: $(ls "$WORK/state" "$WORK/quarantine" 2>/dev/null | tr '\n' ' ')"
  wait_owner && [ "$(seen_owner)" = "$OWNER_SET" ] && ok "$1: the owner's TAKX was restarted with the owner's plugins" || bad "$1: owner's TAKX saw: $(seen_owner | awk '{print $2}' | tr '\n' ' ')"
  [ "$(ours | wc -l)" = 1 ] && ok "$1: only the owner's TAKX is running" || bad "$1: $(ours | wc -l) fake TAKX running"
  [ -z "$2" ] || { cmp -s "$2/plugins-before.txt" "$2/plugins-after.txt" && ok "$1: plugins-before.txt = plugins-after.txt" || bad "$1: plugins-before/after differ"; }
}
session_saw_baseline_and_jars() { # NAME: the session's TAKX ran on the baseline plus the jars under test only
  local want
  want=$( (cd "$T/plugins" && for n in plugin.stock-a.jar plugin.stock-b.jar plugin.stock-c.jar; do sha256sum -- "$n"; done
    cd "$WORK/jars" && sha256sum -- *.jar) | LC_ALL=C sort -k2)
  [ "$(seen_session | LC_ALL=C sort -k2)" = "$want" ] && ok "$1: the session's TAKX saw the baseline and the jars under test only" || bad "$1: session saw: $(seen_session | awk '{print $2}' | tr '\n' ' ')"
}

start_owner
O0=$(owner_pid)
[ -n "$O0" ] && ok "fake owner's TAKX running (pid $O0)" || bad "fake owner's TAKX did not start"

# --- 1. pass
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/pass/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/pass" >"$WORK/pass.out" 2>&1; expect_rc pass $? 0
session_saw_baseline_and_jars pass
restored pass "$WORK/sessions/pass"
grep -q "set aside the owner's jar plugin.owner-a-0.1.0.jar" "$LAST" && grep -q "put back the owner's jar plugin.owner-b-0.1.0.jar" "$LAST" &&
  grep -q 'removed jar under test plugin.owner-a-0.1.0.jar' "$LAST" && ok "pass: logged set aside, removed, put back" || bad "pass: log"
jq -e '.ownerPlugins == {jars: 5, setAside: 2, dir: .ownerPlugins.dir, restored: true} and .baselineRestored and .ownerRestart == "restarted"' "$WORK/sessions/pass/summary.json" >/dev/null &&
  ok "pass: summary.json ownerPlugins $(jq -c '.ownerPlugins | del(.dir)' "$WORK/sessions/pass/summary.json")" || bad "pass: summary $(jq -c .ownerPlugins "$WORK/sessions/pass/summary.json")"
grep -q 'plugins=restored' "$WORK/pass.out" && ok "pass: summary line says plugins=restored" || bad "pass: $(tail -n1 "$WORK/pass.out")"

# --- 2. fail
echo fail >"$T/mode"; reset_seen; LAST=$WORK/sessions/fail/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/fail" --cmd 'head -c 700 /dev/urandom >"$TAKX_HOME/plugins/plugin.stray.jar"' >/dev/null 2>&1; expect_rc fail $? 1
grep -q 'jar plugin.stray.jar was not in plugins/ before the session; moved to quarantine' "$LAST" && ls "$WORK"/quarantine/*/plugin.stray.jar >/dev/null 2>&1 &&
  ok "fail: a jar the session's --cmd added was moved to quarantine" || bad "fail: stray jar not quarantined"
session_saw_baseline_and_jars fail; restored fail "$WORK/sessions/fail"

# --- 3. cap (no results)
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/cap/session.log
"$S" "${ARGS[@]}" --cap 6 --out "$WORK/sessions/cap" >/dev/null 2>&1; expect_rc cap $? 2
jq -e .capHit "$WORK/sessions/cap/summary.json" >/dev/null && ok "cap: the cap was hit" || bad "cap: capHit false"
restored cap "$WORK/sessions/cap"

# --- 4. interrupt (SIGTERM mid-run)
reset_seen; LAST=$WORK/sessions/int/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/int" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "interrupt: never got to the results wait"
[ "$(listing)" != "$BEFORE" ] && ok "interrupt: plugins/ was the baseline plus the jars while the session ran" || bad "interrupt: plugins/ unchanged mid-run"
kill -TERM "$s"; wait "$s"; expect_rc interrupt $? 130
restored interrupt "$WORK/sessions/int"

# --- 5. SIGKILLed mid-run; the next session puts the owner's jars back first
reset_seen; LAST=$WORK/sessions/kill-a/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/kill-a" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "sigkill: never got to the results wait"
kill -KILL "$s"; wait "$s" 2>/dev/null
[ -f "$WORK/ownerstate/owner-plugins/listing" ] && [ -f "$(cat "$WORK/ownerstate/owner-plugins/aside")/plugin.owner-b-0.1.0.jar" ] &&
  ok "sigkill: the record and the set-aside jars survive the SIGKILL" || bad "sigkill: record or set-aside jars missing"
[ -z "$(owner_pid)" ] && ok "sigkill: the owner's TAKX is down (it is restarted by the next session)" || bad "sigkill: owner's TAKX running"
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/kill-b/session.log
"$S" "${ARGS[@]}" --lock-wait 10 --out "$WORK/sessions/kill-b" >/dev/null 2>&1; expect_rc sigkill-next $? 0
grep -q "ended without putting them back (it was killed); putting them back now" "$LAST" && ok "sigkill: the next session found the killed one's record" || bad "sigkill: recovery not logged"
# The next session's own record (taken after the recovery) is the owner's full set again.
[ "$(cut -d' ' -f4 "$WORK/sessions/kill-b/plugins-before.txt" | tr '\n' ' ')" = "$(cd "$T/plugins" && ls -1 -- *.jar | LC_ALL=C sort | tr '\n' ' ')" ] &&
  ok "sigkill: the next session recorded the owner's full plugins/ (after putting it back)" || bad "sigkill: plugins-before.txt $(cut -d' ' -f4 "$WORK/sessions/kill-b/plugins-before.txt" | tr '\n' ' ')"
session_saw_baseline_and_jars sigkill-next
restored sigkill "$WORK/sessions/kill-b"

# --- 6. SIGKILLed mid-run; --hold puts the owner's jars back and starts the owner's TAKX with them
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/hold-a/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/hold-a" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "hold: never got to the results wait"
kill -KILL "$s"; wait "$s" 2>/dev/null
reset_seen; LAST=$WORK/hold.out
"$S" --hold </dev/null >"$LAST" 2>&1 & h=$!; BG+=("$h")
wait_log "$LAST" 'TAKX is running' 60 && ok "hold: TAKX started" || bad "hold: TAKX not started"
grep -q 'on your own plugins and ProjectData' "$LAST" && ok "hold: says it runs the owner's own plugins" || bad "hold: message"
restored hold ""
kill -TERM "$h"; wait "$h"; expect_rc hold $? 0

# --- 7. an owner's jar changed while set aside: loud, the record and the jars kept, the owner's TAKX NOT restarted
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/damaged/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/damaged" \
  --cmd 'a=$(cat "$TAKX_OWNER_STATE_DIR/owner-plugins/aside"); printf x >>"$a/plugin.owner-a-0.1.0.jar"' >/dev/null 2>&1; expect_rc damaged $? 5
grep -q 'PLUGINS NOT RESTORED: plugins/ differs from its listing before the session' "$LAST" &&
  grep -q "refusing to start the owner's TAKX: plugins/ is not as it was before the session" "$LAST" && ok "damaged: said so loudly and refused the owner's restart" || bad "damaged: log"
sleep 1
[ -z "$(ours)" ] && [ -z "$(ls "$T"/seen.owner.* 2>/dev/null)" ] && ok "damaged: the owner's TAKX was not started with a different plugin set" || bad "damaged: a TAKX runs: $(ours)"
jq -e '.ownerPlugins.restored == false and .baselineRestored == false and .ownerRestart == "pending"' "$WORK/sessions/damaged/summary.json" >/dev/null &&
  ok "damaged: summary.json ownerPlugins.restored false, ownerRestart pending" || bad "damaged: summary $(jq -c '[.ownerPlugins, .ownerRestart]' "$WORK/sessions/damaged/summary.json")"
cmd=$(grep -o 'run `flock [^`]* bash`' "$LAST" | head -n1 | sed 's/^run `//; s/`$//')
[ "$cmd" = "flock $WORK/lock bash" ] && timeout 10 $cmd -c 'echo locked' | grep -qx locked && ok "damaged: the printed fix-by-hand command ($cmd) takes the lock and runs a shell" || bad "damaged: printed command '$cmd'"
[ -f "$WORK/ownerstate/owner-plugins/listing" ] && [ -f "$WORK/state/owner-pending" ] && ok "damaged: the record and owner-pending stay" || bad "damaged: record or owner-pending gone"
[ ! -e "$T/plugins/plugin.probe-0.1.0.jar" ] && [ -f "$T/plugins/plugin.owner-b-0.1.0.jar" ] && ok "damaged: the jars under test were removed, the intact owner's jar put back" || bad "damaged: $(ls "$T/plugins" | tr '\n' ' ')"
# The next session refuses too, until the jar is put right; then it restores and restarts the owner's TAKX.
reset_seen; LAST=$WORK/sessions/damaged-2/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/damaged-2" >/dev/null 2>&1; expect_rc damaged-next $? 5
[ -z "$(ours)" ] && ok "damaged: the next session doesn't start the owner's TAKX either" || bad "damaged-next: a TAKX runs"
cp -p "$WORK/owner-a.orig" "$T/plugins/plugin.owner-a-0.1.0.jar"
reset_seen; LAST=$WORK/sessions/damaged-3/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/damaged-3" >/dev/null 2>&1; expect_rc damaged-fixed $? 0
restored damaged-fixed "$WORK/sessions/damaged-3"

# --- 8. SIGKILL, then a reboot (/tmp state gone): the record is on disk, so the next session still puts it all back
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/reboot-a/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/reboot-a" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "reboot: never got to the results wait"
kill -KILL "$s"; wait "$s" 2>/dev/null
for p in $(ours); do kill -KILL "$p"; done # the reboot ends every process
rm -rf "$WORK/state"
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/reboot-b/session.log
"$S" "${ARGS[@]}" --restore always --out "$WORK/sessions/reboot-b" >/dev/null 2>&1; expect_rc reboot-next $? 0
grep -q "ended without putting them back (it was killed); putting them back now" "$LAST" && grep -q 'removed jar under test plugin.probe-0.1.0.jar' "$LAST" &&
  ok "reboot: the next session found the record and removed the jars under test" || bad "reboot: recovery not logged"
session_saw_baseline_and_jars reboot-next
restored reboot "$WORK/sessions/reboot-b"

# --- 9. SIGKILL, then the record itself is lost: a set-aside dir with jars and no record. Refused loudly (exit 5) by the
# next session and --hold, no TAKX started, the owner's jars left where they are; the printed fix by hand works.
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/lost-a/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/lost-a" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "lost record: never got to the results wait"
kill -KILL "$s"; wait "$s" 2>/dev/null
for p in $(ours); do kill -KILL "$p"; done
aside=$(cat "$WORK/ownerstate/owner-plugins/aside")
rm -rf "$WORK/state" "$WORK/ownerstate/owner-plugins"
asidels=$(ls -l --time-style=full-iso "$aside")
reset_seen; LAST=$WORK/sessions/lost-b/session.log
"$S" "${ARGS[@]}" --restore always --out "$WORK/sessions/lost-b" >/dev/null 2>&1; expect_rc lost-record-next $? 5
grep -q "PLUGINS NOT RESTORED: $aside/ holds 2 of the owner's jars that a session set aside, but there is no record" "$LAST" &&
  ok "lost record: the next session refused loudly" || bad "lost record: no refusal"
"$S" --hold </dev/null >"$WORK/lost-hold.out" 2>&1; expect_rc lost-record-hold $? 5
grep -q 'PLUGINS NOT RESTORED' "$WORK/lost-hold.out" && ok "lost record: --hold refused loudly" || bad "lost record: --hold $(tail -n2 "$WORK/lost-hold.out")"
sleep 1
[ -z "$(ours)" ] && [ -z "$(ls "$T"/seen.* 2>/dev/null)" ] && ok "lost record: no TAKX was started (not the owner's, not a session's)" || bad "lost record: TAKX started: $(ours)"
[ "$(ls -l --time-style=full-iso "$aside")" = "$asidels" ] && ok "lost record: the owner's jars set aside were left as they were" || bad "lost record: $aside changed"
[ ! -e "$WORK/ownerstate/owner-plugins" ] && ok "lost record: no new record was taken over the jars under test" || bad "lost record: a new record was taken"
cmd=$(grep -o 'run `flock [^`]* bash`' "$LAST" | head -n1 | sed 's/^run `//; s/`$//')
timeout 10 $cmd -c "rm -f '$T/plugins/plugin.probe-0.1.0.jar' && mv -f '$aside'/*.jar '$T/plugins/' && rmdir '$aside'"
expect_rc "lost record: the printed fix by hand ($cmd)" $? 0
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/lost-c/session.log
"$S" "${ARGS[@]}" --restore always --out "$WORK/sessions/lost-c" >/dev/null 2>&1; expect_rc lost-record-fixed $? 0
restored lost-record-fixed "$WORK/sessions/lost-c"

# --- 10. SIGKILL, then the owner installs a new plugin and upgrades one of theirs by hand before the recovery: both are
# the owner's and stay; the old copy of the upgraded one goes to quarantine, not over the new one. "Since" means after the
# killed session's last heartbeat plus two intervals and the margin (#249): 1 s intervals and a 2 s margin here, so the
# owner's changes come 5 s after the kill.
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/byhand-a/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/byhand-a" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "by hand: never got to the results wait"
hb0=$(stat -c %.9Y "$WORK/ownerstate/owner-plugins/heartbeat" 2>/dev/null); sleep 2.5
hb1=$(stat -c %.9Y "$WORK/ownerstate/owner-plugins/heartbeat" 2>/dev/null)
[ -n "$(heartbeat_pids)" ] && [ -n "$hb0" ] && awk -v a="$hb0" -v b="$hb1" 'BEGIN { exit !(b > a) }' &&
  ok "by hand: the session's heartbeat runs and touches the record while it waits" || bad "by hand: heartbeat '$hb0' -> '$hb1', pids $(heartbeat_pids)"
# A heartbeat that dies early is noticed and started again (#251 review).
hbp=$(heartbeat_pids); [ "$(wc -w <<<"$hbp")" = 1 ] && kill -KILL $hbp
wait_log "$LAST" "the heartbeat process (pid $hbp) ended early; starting it again" 10 && sleep 0.5 && [ -n "$(heartbeat_pids)" ] && [ "$(heartbeat_pids)" != "$hbp" ] &&
  ok "by hand: a heartbeat process that died early was started again" || bad "by hand: heartbeat not restarted ($hbp -> $(heartbeat_pids))"
kill -KILL "$s"; wait "$s" 2>/dev/null
sleep 5
[ -z "$(heartbeat_pids)" ] && ok "by hand: the heartbeat stopped by itself after the SIGKILL" || bad "by hand: heartbeat still running: $(heartbeat_pids)"
head -c 4000 /dev/urandom >"$T/plugins/plugin.owner-c-0.2.0.jar"
head -c 6000 /dev/urandom >"$T/plugins/plugin.owner-b-0.1.0.jar" # replaces nothing: the old one is set aside
NEWB=$(sha256sum "$T/plugins/plugin.owner-b-0.1.0.jar" | cut -d' ' -f1)
WANT=$( (echo "$BEFORE" | grep -v '^plugin\.owner-b-0\.1\.0\.jar '; cd "$T/plugins" && for n in plugin.owner-b-0.1.0.jar plugin.owner-c-0.2.0.jar; do
  printf '%s %s %s %s\n' "$n" "$(stat -c %s "$n")" "$(find . -maxdepth 1 -name "$n" -printf '%T@')" "$(sha256sum "$n" | cut -d' ' -f1)"; done) | LC_ALL=C sort)
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/byhand-b/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/byhand-b" >/dev/null 2>&1; expect_rc by-hand-next $? 0
grep -q 'plugins/plugin.owner-c-0.2.0.jar was not there when the killed session started, is not a jar under test, and was added after the killed session.s last heartbeat: taken as one the owner installed since, and kept' "$LAST" &&
  grep -q 'plugins/plugin.owner-b-0.1.0.jar changed since the killed session set the owner.s copy aside: taken as the owner.s new version and kept' "$LAST" &&
  ok "by hand: both warned about and kept" || bad "by hand: log"
[ "$(listing)" = "$WANT" ] && ok "by hand: plugins/ is the old listing with the owner's new and upgraded jars (exact bytes and mtimes)" || bad "by hand: $(diff <(echo "$WANT") <(listing) | grep '^[<>]' | tr '\n' ';')"
old=$(ls "$WORK"/quarantine/*/plugin.owner-b-0.1.0.jar 2>/dev/null | head -n1)
[ -n "$old" ] && cmp -s "$old" "$WORK/owner-b.orig" && ok "by hand: the old owner-b copy is in quarantine ($old)" || bad "by hand: old owner-b copy not found"
BEFORE=$WANT; OWNER_SET=$(cd "$T/plugins" && sha256sum -- *.jar)
restored by-hand "" # the next session's own record already has the owner's new jars
[ -z "$(heartbeat_pids)" ] && ok "by hand: no heartbeat left once the sessions ended" || bad "by hand: heartbeat left: $(heartbeat_pids)"

# --- 11. #249: the killed session's --cmd dropped jars straight into plugins/ (a new one early, one with an owner's jar's
# name, one just before the SIGKILL); after the kill the owner installs a jar by hand. The recovery quarantines the
# --cmd's three (the owner's own copy goes back) and keeps the owner's. A fourth --cmd jar stands for one written while
# the heartbeat was stalled (memory pressure before an OOM kill): 3 s after the last heartbeat, more than 2 intervals
# but within the margin, so it is quarantined too (#251 review).
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/cmdjar-a/session.log
CMD11="head -c 777 /dev/urandom >\"\$TAKX_HOME/plugins/plugin.cmd-built-0.2.0.jar\" && head -c 888 /dev/urandom >'$WORK/cmd-b' &&
  cp '$WORK/cmd-b' \"\$TAKX_HOME/plugins/plugin.owner-b-0.1.0.jar\" && sleep 2.5 && head -c 999 /dev/urandom >\"\$TAKX_HOME/plugins/plugin.cmd-late.jar\""
"$S" "${ARGS[@]}" --out "$WORK/sessions/cmdjar-a" --cmd "$CMD11" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "cmd jar: never got to the results wait"
[ -f "$T/plugins/plugin.cmd-late.jar" ] && kill -KILL "$s"; wait "$s" 2>/dev/null
cp -p "$T/plugins/plugin.cmd-built-0.2.0.jar" "$WORK/cmd-built"; cp -p "$T/plugins/plugin.cmd-late.jar" "$WORK/cmd-late"
sleep 1.5; [ -z "$(heartbeat_pids)" ] || bad "cmd jar: heartbeat still running after the kill"
head -c 555 /dev/urandom >"$T/plugins/plugin.cmd-stalled.jar"; cp -p "$T/plugins/plugin.cmd-stalled.jar" "$WORK/cmd-stalled"
touch -d "@$(awk -v c="$(stat -c %.9Z "$T/plugins/plugin.cmd-stalled.jar")" 'BEGIN { printf "%.9f", c - 3 }')" "$WORK/ownerstate/owner-plugins/heartbeat"
sleep 5
head -c 4321 /dev/urandom >"$WORK/owner-d"; cp -p "$WORK/owner-d" "$T/plugins/plugin.owner-d-0.3.0.jar" # mtime kept: the rule uses ctime
touch -d '2020-01-01' "$T/plugins/plugin.owner-d-0.3.0.jar"
WANT=$( (echo "$BEFORE"; cd "$T/plugins" && n=plugin.owner-d-0.3.0.jar &&
  printf '%s %s %s %s\n' "$n" "$(stat -c %s "$n")" "$(find . -maxdepth 1 -name "$n" -printf '%T@')" "$(sha256sum "$n" | cut -d' ' -f1)") | LC_ALL=C sort)
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/cmdjar-b/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/cmdjar-b" >/dev/null 2>&1; expect_rc cmd-jar-next $? 0
for n in plugin.cmd-built-0.2.0.jar plugin.cmd-late.jar plugin.cmd-stalled.jar; do
  grep -q "plugins/$n was not there when the killed session started and was added while it ran (not after its last heartbeat): taken as its --cmd's doing and moved to quarantine" "$LAST" &&
    ok "cmd jar: $n was taken as the killed session's" || bad "cmd jar: $n not quarantined in the log"
done
grep -q "plugins/plugin.owner-b-0.1.0.jar changed while the killed session ran (not after its last heartbeat): taken as its --cmd's doing and moved to quarantine" "$LAST" &&
  ok "cmd jar: the --cmd's plugin.owner-b-0.1.0.jar was not taken as the owner's upgrade" || bad "cmd jar: owner-b log"
grep -q "plugins/plugin.owner-d-0.3.0.jar was not there when the killed session started, is not a jar under test, and was added after the killed session's last heartbeat: taken as one the owner installed since, and kept" "$LAST" &&
  ok "cmd jar: the jar the owner added after the kill (old mtime) was kept" || bad "cmd jar: owner-d log"
q1=$(ls "$WORK"/quarantine/*/plugin.cmd-built-0.2.0.jar 2>/dev/null | head -n1); q2=$(ls "$WORK"/quarantine/*/plugin.cmd-late.jar 2>/dev/null | head -n1)
q4=$(ls "$WORK"/quarantine/*/plugin.cmd-stalled.jar 2>/dev/null | head -n1)
q3=$(for f in "$WORK"/quarantine/*/plugin.owner-b-0.1.0.jar; do cmp -s "$f" "$WORK/cmd-b" && echo "$f"; done | head -n1)
[ -n "$q1" ] && cmp -s "$q1" "$WORK/cmd-built" && [ -n "$q2" ] && cmp -s "$q2" "$WORK/cmd-late" && [ -n "$q3" ] && [ -n "$q4" ] && cmp -s "$q4" "$WORK/cmd-stalled" &&
  ok "cmd jar: the --cmd's four jars are in quarantine, byte for byte" || bad "cmd jar: quarantine '$q1' '$q2' '$q3' '$q4'"
[ "$(listing)" = "$WANT" ] && ok "cmd jar: plugins/ is the listing from before plus the owner's new jar (exact bytes and mtimes)" || bad "cmd jar: $(diff <(echo "$WANT") <(listing) | grep '^[<>]' | tr '\n' ';')"
BEFORE=$WANT; OWNER_SET=$(cd "$T/plugins" && sha256sum -- *.jar)
restored cmd-jar ""
seen_owner | grep -q 'plugin.cmd' && bad "cmd jar: the owner's TAKX saw a --cmd jar" || ok "cmd jar: the owner's TAKX loaded no --cmd jar"

# --- 12. a record without a heartbeat (taken before #249): nothing unknown is kept, even a jar added after the kill
echo hang >"$T/mode"; reset_seen; LAST=$WORK/sessions/nohb-a/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/nohb-a" >/dev/null 2>&1 & s=$!; BG+=("$s")
wait_log "$LAST" 'waiting for results' 60 || bad "no heartbeat: never got to the results wait"
kill -KILL "$s"; wait "$s" 2>/dev/null
sleep 1.5; rm -f "$WORK/ownerstate/owner-plugins/heartbeat" "$WORK/ownerstate/owner-plugins/heartbeat-secs"; sleep 2
head -c 1234 /dev/urandom >"$T/plugins/plugin.owner-e.jar"
echo pass >"$T/mode"; reset_seen; LAST=$WORK/sessions/nohb-b/session.log
"$S" "${ARGS[@]}" --out "$WORK/sessions/nohb-b" >/dev/null 2>&1; expect_rc no-heartbeat-next $? 0
grep -q 'has no heartbeat: every unknown or changed jar is taken as the killed session' "$LAST" && ls "$WORK"/quarantine/*/plugin.owner-e.jar >/dev/null 2>&1 &&
  ok "no heartbeat: said so and quarantined the unknown jar" || bad "no heartbeat: log or quarantine"
restored no-heartbeat ""

# --- 13. no owner's display (#256): every path that stops the owner's TAKX meaning to start it again checks first that
# it can (DISPLAY set and answering, as launch_takx owner needs) and refuses with exit 6 before stopping anything.
calls() { wc -l <"$WORK/bin/systemd-run.calls" 2>/dev/null || echo 0; }
no_owner_display() { # NAME OUT WHY: exit 6, the refusal logged, the owner's fake TAKX the same process, nothing started or changed
  local o; o=$(owner_pid)
  grep -q "NO OWNER DISPLAY: $3, so the owner's TAKX could not be started again by" "$2" && grep -q 'Nothing was stopped or changed' "$2" &&
    ok "$1: refused with a clear message" || bad "$1: no NO OWNER DISPLAY refusal"
  [ -n "$o" ] && [ "$o" = "$O13" ] && [ "$(ours | wc -l)" = 1 ] && ok "$1: the owner's fake TAKX still runs, the same process (pid $o)" || bad "$1: owner's TAKX pid '$O13' -> '$o', $(ours | wc -l) running"
  ! grep -q 'stopping a TAKX this session did not start' "$2" && [ "$(calls)" = "$C13" ] && [ -z "$(ls "$T"/seen.* 2>/dev/null)" ] &&
    ok "$1: nothing stopped, no TAKX started" || bad "$1: a stop or start happened"
  [ "$(listing)" = "$BEFORE" ] && [ ! -e "$WORK/state/owner-pending" ] && [ ! -e "$WORK/ownerstate/owner-plugins" ] &&
    ok "$1: plugins/ untouched, no owner-pending, no record" || bad "$1: plugins/ or state changed"
}
wait_owner || start_owner
O13=$(owner_pid); C13=$(calls); reset_seen

# 13a. --hold with DISPLAY unset, while another session holds the lock: refused at once, not after the lock wait.
( flock 7; touch "$WORK/held13"; until [ -e "$WORK/release13" ]; do sleep 0.1; done ) 7>>"$WORK/lock" & BG+=($!)
for _ in $(seq 50); do [ -e "$WORK/held13" ] && break; sleep 0.1; done
LAST=$WORK/hold-nodisplay.out; t0=$SECONDS
env -u DISPLAY timeout -k 5 60 "$S" --hold </dev/null >"$LAST" 2>&1; expect_rc hold-no-display $? 6
[ $((SECONDS - t0)) -lt 10 ] && ok "hold-no-display: refused before waiting for the lock ($((SECONDS - t0))s)" || bad "hold-no-display: took $((SECONDS - t0))s"
no_owner_display hold-no-display "$LAST" "DISPLAY is not set"
touch "$WORK/release13"; wait "${BG[-1]}" 2>/dev/null
# ... and with the lock free (the issue's case: the owner's TAKX was stopped, then the restart refused).
LAST=$WORK/hold-nodisplay-free.out
env -u DISPLAY timeout -k 5 60 "$S" --hold </dev/null >"$LAST" 2>&1; expect_rc hold-no-display-free $? 6
no_owner_display hold-no-display-free "$LAST" "DISPLAY is not set"

# 13b. --hold with DISPLAY set to a display that refuses connections.
touch "$WORK/display-dead"; LAST=$WORK/hold-deaddisplay.out
timeout -k 5 60 "$S" --hold </dev/null >"$LAST" 2>&1; expect_rc hold-dead-display $? 6
rm -f "$WORK/display-dead"
no_owner_display hold-dead-display "$LAST" "the owner's display :199 does not accept connections"

# 13c. a classic session with DISPLAY unset on a (stub) Xvfb, the owner's TAKX running: it would be stopped and could
# not be restarted, so the session refuses before the private display or anything of the owner's is touched.
LAST=$WORK/sessions/nodisplay/session.log
env -u DISPLAY TAKX_SESSION_DISPLAY=xvfb PATH="$WORK/xvfb-bin:$PATH" timeout -k 5 60 "$S" "${ARGS[@]}" --out "$WORK/sessions/nodisplay" >"$WORK/nodisplay.out" 2>&1
expect_rc session-no-display $? 6
no_owner_display session-no-display "$LAST" "DISPLAY is not set"
[ ! -e "$WORK/xvfb-bin/started" ] && ok "session-no-display: no private display started" || bad "session-no-display: Xvfb started"
grep -q 'or use --isolated' "$LAST" && grep -q '^takx-session: DISPLAY-LOST (exit 6)' "$WORK/nodisplay.out" && ok "session-no-display: suggests --isolated; summary line exit 6" || bad "session-no-display: message or summary line"

# 13d. a waiter that gives up with the owner's TAKX pending and no owner's display: no start tried, owner-pending stays.
for p in $(ours); do kill -TERM "$p"; done; for _ in $(seq 50); do [ -z "$(ours)" ] && break; sleep 0.1; done
touch "$WORK/state/owner-pending"; rm -f "$WORK/held13" "$WORK/release13"; C13=$(calls)
( flock 7; touch "$WORK/held13"; until [ -e "$WORK/release13" ]; do sleep 0.1; done ) 7>>"$WORK/lock" & BG+=($!); hp=$!
for _ in $(seq 50); do [ -e "$WORK/held13" ] && break; sleep 0.1; done
LAST=$WORK/waiter-nodisplay.out
env -u DISPLAY TAKX_LOCK_WAIT=30 timeout -k 5 60 "$S" "${ARGS[@]}" --out "$WORK/sessions/waiter" >"$LAST" 2>&1 & w=$!; BG+=("$w")
# The waiter's own pid, from its waiting.<pid> registration (only a process running this test's script copy for this case).
waiter_pid() { local f; for f in "$WORK"/state/waiting.*; do [ -e "$f" ] && grep -qaF -- "$WORK/sessions/waiter" "/proc/${f##*.}/cmdline" 2>/dev/null && echo "${f##*.}"; done; }
for _ in $(seq 100); do [ -n "$(waiter_pid)" ] && break; sleep 0.1; done
# The waiter is told to give up, then the lock is freed: its flock returns with the lock, then its trap runs waiter_give_up.
wp=$(waiter_pid); [ -n "$wp" ] && kill -TERM "$wp"
touch "$WORK/release13"; wait "$hp" 2>/dev/null; wait "$w"; expect_rc waiter-no-display $? 130
grep -q "NO OWNER DISPLAY: DISPLAY is not set, so the owner's TAKX could not be started again by this waiter" "$LAST" &&
  grep -q "restart is left for the next session" "$LAST" && ok "waiter-no-display: refused with a clear message" || bad "waiter-no-display: no refusal"
[ -e "$WORK/state/owner-pending" ] && [ -z "$(ours)" ] && [ "$(calls)" = "$C13" ] && ok "waiter-no-display: no start tried, owner-pending stays" || bad "waiter-no-display: started or marker gone"
rm -f "$WORK/state/owner-pending"

# 13e. the owner starts TAKX after the session's first check (none running then, --restore auto: no restart due) and
# before its stop (here: from the stub Xvfb, while the private display starts). stop_takx checks again right before
# signalling it and refuses: exit 6, the owner's TAKX not stopped, the private display stopped.
[ -z "$(ours)" ] || bad "race: a fake TAKX already runs"
rm -f "$WORK/xvfb-bin/started"; touch "$WORK/xvfb-bin/start-owner"; reset_seen; C13=$(calls)
LAST=$WORK/sessions/race/session.log
env -u DISPLAY TAKX_SESSION_DISPLAY=xvfb PATH="$WORK/xvfb-bin:$PATH" timeout -k 5 60 "$S" "${ARGS[@]}" --out "$WORK/sessions/race" >"$WORK/race.out" 2>&1
expect_rc race-owner-started $? 6
rm -f "$WORK/xvfb-bin/start-owner"
o=$(owner_pid)
grep -q 'display backend: xvfb' "$LAST" && ok "race: the first check passed and the private display started (the owner's TAKX appeared after it)" || bad "race: never got past the first check"
grep -q "NO OWNER DISPLAY: DISPLAY is not set, so the owner's TAKX could not be started again by this session" "$LAST" && ok "race: refused in stop_takx with a clear message" || bad "race: no refusal"
[ -n "$o" ] && [ "$(ours | wc -l)" = 1 ] && ! grep -q 'stopping a TAKX this session did not start' "$LAST" && ok "race: the owner's fake TAKX still runs (pid $o), not signalled" || bad "race: owner's TAKX '$o', $(ours | wc -l) running"
[ -z "$(ls "$T"/seen.session.* 2>/dev/null)" ] && [ "$(calls)" = "$C13" ] && [ "$(listing)" = "$BEFORE" ] && [ ! -e "$WORK/state/owner-pending" ] && [ ! -e "$WORK/ownerstate/owner-plugins" ] &&
  ok "race: no TAKX started, plugins/ untouched, no owner-pending, no record" || bad "race: something was started or changed"
xp=$(head -n1 "$WORK/xvfb-bin/started" 2>/dev/null)
[ -n "$xp" ] && [ ! -d "/proc/$xp" ] && ok "race: the private display was stopped" || bad "race: stub Xvfb ${xp:-never started} still running"

# 13f. --hold whose owner's display stops answering while it waits for the lock: the second check (with the lock held)
# refuses, before anything is stopped.
O13=$(owner_pid); C13=$(calls); reset_seen; rm -f "$WORK/held13" "$WORK/release13"
( flock 7; touch "$WORK/held13"; until [ -e "$WORK/release13" ]; do sleep 0.1; done ) 7>>"$WORK/lock" & BG+=($!); hp=$!
for _ in $(seq 50); do [ -e "$WORK/held13" ] && break; sleep 0.1; done
LAST=$WORK/hold-lost-waiting.out
TAKX_LOCK_WAIT=30 timeout -k 5 60 "$S" --hold </dev/null >"$LAST" 2>&1 & h=$!; BG+=("$h")
wait_log "$LAST" 'waiting up to' 20 && ok "hold-lost-waiting: passed the first check, waiting for the lock" || bad "hold-lost-waiting: not waiting"
touch "$WORK/display-dead"; touch "$WORK/release13"; wait "$hp" 2>/dev/null
wait "$h"; expect_rc hold-lost-waiting $? 6
rm -f "$WORK/display-dead"
grep -q 'lock acquired' "$LAST" && grep -q 'hold refused; nothing was stopped or started, lock released' "$LAST" && ok "hold-lost-waiting: refused after taking the lock (hold refused logged)" || bad "hold-lost-waiting: no 'hold refused'"
no_owner_display hold-lost-waiting "$LAST" "the owner's display :199 does not accept connections"

# Put back as it was: the owner's fake TAKX running, nothing pending.
wait_owner || start_owner

# --- every fake TAKX stopped on SIGTERM: no session had to SIGKILL one (a stop that hangs would hide behind the cap)
slow=$(grep -ho 'TAKX stopped [0-9]*s after SIGTERM' "$WORK"/sessions/*/session.log | awk '$3 + 0 > 5' | sort | uniq -c)
if grep -l 'sending SIGKILL' "$WORK"/sessions/*/session.log 2>/dev/null || [ -n "$slow" ]; then bad "a fake TAKX did not stop promptly on SIGTERM: $slow"
else ok "every TAKX stopped within 5 s of SIGTERM, none needed SIGKILL"; fi

# --- the end: nothing of this test's left, the machine's real TAKX untouched
for p in $(ours); do kill -TERM "$p"; done
for _ in $(seq 50); do [ -z "$(ours)" ] && break; sleep 0.1; done
REAL_AFTER=""
for p in $(pgrep -x java); do [ "$(readlink "/proc/$p/exe" 2>/dev/null)" = /opt/TAKX/jre/bin/java ] && REAL_AFTER="$REAL_AFTER $p"; done
[ "$REAL_BEFORE" = "$REAL_AFTER" ] && ok "the machine's real TAKX (pids:${REAL_BEFORE:- none}) was not touched" || bad "real TAKX changed: '$REAL_BEFORE' -> '$REAL_AFTER'"

echo "takx-session-owner-plugins: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
