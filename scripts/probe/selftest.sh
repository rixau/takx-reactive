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
#            handover handover-crash handover-left-running handover-owner-data handover-session-killed handover-usage fake-takx
#            handover-marked handover-install-edit handover-install-stuck handover-install-dir handover-after-blocked
#            handover-leftovers handover-leftovers-takx cmd-leftovers
#            private-display private-display-lost private-owner-wm private-owner-crash private-real private-usage
#            private-group-kill private-leftover-mismatch private-startup-kill
#            isolated isolated-parallel isolated-beside-classic isolated-kill isolated-kill-all isolated-handover
#            isolated-handover-foreign isolated-slots isolated-usage isolated-runs isolated-sweep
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
# plugins/ as the selftest found it (#244): every session must leave it so, the owner's own jars included. One line per
# entry: name, size, mtime, sha256. (Before #244 this checked plugins/ against takx-baseline.txt, which a session that
# moved the owner's jars out also passed.)
plugins_listing() { (cd /opt/TAKX/plugins && find . -mindepth 1 -maxdepth 1 -printf '%f %s %T@ ' -exec sha256sum {} \; | awk '{print $1, $2, $3, $4}' | LC_ALL=C sort); }
PLUGINS_BEFORE=$(plugins_listing)
printf '%s\n' "$PLUGINS_BEFORE" >"$ROOT/plugins-before.txt"
if [ -z "$(comm -23 <(awk '{print $1}' <<<"$PLUGINS_BEFORE" | sort) <(grep -v '^#' scripts/takx-baseline.txt | awk '{print $2}' | sort))" ]; then
  echo "selftest: note: /opt/TAKX/plugins holds only the baseline, so plugins_ok can't tell a session that puts the owner's jars back from one that leaves them out"
fi
plugins_ok() {
  local now; now=$(plugins_listing)
  if [ "$now" = "$PLUGINS_BEFORE" ]; then ok "$1: plugins/ is as before the selftest ($(wc -l <<<"$now") entries: names, sizes, mtimes, sha256s)"
  else bad "$1: plugins/ differs from before the selftest: $(diff <(echo "$PLUGINS_BEFORE") <(echo "$now") | grep '^[<>]' | cut -c1-80 | tr '\n' ';')"; fi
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
  plugins_ok pass; no_session_takx pass
  private_common pass
}

scenario_fail() {
  note "fail: probe reports a failing check"
  $S "${PROBE[@]}" --checks fail --out "$ROOT/fail"
  expect_rc fail $? 1
  plugins_ok fail
}

scenario_cap() {
  note "cap: probe never writes results; a 45 s cap stops TAKX and restores the baseline"
  local t0=$SECONDS
  $S "${PROBE[@]}" --checks hang --cap 45 --out "$ROOT/cap"
  expect_rc cap $? 2
  [ $((SECONDS - t0)) -lt 100 ] && ok "cap: session ended after $((SECONDS - t0))s" || bad "cap: took $((SECONDS - t0))s"
  grep -q 'hit; results missing: takx-probe' "$ROOT/cap/session.log" && ok "cap: cap hit while waiting for results" || bad "cap: cap not hit in the results wait"
  plugins_ok cap; no_session_takx cap; private_common cap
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
  plugins_ok concurrent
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
  leftover_handled crash crash-a crash-b
  grep -q 'removed jar under test' "$ROOT/crash-b/session.log" && ok "crash: next session removed the leftover jar" || bad "crash: leftover jar not removed"
  private_gone crash-a 5 # SIGKILLed: its watchdog stops the private X server
  plugins_ok crash; private_common crash-next crash-b
}

scenario_interrupt() {
  note "interrupt: Ctrl-C (SIGINT to the process group) mid-session restores the baseline"
  setsid "${SIGINT_DFL[@]}" "$S" "${PROBE[@]}" --checks hang --out "$ROOT/interrupt" >"$ROOT/interrupt.out" 2>&1 & local p=$!
  wait_for "$ROOT/interrupt/session.log" 'waiting for results' 120 || bad "interrupt: session never got to the results wait"
  kill -INT -- "-$p"
  wait $p; expect_rc interrupt $? 130
  plugins_ok interrupt; no_session_takx interrupt; private_common interrupt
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
  plugins_ok hold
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
  plugins_ok crash-owner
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
  plugins_ok "waiter-dirty (right after the waiter restarted the owner's TAKX)"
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
  plugins_ok runs; no_session_takx runs
  sleep 2
  owner_takx_running && ok "runs: owner's TAKX restarted after the session" || bad "runs: owner's TAKX not running after"
}

scenario_runs_fail() {
  note "runs-fail: a check failing only in run 2 fails the session"
  $S "${PROBE[@]}" --runs 2 --checks fail-run2 --out "$ROOT/runs-fail"
  expect_rc runs-fail $? 1
  grep -q 'run2/takx-probe: FAIL deliberate-failure' "$ROOT/runs-fail/session.log" && ok "runs-fail: run 2's failure reported" || bad "runs-fail: run 2's failure not in session.log"
  plugins_ok runs-fail
}

scenario_runs_cap() {
  note "runs-cap: the cap covers every run; results that never come in run 2 hit it (exit 2) even though run 1 passed"
  local t0=$SECONDS
  $S "${PROBE[@]}" --runs 2 --checks hang-run2 --cap 90 --out "$ROOT/runs-cap"
  expect_rc runs-cap $? 2
  [ $((SECONDS - t0)) -lt 140 ] && ok "runs-cap: session ended after $((SECONDS - t0))s" || bad "runs-cap: took $((SECONDS - t0))s"
  grep -q 'hit (run 2/2); results missing: takx-probe' "$ROOT/runs-cap/session.log" && ok "runs-cap: cap hit in run 2" || bad "runs-cap: cap not hit in run 2"
  [ -s "$ROOT/runs-cap/results/run1/takx-probe.json" ] && ok "runs-cap: run 1 had passed" || bad "runs-cap: run 1 had no results"
  plugins_ok runs-cap; no_session_takx runs-cap
}

scenario_runs_interrupt() {
  note "runs-interrupt: Ctrl-C during run 2 restores the baseline"
  setsid "${SIGINT_DFL[@]}" "$S" "${PROBE[@]}" --runs 2 --checks hang-run2 --out "$ROOT/runs-interrupt" >"$ROOT/runs-interrupt.out" 2>&1 & local p=$!
  wait_for "$ROOT/runs-interrupt/session.log" 'waiting for results \(run 2/2\)' 180 || bad "runs-interrupt: session never got to run 2"
  kill -INT -- "-$p"
  wait $p; expect_rc runs-interrupt $? 130
  plugins_ok runs-interrupt; no_session_takx runs-interrupt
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
  plugins_ok runs-sigkill-first; no_session_takx runs-sigkill-first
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
  plugins_ok runs-takx-dies; no_session_takx runs-takx-dies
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
  plugins_ok dump; no_session_takx dump
}

scenario_dump_sigquit() {
  note "dump-sigquit: with no jcmd/jstack the dump comes from SIGQUIT via TAKX's stdout (#41)"
  local d=$ROOT/dump-sigquit
  TAKX_DUMP_VIA=sigquit $S "${PROBE[@]}" --checks hang-edt --cap 75 --out "$d"
  expect_rc dump-sigquit $? 2
  grep -q 'thread dump 1 .* via SIGQUIT' "$d/session.log" && grep -q 'Full thread dump' "$d/threads-1.txt" 2>/dev/null &&
    grep -q 'blockEdtForSelftest' "$d/threads-1.txt" && ok "dump-sigquit: SIGQUIT dump shows the blocked EDT" || bad "dump-sigquit: no SIGQUIT dump with the blocked EDT"
  plugins_ok dump-sigquit; no_session_takx dump-sigquit
}

scenario_external_term() {
  note "external-term: something else SIGTERMs the session's TAKX; the session says so instead of only 'results missing' (#41)"
  local d=$ROOT/external-term
  $S "${PROBE[@]}" --checks hang --cmd 'kill -TERM "$TAKX_PID"' --out "$d"
  expect_rc external-term $? 2
  grep -q 'stopped by a SIGTERM this script did not send' "$d/session.log" && ok "external-term: external SIGTERM reported" || bad "external-term: external SIGTERM not reported"
  jq -e '.externalStop == true' "$d/summary.json" >/dev/null && ok "external-term: summary.json externalStop" || bad "external-term: summary.json externalStop not set"
  plugins_ok external-term; no_session_takx external-term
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
XNUM="" XPID="" XAUTH="" XHOST_PID="" XHOST_WIN=""
x_start() { # start (or restart) the throw-away X server on :$XNUM
  if [ -z "$XNUM" ]; then
    XNUM=90; while [ -e "/tmp/.X11-unix/X$XNUM" ] || [ -e "/tmp/.X$XNUM-lock" ]; do XNUM=$((XNUM + 1)); done
    XAUTH=$ROOT/xauth-$XNUM; xauth -f "$XAUTH" add ":$XNUM" . "$(mcookie)" 2>/dev/null
  fi
  # Xephyr draws into a window on the desktop that is never mapped (as the session's private Xephyr does, #126), so
  # nothing appears there and nothing takes focus. One for the whole selftest; it outlives server restarts.
  if [ "$(basename "$XSERVER")" = Xephyr ] && [ -z "$XHOST_WIN" ]; then
    python3 scripts/x-host-window.py 1280 800 >"$ROOT/x-host-window.out" 2>&1 & XHOST_PID=$!
    local i=0; until XHOST_WIN=$(grep -m1 -o '^0x[0-9a-f]*$' "$ROOT/x-host-window.out" 2>/dev/null); do sleep 0.1; i=$((i + 1)); [ $i -ge 50 ] && break; done
  fi
  case $(basename "$XSERVER") in
    Xephyr) "$XSERVER" ":$XNUM" -auth "$XAUTH" -nolisten tcp -no-host-grab ${XHOST_WIN:+-parent "$XHOST_WIN"} -screen 1280x800 >>"$ROOT/x-$XNUM.log" 2>&1 & ;;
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
  # TAKX_SESSION_DISPLAY=real: the #59 scenarios kill the display the session's TAKX runs on (#126 runs it on a
  # private one by default; private-display-lost covers that).
  local name=$1; shift
  DISPLAY=:$XNUM XAUTHORITY=$XAUTH TAKX_SESSION_DISPLAY=real $S "${PROBE[@]}" --restore never --out "$ROOT/$name" "$@"
}
display_common() { # display_common NAME: what must hold after every display scenario
  # plugins/ as the session left it (plugins-after.txt) against its start (plugins-before.txt), #244: other agents'
  # sessions may have taken the lock since.
  if [ -s "$ROOT/$1/plugins-before.txt" ] && cmp -s "$ROOT/$1/plugins-before.txt" "$ROOT/$1/plugins-after.txt" && jq -e '.baselineRestored' "$ROOT/$1/summary.json" >/dev/null; then
    ok "$1: plugins/ was as before the session when it ended"; else bad "$1: plugins/ not put back as before the session"; fi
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
    env "$@" DISPLAY=":$XNUM" XAUTHORITY="$XAUTH" TAKX_SESSION_DISPLAY=real "$S" "${PROBE[@]}" --restore always --out "$d"; local rc=$?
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

# Private display (#126): the session's TAKX, --cmd and hand-over command run on an X server the session owns (Xvfb,
# else Xephyr in a never-mapped window on the desktop), never on the owner's desktop; the owner's TAKX stays there.
session_private() { # session_private NAME: "PID :N" for every private X server (and Xephyr host-window keeper) the session started
  grep -o 'private display :[0-9]* ([0-9x]*, pid [0-9]*[^)]*' "$ROOT/$1/session.log" 2>/dev/null |
    sed -E 's/^private display (:[0-9]+) \([0-9x]+, pid ([0-9]+)(.*keeper pid ([0-9]+))?.*/\2 \1\n\4 \1/' | grep -E '^[0-9]+ '
}
private_gone() { # private_gone NAME [WAIT]: every private X server the session started has exited (within WAIT s)
  local name=$1 t=${2:-0} pid n left="" lines i
  lines=$(session_private "$name")
  [ -n "$lines" ] || { bad "$name: no private display in session.log"; return; }
  while read -r pid n; do
    i=0; while kill -0 "$pid" 2>/dev/null && [ $i -lt $((t * 5)) ]; do sleep 0.2; i=$((i + 1)); done
    kill -0 "$pid" 2>/dev/null && left="$left $pid($n)"
  done <<<"$lines"
  [ -z "$left" ] && ok "$name: private X server(s) and host-window keepers stopped ($(paste -sd' ' <<<"$lines"))" || bad "$name: still running:$left"
}
private_common() { # private_common NAME [DIR]: the session ran its TAKX on a private display only, and stopped it
  local name=$1 dir=${2:-$1} d b n bad_n=""
  d=$ROOT/$dir
  b=$(jq -r '.display.backend' "$d/summary.json" 2>/dev/null)
  case $b in xvfb|xephyr) ok "$name: display backend $b" ;; *) bad "$name: display backend '$b', wanted xvfb or xephyr (is Xvfb or Xephyr installed?)"; return ;; esac
  # Every TAKX start's display fingerprint names one of the session's private displays, never the desktop.
  for n in $(grep -o 'display :[0-9]*: x=' "$d/session.log" | grep -o '[0-9]*' | sed 's/^/:/'); do
    jq -e --arg n "$n" '.display.sessionDisplays | index($n)' "$d/summary.json" >/dev/null || bad_n="$bad_n $n"
  done
  [ -z "$bad_n" ] && ! jq -e --arg o "$DISPLAY" '.display.sessionDisplays | index($o)' "$d/summary.json" >/dev/null &&
    ok "$name: TAKX started only on the private display(s) $(jq -c .display.sessionDisplays "$d/summary.json")" || bad "$name: TAKX on$bad_n (desktop $DISPLAY)"
  grep -q "private display :[0-9]* ($b) stopped" "$d/session.log" && ok "$name: private display stopped in cleanup" || bad "$name: no 'private display stopped' line"
  jq -e '[.display.sessionDisplays[] | ltrimstr(":") | tonumber] | all(. >= 100)' "$d/summary.json" >/dev/null &&
    ok "$name: private display number(s) from :100 up, never a desktop number" || bad "$name: display $(jq -c .display.sessionDisplays "$d/summary.json")"
  private_gone "$dir"
}
# leftover_handled NAME A B: session A was SIGKILLed with its TAKX up. Either the next session B stopped that TAKX as a
# leftover session one, or it had already exited with A's private display (stopped by A's watchdog, #126). Never taken
# for the owner's, and not running now.
leftover_handled() {
  local name=$1 a=$ROOT/$2 b=$ROOT/$3 pid pids
  pids=$(grep -o -E '(TAKX started \(pid|the hand-over command started TAKX \(pid) [0-9]+' "$a/session.log" | grep -o '[0-9]*$')
  for pid in $pids; do
    if kill -0 "$pid" 2>/dev/null; then bad "$name: A's TAKX $pid still running"; return; fi
    if grep -q "stopping a TAKX this session did not start (pid $pid," "$b/session.log"; then bad "$name: A's TAKX $pid taken for the owner's"; return; fi
  done
  if grep -q 'leftover TAKX from an earlier, crashed session' "$b/session.log"; then ok "$name: next session stopped the leftover TAKX"
  elif [ -n "$pids" ]; then ok "$name: the leftover TAKX ($pids) had exited with the killed session's private display"
  else bad "$name: no TAKX recorded for the killed session"; fi
}
owner_on_real_display() { # the owner's TAKX runs on the selftest's (real) DISPLAY
  local p
  for p in $(pgrep -f -- "$PATTERN"); do
    tr '\0' ' ' </proc/"$p"/cmdline 2>/dev/null | grep -q -- '-Dprojectdata.dir=/usr/local/TAKX -classpath' || continue
    tr '\0' '\n' </proc/"$p"/environ 2>/dev/null | grep -qx "DISPLAY=$DISPLAY" && return 0
  done
  return 1
}

