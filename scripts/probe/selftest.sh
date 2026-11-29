#!/usr/bin/env bash
# shellcheck disable=SC2015,SC2016 # ok() never fails; --cmd strings are expanded by the session, not here
# Self-test for scripts/takx-session.sh, driven by the probe plugin. Needs the real TAKX install and a
# DISPLAY; takes ~5 minutes. Every TAKX start/stop goes through takx-session.sh (and so through the lock).
# Usage: scripts/probe/selftest.sh [scenario...]   (default: all)
# Scenarios: pass fail cap concurrent lock-timeout crash interrupt stale-out no-expect skip-only two-docs
#            crash-owner cmd-skip waiter-dirty hold runs runs-fail runs-cap runs-interrupt runs-usage
#            runs-sigkill-first runs-takx-dies dump dump-sigquit external-term log-rotation
#            display-retry display-twice display-not-back display-absent start-fail-display-ok display-stall
#            display-owner-restart display-owner-pending display-frozen display-frozen-cap
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
S=${TAKX_SESSION_SCRIPT:-scripts/takx-session.sh}
JAR=$(scripts/probe/build.sh | tail -n1)
APP='dev.atakreactive.takx.probe/Session Probe'
PROBE=(--jar "$JAR" --app "$APP" --expect takx-probe)
ROOT=${SELFTEST_ROOT:-/tmp/takx-reactive-selftest/$(date -u +%Y%m%dT%H%M%SZ)}
LOCK=${TAKX_LOCK_FILE:-/tmp/takx-reactive.lock}
PATTERN='^[^ ]*/java .*install4j\.org\.jboss\.modules\.Main_TAKX'
mkdir -p "$ROOT"
FAILED=()

