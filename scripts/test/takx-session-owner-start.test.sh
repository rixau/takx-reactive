#!/usr/bin/env bash
# Tests for how scripts/takx-session.sh starts the owner's TAKX (#233), with no TAKX: every start of the owner's TAKX
# (the restart after a classic session, --hold, a waiter giving up) goes through launch_takx owner, which starts it in a
# systemd user unit of its own (systemd-run --user), outside the session's process tree and cgroup, with the owner's
# DISPLAY and XAUTHORITY; where systemd-run can't be used it falls back to setsid and warns. A stub systemd-run on PATH
# and a fake TAKX stand in for the real ones. If a real `systemd-run --user` works here, one more case starts the fake
# TAKX in a real transient unit and checks its cgroup (skipped otherwise, e.g. in CI without a user bus).
#
#   scripts/test/takx-session-owner-start.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SESSION="$REPO/scripts/takx-session.sh"
WORK=$(mktemp -d)
REAL_UNITS=()
# Only processes whose command line is the fake TAKX in $WORK are ever signalled.
ours() { local p; for p in $(pgrep -u "$(id -u)" -f -- "$WORK/takx/jre/bin/java"); do grep -qaF -- "$WORK/" "/proc/$p/cmdline" 2>/dev/null && echo "$p"; done; }
cleanup() {
  local u p
  for u in "${REAL_UNITS[@]+"${REAL_UNITS[@]}"}"; do timeout 20 systemctl --user stop "$u" 2>/dev/null; done
  for p in $(ours); do kill "$p" 2>/dev/null; done
  rm -rf "$WORK"
}
trap cleanup EXIT

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$WORK/log" 2>/dev/null | tail -8; }

# The fake TAKX: a launcher that records what it was started with (environment, session, cgroup, parent), then runs as a
# long-lived process whose argv[0] is <home>/jre/bin/java, so takx_pids (below) finds it.
mkdir -p "$WORK/takx/jre/bin" "$WORK/state" "$WORK/bin"
cat >"$WORK/takx/TAKX" <<'EOF'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
{
  echo "cwd=$PWD"
  echo "DISPLAY=${DISPLAY-<unset>}"
  echo "XAUTHORITY=${XAUTHORITY-<unset>}"
  echo "TAKX_SESSION_DIR=${TAKX_SESSION_DIR-<unset>}"
  echo "NOT_FOR_TAKX=${NOT_FOR_TAKX-<unset>}"
  echo "sid=$(ps -o sid= -p $$ | tr -d ' ')"
  echo "cgroup=$(cut -d: -f3 /proc/$$/cgroup | tail -n1)"
} >"$D/started.$$"
exec -a "$D/jre/bin/java" sleep 300
EOF
chmod +x "$WORK/takx/TAKX"

# The stub systemd-run: records its arguments, then runs the command as a unit would: detached, in the working
# directory, with only the -E variables. Modes (files in its dir): fail (no bus: exit 1 at once, nothing runs), hang
# (the start reaches the manager, which runs it 3 s later, while this client hangs past any timeout), fail-late (exit 1
# at once, but the unit runs 2 s later anyway).
cat >"$WORK/bin/systemd-run" <<'STUB'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
printf '%s\n' "$@" >"$D/argv"
if [ -f "$D/fail" ]; then echo "Failed to connect to bus: No medium found" >&2; exit 1; fi
envs=(PATH=/usr/bin:/bin) wd=/
while [ $# -gt 0 ]; do
  case $1 in
    --) shift; break ;;
    -E) envs+=("$2"); shift 2 ;;
    -p) shift 2 ;;
    --working-directory=*) wd=${1#*=}; shift ;;
    *) shift ;;
  esac
done
delay=0; [ -f "$D/hang" ] && delay=3; [ -f "$D/fail-late" ] && delay=2
# Its own session, so a timeout that kills this client's process group doesn't reach the "unit".
setsid bash -c 'sleep "$1"; cd "$2" && shift 2 && exec env -i "$@"' unit "$delay" "$wd" "${envs[@]}" "$@" </dev/null >/dev/null 2>&1 &
[ -f "$D/hang" ] && sleep 30
if [ -f "$D/fail-late" ]; then echo "Job failed: connection reset" >&2; exit 1; fi
exit 0
STUB
chmod +x "$WORK/bin/systemd-run"
# The stub systemctl (first on PATH only where a case says so): prints $WORK/ctl/state (a LoadState), fails like a
# missing user bus with $WORK/ctl/rc, or hangs with $WORK/ctl/hang. Records its calls.
mkdir -p "$WORK/ctl"
cat >"$WORK/ctl/systemctl" <<'STUB'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
echo "$*" >>"$D/calls"
[ -f "$D/hang" ] && sleep 30
[ -f "$D/state" ] && cat "$D/state"
[ -f "$D/rc" ] && { echo "Failed to connect to bus: No medium found" >&2; exit "$(cat "$D/rc")"; }
exit 0
STUB
chmod +x "$WORK/ctl/systemctl"