scenario_private_display() {
  note "private-display: TAKX and --cmd run on the private X server; nothing of it is mapped on the desktop and the desktop keeps its focus; the server is stopped and the owner's TAKX is back on the real display"
  ensure_owner_takx
  local d=$ROOT/private-display pd
  ( wait_for "$d/session.log" 'apps to start' 120 && xprop -root _NET_ACTIVE_WINDOW >"$ROOT/private-display.focus0"
    wait_for "$d/session.log" 'running test command' 180 && sleep 2 && {
      xprop -root _NET_ACTIVE_WINDOW >"$ROOT/private-display.focus1"
      xwininfo -root -tree >"$ROOT/private-display.tree"
      for w in $(grep -i -E 'xephyr|takx-session private' "$ROOT/private-display.tree" | awk '{print $1}'); do
        xwininfo -id "$w" | grep -q IsViewable && echo "VIEWABLE $w"
      done >"$ROOT/private-display.viewable"; } ) & local w=$!
  $S "${PROBE[@]}" --cmd 'echo "cmd DISPLAY=$DISPLAY"; tr "\0" "\n" </proc/$TAKX_PID/environ | grep "^DISPLAY=" | sed "s/^/takx /"; xdpyinfo | grep "number of screens"; sleep 3' --out "$d"
  expect_rc private-display $? 0
  wait $w
  pd=$(jq -r '.display.sessionDisplays[0]' "$d/summary.json")
  grep -qx "cmd DISPLAY=$pd" "$d/cmd.out" && grep -qx "takx DISPLAY=$pd" "$d/cmd.out" && [ "$pd" != "$DISPLAY" ] &&
    ok "private-display: TAKX and --cmd had DISPLAY=$pd (desktop $DISPLAY)" || bad "private-display: $(tr '\n' ' ' <"$d/cmd.out")"
  grep -q 'number of screens: *1$' "$d/cmd.out" && ok "private-display: one screen" || bad "private-display: $(grep screens "$d/cmd.out")"
  [ -s "$ROOT/private-display.tree" ] && ! grep -q 'Main_TAKX' "$ROOT/private-display.tree" &&
    ok "private-display: no TAKX window on the desktop while the session's TAKX ran" || bad "private-display: TAKX window on the desktop (or no tree taken)"
  [ -f "$ROOT/private-display.viewable" ] && [ ! -s "$ROOT/private-display.viewable" ] &&
    ok "private-display: no Xephyr window mapped on the desktop" || bad "private-display: $(cat "$ROOT/private-display.viewable" 2>/dev/null)"
  [ -s "$ROOT/private-display.focus0" ] && cmp -s "$ROOT/private-display.focus0" "$ROOT/private-display.focus1" &&
    ok "private-display: desktop focus unchanged by the session's X server and TAKX ($(cat "$ROOT/private-display.focus1"))" ||
    bad "private-display: desktop focus changed: $(cat "$ROOT/private-display.focus0" "$ROOT/private-display.focus1" 2>/dev/null | tr '\n' ' ')"
  jq -e '.display.ownerDisplay == "'"$DISPLAY"'" and .display.ownerDesktopChanges == 0' "$d/summary.json" >/dev/null &&
    grep -q " backend=$(jq -r .display.backend "$d/summary.json") " "$d/session.log" && ok "private-display: summary.json display and summary line" || bad "private-display: summary $(jq -c .display "$d/summary.json")"
  private_common private-display; plugins_ok private-display
  if [ "$(jq -r .ownerRestart "$d/summary.json")" = left-to-waiter ]; then
    ok "private-display: the owner's TAKX restart was left to a session waiting for the lock (not checked here)"
  else
    sleep 2; owner_on_real_display && ok "private-display: owner's TAKX restarted on the real display $DISPLAY" || bad "private-display: owner's TAKX not on $DISPLAY"
  fi
}

crash_private() { # kill the session's (latest) private X server, as a crash would
  local p; p=$(grep -o 'private display :[0-9]* ([0-9x]*, pid [0-9]*' "$PRIVATE_LOG" | tail -n1 | grep -o '[0-9]*$')
  echo "selftest: SIGKILL the private X server (pid $p; TAKX $1)"; kill -KILL "$p"
}
scenario_private_display_lost() {
  note "private-display-lost: the private X server dies during TAKX's startup; a lost display (#59): a new private server, one retry, PASS; both servers stopped"
  local d=$ROOT/private-display-lost; PRIVATE_LOG=$d/session.log
  on_session_start "$d/session.log" 1 crash_private >"$ROOT/private-display-lost.killer" 2>&1 & local k=$!
  $S "${PROBE[@]}" --restore never --out "$d"; expect_rc private-display-lost $? 0
  wait $k
  grep -q 'DISPLAY LOST (TAKX not started, attempt 1/2' "$d/session.log" && grep -q 'the private display :[0-9]* is gone; starting a new' "$d/session.log" &&
    ok "private-display-lost: lost display reported, new private display for the retry" || bad "private-display-lost: no lost display / restart in session.log"
  jq -e '.verdict == "PASS" and .displayLost == 1 and .attempts == 2 and (.display.sessionDisplays | length) == 2' "$d/summary.json" >/dev/null &&
    ok "private-display-lost: PASS on attempt 2, two private displays" || bad "private-display-lost: summary $(jq -c '{verdict, displayLost, attempts, display}' "$d/summary.json")"
  private_common private-display-lost; plugins_ok private-display-lost
  ensure_owner_takx
}

# private-owner-*: the throw-away X server stands in for the owner's desktop (DISPLAY=:$XNUM), and the session runs on
# its own private display. --restore never, so the owner's TAKX isn't started on the throw-away display.
p_session() { # p_session NAME [session options...]
  local name=$1; shift
  DISPLAY=:$XNUM XAUTHORITY=$XAUTH $S "${PROBE[@]}" --restore never --out "$ROOT/$name" "$@"
}
wm_restart_x() { echo "selftest: a new window manager on :$XNUM (TAKX $1)"; DISPLAY=:$XNUM XAUTHORITY=$XAUTH xprop -root -f _NET_SUPPORTING_WM_CHECK 32c -set _NET_SUPPORTING_WM_CHECK "$RANDOM"; }
scenario_private_owner_wm() {
  note "private-owner-wm: the window manager on the owner's display restarts during --cmd; logged, not a failure, TAKX unaffected (PASS)"
  need_xserver private-owner-wm || return; x_start || { bad "private-owner-wm: throw-away X server didn't start"; return; }
  local d=$ROOT/private-owner-wm
  on_log_line "$d/session.log" 'running test command' 1 wm_restart_x 1 >"$ROOT/private-owner-wm.killer" 2>&1 & local k=$!
  p_session private-owner-wm --cmd 'sleep 10'; expect_rc private-owner-wm $? 0
  wait $k
  grep -q "the owner's desktop display :$XNUM changed during the session (wm " "$d/session.log" && [ -s "$d/owner-display.txt" ] &&
    ok "private-owner-wm: the owner's desktop change logged (owner-display.txt)" || bad "private-owner-wm: no owner desktop change logged"
  jq -e '.verdict == "PASS" and .displayLost == 0 and .attempts == 1 and .display.ownerDesktopChanges >= 1 and .display.ownerDisplay == ":'"$XNUM"'"' "$d/summary.json" >/dev/null &&
    grep -q 'owner-desktop-changed=' "$d/session.log" && ok "private-owner-wm: PASS, no lost display, ownerDesktopChanges counted" || bad "private-owner-wm: summary $(jq -c '{verdict, displayLost, attempts, display}' "$d/summary.json")"
  DISPLAY=:$XNUM XAUTHORITY=$XAUTH xprop -root -remove _NET_SUPPORTING_WM_CHECK
  private_common private-owner-wm; x_kill
}
scenario_private_owner_crash() {
  note "private-owner-crash: the owner's X server dies during --cmd and comes back; the session still passes (Xvfb: unaffected; Xephyr: its private display goes with it and is retried)"
  need_xserver private-owner-crash || return; x_start || { bad "private-owner-crash: throw-away X server didn't start"; return; }
  local d=$ROOT/private-owner-crash b
  on_log_line "$d/session.log" 'running test command' 1 crash_x_restart 1 >"$ROOT/private-owner-crash.killer" 2>&1 & local k=$!
  p_session private-owner-crash --cmd 'sleep 12'; expect_rc private-owner-crash $? 0
  wait $k
  b=$(jq -r .display.backend "$d/summary.json")
  grep -q "the owner's desktop display :$XNUM changed during the session (sock " "$d/session.log" &&
    ok "private-owner-crash: the owner's X server going away was logged ($b)" || bad "private-owner-crash: owner change not logged"
  if [ "$b" = xvfb ]; then
    jq -e '.verdict == "PASS" and .displayLost == 0 and .attempts == 1' "$d/summary.json" >/dev/null &&
      ok "private-owner-crash: Xvfb unaffected, PASS in one attempt" || bad "private-owner-crash: summary $(jq -c '{verdict, displayLost, attempts}' "$d/summary.json")"
  else
    jq -e '.verdict == "PASS" and .display.ownerDesktopChanges >= 1' "$d/summary.json" >/dev/null &&
      ok "private-owner-crash: PASS ($b; attempts $(jq .attempts "$d/summary.json"), displayLost $(jq .displayLost "$d/summary.json"))" || bad "private-owner-crash: summary $(jq -c '{verdict, displayLost, attempts, display}' "$d/summary.json")"
  fi
  private_common private-owner-crash; x_kill
}