note() { printf '\n=== %s\n' "$*"; }
ok() { printf 'ok   %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*"; FAILED+=("$*"); }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }
baseline_ok() {
  local got want
  got=$(find /opt/TAKX/plugins -maxdepth 1 -name '*.jar' -printf '%f\n' | sort)
  want=$(grep -v '^#' scripts/takx-baseline.txt | awk '{print $2}' | sort)
  if [ "$got" = "$want" ]; then ok "$1: plugins/ matches the baseline"; else bad "$1: plugins/ differs from the baseline"; fi
}
no_session_takx() { # no TAKX running on a session's throw-away ProjectData
  if pgrep -f -- "$PATTERN" | xargs -r -I{} cat /proc/{}/cmdline 2>/dev/null | tr '\0' ' ' | grep -q 'projectdata.dir=.*takx-data'; then
    bad "$1: a session TAKX is still running"
  else ok "$1: no session TAKX left running"; fi
}
wait_for() { # wait_for FILE REGEX SECONDS
  local t=0
  until grep -q -E "$2" "$1" 2>/dev/null; do sleep 0.5; t=$((t + 1)); [ $t -ge $(($3 * 2)) ] && return 1; done
  return 0
}
# Runs a command with SIGINT at its default disposition (background jobs of a script otherwise ignore
# SIGINT, which a trap cannot undo), the way a terminal runs a foreground job. Start it with setsid so
# it gets its own process group, as a terminal job would.
SIGINT_DFL=(python3 -c 'import os,signal,sys; signal.signal(signal.SIGINT, signal.SIG_DFL); os.execvp(sys.argv[1], sys.argv[1:])')

scenario_pass() {
  note "pass: probe passes, test command sees the session env, baseline restored"
  $S "${PROBE[@]}" --cmd 'test -d "$TAKX_REACTIVE_RESULTS_DIR" && echo "cmd ran in $TAKX_SESSION_DIR"' --out "$ROOT/pass"
  expect_rc pass $? 0
  grep -q 'cmd ran in' "$ROOT/pass/cmd.out" && ok "pass: command output collected" || bad "pass: no command output"
  for f in takx.log error.log output.log results/takx-probe.json summary.json; do
    [ -s "$ROOT/pass/$f" ] && ok "pass: collected $f" || bad "pass: missing $f"
  done
  grep -q '\[takx-probe\] started' "$ROOT/pass/takx.log" && ok "pass: probe auto-started (log line in collected takx.log)" || bad "pass: probe start not in takx.log"
  baseline_ok pass; no_session_takx pass
}

scenario_fail() {
  note "fail: probe reports a failing check"
  $S "${PROBE[@]}" --checks fail --out "$ROOT/fail"
  expect_rc fail $? 1
  baseline_ok fail
}

scenario_cap() {
  note "cap: probe never writes results; a 45 s cap stops TAKX and restores the baseline"
  local t0=$SECONDS
  $S "${PROBE[@]}" --checks hang --cap 45 --out "$ROOT/cap"
  expect_rc cap $? 2
  [ $((SECONDS - t0)) -lt 100 ] && ok "cap: session ended after $((SECONDS - t0))s" || bad "cap: took $((SECONDS - t0))s"
  grep -q 'hit; results missing: takx-probe' "$ROOT/cap/session.log" && ok "cap: cap hit while waiting for results" || bad "cap: cap not hit in the results wait"
  baseline_ok cap; no_session_takx cap
}

scenario_concurrent() {
  note "concurrent: two sessions started at once; the second waits for the first, and sees a clean map"
  $S "${PROBE[@]}" --restore always --out "$ROOT/conc-a" >"$ROOT/conc-a.out" 2>&1 & local a=$!
  $S "${PROBE[@]}" --restore always --out "$ROOT/conc-b" >"$ROOT/conc-b.out" 2>&1 & local b=$!
  wait $a; local rca=$?; wait $b; local rcb=$?
  expect_rc concurrent-a $rca 0; expect_rc concurrent-b $rcb 0
  if grep -q 'waiting up to' "$ROOT/conc-a.out" || grep -q 'waiting up to' "$ROOT/conc-b.out"; then
    ok "concurrent: one session reported waiting for the lock"
  else bad "concurrent: neither session waited"; fi
  # The sessions must not overlap: one's lock acquisition comes after the other's summary line.
  local a_end b_start b_end a_start
  a_start=$(stat -c %W "$ROOT/conc-a/session.log"); b_start=$(stat -c %W "$ROOT/conc-b/session.log")
  a_end=$(stat -c %Y "$ROOT/conc-a/session.log"); b_end=$(stat -c %Y "$ROOT/conc-b/session.log")
  if [ "$b_start" -ge "$a_end" ] || [ "$a_start" -ge "$b_end" ]; then ok "concurrent: sessions did not overlap"
  else bad "concurrent: sessions overlapped (a $a_start-$a_end, b $b_start-$b_end)"; fi
  if grep -q "leaving the owner's TAKX for the last one" "$ROOT/conc-a/session.log" "$ROOT/conc-b/session.log"; then
    ok "concurrent: first session left the owner's TAKX restart to the waiting one"
  else bad "concurrent: first session did not leave the owner's TAKX restart to the waiting one"; fi
  baseline_ok concurrent
}

scenario_lock_timeout() {
  note "lock-timeout: lock held elsewhere; --lock-wait 3 gives exit 4 without touching TAKX"
  local before after
  before=$(pgrep -f -- "$PATTERN" | tr '\n' ' ')
  flock "$LOCK" sleep 8 & local holder=$!
  sleep 1
  $S "${PROBE[@]}" --lock-wait 3 --out "$ROOT/lock-timeout"
  expect_rc lock-timeout $? 4
  after=$(pgrep -f -- "$PATTERN" | tr '\n' ' ')
  [ "$before" = "$after" ] && ok "lock-timeout: TAKX untouched (pids '$before')" || bad "lock-timeout: TAKX changed ('$before' -> '$after')"
  wait $holder 2>/dev/null
}

scenario_crash() {
  note "crash: SIGKILL the session mid-run; the lock is released and the next session cleans up"
  $S "${PROBE[@]}" --checks hang --out "$ROOT/crash-a" >"$ROOT/crash-a.out" 2>&1 & local a=$!
  wait_for "$ROOT/crash-a/session.log" 'TAKX ready' 120 || bad "crash: first session never got ready"
  kill -KILL $a; wait $a 2>/dev/null
  # Short-lived children (a 0.5 s sleep, pgrep) share the lock fd, so allow them a moment to exit.
  if flock -w 2 "$LOCK" true; then ok "crash: lock free within 2 s of SIGKILL"; else bad "crash: lock still held 2 s after SIGKILL"; fi
  $S "${PROBE[@]}" --lock-wait 5 --out "$ROOT/crash-b"
  expect_rc crash-next $? 0
  grep -q 'leftover TAKX from an earlier, crashed session' "$ROOT/crash-b/session.log" && ok "crash: next session stopped the leftover TAKX" || bad "crash: leftover TAKX not reported"
  grep -q 'removed jar under test' "$ROOT/crash-b/session.log" && ok "crash: next session removed the leftover jar" || bad "crash: leftover jar not removed"
  baseline_ok crash
}

scenario_interrupt() {
  note "interrupt: Ctrl-C (SIGINT to the process group) mid-session restores the baseline"
  setsid "${SIGINT_DFL[@]}" "$S" "${PROBE[@]}" --checks hang --out "$ROOT/interrupt" >"$ROOT/interrupt.out" 2>&1 & local p=$!
  wait_for "$ROOT/interrupt/session.log" 'waiting for results' 120 || bad "interrupt: session never got to the results wait"
  kill -INT -- "-$p"
  wait $p; expect_rc interrupt $? 130
  baseline_ok interrupt; no_session_takx interrupt
}

scenario_hold() {
  note "hold: --hold takes the lock with TAKX up for manual use; SIGTERM ends it, TAKX keeps running"
  $S --hold >"$ROOT/hold.out" 2>&1 & local h=$!
  wait_for "$ROOT/hold.out" 'TAKX is running' 120 || bad "hold: TAKX did not start"
  if flock -n "$LOCK" true; then bad "hold: lock not held during hold"; else ok "hold: lock held during hold"; fi
  sleep 5
  kill -0 $h 2>/dev/null && ok "hold: still holding after 5 s (no cap)" || bad "hold: ended by itself"
  kill -TERM $h; wait $h; expect_rc hold $? 0
  if flock -n "$LOCK" true; then ok "hold: lock released"; else bad "hold: lock still held"; fi
  [ -n "$(pgrep -f -- "$PATTERN")" ] && ok "hold: TAKX left running for the owner" || bad "hold: TAKX not running"
  baseline_ok hold
}

owner_takx_running() {
  pgrep -f -- "$PATTERN" | xargs -r -I{} cat /proc/{}/cmdline 2>/dev/null | tr '\0' ' ' | grep -q -- '-Dprojectdata.dir=/usr/local/TAKX -classpath'
}
ensure_owner_takx() { # start the owner's TAKX through the lock (a short --hold) if it isn't running
  owner_takx_running && return 0
  $S --hold >"$ROOT/ensure-owner.out" 2>&1 & local h=$!
  wait_for "$ROOT/ensure-owner.out" 'TAKX is running' 120
  kill -TERM $h; wait $h
}
write_results() { # --cmd that writes a results file by hand (the probe runs with --checks hang, so writes nothing)
  printf '%s' "printf '%s' '$1' >\"\$TAKX_REACTIVE_RESULTS_DIR/takx-probe.json\""
}

scenario_stale_out() {
  note "stale-out: an --out holding an old passing results file is refused, not counted"
  mkdir -p "$ROOT/stale/results"
  echo '{"plugin":"takx-probe","checks":[{"id":"old","status":"pass"}]}' >"$ROOT/stale/results/takx-probe.json"
  $S "${PROBE[@]}" --checks hang --cap 60 --out "$ROOT/stale"
  expect_rc stale-out $? 64
}

scenario_no_expect() {
  note "no-expect: a session with --app but no --expect is refused (it could only pass with 0 checks)"
  $S --jar "$JAR" --app "$APP" --checks hang --cap 60 --out "$ROOT/no-expect"
  expect_rc no-expect $? 64
}

scenario_skip_only() {
  note "skip-only: results whose only check is skip give exit 2 (no passing evidence)"
  $S "${PROBE[@]}" --checks hang --cap 120 --out "$ROOT/skip-only" \
    --cmd "$(write_results '{"plugin":"takx-probe","checks":[{"id":"a","status":"skip"}]}')"
  expect_rc skip-only $? 2
}

scenario_two_docs() {
  note "two-docs: a results file holding two JSON documents is invalid (the second one's fail must not be dropped)"
  $S "${PROBE[@]}" --checks hang --cap 120 --out "$ROOT/two-docs" \
    --cmd "$(write_results '{"checks":[{"id":"a","status":"pass"}]}{"checks":[{"id":"b","status":"fail"}]}')"
  expect_rc two-docs $? 2
}

scenario_crash_owner() {
  note "crash-owner: a session that stopped the owner's TAKX is SIGKILLed; the next session restarts the owner's TAKX"
  ensure_owner_takx
  owner_takx_running && ok "crash-owner: owner's TAKX running before" || bad "crash-owner: owner's TAKX not running before"
  $S "${PROBE[@]}" --checks hang --out "$ROOT/crash-owner-a" >"$ROOT/crash-owner-a.out" 2>&1 & local a=$!
  wait_for "$ROOT/crash-owner-a/session.log" 'TAKX ready' 120 || bad "crash-owner: first session never got ready"
  kill -KILL $a; wait $a 2>/dev/null
  $S "${PROBE[@]}" --lock-wait 10 --out "$ROOT/crash-owner-b"
  expect_rc crash-owner-next $? 0
  grep -q "restarting the owner's TAKX" "$ROOT/crash-owner-b/session.log" && ok "crash-owner: next session restarted the owner's TAKX" || bad "crash-owner: owner's TAKX not restarted"
  sleep 2
  owner_takx_running && ok "crash-owner: owner's TAKX running after" || bad "crash-owner: owner's TAKX not running after"
  [ ! -e "${TAKX_STATE_DIR:-/tmp/takx-reactive.state}/owner-pending" ] && ok "crash-owner: restart marker cleared" || bad "crash-owner: restart marker left behind"
  baseline_ok crash-owner
}

scenario_cmd_skip() {
  note "cmd-skip: a --cmd-only session (no --app/--expect) whose results are all skip gives exit 2"
  $S --cap 120 --out "$ROOT/cmd-skip" --cmd "$(write_results '{"checks":[{"id":"a","status":"skip"}]}')"
  expect_rc cmd-skip $? 2
}

scenario_waiter_dirty() {
  note "waiter-dirty: a waiter interrupted while the holder crashes with a jar under test installed restarts the owner's TAKX only on the baseline"
  ensure_owner_takx
  local idx=/usr/local/TAKX/ProjectData/indices/plugin.takxprobe-0.1.0.idx
  rm -f "$idx"
  # A stops the owner's TAKX, installs the probe, kills its own TAKX and then hangs, so the jar stays in plugins/.
  $S "${PROBE[@]}" --checks hang --out "$ROOT/waiter-dirty-a" --cmd 'kill -KILL $TAKX_PID; exec sleep 201' >"$ROOT/waiter-dirty-a.out" 2>&1 & local a=$!
  wait_for "$ROOT/waiter-dirty-a/session.log" 'running test command' 120 || bad "waiter-dirty: holder never ran its command"
  $S "${PROBE[@]}" --out "$ROOT/waiter-dirty-w" >"$ROOT/waiter-dirty-w.out" 2>&1 & local w=$!
  wait_for "$ROOT/waiter-dirty-w.out" 'waiting up to' 30 || bad "waiter-dirty: waiter not waiting"
  kill -TERM $w            # bash runs the trap once flock -w returns, i.e. when the lock frees
  sleep 1
  kill -KILL $a; wait $a 2>/dev/null
  pkill -f 'sleep 201'
  wait $w; expect_rc waiter-dirty-w $? 130
  baseline_ok "waiter-dirty (right after the waiter restarted the owner's TAKX)"
  grep -q "restarting the owner's TAKX" "$ROOT/waiter-dirty-w.out" && ok "waiter-dirty: waiter restarted the owner's TAKX" || bad "waiter-dirty: waiter did not restart the owner's TAKX"
  sleep 25
  owner_takx_running && ok "waiter-dirty: owner's TAKX running" || bad "waiter-dirty: owner's TAKX not running"
  if [ -e "$idx" ]; then bad "waiter-dirty: owner's TAKX indexed the jar under test ($idx)"; rm -f "$idx"
  else ok "waiter-dirty: owner's ProjectData has no index for the jar under test"; fi
}

# --runs N (#17): TAKX restarted inside one session, on the same throw-away ProjectData.
OWNER_PD=/usr/local/TAKX/ProjectData
scenario_runs() {
  note "runs: --runs 2 restarts TAKX on the same throw-away ProjectData, inside the lock, without touching the owner's ProjectData"
  ensure_owner_takx
  # Per run, --cmd records the TAKX it sees; run 1 marks the time (the owner's TAKX is already stopped by then),
  # run 2 checks that the lock is still held and that nothing under the owner's ProjectData was written since.
  local cmd='echo "run $TAKX_REACTIVE_RUN/$TAKX_REACTIVE_RUNS pid $TAKX_PID results $TAKX_REACTIVE_RESULTS_DIR"
    tr "\0" " " </proc/$TAKX_PID/cmdline | grep -o -- "-Dprojectdata.dir=[^ ]*"
    if [ "$TAKX_REACTIVE_RUN" = 1 ]; then touch "$TAKX_SESSION_DIR/owner-mark"; exit 0; fi
    if flock -n '"$LOCK"' true; then echo "LOCK FREE during run $TAKX_REACTIVE_RUN"; else echo "lock held"; fi
    [ -f "$TAKX_SESSION_DIR/owner-mark" ] && [ -d '"$OWNER_PD"' ] || { echo "no owner-mark or owner ProjectData"; exit 1; }
    w=$(find '"$OWNER_PD"' -newer "$TAKX_SESSION_DIR/owner-mark" | head -n5)
    if [ -z "$w" ]; then echo "owner ProjectData untouched"; else echo "owner ProjectData written: $w"; fi'
  $S "${PROBE[@]}" --runs 2 --cmd "$cmd" --out "$ROOT/runs"
  expect_rc runs $? 0
  local r1 r2 p1 p2
  r1=$ROOT/runs/results/run1/takx-probe.json; r2=$ROOT/runs/results/run2/takx-probe.json
  jq -e '.checks[] | select(.id == "session-run") | .detail | startswith("run 1/2")' "$r1" >/dev/null && ok "runs: run 1 results in results/run1" || bad "runs: no run 1 results"
  jq -e '.checks[] | select(.id == "map-kept-across-restart" and .status == "pass")' "$r2" >/dev/null &&
    ok "runs: run 2 still sees run 1's map marker (same ProjectData, saved by a clean stop)" || bad "runs: run 2 did not see run 1's marker"
  p1=$(awk '/^run 1\/2 pid/ {print $4}' "$ROOT/runs/cmd.run1.out"); p2=$(awk '/^run 2\/2 pid/ {print $4}' "$ROOT/runs/cmd.run2.out")
  [ -n "$p1" ] && [ -n "$p2" ] && [ "$p1" != "$p2" ] && ok "runs: two TAKX processes ($p1, $p2)" || bad "runs: TAKX pids '$p1' '$p2'"
  # The installed vmoptions' projectdata.dir comes first on TAKX's command line; the session's -J one, last, wins.
  if [ "$(grep -h -- -Dprojectdata.dir "$ROOT/runs/cmd.run1.out" | tail -n1)" = "-Dprojectdata.dir=$ROOT/runs/takx-data" ] &&
    [ "$(grep -h -- -Dprojectdata.dir "$ROOT/runs/cmd.run2.out" | tail -n1)" = "-Dprojectdata.dir=$ROOT/runs/takx-data" ]; then
    ok "runs: both runs on the session's ProjectData"; else bad "runs: a run was not on $ROOT/runs/takx-data"; fi
  grep -q 'lock held' "$ROOT/runs/cmd.run2.out" && ok "runs: lock held during run 2" || bad "runs: lock not held during run 2"
  grep -q 'owner ProjectData untouched' "$ROOT/runs/cmd.run2.out" && ok "runs: owner's ProjectData untouched across the restart" ||
    bad "runs: $(grep 'owner ProjectData' "$ROOT/runs/cmd.run2.out")"
  grep -q 'stopping the session.s TAKX' "$ROOT/runs/session.log" && ! grep -q 'sending SIGKILL' "$ROOT/runs/session.log" &&
    ok "runs: TAKX stopped with SIGTERM between runs" || bad "runs: TAKX not stopped cleanly between runs"
  jq -e '.runs == 2 and .runsCompleted == 2' "$ROOT/runs/summary.json" >/dev/null && ok "runs: summary reports 2/2 runs" || bad "runs: summary runs wrong"
  baseline_ok runs; no_session_takx runs
  sleep 2
  owner_takx_running && ok "runs: owner's TAKX restarted after the session" || bad "runs: owner's TAKX not running after"
}

scenario_runs_fail() {
  note "runs-fail: a check failing only in run 2 fails the session"
  $S "${PROBE[@]}" --runs 2 --checks fail-run2 --out "$ROOT/runs-fail"
  expect_rc runs-fail $? 1
  grep -q 'run2/takx-probe: FAIL deliberate-failure' "$ROOT/runs-fail/session.log" && ok "runs-fail: run 2's failure reported" || bad "runs-fail: run 2's failure not in session.log"
  baseline_ok runs-fail
}

scenario_runs_cap() {
  note "runs-cap: the cap covers every run; results that never come in run 2 hit it (exit 2) even though run 1 passed"
  local t0=$SECONDS
  $S "${PROBE[@]}" --runs 2 --checks hang-run2 --cap 90 --out "$ROOT/runs-cap"
  expect_rc runs-cap $? 2
  [ $((SECONDS - t0)) -lt 140 ] && ok "runs-cap: session ended after $((SECONDS - t0))s" || bad "runs-cap: took $((SECONDS - t0))s"
  grep -q 'hit (run 2/2); results missing: takx-probe' "$ROOT/runs-cap/session.log" && ok "runs-cap: cap hit in run 2" || bad "runs-cap: cap not hit in run 2"
  [ -s "$ROOT/runs-cap/results/run1/takx-probe.json" ] && ok "runs-cap: run 1 had passed" || bad "runs-cap: run 1 had no results"
  baseline_ok runs-cap; no_session_takx runs-cap
}

scenario_runs_interrupt() {
  note "runs-interrupt: Ctrl-C during run 2 restores the baseline"
  setsid "${SIGINT_DFL[@]}" "$S" "${PROBE[@]}" --runs 2 --checks hang-run2 --out "$ROOT/runs-interrupt" >"$ROOT/runs-interrupt.out" 2>&1 & local p=$!
  wait_for "$ROOT/runs-interrupt/session.log" 'waiting for results \(run 2/2\)' 180 || bad "runs-interrupt: session never got to run 2"
  kill -INT -- "-$p"
  wait $p; expect_rc runs-interrupt $? 130
  baseline_ok runs-interrupt; no_session_takx runs-interrupt
}

scenario_runs_sigkill_first() {
  note "runs-sigkill-first: the session's first stop has to SIGKILL a leftover TAKX; a clean stop between runs still passes"
  # A leaves a TAKX that ignores SIGTERM (SIGSTOPped) and is SIGKILLed itself.
  $S "${PROBE[@]}" --checks hang --out "$ROOT/runs-sigkill-first-a" --cmd 'kill -STOP $TAKX_PID; exec sleep 202' \
    >"$ROOT/runs-sigkill-first-a.out" 2>&1 & local a=$!
  wait_for "$ROOT/runs-sigkill-first-a/session.log" 'running test command' 120 || bad "runs-sigkill-first: holder never ran its command"
  sleep 1
  kill -KILL $a; wait $a 2>/dev/null
  pkill -f 'sleep 202'
  $S "${PROBE[@]}" --runs 2 --lock-wait 10 --out "$ROOT/runs-sigkill-first-b"
  expect_rc runs-sigkill-first $? 0
  grep -q 'leftover TAKX.*' "$ROOT/runs-sigkill-first-b/session.log" && grep -q 'sending SIGKILL' "$ROOT/runs-sigkill-first-b/session.log" &&
    ok "runs-sigkill-first: first stop needed SIGKILL" || bad "runs-sigkill-first: first stop did not need SIGKILL (scenario didn't set up)"
  jq -e '.runsCompleted == 2' "$ROOT/runs-sigkill-first-b/summary.json" >/dev/null && ok "runs-sigkill-first: both runs completed" || bad "runs-sigkill-first: not both runs completed"
  baseline_ok runs-sigkill-first; no_session_takx runs-sigkill-first
}

scenario_runs_takx_dies() {
  note "runs-takx-dies: TAKX exits on its own after run 1's results; the session stops with exit 3 instead of starting run 2"
  local cmd='[ "$TAKX_REACTIVE_RUN" = 1 ] || exit 0
    until [ -f "$TAKX_REACTIVE_RESULTS_DIR/takx-probe.json" ]; do sleep 0.2; done
    kill -KILL "$TAKX_PID"; while kill -0 "$TAKX_PID" 2>/dev/null; do sleep 0.2; done; echo "killed TAKX $TAKX_PID"'
  $S "${PROBE[@]}" --runs 2 --cmd "$cmd" --out "$ROOT/runs-takx-dies"
  expect_rc runs-takx-dies $? 3
  grep -q 'exited on its own during run 1' "$ROOT/runs-takx-dies/session.log" && ok "runs-takx-dies: reported TAKX exiting on its own" || bad "runs-takx-dies: no 'exited on its own' message"
  [ ! -e "$ROOT/runs-takx-dies/results/run2/takx-probe.json" ] && [ "$(grep -c 'TAKX started (pid [0-9]*, session)' "$ROOT/runs-takx-dies/session.log")" = 1 ] &&
    ok "runs-takx-dies: run 2 never started" || bad "runs-takx-dies: run 2 started"
  baseline_ok runs-takx-dies; no_session_takx runs-takx-dies
}

scenario_dump() {
  note "dump: a plugin blocks the EDT, asks for a thread dump and never writes results; the session dumps TAKX's threads on the request and at the cap, keeps the partial results and the takx.log tail (#41)"
  local t0=$SECONDS d=$ROOT/dump
  $S "${PROBE[@]}" --checks hang-edt --cap 75 --out "$d"
  expect_rc dump $? 2
  [ $((SECONDS - t0)) -lt 140 ] && ok "dump: session ended after $((SECONDS - t0))s" || bad "dump: took $((SECONDS - t0))s"
  grep -q 'thread dump 1 (requested by a plugin: takx-probe: EDT blocked' "$d/session.log" && ok "dump: dumped on the plugin's request" || bad "dump: no dump on the plugin's request"
  grep -q 'blockEdtForSelftest' "$d/threads-1.txt" 2>/dev/null && ok "dump: threads-1.txt shows the EDT in blockEdtForSelftest" || bad "dump: threads-1.txt doesn't show the blocked EDT"
  grep -q '"AWT-EventQueue-0".* at .*blockEdtForSelftest\|"AWT-EventQueue-0".*< .*blockEdtForSelftest' "$d/session.log" && ok "dump: session.log names where the EDT is" || bad "dump: session.log doesn't say where the EDT is"
  grep -q 'thread dump 2 (cap hit, results missing: takx-probe)' "$d/session.log" && [ -s "$d/threads-2.txt" ] && ok "dump: dumped again at the cap, before stopping TAKX" || bad "dump: no dump at the cap"
  grep -q 'takx-probe' "$d/threads-1.takx-tail.log" 2>/dev/null && ok "dump: takx.log tail saved next to the dump" || bad "dump: no takx.log tail"
  grep -q 'takx-probe(partial): PASS before-hang' "$d/session.log" && ok "dump: partial results reported" || bad "dump: partial results not reported"
  jq -e '.results.partial == 1 and .threadDumps == 2 and .externalStop == false' "$d/summary.json" >/dev/null && ok "dump: summary.json counts the partial file and the dumps" || bad "dump: summary.json: $(jq -c '{results, threadDumps, externalStop}' "$d/summary.json")"
  baseline_ok dump; no_session_takx dump
}

scenario_dump_sigquit() {
  note "dump-sigquit: with no jcmd/jstack the dump comes from SIGQUIT via TAKX's stdout (#41)"
  local d=$ROOT/dump-sigquit
  TAKX_DUMP_VIA=sigquit $S "${PROBE[@]}" --checks hang-edt --cap 75 --out "$d"
  expect_rc dump-sigquit $? 2
  grep -q 'thread dump 1 .* via SIGQUIT' "$d/session.log" && grep -q 'Full thread dump' "$d/threads-1.txt" 2>/dev/null &&
    grep -q 'blockEdtForSelftest' "$d/threads-1.txt" && ok "dump-sigquit: SIGQUIT dump shows the blocked EDT" || bad "dump-sigquit: no SIGQUIT dump with the blocked EDT"
  baseline_ok dump-sigquit; no_session_takx dump-sigquit
}

scenario_external_term() {
  note "external-term: something else SIGTERMs the session's TAKX; the session says so instead of only 'results missing' (#41)"
  local d=$ROOT/external-term
  $S "${PROBE[@]}" --checks hang --cmd 'kill -TERM "$TAKX_PID"' --out "$d"
  expect_rc external-term $? 2
  grep -q 'stopped by a SIGTERM this script did not send' "$d/session.log" && ok "external-term: external SIGTERM reported" || bad "external-term: external SIGTERM not reported"
  jq -e '.externalStop == true' "$d/summary.json" >/dev/null && ok "external-term: summary.json externalStop" || bad "external-term: summary.json externalStop not set"
  baseline_ok external-term; no_session_takx external-term
}

# log-rotation (no TAKX): the session's takx.log slice across log4j rotations (#41 review 2).
rotate_max() { # log4j "max" strategy, as TAKX uses: newest rotated file has the highest index (at most $2)
  local d=$1 max=$2 n k
  n=$(find "$d" -maxdepth 1 -name 'takx.log.[0-9]' | wc -l)
  if [ "$n" -lt "$max" ]; then mv "$d/takx.log" "$d/takx.log.$((n + 1))"
  else
    rm -f "$d/takx.log.1"
    for k in $(seq 2 "$max"); do mv "$d/takx.log.$k" "$d/takx.log.$((k - 1))"; done
    mv "$d/takx.log" "$d/takx.log.$max"
  fi
  sleep 0.05; : >"$d/takx.log"
}
old_log_slice() { # the order before 403a4bd (.3 .2 .1), as a control: it must fail the same check
  local f found=0
  for f in "$TAKX_HOME/takx.log.3" "$TAKX_HOME/takx.log.2" "$TAKX_HOME/takx.log.1" "$TAKX_HOME/takx.log"; do
    [ -f "$f" ] || continue
    if [ "$found" = 0 ] && [ "$(inode_of "$f")" = "$LOG_INODE" ]; then found=1; tail -c +"$((LOG_OFFSET + 1))" "$f"
    elif [ "$found" = 1 ]; then cat "$f"; fi
  done
}
scenario_log_rotation() {
  note "log-rotation: the session's takx.log slice follows TAKX's rotation and never picks up an older file's dump marker (no TAKX)"
  local d=$ROOT/log-rotation pre i want got old max
  mkdir -p "$d"
  # The script's own functions, taken from it, run against a fake TAKX_HOME.
  # shellcheck disable=SC1090
  source <(sed -n -e '/^inode_of() /p' -e '/^mark_log_position() {/,/^}/p' -e '/^log_slice() {/,/^}/p' "$S")
  for pre in 0 1 2 3 5; do
    max=3; [ "$pre" -gt 3 ] && max=$pre
    TAKX_HOME=$d/home-$pre; rm -rf "$TAKX_HOME"; mkdir -p "$TAKX_HOME"
    for i in $(seq 1 "$pre"); do echo "older $i [takx-session:thread-dump] stale request" >"$TAKX_HOME/takx.log.$i"; sleep 0.05; done
    echo "before the mark [takx-session:thread-dump] stale request" >"$TAKX_HOME/takx.log"
    # shellcheck disable=SC2034 # read by mark_log_position
    FIRST_LOG_SET=""; mark_log_position
    echo "session 1" >>"$TAKX_HOME/takx.log"
    rotate_max "$TAKX_HOME" "$max"; echo "session 2" >>"$TAKX_HOME/takx.log"
    rotate_max "$TAKX_HOME" "$max"; echo "session 3" >>"$TAKX_HOME/takx.log"
    want=$'session 1\nsession 2\nsession 3'
    got=$(log_slice)
    [ "$got" = "$want" ] && ok "log-rotation ($pre rotated files before): slice is exactly the session's lines" ||
      bad "log-rotation ($pre rotated files before): got $(printf '%q' "$got")"
    old=$(old_log_slice)
    if [ "$pre" -gt 0 ]; then
      [ "$old" != "$want" ] && ok "log-rotation ($pre): the old .3 .2 .1 order gets it wrong (control)" || bad "log-rotation ($pre): control didn't fail"
    fi
    [ "$pre" = 3 ] && { grep -q 'stale request' <<<"$old" && ok "log-rotation (3): the old order picks up a stale dump marker (control: the stray dumps)" ||
      bad "log-rotation (3): control didn't pick up the stale marker"; }
  done
}

# Lost display (#59). The session runs on a throw-away X server (Xvfb, else Xephyr nested in the desktop) on a free
# display number with its own cookie; the selftest kills (and restarts) that server, never the real desktop. These
# sessions use --restore never, so the owner's TAKX isn't started on the throw-away display; ensure_owner_takx puts
# it back on the real one afterwards.
XSERVER=${SELFTEST_XSERVER:-$(command -v Xvfb || command -v Xephyr || true)}
XNUM="" XPID="" XAUTH=""
x_start() { # start (or restart) the throw-away X server on :$XNUM
  if [ -z "$XNUM" ]; then
    XNUM=90; while [ -e "/tmp/.X11-unix/X$XNUM" ] || [ -e "/tmp/.X$XNUM-lock" ]; do XNUM=$((XNUM + 1)); done
    XAUTH=$ROOT/xauth-$XNUM; xauth -f "$XAUTH" add ":$XNUM" . "$(mcookie)" 2>/dev/null
  fi
  case $(basename "$XSERVER") in
    Xephyr) "$XSERVER" ":$XNUM" -auth "$XAUTH" -nolisten tcp -screen 1280x800 >>"$ROOT/x-$XNUM.log" 2>&1 & ;;
    *) "$XSERVER" ":$XNUM" -auth "$XAUTH" -nolisten tcp -screen 0 1280x800x24 >>"$ROOT/x-$XNUM.log" 2>&1 & ;;
  esac
  XPID=$!; echo "$XPID" >"$ROOT/x-$XNUM.pid"
  local t=0; until DISPLAY=:$XNUM XAUTHORITY=$XAUTH xdpyinfo >/dev/null 2>&1; do sleep 0.2; t=$((t + 1)); [ $t -ge 50 ] && return 1; done
  return 0
}
x_kill() { # by pid file: the server may have been restarted by a background helper
  local p; p=$(cat "$ROOT/x-$XNUM.pid" 2>/dev/null)
  if [ -n "$p" ] && kill -TERM "$p" 2>/dev/null; then kill -CONT "$p" 2>/dev/null; while kill -0 "$p" 2>/dev/null; do sleep 0.1; done; fi
  XPID=""; rm -f "$ROOT/x-$XNUM.pid"
}
# on_session_start LOG N ACTION: run ACTION (a function, given the TAKX pid) 3 s after each of the session's first N
# TAKX starts; returns when the session has written its summary line.
on_session_start() { on_log_line "$1" 'TAKX started (pid [0-9]*, session)' "$2" "$3" 3; }
# on_log_line LOG REGEX N ACTION DELAY: run ACTION (given the latest session TAKX pid) DELAY s after each of the first
# N lines matching REGEX.
on_log_line() {
  local log=$1 re=$2 max=$3 action=$4 delay=$5 seen=0 n pid
  while ! grep -q '^takx-session: ' "$log" 2>/dev/null; do
    n=$(grep -c -- "$re" "$log" 2>/dev/null); n=${n:-0}
    if [ "$n" -gt "$seen" ]; then
      seen=$n
      pid=$(grep -o 'TAKX started (pid [0-9]*, session)' "$log" | tail -n1 | grep -o '[0-9]*')
      if [ "$seen" -le "$max" ]; then sleep "$delay"; "$action" "$pid"; fi
    fi
    sleep 0.3
  done
}
freeze_x() { # SIGSTOP the throw-away X server for good: a frozen (hung) X server
  local p; p=$(cat "$ROOT/x-$XNUM.pid")
  echo "selftest: freezing X :$XNUM (pid $p) for good (TAKX $1)"; kill -STOP "$p"
}
stall_x() { # SIGSTOP the throw-away X server for 7 s: a stall, not a lost display
  local p; p=$(cat "$ROOT/x-$XNUM.pid")
  echo "selftest: stalling X :$XNUM (pid $p) for 7 s (TAKX $1)"; kill -STOP "$p"; sleep 7; kill -CONT "$p"
}
# The owner's TAKX restarted on the throw-away display (--restore always scenarios) is moved back to the real display
# through --hold (a clean SIGTERM stop, then a start on the baseline) before that server is killed.
owner_on_xnum() {
  local p
  for p in $(pgrep -f -- "$PATTERN"); do
    tr '\0' ' ' </proc/"$p"/cmdline 2>/dev/null | grep -q -- '-Dprojectdata.dir=/usr/local/TAKX -classpath' || continue
    tr '\0' '\n' </proc/"$p"/environ 2>/dev/null | grep -qx "DISPLAY=:$XNUM" && return 0
  done
  return 1
}
owner_back_to_desktop() {
  owner_on_xnum || return 0
  $S --hold >"$ROOT/owner-back.out" 2>&1 & local h=$!
  wait_for "$ROOT/owner-back.out" 'TAKX is running' 600
  kill -TERM $h; wait $h
}
crash_x_restart() { echo "selftest: killing X :$XNUM (TAKX $1) and starting a new one in 4 s"; x_kill; sleep 4; x_start; }
crash_x() { echo "selftest: killing X :$XNUM (TAKX $1) for good"; x_kill; }
kill_takx() { echo "selftest: SIGKILL TAKX $1 during startup (display left alone)"; kill -KILL "$1"; }
x_session() { # x_session NAME [session options...]: a probe session on the throw-away display
  local name=$1; shift
  DISPLAY=:$XNUM XAUTHORITY=$XAUTH $S "${PROBE[@]}" --restore never --out "$ROOT/$name" "$@"
}
display_common() { # display_common NAME: what must hold after every display scenario
  # plugins/ as the session left it (plugins-after.txt): other agents' sessions may have taken the lock since.
  local got want
  got=$(awk '{print $2}' "$ROOT/$1/plugins-after.txt" 2>/dev/null | sed 's#^\./##' | sort)
  want=$(grep -v '^#' scripts/takx-baseline.txt | awk '{print $2}' | sort)
  if [ -n "$got" ] && [ "$got" = "$want" ] && jq -e '.baselineRestored' "$ROOT/$1/summary.json" >/dev/null; then
    ok "$1: plugins/ was the baseline when the session ended"; else bad "$1: plugins/ not restored to the baseline"; fi
  # This session's TAKX processes only: other agents' session TAKX may be up by now.
  local pid left=""
  for pid in $(grep -o 'TAKX started (pid [0-9]*, session)' "$ROOT/$1/session.log" | grep -o '[0-9]*' | tr '\n' ' '); do
    kill -0 "$pid" 2>/dev/null && left="$left $pid"
  done
  if [ -z "$left" ]; then ok "$1: none of the session's TAKX left running"; else bad "$1: session TAKX still running:$left"; fi
  # Other agents may hold the lock by now; what matters is that this session doesn't.
  if grep -q "out=$ROOT/$1\$" "${TAKX_STATE_DIR:-/tmp/takx-reactive.state}/holder" 2>/dev/null; then bad "$1: still the lock holder"; else ok "$1: lock released"; fi
}
need_xserver() { [ -n "$XSERVER" ] && return 0; bad "$1: no Xvfb or Xephyr to simulate a lost display (set SELFTEST_XSERVER)"; return 1; }