# --- the script's functions, loaded on their own (as in takx-session-isolated.test.sh)
load() { local f; for f in "$@"; do eval "$(awk -v f="$f" '$0 ~ "^" f "\\(\\) \\{" {p = 1; if ($0 ~ /; }$/) {print; exit}} p {print} p && /^}/ {exit}' "$SESSION")"; done; }
load now owner_display_env record_takx launch_takx owner_takx_spawn owner_unit_state
SYSTEMD_RUN_TIMEOUT=20
log() { echo "$*" >>"$WORK/log"; }
warn() { log "WARNING: $*"; }
# Everything launch_takx owner checks first passes here: a display that answers, no unfinished hand-over, plugins/ as
# before the session (#244; takx-session-owner-plugins.test.sh covers that). takx_pids finds the fake TAKX only.
display_state() { echo yes; }
handover_recover() { return 0; }
owner_plugins_ready() { return 0; }
takx_pids() { ours | head -n1; }
TAKX_HOME=$WORK/takx STATE_DIR=$WORK/state ISOLATED=0 TAKX_PID=""
# The owner's display, as the script records it at its start; the session's own (private) display is set now.
OWNER_DISPLAY=:0 OWNER_XAUTH_SET=1 OWNER_XAUTH=$WORK/owner.xauth
export DISPLAY=:105 XAUTHORITY=$WORK/private.xauth TAKX_SESSION_DIR=$WORK/session NOT_FOR_TAKX=1
unset GDK_SCALE GDK_DPI_SCALE

started_file() { ls "$WORK/takx"/started.* 2>/dev/null | head -n1; }
field() { local f; f=$(started_file); [ -n "$f" ] && sed -n "s/^$1=//p" "$f"; }
stop_fake() { local p; for p in $(ours); do kill "$p" 2>/dev/null; done; for _ in $(seq 50); do [ -z "$(ours)" ] && break; sleep 0.1; done; rm -f "$WORK/takx"/started.*; }

# --- 1. systemd-run works: the owner's TAKX starts through it, in a unit of its own, with the owner's display only
: >"$WORK/log"
SYSTEMD_RUN=$WORK/bin/systemd-run
if launch_takx owner; then ok "launch_takx owner started TAKX"; else bad "launch_takx owner failed"; fi
for _ in $(seq 50); do [ -n "$(started_file)" ] && break; sleep 0.1; done
A=(); [ -f "$WORK/bin/argv" ] && mapfile -t A <"$WORK/bin/argv"
[ "${A[0]-} ${A[1]-} ${A[2]-}" = "--user --collect --quiet" ] && ok "systemd-run --user --collect" || bad "systemd-run arguments: ${A[*]-}"
unit=$(printf '%s\n' "${A[@]+"${A[@]}"}" | sed -n 's/^--unit=//p')
[[ $unit =~ ^takx-owner-[0-9]{8}T[0-9]{6}Z-[0-9]+$ ]] && ok "unit named takx-owner-<UTC time>-<pid>: $unit" || bad "unit name: $unit"
printf '%s\n' "${A[@]+"${A[@]}"}" | grep -qxF -- "--working-directory=$WORK/takx" && ok "working directory is the install" || bad "working directory"
printf '%s\n' "${A[@]+"${A[@]}"}" | grep -qxF -- "DISPLAY=:0" && printf '%s\n' "${A[@]+"${A[@]}"}" | grep -qxF -- "XAUTHORITY=$WORK/owner.xauth" &&
  ok "-E DISPLAY and XAUTHORITY are the owner's, not the session's private display" || bad "display variables: ${A[*]-}"
[ "$(printf '%s\n' "${A[@]+"${A[@]}"}" | grep -c -- '^-E$')" = 2 ] && ok "nothing but DISPLAY and XAUTHORITY is passed" || bad "extra -E variables: ${A[*]-}"
[ ${#A[@]} -ge 2 ] && [ "${A[-2]} ${A[-1]}" = "-- $WORK/takx/TAKX" ] && ok "runs the install's launcher with no arguments" || bad "command: ${A[*]-}"
[ "$(field DISPLAY)" = ":0" ] && [ "$(field TAKX_SESSION_DIR)" = "<unset>" ] && [ "$(field NOT_FOR_TAKX)" = "<unset>" ] &&
  ok "the TAKX got the owner's DISPLAY and none of the session's variables" || bad "TAKX environment: $(cat "$(started_file)" 2>/dev/null)"
pid=$(ours | head -n1)
[ -n "$pid" ] && [ "$(cut -d' ' -f1 "$WORK/state/takx")" = "$pid" ] && [ "$(cut -d' ' -f2 "$WORK/state/takx")" = owner ] &&
  ok "the new pid is recorded as the owner's ($WORK/state/takx: $(cat "$WORK/state/takx"))" || bad "state/takx: $(cat "$WORK/state/takx" 2>/dev/null), pid $pid"
[ "$OWNER_START" = "$unit.service" ] && ok "OWNER_START names the unit (summary.json ownerStart)" || bad "OWNER_START=$OWNER_START"
grep -q "TAKX started (pid $pid, owner, $unit.service)" "$WORK/log" && ! grep -q WARNING "$WORK/log" && ok "logged with the unit, no warning" || bad "log"
stop_fake

# --- 2. systemd-run fails (no user bus): a warning, then the setsid fallback, as before
: >"$WORK/log"; touch "$WORK/bin/fail"; echo 1 >"$WORK/ctl/rc"
TAKX_PID=""
if PATH=$WORK/ctl:$PATH launch_takx owner; then ok "fallback: launch_takx owner started TAKX"; else bad "fallback: launch_takx owner failed"; fi
for _ in $(seq 50); do [ -n "$(started_file)" ] && break; sleep 0.1; done
[ -f "$WORK/bin/argv" ] && grep -qxF -- --user "$WORK/bin/argv" && ok "fallback: systemd-run was tried first" || bad "fallback: systemd-run not tried"
grep -q "WARNING: systemd-run --user could not start the owner's TAKX in a unit of its own (exit 1: Failed to connect to bus: No medium found). Falling back to setsid" "$WORK/log" &&
  ok "fallback: warned, with systemd-run's error" || bad "fallback: no warning"
[ "$OWNER_START" = setsid ] && grep -q "owner, setsid)" "$WORK/log" && ok "fallback: OWNER_START=setsid" || bad "fallback: OWNER_START=$OWNER_START"
[ "$(field DISPLAY)" = ":0" ] && [ "$(field XAUTHORITY)" = "$WORK/owner.xauth" ] && [ "$(field TAKX_SESSION_DIR)" = "<unset>" ] &&
  ok "fallback: the owner's display, the session's variables removed" || bad "fallback environment: $(cat "$(started_file)" 2>/dev/null)"
[ "$(field sid)" = "$(ours | head -n1)" ] && ok "fallback: in a session of its own (setsid)" || bad "fallback: sid $(field sid)"
[ "$(ours | wc -l)" = 1 ] && [ "$(cut -d' ' -f2 "$WORK/state/takx")" = owner ] && ok "fallback: one TAKX, recorded as the owner's" || bad "fallback: $(ours | wc -l) TAKX"
grep -q 'show -p LoadState --value takx-owner-' "$WORK/ctl/calls" 2>/dev/null && ok "fallback: the unit was looked up first (no bus)" || bad "fallback: the unit was not looked up"
stop_fake; rm -f "$WORK/bin/fail" "$WORK/bin/argv" "$WORK/ctl/rc" "$WORK/ctl/calls"

# --- 2b. #233 review: systemd-run hangs past its timeout while the manager runs the unit late. Never a second TAKX.
: >"$WORK/log"; touch "$WORK/bin/hang"; TAKX_PID=""
SYSTEMD_RUN_TIMEOUT=1 launch_takx owner; rc=$?
sleep 3 # past the late start: a fallback's second TAKX would be up by now
[ "$rc" = 0 ] && [ "$(ours | wc -l)" = 1 ] && [ "$(ls "$WORK/takx"/started.* 2>/dev/null | wc -l)" = 1 ] &&
  ok "systemd-run timed out, the unit started late: exactly one TAKX" || bad "timeout: rc $rc, $(ours | wc -l) TAKX"
grep -q "WARNING: systemd-run did not answer within 1s (exit 124). The unit takx-owner-.* may still start, so no other start is tried" "$WORK/log" &&
  ! grep -q "Falling back" "$WORK/log" && [[ $OWNER_START == takx-owner-*.service ]] && ok "timeout: warned, no fallback, OWNER_START is the unit" || bad "timeout: OWNER_START=$OWNER_START"
[ "$(field TAKX_SESSION_DIR)" = "<unset>" ] && [ "$(cut -d' ' -f1 "$WORK/state/takx")" = "$(ours | head -n1)" ] && ok "timeout: the unit's TAKX is the one recorded" || bad "timeout: recorded $(cat "$WORK/state/takx")"
stop_fake; rm -f "$WORK/bin/hang" "$WORK/bin/argv"

# --- 2c. systemd-run fails at once, but the unit exists (loaded) and runs late: no fallback, one TAKX
: >"$WORK/log"; touch "$WORK/bin/fail-late"; echo loaded >"$WORK/ctl/state"; TAKX_PID=""
PATH=$WORK/ctl:$PATH launch_takx owner; rc=$?
sleep 2
[ "$rc" = 0 ] && [ "$(ours | wc -l)" = 1 ] && grep -q "but the unit takx-owner-.* is loaded; no other start is tried" "$WORK/log" && ! grep -q "Falling back" "$WORK/log" &&
  ok "failed, but the unit is loaded: no fallback, exactly one TAKX" || bad "loaded unit: rc $rc, $(ours | wc -l) TAKX"
stop_fake; rm -f "$WORK/ctl/state" "$WORK/ctl/calls"

# --- 2d. systemd-run fails at once and systemctl doesn't answer either: ambiguous, so no fallback
: >"$WORK/log"; touch "$WORK/ctl/hang"; TAKX_PID=""
PATH=$WORK/ctl:$PATH launch_takx owner; rc=$?
sleep 2
[ "$rc" = 0 ] && [ "$(ours | wc -l)" = 1 ] && grep -q "could not be looked up (systemctl timed out); no other start is tried" "$WORK/log" && ! grep -q "Falling back" "$WORK/log" &&
  ok "failed and systemctl timed out: no fallback, exactly one TAKX" || bad "systemctl timeout: rc $rc, $(ours | wc -l) TAKX"
stop_fake; rm -f "$WORK/bin/fail-late" "$WORK/ctl/hang" "$WORK/ctl/calls" "$WORK/bin/argv"

# --- 2e. systemd-run fails at once and the manager has no such unit (not-found): the fallback
: >"$WORK/log"; touch "$WORK/bin/fail"; echo not-found >"$WORK/ctl/state"; TAKX_PID=""
PATH=$WORK/ctl:$PATH launch_takx owner && [ "$OWNER_START" = setsid ] && [ "$(ours | wc -l)" = 1 ] && grep -q "Falling back to setsid" "$WORK/log" &&
  ok "failed and the unit is not-found: warned, setsid, one TAKX" || bad "not-found: OWNER_START=$OWNER_START"
stop_fake; rm -f "$WORK/bin/fail" "$WORK/ctl/state" "$WORK/ctl/calls" "$WORK/bin/argv"

# --- 3. no systemd-run at all, or TAKX_SYSTEMD_RUN=off: warned, the fallback
: >"$WORK/log"; TAKX_PID=""
SYSTEMD_RUN=$WORK/bin/no-such-systemd-run
launch_takx owner && [ "$OWNER_START" = setsid ] && grep -q "WARNING: systemd-run is not available (no $WORK/bin/no-such-systemd-run). Falling back to setsid" "$WORK/log" &&
  ok "no systemd-run: warned, setsid" || bad "no systemd-run: OWNER_START=$OWNER_START"
stop_fake
: >"$WORK/log"; TAKX_PID=""
SYSTEMD_RUN=off
launch_takx owner && [ "$OWNER_START" = setsid ] && [ ! -f "$WORK/bin/argv" ] && grep -q "WARNING: systemd-run is not available (TAKX_SYSTEMD_RUN=off)" "$WORK/log" &&
  ok "TAKX_SYSTEMD_RUN=off: not tried, warned, setsid" || bad "TAKX_SYSTEMD_RUN=off"
stop_fake

# --- 3b. the display's scale (#155) goes with the display, if the caller has one
: >"$WORK/log"; TAKX_PID=""
SYSTEMD_RUN=$WORK/bin/systemd-run
GDK_SCALE=2 launch_takx owner && grep -qxF GDK_SCALE=2 "$WORK/bin/argv" && ! grep -q '^GDK_DPI_SCALE=' "$WORK/bin/argv" &&
  ok "GDK_SCALE passed when set" || bad "GDK_SCALE: $(tr '\n' ' ' <"$WORK/bin/argv")"
stop_fake; rm -f "$WORK/bin/argv"

# --- 4. a session's own TAKX never goes through systemd-run (its cleanup must stay able to stop it with the session)
: >"$WORK/log"; TAKX_PID=""
SYSTEMD_RUN=$WORK/bin/systemd-run OUT=$WORK/out RESULTS_DIR=$WORK/out/results DATA_DIR=$WORK/out/data CHECKS=all RUN=1 RUNS=1 ATTEMPT=1 DEADLINE=0 HOOK_DIR=""
mkdir -p "$OUT"
launch_takx session && [ ! -f "$WORK/bin/argv" ] && ok "a session's TAKX is started directly, not in a unit" || bad "session start used systemd-run"
stop_fake

# --- 5. every start of TAKX in the script is in launch_takx (session) or owner_takx_spawn (owner), and every path that
# restarts the owner's TAKX (classic cleanup, --hold, a waiter giving up) calls launch_takx owner.
body() { awk -v f="$1" '$0 ~ "^" f "\\(\\) \\{" {p = 1} p {print} p && /^}/ {exit}' "$SESSION"; }
all=$(grep -c -- '\./TAKX\b\|-- "\$TAKX_HOME/TAKX"' "$SESSION")
inside=$(( $(body launch_takx | grep -c -- '\./TAKX\b\|-- "\$TAKX_HOME/TAKX"') + $(body owner_takx_spawn | grep -c -- '\./TAKX\b\|-- "\$TAKX_HOME/TAKX"') ))
[ "$all" = "$inside" ] && ok "every TAKX start in the script is in launch_takx/owner_takx_spawn ($all)" || bad "TAKX started outside them: $all vs $inside"
[ "$(body launch_takx | grep -c 'owner_takx_spawn')" = 1 ] && ! body launch_takx | grep -q 'setsid ./TAKX </dev/null >/dev/null' &&
  ok "launch_takx owner starts only through owner_takx_spawn" || bad "launch_takx owner branch"
[ "$(grep -c 'launch_takx owner' "$SESSION")" -ge 3 ] && body cleanup | grep -q 'launch_takx owner' && body waiter_give_up | grep -q 'launch_takx owner' &&
  grep -q 'STAGE=start; launch_takx owner' "$SESSION" && ok "cleanup, waiter_give_up and --hold restart the owner's TAKX through launch_takx owner" || bad "an owner start path bypasses launch_takx"

# --- 6. a real systemd-run --user, if it works here: the fake TAKX runs in its own unit's cgroup, not this one's
if command -v systemd-run >/dev/null 2>&1 && timeout 20 systemd-run --user --quiet --collect --wait true >/dev/null 2>&1; then
  : >"$WORK/log"; TAKX_PID=""
  SYSTEMD_RUN=systemd-run
  if launch_takx owner; then
    REAL_UNITS+=("$OWNER_START")
    for _ in $(seq 50); do [ -n "$(started_file)" ] && break; sleep 0.1; done
    cg=$(field cgroup); mine=$(cut -d: -f3 /proc/$$/cgroup | tail -n1)
    [[ $cg == */"$OWNER_START" ]] && [ "$cg" != "$mine" ] && ok "real systemd-run: TAKX in its own unit's cgroup ($cg), not the caller's ($mine)" || bad "real systemd-run: cgroup $cg, caller $mine"
    [ "$(field DISPLAY)" = ":0" ] && [ "$(field NOT_FOR_TAKX)" = "<unset>" ] && [ "$(field cwd)" = "$WORK/takx" ] && ok "real systemd-run: owner's DISPLAY, nothing else of the caller's, cwd the install" || bad "real systemd-run environment: $(cat "$(started_file)")"
    pp=$(awk '/^PPid:/ {print $2}' "/proc/$(ours | head -n1)/status")
    [ "$pp" != "$$" ] && ! [[ $(cut -d: -f3 "/proc/$pp/cgroup" 2>/dev/null) == "$mine" ]] && ok "real systemd-run: its parent is the user manager, not this shell" || bad "real systemd-run: parent $pp"
    timeout 20 systemctl --user stop "$OWNER_START" 2>/dev/null
    for _ in $(seq 50); do [ -z "$(ours)" ] && break; sleep 0.1; done
    [ -z "$(ours)" ] && ok "real systemd-run: stopping the unit stops it" || bad "real systemd-run: still running"
  else
    bad "real systemd-run: launch_takx owner failed"
  fi
else
  echo "skip a real systemd-run --user (not usable here)"
fi

echo "takx-session-owner-start: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