# private-group-kill: SIGKILL of the session's whole process group (timeout -s KILL, a tool killing the job). The
# watchdog has its own session, survives and stops the private server. Then the same with the watchdog SIGKILLed too:
# the next session reaps the leftover server and keeper from the record (pid, start time, command line).
private_pid_list() { session_private "$1" | cut -d' ' -f1 | tr '\n' ' '; }
scenario_private_group_kill() {
  note "private-group-kill: a process-group SIGKILL of the session: the watchdog stops the private server; with the watchdog killed too, the next session reaps it"
  local a=$ROOT/private-group-kill-a b=$ROOT/private-group-kill-b c=$ROOT/private-group-kill-c p pids w left
  setsid "$S" "${PROBE[@]}" --checks hang --restore never --out "$a" >"$a.out" 2>&1 & p=$!
  if wait_for "$a/session.log" 'TAKX ready' 180; then
    kill -KILL -- "-$p"; wait $p 2>/dev/null
    pids=$(private_pid_list private-group-kill-a)
    w=$(grep -o 'watchdog pid [0-9]*' "$a/session.log" | grep -o '[0-9]*$')
    sleep 8; left=""; for x in $pids; do kill -0 "$x" 2>/dev/null && left="$left $x"; done
    [ -n "$pids" ] && [ -z "$left" ] && ! kill -0 "$w" 2>/dev/null &&
      ok "private-group-kill: the watchdog (pid $w) survived the group kill and stopped the private server ($pids)" || bad "private-group-kill: still running:$left (watchdog $w)"
    local an; an=$(jq -rn --arg l "$(grep -o 'private display :[0-9]*' "$a/session.log" | head -n1)" '$l | ltrimstr("private display :")')
    [ -n "$an" ] && [ ! -e "/tmp/.X11-unix/X$an" ] && [ ! -e "/tmp/.X$an-lock" ] &&
      ok "private-group-kill: :$an's socket and lock file are gone" || bad "private-group-kill: :$an's socket or lock file left behind"
  else bad "private-group-kill: first session never got ready"; kill -KILL -- "-$p" 2>/dev/null; fi
  setsid "$S" "${PROBE[@]}" --checks hang --restore never --out "$b" >"$b.out" 2>&1 & p=$!
  if wait_for "$b/session.log" 'TAKX ready' 180; then
    w=$(grep -o 'watchdog pid [0-9]*' "$b/session.log" | grep -o '[0-9]*$')
    kill -KILL "$w"; kill -KILL -- "-$p"; wait $p 2>/dev/null
    pids=$(private_pid_list private-group-kill-b)
    sleep 3; left=""; for x in $pids; do kill -0 "$x" 2>/dev/null && left="$left $x"; done
    [ -n "$left" ] && ok "private-group-kill: with the watchdog killed too, the private server is left over ($left)" || bad "private-group-kill: nothing left over (scenario didn't set up)"
    $S "${PROBE[@]}" --lock-wait 30 --out "$c"; expect_rc private-group-kill-next $? 0
    left=""; for x in $pids; do kill -0 "$x" 2>/dev/null && left="$left $x"; done
    [ -z "$left" ] && [ "$(grep -c 'stopping a leftover private display process of an earlier session' "$c/session.log")" = "$(wc -w <<<"$pids")" ] &&
      ok "private-group-kill: the next session reaped the leftover server and keeper ($pids)" || bad "private-group-kill: still running:$left"
    private_common private-group-kill-next private-group-kill-c
  else bad "private-group-kill: second session never got ready"; kill -KILL -- "-$p" 2>/dev/null; fi
  plugins_ok private-group-kill; ensure_owner_takx
}

# private-leftover-mismatch: a leftover record whose pids are now other processes (pid reuse) is never acted on, and a
# display number with a lock file (or socket) is skipped; private displays never use the desktop's numbers.
scenario_private_leftover_mismatch() {
  note "private-leftover-mismatch: a leftover record naming reused pids (other start time / command line) signals nothing; a display number with a lock file is skipped"
  local d=$ROOT/private-leftover-mismatch st=${TAKX_STATE_DIR:-/tmp/takx-reactive.state} n fake_lock
  # Stand-ins whose comm is python3, like the host-window keeper's: a check by process name alone would signal them
  # (review round 2 on PR #130: with sleep, this check passed on the pre-fix script).
  python3 -c 'import time; time.sleep(600)' & local s1=$!; python3 -c 'import time; time.sleep(601)' & local s2=$!
  sleep 0.5
  local st1 cmd2; st1=$(sed 's/^.*) //' /proc/$s1/stat | cut -d' ' -f20); cmd2=$(tr '\0' ' ' </proc/$s2/cmdline | sed 's/ $//')
  n=100; while [ -e "/tmp/.X$n-lock" ] || [ -e "/tmp/.X11-unix/X$n" ]; do n=$((n + 1)); done
  fake_lock=/tmp/.X$n-lock
  # Written under the lock, so no session reads it half-written.
  flock "$LOCK" bash -c "printf '%s %s 150 Xvfb :150 -displayfd 3 -auth /nowhere\n%s %s 150 %s\n' $s1 $st1 $s2 999 '$cmd2' >'$st/private-display'; echo 99999 >'$fake_lock'"
  $S "${PROBE[@]}" --out "$d"; expect_rc private-leftover-mismatch $? 0
  kill -0 $s1 && kill -0 $s2 && ok "private-leftover-mismatch: neither reused pid was signalled" || bad "private-leftover-mismatch: a reused pid was killed"
  [ "$(grep -c 'from the leftover private display record is now another process' "$d/session.log")" = 2 ] &&
    ok "private-leftover-mismatch: both logged as another process, left alone" || bad "private-leftover-mismatch: not logged"
  [ ! -e "$st/private-display" ] || grep -q "^[0-9]* [0-9]* [0-9]* " "$st/private-display" && ok "private-leftover-mismatch: stale record dropped" || bad "private-leftover-mismatch: stale record kept"
  jq -e --arg n ":$n" '.display.sessionDisplays | index($n) | not' "$d/summary.json" >/dev/null &&
    ok "private-leftover-mismatch: :$n (lock file) skipped, used $(jq -c .display.sessionDisplays "$d/summary.json")" || bad "private-leftover-mismatch: used :$n despite its lock file"
  rm -f "$fake_lock"; kill $s1 $s2
  private_common private-leftover-mismatch; plugins_ok private-leftover-mismatch
}

# private-startup-kill: a SIGKILL while the private display is starting: its server (and Xephyr's host-window keeper)
# is forked, the session hasn't logged the display yet (review round 2 on PR #130). The watchdog, started before the
# first fork, stops them; with the watchdog killed too, the next session reaps them from the record each child wrote
# before it exec'd.
startup_children() { # startup_children PID: the script's children that are its private X server or host-window keeper
  local c; for c in $(pgrep -P "$1"); do case $(cat "/proc/$c/comm" 2>/dev/null) in Xvfb|Xephyr|python3) echo "$c" ;; esac; done
}
in_startup() { # in_startup PID LOG: wait (up to 600 s, the lock may be busy) until the private X server is forked, then
  # SIGSTOP the script, so it can't get further; succeeds if the display wasn't logged yet (the caller SIGKILLs it).
  local t=0 c
  while [ $t -lt 30000 ]; do
    for c in $(startup_children "$1"); do
      case $(cat "/proc/$c/comm" 2>/dev/null) in
        Xvfb|Xephyr) sig_same STOP "$(ident "$1")"; ! grep -q 'display backend:' "$2" 2>/dev/null && return 0
          sig_same CONT "$(ident "$1")"; return 1 ;;
      esac
    done
    grep -q 'display backend:' "$2" 2>/dev/null && return 1
    kill -0 "$1" 2>/dev/null || return 1
    sleep 0.02; t=$((t + 1))
  done
  return 1
}
# ident PID: "PID START CMDLINE" now; sig_same SIG|-SIG IDENT: signal the pid (or, with -SIG, its process group) only if
# its start time and command line still match IDENT, checked immediately before.
ident() { echo "$1 $(sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f20) $(tr '\0' ' ' <"/proc/$1/cmdline" 2>/dev/null)"; }
sig_same() { local sig=$1 pid=${2%% *}; [ "$(ident "$pid")" = "$2" ] || return 1; case $sig in -*) kill "$sig" -- "-$pid" ;; *) kill "-$sig" "$pid" ;; esac; }
startup_left() { local x left=""; for x in $1; do [ -n "$(tr -d '\0' <"/proc/$x/cmdline" 2>/dev/null)" ] && left="$left $x"; done; echo "$left"; }
scenario_private_startup_kill() {
  note "private-startup-kill: a SIGKILL while the private display starts: the watchdog stops the server and keeper; with the watchdog killed too, the next session reaps them"
  local a=$ROOT/private-startup-kill-a b=$ROOT/private-startup-kill-b c=$ROOT/private-startup-kill-c p kids w n left
  setsid "$S" "${PROBE[@]}" --restore never --out "$a" >"$a.out" 2>&1 & p=$!
  if in_startup "$p" "$a/session.log"; then
    kids=$(startup_children "$p" | tr '\n' ' ')
    sleep 1; kids=$(startup_children "$p" | tr '\n' ' ') # the keeper (Xephyr) and server, both exec'd by now
    sig_same KILL "$(ident "$p")"; wait $p 2>/dev/null
    ! grep -q 'display backend:' "$a/session.log" && ok "private-startup-kill: SIGKILLed during startup, server forked ($kids), display not logged yet" ||
      bad "private-startup-kill: the display was already logged (scenario didn't set up)"
    sleep 12; left=$(startup_left "$kids")
    [ -z "$left" ] && ok "private-startup-kill: the watchdog stopped the server and keeper ($kids)" || bad "private-startup-kill: still running:$left"
    n=$(awk '$3 ~ /^[0-9]+$/ {n = $3} END {print n}' "$a"/private-display/processes.* 2>/dev/null)
    [ -n "$n" ] && [ ! -e "/tmp/.X11-unix/X$n" ] && [ ! -e "/tmp/.X$n-lock" ] &&
      ok "private-startup-kill: :$n's socket and lock file are gone" || bad "private-startup-kill: no record, or :$n's socket or lock file left behind"
  else bad "private-startup-kill: first session never reached the private display's startup"; sig_same -KILL "$(ident "$p")"; fi
  setsid "$S" "${PROBE[@]}" --restore never --out "$b" >"$b.out" 2>&1 & p=$!
  if in_startup "$p" "$b/session.log"; then
    sleep 1; kids=$(startup_children "$p" | tr '\n' ' ')
    w=$(pgrep -P "$p" -f takx-session-watchdog)
    [ -n "$w" ] && sig_same KILL "$(ident "$w")"; sig_same -KILL "$(ident "$p")"; wait $p 2>/dev/null
    sleep 3; left=$(startup_left "$kids")
    [ -n "$w" ] && [ -n "$left" ] && ok "private-startup-kill: watchdog ($w) and group SIGKILLed during startup, left over:$left" ||
      bad "private-startup-kill: watchdog '$w', left over '$left' (scenario didn't set up, or no watchdog during startup)"
    $S "${PROBE[@]}" --lock-wait 60 --out "$c"; expect_rc private-startup-kill-next $? 0
    left=$(startup_left "$kids")
    [ -n "$kids" ] && [ -z "$left" ] && [ "$(grep -c 'stopping a leftover private display process of an earlier session' "$c/session.log")" = "$(wc -w <<<"$kids")" ] &&
      ok "private-startup-kill: the next session reaped the leftover server and keeper ($kids)" || bad "private-startup-kill: still running:$left; $(grep -c 'stopping a leftover' "$c/session.log") reaped"
    private_common private-startup-kill-next private-startup-kill-c
  else bad "private-startup-kill: second session never reached the private display's startup"; sig_same -KILL "$(ident "$p")"; fi
  plugins_ok private-startup-kill; ensure_owner_takx
}

scenario_private_real() {
  note "private-real: TAKX_SESSION_DISPLAY=real runs the session on the desktop as before (debugging opt-out); no private server; and a backend that isn't installed falls back to the desktop with a loud warning"
  local d=$ROOT/private-real
  TAKX_SESSION_DISPLAY=real $S "${PROBE[@]}" --cmd 'echo "cmd DISPLAY=$DISPLAY"' --out "$d"; expect_rc private-real $? 0
  grep -qx "cmd DISPLAY=$DISPLAY" "$d/cmd.out" && grep -q 'display backend: real (TAKX_SESSION_DISPLAY=real)' "$d/session.log" && ! grep -q 'private display :' "$d/session.log" &&
    jq -e '.display.backend == "real" and .display.sessionDisplays == ["'"$DISPLAY"'"]' "$d/summary.json" >/dev/null &&
    ok "private-real: on the desktop $DISPLAY, backend real" || bad "private-real: $(jq -c .display "$d/summary.json")"
  ! grep -q 'NO PRIVATE DISPLAY' "$d/session.log" && ok "private-real: no warning for the opt-out" || bad "private-real: warned"
  local missing=""
  command -v Xvfb >/dev/null || missing=xvfb
  [ -z "$missing" ] && ! command -v Xephyr >/dev/null && missing=xephyr
  if [ -n "$missing" ]; then
    d=$ROOT/private-fallback
    TAKX_SESSION_DISPLAY=$missing $S "${PROBE[@]}" --out "$d"; expect_rc private-fallback $? 0
    grep -q "WARNING: NO PRIVATE DISPLAY" "$d/session.log" && grep -q 'sudo apt install xvfb' "$d/session.log" &&
      grep -q 'backend=real(NO-PRIVATE-DISPLAY)' "$d/session.log" && ok "private-fallback: $missing not installed: loud warning, real display" || bad "private-fallback: no warning"
  else ok "private-fallback: Xvfb and Xephyr both installed; fallback not exercised"; fi
  plugins_ok private-real
}

scenario_private_usage() {
  note "private-usage: TAKX_SESSION_DISPLAY must be auto, xvfb, xephyr or real"
  TAKX_SESSION_DISPLAY=bogus $S "${PROBE[@]}" --out "$ROOT/private-usage"; expect_rc private-usage $? 64
}