scenario_display_retry() {
  note "display-retry: the X server dies during TAKX's startup and comes back; the session reports the lost display, waits, retries once and passes"
  need_xserver display-retry || return; x_start || { bad "display-retry: throw-away X server didn't start"; return; }
  local d=$ROOT/display-retry
  on_session_start "$d/session.log" 1 crash_x_restart >"$ROOT/display-retry.killer" 2>&1 & local k=$!
  x_session display-retry; expect_rc display-retry $? 0
  wait $k
  grep -q 'DISPLAY LOST (TAKX not started, attempt 1/2, run 1/1): .*\(no longer accepts connections\|X socket changed\)' "$d/session.log" &&
    ok "display-retry: lost display reported (not as a TAKX start failure)" || bad "display-retry: no DISPLAY LOST line for attempt 1"
  grep -q 'display :[0-9]* is back after' "$d/session.log" && grep -q 'retrying the session (attempt 2/2)' "$d/session.log" &&
    ok "display-retry: waited for the display, then retried" || bad "display-retry: no wait/retry in session.log"
  [ "$(grep -c 'TAKX started (pid [0-9]*, session)' "$d/session.log")" = 2 ] && ok "display-retry: exactly two TAKX starts" || bad "display-retry: TAKX starts != 2"
  jq -e '.verdict == "PASS" and .displayLost == 1 and .attempts == 2 and .displayEvidence == ["display-lost-1.txt"]' "$d/summary.json" >/dev/null &&
    ok "display-retry: summary.json displayLost 1, attempts 2" || bad "display-retry: summary.json $(jq -c '{verdict, displayLost, attempts, displayEvidence}' "$d/summary.json")"
  grep -q '^before: x=yes' "$d/display-lost-1.txt" && grep -q '^after:  x=no\|^after:  x=yes sock=' "$d/display-lost-1.txt" &&
    ok "display-retry: evidence file has the before/after fingerprints" || bad "display-retry: evidence file incomplete"
  [ -d "$d/attempt1" ] && [ -s "$d/results/takx-probe.json" ] && ok "display-retry: attempt 1 kept in attempt1/, attempt 2's results counted" || bad "display-retry: attempt dirs wrong"
  jq -e '.checks[] | select(.id == "map-starts-clean" and .status == "pass")' "$d/results/takx-probe.json" >/dev/null &&
    ok "display-retry: attempt 2 started on a fresh ProjectData (map-starts-clean)" || bad "display-retry: attempt 2 map not clean"
  x_kill; display_common display-retry
}

