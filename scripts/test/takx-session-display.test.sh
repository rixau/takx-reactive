#!/usr/bin/env bash
# Tests for the private display stage of scripts/takx-session.sh (#126, #241) that need no TAKX and no X server: a stub
# Xvfb that hangs or fails on chosen tries, run through a real --isolated session on a stand-in install. Every step of
# the stage is bounded (3 tries, each at most TAKX_DISPLAY_START_WAIT, within the cap), a display that never starts is
# exit 6 (not the owner's desktop), cleanup works with DISPLAY unset, DISPLAY unset without Xvfb is a clean exit 6 (#253),
# and nothing the stage forked outlives the session.
# The stub servers' command lines never match the one the session expects (a stub is a script), like a real server
# caught halfway through its exec (#241's hang): the session must still stop them, as its own children.
#
#   scripts/test/takx-session-display.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SESSION="$REPO/scripts/takx-session.sh"
WORK=$(mktemp -d)
CWD_BEFORE=$(ls -A) GIT_BEFORE=$(git -C "$REPO" status --porcelain 2>/dev/null)
OWN=() # pids this test started itself, stopped by pid at the end
cleanup() {
  disown -a 2>/dev/null
  local p f
  for p in "${OWN[@]+"${OWN[@]}"}"; do kill -KILL "$p" 2>/dev/null; done
  # Stub servers a broken session left behind (only ones this test's stub recorded, still running the stub's sleep).
  for f in "$WORK"/*/pids; do
    [ -f "$f" ] || continue
    while read -r p; do [ "$(cat "/proc/$p/comm" 2>/dev/null)" = sleep ] && kill -KILL "$p" 2>/dev/null; done <"$f"
  done
  rm -rf "$WORK"
}
trap cleanup EXIT

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; [ -n "${LOG:-}" ] && sed 's/^/     | /' "$LOG" 2>/dev/null | tail -8; }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }

# The stubs: Xvfb behaves as $STUB_DIR/behaviour says for each try (hang: never ready; fail: exits at once; ok: writes
# its display number to the -displayfd fd and runs), and records its pid. xauth and xdpyinfo succeed without an X
# server. The stand-in TAKX only records that it ran.
mkdir -p "$WORK/bin" "$WORK/takx"
cat >"$WORK/bin/Xvfb" <<'EOF'
#!/usr/bin/env bash
n=$(($(cat "$STUB_DIR/count" 2>/dev/null || echo 0) + 1)); echo "$n" >"$STUB_DIR/count"
echo "$$" >>"$STUB_DIR/pids"
b=$(sed -n "${n}p" "$STUB_DIR/behaviour"); b=${b:-ok}
d=""; for a in "$@"; do case $a in :*) d=${a#:} ;; esac; done
case $b in
  hang) exec sleep 600 ;;
  fail) echo "stub Xvfb: failing try $n" >&2; exit 1 ;;
  *) echo "$d" >&3; exec sleep 600 ;;
esac
EOF
printf '#!/bin/sh\nexit 0\n' >"$WORK/bin/xauth"
printf '#!/bin/sh\nexit 0\n' >"$WORK/bin/xdpyinfo"
printf '#!/bin/sh\ntouch "%s/takx-ran"\nexit 1\n' "$WORK" >"$WORK/takx/TAKX"
chmod +x "$WORK/bin/"* "$WORK/takx/TAKX"
touch "$WORK/a.jar"
export PATH="$WORK/bin:$PATH" TAKX_HOME=$WORK/takx TAKX_LOCK_FILE=$WORK/lock TAKX_QUARANTINE_DIR=$WORK/quarantine \
  TAKX_HANDOVER_DIR=$WORK/handover TAKX_SPIKE_HOME=$WORK/spike TAKX_SESSION_DISPLAY=xvfb TAKX_LOCK_WAIT=5 \
  TAKX_ISOLATED_PEAK_MB=1 TAKX_ISOLATED_HEADROOM_MB=0 TAKX_ISOLATED_MAX_PSI=100 TAKX_DISPLAY_START_WAIT=2
unset DISPLAY XAUTHORITY # as in CI: no owner display at all

# session NAME BEHAVIOUR... [-- ENV=VALUE...]: one isolated session with its own state, slots and stub record, under
# `timeout 60` (a hang is a failure, not a stuck test). Sets RC, SECS, LOG, D.
session() {
  local name=$1 envs=() t0; shift
  D=$WORK/$name LOG=$WORK/$name/console
  mkdir -p "$D"
  while [ $# -gt 0 ] && [ "$1" != -- ]; do echo "$1" >>"$D/behaviour"; shift; done
  [ $# -gt 0 ] && { shift; envs=("$@"); }
  t0=$SECONDS
  env STUB_DIR="$D" TAKX_STATE_DIR="$D/state" TAKX_SESSION_ROOT="$D/sessions" TAKX_SLOTS_DIR="$D/slots" "${envs[@]+"${envs[@]}"}" \
    timeout -k 5 60 "$SESSION" --isolated --jar "$WORK/a.jar" --app a.b/C --expect c --out "$D/out" >"$LOG" 2>&1
  RC=$? SECS=$((SECONDS - t0))
}
# leftovers: any stub server of the current session, or a private display watchdog naming its record, still running.
leftovers() {
  local p out=""
  while read -r p; do [ -d "/proc/$p" ] && [ "$(cat "/proc/$p/stat" 2>/dev/null | sed 's/^.*) //' | cut -d' ' -f1)" != Z ] && out="$out $p"; done < <(cat "$D/pids" 2>/dev/null)
  for p in $(pgrep -u "$(id -u)" -f -- "takx-session-watchdog .*$D/" 2>/dev/null); do out="$out watchdog:$p"; done
  echo "${out# }"
}
no_leftovers() { local l; sleep 0.3; l=$(leftovers); [ -z "$l" ] && ok "$1: no stub server or watchdog left" || bad "$1: left running: $l"; }
no_unbound() { ! grep -q 'unbound variable' "$LOG" && ok "$1: no unbound variable" || bad "$1: $(grep 'unbound variable' "$LOG")"; }

# --- try 1 hangs, try 2 starts: the hung server is killed and reaped within seconds (#241: it was never signalled, and
# the bare `wait` for it hung the session until CI's timeout).
session hang-then-ok hang ok
grep -q 'did not start on :[0-9]* within 2s (try 1/3): still running, killed' "$LOG" && ok "hang-then-ok: try 1 given up after its 2s" || bad "hang-then-ok: try 1 not reported"
grep -q 'display backend: xvfb, private display :[0-9]*' "$LOG" && ok "hang-then-ok: try 2 started the display" || bad "hang-then-ok: no display started"
[ "$RC" != 124 ] && [ "$SECS" -lt 25 ] && ok "hang-then-ok: the session went on (${SECS}s, exit $RC)" || bad "hang-then-ok: hung (${SECS}s, exit $RC)"
[ "$(wc -l <"$D/pids")" = 2 ] && ok "hang-then-ok: two servers forked" || bad "hang-then-ok: $(wc -l <"$D/pids") servers forked"
no_leftovers hang-then-ok
no_unbound hang-then-ok

# --- every try fails at once: exit 6 with a verdict, TAKX not started, no fallback to the owner's display.
rm -f "$WORK/takx-ran"
session fail-3 fail fail fail
expect_rc "fail-3" "$RC" 6
grep -q '^takx-session: DISPLAY-LOST (exit 6)' "$LOG" && ok "fail-3: verdict DISPLAY-LOST on the summary line" || bad "fail-3: no verdict line"
grep -q 'private display: xvfb did not start in 3 tries' "$LOG" && grep -q 'TAKX is not started (exit 6)' "$LOG" && ok "fail-3: the reason is logged" || bad "fail-3: no reason logged"
[ "$(grep -c 'did not start on :[0-9]* within 2s (try [123]/3): exited; stub Xvfb: failing try' "$LOG")" = 3 ] && ok "fail-3: each try logged with the server's output" || bad "fail-3: tries not logged"
! grep -q 'NO PRIVATE DISPLAY' "$LOG" && [ ! -e "$WORK/takx-ran" ] && ok "fail-3: no fallback to the owner's display, TAKX not started" || bad "fail-3: fell back or started TAKX"
no_leftovers fail-3

# --- every try hangs: bounded by 3 tries of TAKX_DISPLAY_START_WAIT (plus killing each), then exit 6.
session hang-3 hang hang hang
expect_rc "hang-3" "$RC" 6
[ "$SECS" -lt 25 ] && ok "hang-3: given up in ${SECS}s (3 tries of 2s)" || bad "hang-3: took ${SECS}s"
[ "$(wc -l <"$D/pids")" = 3 ] && ok "hang-3: three tries" || bad "hang-3: $(wc -l <"$D/pids") tries"
no_leftovers hang-3
no_unbound hang-3

# --- the session cap covers the display stage: a cap shorter than one try ends the stage at the cap (exit 2).
session cap hang hang hang -- TAKX_SESSION_CAP=3 TAKX_DISPLAY_START_WAIT=15
expect_rc "cap" "$RC" 2
grep -q 'session cap (3s) hit while starting the private display' "$LOG" && ok "cap: the cap hit is logged in the display stage" || bad "cap: no cap message"
[ "$SECS" -lt 15 ] && ok "cap: ended in ${SECS}s, not after a 15s try" || bad "cap: took ${SECS}s"
no_leftovers cap

# --- SIGTERM while a try waits, with DISPLAY unset (CI's case): cleanup stops the half-started server and the
# watchdog, exits 130, and doesn't trip on the unset DISPLAY (#241: `DISPLAY: unbound variable`, the server orphaned).
D=$WORK/sigterm LOG=$WORK/sigterm/console
mkdir -p "$D"; printf 'hang\n' >"$D/behaviour"
env STUB_DIR="$D" TAKX_STATE_DIR="$D/state" TAKX_SESSION_ROOT="$D/sessions" TAKX_SLOTS_DIR="$D/slots" TAKX_DISPLAY_START_WAIT=30 \
  timeout -k 5 60 "$SESSION" --isolated --jar "$WORK/a.jar" --app a.b/C --expect c --out "$D/out" >"$LOG" 2>&1 &
SPID=$!; OWN+=("$SPID")
for _ in $(seq 100); do [ -s "$D/pids" ] && break; sleep 0.1; done
sleep 0.5
# The session script is timeout's child; signal it by pid, as CI's outer timeout did.
SCRIPT_PID=$(pgrep -P "$SPID" -f -- "$SESSION" | head -n1)
[ -n "$SCRIPT_PID" ] && kill -TERM "$SCRIPT_PID"
wait "$SPID"; RC=$?
expect_rc "sigterm" "$RC" 130
grep -q "interrupted by SIGTERM during stage 'private display'" "$LOG" && ok "sigterm: interrupted in the display stage" || bad "sigterm: not interrupted there"
grep -q '^takx-session: INTERRUPTED (exit 130)' "$LOG" && ok "sigterm: cleanup ran to the summary line" || bad "sigterm: no summary line"
no_unbound sigterm
no_leftovers sigterm

# --- DISPLAY unset with no Xvfb (#253): no private display can start (Xephyr needs a host display) and the owner's
# display isn't looked for, so the session refuses with exit 6 and a clear message, before TAKX or a server starts,
# instead of falling back to `real` and crashing on `DISPLAY: unbound variable`. PATH is a copy of the system's
# without any real Xvfb or Xephyr, plus only the stubs a case asks for; the Xephyr stub records any start.
mkdir -p "$WORK/sysbin" "$WORK/xephyr-only" "$WORK/both"
IFS=: read -r -a path_dirs <<<"$PATH"
for dir in "${path_dirs[@]}"; do
  [ -d "$dir" ] && [ "$dir" != "$WORK/bin" ] || continue
  for f in "$dir"/*; do
    b=${f##*/}
    case $b in Xvfb|Xephyr) continue ;; esac
    [ -x "$f" ] && [ ! -e "$WORK/sysbin/$b" ] && ln -s "$f" "$WORK/sysbin/$b"
  done