# Hand-over (#78): a stand-in for the CLI's `build --install`/`dev`, following the contract in scripts/README.md
# ("Handing TAKX to a command"): it installs the probe jar into $TAKX_HOME/plugins (backing up into
# $XDG_STATE_HOME, and, as a careless CLI might, into backup folders inside the install), writes the probe's
# auto-start entry into the throw-away ProjectData, and starts and stops TAKX on $TAKX_PROJECTDATA_DIR.
# Modes: marked (leave-running, with the CLI test kit's fake marker on the real TAKX), ok (waits for the probe's results, stops TAKX), crash (SIGKILLs itself halfway through copying the jar),
# leave-running (exits once TAKX is up, like `dev`), owner-data (writes a file into the owner's ProjectData and
# starts TAKX without the -J override, i.e. on the owner's ProjectData), hang (like leave-running, plus a file in the
# owner's ProjectData, then sleeps: the selftest SIGKILLs the session), group (like leave-running, but TAKX stays in the
# command's process group, and a background sleep is left there too, #121).
HANDOVER_MARK=takx-reactive-handover-selftest
fake_cli() {
  local f=$ROOT/fake-cli.sh
  cat >"$f" <<EOF
#!/usr/bin/env bash
set -u
mode=\$1 jar=\$2 owner_pd=\$3
: "\${TAKX_HOME:?}" "\${TAKX_PROJECTDATA_DIR:?}" "\${XDG_STATE_HOME:?}"
echo "fake-cli \$mode: TAKX_HOME=\$TAKX_HOME TAKX_PROJECTDATA_DIR=\$TAKX_PROJECTDATA_DIR XDG_STATE_HOME=\$XDG_STATE_HOME DISPLAY=\${DISPLAY:-}"
plugins=\$TAKX_HOME/plugins name=\$(basename "\$jar")
mkdir -p "\$XDG_STATE_HOME/takx-reactive/replaced/selftest" && echo "replaced jars go here" >"\$XDG_STATE_HOME/takx-reactive/replaced/selftest/README"
mkdir -p "\$TAKX_HOME/$HANDOVER_MARK-backup" && echo backup >"\$TAKX_HOME/$HANDOVER_MARK-backup/README"
mkdir -p "\$plugins/.$HANDOVER_MARK-replaced" && cp "\$jar" "\$plugins/.$HANDOVER_MARK-replaced/"
if [ "\$mode" = crash ]; then head -c 4096 "\$jar" >"\$plugins/\$name"; echo "crashing mid-install"; kill -KILL \$\$; fi
cp "\$jar" "\$plugins/\$name.part" && mv "\$plugins/\$name.part" "\$plugins/\$name"
pd=\$TAKX_PROJECTDATA_DIR/ProjectData
cat >"\$pd/ProgramProperties.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<!DOCTYPE preferences SYSTEM "http://java.sun.com/dtd/preferences.dtd">
<preferences EXTERNAL_XML_VERSION="1.0"><root type="user"><map/><node name="rx"><map/><node name="program_user_changes"><map/>
<node name="apps"><map/><node name="configuration"><map><entry key="$APP" value="start"/></map></node></node></node></node></root></preferences>
XML
pdarg="-J-Dprojectdata.dir=\$TAKX_PROJECTDATA_DIR"
if [ "\$mode" = foreign ]; then
  # A stand-in for a TAKX started from outside the isolated copy (a CLI ignoring TAKX_HOME): a process named java whose
  # command line has TAKX's main class, waiting on a fifo. Never a real TAKX: one from the real install would rewrite
  # /tmp/jcommoncommo under the owner's TAKX.
  mkfifo "\$XDG_STATE_HOME/fifo"; ln -s /bin/bash "\$XDG_STATE_HOME/java"
  "\$XDG_STATE_HOME/java" -c 'read -r -t 120 _ <>"\$0"' "\$XDG_STATE_HOME/fifo" "-Dprojectdata.dir=\$TAKX_PROJECTDATA_DIR" install4j.org.jboss.modules.Main_TAKX &
  echo "started a foreign TAKX \$!"; sleep 3; kill -0 \$! 2>/dev/null && echo "foreign TAKX \$! still running" || echo "foreign TAKX \$! is gone"; exit 0
fi
case \$mode in owner-data|hang) echo touched >"\$owner_pd/$HANDOVER_MARK.txt" ;; esac
[ "\$mode" = owner-data ] && pdarg="-J-Dtakx.reactive.selftest=no-projectdata-override"
extra=""; [ "\$mode" = marked ] && extra=-J-Dtakx.reactive.fake=1
launch=setsid; [ "\$mode" = group ] && launch=""
(cd "\$TAKX_HOME" && \$launch ./TAKX \$extra "\$pdarg" </dev/null >"\$XDG_STATE_HOME/takx.out" 2>&1 &)
# Its own TAKX only: the one on \$TAKX_PROJECTDATA_DIR (a CLI test's fake TAKX may be running too, scenario fake-takx).
own_takx() { local p; for p in \$(pgrep -u "\$(id -u)" -f -- 'install4j\.org\.jboss\.modules\.Main_TAKX'); do [ "\$(cat /proc/\$p/comm)" = java ] || continue; tr '\\0' '\\n' </proc/\$p/cmdline | grep -qx -- "-Dprojectdata.dir=\$1" && echo \$p; done; }
want_pd=\$TAKX_PROJECTDATA_DIR; [ "\$mode" = owner-data ] && want_pd=\$(dirname "\$owner_pd")
t=0; until pid=\$(own_takx "\$want_pd"); [ -n "\$pid" ]; do sleep 0.2; t=\$((t + 1)); [ \$t -ge 150 ] && { echo "no TAKX"; exit 3; }; done
echo "started TAKX \$pid"
case \$mode in
  leave-running|marked) echo "leaving TAKX running"; exit 0 ;;
  group) sleep 902 & echo "takx \$pid leftover \$! pgids \$(ps -o pgid= -p \$pid) \$(ps -o pgid= -p \$\$)"; echo "leaving TAKX and a sleep running in the command's process group"; exit 0 ;;
  owner-data|hang) exec sleep 300 ;;
esac
t=0; until [ -f "\$TAKX_REACTIVE_RESULTS_DIR/takx-probe.json" ]; do sleep 0.5; t=\$((t + 1)); [ \$t -ge 480 ] && { echo "no results"; exit 4; }; done
kill -TERM \$pid; t=0; while kill -0 \$pid 2>/dev/null; do sleep 0.2; t=\$((t + 1)); [ \$t -ge 150 ] && { echo "TAKX did not stop"; exit 5; }; done
echo "stopped TAKX \$pid; done"
EOF
  chmod +x "$f"; echo "$f"
}
handover_common() { # handover_common NAME: what must hold after every hand-over session
  local d=$ROOT/$1
  plugins_ok "$1"; no_session_takx "$1"
  [ ! -e "/opt/TAKX/$HANDOVER_MARK-backup" ] && [ ! -e "/opt/TAKX/plugins/.$HANDOVER_MARK-replaced" ] &&
    ok "$1: the backup folders the command made inside the install are gone" || bad "$1: a backup folder is left in /opt/TAKX"
  [ ! -e "$OWNER_PD/$HANDOVER_MARK.txt" ] && ok "$1: nothing the command wrote is left in the owner's ProjectData" || bad "$1: $OWNER_PD/$HANDOVER_MARK.txt left behind"
  [ ! -e "${TAKX_STATE_DIR:-/tmp/takx-reactive.state}/handover" ] && [ ! -e "${TAKX_HANDOVER_DIR:-$HOME/.local/state/takx-reactive/handover}" ] &&
    ok "$1: hand-over marker and snapshot removed" || bad "$1: hand-over marker or snapshot left behind"
  if grep -q "out=$d\$" "${TAKX_STATE_DIR:-/tmp/takx-reactive.state}/holder" 2>/dev/null; then bad "$1: still the lock holder"; else ok "$1: lock released"; fi
  local pid taken=""
  for pid in $(grep -o 'the hand-over command started TAKX (pid [0-9]*)' "$d/session.log" | grep -o '[0-9]*'); do
    grep -q "stopping a TAKX this session did not start (pid $pid," "$d/session.log" && taken="$taken $pid"
  done
  [ -z "$taken" ] && ok "$1: no TAKX the command started was taken for the owner's" || bad "$1: TAKX$taken taken for the owner's"
}
owner_back() { # the owner's TAKX was running before; the session restarted it through launch_takx owner
  sleep 2
  grep -q "TAKX started (pid [0-9]*, owner)" "$ROOT/$1/session.log" && owner_takx_running &&
    ok "$1: owner's TAKX restarted on the baseline after the hand-over" || bad "$1: owner's TAKX not restarted ($(jq -r .ownerRestart "$ROOT/$1/summary.json"))"
}

scenario_handover() {
  note "handover: the command installs the probe, writes its auto-start entry into the throw-away ProjectData, starts and stops TAKX; the session passes and puts everything back"
  ensure_owner_takx
  local cli d=$ROOT/handover; cli=$(fake_cli)
  $S --hand-over "$cli ok '$JAR' '$OWNER_PD'" --expect takx-probe --out "$d"
  expect_rc handover $? 0
  grep -q 'the hand-over command started TAKX (pid [0-9]*) on the throw-away ProjectData' "$d/session.log" &&
    jq -e '.handover.takxStarts == 1 and .handover.takxLeftRunning == false and .handover.commandExit == 0 and .handover.ownerProjectData == "identical" and .handover.violations == []' "$d/summary.json" >/dev/null &&
    ok "handover: one TAKX on the throw-away ProjectData, owner's ProjectData identical, no violations" || bad "handover: summary $(jq -c .handover "$d/summary.json")"
  grep -q "TAKX_PROJECTDATA_DIR=$d/takx-data " "$d/handover.out" && ok "handover: the command got TAKX_PROJECTDATA_DIR" || bad "handover: TAKX_PROJECTDATA_DIR not passed"
  local hd; hd=$(jq -r '.display.sessionDisplays[0]' "$d/summary.json")
  [ "$(jq -r .display.backend "$d/summary.json")" != real ] && grep -q "DISPLAY=$hd\$" "$d/handover.out" && [ "$hd" != "$DISPLAY" ] &&
    ok "handover: the command got the private DISPLAY $hd" || bad "handover: the command's DISPLAY: $(grep -o 'DISPLAY=.*' "$d/handover.out" | head -n1), session display $hd"
  private_common handover
  jq -e '.checks[] | select(.id == "map-starts-clean" and .status == "pass")' "$d/results/takx-probe.json" >/dev/null &&
    ok "handover: the probe auto-started from the command's entry and passed on a clean map" || bad "handover: no passing probe results"
  [ -s "$d/handover/state/takx-reactive/replaced/selftest/README" ] && ok "handover: the command's own backups went to XDG_STATE_HOME in the session dir" || bad "handover: XDG_STATE_HOME not used"
  jq -e '[.handover.removed[] | select(test("'"$HANDOVER_MARK"'-backup$|\\.'"$HANDOVER_MARK"'-replaced$|plugin\\.takxprobe"))] | length == 3' "$d/summary.json" >/dev/null &&
    [ -d "$d/handover/install-added/$HANDOVER_MARK-backup" ] && ok "handover: jar and backup folders the command added were moved out (kept as evidence)" ||
    bad "handover: removed $(jq -c .handover.removed "$d/summary.json")"
  grep -q 'owner.s ProjectData .* is byte-identical to before' "$d/session.log" && ok "handover: owner's ProjectData checked byte-identical" || bad "handover: no owner ProjectData check"
  handover_common handover; owner_back handover
  owner_on_real_display && ok "handover: owner's TAKX on the real display $DISPLAY" || bad "handover: owner's TAKX not on $DISPLAY ($(jq -r .ownerRestart "$d/summary.json"))"
}

scenario_handover_crash() {
  note "handover-crash: the command SIGKILLs itself halfway through copying the jar; FAIL, and plugins/, the install and the owner's TAKX are put back"
  ensure_owner_takx
  local cli d=$ROOT/handover-crash; cli=$(fake_cli)
  $S --hand-over "$cli crash '$JAR' '$OWNER_PD'" --out "$d"
  expect_rc handover-crash $? 1
  jq -e '.verdict == "FAIL" and .handover.commandExit == 137 and .handover.takxStarts == 0 and .handover.ownerProjectData == "identical"' "$d/summary.json" >/dev/null &&
    ok "handover-crash: FAIL with the command's exit 137, no TAKX started" || bad "handover-crash: summary $(jq -c '{verdict, handover}' "$d/summary.json")"
  [ -s "$d/handover/plugins-added/plugin.takxprobe-0.1.0.jar" ] && [ "$(stat -c %s "$d/handover/plugins-added/plugin.takxprobe-0.1.0.jar")" = 4096 ] &&
    ok "handover-crash: the half-copied jar was moved out of plugins/" || bad "handover-crash: half-copied jar not found in the evidence"
  handover_common handover-crash; owner_back handover-crash
}