scenario_display_twice() {
  note "display-twice: the X server dies in both attempts; the second loss fails with exit 6 (DISPLAY-LOST); the display is back seconds later and the owner's TAKX is restarted on it"
  need_xserver display-twice || return; x_start || { bad "display-twice: throw-away X server didn't start"; return; }
  local d=$ROOT/display-twice
  on_session_start "$d/session.log" 2 crash_x_restart >"$ROOT/display-twice.killer" 2>&1 & local k=$!
  x_session display-twice --restore always; expect_rc display-twice $? 6
  wait $k
  grep -q 'display was lost again in attempt 2; not retrying' "$d/session.log" && ok "display-twice: no third attempt" || bad "display-twice: no 'lost again' line"
  jq -e '.verdict == "DISPLAY-LOST" and .displayLost == 2 and .attempts == 2 and (.displayEvidence | length) == 2 and .baselineRestored' "$d/summary.json" >/dev/null &&
    ok "display-twice: summary.json DISPLAY-LOST, displayLost 2" || bad "display-twice: summary.json $(jq -c '{verdict, displayLost, attempts, displayEvidence}' "$d/summary.json")"
  case $(jq -r .ownerRestart "$d/summary.json") in
    restarted) grep -q "display :[0-9]* is back after" "$d/session.log" && owner_on_xnum &&
      ok "display-twice: waited for the display, then restarted the owner's TAKX (baseline-guarded launch) on it" || bad "display-twice: owner's TAKX not running after the restart" ;;
    left-to-waiter) ok "display-twice: (owner restart left to another agent's waiting session; restart-after-wait not exercised)" ;;
    *) bad "display-twice: ownerRestart $(jq -r .ownerRestart "$d/summary.json")" ;;
  esac
  owner_back_to_desktop; x_kill; display_common display-twice
}