done
for f in xauth xdpyinfo; do ln -sf "$WORK/bin/$f" "$WORK/sysbin/$f"; done
printf '#!/bin/sh\necho "$$" >>"$STUB_DIR/xephyr-ran"\nexit 1\n' >"$WORK/xephyr-only/Xephyr"
chmod +x "$WORK/xephyr-only/Xephyr"
cp "$WORK/xephyr-only/Xephyr" "$WORK/bin/Xvfb" "$WORK/both/"
# no_display NAME MODE PATH WANT: the refusal for TAKX_SESSION_DISPLAY=MODE with only PATH's backends; WANT is a
# fragment of the reason the log must give.
no_display() {
  rm -f "$WORK/takx-ran"
  session "$1" -- TAKX_SESSION_DISPLAY="$2" PATH="$3"
  expect_rc "$1" "$RC" 6
  no_unbound "$1"
  grep -q "NO DISPLAY: no private display and DISPLAY is not set ($4" "$LOG" && grep -q 'sudo apt install xvfb' "$LOG" &&
    grep -q 'set DISPLAY to the owner' "$LOG" && ok "$1: the refusal says to install Xvfb or set DISPLAY" || bad "$1: no clear refusal"
  grep -q '^takx-session: DISPLAY-LOST (exit 6)' "$LOG" && ok "$1: summary line exit 6" || bad "$1: no summary line"
  ! grep -q 'NO PRIVATE DISPLAY' "$LOG" && [ ! -e "$WORK/takx-ran" ] && [ ! -e "$D/xephyr-ran" ] && [ ! -e "$D/pids" ] &&
    ok "$1: no fallback to a display, no X server or TAKX started" || bad "$1: fell back or started something"
  [ "$SECS" -lt 30 ] && ok "$1: refused in ${SECS}s" || bad "$1: took ${SECS}s"
  no_leftovers "$1"
}
no_display no-display-xephyr-only auto "$WORK/xephyr-only:$WORK/sysbin" "Xvfb is not on PATH, and Xephyr is installed but needs a host display)"
no_display no-display-none auto "$WORK/sysbin" "Xvfb is not on PATH)"
no_display no-display-mode-xephyr xephyr "$WORK/xephyr-only:$WORK/sysbin" "TAKX_SESSION_DISPLAY=xephyr, and Xephyr needs a host display)"
no_display no-display-mode-real real "$WORK/sysbin" "TAKX_SESSION_DISPLAY=real)"
# Unchanged: with Xvfb installed, DISPLAY unset is fine (Xvfb needs no host); Xephyr is never tried.
session no-display-xvfb ok -- TAKX_SESSION_DISPLAY=auto PATH="$WORK/both:$WORK/sysbin"
grep -q 'display backend: xvfb, private display :[0-9]*' "$LOG" && [ ! -e "$D/xephyr-ran" ] && ok "no-display-xvfb: Xvfb used, Xephyr not tried" || bad "no-display-xvfb: Xvfb not used"
! grep -q 'NO DISPLAY' "$LOG" && ok "no-display-xvfb: no refusal" || bad "no-display-xvfb: refused"
no_unbound no-display-xvfb
no_leftovers no-display-xvfb