scenario_handover_left_running() {
  note "handover-left-running: the command exits with TAKX still up (like dev); the session waits for the results, then stops that TAKX itself"
  ensure_owner_takx
  local cli d=$ROOT/handover-left-running; cli=$(fake_cli)
  $S --hand-over "$cli leave-running '$JAR' '$OWNER_PD'" --expect takx-probe --out "$d"
  expect_rc handover-left-running $? 0
  grep -q 'left TAKX running' "$d/session.log" && grep -q 'stopping the TAKX the hand-over command left running' "$d/session.log" &&
    ok "handover-left-running: the session stopped the TAKX the command left running" || bad "handover-left-running: no stop of the left-running TAKX"
  ! grep -q 'sending SIGKILL' "$d/session.log" && ok "handover-left-running: stopped with SIGTERM" || bad "handover-left-running: needed SIGKILL"
  jq -e '.verdict == "PASS" and .handover.takxLeftRunning and .handover.ownerProjectData == "identical" and .checks.pass > 0' "$d/summary.json" >/dev/null &&
    ok "handover-left-running: PASS with the probe's results" || bad "handover-left-running: summary $(jq -c '{verdict, checks, handover}' "$d/summary.json")"
  handover_common handover-left-running; owner_back handover-left-running
}

scenario_handover_owner_data() {
  note "handover-owner-data: the command writes into the owner's ProjectData and starts TAKX on it; the session SIGKILLs that TAKX, fails, and puts the owner's ProjectData back"
  ensure_owner_takx
  local cli d=$ROOT/handover-owner-data; cli=$(fake_cli)
  $S --hand-over "$cli owner-data '$JAR' '$OWNER_PD'" --out "$d"
  expect_rc handover-owner-data $? 1
  grep -q "HAND-OVER VIOLATION: a TAKX (pid [0-9]*) ran on ProjectData '/usr/local/TAKX', not the throw-away .*SIGKILLed at once" "$d/session.log" &&
    grep -q 'killing the hand-over command: it ran TAKX on another ProjectData' "$d/session.log" &&
    ok "handover-owner-data: the TAKX on the owner's ProjectData was SIGKILLed and the command killed" || bad "handover-owner-data: TAKX on the owner's ProjectData not caught"
  grep -q "HAND-OVER VIOLATION: the owner's ProjectData .* changed during the hand-over" "$d/session.log" &&
    grep -q "$HANDOVER_MARK.txt" "$d/handover/owner-projectdata-diff.txt" && ok "handover-owner-data: the change to the owner's ProjectData was found by its hash" ||
    bad "handover-owner-data: change to the owner's ProjectData not reported"
  jq -e '.verdict == "FAIL" and .handover.ownerProjectData == "restored" and (.handover.violations | length) >= 2' "$d/summary.json" >/dev/null &&
    grep -q 'put back from the snapshot and is byte-identical to before again' "$d/session.log" &&
    ok "handover-owner-data: FAIL, owner's ProjectData put back byte-identical" || bad "handover-owner-data: summary $(jq -c '{verdict, handover}' "$d/summary.json")"
  handover_common handover-owner-data; owner_back handover-owner-data
}

scenario_handover_session_killed() {
  note "handover-session-killed: the session is SIGKILLed mid-hand-over; the next session undoes the hand-over from its snapshot before anything else"
  ensure_owner_takx
  local cli a=$ROOT/handover-session-killed-a b=$ROOT/handover-session-killed-b; cli=$(fake_cli)
  $S --hand-over "$cli hang '$JAR' '$OWNER_PD'" --out "$a" >"$a.out" 2>&1 & local p=$!
  wait_for "$a/session.log" 'the hand-over command started TAKX' 120 || bad "handover-session-killed: the command never started TAKX"
  kill -KILL $p; wait $p 2>/dev/null
  pkill -f "$cli hang" ; pkill -f 'sleep 300'
  [ -e "${TAKX_STATE_DIR:-/tmp/takx-reactive.state}/handover" ] && ok "handover-session-killed: marker left by the killed session" || bad "handover-session-killed: no marker after SIGKILL"
  $S "${PROBE[@]}" --lock-wait 10 --out "$b"
  expect_rc handover-session-killed-next $? 0
  grep -q 'an earlier hand-over did not finish' "$b/session.log" && ok "handover-session-killed: next session undid the hand-over" || bad "handover-session-killed: no recovery in the next session"
  leftover_handled handover-session-killed handover-session-killed-a handover-session-killed-b
  grep -q "the owner's ProjectData was put back from the snapshot" "$b/session.log" && ok "handover-session-killed: the owner's ProjectData was put back" || bad "handover-session-killed: owner's ProjectData not put back"
  handover_common handover-session-killed-b; owner_back handover-session-killed-b
}

scenario_handover_marked() {
  note "handover-marked: the command starts the real TAKX with the fake marker (-Dtakx.reactive.fake=1) and leaves it running; it still counts as TAKX: watched, stopped, results awaited"
  ensure_owner_takx
  local cli d=$ROOT/handover-marked; cli=$(fake_cli)
  $S --hand-over "$cli marked '$JAR' '$OWNER_PD'" --expect takx-probe --out "$d"
  expect_rc handover-marked $? 0
  jq -e '.verdict == "PASS" and .handover.takxStarts == 1 and .handover.takxLeftRunning and .handover.violations == []' "$d/summary.json" >/dev/null &&
    grep -q 'stopping the TAKX the hand-over command left running' "$d/session.log" &&
    ok "handover-marked: the marked real TAKX was seen, waited for and stopped" || bad "handover-marked: summary $(jq -c '{verdict, handover}' "$d/summary.json")"
  handover_common handover-marked; owner_back handover-marked
}

# install-edit / install-stuck: the command changes files of the install outside plugins/. The selftest keeps its own
# copies and puts them back if the session didn't, so a failing run can't leave the install changed.
INSTALL_FILES=(TAKX.vmoptions common.vmoptions "Where is my ProjectData dir.txt" vc_redist-1.0.0.exe)
install_backup() { local f; mkdir -p "$ROOT/install-backup"; for f in "${INSTALL_FILES[@]}"; do cp -p "/opt/TAKX/$f" "$ROOT/install-backup/"; done; }
install_check() { # install_check NAME: every file byte-identical to the selftest's copy (put back by hand, and failed, if not)
  local f bad_files=""
  for f in "${INSTALL_FILES[@]}"; do
    cmp -s "/opt/TAKX/$f" "$ROOT/install-backup/$f" || { bad_files="$bad_files '$f'"; cp -p "$ROOT/install-backup/$f" "/opt/TAKX/$f"; }
  done
  [ -z "$bad_files" ] && ok "$1: install files byte-identical to before" || bad "$1: install files differed (put back by the selftest):$bad_files"
}
scenario_handover_install_edit() {
  note "handover-install-edit: the command edits TAKX.vmoptions, moves -Dprojectdata.dir in common.vmoptions and deletes a file; FAIL, every file put back, the owner's TAKX restarted on its own ProjectData without the edits"
  ensure_owner_takx; install_backup
  local d=$ROOT/handover-install-edit
  $S --hand-over 'echo "-Dtakx.reactive.selftest85=1" >>"$TAKX_HOME/TAKX.vmoptions"; echo "-Dprojectdata.dir=/tmp/takx-reactive-selftest-elsewhere" >>"$TAKX_HOME/common.vmoptions"; rm "$TAKX_HOME/Where is my ProjectData dir.txt"' --out "$d"
  expect_rc handover-install-edit $? 1
  jq -e '.verdict == "FAIL" and (.handover.violations | map(select(test("changed or removed files of the install"))) | length) == 1 and (.handover.putBack | length) == 3' "$d/summary.json" >/dev/null &&
    grep -q 'the install outside plugins/ is identical to before again' "$d/session.log" && ok "handover-install-edit: violation reported, the three files put back" ||
    bad "handover-install-edit: summary $(jq -c '{verdict, handover}' "$d/summary.json")"
  install_check handover-install-edit
  owner_back handover-install-edit
  if pgrep -f -- "$PATTERN" | xargs -r -I{} cat /proc/{}/cmdline | tr '\0' ' ' | grep -q 'selftest85\|takx-reactive-selftest-elsewhere'; then bad "handover-install-edit: a TAKX runs with the edited options"
  else ok "handover-install-edit: no TAKX runs with the edited options"; fi
  handover_common handover-install-edit
}
scenario_handover_install_stuck() {
  note "handover-install-stuck: the command changes a large install file (no copy kept); FAIL, the owner's TAKX is not started and the hand-over stays pending until the install is fixed"
  ensure_owner_takx; install_backup
  local d=$ROOT/handover-install-stuck sd=${TAKX_STATE_DIR:-/tmp/takx-reactive.state}
  $S --hand-over 'printf x >>"$TAKX_HOME/vc_redist-1.0.0.exe"' --out "$d"
  expect_rc handover-install-stuck $? 1
  jq -e '.verdict == "FAIL" and .ownerRestart == "pending" and .handover.installRestored == false and .handover.installDiffers == ["/opt/TAKX/vc_redist-1.0.0.exe"]' "$d/summary.json" >/dev/null &&
    grep -q 'could NOT be put back: vc_redist-1.0.0.exe (no copy: over 1 MiB)' "$d/session.log" && grep -q 'install=NOT-RESTORED' "$d/session.log" &&
    grep -q "refusing to start the owner's TAKX: an unfinished hand-over could not be undone" "$d/session.log" && ! owner_takx_running &&
    [ -e "$sd/handover" ] && ok "handover-install-stuck: owner's TAKX not started on the changed install; hand-over kept pending" ||
    bad "handover-install-stuck: summary $(jq -c '{verdict, ownerRestart, handover}' "$d/summary.json"), marker $([ -e "$sd/handover" ] && echo kept || echo gone)"
  ! grep -q 'an earlier hand-over did not finish' "$d/session.log" && grep -q "this session's hand-over could not be undone" "$d/session.log" &&
    [ "$(grep -c 'HAND-OVER VIOLATION' "$d/session.log")" = 1 ] && ok "handover-install-stuck: reported once, as this session's own hand-over" ||
    bad "handover-install-stuck: the session reported its own hand-over as an earlier one, or twice"
  $S "${PROBE[@]}" --out "$d-blocked"; expect_rc handover-install-stuck-blocked $? 5
  # The owner fixes the install by hand (here: from the selftest's copy).
  cmp -s /opt/TAKX/vc_redist-1.0.0.exe "$ROOT/install-backup/vc_redist-1.0.0.exe" && bad "handover-install-stuck: the large file was put back (scenario didn't set up)" ||
    { cp -p "$ROOT/install-backup/vc_redist-1.0.0.exe" /opt/TAKX/; ok "handover-install-stuck: the large file still differed; fixed by hand"; }
  install_check handover-install-stuck
  ensure_owner_takx
  [ ! -e "$sd/handover" ] && owner_takx_running && ok "handover-install-stuck: once the install matched, --hold finished the hand-over and started the owner's TAKX" ||
    bad "handover-install-stuck: still pending after the fix"
  plugins_ok handover-install-stuck
}

# A session after a blocked hand-over undoes it at its start, can't, exits 5, and then (cleanup) tries to restart the
# owner's TAKX: the block must be reported once, not once per pass (#92).
handover_report_count() { # handover_report_count NAME DIR QUARANTINE_BEFORE: the block reported once by a later session
  local d=$2 q=${TAKX_QUARANTINE_DIR:-$HOME/.local/state/takx-reactive/quarantine} n_q n_w n_v n_n
  n_q=$(comm -13 <(printf '%s\n' "$3") <(find "$q" -mindepth 1 -maxdepth 1 -name '*-handover' 2>/dev/null | sort) | grep -c .)
  n_w=$(grep -c 'an earlier hand-over did not finish' "$d/session.log")
  n_v=$(grep -c 'HAND-OVER VIOLATION' "$d/session.log")
  n_n=$(grep -c 'could NOT be put back' "$d/session.log")
  [ "$n_q" = 1 ] && [ "$n_w" = 1 ] && [ "$n_v" = 1 ] && [ "$n_n" = 1 ] &&
    grep -q "the earlier hand-over still can't be undone" "$d/session.log" &&
    grep -q "refusing to start the owner's TAKX: an unfinished hand-over could not be undone" "$d/session.log" &&
    ok "$1: block reported once (1 quarantine dir, 1 warning, 1 violation, 1 could-not-put-back)" ||
    bad "$1: block reported $n_w time(s): $n_q new quarantine dir(s), $n_v violation line(s), $n_n could-not-put-back line(s)"
}
scenario_handover_after_blocked() {
  note "handover-after-blocked: sessions after a blocked hand-over exit 5 and report the block once each (one quarantine dir, each path once in installDiffers)"
  ensure_owner_takx; install_backup
  local d=$ROOT/handover-after-blocked sd=${TAKX_STATE_DIR:-/tmp/takx-reactive.state} q=${TAKX_QUARANTINE_DIR:-$HOME/.local/state/takx-reactive/quarantine} before
  $S --hand-over 'printf x >>"$TAKX_HOME/vc_redist-1.0.0.exe"' --out "$d"
  expect_rc handover-after-blocked $? 1
  [ -e "$sd/handover" ] && ok "handover-after-blocked: the hand-over is blocked (marker kept)" || bad "handover-after-blocked: not blocked (scenario didn't set up)"
  before=$(find "$q" -mindepth 1 -maxdepth 1 -name '*-handover' 2>/dev/null | sort)
  $S --hand-over true --out "$d-next"; expect_rc handover-after-blocked-next $? 5
  handover_report_count handover-after-blocked-next "$d-next" "$before"
  jq -e '.ownerRestart == "pending" and .handover.installRestored == false and .handover.installDiffers == ["/opt/TAKX/vc_redist-1.0.0.exe"] and .handover.violations == []' "$d-next/summary.json" >/dev/null &&
    ok "handover-after-blocked-next: installDiffers lists the path once, owner's TAKX pending" ||
    bad "handover-after-blocked-next: summary $(jq -c '{ownerRestart, handover}' "$d-next/summary.json")"
  before=$(find "$q" -mindepth 1 -maxdepth 1 -name '*-handover' 2>/dev/null | sort)
  $S "${PROBE[@]}" --out "$d-probe"; expect_rc handover-after-blocked-probe $? 5
  handover_report_count handover-after-blocked-probe "$d-probe" "$before"
  ! owner_takx_running && [ -e "$sd/handover" ] && ok "handover-after-blocked: owner's TAKX still not started, hand-over still pending" ||
    bad "handover-after-blocked: the block was lifted without a fix"
  # The owner fixes the install by hand (here: from the selftest's copy).
  cp -p "$ROOT/install-backup/vc_redist-1.0.0.exe" /opt/TAKX/
  install_check handover-after-blocked
  ensure_owner_takx
  [ ! -e "$sd/handover" ] && owner_takx_running && ok "handover-after-blocked: once the install matched, the hand-over finished and the owner's TAKX started" ||
    bad "handover-after-blocked: still pending after the fix"
  plugins_ok handover-after-blocked
}