scenario_display_not_back() {
  note "display-not-back: the X server dies and stays down; the session waits TAKX_DISPLAY_WAIT, doesn't retry, exit 6; the owner's TAKX restart stays pending"
  need_xserver display-not-back || return; x_start || { bad "display-not-back: throw-away X server didn't start"; return; }
  local d=$ROOT/display-not-back t0=$SECONDS
  on_session_start "$d/session.log" 1 crash_x >"$ROOT/display-not-back.killer" 2>&1 & local k=$!
  TAKX_DISPLAY_WAIT=15 TAKX_OWNER_DISPLAY_WAIT=5 x_session display-not-back --restore always; expect_rc display-not-back $? 6
  wait $k
  grep -q 'did not come back within 15s' "$d/session.log" && [ "$(grep -c 'TAKX started (pid [0-9]*, session)' "$d/session.log")" = 1 ] &&
    ok "display-not-back: waited 15 s, no retry ($((SECONDS - t0))s)" || bad "display-not-back: wait/retry wrong"
  jq -e '.verdict == "DISPLAY-LOST" and .displayLost == 1 and .attempts == 1' "$d/summary.json" >/dev/null &&
    ok "display-not-back: summary.json DISPLAY-LOST" || bad "display-not-back: summary.json $(jq -c '{verdict, displayLost, attempts}' "$d/summary.json")"
  case $(jq -r .ownerRestart "$d/summary.json") in
    pending) grep -q 'waiting up to 5s before restarting the owner' "$d/session.log" && grep -q "refusing to start TAKX (owner)" "$d/session.log" &&
      grep -q 'owner-takx=PENDING' "$d/session.log" && ok "display-not-back: owner's TAKX not started on the dead display; owner-pending kept and reported" ||
      bad "display-not-back: owner restart path not as expected" ;;
    left-to-waiter) ok "display-not-back: (owner restart left to another agent's waiting session; pending path not exercised)" ;;
    *) bad "display-not-back: ownerRestart $(jq -r .ownerRestart "$d/summary.json")" ;;
  esac
  display_common display-not-back
}