# --- identity before every signal: proc_signal reaches this script's own child whatever its command line (a server
# mid-exec), and never a process that isn't its child unless its start time and command line both match.
load() { local f; for f in "$@"; do eval "$(awk -v f="$f" '$0 ~ "^" f "\\(\\) \\{" {p = 1; if ($0 ~ /; }$/) {print; exit}} p {print} p && /^}/ {exit}' "$SESSION")"; done; }
warn() { :; }
load proc_start proc_cmd proc_matches proc_state proc_ppid proc_running proc_ours proc_is proc_signal proc_reap
sleep 30 & child=$!; OWN+=("$child")
child_start=$(proc_start "$child")
proc_signal TERM "$child" "$child_start" "Xvfb :100" && proc_reap "$child" "$child_start" 20 && [ ! -d "/proc/$child" ] &&
  ok "identity: own child signalled and reaped despite another command line" || bad "identity: own child not stopped"
(setsid sleep 30 </dev/null >/dev/null 2>&1 & echo $! >"$WORK/stranger") ; stranger=$(cat "$WORK/stranger"); OWN+=("$stranger")
for _ in $(seq 20); do [ "$(proc_cmd "$stranger")" = "sleep 30" ] && break; sleep 0.05; done
st=$(proc_start "$stranger")
! proc_signal TERM "$stranger" "$st" "Xvfb :100" && [ -d "/proc/$stranger" ] && ok "identity: not this script's child, other command line: not signalled" || bad "identity: stranger signalled"
! proc_signal TERM "$stranger" "$((st + 1))" "sleep 30" && [ -d "/proc/$stranger" ] && ok "identity: other start time: not signalled" || bad "identity: wrong start time signalled"
proc_signal TERM "$stranger" "$st" "sleep 30" && ok "identity: start time and command line match: signalled" || bad "identity: exact match not signalled"
# display_procs with DISPLAY unset (#253, its `DISPLAY: unbound variable`): no shell is "on" no display. pgrep is
# stubbed to name this shell, so the loop body runs without a desktop.
(
  set -u; unset DISPLAY
  pgrep() { echo "$$"; }
  load display_procs
  out=$(display_procs) && [ -z "$out" ]
) 2>"$WORK/procs.err" && ! grep -q unbound "$WORK/procs.err" && ok "display_procs: DISPLAY unset gives no processes, no error" ||
  bad "display_procs: $(cat "$WORK/procs.err")"
# A bounded reap: a child that doesn't exit isn't waited for past the limit.
sleep 30 & child=$!; OWN+=("$child"); t0=$SECONDS
! proc_reap "$child" "$(proc_start "$child")" 10 && [ $((SECONDS - t0)) -le 3 ] && ok "proc_reap: gives up on a running child within its limit" || bad "proc_reap: waited on a running child"

[ "$(ls -A)" = "$CWD_BEFORE" ] && [ "$(git -C "$REPO" status --porcelain 2>/dev/null)" = "$GIT_BEFORE" ] && ok "nothing created outside the temp dir" || bad "files created outside the temp dir"
echo "takx-session-display: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