scenario_handover_install_dir() {
  note "handover-install-dir: the command deletes conf/ (files and folders); FAIL, every file and the folders' modes put back, so the owner's TAKX restarts"
  ensure_owner_takx
  local d=$ROOT/handover-install-dir modes
  rm -rf "$ROOT/conf-backup"; cp -a /opt/TAKX/conf "$ROOT/conf-backup"
  modes=$(cd /opt/TAKX && find conf -printf '%p %m\n' | sort)
  $S --hand-over 'rm -rf "$TAKX_HOME/conf"' --out "$d"
  expect_rc handover-install-dir $? 1
  jq -e '.verdict == "FAIL" and .handover.installRestored and .handover.installDiffers == [] and .ownerRestart == "restarted"' "$d/summary.json" >/dev/null &&
    grep -q 'the install outside plugins/ is identical to before again' "$d/session.log" && ok "handover-install-dir: conf/ put back, owner's TAKX restarted" ||
    bad "handover-install-dir: summary $(jq -c '{verdict, ownerRestart, handover}' "$d/summary.json")"
  if diff -r /opt/TAKX/conf "$ROOT/conf-backup" >/dev/null && [ "$(cd /opt/TAKX && find conf -printf '%p %m\n' | sort)" = "$modes" ]; then
    ok "handover-install-dir: conf/ contents and modes identical to before"
  else
    bad "handover-install-dir: conf/ differs (put back by the selftest)"
    rm -rf /opt/TAKX/conf; cp -a "$ROOT/conf-backup" /opt/TAKX/conf
    while read -r f m; do chmod "$m" "/opt/TAKX/$f"; done <<<"$modes"
  fi
  owner_back handover-install-dir
  handover_common handover-install-dir
}

# leftovers_gone NAME PID...: none of the pids still runs (a pid reused by another program doesn't count). Kills any that
# do, so a failing run doesn't leak them.
leftovers_gone() {
  local n=$1 p left=""; shift
  for p in "$@"; do
    if tr '\0' ' ' <"/proc/$p/cmdline" 2>/dev/null | grep -q -E '^(sleep 90[0-9]|python3 -c)'; then left="$left $p"; kill -KILL "$p" 2>/dev/null; fi
  done
  [ -z "$left" ] && ok "$n: nothing the command left running in its process group is still running" || bad "$n: still running after the session:$left"
}
scenario_handover_leftovers() {
  note "handover-leftovers: the command starts a sleep and a listener in the background and exits (0, then 1); the session kills both (#121)"
  ensure_owner_takx
  local d rc want verdict sl ls port
  for rc in 0 1; do
    d=$ROOT/handover-leftovers-$rc
    want=$rc; verdict=PASS; [ "$rc" = 1 ] && verdict=FAIL
    # shellcheck disable=SC2016 # expanded by the command's shell
    $S --hand-over 'sleep 901 & echo "sleep $!"
      python3 -c "import socket,sys,time; s=socket.socket(); s.bind((\"127.0.0.1\", 0)); s.listen(); print(\"port\", s.getsockname()[1], flush=True); time.sleep(900)" &
      echo "listener $!"; sleep 1; exit '"$rc" --out "$d"
    expect_rc "handover-leftovers-$rc" $? "$want"
    sl=$(awk '/^sleep / {print $2}' "$d/handover.out"); ls=$(awk '/^listener / {print $2}' "$d/handover.out"); port=$(awk '/^port / {print $2}' "$d/handover.out")
    [ -n "$sl" ] && [ -n "$ls" ] && [ -n "$port" ] && ok "handover-leftovers-$rc: sleep $sl and listener $ls (port $port) started" || bad "handover-leftovers-$rc: background processes not started ($(tr '\n' ' ' <"$d/handover.out"))"
    if [ -n "$port" ] && ss -ltn "sport = :$port" | grep -q LISTEN; then bad "handover-leftovers-$rc: port $port still listening"; else ok "handover-leftovers-$rc: port ${port:-?} free"; fi
    leftovers_gone "handover-leftovers-$rc" "$sl" "$ls"
    grep -E "killing what the hand-over command left running in its process group [0-9]+: .*pid $sl \(sleep 901\)" "$d/session.log" | grep -q "pid $ls (python3" &&
      ok "handover-leftovers-$rc: the session logged what it killed" || bad "handover-leftovers-$rc: no log of the killed leftovers"
    jq -e --arg v "$verdict" --argjson rc "$rc" '.verdict == $v and .handover.commandExit == $rc and .handover.violations == [] and .handover.ownerProjectData == "identical"' "$d/summary.json" >/dev/null &&
      ok "handover-leftovers-$rc: $verdict, command exit $rc, no violations" || bad "handover-leftovers-$rc: summary $(jq -c '{verdict, handover}' "$d/summary.json")"
    handover_common "handover-leftovers-$rc"; owner_back "handover-leftovers-$rc"
  done
}

scenario_handover_leftovers_takx() {
  note "handover-leftovers-takx: the command leaves TAKX and a sleep in its own process group and exits 0; the sleep is killed, TAKX is left to stop_takx (SIGTERM, after the results)"
  ensure_owner_takx
  local cli d=$ROOT/handover-leftovers-takx tp sl; cli=$(fake_cli)
  $S --hand-over "$cli group '$JAR' '$OWNER_PD'" --expect takx-probe --out "$d"
  expect_rc handover-leftovers-takx $? 0
  tp=$(awk '/^takx [0-9]+ leftover/ {print $2}' "$d/handover.out"); sl=$(awk '/^takx [0-9]+ leftover/ {print $4}' "$d/handover.out")
  [ -n "$tp" ] && [ -n "$sl" ] && awk '/^takx [0-9]+ leftover/ {exit !($6 == $7)}' "$d/handover.out" &&
    ok "handover-leftovers-takx: TAKX $tp and sleep $sl started in the command's process group" || bad "handover-leftovers-takx: $(tr '\n' ' ' <"$d/handover.out")"
  leftovers_gone handover-leftovers-takx "$sl"
  # The fake CLI's own subshells may be killed with the sleep; TAKX never is.
  local k; k=$(grep 'killing what the hand-over command left running in its process group' "$d/session.log")
  grep -q "pid $sl (sleep 902)" <<<"$k" && ! grep -q "pid $tp " <<<"$k" &&
    ok "handover-leftovers-takx: the sleep was killed from the group, TAKX $tp was not" || bad "handover-leftovers-takx: ${k:-no kill logged}"
  grep -q "stopping the TAKX the hand-over command left running (pid $tp)" "$d/session.log" && ! grep -q 'sending SIGKILL' "$d/session.log" &&
    ok "handover-leftovers-takx: stop_takx stopped the command's TAKX with SIGTERM" || bad "handover-leftovers-takx: TAKX $tp not stopped by stop_takx"
  jq -e '.verdict == "PASS" and .handover.takxLeftRunning and .checks.pass > 0 and .handover.violations == []' "$d/summary.json" >/dev/null &&
    ok "handover-leftovers-takx: PASS with the probe's results" || bad "handover-leftovers-takx: summary $(jq -c '{verdict, checks, handover}' "$d/summary.json")"
  handover_common handover-leftovers-takx; owner_back handover-leftovers-takx
}

scenario_cmd_leftovers() {
  note "cmd-leftovers: over --runs 2, each run's --cmd leaves a sleep in its process group and exits 0; each is killed before the next run / in cleanup (#121)"
  local d=$ROOT/cmd-leftovers s1 s2
  # shellcheck disable=SC2016 # expanded by the command's shell
  $S "${PROBE[@]}" --runs 2 --cmd 'sleep 903 & echo "leftover $!"' --out "$d"
  expect_rc cmd-leftovers $? 0
  s1=$(awk '/^leftover / {print $2}' "$d/cmd.run1.out"); s2=$(awk '/^leftover / {print $2}' "$d/cmd.run2.out")
  [ -n "$s1" ] && [ -n "$s2" ] && ok "cmd-leftovers: sleeps $s1 and $s2 started" || bad "cmd-leftovers: no leftover pids"
  leftovers_gone cmd-leftovers "$s1" "$s2"
  local k1 r2
  k1=$(grep -n "killing what the test command (run 1/2) left running in its process group [0-9]*: pid $s1 (sleep 903)" "$d/session.log" | cut -d: -f1)
  r2=$(grep -n 'stopping TAKX cleanly for run 2/2' "$d/session.log" | cut -d: -f1)
  [ -n "$k1" ] && [ -n "$r2" ] && [ "$k1" -lt "$r2" ] && ok "cmd-leftovers: run 1's sleep killed before run 2" || bad "cmd-leftovers: run 1's sleep not killed before run 2"
  grep -q "killing what the test command (run 2/2) left running in its process group [0-9]*: pid $s2 (sleep 903)" "$d/session.log" &&
    ok "cmd-leftovers: run 2's sleep killed in cleanup" || bad "cmd-leftovers: run 2's sleep kill not logged"
  jq -e '.verdict == "PASS" and .runsCompleted == 2' "$d/summary.json" >/dev/null && ok "cmd-leftovers: PASS, 2/2 runs" || bad "cmd-leftovers: summary $(jq -c '{verdict, runsCompleted}' "$d/summary.json")"
  plugins_ok cmd-leftovers; no_session_takx cmd-leftovers
}

scenario_handover_usage() {
  note "handover-usage: --hand-over with --cmd, --runs, --hold, an empty command, or --app without --expect is refused"
  $S --hand-over true --cmd true --out "$ROOT/hu-1"; expect_rc handover-usage-cmd $? 64
  $S --hand-over true --runs 2 --out "$ROOT/hu-2"; expect_rc handover-usage-runs $? 64
  $S --hold --hand-over true; expect_rc handover-usage-hold $? 64
  $S --hand-over '' --out "$ROOT/hu-3"; expect_rc handover-usage-empty $? 64
  $S --hand-over true --app "$APP" --out "$ROOT/hu-4"; expect_rc handover-usage-app $? 64
}

scenario_fake_takx() {
  note "fake-takx: a CLI test's fake TAKX (cmdline matches TAKX's, plus -Dtakx.reactive.fake=1) runs during a session and a hand-over; neither sees, stops nor counts it"
  local d=$ROOT/fake-takx fake cli
  # perl rewrites its command line, so pgrep sees exactly what the CLI test kit's fake launcher would show.
  perl -e '$0 = "/tmp/takx-reactive-fake/jre/bin/java -Dtakx.reactive.fake=1 -classpath x install4j.org.jboss.modules.Main_TAKX"; $SIG{TERM} = sub { print STDERR "fake got SIGTERM\n"; exit 1 }; sleep 900' 2>"$ROOT/fake-takx.err" & fake=$!
  sleep 0.5
  pgrep -f -- "$PATTERN" | grep -qx "$fake" && ok "fake-takx: the fake matches TAKX's process pattern" || bad "fake-takx: fake doesn't match the pattern (scenario didn't set up)"
  $S "${PROBE[@]}" --out "$d"; expect_rc fake-takx $? 0
  cli=$(fake_cli)
  $S --hand-over "$cli ok '$JAR' '$OWNER_PD'" --expect takx-probe --out "$d-handover"; expect_rc fake-takx-handover $? 0
  kill -0 "$fake" 2>/dev/null && ! grep -q 'fake got SIGTERM' "$ROOT/fake-takx.err" && ok "fake-takx: the fake survived both sessions, never signalled" || bad "fake-takx: the fake was stopped"
  ! grep -q "pid $fake\b" "$d/session.log" "$d-handover/session.log" && ok "fake-takx: neither session mentions the fake's pid" || bad "fake-takx: a session acted on the fake"
  jq -e '.handover.violations == [] and .handover.takxStarts == 1' "$d-handover/summary.json" >/dev/null && ok "fake-takx: the hand-over didn't take the fake for a TAKX on another ProjectData" ||
    bad "fake-takx: hand-over summary $(jq -c .handover "$d-handover/summary.json")"
  kill "$fake" 2>/dev/null; wait "$fake" 2>/dev/null
  plugins_ok fake-takx; no_session_takx fake-takx
}