scenario_display_absent() {
  note "display-absent: \$DISPLAY doesn't accept connections when the session starts; exit 6 without touching TAKX"
  need_xserver display-absent || return; x_start || { bad "display-absent: throw-away X server didn't start"; return; }
  x_kill
  TAKX_DISPLAY_WAIT=5 x_session display-absent; expect_rc display-absent $? 6
  # The session's own log: other agents' sessions may stop and start TAKX meanwhile.
  ! grep -q 'stopping\|installed\|TAKX started\|removed jar' "$ROOT/display-absent/session.log" &&
    ok "display-absent: TAKX untouched (no stop, install or start in session.log)" || bad "display-absent: the session touched TAKX"
  jq -e '.verdict == "DISPLAY-LOST"' "$ROOT/display-absent/summary.json" >/dev/null && ok "display-absent: verdict DISPLAY-LOST" || bad "display-absent: verdict wrong"
}

scenario_start_fail_display_ok() {
  note "start-fail-display-ok: TAKX dies during startup while the display stays up; still exit 3 (TAKX-START-FAILED), no retry"
  need_xserver start-fail-display-ok || return; x_start || { bad "start-fail-display-ok: throw-away X server didn't start"; return; }
  local d=$ROOT/start-fail-display-ok
  on_session_start "$d/session.log" 1 kill_takx >"$ROOT/start-fail-display-ok.killer" 2>&1 & local k=$!
  x_session start-fail-display-ok; expect_rc start-fail-display-ok $? 3
  wait $k
  grep -q 'unchanged for [0-9]*s after the failure.*a TAKX failure, not a lost display' "$d/session.log" && ! grep -q 'DISPLAY LOST' "$d/session.log" &&
    ok "start-fail-display-ok: classified as a TAKX failure" || bad "start-fail-display-ok: misclassified"
  [ "$(grep -c 'TAKX started (pid [0-9]*, session)' "$d/session.log")" = 1 ] && ok "start-fail-display-ok: no retry" || bad "start-fail-display-ok: retried"
  jq -e '.verdict == "TAKX-START-FAILED" and .displayLost == 0 and .attempts == 1' "$d/summary.json" >/dev/null &&
    ok "start-fail-display-ok: summary.json displayLost 0" || bad "start-fail-display-ok: summary.json $(jq -c '{verdict, displayLost, attempts}' "$d/summary.json")"
  x_kill; display_common start-fail-display-ok
}