scenario_runs_usage() {
  note "runs-usage: --runs outside 1-5, or with --hold, is refused"
  $S "${PROBE[@]}" --runs 0 --out "$ROOT/runs-usage-0"; expect_rc runs-usage-0 $? 64
  $S "${PROBE[@]}" --runs 6 --out "$ROOT/runs-usage-6"; expect_rc runs-usage-6 $? 64
  $S --hold --runs 2; expect_rc runs-usage-hold $? 64
}

# Isolated sessions (#150): a copy of the install, in one of a few slots, beside the owner's TAKX, which they never stop.
ISO_SLOTS=${TAKX_SLOTS_DIR:-/tmp/takx-reactive.slots}
# A --cmd that reports what the session's TAKX looks like from outside.
ISO_CMD='echo "home=$TAKX_HOME slot=$TAKX_REACTIVE_ISOLATED"; echo "classic=$(pgrep -f -- "^[^ ]*/java .*install4j\.org\.jboss\.modules\.Main_TAKX" | tr "\n" " ")"; echo "takx=$TAKX_PID argv0=$(tr "\0" "\n" </proc/$TAKX_PID/cmdline | head -n1) oom=$(cat /proc/$TAKX_PID/oom_score_adj)"'
owner_takx_pids() { pgrep -f -- "$PATTERN" | while read -r p; do tr '\0' ' ' </proc/"$p"/cmdline 2>/dev/null | grep -q -- '-Dprojectdata.dir=/usr/local/TAKX -classpath' && echo "$p"; done | paste -sd' '; }
# owner_beside NAME: the owner's TAKX pids, if it runs. Isolated scenarios don't start it (a --hold would): they run beside
# it when it runs, and check it is left exactly as it was.
owner_beside() {
  local p; p=$(owner_takx_pids)
  if [ -n "$p" ]; then echo "ok   $1: running beside the owner's TAKX ($p)" >&2; else echo "note $1: the owner's TAKX is not running; nothing to run beside" >&2; fi
  echo "$p"
}
owner_same() { [ "$2" = "$(owner_takx_pids)" ] && ok "$1: the owner's TAKX left as it was (${2:-not running})" || bad "$1: owner's TAKX '$2' -> '$(owner_takx_pids)'"; }
iso_takx() { grep -o 'TAKX started (pid [0-9]*' "$ROOT/$1/session.log" 2>/dev/null | grep -o '[0-9]*$'; }
iso_common() { # iso_common NAME [DIR]: what must hold after every isolated session
  local name=$1 d=$ROOT/${2:-$1} sd p left=""
  sd=$(jq -r '.isolated.slotDir // empty' "$d/summary.json" 2>/dev/null)
  [ -n "$sd" ] || { bad "$name: no isolated slot in summary.json"; return; }
  jq -e '.isolated.violations == [] and .isolated.sharedFiles == [] and .isolated.fixedPorts == []' "$d/summary.json" >/dev/null &&
    ok "$name: no isolation violation, no shared file, no fixed port" || bad "$name: isolated $(jq -c .isolated "$d/summary.json")"
  # not-checked only for a hand-over whose command never ran a TAKX from the copy.
  jq -e '.isolated.checks."takx-settings" == "own" or (.isolated.checks."takx-settings" == "not-checked" and .handover.takxStarts == 0)' "$d/summary.json" >/dev/null &&
    ok "$name: its TAKX ran on its own ProjectData, user.home, tmpdir, HOME and TMPDIR (read from the process)" || bad "$name: takx-settings $(jq -r '.isolated.checks."takx-settings"' "$d/summary.json")"
  jq -e '.isolated.checks | to_entries | all(.value != "CHANGED" and .value != "NOT-OWN" and (.value != "not-checked" or .key == "takx-settings"))' "$d/summary.json" >/dev/null &&
    ok "$name: owner's side $(jq -c .isolated.checks "$d/summary.json")" || bad "$name: owner's side $(jq -c .isolated.checks "$d/summary.json")"
  for p in $(iso_takx "${2:-$1}"); do kill -0 "$p" 2>/dev/null && left="$left $p"; done
  [ -z "$left" ] && ok "$name: the copy's TAKX stopped" || bad "$name: TAKX$left still running"
  [ ! -e "$sd/work" ] && ok "$name: the slot's work dir (copy, home, tmpdir) removed" || bad "$name: $sd/work left behind"
  flock -n "$sd.lock" true && ok "$name: slot $sd free" || bad "$name: slot $sd still held"
  jq -e '.isolated.checks."install-plugins" | startswith("unchanged") or startswith("changed-by-a-classic")' "$d/summary.json" >/dev/null &&
    ok "$name: the install's plugins/ not touched (whatever the owner has there)" || bad "$name: install plugins/ $(jq -r '.isolated.checks."install-plugins"' "$d/summary.json")"
  ! grep -q -e 'lock acquired' -e 'stopping a TAKX this session did not start' "$d/session.log" &&
    ok "$name: never took the global lock or stopped a TAKX it didn't start" || bad "$name: took the global lock or stopped another TAKX"
  private_common "$name" "${2:-$1}"
}

scenario_isolated() {
  note "isolated: a probe session on a copy of the install, beside the owner's TAKX, which keeps running; the copy's TAKX is invisible to the classic pattern"
  local d=$ROOT/isolated before t
  before=$(owner_beside isolated)
  $S --isolated "${PROBE[@]}" --cmd "$ISO_CMD" --out "$d"
  expect_rc isolated $? 0
  owner_same isolated "$before"
  t=$(iso_takx isolated)
  grep -q "^home=$ISO_SLOTS/[0-9]*/work/takx slot=[0-9]" "$d/cmd.out" && ok "isolated: --cmd got the copy as TAKX_HOME" || bad "isolated: $(head -n1 "$d/cmd.out")"
  grep -q '^classic=' "$d/cmd.out" && ! grep '^classic=' "$d/cmd.out" | grep -qw "$t" && ok "isolated: the classic process pattern doesn't match its TAKX $t" || bad "isolated: $(grep '^classic=' "$d/cmd.out")"
  grep -q "argv0=.*/work/takx/jre/bin/java-takx-isolated oom=1000" "$d/cmd.out" && ok "isolated: renamed argv[0], oom_score_adj 1000" || bad "isolated: $(grep '^takx=' "$d/cmd.out")"
  grep -q '\[takx-probe\] started' "$d/takx.log" && ok "isolated: probe auto-started (the copy's takx.log)" || bad "isolated: probe start not in takx.log"
  grep -q '^tmp/jcommoncommo/.*libcommoncommojni.so f' "$d/isolated/private-dirs.txt" && ok "isolated: jcommoncommo extracted into the slot's own tmpdir" || bad "isolated: no private jcommoncommo"
  grep -q '/work/tmp/jcommoncommo/.*libcommoncommojni.so' "$d/isolated/"takx-*.txt && ! grep -q '^/tmp/jcommoncommo' "$d/isolated/"takx-*.txt &&
    ok "isolated: its TAKX mapped the private libcommoncommojni.so, not /tmp/jcommoncommo's" || bad "isolated: mapping of libcommoncommojni.so"
  iso_common isolated
}

scenario_isolated_parallel() {
  note "isolated-parallel: two isolated sessions started together overlap in different slots and displays; both pass beside the owner's TAKX"
  local before a b; before=$(owner_beside isolated-parallel)
  $S --isolated "${PROBE[@]}" --cmd 'sleep 20' --out "$ROOT/iso-par-a" >"$ROOT/iso-par-a.out" 2>&1 & a=$!
  $S --isolated "${PROBE[@]}" --cmd 'sleep 20' --out "$ROOT/iso-par-b" >"$ROOT/iso-par-b.out" 2>&1 & b=$!
  wait $a; local rca=$?; wait $b; local rcb=$?
  expect_rc isolated-parallel-a $rca 0; expect_rc isolated-parallel-b $rcb 0
  local ta tb sa sb da db
  ta=$(awk '/TAKX ready/ {print $2; exit}' "$ROOT/iso-par-a/session.log")
  tb=$(awk '/TAKX ready/ {print $2; exit}' "$ROOT/iso-par-b/session.log")
  sa=$(jq .isolated.slot "$ROOT/iso-par-a/summary.json"); sb=$(jq .isolated.slot "$ROOT/iso-par-b/summary.json")
  da=$(jq -r '.display.sessionDisplays[0]' "$ROOT/iso-par-a/summary.json"); db=$(jq -r '.display.sessionDisplays[0]' "$ROOT/iso-par-b/summary.json")
  [ "$sa" != "$sb" ] && [ "$da" != "$db" ] && ok "isolated-parallel: slots $sa and $sb, displays $da and $db" || bad "isolated-parallel: slots $sa/$sb displays $da/$db"
  # Both TAKX were up at the same time: each one's ready line comes before the other's test command ended (20 s sleep).
  local ea eb
  ea=$(awk '/test command exited/ {print $2; exit}' "$ROOT/iso-par-a/session.log"); eb=$(awk '/test command exited/ {print $2; exit}' "$ROOT/iso-par-b/session.log")
  [[ "$ta" < "$eb" && "$tb" < "$ea" ]] && ok "isolated-parallel: the two TAKX ran at the same time (ready $ta/$tb, commands ended $ea/$eb)" || bad "isolated-parallel: no overlap (ready $ta/$tb, ended $ea/$eb)"
  owner_same isolated-parallel "$before"
  iso_common isolated-parallel-a iso-par-a; iso_common isolated-parallel-b iso-par-b
}

scenario_isolated_beside_classic() {
  note "isolated-beside-classic: a classic session stops and restarts the owner's TAKX while an isolated session runs; neither touches the other's TAKX"
  local i c ti
  $S --isolated "${PROBE[@]}" --cmd 'sleep 75' --cap 300 --out "$ROOT/iso-classic-i" >"$ROOT/iso-classic-i.out" 2>&1 & i=$!
  wait_for "$ROOT/iso-classic-i/session.log" 'running test command' 120 || bad "isolated-beside-classic: isolated session never got ready"
  ti=$(iso_takx iso-classic-i)
  $S "${PROBE[@]}" --restore always --out "$ROOT/iso-classic-c" >"$ROOT/iso-classic-c.out" 2>&1; c=$?
  kill -0 "$ti" 2>/dev/null && ok "isolated-beside-classic: the isolated TAKX $ti survived the classic session" || bad "isolated-beside-classic: isolated TAKX $ti gone"
  wait $i; expect_rc isolated-beside-classic-isolated $? 0; expect_rc isolated-beside-classic-classic $c 0
  ! grep -q "pid $ti\b" "$ROOT/iso-classic-c/session.log" && ok "isolated-beside-classic: the classic session never acted on the isolated TAKX" || bad "isolated-beside-classic: classic session mentions pid $ti"
  jq -e '.isolated.classicActivity.lockHeld' "$ROOT/iso-classic-i/summary.json" >/dev/null && ok "isolated-beside-classic: the isolated session saw the classic session ($(jq -c .isolated.checks "$ROOT/iso-classic-i/summary.json"))" ||
    bad "isolated-beside-classic: classic activity not seen"
  plugins_ok isolated-beside-classic
  iso_common isolated-beside-classic iso-classic-i
}