# display-owner-restart / display-owner-pending: the owner's TAKX restart at the end of an exit-6 session. When another
# agent's session is waiting for the lock, the restart is (correctly) left to it, so the scenario tries up to 3 times.
owner_scenario() { # owner_scenario NAME ACTION WANT [env...]
  local name=$1 action=$2 want=$3 try d got; shift 3
  for try in 1 2 3; do
    x_start || { bad "$name: throw-away X server didn't start"; return; }
    d=$ROOT/$name-$try
    on_session_start "$d/session.log" 2 "$action" >"$ROOT/$name-$try.killer" 2>&1 & local k=$!
    env "$@" DISPLAY=":$XNUM" XAUTHORITY="$XAUTH" "$S" "${PROBE[@]}" --restore always --out "$d"; local rc=$?
    wait $k
    got=$(jq -r .ownerRestart "$d/summary.json" 2>/dev/null)
    if [ "$got" = left-to-waiter ]; then
      echo "($name try $try: another session was waiting for the lock; trying again)"; owner_back_to_desktop; x_kill; continue
    fi
    expect_rc "$name" "$rc" 6
    OWNER_D=$d; OWNER_GOT=$got
    return 0
  done
  bad "$name: another session waited for the lock in all 3 tries; owner restart path not exercised"; OWNER_D=""; return 1
}
scenario_display_owner_restart() {
  note "display-owner-restart: exit 6 (display lost twice), the display is back seconds later: cleanup waits for it and restarts the owner's TAKX"
  need_xserver display-owner-restart || return
  owner_scenario display-owner-restart crash_x_restart restarted || return
  local d=$OWNER_D
  [ "$OWNER_GOT" = restarted ] && grep -q "not answering; waiting up to 60s before restarting the owner" "$d/session.log" &&
    grep -q "display :[0-9]* is back after" "$d/session.log" && grep -q "TAKX started (pid [0-9]*, owner)" "$d/session.log" &&
    ok "display-owner-restart: waited for the display, then restarted the owner's TAKX" || bad "display-owner-restart: ownerRestart $OWNER_GOT"
  sleep 2
  owner_on_xnum && ok "display-owner-restart: owner's TAKX running on the display that came back" || bad "display-owner-restart: owner's TAKX not running"
  grep -q '"ownerRestart": "restarted"' "$d/summary.json" && ok "display-owner-restart: summary.json ownerRestart restarted" || bad "display-owner-restart: summary.json ownerRestart"
  owner_back_to_desktop; x_kill; display_common "$(basename "$d")"
}
scenario_display_owner_pending() {
  note "display-owner-pending: exit 6 and the display stays down: the owner's TAKX isn't started on it; owner-pending is kept and reported"
  need_xserver display-owner-pending || return
  owner_scenario display-owner-pending crash_x pending TAKX_DISPLAY_WAIT=10 TAKX_OWNER_DISPLAY_WAIT=5 || return
  local d=$OWNER_D
  [ "$OWNER_GOT" = pending ] && grep -q 'waiting up to 5s before restarting the owner' "$d/session.log" &&
    grep -q 'refusing to start TAKX (owner)' "$d/session.log" && grep -q 'owner-pending stays' "$d/session.log" &&
    ok "display-owner-pending: refused to start the owner's TAKX on the dead display; owner-pending kept" || bad "display-owner-pending: ownerRestart $OWNER_GOT"
  grep -q 'owner-takx=PENDING' "$d/session.log" && grep -q '"ownerRestart": "pending"' "$d/summary.json" &&
    ok "display-owner-pending: summary line and summary.json say so" || bad "display-owner-pending: not reported"
  ! grep -q "TAKX started (pid [0-9]*, owner)" "$d/session.log" && ok "display-owner-pending: no owner TAKX started" || bad "display-owner-pending: an owner TAKX was started"
  x_kill; display_common "$(basename "$d")"
  ensure_owner_takx
}