iso_kill_setup() { # iso_kill_setup NAME DIR: a hanging isolated session in a pool of its own (one slot), SIGKILLed once it waits for results
  TAKX_SLOTS_DIR=$ROOT/slots-$1 TAKX_SESSION_SLOTS=1 setsid $S --isolated "${PROBE[@]}" --checks hang --cap 300 --out "$ROOT/$2" >"$ROOT/$2.out" 2>&1 &
  ISO_KILL_PID=$!
  wait_for "$ROOT/$2/session.log" 'waiting for results' 120 || bad "$1: session never got to the results wait"
}
scenario_isolated_kill() {
  note "isolated-kill: SIGKILL of an isolated session's process group: its slot watchdog stops the copy's TAKX, removes the work dir and frees the slot; the next session in the slot passes"
  local t d=$ROOT/slots-isolated-kill/1 t0
  iso_kill_setup isolated-kill iso-kill-a
  t=$(iso_takx iso-kill-a)
  kill -KILL -- "-$ISO_KILL_PID"; t0=$SECONDS
  local i=0; while { kill -0 "$t" 2>/dev/null || [ -e "$d/work" ]; } && [ $i -lt 90 ]; do sleep 0.5; i=$((i + 1)); done
  ! kill -0 "$t" 2>/dev/null && [ ! -e "$d/work" ] && ok "isolated-kill: TAKX $t stopped and work dir removed $((SECONDS - t0))s after the SIGKILL" || bad "isolated-kill: TAKX $t or $d/work left"
  flock -w 5 "$d.lock" true && ok "isolated-kill: slot free" || bad "isolated-kill: slot still held"
  private_gone iso-kill-a 5
  TAKX_SLOTS_DIR=$ROOT/slots-isolated-kill TAKX_SESSION_SLOTS=1 $S --isolated "${PROBE[@]}" --lock-wait 30 --out "$ROOT/iso-kill-b"
  expect_rc isolated-kill-next $? 0
  ! grep -q -e 'leftover TAKX' -e 'work dir an earlier session left' "$ROOT/iso-kill-b/session.log" && ok "isolated-kill: the next session found nothing left over" || bad "isolated-kill: the next session found leftovers"
  iso_common isolated-kill-next iso-kill-b
}
scenario_isolated_kill_all() {
  note "isolated-kill-all: the session and both its watchdogs SIGKILLed: the next session in the slot stops the leftover TAKX by the slot's marker, reaps the display and removes the work dir"
  local t w d=$ROOT/slots-isolated-kill-all/1
  iso_kill_setup isolated-kill-all iso-killall-a
  t=$(iso_takx iso-killall-a)
  w=$(pgrep -f -- "takx-session-(slot-)?watchdog [0-9]+:[0-9]+ .*$ROOT/(slots-isolated-kill-all|iso-killall-a)" | tr '\n' ' ')
  # shellcheck disable=SC2086
  kill -KILL -- "-$ISO_KILL_PID" $w; sleep 1
  kill -0 "$t" 2>/dev/null && [ -e "$d/work" ] && ok "isolated-kill-all: TAKX $t and the work dir left behind, as wanted" || bad "isolated-kill-all: nothing left to clean (watchdogs $w)"
  TAKX_SLOTS_DIR=$ROOT/slots-isolated-kill-all TAKX_SESSION_SLOTS=1 $S --isolated "${PROBE[@]}" --lock-wait 30 --out "$ROOT/iso-killall-b"
  expect_rc isolated-kill-all-next $? 0
  grep -q "stopping a leftover TAKX .*(pid $t)" "$ROOT/iso-killall-b/session.log" && ok "isolated-kill-all: the next session stopped the leftover TAKX $t" || bad "isolated-kill-all: leftover TAKX not stopped by the next session"
  grep -q 'removing the work dir an earlier session left' "$ROOT/iso-killall-b/session.log" && ok "isolated-kill-all: and removed the leftover work dir" || bad "isolated-kill-all: leftover work dir not removed"
  ! kill -0 "$t" 2>/dev/null && ok "isolated-kill-all: TAKX $t gone" || bad "isolated-kill-all: TAKX $t still running"
  private_gone iso-killall-a
  iso_common isolated-kill-all-next iso-killall-b
}

scenario_isolated_runs() {
  note "isolated-runs: --runs 2 on the copy; the memory gate is checked before each TAKX start"
  local d=$ROOT/isolated-runs before; before=$(owner_beside isolated-runs)
  $S --isolated "${PROBE[@]}" --runs 2 --out "$d"
  expect_rc isolated-runs $? 0
  [ "$(grep -c 'room for one more' "$d/session.log")" -ge 3 ] && ok "isolated-runs: the memory gate before the copy and before each of the 2 TAKX starts" ||
    bad "isolated-runs: $(grep -c 'room for one more' "$d/session.log") memory gate lines"
  jq -e '.runsCompleted == 2' "$d/summary.json" >/dev/null && ok "isolated-runs: 2/2 runs" || bad "isolated-runs: $(jq .runsCompleted "$d/summary.json") runs"
  owner_same isolated-runs "$before"; iso_common isolated-runs
}

scenario_isolated_sweep() {
  note "isolated-sweep: a dead session (and its watchdogs) left its TAKX in slot 2; the next session takes slot 1 and cleans slot 2 up"
  local pool=$ROOT/slots-isolated-sweep h a t w
  mkdir -p "$pool" && chmod 700 "$pool"
  (exec 9>>"$pool/1.lock"; flock 9; exec sleep 120) & h=$! # slot 1 busy, so the doomed session takes slot 2
  sleep 0.5
  TAKX_SLOTS_DIR=$pool TAKX_SESSION_SLOTS=2 setsid $S --isolated "${PROBE[@]}" --checks hang --cap 300 --out "$ROOT/iso-sweep-a" >"$ROOT/iso-sweep-a.out" 2>&1 & a=$!
  wait_for "$ROOT/iso-sweep-a/session.log" 'waiting for results' 120 || bad "isolated-sweep: the first session never got to the results wait"
  t=$(iso_takx iso-sweep-a)
  w=$(pgrep -f -- "takx-session-(slot-)?watchdog [0-9]+:[0-9]+ .*$ROOT/(slots-isolated-sweep|iso-sweep-a)" | tr '\n' ' ')
  # shellcheck disable=SC2086
  kill -KILL -- "-$a" $w; kill "$h"; wait "$h" 2>/dev/null; sleep 3
  kill -0 "$t" 2>/dev/null && [ -e "$pool/2/work" ] && ok "isolated-sweep: TAKX $t and the work dir left in slot 2, as wanted" || bad "isolated-sweep: nothing left in slot 2"
  TAKX_SLOTS_DIR=$pool TAKX_SESSION_SLOTS=2 $S --isolated "${PROBE[@]}" --lock-wait 30 --out "$ROOT/iso-sweep-b"
  expect_rc isolated-sweep-next $? 0
  [ "$(jq .isolated.slot "$ROOT/iso-sweep-b/summary.json")" = 1 ] && grep -q 'slot 2 is free but an earlier session left things in it' "$ROOT/iso-sweep-b/session.log" &&
    grep -q "stopping a leftover TAKX .*(pid $t)" "$ROOT/iso-sweep-b/session.log" && ok "isolated-sweep: the session in slot 1 stopped slot 2's leftover TAKX $t" || bad "isolated-sweep: slot 2 not swept"
  ! kill -0 "$t" 2>/dev/null && [ ! -e "$pool/2/work" ] && ok "isolated-sweep: TAKX $t gone, slot 2's work dir removed" || bad "isolated-sweep: TAKX $t or $pool/2/work left"
  private_gone iso-sweep-a
  iso_common isolated-sweep-next iso-sweep-b
}

scenario_isolated_handover() {
  note "isolated-handover: the fake CLI gets the copy as TAKX_HOME, installs the probe there and starts the copy's TAKX; /opt/TAKX and the owner's TAKX are untouched"
  local cli d=$ROOT/isolated-handover before; cli=$(fake_cli); before=$(owner_beside isolated-handover)
  $S --isolated --hand-over "$cli ok '$JAR' '$OWNER_PD'" --expect takx-probe --out "$d"
  expect_rc isolated-handover $? 0
  grep -q "TAKX_HOME=$ISO_SLOTS/[0-9]*/work/takx " "$d/handover.out" && ok "isolated-handover: the command got the copy as TAKX_HOME" || bad "isolated-handover: $(head -n1 "$d/handover.out")"
  jq -e '.handover.takxStarts == 1 and .handover.violations == [] and .handover.commandExit == 0' "$d/summary.json" >/dev/null &&
    ok "isolated-handover: one TAKX, from the copy, on the throw-away ProjectData" || bad "isolated-handover: $(jq -c .handover "$d/summary.json")"
  [ ! -e "/opt/TAKX/$HANDOVER_MARK-backup" ] && [ ! -e "/opt/TAKX/plugins/.$HANDOVER_MARK-replaced" ] && ok "isolated-handover: nothing the command did landed in /opt/TAKX" || bad "isolated-handover: /opt/TAKX changed"
  owner_same isolated-handover "$before"
  iso_common isolated-handover
}
scenario_isolated_handover_foreign() {
  note "isolated-handover-foreign: a TAKX the command starts outside its copy is SIGKILLed and fails the session"
  local cli d=$ROOT/isolated-handover-foreign; cli=$(fake_cli)
  $S --isolated --hand-over "$cli foreign '$JAR' '$OWNER_PD'" --out "$d"
  expect_rc isolated-handover-foreign $? 1
  local f; f=$(grep -o 'started a foreign TAKX [0-9]*' "$d/handover.out" | grep -o '[0-9]*$')
  jq -e '.handover.violations | any(test("outside its isolated copy .*SIGKILLed"))' "$d/summary.json" >/dev/null && [ -n "$f" ] && ! kill -0 "$f" 2>/dev/null &&
    ok "isolated-handover-foreign: the foreign TAKX $f was SIGKILLed, a violation" || bad "isolated-handover-foreign: $(jq -c .handover.violations "$d/summary.json"); $(grep foreign "$d/handover.out")"
  iso_common isolated-handover-foreign
}

scenario_isolated_slots() {
  note "isolated-slots: with every slot busy, or too little memory, a session waits --lock-wait and exits 4 without starting TAKX"
  local p=$ROOT/slots-isolated-slots before; mkdir -p "$p"; chmod 700 "$p"; before=$(owner_beside isolated-slots)
  flock "$p/1.lock" sleep 8 & local h=$!; sleep 0.5
  TAKX_SLOTS_DIR=$p TAKX_SESSION_SLOTS=1 $S --isolated "${PROBE[@]}" --lock-wait 3 --out "$ROOT/iso-slots-busy" 2>"$ROOT/iso-slots-busy.err"
  expect_rc isolated-slots-busy $? 4
  grep -q 'SLOT TIMEOUT' "$ROOT/iso-slots-busy.err" && [ ! -e "$ROOT/iso-slots-busy" ] && ok "isolated-slots: slot timeout reported, nothing started" || bad "isolated-slots: $(tail -n1 "$ROOT/iso-slots-busy.err")"
  wait $h
  TAKX_SLOTS_DIR=$p TAKX_SESSION_SLOTS=1 TAKX_ISOLATED_PEAK_MB=99999999 $S --isolated "${PROBE[@]}" --lock-wait 3 --out "$ROOT/iso-slots-mem"
  expect_rc isolated-slots-memory $? 4
  grep -q 'not enough memory' "$ROOT/iso-slots-mem/session.log" && ! grep -q 'TAKX started' "$ROOT/iso-slots-mem/session.log" && [ ! -e "$p/1/work" ] &&
    ok "isolated-slots: too little memory reported, no TAKX started, nothing left" || bad "isolated-slots: memory wait"
  owner_same isolated-slots "$before"
}

scenario_isolated_usage() {
  note "isolated-usage: --isolated with --hold or --restore, a bad slot count or heap size is refused"
  $S --isolated --hold; expect_rc isolated-usage-hold $? 64
  $S --isolated --restore never "${PROBE[@]}" --out "$ROOT/iu-1"; expect_rc isolated-usage-restore $? 64
  TAKX_SESSION_SLOTS=0 $S --isolated "${PROBE[@]}" --out "$ROOT/iu-2"; expect_rc isolated-usage-slots $? 64
  TAKX_ISOLATED_XMX=lots $S --isolated "${PROBE[@]}" --out "$ROOT/iu-3"; expect_rc isolated-usage-xmx $? 64
}

SCENARIOS=("$@")
[ ${#SCENARIOS[@]} -gt 0 ] || SCENARIOS=(pass fail cap concurrent lock-timeout crash interrupt stale-out no-expect skip-only two-docs crash-owner cmd-skip waiter-dirty hold
  runs runs-fail runs-cap runs-interrupt runs-usage runs-sigkill-first runs-takx-dies dump dump-sigquit external-term log-rotation
  display-retry display-twice display-not-back display-absent start-fail-display-ok display-stall display-owner-restart display-owner-pending
  display-frozen display-frozen-cap handover handover-crash handover-left-running handover-owner-data handover-session-killed handover-usage fake-takx handover-marked handover-install-edit handover-install-stuck handover-install-dir handover-after-blocked
  handover-leftovers handover-leftovers-takx cmd-leftovers
  private-display private-display-lost private-owner-wm private-owner-crash private-real private-usage
  private-group-kill private-leftover-mismatch private-startup-kill
  isolated isolated-parallel isolated-beside-classic isolated-kill isolated-kill-all isolated-handover isolated-handover-foreign isolated-slots isolated-usage isolated-runs isolated-sweep)
for s in "${SCENARIOS[@]}"; do "scenario_${s//-/_}"; done
# The display scenarios run with --restore never; put the owner's TAKX back on the real display.
case " ${SCENARIOS[*]} " in *" display-"*|*" start-fail-display-ok "*|*" private-owner-"*) owner_back_to_desktop; x_kill; ensure_owner_takx ;; esac
[ -n "$XHOST_PID" ] && kill "$XHOST_PID" 2>/dev/null
# runs-sigkill-first SIGKILLs a stopped TAKX on purpose; a TAKX on a frozen X server (display-frozen*) can't stop cleanly.
if grep -l 'sending SIGKILL' "$ROOT"/*/session.log 2>/dev/null | grep -v '/runs-sigkill-first-\|/display-frozen'; then bad "some session had to SIGKILL TAKX (see files above)"
else ok "no session needed SIGKILL to stop TAKX"; fi
printf '\nselftest output: %s\n' "$ROOT"
if [ ${#FAILED[@]} -gt 0 ]; then printf 'FAILED: %s\n' "${FAILED[@]}"; exit 1; fi
echo "selftest: all scenarios passed"