scenario_display_frozen() {
  note "display-frozen: the X server freezes for good (SIGSTOP) during TAKX's startup; reported as a lost display (exit 6), not a TAKX failure"
  need_xserver display-frozen || return; x_start || { bad "display-frozen: throw-away X server didn't start"; return; }
  local d=$ROOT/display-frozen
  on_session_start "$d/session.log" 1 freeze_x >"$ROOT/display-frozen.killer" 2>&1 & local k=$!
  TAKX_START_TIMEOUT=40 TAKX_DISPLAY_WAIT=10 x_session display-frozen; expect_rc display-frozen $? 6
  wait $k
  grep -q 'DISPLAY LOST (TAKX not started, attempt 1/2, run 1/1): X server on :[0-9]* not answering: every probe for [0-9]*s timed out' "$d/session.log" &&
    ok "display-frozen: frozen X reported as a lost display" || bad "display-frozen: not reported as a lost display"
  ! grep -q 'a TAKX failure, not a lost display' "$d/session.log" && grep -q 'did not come back within 10s' "$d/session.log" &&
    ok "display-frozen: waited for it, no retry on a display that stays frozen" || bad "display-frozen: wrong path"
  jq -e '.verdict == "DISPLAY-LOST" and .displayLost == 1 and .attempts == 1 and .baselineRestored' "$d/summary.json" >/dev/null &&
    ok "display-frozen: summary.json DISPLAY-LOST" || bad "display-frozen: summary.json $(jq -c '{verdict, displayLost, attempts}' "$d/summary.json")"
  grep -q '^why: .*not answering' "$d/display-lost-1.txt" && ok "display-frozen: evidence file" || bad "display-frozen: no evidence file"
  x_kill; display_common display-frozen
}

scenario_display_frozen_cap() {
  note "display-frozen-cap: the X server freezes for good and the cap comes first; still exit 2, but the summary says the display was unresponsive"
  need_xserver display-frozen-cap || return; x_start || { bad "display-frozen-cap: throw-away X server didn't start"; return; }
  local d=$ROOT/display-frozen-cap
  on_session_start "$d/session.log" 1 freeze_x >"$ROOT/display-frozen-cap.killer" 2>&1 & local k=$!
  x_session display-frozen-cap --cap 60; expect_rc display-frozen-cap $? 2
  wait $k
  jq -e '.capHit and .displayAtCap == "unresponsive"' "$d/summary.json" >/dev/null && grep -q 'cap-hit display=unresponsive' "$d/session.log" &&
    ok "display-frozen-cap: summary.json displayAtCap unresponsive, summary line display=unresponsive" || bad "display-frozen-cap: summary $(jq -c '{capHit, displayAtCap}' "$d/summary.json")"
  x_kill; display_common display-frozen-cap
}

scenario_display_stall() {
  note "display-stall: the X server stalls (SIGSTOP 7 s) during TAKX's startup and again during --cmd; nothing is lost, the session passes"
  need_xserver display-stall || return; x_start || { bad "display-stall: throw-away X server didn't start"; return; }
  local d=$ROOT/display-stall
  on_session_start "$d/session.log" 1 stall_x >"$ROOT/display-stall.killer1" 2>&1 & local k1=$!
  on_log_line "$d/session.log" 'running test command' 1 stall_x 1 >"$ROOT/display-stall.killer2" 2>&1 & local k2=$!
  x_session display-stall --cmd 'sleep 15; echo cmd survived'; expect_rc display-stall $? 0
  wait $k1 $k2
  [ "$(cat "$ROOT"/display-stall.killer* | grep -c 'stalling X')" = 2 ] && ok "display-stall: X stalled twice (startup, --cmd)" || bad "display-stall: stalls didn't happen"
  grep -q 'cmd survived' "$d/cmd.out" && grep -q 'test command exited with 0' "$d/session.log" && ok "display-stall: --cmd not killed" || bad "display-stall: --cmd killed or failed"
  ! grep -q 'DISPLAY LOST\|went away\|TAKX exited' "$d/session.log" && ok "display-stall: no lost display, TAKX kept running" || bad "display-stall: stall treated as a loss"
  jq -e '.verdict == "PASS" and .displayLost == 0 and .attempts == 1 and .cmdExit == 0' "$d/summary.json" >/dev/null &&
    ok "display-stall: summary.json PASS, displayLost 0" || bad "display-stall: summary.json $(jq -c '{verdict, displayLost, attempts, cmdExit}' "$d/summary.json")"
  x_kill; display_common display-stall
}

scenario_runs_usage() {
  note "runs-usage: --runs outside 1-5, or with --hold, is refused"
  $S "${PROBE[@]}" --runs 0 --out "$ROOT/runs-usage-0"; expect_rc runs-usage-0 $? 64
  $S "${PROBE[@]}" --runs 6 --out "$ROOT/runs-usage-6"; expect_rc runs-usage-6 $? 64
  $S --hold --runs 2; expect_rc runs-usage-hold $? 64
}

SCENARIOS=("$@")
[ ${#SCENARIOS[@]} -gt 0 ] || SCENARIOS=(pass fail cap concurrent lock-timeout crash interrupt stale-out no-expect skip-only two-docs crash-owner cmd-skip waiter-dirty hold
  runs runs-fail runs-cap runs-interrupt runs-usage runs-sigkill-first runs-takx-dies dump dump-sigquit external-term log-rotation
  display-retry display-twice display-not-back display-absent start-fail-display-ok display-stall display-owner-restart display-owner-pending
  display-frozen display-frozen-cap)
for s in "${SCENARIOS[@]}"; do "scenario_${s//-/_}"; done
# The display scenarios run with --restore never; put the owner's TAKX back on the real display.
case " ${SCENARIOS[*]} " in *" display-"*|*" start-fail-display-ok "*) owner_back_to_desktop; x_kill; ensure_owner_takx ;; esac
# runs-sigkill-first SIGKILLs a stopped TAKX on purpose; a TAKX on a frozen X server (display-frozen*) can't stop cleanly.
if grep -l 'sending SIGKILL' "$ROOT"/*/session.log 2>/dev/null | grep -v '/runs-sigkill-first-\|/display-frozen'; then bad "some session had to SIGKILL TAKX (see files above)"
else ok "no session needed SIGKILL to stop TAKX"; fi
printf '\nselftest output: %s\n' "$ROOT"
if [ ${#FAILED[@]} -gt 0 ]; then printf 'FAILED: %s\n' "${FAILED[@]}"; exit 1; fi
echo "selftest: all scenarios passed"
