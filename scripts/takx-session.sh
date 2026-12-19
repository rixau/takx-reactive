#!/usr/bin/env bash
# shellcheck disable=SC2329 # cleanup/summary/... run from traps, which shellcheck cannot see
# takx-session.sh: the only way agents (and tests) touch the TAKX install on this machine.
#
# One session = take the lock, stop TAKX, record /opt/TAKX/plugins and set the owner's own jars aside, so plugins/ is
# the committed baseline plus the jars under test, start TAKX on a fresh, throw-away ProjectData with the named app
# plugins auto-started (no clicking), run an optional test command, wait for the plugins' headless results JSON,
# collect logs, then stop TAKX, put plugins/ back exactly as it was (#244) and restart the owner's TAKX if it was
# running. With --runs N, TAKX is stopped cleanly and started again N-1 times on the same throw-away ProjectData, inside the same lock and cap.
# With --hand-over 'COMMAND' (#78) the session doesn't start TAKX itself: COMMAND (the CLI under test) gets the
# install and a throw-away ProjectData, and the session puts plugins/, the install and the owner's ProjectData back
# afterwards and checks the owner's ProjectData is byte-identical.
# With --isolated (#150) the session takes one of a few slots instead of the lock and runs its own copy of the install,
# with its own plugins/, home, tmpdir, ProjectData and display, beside the owner's TAKX, which it never stops or touches.
#
# Usage, options, exit codes and the results channel: scripts/README.md (or --help).
set -uo pipefail

readonly EXIT_PASS=0 EXIT_FAIL=1 EXIT_NO_RESULTS=2 EXIT_START=3 EXIT_LOCK=4 EXIT_ENV=5 EXIT_DISPLAY=6 EXIT_USAGE=64
readonly EXIT_INTERRUPTED=130

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
readonly SCRIPT_DIR
TAKX_HOME=${TAKX_HOME:-/opt/TAKX}
# The install the owner runs. A classic session runs it (TAKX_HOME = SRC_HOME); an isolated one only reads it, to copy
# it, and runs the copy (TAKX_HOME then points at the copy).
SRC_HOME=$TAKX_HOME
PLUGINS_DIR=$TAKX_HOME/plugins
BASELINE=${TAKX_BASELINE:-$SCRIPT_DIR/takx-baseline.txt}
LOCK_FILE=${TAKX_LOCK_FILE:-/tmp/takx-reactive.lock}
STATE_DIR=${TAKX_STATE_DIR:-/tmp/takx-reactive.state}
# The classic sessions' state dir. An isolated session's STATE_DIR is its slot's own; it only reads this one.
CLASSIC_STATE_DIR=$STATE_DIR
SESSION_ROOT=${TAKX_SESSION_ROOT:-/tmp/takx-reactive-sessions}
QUARANTINE_DIR=${TAKX_QUARANTINE_DIR:-$HOME/.local/state/takx-reactive/quarantine}
# What must survive a reboot (/tmp is emptied at boot and aged after 30 days, #244 review): the record of the owner's
# plugins/ and the list of jars under test a classic session installed. On disk, next to the quarantine.
OWNER_STATE_DIR=${TAKX_OWNER_STATE_DIR:-$HOME/.local/state/takx-reactive}
INSTALLED=$OWNER_STATE_DIR/installed
# While a classic session has the owner's plugins set aside, it touches $OWNER_PLUGINS/heartbeat every this many seconds
# (#249), so a recovery can tell a jar the killed session's --cmd dropped from one the owner added after the kill.
HEARTBEAT_SECS=${TAKX_HEARTBEAT_SECS:-5}
# ... and a jar is the owner's only if it changed more than 2 intervals plus this many seconds after the last heartbeat
# (#251 review): under the memory pressure that likely caused the SIGKILL, the heartbeat itself can stall for a while
# before the kill. A late owner's jar is only quarantined (warned, recoverable); a --cmd's jar kept would be loaded.
HEARTBEAT_MARGIN=${TAKX_HEARTBEAT_MARGIN:-60}
SPIKE_HOME=${TAKX_SPIKE_HOME:-$HOME/dev/takx-spike-atak-reactive}
readonly SPIKE_JAR=plugin.reactspike-0.1.0.jar
# A JVM whose command line runs TAKX's main class (TAKX's launcher execs java, so this is the TAKX process).
readonly TAKX_PATTERN='^[^ ]*/java .*install4j\.org\.jboss\.modules\.Main_TAKX'

# Options
LOCK_WAIT=${TAKX_LOCK_WAIT:-1800}
CAP=${TAKX_SESSION_CAP:-600}
STOP_TIMEOUT=30
START_TIMEOUT=${TAKX_START_TIMEOUT:-180}
READY_RE='Loaded core services'
CHECKS=all
APP_MODE=start
CMD=""
OUT=""
HOLD=0
KEEP_DATA=0
RESTORE=auto
RUNS=1
HANDOVER_CMD=""
HANDOVER_GIVEN=0
# Hand-over (#78): where the owner's ProjectData, plugins/ and the install's file list are snapshotted while a
# hand-over command runs (one at a time: the lock). On disk, not /tmp: it holds a copy of the owner's data.
HANDOVER_DIR=${TAKX_HANDOVER_DIR:-$HOME/.local/state/takx-reactive/handover}
readonly MAX_RUNS=5
# Lost display (#59): how long to wait for $DISPLAY to come back, how long to watch it after a failed start
# before calling it a TAKX failure, and the least time the cap must leave for the one retry.
DISPLAY_WAIT=${TAKX_DISPLAY_WAIT:-120}
DISPLAY_SETTLE=${TAKX_DISPLAY_SETTLE:-5}
# An X server that doesn't answer at all (every probe times out) for this long after a failed run counts as lost
# (frozen or hung); a shorter stall doesn't. Review round 2 on PR #66.
DISPLAY_FROZEN=${TAKX_DISPLAY_FROZEN:-15}
RETRY_MIN=${TAKX_RETRY_MIN:-60}
# After the cap, in cleanup: how long to wait for a lost display before restarting the owner's TAKX on it.
OWNER_DISPLAY_WAIT=${TAKX_OWNER_DISPLAY_WAIT:-60}
# The private display (#126): how long each of its PRIV_TRIES tries waits for the server, within the cap (#241).
DISPLAY_START_WAIT=${TAKX_DISPLAY_START_WAIT:-15}
readonly PRIV_TRIES=3
readonly MAX_ATTEMPTS=2
# Isolated sessions (#150): a pool of SLOTS slots (flock on $SLOTS_DIR/<n>.lock) instead of the global lock. Each
# slot has its own copy of the install, home, tmpdir, display and state dir. The default of 3 comes from measurement:
# an isolated TAKX peaks at ~3.5 GB RSS with -Xmx3g, and this machine has ~13 GB available with the owner's TAKX up
# (#150).
ISOLATED=0
RESTORE_GIVEN=0
SLOTS=${TAKX_SESSION_SLOTS:-3}
SLOTS_DIR=${TAKX_SLOTS_DIR:-/tmp/takx-reactive.slots}
ISO_XMX=${TAKX_ISOLATED_XMX:-3g}
# The memory gate before every isolated TAKX start (#150): MemAvailable, less what the isolated TAKX already running
# may still grow by (ISO_PEAK less each one's current RSS), must cover a new one's peak plus ISO_HEADROOM, and memory
# pressure (PSI "some" avg10) must be under ISO_MAX_PSI percent, so the owner's TAKX is never pushed into swap. The peak
# is measured: ~3.5 GB RSS for the example's full check set with -Xmx3g.
ISO_PEAK=${TAKX_ISOLATED_PEAK_MB:-3584}
ISO_HEADROOM=${TAKX_ISOLATED_HEADROOM_MB:-1024}
ISO_MAX_PSI=${TAKX_ISOLATED_MAX_PSI:-10}
# The JVM argument every isolated TAKX carries: its slot's directory. It is how a session finds its own TAKX, and how a
# classic session (and the watchdog) tells an isolated TAKX from the owner's.
readonly ISO_MARKER='-Dtakx.reactive.isolated='
# TAKX's main class, whatever the JVM's argv[0] (an isolated TAKX's is renamed, so TAKX_PATTERN doesn't match it).
readonly TAKX_MAIN_RE='install4j\.org\.jboss\.modules\.Main_TAKX'
JARS=()
APPS=()
EXPECTS=()

usage() {
  cat <<'EOF'
Usage: scripts/takx-session.sh [options]
       scripts/takx-session.sh --hold

Session options:
  --jar PATH          Jar under test, copied into /opt/TAKX/plugins (with --isolated: the copy's) for this session (repeatable).
  --app KEY           App plugin to start without clicking, as "<family>/<type>" (repeatable).
  --app-mode MODE     start (default) or background (no Plugins panel entry).
  --expect ID         Wait for <out>/results/ID.json from a plugin (repeatable).
  --checks NAME       Check set passed to plugins as TAKX_REACTIVE_CHECKS (default: all).
  --cmd 'COMMAND'     Run COMMAND (bash -c) once TAKX is ready; its output goes to <out>/cmd.out.
  --cap SECONDS       Session cap, lock acquired to cleanup start (default 600; env TAKX_SESSION_CAP).
  --lock-wait SECONDS How long to wait for the lock (default 1800; env TAKX_LOCK_WAIT).
  --ready-pattern RE  takx.log line that means TAKX is ready (default: 'Loaded core services').
  --out DIR           Output directory (default /tmp/takx-reactive-sessions/<UTC time>-<pid>).
  --keep-data         Keep the session's throw-away ProjectData in <out>/takx-data.
  --runs N            Start TAKX N times (1-5, default 1) on the same throw-away ProjectData: after each run's
                      results arrive, TAKX is stopped cleanly (so it saves its layout and preferences) and
                      started again. Plugins see TAKX_REACTIVE_RUN=1..N; results go to <out>/results/run<k>/,
                      and every --expect must arrive in every run.
  --restore WHEN      Restart the owner's TAKX afterwards: auto (if one was running), always, never.

Hand-over (#78):
  --hand-over 'CMD'   Hand TAKX to CMD (bash -c) instead of starting it: after stopping TAKX, resetting plugins/,
                      installing the --jars and seeding a throw-away ProjectData (with the --app entries), the
                      session runs CMD with TAKX_HOME (the install) and TAKX_PROJECTDATA_DIR (the throw-away
                      -Dprojectdata.dir) set. CMD may install jars, start and stop TAKX on that ProjectData and edit
                      it; output in <out>/handover.out. Afterwards the session stops any TAKX CMD left running,
                      puts plugins/ and the install back, checks the owner's ProjectData is byte-identical (a
                      change is a failure, and is undone) and restarts the owner's TAKX. A TAKX started on any
                      other ProjectData is SIGKILLed at once and fails the session. Takes --jar, --app, --expect,
                      --checks, --cap; not --cmd or --runs. --expect is optional unless --app is given.

Isolated (#150):
  --isolated          Run beside the owner's TAKX instead of stopping it: no global lock, one of TAKX_SESSION_SLOTS
                      (default 3) slots instead; a fresh copy of the install with only the baseline plugins and the
                      --jars, its own home, java.io.tmpdir/TMPDIR, ProjectData and private display, no fixed network
                      ports. Never stops, restarts or edits the owner's TAKX, install, ProjectData or preferences. Fails
                      if its TAKX runs on anything but its own ProjectData, home and tmpdir, maps or writes a file it shares
                      with the owner, listens on a fixed port, or /tmp/jcommoncommo changes; reports the owner's side
                      (summary.json "isolated"). A memory gate before every TAKX start. Works with --runs, --cmd and
                      --hand-over (the command gets the copy as TAKX_HOME); not --hold or --restore.

Panel test hook (#150):
  Every session gives its TAKX, --cmd and --hand-over command TAKX_REACTIVE_TEST_HOOK=<dir>, a private directory (mode
  700) of the session's. Each dev runtime copy (one per plugin) opens its own panel test hook in <dir>/plugins/<plugin
  id>/ (a Unix socket and hook.json, #306); `takx-reactive hook <op>` finds them all through the variable and routes
  by plugin. A release runtime ignores it.

Hold:
  --hold              Take the lock, put back any plugins a killed session set aside, and start TAKX (the
                      owner's plugins and ProjectData) for manual use, with no cap. Ends when TAKX is closed, Enter/Ctrl-C is pressed in this
                      terminal, or the script gets SIGTERM; TAKX is left running and the lock released.

Exit codes: 0 all checks passed; 1 a check (or --cmd) failed; 2 results missing or the cap was hit;
            3 TAKX failed to start; 4 lock (or isolated slot or memory) wait timed out; 5 TAKX install not in a resettable state;
            6 the X display went away (twice, or didn't come back), or the private display didn't start; 64 usage error;
            130 interrupted (Ctrl-C / SIGTERM).
EOF
}

# ---------------------------------------------------------------------------------------------- utils

SESSION_LOG=""
log() {
  local line
  line="[takx-session $(date -u +%H:%M:%S)] $*"
  printf '%s\n' "$line" >&2
  if [ -n "$SESSION_LOG" ]; then printf '%s\n' "$line" >>"$SESSION_LOG"; fi
}
warn() { log "WARNING: $*"; }
usage_error() { printf 'takx-session: %s\n' "$*" >&2; usage >&2; exit "$EXIT_USAGE"; }
now() { date +%s; }
time_left() { echo $((DEADLINE - $(now))); }
is_int() { [[ $1 =~ ^[0-9]+$ ]]; }

while [ $# -gt 0 ]; do
  case $1 in
    --jar) [ $# -ge 2 ] || usage_error "--jar needs a path"; JARS+=("$2"); shift 2 ;;
    --app) [ $# -ge 2 ] || usage_error "--app needs <family>/<type>"; APPS+=("$2"); shift 2 ;;
    --app-mode) [ $# -ge 2 ] || usage_error "--app-mode needs a value"; APP_MODE=$2; shift 2 ;;
    --expect) [ $# -ge 2 ] || usage_error "--expect needs an id"; EXPECTS+=("$2"); shift 2 ;;
    --checks) [ $# -ge 2 ] || usage_error "--checks needs a name"; CHECKS=$2; shift 2 ;;
    --cmd) [ $# -ge 2 ] || usage_error "--cmd needs a command"; CMD=$2; shift 2 ;;
    --cap) [ $# -ge 2 ] || usage_error "--cap needs seconds"; CAP=$2; shift 2 ;;
    --lock-wait) [ $# -ge 2 ] || usage_error "--lock-wait needs seconds"; LOCK_WAIT=$2; shift 2 ;;
    --ready-pattern) [ $# -ge 2 ] || usage_error "--ready-pattern needs a regex"; READY_RE=$2; shift 2 ;;
    --out) [ $# -ge 2 ] || usage_error "--out needs a directory"; OUT=$2; shift 2 ;;
    --keep-data) KEEP_DATA=1; shift ;;
    --runs) [ $# -ge 2 ] || usage_error "--runs needs a number"; RUNS=$2; shift 2 ;;
    --restore) [ $# -ge 2 ] || usage_error "--restore needs auto|always|never"; RESTORE=$2; RESTORE_GIVEN=1; shift 2 ;;
    --isolated) ISOLATED=1; shift ;;
    --hand-over) [ $# -ge 2 ] || usage_error "--hand-over needs a command"; HANDOVER_CMD=$2; HANDOVER_GIVEN=1; shift 2 ;;
    --hold) HOLD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) usage_error "unknown option: $1" ;;
  esac
done

is_int "$CAP" && [ "$CAP" -gt 0 ] || usage_error "--cap must be a positive number of seconds"
is_int "$LOCK_WAIT" || usage_error "--lock-wait must be a number of seconds"
is_int "$HEARTBEAT_SECS" && [ "$HEARTBEAT_SECS" -ge 1 ] || usage_error "TAKX_HEARTBEAT_SECS must be a positive number of seconds"
is_int "$HEARTBEAT_MARGIN" || usage_error "TAKX_HEARTBEAT_MARGIN must be a number of seconds"
for v in DISPLAY_WAIT DISPLAY_SETTLE DISPLAY_FROZEN RETRY_MIN OWNER_DISPLAY_WAIT DISPLAY_START_WAIT; do is_int "${!v}" || usage_error "TAKX_${v} must be a number of seconds"; done
[ "$DISPLAY_START_WAIT" -ge 1 ] || usage_error "TAKX_DISPLAY_START_WAIT must be at least 1 second"
is_int "$RUNS" && [ "$RUNS" -ge 1 ] && [ "$RUNS" -le "$MAX_RUNS" ] || usage_error "--runs must be 1 to $MAX_RUNS"
case $APP_MODE in start|background) ;; *) usage_error "--app-mode must be start or background" ;; esac
case $RESTORE in auto|always|never) ;; *) usage_error "--restore must be auto, always or never" ;; esac
case ${TAKX_SESSION_DISPLAY:-auto} in auto|xvfb|xephyr|real) ;; *) usage_error "TAKX_SESSION_DISPLAY must be auto, xvfb, xephyr or real" ;; esac
for a in "${APPS[@]+"${APPS[@]}"}"; do [[ $a == */* ]] || usage_error "--app '$a' is not <family>/<type>"; done
for e in "${EXPECTS[@]+"${EXPECTS[@]}"}"; do [[ $e =~ ^[A-Za-z0-9._-]+$ ]] || usage_error "--expect '$e' must match [A-Za-z0-9._-]+"; done
for j in "${JARS[@]+"${JARS[@]}"}"; do
  [ -f "$j" ] || usage_error "--jar '$j' does not exist"
  [[ $(basename "$j") == *.jar ]] || usage_error "--jar '$j' is not a .jar"
done
if [ "$HOLD" = 1 ] && { [ ${#JARS[@]} -gt 0 ] || [ ${#APPS[@]} -gt 0 ] || [ -n "$CMD" ] || [ ${#EXPECTS[@]} -gt 0 ] || [ "$RUNS" != 1 ] || [ "$HANDOVER_GIVEN" = 1 ]; }; then
  usage_error "--hold runs no test; it takes no --jar/--app/--cmd/--expect/--runs/--hand-over"
fi
if [ "$HANDOVER_GIVEN" = 1 ]; then
  [ -n "$HANDOVER_CMD" ] || usage_error "--hand-over needs a command"
  [ -z "$CMD" ] || usage_error "--hand-over takes no --cmd (the hand-over command is the test command)"
  [ "$RUNS" = 1 ] || usage_error "--hand-over takes no --runs (the command starts and stops TAKX itself)"
fi
if [ "$ISOLATED" = 1 ]; then
  [ "$HOLD" = 0 ] || usage_error "--isolated takes no --hold (--hold is for using the owner's TAKX by hand)"
  [ "$RESTORE_GIVEN" = 0 ] || usage_error "--isolated takes no --restore: it never stops or restarts the owner's TAKX"
  is_int "$SLOTS" && [ "$SLOTS" -ge 1 ] && [ "$SLOTS" -le 16 ] || usage_error "TAKX_SESSION_SLOTS must be 1 to 16"
  is_int "$ISO_PEAK" || usage_error "TAKX_ISOLATED_PEAK_MB must be a number of MB"
  is_int "$ISO_HEADROOM" || usage_error "TAKX_ISOLATED_HEADROOM_MB must be a number of MB"
  is_int "$ISO_MAX_PSI" || usage_error "TAKX_ISOLATED_MAX_PSI must be a whole percentage"
  [[ $ISO_XMX =~ ^[1-9][0-9]*[mMgG]$ ]] || usage_error "TAKX_ISOLATED_XMX must look like 3g or 2048m"
fi
if [ "$HOLD" = 0 ] && [ ${#EXPECTS[@]} -eq 0 ] && { [ -z "$CMD$HANDOVER_CMD" ] || [ ${#APPS[@]} -gt 0 ]; }; then
  usage_error "a session needs --expect (a session with only --cmd or --hand-over and no --app may omit it)"
fi
if [ -n "$OUT" ] && [ -e "$OUT" ] && [ -n "$(ls -A "$OUT" 2>/dev/null)" ]; then
  usage_error "--out '$OUT' is not empty; old results there would count. Use a new directory."
fi
[ -x "$TAKX_HOME/TAKX" ] || { echo "takx-session: no TAKX launcher at $TAKX_HOME/TAKX" >&2; exit "$EXIT_ENV"; }
[ -f "$BASELINE" ] || { echo "takx-session: baseline manifest $BASELINE missing" >&2; exit "$EXIT_ENV"; }

# --------------------------------------------------------------------------------------------- TAKX

MODE=session          # session, handover or hold (set once the lock is held)
TAKX_PID=""           # the TAKX this script started (session or owner)
OWNER_WAS_RUNNING=0   # a TAKX that was not a leftover session one was running when we started
CMD_PID=""            # the running --cmd or hand-over command (cleared once it has exited)
CMD_PGID=""           # its process group, kept after it exits until what it left running there is killed (#121)
CMD_WHAT=""           # "test command" or "hand-over command", for the log
CAP_HIT=0
STOP_KILLED=0         # stop_takx had to SIGKILL
RUN=0                 # current TAKX run (1..RUNS)
ATTEMPT=1             # 2 = the one retry after a lost display (#59)
RUN_START_TS=0
RUNS_DONE=0           # runs whose results all arrived
INTERRUPTED=0
CLEANED=0
STAGE=init
FINAL_RC=$EXIT_ENV
LOG_INODE=""
LOG_OFFSET=0

# takx_pids: the real TAKX JVMs. Only this user's processes count, and never one carrying the CLI test kit's marker
# JVM argument (-Dtakx.reactive.fake=..., PR #84): a fake TAKX of a CLI test running in parallel must never be taken
# for, or stopped as, the real TAKX. The marker only counts on a process that doesn't run from $TAKX_HOME.
readonly FAKE_MARKER='-Dtakx.reactive.fake='
# runs_from_install PID: its executable (or, if that can't be read, its argv[0]) is under $TAKX_HOME. Anything running from
# the real install is a real TAKX, marker or not (review round 1 on PR #85).
runs_from_install() {
  local home exe
  home=$(realpath -m "$SRC_HOME")
  exe=$(readlink "/proc/$1/exe" 2>/dev/null) || exe=""
  [ -n "$exe" ] || exe=$(tr '\0' '\n' <"/proc/$1/cmdline" 2>/dev/null | head -n1)
  [ -n "$exe" ] || return 0 # can't tell: count it
  [[ $(realpath -m "$exe") == "$home"/* ]]
}
takx_pids() {
  if [ "$ISOLATED" = 1 ]; then iso_takx_pids; else classic_takx_pids; fi
}
# drop_forked_children: of the pids on stdin (one per line, all matching TAKX), those whose parent isn't one of them
# (#218, the rule of #217's findTakxJvms). A process a TAKX JVM forks or spawns shows the JVM's command line and comm
# until it execs, so for a moment it matches as well and could be taken for TAKX (stored as the session's TAKX, counted
# in an owner snapshot, signalled). A TAKX JVM's parent is never a TAKX JVM, so the topmost match is always kept. A pid
# whose /proc entry is gone by now has exited and is no longer a TAKX.
drop_forked_children() {
  local all p pp
  all=" $(tr '\n' ' ') "
  for p in $all; do
    pp=$(awk '/^PPid:/ {print $2; exit}' "/proc/$p/status" 2>/dev/null)
    [ -n "$pp" ] || continue
    [[ $all == *" $pp "* ]] && continue
    echo "$p"
  done
  return 0
}
# classic_takx_pids: the TAKX JVMs a classic session acts on: the owner's, a classic session's, or a TAKX started by
# hand. Never an isolated session's (#150): its JVM's argv[0] is renamed so TAKX_PATTERN doesn't match it, and it
# carries ISO_MARKER, which is skipped here too unless the JVM runs from the real install.
classic_takx_pids() {
  local pid args
  for pid in $(pgrep -u "$(id -u)" -f -- "$TAKX_PATTERN"); do
    args=$(tr '\0' ' ' <"/proc/$pid/cmdline" 2>/dev/null)
    if grep -q -E -- "(^| )($FAKE_MARKER|$ISO_MARKER)" <<<"$args" && ! runs_from_install "$pid"; then continue; fi
    echo "$pid"
  done | drop_forked_children
}
# iso_takx_pids: an isolated session's TAKX JVMs: any JVM of this user running TAKX's main class, whatever its argv[0],
# whose command line carries this slot's marker. Only the session holding the slot's lock starts one, so one found
# before the session started any is a leftover of an earlier session in this slot.
iso_takx_pids() {
  local pid
  for pid in $(pgrep -u "$(id -u)" -f -- "$TAKX_MAIN_RE"); do
    [ "$(cat "/proc/$pid/comm" 2>/dev/null)" = java ] || continue
    [ "$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null)" = Z ] && continue
    tr '\0' '\n' <"/proc/$pid/cmdline" 2>/dev/null | grep -qxF -- "$ISO_MARKER$SLOT_DIR" && echo "$pid"
  done | drop_forked_children
}

record_takx() { printf '%s %s\n' "$1" "$2" >"$STATE_DIR/takx"; }

live_waiters() {
  local f n=0
  for f in "$STATE_DIR"/waiting.*; do
    [ -e "$f" ] || continue
    if kill -0 "${f##*.}" 2>/dev/null; then n=$((n + 1)); else rm -f "$f"; fi
  done
  echo "$n"
}

# stop_takx [first]: SIGTERM every TAKX JVM, wait up to STOP_TIMEOUT, then SIGKILL.
# With "first" (the stop at the start of --hold and of a classic session): if one of them is a TAKX this session didn't
# start (the owner's) and it is to be started again (--hold, or --restore auto|always), the owner's display is checked
# right before any signal (#256, review round 1 on PR #258): a TAKX the owner started after the session's first check
# is not stopped either. Refused: returns EXIT_DISPLAY with nothing signalled. Not in later stops: cleanup must stop
# whatever runs on the jars under test.
stop_takx() {
  local pids pid kind t0 t_start
  pids=$(takx_pids)
  [ -n "$pids" ] || return 0
  if [ "${1:-}" = first ] && [ "$ISOLATED" = 0 ] && { [ "$MODE" = hold ] || [ "$RESTORE" != never ]; }; then
    local rec=""
    [ -f "$STATE_DIR/takx" ] && rec=$(cat "$STATE_DIR/takx" 2>/dev/null)
    for pid in $pids; do
      [ "$pid" = "$TAKX_PID" ] || [ "$rec" = "$pid session" ] && continue
      STAGE="owner display"
      owner_display_refuse "$( [ "$MODE" = hold ] && printf '%s' --hold || echo "this session")" \
        "$( [ "$MODE" = hold ] || echo ", or use --isolated (which never stops the owner's TAKX)")" || return "$EXIT_DISPLAY"
      STAGE=stop
      break
    done
  fi
  for pid in $pids; do
    kind=""
    if [ -f "$STATE_DIR/takx" ] && [ "$(cut -d' ' -f1 "$STATE_DIR/takx")" = "$pid" ]; then
      kind=$(cut -d' ' -f2 "$STATE_DIR/takx")
    fi
    if [ "$MODE" = handover ] && [[ " $HANDOVER_SEEN " == *" $pid "* ]]; then
      HANDOVER_LEFT=1
      log "stopping the TAKX the hand-over command left running (pid $pid)"
    elif [ "$pid" = "$TAKX_PID" ]; then
      log "stopping the session's TAKX (pid $pid)"
    elif [ "$kind" = session ]; then
      log "stopping a leftover TAKX from an earlier, crashed session (pid $pid)"
    elif [ "$ISOLATED" = 1 ]; then
      # takx_pids only lists this slot's TAKX: never the owner's.
      log "stopping a leftover TAKX of slot $SLOT from an earlier session (pid $pid)"
    else
      OWNER_WAS_RUNNING=1
      touch "$STATE_DIR/owner-pending"
      warn "stopping a TAKX this session did not start (pid $pid, up $(ps -o etime= -p "$pid" | tr -d ' ')). It may be the owner's session."
    fi
    kill -TERM "$pid" 2>/dev/null
  done
  t0=$(now); t_start=$t0
  while [ -n "$(takx_pids)" ] && [ $(($(now) - t0)) -lt "$STOP_TIMEOUT" ]; do sleep 0.2; done
  pids=$(takx_pids)
  if [ -n "$pids" ]; then
    warn "TAKX did not stop within ${STOP_TIMEOUT}s; sending SIGKILL to $pids"
    STOP_KILLED=1
    # shellcheck disable=SC2086 # word splitting of the pid list is intended
    kill -KILL $pids 2>/dev/null
    t0=$(now)
    while [ -n "$(takx_pids)" ] && [ $(($(now) - t0)) -lt 10 ]; do sleep 0.2; done
  fi
  if [ -n "$(takx_pids)" ]; then warn "TAKX still running after SIGKILL"; return 1; fi
  log "TAKX stopped $(($(now) - t_start))s after SIGTERM"
  rm -f "$STATE_DIR/takx"
}

# launch_takx session|owner: start TAKX detached from this terminal, with the lock fd closed and the
# signals reset to default: a JVM started with SIGTERM ignored (as it is while cleanup runs) installs no
# SIGTERM handler, and then ignores SIGTERM for good, so the next session would have to SIGKILL it.
# Every start of the owner's TAKX (post-session restart, --hold, a waiter giving up) goes through here and
# is refused unless no TAKX is running and plugins/ is exactly as the owner had it before the session (#244): the
# owner's TAKX must never load a jar under test, never runs on the owner's ProjectData with one, and never runs with
# a different plugin set (owner_plugins_ready).
# The panel test hook's directory (#150): private to the session (mode 700), so only the session's user reaches the
# sockets the dev runtimes open in it: each runtime copy (one per plugin, #304) its own, in <dir>/plugins/<plugin id>/
# (#306; a runtime before #306 used <dir> itself). A Unix socket's path is limited (~107 bytes), so a long --out uses a
# temp dir (room is kept for plugins/<id of up to 32>/hook.sock). An isolated session's is in its work dir (removed with
# it, also by the slot watchdog). If a hook.sock is still too long (a long TAKX_SLOTS_DIR or plugin id), the runtime
# puts the socket in a short private dir of its own, takx-hook-<n> under $XDG_RUNTIME_DIR or /tmp, names it in hook.json
# and removes it when TAKX exits (#172); hook_dir_remove removes it too if TAKX was killed. A hook that could not open
# says why in its hook.json: the session warns and summary.json has it (hookError; "<plugin>: <why>" per hook, joined).
HOOK_DIR=""
HOOK_ERROR=""
hook_dir_create() {
  (umask 077 && mkdir -p "$1") && chmod 700 "$1" || { log "cannot create the panel test hook's directory $1"; return 1; }
  HOOK_DIR=$1
}
hook_dir_classic() {
  local d=$OUT/hook
  # <d>/plugins/<id>/hook.sock: 9 + an id of up to 32 + 10, within a socket path's 107 bytes (#306).
  if [ $((${#d} + 52)) -gt 107 ]; then
    d=$(mktemp -d "${TMPDIR:-/tmp}/takx-hook.XXXXXX") || { log "cannot create a directory for the panel test hook"; return 1; }
  fi
  hook_dir_create "$d"
}
hook_dir_remove() {
  local st sock sd who err
  if [ -n "$HOOK_DIR" ] && [ -d "$HOOK_DIR" ]; then
    HOOK_ERROR=""
    # The session's hook dir itself (a runtime before #306), then each plugin's (#306). Only real files and dirs.
    for st in "$HOOK_DIR/hook.json" "$HOOK_DIR"/plugins/*/hook.json; do
      [ -f "$st" ] && [ ! -L "$st" ] && [ ! -L "$(dirname -- "$st")" ] || continue
      who=""
      [ "$(dirname -- "$st")" != "$HOOK_DIR" ] && who="$(basename -- "$(dirname -- "$st")"): "
      err=$(jq -r '.error // empty' "$st" 2>/dev/null) || err=""
      if [ -n "$err" ]; then
        warn "the panel test hook ${who:+of ${who%: } }did not open: $err"
        HOOK_ERROR="${HOOK_ERROR:+$HOOK_ERROR; }$who$err"
      fi
      # A short socket dir (#172) left by a TAKX that was killed: only a real takx-hook-<n> directory of this user's.
      sock=$(jq -r '.socket // empty' "$st" 2>/dev/null) || sock=""
      sd=$(dirname -- "$sock")
      if [ -n "$sock" ] && [ "$sd" != "$(dirname -- "$st")" ] && [[ $(basename -- "$sd") =~ ^takx-hook-[0-9]+$ ]] &&
        [ -d "$sd" ] && [ ! -L "$sd" ] && [ "$(stat -c %u -- "$sd")" = "$(id -u)" ]; then
        rm -rf -- "$sd"
      fi
    done
    rm -rf -- "$HOOK_DIR"
  fi
  return 0
}

launch_takx() {
  local kind=$1 t0 pid
  # The owner's TAKX always runs on the owner's display with the owner's environment, never on the private one (#126).
  [ "$kind" = owner ] && owner_display_env
  if [ -z "${DISPLAY:-}" ]; then log "DISPLAY is not set; TAKX needs an X display"; return 1; fi
  if [ "$(display_state)" = no ]; then log "refusing to start TAKX ($kind): the X display $DISPLAY does not accept connections"; return 1; fi
  if [ -n "$(takx_pids)" ]; then log "refusing to start TAKX ($kind): a TAKX is already running"; return 1; fi
  if [ "$kind" = owner ]; then
    # An unfinished hand-over (#78) is undone first: the owner's ProjectData must match its snapshot.
    if ! handover_recover; then log "refusing to start the owner's TAKX: an unfinished hand-over could not be undone"; return 1; fi
    # plugins/ as the owner had it before the session (#244): never the jars under test, never a different set.
    if ! owner_plugins_ready; then
      log "refusing to start the owner's TAKX: plugins/ is not as it was before the session (or a baseline jar is missing or changed)"; return 1
    fi
  fi
  if [ "$kind" = session ] && [ "$ISOLATED" = 1 ]; then
    # An isolated TAKX (#150): the copy's launcher, the isolation environment (ISO_ENV, also set again by the copy's
    # JVM wrapper), and first in line for the OOM killer, so memory pressure never picks the owner's TAKX.
    (cd "$TAKX_HOME" || exit 1; { echo 1000 >/proc/self/oom_score_adj; } 2>/dev/null; exec env --default-signal=INT,TERM,HUP "${ISO_UNSET[@]}" "${ISO_ENV[@]}" \
      TAKX_REACTIVE_RESULTS_DIR="$RESULTS_DIR" TAKX_REACTIVE_CHECKS="$CHECKS" TAKX_SESSION_DIR="$OUT" TAKX_REACTIVE_RUN="$RUN" \
      TAKX_REACTIVE_RUNS="$RUNS" TAKX_REACTIVE_ATTEMPT="$ATTEMPT" TAKX_SESSION_DEADLINE="$DEADLINE" TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR" \
      setsid ./TAKX "-J-Dprojectdata.dir=$DATA_DIR" </dev/null >>"$OUT/launcher.out" 2>&1 8>&- 9>&-) &
  elif [ "$kind" = session ]; then
    # Every run of a session uses the session's own ProjectData; nothing else is ever passed here.
    (cd "$TAKX_HOME" && exec env --default-signal=INT,TERM,HUP TAKX_REACTIVE_RESULTS_DIR="$RESULTS_DIR" TAKX_REACTIVE_CHECKS="$CHECKS" \
      TAKX_SESSION_DIR="$OUT" TAKX_REACTIVE_RUN="$RUN" TAKX_REACTIVE_RUNS="$RUNS" TAKX_REACTIVE_ATTEMPT="$ATTEMPT" TAKX_SESSION_DEADLINE="$DEADLINE" \
      TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR" setsid ./TAKX "-J-Dprojectdata.dir=$DATA_DIR" \
      </dev/null >>"$OUT/launcher.out" 2>&1 9>&-) &
  else
    owner_takx_spawn || return 1
  fi
  t0=$(now)
  while [ $(($(now) - t0)) -lt 30 ]; do
    pid=$(takx_pids | head -n1)
    if [ -n "$pid" ]; then TAKX_PID=$pid; record_takx "$pid" "$kind"; log "TAKX started (pid $pid, $kind$( [ "$kind" = owner ] && echo ", ${OWNER_START:-?}"))"; return 0; fi
    sleep 0.2
  done
  log "no TAKX JVM appeared within 30s of running $TAKX_HOME/TAKX"
  return 1
}
# owner_takx_spawn: start the owner's TAKX (launch_takx owner, which has done every check) outside this script's process
# tree and cgroup (#233): in a transient systemd user unit of its own, takx-owner-<UTC time>-<pid>.service, given only
# the owner's DISPLAY and XAUTHORITY (owner_display_env set them) and GDK_SCALE/GDK_DPI_SCALE if set. A TAKX started as
# this script's child lives in the caller's cgroup (an agent's tmux scope, a terminal's), and systemd stops every
# process of that cgroup when it is stopped or OOM-killed: that took the owner's TAKX down once. Where systemd-run --user
# can't be used (not installed, no user bus, TAKX_SYSTEMD_RUN=off), it falls back to setsid, as before, with a warning.
# OWNER_START says which was used (summary.json ownerStart).
SYSTEMD_RUN=${TAKX_SYSTEMD_RUN:-systemd-run}
SYSTEMD_RUN_TIMEOUT=${TAKX_SYSTEMD_RUN_TIMEOUT:-20}
{ is_int "$SYSTEMD_RUN_TIMEOUT" && [ "$SYSTEMD_RUN_TIMEOUT" -gt 0 ]; } || usage_error "TAKX_SYSTEMD_RUN_TIMEOUT must be a number of seconds"
OWNER_START=""
# owner_unit_state UNIT: the unit's LoadState (not-found: systemd never created it, or collected it), bounded. Exit
# status: systemctl's, 124 if it didn't answer within 5 s.
owner_unit_state() {
  timeout 5 systemctl --user show -p LoadState --value "$1.service" 2>/dev/null </dev/null 8>&- 9>&-
}
owner_takx_spawn() {
  local unit out rc st src envs=()
  unit=takx-owner-$(date -u +%Y%m%dT%H%M%SZ)-$$
  OWNER_START=""
  if [ "$SYSTEMD_RUN" != off ] && command -v "$SYSTEMD_RUN" >/dev/null 2>&1; then
    [ -n "${DISPLAY+1}" ] && envs+=(-E "DISPLAY=$DISPLAY")
    [ -n "${XAUTHORITY+1}" ] && envs+=(-E "XAUTHORITY=$XAUTHORITY")
    # The display's scale (#155), if the caller has one.
    [ -n "${GDK_SCALE:-}" ] && envs+=(-E "GDK_SCALE=$GDK_SCALE")
    [ -n "${GDK_DPI_SCALE:-}" ] && envs+=(-E "GDK_DPI_SCALE=$GDK_DPI_SCALE")
    # Without --wait, systemd-run returns once the unit has started. Bounded: a user bus that doesn't answer.
    out=$(timeout "$SYSTEMD_RUN_TIMEOUT" "$SYSTEMD_RUN" --user --collect --quiet --unit="$unit" --description="TAKX (the owner's, started by takx-session.sh)" \
      --working-directory="$TAKX_HOME" -p StandardInput=null -p StandardOutput=null -p StandardError=null "${envs[@]+"${envs[@]}"}" \
      -- "$TAKX_HOME/TAKX" </dev/null 2>&1 8>&- 9>&-)
    rc=$?
    OWNER_START=$unit.service
    if [ "$rc" = 0 ]; then
      log "the owner's TAKX starts in its own systemd user unit $OWNER_START (outside this session's cgroup)"
      return 0
    fi
    # Only a quick, clear failure falls back. A systemd-run that timed out (124) or was killed has usually reached the
    # user manager already, and the job runs anyway, maybe late: starting TAKX again would run two on the owner's
    # ProjectData. Such a start is left to launch_takx's wait (no JVM in time: the restart fails, owner-pending stays).
    if [ "$rc" = 124 ] || [ "$rc" -gt 128 ]; then
      warn "systemd-run did not answer within ${SYSTEMD_RUN_TIMEOUT}s (exit $rc). The unit $OWNER_START may still start, so no other start is tried; waiting for its TAKX"
      return 0
    fi
    st=$(owner_unit_state "$unit"); src=$?
    if [ -n "$(takx_pids)" ] || [ "$src" = 124 ] || { [ "$src" = 0 ] && [ "$st" != not-found ]; }; then
      warn "systemd-run exited with $rc ($(printf '%s' "$out" | tr '\n' ' ' | cut -c1-200)), but the unit $OWNER_START $( [ "$src" = 124 ] && echo "could not be looked up (systemctl timed out)" || echo "is ${st:-running a TAKX}"); no other start is tried, waiting for its TAKX"
      return 0
    fi
    OWNER_START=""
    warn "systemd-run --user could not start the owner's TAKX in a unit of its own (exit $rc: $(printf '%s' "$out" | tr '\n' ' ' | cut -c1-300)). Falling back to setsid: the owner's TAKX then stays in this session's cgroup, so an OOM kill or a stop of the caller's scope (a terminal, tmux) takes it down too (#233)"
  else
    warn "systemd-run is not available ($( [ "$SYSTEMD_RUN" = off ] && echo "TAKX_SYSTEMD_RUN=off" || echo "no $SYSTEMD_RUN")). Falling back to setsid: the owner's TAKX then stays in this session's cgroup, so an OOM kill or a stop of the caller's scope (a terminal, tmux) takes it down too (#233)"
  fi
  (cd "$TAKX_HOME" && exec env --default-signal=INT,TERM,HUP -u TAKX_REACTIVE_RESULTS_DIR -u TAKX_REACTIVE_CHECKS -u TAKX_SESSION_DIR \
    -u TAKX_REACTIVE_RUN -u TAKX_REACTIVE_RUNS -u TAKX_REACTIVE_ATTEMPT -u TAKX_SESSION_DEADLINE -u TAKX_REACTIVE_TEST_HOOK \
    setsid ./TAKX </dev/null >/dev/null 2>&1 8>&- 9>&-) &
  OWNER_START=setsid
  return 0
}
# The isolation environment of an isolated session's TAKX (set by iso_prepare): its own HOME, TMPDIR and XDG dirs,
# the copy's JVM wrapper, no install4j JRE database, GTK settings in memory (no dconf) and no accessibility bus.
ISO_ENV=()
ISO_UNSET=(-u INSTALL4J_ADD_VM_PARAMS -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS)

inode_of() { stat -c %i "$1" 2>/dev/null; }

mark_log_position() {
  LOG_INODE=$(inode_of "$TAKX_HOME/takx.log")
  LOG_OFFSET=$(stat -c %s "$TAKX_HOME/takx.log" 2>/dev/null || echo 0)
  # The first mark is where the session's slice starts (collect_logs); later runs move only the ready-wait mark.
  if [ -z "$FIRST_LOG_SET" ]; then FIRST_LOG_SET=1; FIRST_LOG_INODE=$LOG_INODE; FIRST_LOG_OFFSET=$LOG_OFFSET; fi
}
FIRST_LOG_SET="" FIRST_LOG_INODE="" FIRST_LOG_OFFSET=0

# log_slice: everything written to takx.log since mark_log_position, following log4j's size-based
# rotation (renames keep the inode). TAKX's log4j uses the "max" strategy: takx.log becomes takx.log.3 once
# .1-.3 exist, .1 is dropped and the others shift down, so the highest index is the newest. The files are
# taken oldest first by modification time, which holds for either numbering (#41: the old fixed order
# .3 .2 .1 put older files after the newest rotated one, so a slice crossing a rotation held hours of old log).
log_slice() {
  local f found=0
  while IFS= read -r f; do
    [ -f "$f" ] || continue
    if [ "$found" = 0 ] && [ -n "$LOG_INODE" ] && [ "$(inode_of "$f")" = "$LOG_INODE" ]; then
      found=1
      tail -c +"$((LOG_OFFSET + 1))" "$f"
    elif [ "$found" = 1 ]; then
      cat "$f"
    fi
  done < <(ls -1tr "$TAKX_HOME"/takx.log.[0-9] 2>/dev/null; echo "$TAKX_HOME/takx.log")
  if [ "$found" = 0 ]; then
    # The file we started in rotated out of retention (or there was none): newest file only.
    cat "$TAKX_HOME/takx.log" 2>/dev/null
  fi
}

wait_ready() {
  local t0
  t0=$(now)
  while :; do
    if ! kill -0 "$TAKX_PID" 2>/dev/null; then log "TAKX exited during startup"; note_external_stop; return 1; fi
    if log_slice | grep -q -E -- "$READY_RE"; then log "TAKX ready after $(($(now) - t0))s (matched '$READY_RE')"; return 0; fi
    if [ "$(time_left)" -le 0 ]; then CAP_HIT=1; log "session cap (${CAP}s) hit while waiting for TAKX to start"; thread_dump "cap hit while starting"; return 1; fi
    if [ $(($(now) - t0)) -ge "$START_TIMEOUT" ]; then log "TAKX not ready after ${START_TIMEOUT}s"; thread_dump "not ready after ${START_TIMEOUT}s"; return 1; fi
    display_check_server || return 1
    sleep 0.5
  done
}

# ------------------------------------------------------------------------------------------ diagnostics

# A thread dump of the session's TAKX, taken before the script stops a TAKX that is stuck: results missing at the
# cap, no --ready-pattern in time, the test command at the cap, or a plugin asking for one by logging
# DUMP_MARKER (the example does when a check is stuck). Written to <out>/threads-<n>.txt, with the last
# TAKX_DUMP_LOG_LINES lines of the session's takx.log next to it (<out>/threads-<n>.takx-tail.log).
# TAKX's bundled JRE has no jcmd/jstack, so they come from TAKX_JDK_HOME or PATH (any JDK >= 17 can attach to it);
# without either, SIGQUIT makes the JVM print the dump to its stdout (launcher.out), which is copied instead.
readonly DUMP_MARKER='[takx-session:thread-dump]'
readonly MAX_DUMPS=${TAKX_MAX_DUMPS:-6}
DUMP_LOG_LINES=${TAKX_DUMP_LOG_LINES:-300}
DUMP_VIA=${TAKX_DUMP_VIA:-auto} # auto (jcmd, jstack, then SIGQUIT) or sigquit (the fallback alone; selftest)
DUMPS=0
DUMP_REQUESTS_SEEN=0  # DUMP_MARKER lines already answered in this run
EXTERNAL_STOP=0       # TAKX got a SIGTERM this script did not send

jdk_tool() { # jdk_tool NAME: path of a JDK tool, or nothing
  local d
  for d in "$TAKX_HOME/jre/bin" "${TAKX_JDK_HOME:+$TAKX_JDK_HOME/bin}"; do
    [ -n "$d" ] && [ -x "$d/$1" ] && { echo "$d/$1"; return 0; }
  done
  command -v "$1" 2>/dev/null
}

# thread_dump REASON: dump the session's TAKX's threads, if it is still running. Never fails the session.
thread_dump() {
  local reason=$1 pid=$TAKX_PID f via="" tool before
  if [ -z "$pid" ] || ! kill -0 "$pid" 2>/dev/null; then log "no thread dump ($reason): TAKX is not running"; return 0; fi
  if [ "$DUMPS" -ge "$MAX_DUMPS" ]; then log "no thread dump ($reason): already took $MAX_DUMPS"; return 0; fi
  DUMPS=$((DUMPS + 1))
  f=$OUT/threads-$DUMPS.txt
  printf '# takx-session thread dump %s: %s\n# TAKX pid %s, run %s/%s, %s\n\n' "$DUMPS" "$reason" "$pid" "$RUN" "$RUNS" \
    "$(date -u +%FT%TZ)" >"$f"
  if [ "$DUMP_VIA" != sigquit ] && tool=$(jdk_tool jcmd) && [ -n "$tool" ] && timeout 30 "$tool" "$pid" Thread.print -l >>"$f" 2>&1 && grep -q '^"' "$f"; then
    via=jcmd
  elif [ "$DUMP_VIA" != sigquit ] && tool=$(jdk_tool jstack) && [ -n "$tool" ] && timeout 30 "$tool" -l "$pid" >>"$f" 2>&1 && grep -q '^"' "$f"; then
    via=jstack
  else
    # The JVM prints a SIGQUIT dump to its own stdout: launcher.out for a session TAKX.
    before=$(stat -c %s "$OUT/launcher.out" 2>/dev/null || echo 0)
    kill -QUIT "$pid" 2>/dev/null
    sleep 3
    printf '\n# no jcmd/jstack attached; SIGQUIT output from launcher.out:\n' >>"$f"
    tail -c +"$((before + 1))" "$OUT/launcher.out" >>"$f" 2>/dev/null
    via="SIGQUIT"
  fi
  log_slice 2>/dev/null | tail -n "$DUMP_LOG_LINES" >"$OUT/threads-$DUMPS.takx-tail.log"
  log "thread dump $DUMPS ($reason) via $via: $f (+ last $DUMP_LOG_LINES takx.log lines in threads-$DUMPS.takx-tail.log)"
  # Where the EDT and the JavaFX thread are: state, what they wait on, top frames.
  local where
  where=$(awk '
    /^"/ { if (want) print line; want = ($0 ~ /^"(AWT-EventQueue-[0-9]+|JavaFX Application Thread)"/); n = 0
           match($0, /^"[^"]*"/); line = substr($0, RSTART, RLENGTH); next }
    want && /java.lang.Thread.State:/ { sub(/.*State: /, ""); line = line " " $0; next }
    want && /- waiting/ { sub(/^[ \t]*- /, ""); line = line " (" $0 ")"; next }
    want && /^[ \t]*at / && n < 3 { sub(/^[ \t]*at /, ""); sub(/\(.*/, ""); line = line (n ? " < " : " at ") $0; n++; next }
    END { if (want) print line }' "$f" | cut -c1-300)
  [ -n "$where" ] && while IFS= read -r l; do log "  $l"; done <<<"$where"
}

# answer_dump_requests: a thread dump for every new DUMP_MARKER line the plugins logged in this run.
answer_dump_requests() {
  local n
  n=$(log_slice 2>/dev/null | grep -c -F -- "$DUMP_MARKER")
  while [ "$DUMP_REQUESTS_SEEN" -lt "$n" ]; do
    DUMP_REQUESTS_SEEN=$((DUMP_REQUESTS_SEEN + 1))
    thread_dump "requested by a plugin: $(log_slice 2>/dev/null | grep -F -- "$DUMP_MARKER" | sed -n "${DUMP_REQUESTS_SEEN}p" | sed 's/.*\[takx-session:thread-dump\] *//' | cut -c1-160)"
  done
}

# note_external_stop: TAKX exited while the script was still waiting for it. If its log shows its SIGTERM handler,
# something other than this script stopped it (this script only sends SIGTERM in stop_takx, which logs it).
note_external_stop() {
  if log_slice 2>/dev/null | grep -q '\[SIGTERM handler\]'; then
    EXTERNAL_STOP=1
    warn "TAKX (pid $TAKX_PID) was stopped by a SIGTERM this script did not send: another process or a person (for example \`pkill\` or \`kill\` from a terminal) stopped the session's TAKX. To use TAKX by hand, take the lock with --hold."
  fi
}

# warn_foreign_takx: another TAKX appeared while the session's runs (e.g. started from the desktop menu). It
# shares /opt/TAKX/plugins (with the jars under test) and takx.log with the session. Warned once per run.
FOREIGN_WARNED=""
warn_foreign_takx() {
  local pid
  for pid in $(takx_pids); do
    [ "$pid" = "$TAKX_PID" ] && continue
    case " $FOREIGN_WARNED " in *" $pid "*) continue ;; esac
    FOREIGN_WARNED="$FOREIGN_WARNED $pid"
    warn "another TAKX (pid $pid) was started outside this session while it runs; it shares plugins/ (with the jars under test) and takx.log. Use --hold to run TAKX by hand."
  done
}

# ------------------------------------------------------------------------------------- display (#59)

# A lost X display (the X server or the desktop shell going away under TAKX) is told apart from a TAKX that fails
# on its own. The script takes a fingerprint of $DISPLAY before every TAKX start:
#   x      yes: a client can connect (xdpyinfo, else `xset q`); no: the connection fails; slow: no answer within 5 s
#          (a stalled server, e.g. under load or SIGSTOPped: not counted as gone);
#   sock   inode and ctime (ns) of /tmp/.X11-unix/X<n>: a new X server makes a new socket file ("-" for a non-local
#          DISPLAY). The ctime is needed: tmpfs hands the same inode number to the new socket;
#   server the process listening on that socket and its pid (ss -xlp; "unknown" when it is another user's);
#   wm     the root window's _NET_SUPPORTING_WM_CHECK window (a restarted window manager/gnome-shell makes a new one);
#   procs  the user's gnome-shell/Xwayland/mutter/kwin processes on this display (environment DISPLAY or argument).
# While waiting for TAKX, the X socket is checked every 2 s: only a socket that vanished or was replaced (the server
# is really gone) ends the wait early, and even then a running --cmd is killed only once TAKX has exited. A failed
# or slow connection probe alone never ends a wait or kills anything (review round 1 on PR #66: a 7 s X stall must
# not fail a healthy run); it is only logged. A window manager restart alone doesn't either (X11 clients survive
# it), but counts if TAKX then fails. When a run fails before its results (TAKX exits or never gets ready, or no JVM
# appears), the display is watched for up to DISPLAY_SETTLE seconds: if its socket or server process changed, the
# connection fails on two probes in a row (x=no; a slow answer doesn't count), or (still answering) the wm/procs
# changed since the start, it is a lost display; otherwise the failure is TAKX's own (exit 3, as before). Without
# xdpyinfo and xset nothing is classified as a lost display.
DISPLAY_TOOL=""
if command -v xdpyinfo >/dev/null 2>&1; then DISPLAY_TOOL=xdpyinfo; elif command -v xset >/dev/null 2>&1; then DISPLAY_TOOL=xset; fi
DISPLAY_FP=""          # fingerprint at the start of the current run
DISPLAY_LOST=0         # lost displays seen in this session
DISPLAY_EVIDENCE=()    # display-lost-<n>.txt files
DISPLAY_GONE=0         # the X server went away while waiting (set by display_check_server)
DISPLAY_LAST_CHECK=0
DISPLAY_WM_WARNED=""
DISPLAY_PROBE_WARNED=0

# display_state: yes (a client can connect), no (the connection fails), slow (no answer within 5 s).
display_state() {
  local rc
  [ -n "${DISPLAY:-}" ] || { echo no; return; }
  case $DISPLAY_TOOL in
    xdpyinfo) timeout -k 2 5 xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; rc=$? ;;
    xset) timeout -k 2 5 xset -display "$DISPLAY" q >/dev/null 2>&1; rc=$? ;;
    *) rc=0 ;;
  esac
  case $rc in 0) echo yes ;; 124|137) echo slow ;; *) echo no ;; esac
}
display_reachable() { [ "$(display_state)" = yes ]; }
display_socket_path() {
  [[ ${DISPLAY:-} =~ ^(unix)?:([0-9]+)(\.[0-9]+)?$ ]] && echo "/tmp/.X11-unix/X${BASH_REMATCH[2]}"
}
display_sock() {
  local s; s=$(display_socket_path)
  if [ -z "$s" ]; then echo -; else stat -L -c '%i-%.9Z' "$s" 2>/dev/null || echo none; fi
}
display_server() {
  local s; s=$(display_socket_path)
  [ -n "$s" ] || { echo -; return; }
  ss -xlpH 2>/dev/null | awk -v s="$s" '$5 == s { if (match($0, /\("[^"]*",pid=[0-9]+/)) { v = substr($0, RSTART + 2, RLENGTH - 2); sub(/",pid=/, "/", v); print v; exit } }' | grep . || echo unknown
}
display_wm() {
  command -v xprop >/dev/null 2>&1 || { echo -; return; }
  # A window id (a WINDOW property), or a plain number (the selftest's stand-in for a window manager restart).
  timeout 5 xprop -display "$DISPLAY" -root _NET_SUPPORTING_WM_CHECK 2>/dev/null | grep -o -E '0x[0-9a-f]+|[0-9]+$' | head -n1 | grep . || echo none
}
display_procs() {
  local p out=""
  [ -n "${DISPLAY:-}" ] || { echo; return; } # no display, no shell on it (#253)
  for p in $(pgrep -u "$(id -u)" -x 'gnome-shell|Xwayland|mutter|kwin_x11|kwin_wayland' 2>/dev/null); do
    if tr '\0' '\n' <"/proc/$p/environ" 2>/dev/null | grep -qxF -- "DISPLAY=${DISPLAY:-}" ||
      tr '\0' '\n' <"/proc/$p/cmdline" 2>/dev/null | grep -qxF -- "${DISPLAY:-}"; then
      out="$out,$(cat "/proc/$p/comm" 2>/dev/null)/$p"
    fi
  done
  echo "${out#,}"
}
# display_fingerprint: "x=yes|no|slow sock=... server=... wm=... procs=..." (one line).
display_fingerprint() {
  local x
  [ -n "$DISPLAY_TOOL" ] || { echo "x=unknown"; return; }
  x=$(display_state)
  if [ "$x" = yes ]; then
    echo "x=yes sock=$(display_sock) server=$(display_server) wm=$(display_wm) procs=$(display_procs)"
  else
    echo "x=$x sock=$(display_sock) server=$(display_server) wm=- procs=$(display_procs)"
  fi
}
fp_field() { # fp_field FINGERPRINT NAME
  local w
  for w in $1; do [ "${w%%=*}" = "$2" ] && { echo "${w#*=}"; return; }; done
}
# display_changed BEFORE AFTER: prints why the display counts as lost, or nothing. A failing connection alone
# (x=no with the same socket and server) is reported as "refused: ..." so the caller can ask for it twice in a
# row; a slow answer (x=slow) is never a reason.
display_changed() {
  local before=$1 after=$2 why="" f
  [ "$(fp_field "$before" x)" = unknown ] && return 0
  [ "$(fp_field "$after" x)" = no ] && why="$why; refused: $DISPLAY no longer accepts connections"
  [ "$(fp_field "$before" sock)" != "$(fp_field "$after" sock)" ] && why="$why; X socket changed ($(fp_field "$before" sock) -> $(fp_field "$after" sock): the X server went away or was replaced)"
  local sb sa
  sb=$(fp_field "$before" server); sa=$(fp_field "$after" server)
  if [[ $sb == */* && $sa == */* && $sb != "$sa" ]]; then why="$why; X server process changed ($sb -> $sa)"; fi
  if [ "$(fp_field "$after" x)" = yes ]; then
    for f in wm procs; do
      [ "$(fp_field "$before" $f)" != "$(fp_field "$after" $f)" ] &&
        why="$why; $( [ $f = wm ] && echo "window manager restarted" || echo "desktop shell/Xwayland processes changed") ($f $(fp_field "$before" $f) -> $(fp_field "$after" $f))"
    done
  fi
  echo "${why#; }"
}
# display_check_server: during a wait, at most every 2 s: did the X server's socket vanish or get replaced? Only that
# returns 1. A failing or slow connection probe is logged (once per run) and otherwise ignored: TAKX either rides
# out a stall or exits, and an exit is classified by display_lost_check.
display_check_server() {
  owner_display_check
  iso_watch
  owner_heartbeat_check
  [ -n "$DISPLAY_TOOL" ] && [ -n "$DISPLAY_FP" ] || return 0
  [ $(($(now) - DISPLAY_LAST_CHECK)) -ge 2 ] || return 0
  DISPLAY_LAST_CHECK=$(now)
  local sock st wm
  sock=$(display_sock)
  if [ "$sock" != "$(fp_field "$DISPLAY_FP" sock)" ]; then
    [ "$DISPLAY_GONE" = 1 ] || log "the X server for $DISPLAY went away while TAKX was running${RUN_TAG} (socket $(fp_field "$DISPLAY_FP" sock) -> $sock)"
    DISPLAY_GONE=1; return 1
  fi
  st=$(display_state)
  if [ "$st" != yes ]; then
    [ "$DISPLAY_PROBE_WARNED" = 1 ] || warn "display $DISPLAY probe: $st (same X socket); not acting on a probe alone"
    DISPLAY_PROBE_WARNED=1
    return 0
  fi
  wm=$(display_wm)
  if [ "$wm" != "$(fp_field "$DISPLAY_FP" wm)" ] && [ "$DISPLAY_WM_WARNED" != "$wm" ]; then
    DISPLAY_WM_WARNED=$wm
    warn "the window manager on $DISPLAY restarted (wm $(fp_field "$DISPLAY_FP" wm) -> $wm) while TAKX runs; TAKX may survive it"
  fi
  return 0
}
# display_lost_check STAGE: after a failed run, decide whether the display was lost. Watches the display for up to
# DISPLAY_SETTLE seconds (a dying desktop takes a few seconds to tear down). Writes the evidence file and returns 0
# if lost; returns 1 (TAKX's own failure) otherwise.
display_lost_check() {
  local stage=$1 t0 after why=""
  [ -n "$DISPLAY_TOOL" ] && [ -n "$DISPLAY_FP" ] || return 1
  local refused=0 slow_since="" tp
  t0=$(now)
  while :; do
    tp=$(now)
    after=$(display_fingerprint)
    why=$(display_changed "$DISPLAY_FP" "$after")
    if [ "$(fp_field "$after" x)" = slow ]; then
      # No answer at all. A short stall passes; one that lasts DISPLAY_FROZEN seconds is a frozen (hung) X server.
      [ -n "$slow_since" ] || slow_since=$tp
      if [ $(($(now) - slow_since)) -ge "$DISPLAY_FROZEN" ]; then
        why="X server on $DISPLAY not answering: every probe for $(($(now) - slow_since))s timed out (same socket and server: frozen or hung)"
        break
      fi
      [ -z "$why" ] && { sleep 1; continue; }
    else
      slow_since=""
    fi
    if [ "$why" = "refused: $DISPLAY no longer accepts connections" ]; then
      # Only the connection failed (same socket and server): it takes a second failing probe in a row to count.
      refused=$((refused + 1)); [ "$refused" -ge 2 ] && break; why=""
    elif [ -n "$why" ]; then
      break
    else
      refused=0
    fi
    [ $(($(now) - t0)) -ge "$DISPLAY_SETTLE" ] && break
    sleep 1
  done
  why=${why//refused: /}
  if [ -z "$why" ]; then
    log "display $DISPLAY unchanged for ${DISPLAY_SETTLE}s after the failure ($after): a TAKX failure, not a lost display"
    return 1
  fi
  DISPLAY_LOST=$((DISPLAY_LOST + 1))
  local f=$OUT/display-lost-$DISPLAY_LOST.txt
  DISPLAY_EVIDENCE+=("$(basename "$f")")
  log "DISPLAY LOST ($stage, attempt $ATTEMPT/$MAX_ATTEMPTS, run $RUN/$RUNS): $why"
  {
    printf '# takx-session: display %s lost (%s), attempt %s/%s, run %s/%s, %s\n' "$DISPLAY" "$stage" "$ATTEMPT" "$MAX_ATTEMPTS" "$RUN" "$RUNS" "$(date -u +%FT%TZ)"
    printf 'why:    %s\nbefore: %s (at the start of the run)\nafter:  %s\n\n' "$why" "$DISPLAY_FP" "$after"
    printf '## %s -display %s\n' "${DISPLAY_TOOL}" "$DISPLAY"
    if [ "$DISPLAY_TOOL" = xdpyinfo ]; then timeout 5 xdpyinfo -display "$DISPLAY" 2>&1 | head -n 3; else timeout 5 xset -display "$DISPLAY" q 2>&1 | head -n 3; fi
    printf '\n## X sockets\n'; ls -li /tmp/.X11-unix/ 2>&1
    printf '\n## X servers and desktop shells (pid, start time, command)\n'
    ps -o pid=,lstart=,args= -p "$(pgrep -d, -x 'Xorg|Xwayland|Xvfb|Xephyr|gnome-shell|mutter|kwin_x11|kwin_wayland' || echo 1)" 2>&1 | cut -c1-200
    printf '\n## journal since the run started (desktop crashes and restarts)\n'
    timeout 10 journalctl --no-pager -o short-iso --since "@$RUN_START_TS" 2>/dev/null |
      grep -E 'GNOME Shell crashed|libmutter:ERROR|Bail out|org\.gnome\.Shell@.*(exited|Failed|Starting)|gnome-session-failed|GNOME X11 Session|Xwayland|Xorg|X connection|lost connection' |
      tail -n 40 || true
    # TAKX rewrites error.log when it starts; one that died first leaves an earlier TAKX's file there.
    if [ "$(stat -c %Y "$TAKX_HOME/error.log" 2>/dev/null || echo 0)" -ge "$RUN_START_TS" ]; then
      printf '\n## TAKX error.log\n'; tail -n 20 "$TAKX_HOME/error.log" 2>/dev/null
    else
      printf '\n## TAKX error.log\n(not written by this run'"'"'s TAKX: older than the run start)\n'
    fi
    printf '\n## launcher.out\n'; tail -n 20 "$OUT/launcher.out" 2>/dev/null
  } >"$f" 2>&1
  return 0
}
# wait_for_display [LIMIT]: wait until $DISPLAY accepts connections for 3 s in a row, at most LIMIT seconds
# (default: DISPLAY_WAIT, bounded by the cap).
wait_for_display() {
  local t0 ok=0 limit=${1:-$DISPLAY_WAIT}
  [ -n "$DISPLAY_TOOL" ] || return 0
  if [ $# -eq 0 ] && [ "$(time_left)" -lt "$limit" ]; then limit=$(time_left); fi
  t0=$(now)
  log "waiting up to ${limit}s for the display $DISPLAY to come back"
  while [ $(($(now) - t0)) -lt "$limit" ]; do
    if display_reachable; then ok=$((ok + 1)); [ "$ok" -ge 3 ] && { log "display $DISPLAY is back after $(($(now) - t0))s: $(display_fingerprint)"; return 0; }
    else ok=0; fi
    sleep 1
  done
  log "display $DISPLAY did not come back within ${limit}s"
  return 1
}

# ------------------------------------------------------------------------------- private display (#126)

# The session's TAKX (every run, --cmd, the hand-over command and the TAKX it starts) runs on a private X server that
# the session starts, owns and stops, not on the owner's desktop: the owner's gnome-shell crashed twice during
# sessions (a mutter assertion when a focused window was unmanaged), and sessions map and destroy TAKX windows on it
# many times an hour. Backends, by TAKX_SESSION_DISPLAY:
#   auto (default)  Xvfb if it is installed (no window anywhere); else Xephyr, nested in the owner's display but
#                   inside a host window that is never mapped (-parent), so mutter never manages, shows or focuses
#                   it; else the owner's display, with a loud warning.
#   xvfb, xephyr    that backend.
# An installed backend that doesn't start in PRIV_TRIES tries of DISPLAY_START_WAIT seconds each (within the cap) ends
# the session with exit 6 before TAKX is touched, not on the owner's display (#241).
#   real            the owner's display, as before #126 (for debugging).
# The owner's TAKX (restart after a session, --hold, a waiter giving up) always runs on the owner's display
# (OWNER_DISPLAY) with the owner's environment. Lost-display detection (#59) watches the session's display; the
# owner's display is only watched for changes (a desktop crash or restart), which are logged and never fail the
# session. A watchdog stops the private server if this script dies without its cleanup (SIGKILL).
SESSION_DISPLAY_MODE=${TAKX_SESSION_DISPLAY:-auto}
readonly PRIV_SCREEN=1920x1080
OWNER_DISPLAY=${DISPLAY:-}
OWNER_XAUTH_SET=${XAUTHORITY+1}
OWNER_XAUTH=${XAUTHORITY:-}
DISPLAY_BACKEND=""     # xvfb, xephyr or real: where the session's TAKX runs (empty until chosen)
PRIV_PID=""            # the private X server
PRIV_HOST_PID=""       # Xephyr's never-mapped host window keeper
PRIV_WATCH_PID=""      # the watchdog that stops both if this script dies
# Each one's start time and command line: no signal reaches its pid unless both still match (review round 2, PR #130).
PRIV_PID_START="" PRIV_PID_CMD="" PRIV_HOST_START="" PRIV_HOST_CMD="" PRIV_WATCH_START="" PRIV_WATCH_CMD=""
PRIV_STARTS=0
PRIV_DISPLAYS=()       # every private display this session started (two after a lost-display retry)
PRIV_STRAYS=()         # "PID START" of a failed try's server that had not exited when it was given up on (#241)
OWNER_FP=""            # the owner's display when the session started (or last changed)
OWNER_CHANGES=0        # changes of the owner's display seen during the session
OWNER_LAST_CHECK=0
OWNER_LOST=0           # Xephyr's host (the owner's display) was gone when the private display had to be restarted

PRIV_DISPLAY_MIN=100   # private displays are :100 and up (:100-:199)
# proc_start PID: the process's start time (clock ticks since boot, /proc/PID/stat field 22), or nothing.
proc_start() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f20; }
# proc_cmd PID: its command line, arguments separated by spaces.
proc_cmd() { tr '\0' ' ' <"/proc/$1/cmdline" 2>/dev/null | sed 's/ $//'; }
# proc_matches PID START CMDLINE: the pid is still that process (not a reused pid).
proc_matches() { [ -n "$1" ] && [ -n "$2" ] && [ -d "/proc/$1" ] && [ "$(proc_start "$1")" = "$2" ] && [ "$(proc_cmd "$1")" = "$3" ]; }
# cmd_line ARG...: the command line /proc/PID/cmdline will show once a process has exec'd ARG... (as proc_cmd prints it).
cmd_line() { printf '%s\0' "$@" | tr '\0' ' ' | sed 's/ $//'; }
# proc_state PID: its state letter (R, S, Z, ...), or nothing once it is gone. proc_ppid PID: its parent's pid.
proc_state() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f1; }
proc_ppid() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f2; }
# proc_running PID START: the process forked with that start time hasn't exited (it may not have exec'd yet). Only for
# waiting; a signal always goes through proc_signal. By its state, not its command line: while a child execs (the
# subshell into setsid, setsid into the server), /proc/PID/cmdline can read empty for a moment, which counted as an
# exit and failed a private display that was starting (#241).
proc_running() {
  local s
  [ -n "$1" ] && [ -n "$2" ] && [ "$(proc_start "$1")" = "$2" ] || return 1
  s=$(proc_state "$1"); [ -n "$s" ] && [ "$s" != Z ] && [ "$s" != X ]
}
# proc_ours PID START: this script's own child, forked with that start time, not yet exited. Its pid can't be reused
# until this script reaps it, so this identifies it whatever its command line is at the moment, e.g. halfway through
# exec'ing the server, when proc_matches can't yet (#241: a server killed then was never signalled, and the wait for it
# hung the session).
proc_ours() { proc_running "$1" "$2" && [ "$(proc_ppid "$1")" = "$$" ]; }
# proc_is PID START CMDLINE: that process: proc_matches, or (for a child of this script) proc_ours.
proc_is() { proc_matches "$1" "$2" "$3" || proc_ours "$1" "$2"; }
# proc_signal SIG PID START CMDLINE: send SIG only if the pid is still that process (proc_is), checked immediately
# before the signal, so a reused pid never gets it (review round 2 on PR #130).
proc_signal() { proc_is "$2" "$3" "$4" && kill "-$1" "$2" 2>/dev/null; }
# proc_reap PID START [TENTHS]: reap a child once it has exited, waiting at most TENTHS tenths of a second (default 50)
# for it to exit. Never a bare `wait` on a process that may still run (#241: that hung the session for good). A pid that
# is now another process is not waited for.
proc_reap() {
  local i=0 st
  while :; do
    st=$(proc_start "$1")
    if [ -z "$st" ]; then wait "$1" 2>/dev/null; return 0; fi
    [ "$st" = "$2" ] || return 0
    if ! proc_running "$1" "$2"; then wait "$1" 2>/dev/null; return 0; fi
    [ "$i" -lt "${3:-50}" ] || { warn "pid $1 still running after $(( ${3:-50} / 10 ))s; not waiting for it"; return 1; }
    sleep 0.1; i=$((i + 1))
  done
}
# proc_stop PID START CMDLINE: SIGTERM, then SIGKILL if it is still that process 5 s later, then reap it (bounded).
# Returns 1 if it wasn't that process.
proc_stop() {
  local t0
  proc_signal TERM "$@" || return 1
  t0=$(now)
  while proc_is "$@" && [ $(($(now) - t0)) -lt 5 ]; do sleep 0.1; done
  if proc_is "$@"; then warn "private display: pid $1 still running 5s after SIGTERM; sending SIGKILL"; proc_signal KILL "$@"; fi
  proc_reap "$1" "$2" 20
  return 0
}
# proc_self_record DISPLAY|- CMDLINE RECORD: run by a forked child just before it execs CMDLINE. Appends "PID START
# DISPLAY CMDLINE" to the session's record (for the watchdog) and to the state file (for the next session), so a
# process exists only once its record does: a SIGKILL of the script at any point of the startup can't orphan it.
proc_self_record() {
  local me=$BASHPID
  printf '%s %s %s %s\n' "$me" "$(proc_start "$me")" "$1" "$2" | tee -a "$STATE_DIR/private-display" >>"$3"
}
# free_display_number: the first :N from PRIV_DISPLAY_MIN with no lock file and no socket.
free_display_number() {
  local n
  for ((n = PRIV_DISPLAY_MIN; n < PRIV_DISPLAY_MIN + 100; n++)); do
    [ -e "/tmp/.X$n-lock" ] || [ -e "/tmp/.X11-unix/X$n" ] || { echo "$n"; return 0; }
  done
  return 1
}
# The watchdog ($1 = this script's "pid:start", $2 = the session's record of the processes it forked, one
# "PID START DISPLAY CMDLINE" line each, written by each child before it execs). Once the script is gone it stops each
# recorded process whose start time and command line still match, newest first: the server before its host-window
# keeper (an Xephyr whose host window vanishes first exits without removing its socket).
# shellcheck disable=SC2016 # expanded by the watchdog shell, not here
readonly WATCHDOG_SH='
trap "" INT HUP
st() { sed "s/^.*) //" "/proc/$1/stat" 2>/dev/null | cut -d" " -f20; }
cmd() { tr "\0" " " <"/proc/$1/cmdline" 2>/dev/null | sed "s/ \$//"; }
same() { [ -n "$2" ] && [ -d "/proc/$1" ] && [ "$(st "$1")" = "$2" ] && [ "$(cmd "$1")" = "$3" ]; }
while [ "$(st "${1%%:*}")" = "${1#*:}" ]; do sleep 2; done
sleep 1
tac "$2" 2>/dev/null | while read -r pid start n c; do
  same "$pid" "$start" "$c" && kill -TERM "$pid"
  i=0; while same "$pid" "$start" "$c" && [ $i -lt 50 ]; do sleep 0.1; i=$((i + 1)); done
  same "$pid" "$start" "$c" && kill -KILL "$pid"
done
'

# display_backend_choice: the backend TAKX_SESSION_DISPLAY asks for and this machine has: xvfb, xephyr or real.
display_backend_choice() {
  case $SESSION_DISPLAY_MODE in
    real) echo real ;;
    xvfb) command -v Xvfb >/dev/null 2>&1 && echo xvfb || echo real ;;
    xephyr) command -v Xephyr >/dev/null 2>&1 && [ -n "$OWNER_DISPLAY" ] && echo xephyr || echo real ;;
    *) if command -v Xvfb >/dev/null 2>&1; then echo xvfb
       elif command -v Xephyr >/dev/null 2>&1 && [ -n "$OWNER_DISPLAY" ]; then echo xephyr
       else echo real; fi ;;
  esac
}

# owner_display_env: DISPLAY and XAUTHORITY back to the owner's (the owner's TAKX never starts on the private display).
owner_display_env() {
  if [ -n "$OWNER_DISPLAY" ]; then export DISPLAY=$OWNER_DISPLAY; else unset DISPLAY; fi
  if [ -n "$OWNER_XAUTH_SET" ]; then export XAUTHORITY=$OWNER_XAUTH; else unset XAUTHORITY; fi
}

# private_display_start: choose the backend and start the private X server (DISPLAY/XAUTHORITY then point at it). With
# no backend installed, the owner's display with a loud warning. Returns EXIT_DISPLAY if the server didn't start,
# EXIT_NO_RESULTS at the cap.
private_display_start() {
  local want
  want=$(display_backend_choice)
  if [ "$want" = real ] && [ -z "$OWNER_DISPLAY" ]; then
    # No private display and no DISPLAY (#253): nothing for TAKX to run on, and Xephyr can't nest without a host
    # display. The owner's desktop is not looked for (e.g. :0 from gnome-shell's environment): DISPLAY unset is how
    # a caller keeps the session off the desktop, so the session refuses before TAKX or anything of the owner's is
    # touched, instead of crashing on the unset DISPLAY later.
    local why
    case $SESSION_DISPLAY_MODE in
      real) why="TAKX_SESSION_DISPLAY=real" ;;
      xephyr) why="TAKX_SESSION_DISPLAY=xephyr, and Xephyr needs a host display" ;;
      xvfb) why="Xvfb is not on PATH" ;;
      *) why="Xvfb is not on PATH"
         command -v Xephyr >/dev/null 2>&1 && why="$why, and Xephyr is installed but needs a host display" ;;
    esac
    log "NO DISPLAY: no private display and DISPLAY is not set ($why). Install Xvfb (sudo apt install xvfb), or set DISPLAY to the owner's display so Xephyr can run in a never-mapped window. TAKX is not started (exit $EXIT_DISPLAY)"
    return "$EXIT_DISPLAY"
  fi
  if [ "$want" = real ]; then
    DISPLAY_BACKEND=real
    if [ "$SESSION_DISPLAY_MODE" = real ]; then
      log "display backend: real (TAKX_SESSION_DISPLAY=real): the session's TAKX runs on the owner's display ${OWNER_DISPLAY:-<unset>}"
    else
      private_display_warn "no Xvfb$( [ "$SESSION_DISPLAY_MODE" = auto ] && echo " or Xephyr") on PATH (TAKX_SESSION_DISPLAY=$SESSION_DISPLAY_MODE)"
    fi
    return 0
  fi
  local rc=0
  private_display_launch "$want" || rc=$?
  [ "$rc" = 0 ] && return 0
  DISPLAY_BACKEND=""
  [ "$rc" = 2 ] && return "$EXIT_NO_RESULTS" # the cap, logged
  # No fallback to the owner's desktop (#241): an installed backend that can't start is an environment failure, and
  # the desktop is what the private display exists to keep TAKX off (#126).
  log "private display: the $want server did not start (see $OUT/private-display/); TAKX is not started (exit $EXIT_DISPLAY)"
  return "$EXIT_DISPLAY"
}
private_display_warn() {
  warn "**************************************************************************************************"
  warn "NO PRIVATE DISPLAY: $1. The session's TAKX runs on the owner's desktop (${OWNER_DISPLAY:-<unset>}),"
  warn "where starting and stopping TAKX windows has coincided with gnome-shell crashes (#126). Install Xvfb:"
  warn "  sudo apt install xvfb"
  warn "**************************************************************************************************"
}

# private_display_launch xvfb|xephyr: start the server on a free display number (-displayfd) with its own cookie.
private_display_launch() {
  local kind=$1 dir=$OUT/private-display cookie n="" t0 win="" args=() try
  mkdir -p "$dir" || return 1
  PRIV_STARTS=$((PRIV_STARTS + 1))
  local auth=$dir/xauthority fdfile=$dir/display-number.$PRIV_STARTS record=$dir/processes.$PRIV_STARTS
  cookie=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
  if ! command -v xauth >/dev/null 2>&1; then log "private display: xauth is missing"; return 1; fi
  if [ "$kind" = xvfb ]; then
    args=(Xvfb -screen 0 "${PRIV_SCREEN}x24")
  else
    if [ "$(owner_display_state)" != yes ]; then log "private display: Xephyr needs the owner's display ${OWNER_DISPLAY:-<unset>}, which is not answering"; return 1; fi
    args=(Xephyr -no-host-grab -title "takx-session private display")
    # A host window that is never mapped: Xephyr draws into it, the window manager never manages it, nothing appears
    # on the owner's desktop and nothing takes focus. Without python3, Xephyr's own (mapped) window is used.
    if command -v python3 >/dev/null 2>&1; then
      local keeper=(python3 "$SCRIPT_DIR/x-host-window.py" "${PRIV_SCREEN%x*}" "${PRIV_SCREEN#*x}")
      private_display_watchdog "$record"
      PRIV_HOST_CMD=$(cmd_line "${keeper[@]}")
      (proc_self_record - "$PRIV_HOST_CMD" "$record"; owner_display_env
        exec setsid "${keeper[@]}" </dev/null >"$dir/host-window.$PRIV_STARTS" 2>&1 9>&-) &
      PRIV_HOST_PID=$! PRIV_HOST_START=$(proc_start $!)
      t0=$(now)
      while [ $(($(now) - t0)) -lt 10 ] && proc_running "$PRIV_HOST_PID" "$PRIV_HOST_START"; do
        win=$(grep -m1 -o '^0x[0-9a-f]*$' "$dir/host-window.$PRIV_STARTS" 2>/dev/null) && break
        sleep 0.1
      done
    fi
    # -parent applies to the -screen after it; after it, it would add a second (mapped) screen.
    if [ -n "$win" ]; then
      args+=(-parent "$win" -screen "$PRIV_SCREEN")
    else
      args+=(-screen "$PRIV_SCREEN")
      [ -n "$PRIV_HOST_PID" ] && proc_stop "$PRIV_HOST_PID" "$PRIV_HOST_START" "$PRIV_HOST_CMD"; PRIV_HOST_PID=""
      warn "private display: no never-mapped host window (python3 missing or failed: $(head -c 200 "$dir/host-window.$PRIV_STARTS" 2>/dev/null)); Xephyr's window appears on the owner's desktop"
    fi
  fi
  # A display number from PRIV_DISPLAY_MIN up, never one the desktop uses (:0, :1, ... while it is down, review round
  # 1 on PR #130): the first with neither a lock file nor a socket. -displayfd only says when the server is ready. If
  # another server takes the number first, the next free one is tried.
  # Every step is bounded (#241): each try waits at most DISPLAY_START_WAIT seconds, and never past the cap; a server
  # that didn't start is killed and reaped (bounded); after PRIV_TRIES tries the session gives up (exit 6).
  local wait_s
  for ((try = 1; try <= PRIV_TRIES; try++)); do
    wait_s=$(time_left)
    if [ "$wait_s" -le 0 ]; then
      CAP_HIT=1; log "session cap (${CAP}s) hit while starting the private display (try $try)"; private_display_kill; return 2
    fi
    [ "$wait_s" -le "$DISPLAY_START_WAIT" ] || wait_s=$DISPLAY_START_WAIT
    n=$(free_display_number) || { log "private display: no free display number in :$PRIV_DISPLAY_MIN-:$((PRIV_DISPLAY_MIN + 99))"; private_display_kill; return 1; }
    rm -f "$auth" "$fdfile"
    timeout -k 2 5 xauth -q -f "$auth" add ":$n" . "$cookie" 2>/dev/null || { log "private display: xauth failed"; private_display_kill; return 1; }
    # Its own session, so a Ctrl-C in the terminal doesn't take the display down before cleanup has stopped TAKX.
    local server=("${args[@]}" ":$n" -displayfd 3 -auth "$auth" -nolisten tcp -noreset)
    private_display_watchdog "$record"
    PRIV_PID_CMD=$(cmd_line "${server[@]}")
    (proc_self_record "$n" "$PRIV_PID_CMD" "$record"; if [ "$kind" = xephyr ]; then owner_display_env; fi
      exec setsid "${server[@]}" </dev/null >>"$dir/server.log" 2>&1 3>"$fdfile" 9>&-) &
    PRIV_PID=$! PRIV_PID_START=$(proc_start $!)
    t0=$(now)
    while [ $(($(now) - t0)) -lt "$wait_s" ] && proc_running "$PRIV_PID" "$PRIV_PID_START"; do
      grep -q -x "$n" "$fdfile" 2>/dev/null && break
      sleep 0.1
    done
    grep -q -x "$n" "$fdfile" 2>/dev/null && proc_running "$PRIV_PID" "$PRIV_PID_START" && break
    log "private display: $kind did not start on :$n within ${wait_s}s (try $try/$PRIV_TRIES): $(proc_running "$PRIV_PID" "$PRIV_PID_START" && echo "still running, killed" || echo exited); $(tail -n 2 "$dir/server.log" 2>/dev/null | tr '\n' ' ')"
    proc_signal KILL "$PRIV_PID" "$PRIV_PID_START" "$PRIV_PID_CMD"
    proc_reap "$PRIV_PID" "$PRIV_PID_START" 50 || {
      warn "private display: the server of try $try (pid $PRIV_PID) has not exited; it is stopped again at the end"
      PRIV_STRAYS+=("$PRIV_PID $PRIV_PID_START")
    }
    PRIV_PID=""
  done
  if [ -z "$PRIV_PID" ]; then
    log "private display: $kind did not start in $PRIV_TRIES tries (see $dir/server.log)"
    private_display_kill; return 1
  fi
  export DISPLAY=:$n XAUTHORITY=$auth
  DISPLAY_BACKEND=$kind
  PRIV_DISPLAYS+=(":$n")
  t0=$(now)
  until display_reachable; do
    if [ $(($(now) - t0)) -ge 10 ] || ! proc_running "$PRIV_PID" "$PRIV_PID_START"; then
      log "private display: $kind on :$n does not accept connections"; private_display_kill; owner_display_env; DISPLAY_BACKEND=""; return 1
    fi
    sleep 0.2
  done
  # Every signal checks the command line recorded before the fork; warn if the server's is not that one.
  [ "$(proc_cmd "$PRIV_PID")" = "$PRIV_PID_CMD" ] || warn "private display: pid $PRIV_PID's command line is not the expected one; only this session stops it (as its own child), its watchdog won't ($(proc_cmd "$PRIV_PID" | cut -c1-120))"
  log "display backend: $kind, private display $DISPLAY (${PRIV_SCREEN}, pid $PRIV_PID$( [ -n "$PRIV_HOST_PID" ] && echo ", in never-mapped host window $win on $OWNER_DISPLAY, keeper pid $PRIV_HOST_PID"), watchdog pid $PRIV_WATCH_PID); the owner's display ${OWNER_DISPLAY:-<unset>} is not used by the session's TAKX"
  return 0
}

# private_display_watchdog RECORD: start the watchdog, before the launch forks anything (review round 2 on PR #130: a
# SIGKILL during startup orphaned the server). Its own session (a SIGKILL of the script's process group doesn't reach
# it), no lock fd. When this script is gone it stops what RECORD lists, if still the same processes. Cleanup SIGKILLs it
# before stopping the server itself.
private_display_watchdog() {
  [ -z "$PRIV_WATCH_PID" ] || return 0
  : >"$1"
  local me
  me="$$:$(proc_start "$$")"
  PRIV_WATCH_CMD=$(cmd_line bash -c "$WATCHDOG_SH" takx-session-watchdog "$me" "$1")
  setsid bash -c "$WATCHDOG_SH" takx-session-watchdog "$me" "$1" </dev/null >/dev/null 2>&1 9>&- &
  PRIV_WATCH_PID=$! PRIV_WATCH_START=$(proc_start $!)
}

# private_display_kill: stop the private server and its host window (SIGTERM, SIGKILL after 5 s). Each signal only if
# the pid's start time and command line still match (the process may have died and its pid been reused).
private_display_kill() {
  if [ -n "$PRIV_WATCH_PID" ]; then
    proc_signal KILL "$PRIV_WATCH_PID" "$PRIV_WATCH_START" "$PRIV_WATCH_CMD"; proc_reap "$PRIV_WATCH_PID" "$PRIV_WATCH_START" 20
  fi
  PRIV_WATCH_PID=""
  [ -n "$PRIV_PID" ] && proc_stop "$PRIV_PID" "$PRIV_PID_START" "$PRIV_PID_CMD"
  [ -n "$PRIV_HOST_PID" ] && proc_stop "$PRIV_HOST_PID" "$PRIV_HOST_START" "$PRIV_HOST_CMD"
  PRIV_PID=""; PRIV_HOST_PID=""
  # A failed try's server that hadn't exited (only this script's own child is signalled: proc_ours). If one still
  # runs, the record stays, for the next session's private_display_leftover.
  local s sp ss keep=0
  for s in "${PRIV_STRAYS[@]+"${PRIV_STRAYS[@]}"}"; do
    read -r sp ss <<<"$s"
    proc_ours "$sp" "$ss" && kill -KILL "$sp" 2>/dev/null
    proc_reap "$sp" "$ss" 20 || keep=1
  done
  PRIV_STRAYS=()
  [ "$keep" = 1 ] || rm -f "$STATE_DIR/private-display"
}

# private_display_stop: at the end of the session (every exit path) or before a restart; DISPLAY goes back to the owner's.
private_display_stop() {
  if [ -z "$PRIV_PID" ]; then
    # Between tries, or after the last failed one (#241): the watchdog, a host-window keeper or a stray may still run.
    if [ -n "$PRIV_WATCH_PID$PRIV_HOST_PID" ] || [ ${#PRIV_STRAYS[@]} -gt 0 ]; then private_display_kill; fi
    return 0
  fi
  owner_display_check force
  # DISPLAY may be unset here: a server forked but not yet up when the session ended has not been exported (#241).
  local d=${DISPLAY:-<unset>}
  private_display_kill
  owner_display_env
  log "private display $d ($DISPLAY_BACKEND) stopped"
}

# private_display_alive: the private server process is still running.
private_display_alive() { proc_running "$PRIV_PID" "$PRIV_PID_START"; }

# private_display_restart: after the private display was lost (#59 retry), a new server on a new display. Xephyr
# needs the owner's display, so a lost owner display is waited for first (bounded like any lost display).
private_display_restart() {
  local kind=$DISPLAY_BACKEND
  log "the private display $DISPLAY is gone; starting a new $kind server for the retry"
  owner_display_check force
  private_display_kill
  owner_display_env
  if [ "$kind" = xephyr ] && [ "$(owner_display_state)" != yes ]; then
    # The Xephyr limit (#126): its host, the owner's desktop, went away. Unless the desktop comes back in time this ends
    # as DISPLAY-LOST (exit 6), an environment failure, not one of the code under test. Xvfb doesn't have this limit.
    OWNER_LOST=1
    warn "the owner's display $OWNER_DISPLAY is gone, and Xephyr needs it: waiting for the desktop, else DISPLAY-LOST (an environment failure, not the code under test). Install Xvfb (sudo apt install xvfb) so sessions don't depend on the desktop"
    wait_for_display || return 1
  fi
  private_display_launch "$kind"
}

# A leftover private server (and host-window keeper) from a session that died without cleanup and whose watchdog
# died too (a SIGKILL of everything), at any point after the fork (each child records itself before it execs). Newest
# record first (the server before its keeper). Only a process whose pid, start time and command line all match the
# record is signalled, checked again before each signal; anything else with that pid is a reused pid and is left alone
# (review round 1 on PR #130).
private_display_leftover() {
  local pid st n cmd lock
  [ -f "$STATE_DIR/private-display" ] || return 0
  while read -r pid st n cmd; do
    [[ $pid =~ ^[0-9]+$ && $n =~ ^([0-9]+|-)$ ]] || continue
    if proc_matches "$pid" "$st" "$cmd"; then
      log "stopping a leftover private display process of an earlier session (pid $pid, :$n: $cmd)"
      proc_stop "$pid" "$st" "$cmd"
      sleep 0.2
    elif [ -d "/proc/$pid" ] && [ -n "$(proc_cmd "$pid")" ]; then
      log "pid $pid from the leftover private display record is now another process ($(proc_cmd "$pid" | cut -c1-80)); left alone"
    fi
    # A server that was SIGKILLed leaves its lock file and socket; only ones whose lock names that (dead) pid go.
    lock=/tmp/.X$n-lock
    if [ "$n" != - ] && [ -f "$lock" ] && [ "$(tr -d ' \n' <"$lock" 2>/dev/null)" = "$pid" ] && [ ! -d "/proc/$pid" ]; then
      rm -f "$lock" "/tmp/.X11-unix/X$n" && log "removed the stale lock and socket of :$n"
    fi
  done < <(tac "$STATE_DIR/private-display")
  rm -f "$STATE_DIR/private-display"
}

# owner_display_state / owner_display_fp: the owner's display, whatever DISPLAY is now.
owner_display_state() { (owner_display_env; display_state); }

# owner_display_problem: why the owner's TAKX could not be started on the owner's display now, or nothing (#256). The
# same two things launch_takx owner (and owner_takx_spawn) need: DISPLAY set, and a display that accepts connections
# (one that is only slow still counts, as there).
owner_display_problem() {
  if [ -z "$OWNER_DISPLAY" ]; then echo "DISPLAY is not set"; return 0; fi
  [ "$(owner_display_state)" = no ] && echo "the owner's display $OWNER_DISPLAY does not accept connections"
  return 0
}
# owner_display_refuse WHAT HINT [EXIT-NOTE]: every path that stops the owner's TAKX meaning to start it again (--hold, a classic
# session that will restart it) checks first that it can (#256). Without the owner's display the restart would be
# refused after the stop and leave the owner without TAKX, so this refuses (return 1) before anything is stopped or
# changed, and says so.
owner_display_refuse() {
  local why
  why=$(owner_display_problem)
  [ -n "$why" ] || return 0
  log "NO OWNER DISPLAY: $why, so the owner's TAKX could not be started again by $1. Nothing was stopped or changed; the owner's TAKX is left as it is${3- (exit $EXIT_DISPLAY)}. Set DISPLAY (and XAUTHORITY) to the owner's desktop, for example DISPLAY=:0$2"
  return 1
}
# owner_restart_due: will this classic session restart the owner's TAKX in cleanup? --restore always, or auto with the
# owner's TAKX pending from an earlier session or running now (any TAKX but a leftover the state file records as a
# session's, as stop_takx counts it).
owner_restart_due() {
  local pid rec=""
  [ "$RESTORE" = always ] && return 0
  [ "$RESTORE" = auto ] || return 1
  [ "$OWNER_WAS_RUNNING" = 1 ] && return 0
  [ -f "$STATE_DIR/takx" ] && rec=$(cat "$STATE_DIR/takx" 2>/dev/null)
  for pid in $(takx_pids); do [ "$rec" = "$pid session" ] || return 0; done
  return 1
}
owner_display_fp() {
  [ -n "$OWNER_DISPLAY" ] || { echo "-"; return; }
  (owner_display_env; echo "sock=$(display_sock) wm=$(display_wm) procs=$(display_procs)")
}
# owner_display_check [force]: at most every 5 s while the session waits (or now with force), with a private display:
# did the owner's desktop change (X server replaced, window manager or gnome-shell restarted)? Logged once per change,
# never a failure: the session's TAKX doesn't depend on it (with Xephyr, a lost owner X server takes the private
# display with it, and that is handled as a lost display of the session).
owner_display_check() {
  [ -n "$PRIV_PID" ] && [ -n "$OWNER_FP" ] && [ "$OWNER_FP" != - ] || return 0
  [ "${1:-}" = force ] || [ $(($(now) - OWNER_LAST_CHECK)) -ge 5 ] || return 0
  OWNER_LAST_CHECK=$(now)
  local fp why="" f
  fp=$(owner_display_fp)
  for f in sock wm procs; do
    [ "$(fp_field "$OWNER_FP" $f)" != "$(fp_field "$fp" $f)" ] && why="$why; $f $(fp_field "$OWNER_FP" $f) -> $(fp_field "$fp" $f)"
  done
  [ -n "$why" ] || return 0
  OWNER_CHANGES=$((OWNER_CHANGES + 1))
  warn "the owner's desktop display $OWNER_DISPLAY changed during the session (${why#; }): a desktop crash or restart. The session's TAKX runs on the private display $DISPLAY ($DISPLAY_BACKEND) and carries on; not a session failure"
  {
    printf '# %s owner display %s changed: %s\nbefore: %s\nafter:  %s\n' "$(date -u +%FT%TZ)" "$OWNER_DISPLAY" "${why#; }" "$OWNER_FP" "$fp"
    timeout 10 journalctl --no-pager -o short-iso --since "@$START_TS" 2>/dev/null |
      grep -E 'GNOME Shell crashed|libmutter:ERROR|Bail out|org\.gnome\.Shell@.*(exited|Failed|Starting)|gnome-session-failed' | tail -n 20 || true
    echo
  } >>"$OUT/owner-display.txt" 2>&1
  OWNER_FP=$fp
}

# ---------------------------------------------------------------------------------------- plugins

declare -A BASE_SHA=()
load_baseline() {
  local sha name
  while read -r sha name; do
    case $sha in ''|'#'*) continue ;; esac
    BASE_SHA[$name]=$sha
  done <"$BASELINE"
}

sha_of() { sha256sum "$1" | cut -d' ' -f1; }

installed_sha() { # sha recorded when a session installed jar $1, or empty
  [ -f "$INSTALLED" ] || return 0
  awk -v n="$1" '$2 == n { s = $1 } END { if (s) print s }' "$INSTALLED"
}

# The owner's plugins (#244). A classic session runs its TAKX on the baseline plus the jars under test, so at its start
# it records every jar in plugins/ (owner_plugins_snapshot) and sets the owner's own jars (every jar not in the
# baseline) aside; before the owner's TAKX starts again, owner_plugins_restore puts exactly those back and checks
# plugins/ against the record. The record, the list of jars under test ($INSTALLED) and the jars set aside are all on
# disk under ~/.local/state/takx-reactive, never in /tmp, which a reboot empties. So a session that is SIGKILLed mid-run
# is put right by the next session, --hold or a waiter (launch_takx owner) before the owner's TAKX starts, even after a
# reboot. Until plugins/ matches the record again, the owner's TAKX is never started; nor while a set-aside dir holds
# jars without a record (owner_plugins_orphans).
#   $OWNER_PLUGINS/listing  every jar in plugins/ at the start: "sha256 size mtime name", sorted by name
#   $OWNER_PLUGINS/aside    the directory the owner's jars were moved to ($QUARANTINE_DIR/<UTC>-owner-plugins-<pid>)
#   $OWNER_PLUGINS/pid      the session that took it
#   $OWNER_PLUGINS/heartbeat touched every $OWNER_PLUGINS/heartbeat-secs seconds while that session runs (#249)
OWNER_PLUGINS=$OWNER_STATE_DIR/owner-plugins
OWNER_PLUGINS_JARS=""     # jars in plugins/ when this session started (summary.json ownerPlugins)
OWNER_PLUGINS_ASIDE=""    # of which the owner's own, set aside for the session
OWNER_PLUGINS_DIR=""      # where they were set aside
OWNER_PLUGINS_OK=""       # true once plugins/ matched the record again, false if it could not be put back
OWNER_HB_PID="" OWNER_HB_START="" OWNER_HB_CMD="" # this session's heartbeat process
OWNER_KILLED_UNTIL=""     # in a recovery: a jar that changed (ctime) after this time is the owner's (owner_jar_after_kill)

# The heartbeat ($1 = this script's "pid:start", $2 = the record dir, $3 = seconds): while this script runs and the
# record is still its own, touch $2/heartbeat (never creating it), then sleep. It checks right before each touch, so
# once the script is gone (a SIGKILL) it touches nothing more and exits within $3 seconds. Its own session, no lock fd.
# shellcheck disable=SC2016 # expanded by the heartbeat shell, not here
readonly HEARTBEAT_SH='
trap "" INT HUP
st() { sed "s/^.*) //" "/proc/$1/stat" 2>/dev/null | cut -d" " -f20; }
while [ "$(st "${1%%:*}")" = "${1#*:}" ] && [ "$(cat "$2/pid" 2>/dev/null)" = "${1%%:*}" ]; do
  touch -c "$2/heartbeat"; sleep "$3"
done
'
owner_heartbeat_start() {
  local me
  me="$$:$(proc_start "$$")"
  OWNER_HB_CMD=$(cmd_line bash -c "$HEARTBEAT_SH" takx-session-heartbeat "$me" "$OWNER_PLUGINS" "$HEARTBEAT_SECS")
  setsid bash -c "$HEARTBEAT_SH" takx-session-heartbeat "$me" "$OWNER_PLUGINS" "$HEARTBEAT_SECS" </dev/null >/dev/null 2>&1 8>&- 9>&- &
  OWNER_HB_PID=$! OWNER_HB_START=$(proc_start $!)
}
# owner_heartbeat_check (during every wait, via display_check_server): at most once an interval, the session touches the
# heartbeat itself too, and restarts the heartbeat process if it died early, so a stale heartbeat can't make a --cmd's
# jar look like one the owner added after a kill (#251 review).
OWNER_HB_LAST=0
owner_heartbeat_check() {
  [ -n "$OWNER_HB_PID" ] || return 0
  [ $(($(now) - OWNER_HB_LAST)) -ge "$HEARTBEAT_SECS" ] || return 0
  OWNER_HB_LAST=$(now)
  [ "$(cat "$OWNER_PLUGINS/pid" 2>/dev/null)" = "$$" ] || return 0
  touch -c "$OWNER_PLUGINS/heartbeat"
  if ! proc_running "$OWNER_HB_PID" "$OWNER_HB_START"; then
    warn "the heartbeat process (pid $OWNER_HB_PID) ended early; starting it again"
    proc_reap "$OWNER_HB_PID" "$OWNER_HB_START" 5
    owner_heartbeat_start
  fi
}
owner_heartbeat_stop() {
  [ -n "$OWNER_HB_PID" ] || return 0
  proc_signal KILL "$OWNER_HB_PID" "$OWNER_HB_START" "$OWNER_HB_CMD"; proc_reap "$OWNER_HB_PID" "$OWNER_HB_START" 20
  OWNER_HB_PID=""
}

# owner_jar_after_kill FILE: in a recovery, FILE's ctime is later than OWNER_KILLED_UNTIL, so it changed after the
# killed session's last heartbeat plus two intervals and the margin: after the kill, by the owner (#249). ctime, not mtime: cp -p, mv,
# rsync -t or unzip keep an old mtime, but the kernel sets ctime on every write and rename and nothing sets it back.
owner_jar_after_kill() {
  [ -n "$OWNER_KILLED_UNTIL" ] || return 1
  awk -v c="$(stat -c %.9Z -- "$1" 2>/dev/null)" -v u="$OWNER_KILLED_UNTIL" 'BEGIN { exit !(c != "" && c + 0 > u + 0) }'
}

# jar_line FILE: "sha256 size mtime(ns) name", one line of a listing. plugins_listing DIR: every jar in DIR, by name.
jar_line() { printf '%s %s %s\n' "$(sha_of "$1")" "$(stat -c '%s %.9Y' -- "$1")" "${1##*/}"; }
plugins_listing() {
  local f
  for f in "$1"/*.jar; do [ -f "$f" ] && jar_line "$f"; done | LC_ALL=C sort -t' ' -k4
}

# owner_plugins_snapshot: record plugins/ before this session changes it. Called with the lock held, no TAKX running
# and no earlier record left (owner_plugins_restore ran first). The record is complete before anything is moved: it is
# written to a temp dir and renamed into place.
owner_plugins_snapshot() {
  local tmp=$OWNER_PLUGINS.tmp-$$ aside
  if [ -e "$OWNER_PLUGINS" ]; then log "an earlier record of the owner's plugins is still in $OWNER_PLUGINS; not taking a new one"; return 1; fi
  owner_plugins_orphans || return 1
  mkdir -p "$OWNER_STATE_DIR" || { log "cannot create $OWNER_STATE_DIR"; return 1; }
  aside=$QUARANTINE_DIR/$(date -u +%Y%m%dT%H%M%SZ)-owner-plugins-$$
  rm -rf -- "$OWNER_PLUGINS".tmp-* # a record a killed session never finished (nothing was moved yet)
  mkdir -p "$tmp" && plugins_listing "$PLUGINS_DIR" >"$tmp/listing" && printf '%s\n' "$aside" >"$tmp/aside" && echo "$$" >"$tmp/pid" &&
    echo "$HEARTBEAT_SECS" >"$tmp/heartbeat-secs" && echo "$HEARTBEAT_MARGIN" >"$tmp/heartbeat-margin" && : >"$tmp/heartbeat" &&
    mv -T -- "$tmp" "$OWNER_PLUGINS" || { log "could not record plugins/ in $OWNER_PLUGINS"; rm -rf -- "$tmp"; return 1; }
  owner_heartbeat_start
  cp "$OWNER_PLUGINS/listing" "$OUT/plugins-before.txt" 2>/dev/null
  OWNER_PLUGINS_DIR=$aside
  OWNER_PLUGINS_JARS=$(wc -l <"$OWNER_PLUGINS/listing")
  OWNER_PLUGINS_ASIDE=$(cut -d' ' -f4- "$OWNER_PLUGINS/listing" | while IFS= read -r n; do [ -n "${BASE_SHA[$n]:-}" ] || echo "$n"; done | wc -l)
  log "plugins/ before the session: $OWNER_PLUGINS_JARS jars, $OWNER_PLUGINS_ASIDE of them the owner's own beside the baseline (record: $OWNER_PLUGINS/listing); they are set aside in $aside/ and put back before the owner's TAKX starts again"
}

# owner_jar_listed NAME SHA: the record of plugins/ has this jar (only while a session has the owner's jars set aside).
owner_jar_listed() {
  [ -f "$OWNER_PLUGINS/listing" ] && awk -v n="$1" -v s="$2" '{ name = $0; sub(/^[^ ]+ [^ ]+ [^ ]+ /, "", name) } name == n && $1 == s { f = 1 } END { exit !f }' "$OWNER_PLUGINS/listing"
}

# owner_plugins_restore: put plugins/ back as owner_plugins_snapshot recorded it, and check it. Jars under test are
# removed, the owner's jars are moved back from where they were set aside (same files: names, bytes and mtimes), then
# the listing must equal the record. Only then is the record removed. If it doesn't match, it says so loudly and keeps
# the record and what is set aside, and returns 1: the owner's TAKX is then not started (launch_takx owner). No record:
# nothing to do. Idempotent, so a restore cut short (SIGKILL) is simply done again.
# A jar that wasn't there at the start and isn't a jar under test is, in the session's own cleanup, something its run
# added (a --cmd, a hand-over command): moved to quarantine. In a recovery (the record is a killed session's), such a jar
# (or an owner's jar whose bytes changed while its copy was set aside) is either the killed session's --cmd's doing or
# the owner's, installed or upgraded by hand after the kill. Which one is decided by when it last changed (#249): after
# the killed session's last heartbeat plus two intervals and a margin (owner_jar_after_kill), it is the owner's and stays (an
# upgraded jar's old copy goes to quarantine instead of over it), warned about and counted as expected in the check;
# otherwise it is the killed session's and goes to quarantine like in the session's own cleanup, and the owner's copy
# goes back. Nothing is deleted either way, and a record with no heartbeat (taken before #249) keeps nothing unknown.
owner_plugins_restore() {
  owner_heartbeat_stop
  [ -e "$OWNER_PLUGINS" ] || return 0
  local aside pid f name cur q d recover=0 drop="" extra="" expected
  aside=$(cat "$OWNER_PLUGINS/aside" 2>/dev/null)
  pid=$(cat "$OWNER_PLUGINS/pid" 2>/dev/null)
  if [ ! -f "$OWNER_PLUGINS/listing" ] || [ -z "$aside" ]; then
    warn "PLUGINS NOT RESTORED: the record of the owner's plugins in $OWNER_PLUGINS is incomplete; check $QUARANTINE_DIR/*-owner-plugins-* by hand. The owner's TAKX is not started until $OWNER_PLUGINS is gone"
    return 1
  fi
  OWNER_KILLED_UNTIL=""
  if [ "$pid" != "$$" ]; then
    recover=1
    warn "the session with pid ${pid:-?} set the owner's plugins aside in $aside/ and ended without putting them back (it was killed); putting them back now"
    # Its last sign of life: the heartbeat's mtime; it can have run for at most one more interval after it (#249).
    local hb secs margin
    hb=$(stat -c %.9Y -- "$OWNER_PLUGINS/heartbeat" 2>/dev/null)
    secs=$(cat "$OWNER_PLUGINS/heartbeat-secs" 2>/dev/null)
    margin=$(cat "$OWNER_PLUGINS/heartbeat-margin" 2>/dev/null)
    is_int "$margin" || margin=$HEARTBEAT_MARGIN
    if [ -n "$hb" ] && is_int "$secs"; then
      OWNER_KILLED_UNTIL=$(awk -v h="$hb" -v s="$secs" -v m="$margin" 'BEGIN { printf "%.9f", h + 2 * s + m }')
      log "the killed session's last heartbeat: $(date -u -d "@${hb%.*}" +%FT%TZ) (every ${secs}s, margin ${margin}s); a jar that changed after $(date -u -d "@${OWNER_KILLED_UNTIL%.*}" +%FT%TZ) is taken as the owner's, any other unknown or changed jar as the killed session's"
    else
      log "the killed session's record has no heartbeat: every unknown or changed jar is taken as the killed session's"
    fi
  fi
  if [ -n "$(takx_pids)" ]; then warn "a TAKX is still running; not putting the owner's plugins back yet"; return 1; fi
  q=$QUARANTINE_DIR/$(date -u +%Y%m%dT%H%M%SZ)
  for f in "$PLUGINS_DIR"/*.jar; do
    [ -e "$f" ] || [ -L "$f" ] || continue
    name=${f##*/}
    # Exactly as recorded (bytes, size, mtime): there before the session and never moved, or already put back.
    if [ -f "$f" ] && grep -qxF -- "$(jar_line "$f")" "$OWNER_PLUGINS/listing"; then continue; fi
    cur=$(sha_of "$f" 2>/dev/null)
    if [ -n "$cur" ] && [ "$(installed_sha "$name")" = "$cur" ]; then
      rm -f -- "$f" && log "removed jar under test $name"
    elif cut -d' ' -f4- "$OWNER_PLUGINS/listing" | grep -qxF -- "$name"; then
      if [ ! -e "$aside/$name" ] && [ ! -L "$aside/$name" ]; then
        : # recorded under this name but changed, with nothing set aside to put back instead: left as it is, for the check
      elif [ -f "$f" ] && [ -f "$aside/$name" ] && cmp -s -n "$(stat -c %s -- "$f")" -- "$f" "$aside/$name"; then
        rm -f -- "$f" && log "plugins/$name is a cut-short copy of the owner's jar in $aside/; removed, the jar goes back"
      elif [ "$recover" = 1 ] && [ -f "$f" ] && owner_jar_after_kill "$f"; then
        mkdir -p "$q" && mv -- "$aside/$name" "$q/" &&
          warn "plugins/$name changed since the killed session set the owner's copy aside: taken as the owner's new version and kept; the old copy is in $q/"
        drop+="$name"$'\n'; extra+="$(jar_line "$f")"$'\n'
      elif [ "$recover" = 1 ]; then
        mkdir -p "$q" && mv -- "$f" "$q/" && warn "plugins/$name changed while the killed session ran (not after its last heartbeat): taken as its --cmd's doing and moved to quarantine $q/, the owner's copy goes back. If you replaced it by hand, move it back from there"
      else
        mkdir -p "$q" && mv -- "$f" "$q/" && warn "plugins/$name was changed during the session; moved to quarantine $q/, the owner's copy goes back"
      fi
    elif [ "$recover" = 1 ] && [ -f "$f" ] && owner_jar_after_kill "$f"; then
      warn "plugins/$name was not there when the killed session started, is not a jar under test, and was added after the killed session's last heartbeat: taken as one the owner installed since, and kept"
      extra+="$(jar_line "$f")"$'\n'
    elif [ "$recover" = 1 ]; then
      mkdir -p "$q" && mv -- "$f" "$q/" && warn "plugins/$name was not there when the killed session started and was added while it ran (not after its last heartbeat): taken as its --cmd's doing and moved to quarantine $q/. If you installed it by hand, move it back from there"
    else
      mkdir -p "$q" && mv -- "$f" "$q/" && warn "jar $name was not in plugins/ before the session; moved to quarantine $q/"
    fi
  done
  if [ -d "$aside" ]; then
    for f in "$aside"/*.jar; do
      [ -e "$f" ] || [ -L "$f" ] || continue
      name=${f##*/}
      if [ -e "$PLUGINS_DIR/$name" ] || [ -L "$PLUGINS_DIR/$name" ]; then
        # plugins/ already has it as recorded (a move cut short across filesystems leaves the source behind).
        if cmp -s -- "$f" "$PLUGINS_DIR/$name"; then rm -f -- "$f" && log "removed a second copy of $name from $aside/"
        else mkdir -p "$q" && mv -- "$f" "$q/" && warn "$aside/$name differs from plugins/$name, which is as recorded; moved to quarantine $q/"; fi
        continue
      fi
      mv -n -- "$f" "$PLUGINS_DIR/$name" && log "put back the owner's jar $name"
    done
  fi
  expected=$( { DROP=$drop awk 'BEGIN { n = split(ENVIRON["DROP"], a, "\n"); for (i = 1; i <= n; i++) if (a[i] != "") D[a[i]] = 1 }
      { name = $0; sub(/^[^ ]+ [^ ]+ [^ ]+ /, "", name) } !(name in D)' "$OWNER_PLUGINS/listing"; printf '%s' "$extra"; } | LC_ALL=C sort -t' ' -k4)
  if d=$(diff <(printf '%s\n' "$expected") <(plugins_listing "$PLUGINS_DIR")); then
    log "plugins/ matches its listing from before the session ($(wc -l <"$OWNER_PLUGINS/listing") jars: names, sizes, mtimes, sha256s)$( [ -n "$extra" ] && echo ", with the owner's own changes since kept")"
    : >"$INSTALLED"
    rmdir -- "$aside" 2>/dev/null
    rm -rf -- "$OWNER_PLUGINS"
    return 0
  fi
  warn "PLUGINS NOT RESTORED: plugins/ differs from its listing before the session (< expected, > now; sha256 size mtime name):"
  printf '%s\n' "$d" | grep '^[<>]' | while IFS= read -r f; do log "  $f"; done
  warn "the owner's jars that could not be put back stay in $aside/, and the record in $OWNER_PLUGINS; the owner's TAKX is not started with a different plugin set. The next session, a waiter or --hold tries again. By hand: run \`flock $LOCK_FILE bash\` and, in that shell, put the jars back as listed in $OWNER_PLUGINS/listing, then rm -r $OWNER_PLUGINS and exit"
  return 1
}

# owner_plugins_orphans: a set-aside dir ($QUARANTINE_DIR/*-owner-plugins-*) that still holds jars but is not the one the
# record names: its record was lost (deleted by hand, or kept somewhere a reboot cleared before #244's review). Its jars
# are the owner's and plugins/ may hold jars under test, so nothing is recorded or started until it is sorted out by hand.
owner_plugins_orphans() {
  local d mine="" n bad=0
  [ -f "$OWNER_PLUGINS/aside" ] && mine=$(cat "$OWNER_PLUGINS/aside")
  for d in "$QUARANTINE_DIR"/*-owner-plugins-*; do
    [ -d "$d" ] && [ "$d" != "$mine" ] || continue
    n=$(find "$d" -mindepth 1 -maxdepth 1 | wc -l)
    [ "$n" -gt 0 ] || continue
    bad=1
    warn "PLUGINS NOT RESTORED: $d/ holds $n of the owner's jars that a session set aside, but there is no record of plugins/ for it ($OWNER_PLUGINS). plugins/ may still hold jars under test, so the owner's TAKX is not started and no session runs until this is put right by hand: run \`flock $LOCK_FILE bash\` and, in that shell, remove any jar under test from $PLUGINS_DIR/, move the jars from $d/ back into it, rmdir $d, then exit"
  done
  return $bad
}

# remove_jars_under_test: jars a session installed (recorded in $INSTALLED with their sha256) are removed.
# Used where no record of plugins/ exists, for jars left by a session that predates it.
remove_jars_under_test() {
  local f name sha
  [ -s "$INSTALLED" ] || return 0
  for f in "$PLUGINS_DIR"/*.jar; do
    [ -f "$f" ] || continue
    name=${f##*/}
    [ -n "${BASE_SHA[$name]:-}" ] && continue
    sha=$(installed_sha "$name")
    [ -n "$sha" ] && [ "$(sha_of "$f")" = "$sha" ] && rm -f -- "$f" && log "removed jar under test $name"
  done
  : >"$INSTALLED"
}

# baseline_jars_ok: every jar of the baseline is in plugins/, with the baseline's sha256.
baseline_jars_ok() {
  local name dest rc=0
  for name in "${!BASE_SHA[@]}"; do
    dest=$PLUGINS_DIR/$name
    if [ ! -f "$dest" ]; then
      log "baseline jar missing: $dest (reinstall TAKX 5.8.0 or restore it by hand)"; rc=1
    elif [ "$(sha_of "$dest")" != "${BASE_SHA[$name]}" ]; then
      log "baseline jar changed: $dest (sha256 differs from $BASELINE)"; rc=1
    fi
  done
  return $rc
}

# owner_plugins_ready: before the owner's TAKX starts (launch_takx owner) and at the end of a session: plugins/ is put
# back as it was before the session (a record left by this or a killed session), jars under test left without a record
# are removed, and the baseline jars are intact. The owner's own jars are never moved here.
owner_plugins_ready() {
  owner_plugins_restore || return 1
  owner_plugins_orphans || return 1
  remove_jars_under_test
  baseline_jars_ok
}

# reset_plugins (a classic session's start, after owner_plugins_snapshot): plugins/ := baseline. The owner's own jars
# (in the record) are set aside, to be put back by owner_plugins_restore; jars a session installed are removed (they
# are copies); the spike jar is moved to the spike checkout once; any other unknown jar is moved to quarantine.
reset_plugins() {
  local f name name_sha q
  for f in "$PLUGINS_DIR"/*.jar; do
    [ -e "$f" ] || continue
    name=$(basename "$f")
    [ -n "${BASE_SHA[$name]:-}" ] && continue
    name_sha=$(sha_of "$f")
    if [ -n "$OWNER_PLUGINS_DIR" ] && owner_jar_listed "$name" "$name_sha"; then
      mkdir -p "$OWNER_PLUGINS_DIR" && mv -n -- "$f" "$OWNER_PLUGINS_DIR/$name" && [ ! -e "$f" ] &&
        log "set aside the owner's jar $name for the session (in $OWNER_PLUGINS_DIR/)" || { log "could not set aside the owner's jar $name"; return 1; }
    elif [ -n "$(installed_sha "$name")" ] && [ "$(installed_sha "$name")" = "$name_sha" ]; then
      rm -f "$f" && log "removed jar under test $name"
    elif [ "$name" = "$SPIKE_JAR" ] && [ ! -e "$SPIKE_HOME/$SPIKE_JAR" ] && [ -d "$SPIKE_HOME" ]; then
      mv "$f" "$SPIKE_HOME/$SPIKE_JAR" && log "one-time migration: moved $name to $SPIKE_HOME/"
    else
      q=$QUARANTINE_DIR/$(date -u +%Y%m%dT%H%M%SZ)
      mkdir -p "$q" && mv "$f" "$q/" && warn "unknown jar $name moved to quarantine $q/"
    fi
  done
  : >"$INSTALLED"
  baseline_jars_ok
}

install_jars() {
  local j name sha
  for j in "${JARS[@]+"${JARS[@]}"}"; do
    name=$(basename "$j")
    if [ -n "${BASE_SHA[$name]:-}" ]; then log "--jar $name has the name of a stock plugin"; return 1; fi
    sha=$(sha_of "$j")
    # Record before copying, so a crash mid-copy still lets the next reset recognise the jar as ours.
    printf '%s %s\n' "$sha" "$name" >>"$INSTALLED"
    cp "$j" "$PLUGINS_DIR/$name.tmp-$$" && mv "$PLUGINS_DIR/$name.tmp-$$" "$PLUGINS_DIR/$name" || return 1
    log "installed $name ($sha)"
  done
}

xml_escape() { local s=$1; s=${s//&/&amp;}; s=${s//</&lt;}; s=${s//>/&gt;}; s=${s//\"/&quot;}; printf '%s' "$s"; }

# seed_data: a fresh ProjectData for this session. LocalProgramProperties.xml must exist up front:
# when TAKX has to create it, it also deletes every ProgramProperties* file (BareProgramEnvironment).
# The auto-start entries go in the user-changes file ProgramProperties.xml, node rx/program_user_changes/
# apps/configuration, which TAKX merges over rx/program and CoreAppManager reads at startup.
seed_data() {
  local pd=$DATA_DIR/ProjectData a
  rm -rf "$RESULTS_ROOT"
  mkdir -p "$pd" "$RESULTS_ROOT" || return 1
  cp "$TAKX_HOME/conf/DefaultProgramProperties.xml" "$pd/LocalProgramProperties.xml" || return 1
  {
    printf '%s\n' '<?xml version="1.0" encoding="UTF-8" standalone="no"?>' \
      '<!DOCTYPE preferences SYSTEM "http://java.sun.com/dtd/preferences.dtd">' \
      '<preferences EXTERNAL_XML_VERSION="1.0">' '  <root type="user">' '    <map/>' '    <node name="rx">' \
      '      <map/>' '      <node name="program_user_changes">' '        <map/>' '        <node name="apps">' \
      '          <map/>' '          <node name="configuration">' '            <map>'
    for a in "${APPS[@]+"${APPS[@]}"}"; do
      printf '              <entry key="%s" value="%s"/>\n' "$(xml_escape "$a")" "$APP_MODE"
    done
    printf '%s\n' '            </map>' '          </node>' '        </node>' '      </node>' '    </node>' '  </root>' \
      '</preferences>'
  } >"$pd/ProgramProperties.xml"
  if [ "$ISOLATED" = 1 ]; then iso_network_off "$pd/LocalProgramProperties.xml" || return 1; fi
}

# The owner's preference files are never edited (the session runs on its own ProjectData), but they are
# backed up and checked, and put back if anything changed them while the session's TAKX was up.
OWNER_DATA=""
owner_data_dir() {
  local d
  d=$(grep -h -o -- '-Dprojectdata.dir=.*' "$SRC_HOME/common.vmoptions" "$SRC_HOME/TAKX.vmoptions" 2>/dev/null | tail -n1 | cut -d= -f2-)
  echo "${d:-/usr/local/TAKX}/ProjectData"
}
backup_owner_prefs() {
  local f
  OWNER_DATA=$(owner_data_dir)
  mkdir -p "$OUT/owner-prefs-backup"
  for f in ProgramProperties.xml LocalProgramProperties.xml; do
    [ -f "$OWNER_DATA/$f" ] && cp -p "$OWNER_DATA/$f" "$OUT/owner-prefs-backup/$f"
  done
}
restore_owner_prefs() {
  local f
  [ -n "$OWNER_DATA" ] || return 0
  for f in ProgramProperties.xml LocalProgramProperties.xml; do
    [ -f "$OUT/owner-prefs-backup/$f" ] || continue
    if cmp -s "$OUT/owner-prefs-backup/$f" "$OWNER_DATA/$f"; then
      log "owner preference file unchanged: $OWNER_DATA/$f"
    else
      warn "owner preference file changed during the session; restoring $OWNER_DATA/$f"
      cp -p "$OUT/owner-prefs-backup/$f" "$OWNER_DATA/$f"
    fi
  done
}

# -------------------------------------------------------------------------------------- hand-over (#78)

# A hand-over session gives TAKX to a command (the CLI's `build --install`/`dev` under test) instead of starting it.
# Contract with the command (scripts/README.md, "Handing TAKX to a command"): TAKX_HOME is the install,
# TAKX_PROJECTDATA_DIR the -Dprojectdata.dir it must start TAKX with and edit instead of the owner's, XDG_STATE_HOME
# where it keeps its own state and backups. Before the command runs, the session snapshots the owner's ProjectData
# (a copy plus a manifest: every entry's type and mode, every file's sha256), plugins/ (a copy) and the install's
# file list. While it runs, every TAKX JVM is checked: one on any other ProjectData is SIGKILLed at once (a clean
# stop would save into that ProjectData) and fails the session. Afterwards (cleanup, with no TAKX running):
# plugins/ is put back exactly (what the command added is moved to <out>/handover/), anything it added elsewhere
# in the install is moved out too, a change to an existing install file fails the session (it can't be put back),
# and the owner's ProjectData is compared with its manifest: a difference fails the session and is undone from the
# copy. $STATE_DIR/handover marks a hand-over in progress, so a session that dies mid-hand-over (SIGKILL) is undone
# by the next session, --hold or a waiter before the owner's TAKX can start (handover_recover).
HANDOVER_SEEN=""        # TAKX pids the command started on the throw-away ProjectData
HANDOVER_STARTS=0
HANDOVER_LEFT=0         # the command left a TAKX running
HANDOVER_SNAPPED=0      # the snapshot is complete and the marker written
HANDOVER_OWNER_DATA=not-checked # identical, restored, NOT-restored, not-checked
HANDOVER_INSTALL_RESTORED=true  # false: the install outside plugins/ still differs from the snapshot
HANDOVER_INSTALL_DIFFERS=()     # the install paths that still differ
HANDOVER_VIOLATIONS=()  # what the command did that it must not (each fails the session)
HANDOVER_REMOVED=()     # what the command added to the install (moved out)
HANDOVER_PUT_BACK=()    # plugins/ entries it changed or removed (put back)
HANDOVER_RECOVER_FAILED="" # the marker of an earlier hand-over this session couldn't undo (reported once, #92)

handover_violation() { HANDOVER_VIOLATIONS+=("$1"); warn "HAND-OVER VIOLATION: $1"; }

# tree_manifest DIR [PRUNE...]: one line per entry, sorted by path: "<path>\t<type> <mode> <link target>", plus
# "<path>\tsha256 <hash>" for every regular file; PRUNE is a find expression for entries to leave out. Equal
# manifests = byte-identical trees (names, types, modes, contents). Hashing the whole install takes well under 1 s.
tree_manifest() {
  local d=$1; shift
  [ -d "$d" ] || { echo "(no directory)"; return 0; }
  local prune=(-false); [ $# -gt 0 ] && prune=("$@")
  (cd "$d" && {
    find . -mindepth 1 -regextype posix-extended \( "${prune[@]}" \) -prune -o -printf '%p\t%y %m %l\n'
    find . -mindepth 1 -regextype posix-extended \( "${prune[@]}" \) -prune -o -type f -print0 | xargs -0 -r -P4 -n200 sha256sum |
      sed 's/^\\\{0,1\}\([0-9a-f]\{64\}\)  \(.*\)$/\2\tsha256 \1/'
  } | LC_ALL=C sort)
}
# install_manifest: the install outside plugins/, without the logs TAKX writes at its top level (takx.log*,
# error.log, output.log, hs_err_pid*.log, ...). TAKX rewrites some files under resources/ on every start (same
# bytes, new mtime), so contents are compared, not mtimes.
install_manifest() { tree_manifest "${1:-$TAKX_HOME}" -path ./plugins -o -regex '\./[^/]+\.log(\.[0-9]+)?'; }
manifest_paths() { cut -f1 | LC_ALL=C sort -u; }

# takx_projectdata PID: the -Dprojectdata.dir a TAKX JVM runs on (the last one on its command line wins: the
# launcher puts the installed vmoptions first and -J arguments after them).
takx_projectdata() { tr '\0' '\n' <"/proc/$1/cmdline" 2>/dev/null | sed -n 's/^-Dprojectdata\.dir=//p' | tail -n1; }

# handover_watch: check every TAKX JVM not seen yet. One on the throw-away ProjectData is the command's (recorded
# as a session TAKX, so a crashed session's leftover is never taken for the owner's); any other is SIGKILLed.
handover_watch() {
  local pid pd want rc=0
  want=$(realpath -m "$DATA_DIR")
  for pid in $(takx_pids); do
    [[ " $HANDOVER_SEEN " == *" $pid "* ]] && continue
    # Judge only a live JVM whose command line can still be read as TAKX's: a short-lived child TAKX forks (or any
    # process that just exited) can match pgrep and then read back empty as a zombie, while kill -0 still succeeds.
    [ "$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null)" = Z ] && continue
    tr '\0' ' ' <"/proc/$pid/cmdline" 2>/dev/null | grep -q -E -- "$( [ "$ISOLATED" = 1 ] && echo "$TAKX_MAIN_RE" || echo "$TAKX_PATTERN")" || continue
    pd=$(takx_projectdata "$pid")
    kill -0 "$pid" 2>/dev/null || continue
    if [ -n "$pd" ] && [ "$(realpath -m "$pd")" = "$want" ]; then
      HANDOVER_SEEN="$HANDOVER_SEEN $pid"; HANDOVER_STARTS=$((HANDOVER_STARTS + 1)); TAKX_PID=$pid
      record_takx "$pid" session
      log "the hand-over command started TAKX (pid $pid) on the throw-away ProjectData"
    else
      kill -KILL "$pid" 2>/dev/null
      handover_violation "a TAKX (pid $pid) ran on ProjectData '${pd:-<none>}', not the throw-away $DATA_DIR; SIGKILLed at once (a clean stop would save into that ProjectData)"
      rc=1
    fi
  done
  # Isolated (#150): a TAKX the command started anywhere but from its copy (the real install, say) is the command's,
  # since it inherited this session's TAKX_SESSION_DIR; it is SIGKILLed. The owner's TAKX never carries it.
  if [ "$ISOLATED" = 1 ]; then
    local found
    found=$(for pid in $(pgrep -u "$(id -u)" -f -- "$TAKX_MAIN_RE"); do
      [ "$(cat "/proc/$pid/comm" 2>/dev/null)" = java ] || continue
      tr '\0' '\n' <"/proc/$pid/environ" 2>/dev/null | grep -qxF -- "TAKX_SESSION_DIR=$OUT" || continue
      tr '\0' '\n' <"/proc/$pid/cmdline" 2>/dev/null | grep -qxF -- "$ISO_MARKER$SLOT_DIR" && continue
      echo "$pid"
    done | drop_forked_children)
    for pid in $found; do
      local exe; exe=$(readlink "/proc/$pid/exe" 2>/dev/null || echo exited)
      kill -KILL "$pid" 2>/dev/null
      handover_violation "the command started a TAKX (pid $pid, $exe) outside its isolated copy $TAKX_HOME; SIGKILLed at once"
      rc=1
    done
  fi
  return $rc
}

# handover_snapshot: before the command runs. The marker is written last, once the snapshot is complete.
handover_snapshot() {
  local h=$HANDOVER_DIR
  [ -n "$OWNER_DATA" ] || OWNER_DATA=$(owner_data_dir)
  rm -rf "$h" && mkdir -p "$h" && chmod 700 "$h" || { log "cannot create the hand-over snapshot dir $h"; return 1; }
  log "hand-over: snapshotting the owner's ProjectData ($OWNER_DATA, $(du -sh "$OWNER_DATA" 2>/dev/null | cut -f1)), plugins/ and the install's file list to $h"
  printf '%s\n' "$OWNER_DATA" >"$h/owner-data-path"
  tree_manifest "$OWNER_DATA" >"$h/owner-data.manifest" || return 1
  if [ -d "$OWNER_DATA" ]; then rsync -rlpt "$OWNER_DATA/" "$h/owner-data/" || { log "could not copy the owner's ProjectData"; return 1; }; fi
  rsync -rlpt "$PLUGINS_DIR/" "$h/plugins/" || { log "could not copy plugins/"; return 1; }
  tree_manifest "$PLUGINS_DIR" >"$h/plugins.manifest"
  install_manifest >"$h/install.manifest"
  # A copy of the install's files up to 1 MiB outside plugins/ and the logs (~80 MB: the vmoptions, the launchers,
  # conf/, ...), so a change the command makes there can be put back. Larger files (jars, the JRE's libraries) are only
  # hashed: a change to one fails the session and blocks the owner's TAKX until the install is fixed.
  rsync -rlpt --max-size=1m --exclude=/plugins --exclude='/*.log' --exclude='/*.log.[0-9]*' "$TAKX_HOME/" "$h/install/" ||
    { log "could not copy the install's small files"; return 1; }
  printf 'pid=%s\nout=%s\ndir=%s\nsince=%s\n' "$$" "$OUT" "$h" "$(date -u +%FT%TZ)" >"$STATE_DIR/handover.tmp" &&
    mv "$STATE_DIR/handover.tmp" "$STATE_DIR/handover" || return 1
  HANDOVER_SNAPPED=1
  log "hand-over: snapshot taken ($(wc -l <"$h/owner-data.manifest") owner ProjectData entries)"
}

# handover_restore EVIDENCE_DIR: put plugins/ and the install back, check (and if needed restore) the owner's
# ProjectData. Needs no TAKX running. Returns 1, keeping the marker and snapshot, if the owner's ProjectData
# couldn't be made identical again: the owner's TAKX then refuses to start (launch_takx owner).
handover_restore() {
  local evid=$1 h e name p last="" od diffs
  [ -f "$STATE_DIR/handover" ] || return 0
  h=$(sed -n 's/^dir=//p' "$STATE_DIR/handover")
  if [ -z "$h" ] || [ ! -f "$h/owner-data.manifest" ] || [ ! -f "$h/install.manifest" ] || [ ! -d "$h/plugins" ] || [ ! -d "$h/install" ]; then
    warn "hand-over snapshot ${h:-<none>} is incomplete; the owner's ProjectData can't be checked"; return 1
  fi
  if [ -n "$(takx_pids)" ]; then warn "a TAKX is still running; not restoring the hand-over snapshot yet"; return 1; fi
  mkdir -p "$evid"
  # plugins/: exactly as before the command ran (the baseline plus the --jars; owner_plugins_restore then removes the
  # --jars and puts the owner's own jars back).
  while IFS= read -r -d '' e; do
    name=${e##*/}
    if [ ! -e "$h/plugins/$name" ] && [ ! -L "$h/plugins/$name" ]; then
      mkdir -p "$evid/plugins-added" && mv "$e" "$evid/plugins-added/" &&
        log "hand-over: moved plugins/$name, which the command added, to $evid/plugins-added/"
      HANDOVER_REMOVED+=("$e")
    elif ! diff -rq --no-dereference "$e" "$h/plugins/$name" >/dev/null 2>&1; then
      mkdir -p "$evid/plugins-changed" && mv "$e" "$evid/plugins-changed/" && rsync -rlpt "$h/plugins/$name" "$PLUGINS_DIR/" &&
        log "hand-over: plugins/$name was changed by the command; put back (its version is in $evid/plugins-changed/)"
      HANDOVER_PUT_BACK+=("$e")
    fi
  done < <(find "$PLUGINS_DIR" -mindepth 1 -maxdepth 1 -print0)
  while IFS= read -r -d '' e; do
    name=${e##*/}
    if [ ! -e "$PLUGINS_DIR/$name" ] && [ ! -L "$PLUGINS_DIR/$name" ]; then
      rsync -rlpt "$e" "$PLUGINS_DIR/" && log "hand-over: put back plugins/$name, which the command moved or removed"
      HANDOVER_PUT_BACK+=("$PLUGINS_DIR/$name")
    fi
  done < <(find "$h/plugins" -mindepth 1 -maxdepth 1 -print0)
  if [ "$(tree_manifest "$PLUGINS_DIR")" != "$(cat "$h/plugins.manifest")" ]; then warn "plugins/ still differs from before the hand-over"; fi
  # The rest of the install: what the command added (backup folders, stray files) is moved out; what it changed or
  # removed is put back from the copy of the install's small files (the vmoptions, the launchers, conf/, ...) and
  # fails the session. A change that can't be put back (a large file, no copy kept) keeps the snapshot and the
  # marker, so the owner's TAKX isn't started on a changed install (review round 1 on PR #85).
  while IFS= read -r p; do
    [ -n "$last" ] && [[ $p == "$last"/* ]] && continue
    last=$p
    mkdir -p "$evid/install-added/$(dirname "${p#./}")" && mv "$TAKX_HOME/${p#./}" "$evid/install-added/${p#./}" &&
      log "hand-over: moved ${TAKX_HOME}/${p#./}, which the command added to the install, to $evid/install-added/"
    HANDOVER_REMOVED+=("$TAKX_HOME/${p#./}")
  done < <(LC_ALL=C comm -13 <(manifest_paths <"$h/install.manifest") <(install_manifest | manifest_paths))
  local install_ok=1 changed
  diffs=$(diff <(cat "$h/install.manifest") <(install_manifest))
  if [ -n "$diffs" ]; then
    printf '%s\n' "$diffs" >"$evid/install-diff.txt"
    changed=$(grep '^<' <<<"$diffs" | cut -f1 | cut -c3- | LC_ALL=C sort -u)
    handover_violation "the command changed or removed files of the install $TAKX_HOME outside plugins/: $(head -n 5 <<<"$changed" | tr '\n' ' ')(all in $evid/install-diff.txt)"
    while IFS= read -r p; do
      [ -n "$p" ] || continue
      if [ -d "$h/install/${p#./}" ] && [ ! -L "$h/install/${p#./}" ]; then
        mkdir -p "$TAKX_HOME/${p#./}"
      elif [ -e "$h/install/${p#./}" ] || [ -L "$h/install/${p#./}" ]; then
        mkdir -p "$evid/install-changed/$(dirname "${p#./}")"
        [ -e "$TAKX_HOME/${p#./}" ] && cp -P "$TAKX_HOME/${p#./}" "$evid/install-changed/${p#./}" 2>/dev/null
        [ -d "$TAKX_HOME/${p#./}" ] && [ ! -L "$TAKX_HOME/${p#./}" ] && rm -rf "${TAKX_HOME:?}/${p#./}"
        mkdir -p "$(dirname "$TAKX_HOME/${p#./}")"
        if cp -P --remove-destination --preserve=mode,timestamps "$h/install/${p#./}" "$TAKX_HOME/${p#./}" 2>>"$evid/install-restore.log"; then
          log "hand-over: put back $TAKX_HOME/${p#./}, which the command changed or removed"
          HANDOVER_PUT_BACK+=("$TAKX_HOME/${p#./}")
        fi
      fi
    done <<<"$changed"
    # Directory modes as before: mkdir (above, or cp's parents) creates them with the umask (review round 2 on PR #85).
    # Ownership can't be put back without root; it isn't part of the manifest.
    local mode
    while IFS=$'\t' read -r p mode; do
      [ -d "$TAKX_HOME/${p#./}" ] && [ ! -L "$TAKX_HOME/${p#./}" ] && chmod "${mode#d }" "$TAKX_HOME/${p#./}" 2>>"$evid/install-restore.log"
    done < <(diff <(cat "$h/install.manifest") <(install_manifest) | sed -n 's/^< \(.*\t\)d \([0-7]*\) *$/\1d \2/p')
    diffs=$(diff <(cat "$h/install.manifest") <(install_manifest))
    if [ -n "$diffs" ]; then
      install_ok=0
      HANDOVER_INSTALL_RESTORED=false
      printf '%s\n' "$diffs" >"$evid/install-diff-after-restore.txt"
      local why="" q
      while IFS= read -r q; do
        HANDOVER_INSTALL_DIFFERS+=("$TAKX_HOME/${q#./}")
        if [ ! -e "$h/install/${q#./}" ] && [ ! -L "$h/install/${q#./}" ] && awk -F'\t' -v q="$q" '$1 == q && $2 ~ /^f / { f = 1 } END { exit !f }' "$h/install.manifest"; then
          why="$why ${q#./} (no copy: over 1 MiB);"
        else
          why="$why ${q#./} ($(grep -F -- "$q"$'\t' <<<"$diffs" | grep -v sha256 | cut -f2 | tr '\n' '>' | sed 's/>$//; s/>/ now /'));"
        fi
      done < <(grep '^[<>]' <<<"$diffs" | cut -f1 | cut -c3- | LC_ALL=C sort -u)
      warn "the install $TAKX_HOME could NOT be put back:${why%;} (details in $evid/install-diff-after-restore.txt). The snapshot stays in $h and the owner's TAKX will not be started until the install matches it; see \"Clearing a blocked hand-over\" in scripts/README.md."
    else
      log "hand-over: the install outside plugins/ is identical to before again"
    fi
  fi
  # The owner's ProjectData: byte-identical, or the command (or a TAKX it started) wrote it.
  od=$(cat "$h/owner-data-path")
  if [ "$(tree_manifest "$od")" = "$(cat "$h/owner-data.manifest")" ]; then
    [ "$HANDOVER_OWNER_DATA" = NOT-restored ] || HANDOVER_OWNER_DATA=identical
    log "hand-over: the owner's ProjectData $od is byte-identical to before (sha256 of every file, every entry's type and mode)"
  else
    diff <(cat "$h/owner-data.manifest") <(tree_manifest "$od") >"$evid/owner-projectdata-diff.txt"
    handover_violation "the owner's ProjectData $od changed during the hand-over: $(grep -c '^[<>]' "$evid/owner-projectdata-diff.txt") manifest lines differ, e.g. $(grep '^[<>]' "$evid/owner-projectdata-diff.txt" | cut -f1 | cut -c3- | sort -u | head -n 3 | tr '\n' ' ')(all in $evid/owner-projectdata-diff.txt)"
    if [ -d "$h/owner-data" ]; then
      rsync -rlptc --omit-dir-times --delete "$h/owner-data/" "$od/" 2>>"$evid/owner-projectdata-restore.log"
    else
      mkdir -p "$evid/owner-data-added" && mv "$od" "$evid/owner-data-added/" 2>>"$evid/owner-projectdata-restore.log"
    fi
    if [ "$(tree_manifest "$od")" = "$(cat "$h/owner-data.manifest")" ]; then
      HANDOVER_OWNER_DATA=restored
      log "hand-over: the owner's ProjectData was put back from the snapshot and is byte-identical to before again"
    else
      HANDOVER_OWNER_DATA=NOT-restored
      warn "the owner's ProjectData $od could NOT be put back; the snapshot stays in $h and the owner's TAKX will not be started until it is"
      return 1
    fi
  fi
  [ "$install_ok" = 1 ] || return 1
  rm -rf "$h"
  rm -f "$STATE_DIR/handover"
  return 0
}

# handover_recover: a hand-over that didn't finish (its session was SIGKILLed) is undone before anything else starts
# TAKX. Called with the lock held and no TAKX running; evidence goes to the quarantine dir.
handover_recover() {
  [ -f "$STATE_DIR/handover" ] || return 0
  # This session's own hand-over, already checked in its cleanup: it couldn't be undone, and checking again here would
  # only report it a second time, as if it were another one (review round 2 on PR #85).
  if [ "$(sed -n 's/^pid=//p' "$STATE_DIR/handover")" = "$$" ]; then
    log "this session's hand-over could not be undone (see above); the snapshot and marker stay"
    return 1
  fi
  # An earlier hand-over this session already tried to undo (at its start) and couldn't: a second pass (launch_takx
  # owner in cleanup) would only report the same block again, with a second quarantine dir and every path twice in
  # installDiffers (#92). Same marker, same answer; a different marker is checked as usual.
  if [ -n "$HANDOVER_RECOVER_FAILED" ] && [ "$(cat "$STATE_DIR/handover" 2>/dev/null)" = "$HANDOVER_RECOVER_FAILED" ]; then
    log "the earlier hand-over still can't be undone (see above); the snapshot and marker stay"
    return 1
  fi
  local evid
  evid=$QUARANTINE_DIR/$(date -u +%Y%m%dT%H%M%SZ)-handover
  warn "an earlier hand-over did not finish ($(tr '\n' ' ' <"$STATE_DIR/handover")); undoing it from its snapshot (evidence in $evid)"
  local rc=0 n0=${#HANDOVER_VIOLATIONS[@]}
  local -a v=("${HANDOVER_VIOLATIONS[@]+"${HANDOVER_VIOLATIONS[@]}"}") r=("${HANDOVER_REMOVED[@]+"${HANDOVER_REMOVED[@]}"}") b=("${HANDOVER_PUT_BACK[@]+"${HANDOVER_PUT_BACK[@]}"}")
  local o=$HANDOVER_OWNER_DATA
  handover_restore "$evid" || rc=1
  # What that hand-over's command did is logged (above, as HAND-OVER VIOLATION) and kept in $evid, but it is not this
  # session's result: this session's own verdict and hand-over record stay as they were.
  [ ${#HANDOVER_VIOLATIONS[@]} -gt "$n0" ] && warn "the unfinished hand-over had $((${#HANDOVER_VIOLATIONS[@]} - n0)) violation(s); see above and $evid"
  HANDOVER_VIOLATIONS=("${v[@]+"${v[@]}"}"); HANDOVER_REMOVED=("${r[@]+"${r[@]}"}"); HANDOVER_PUT_BACK=("${b[@]+"${b[@]}"}"); HANDOVER_OWNER_DATA=$o
  [ "$rc" = 0 ] || HANDOVER_RECOVER_FAILED=$(cat "$STATE_DIR/handover" 2>/dev/null)
  return $rc
}

# run_handover: run the command (cap, watch), then wait for --expect results while a TAKX it started runs.
run_handover() {
  local rc p
  local iso=()
  if [ "$ISOLATED" = 1 ]; then
    # The command gets the copy (TAKX_HOME); its own HOME and caches stay (a CLI needs its npm or Gradle cache). A TAKX
    # it starts from the copy runs under the copy's JVM wrapper, which sets the isolation environment. Nothing of the
    # owner's is handed over, so nothing is snapshotted or put back.
    iso=("${ISO_UNSET[@]}" INSTALL4J_JAVA_HOME_OVERRIDE="$WORK/jvm" INSTALL4J_NO_DB=true TAKX_REACTIVE_ISOLATED="$SLOT")
    STAGE="hand-over memory"
    if ! iso_handover_reserve "$(time_left)"; then
      log "not enough memory for the hand-over command's isolated TAKX before the cap; the command was not run"; ABORT_RC=$EXIT_LOCK; return
    fi
  else
    STAGE="hand-over snapshot"
    handover_snapshot || exit "$EXIT_ENV"
  fi
  RUN=1; RUN_START_TS=$(now)
  mark_log_position
  DISPLAY_FP=$(display_fingerprint)
  log "display ${DISPLAY:-<unset>}: $DISPLAY_FP"
  mkdir -p "$OUT/handover/state"
  STAGE="hand-over"
  log "handing TAKX over to: $HANDOVER_CMD"
  log "  TAKX_HOME=$TAKX_HOME TAKX_PROJECTDATA_DIR=$DATA_DIR XDG_STATE_HOME=$OUT/handover/state; output in $OUT/handover.out"
  # Isolated: the command and every TAKX it starts are first in line for the OOM killer, as the session's own TAKX is
  # (launch_takx), never the owner's TAKX. A TAKX the CLI starts in a unit of its own keeps the command's value (#233).
  ({ [ "$ISOLATED" = 1 ] && echo 1000 >/proc/self/oom_score_adj; } 2>/dev/null
  exec env --default-signal=INT,TERM,HUP "${iso[@]+"${iso[@]}"}" TAKX_HOME="$TAKX_HOME" TAKX_PROJECTDATA_DIR="$DATA_DIR" XDG_STATE_HOME="$OUT/handover/state" \
    TAKX_REACTIVE_HANDOVER=1 TAKX_REACTIVE_NO_UPDATE_CHECK=1 TAKX_SESSION_DIR="$OUT" TAKX_REACTIVE_RESULTS_DIR="$RESULTS_DIR" \
    TAKX_REACTIVE_CHECKS="$CHECKS" TAKX_REACTIVE_RUN=1 TAKX_REACTIVE_RUNS=1 TAKX_REACTIVE_ATTEMPT=1 TAKX_SESSION_DEADLINE="$DEADLINE" \
    TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR" setsid bash -c "$HANDOVER_CMD" </dev/null >"$OUT/handover.out" 2>&1 9>&-) &
  CMD_PID=$!; CMD_PGID=$CMD_PID; CMD_WHAT="hand-over command"
  while kill -0 "$CMD_PID" 2>/dev/null; do
    if ! handover_watch; then log "killing the hand-over command: it ran a TAKX it must not (see the violation above)"; kill_cmd; break; fi
    if [ "$(time_left)" -le 0 ]; then
      CAP_HIT=1; log "session cap (${CAP}s) hit while the hand-over command was running; killing it"
      thread_dump "cap hit while the hand-over command was running"
      kill_cmd; break
    fi
    answer_dump_requests
    # Isolated: the command's TAKX may be stopped again before the results wait, so it is looked at while it runs.
    if [ "$ISOLATED" = 1 ] && [ $(($(now) - ISO_LAST_INSPECT)) -ge 5 ]; then
      ISO_LAST_INSPECT=$(now); for p in $(takx_pids); do iso_inspect "$p"; done
    fi
    if ! display_check_server && [ -z "$(takx_pids)" ]; then
      log "killing the hand-over command: the X server is gone and no TAKX is running"; kill_cmd; break
    fi
    sleep 0.5
  done
  wait "$CMD_PID" 2>/dev/null
  rc=$?
  CMD_PID=""
  [ "$ISOLATED" = 1 ] && iso_handover_unreserve
  [ "$CAP_HIT" = 1 ] && rc=124
  CMD_RC=$rc
  log "hand-over command exited with $rc"
  handover_watch
  if [ -n "$(takx_pids)" ]; then
    HANDOVER_LEFT=1
    log "the hand-over command left TAKX running (pid $(takx_pids | tr '\n' ' ')); the session stops it after the results"
  fi
  STAGE="hand-over results"
  if [ "$CAP_HIT" = 0 ] && [ ${#HANDOVER_VIOLATIONS[@]} -eq 0 ]; then handover_wait_results || results_ok=0; fi
  if [ "$CAP_HIT" = 0 ] && { [ "$rc" != 0 ] || [ "$results_ok" = 0 ]; } && display_lost_check "hand-over command failed"; then
    # No retry: the command may not be safe to run twice.
    ABORT_RC=$EXIT_DISPLAY
  fi
}

# handover_wait_results: every --expect, while a TAKX runs (a command like `dev` leaves it running). Missing once
# no TAKX has run for 2 s, or at the cap.
handover_wait_results() {
  local e missing idle=0
  [ ${#EXPECTS[@]} -gt 0 ] || return 0
  log "waiting for results: ${EXPECTS[*]}"
  while :; do
    missing=""
    for e in "${EXPECTS[@]}"; do [ -f "$RESULTS_DIR/$e.json" ] || missing="$missing $e"; done
    if [ -z "$missing" ]; then
      log "all expected results present"; answer_dump_requests
      local p; for p in $(takx_pids); do iso_inspect "$p"; done
      return 0
    fi
    if [ "$(time_left)" -le 0 ]; then
      CAP_HIT=1; log "session cap (${CAP}s) hit; results missing:$missing"
      thread_dump "cap hit, results missing:$missing"
      return 1
    fi
    handover_watch || return 1
    if [ -z "$(takx_pids)" ]; then
      idle=$((idle + 1))
      [ "$idle" -ge 4 ] && { log "no TAKX is running and results are missing:$missing"; return 1; }
    else idle=0; fi
    answer_dump_requests
    display_check_server || return 1
    sleep 0.5
  done
}

# --------------------------------------------------------------------------------------- isolated (#150)

# An isolated session runs beside the owner's TAKX (#150). It takes one of SLOTS
# slots (flock on $SLOTS_DIR/<n>.lock, which the kernel releases if the script dies) instead of the global lock, and
# works in the slot's directory $SLOTS_DIR/<n>/: work/ (a copy of the install, the TAKX home, tmpdir, XDG dirs and a JVM
# wrapper; removed at the end) and state/ (the slot's STATE_DIR: the private display record, the holder). Its TAKX:
#   - runs from the copy, with only the baseline plugins (sha-checked against takx-baseline.txt) and the --jars;
#   - has its own user.home, java.io.tmpdir and TMPDIR (TAKX rewrites the native libraries it extracts there, such as
#     jcommoncommo/.../libcommoncommojni.so, on every start: a running TAKX that has them mapped crashes), HOME and
#     XDG dirs, ProjectData and display;
#   - listens on no fixed port: TAKX's default network inputs and outputs (CoT 4242 and 8087, SA multicast 6969, ...)
#     are disabled in its ProjectData, so it never takes a port the owner's TAKX or another session's listens on;
#   - runs under a JVM wrapper that renames its argv[0], so no classic session, of this or an older version of this
#     script, counts it as a TAKX; it carries ISO_MARKER (its slot dir), by which this script finds it;
#   - is first in line for the OOM killer (oom_score_adj 1000), so memory pressure never picks the owner's TAKX.
# Before the run the session records the owner's side: the owner's ProjectData and preference files, ~/.java and
# ~/.openjfx (JavaFX's WebView storage), the install, /tmp/jcommoncommo and the classic TAKX processes. While it runs it
# notes any classic activity (the global lock held, a classic TAKX started or exited). After it, with its TAKX stopped,
# it compares: a change nothing classic explains is a violation (exit 1). While the owner's TAKX runs that comparison can
# only report (the owner's TAKX writes there too), so what fails a leak is read from the session's TAKX itself after each
# run (iso_inspect): its ProjectData, user.home, tmpdir, HOME and TMPDIR, files it maps or writes, fixed ports. Nothing on the owner's side is ever restored: the owner's own
# TAKX may be what changed it.
SLOT="" SLOT_DIR="" WORK=""
ISO_COPY_SECS=""
ISO_FIXED_LIST=""        # the fixed ports of TAKX's default network inputs and outputs
ISO_WATCH_PID="" ISO_WATCH_START="" ISO_WATCH_CMD=""
ISO_WATCHING=0           # the owner's side was recorded; iso_watch samples classic activity from here on
ISO_LOCK_SEEN=0          # the global lock was held at some point (a classic session ran)
ISO_CLASSIC_SEEN=0       # a classic TAKX (the owner's or a classic session's) ran at some point
ISO_CLASSIC_STARTED=0    # a classic TAKX started during the session (a start rewrites /tmp/jcommoncommo)
ISO_CLASSIC_FIRST="" ISO_CLASSIC_LAST="" ISO_LAST_WATCH=0
ISO_OWNER_DIED=()        # classic TAKX that exited during the session with no classic session running
ISO_VIOLATIONS=()
ISO_SHARED=()            # files the session's TAKX mapped or held open for writing that it shares with the owner
ISO_FIXED_PORTS=()       # fixed ports the session's TAKX listened on
declare -A ISO_CHECK=()
readonly ISO_CHECKS="takx-settings jcommoncommo owner-natives owner-prefs owner-projectdata owner-java install install-plugins"
OWNER_HOME=$HOME
OWNER_ROOT=""

iso_violation() { ISO_VIOLATIONS+=("$1"); warn "ISOLATION VIOLATION: $1"; }

# slot_acquire: the first free slot of SLOTS, waiting up to LOCK_WAIT. fd 9 holds its lock, as the global lock in a
# classic session: every child gets it closed, except the slot's watchdog. Returns 1 on timeout, 2 if SLOTS_DIR is unsafe.
# SLOTS_DIR is made canonical first (#167): the kernel reports a TAKX's exe, cwd and mapped files with resolved paths,
# and the slot's paths are compared with them, so a trailing slash, a relative path or a symlinked parent would fail
# every correct session. The folder itself must still not be a symlink.
slot_acquire() {
  local n t0 said=0 raw=$SLOTS_DIR
  while [[ $raw == ?*/ ]]; do raw=${raw%/}; done
  if [ -L "$raw" ]; then echo "takx-session: $SLOTS_DIR is not a directory of this user's; refusing to use it" >&2; return 2; fi
  SLOTS_DIR=$(realpath -m -- "$raw") || return 2
  if [ -L "$SLOTS_DIR" ] || { [ -e "$SLOTS_DIR" ] && { [ ! -d "$SLOTS_DIR" ] || [ "$(stat -c %u "$SLOTS_DIR")" != "$(id -u)" ]; }; }; then
    echo "takx-session: $SLOTS_DIR is not a directory of this user's; refusing to use it" >&2; return 2
  fi
  mkdir -p "$SLOTS_DIR" && chmod 700 "$SLOTS_DIR" || return 2
  t0=$(now)
  while :; do
    for ((n = 1; n <= SLOTS; n++)); do
      exec 9>>"$SLOTS_DIR/$n.lock" || continue
      if flock -n 9; then SLOT=$n; return 0; fi
      exec 9>&-
    done
    if [ "$said" = 0 ]; then echo "takx-session: all $SLOTS isolated slots are busy; waiting up to ${LOCK_WAIT}s. Holders: $(slot_holders)" >&2; said=1; fi
    [ $(($(now) - t0)) -lt "$LOCK_WAIT" ] || return 1
    sleep 1
  done
}
slot_holders() { local n; for ((n = 1; n <= SLOTS; n++)); do printf '[%s] %s ' "$n" "$(cat "$SLOTS_DIR/$n/state/holder" 2>/dev/null || echo '?')"; done; }

# iso_mem_state: "<usable MB> <psi>": MemAvailable less the growth still ahead of every isolated TAKX running now (any
# slot or pool: ISO_PEAK less its RSS), less ISO_PEAK for every hand-over's reservation in this pool whose slot has no
# TAKX running now (iso_handover_reserve), and the memory pressure (PSI some avg10, 0 where there is none).
iso_mem_state() {
  local avail reserve=0 p rss psi f n holder st markers=""
  avail=$(awk '/^MemAvailable:/ {print int($2 / 1024)}' /proc/meminfo)
  # Each isolated TAKX once: not also a child it has just forked (#218), which would reserve a second peak.
  for p in $(for p in $(pgrep -u "$(id -u)" -f -- "$TAKX_MAIN_RE"); do
    [ "$(cat "/proc/$p/comm" 2>/dev/null)" = java ] || continue
    tr '\0' '\n' <"/proc/$p/cmdline" 2>/dev/null | grep -q -- "^$ISO_MARKER" && echo "$p"
  done | drop_forked_children); do
    markers+=$(tr '\0' '\n' <"/proc/$p/cmdline" 2>/dev/null | grep -- "^$ISO_MARKER")$'\n'
    rss=$(awk '/^VmRSS:/ {print int($2 / 1024)}' "/proc/$p/status" 2>/dev/null)
    [ -n "$rss" ] && [ "$rss" -lt "$ISO_PEAK" ] && reserve=$((reserve + ISO_PEAK - rss))
  done
  for f in "$SLOTS_DIR"/[0-9]*.reserved; do
    [ -f "$f" ] || continue
    n=${f##*/} n=${n%.reserved}
    [[ $n =~ ^[0-9]+$ ]] || continue
    read -r holder st <"$f" 2>/dev/null || continue
    [[ $holder =~ ^[0-9]+$ ]] && [ -n "$st" ] && [ "$(proc_start "$holder")" = "$st" ] || continue # its session is gone
    grep -qxF -- "$ISO_MARKER$SLOTS_DIR/$n" <<<"$markers" && continue # counted above, by its RSS
    reserve=$((reserve + ISO_PEAK))
  done
  psi=$(awk '/^some/ {sub("avg10=", "", $2); print int($2)}' /proc/pressure/memory 2>/dev/null)
  echo "$((avail - reserve)) ${psi:-0} $avail $reserve"
}
# iso_wait_memory SECONDS: wait up to SECONDS until a new isolated TAKX fits (see ISO_PEAK). Returns 1 on timeout.
iso_wait_memory() {
  local limit=$1 t0 said=0 usable psi avail reserve need=$((ISO_PEAK + ISO_HEADROOM))
  t0=$(now)
  while read -r usable psi avail reserve < <(iso_mem_state) && { [ "$usable" -lt "$need" ] || [ "$psi" -ge "$ISO_MAX_PSI" ]; }; do
    [ "$said" = 1 ] || { log "memory: ${avail} MB available, ${reserve} MB of it reserved for the isolated TAKX already running, memory pressure ${psi}%; a new one needs ${need} MB (TAKX_ISOLATED_PEAK_MB + TAKX_ISOLATED_HEADROOM_MB) and pressure under ${ISO_MAX_PSI}%: waiting up to ${limit}s"; said=1; }
    [ $(($(now) - t0)) -lt "$limit" ] || return 1
    sleep 2
  done
  log "memory: ${avail} MB available, ${reserve} MB reserved for the isolated TAKX already running, pressure ${psi}%: room for one more"
}
# iso_start_gate SECONDS: before every isolated TAKX start (each run, each retry). Takes $SLOTS_DIR/start.lock (fd 8)
# and keeps it until the new JVM is up (iso_start_done), so two sessions never both count the room for one TAKX.
iso_start_gate() {
  exec 8>>"$SLOTS_DIR/start.lock" || return 1
  flock -w "$1" 8 || { log "another isolated session's TAKX start took over ${1}s"; exec 8>&-; return 1; }
  iso_wait_memory "$1" || { exec 8>&-; return 1; }
}
iso_start_done() { exec 8>&- 2>/dev/null; return 0; }
# iso_handover_reserve SECONDS: before a hand-over command, which starts (and may restart) its TAKX itself, outside the
# start gate (#167). Takes the gate, then reserves a TAKX's peak for this slot ($SLOTS_DIR/<slot>.reserved: this
# script's pid and start time) until the command ends, so every other session's gate counts it: as ISO_PEAK while the
# slot has no TAKX running, by its RSS once one runs. A reservation whose session is gone counts for nothing.
iso_handover_reserve() {
  iso_start_gate "$1" || return 1
  printf '%s %s\n' "$$" "$(proc_start "$$")" >"$SLOTS_DIR/$SLOT.reserved" || { iso_start_done; return 1; }
  iso_start_done
}
iso_handover_unreserve() { [ -n "$SLOT" ] && rm -f -- "$SLOTS_DIR/$SLOT.reserved"; return 0; }

# The slot's watchdog ($1 "pid:start" of this script, $2 the slot's marker, $3 the slot's work dir). It holds the slot's
# lock (fd 9), so no session gets the slot while it cleans up. Once this script is gone without its cleanup (SIGKILL),
# it stops the slot's TAKX (SIGTERM, SIGKILL after 30 s) and removes the work dir (the copy, its home and tmpdir), then
# exits, which frees the slot. Its own session, so a SIGKILL of the script's process group doesn't reach it. Cleanup
# SIGKILLs it last. (The private display has its own watchdog.)
# shellcheck disable=SC2016 # expanded by the watchdog shell, not here
readonly ISO_WATCHDOG_SH='
trap "" INT HUP
st() { sed "s/^.*) //" "/proc/$1/stat" 2>/dev/null | cut -d" " -f20; }
takx() { local all="" p pp; for p in $(pgrep -u "$(id -u)" -f -- "install4j\\.org\\.jboss\\.modules\\.Main_TAKX"); do
  [ "$(cat "/proc/$p/comm" 2>/dev/null)" = java ] && tr "\0" "\n" <"/proc/$p/cmdline" 2>/dev/null | grep -qxF -- "$1" && all="$all $p"; done
  for p in $all; do pp=$(awk "/^PPid:/ {print \$2; exit}" "/proc/$p/status" 2>/dev/null); [ -n "$pp" ] || continue
  case " $all " in *" $pp "*) continue ;; esac; echo "$p"; done; }
while [ "$(st "${1%%:*}")" = "${1#*:}" ]; do sleep 2; done
p=$(takx "$2"); [ -n "$p" ] && kill -TERM $p
i=0; while [ -n "$(takx "$2")" ] && [ $i -lt 300 ]; do sleep 0.1; i=$((i + 1)); done
p=$(takx "$2"); [ -n "$p" ] && kill -KILL $p
sleep 1
case $3 in */work) rm -rf -- "$3" ;; esac
'
iso_watchdog_start() {
  local me
  me="$$:$(proc_start "$$")"
  ISO_WATCH_CMD=$(cmd_line bash -c "$ISO_WATCHDOG_SH" takx-session-slot-watchdog "$me" "$ISO_MARKER$SLOT_DIR" "$WORK")
  setsid bash -c "$ISO_WATCHDOG_SH" takx-session-slot-watchdog "$me" "$ISO_MARKER$SLOT_DIR" "$WORK" </dev/null >/dev/null 2>&1 &
  ISO_WATCH_PID=$! ISO_WATCH_START=$(proc_start $!)
}
# Its whole process group: a `sleep` it is running holds the slot's lock fd too, and would keep the slot for 2 s more.
iso_watchdog_stop() {
  [ -n "$ISO_WATCH_PID" ] || return 0
  # Before its setsid (a cleanup right after the start) it has no group yet: then the process alone.
  proc_is "$ISO_WATCH_PID" "$ISO_WATCH_START" "$ISO_WATCH_CMD" &&
    { kill -KILL -- "-$ISO_WATCH_PID" 2>/dev/null || kill -KILL "$ISO_WATCH_PID" 2>/dev/null; }
  proc_reap "$ISO_WATCH_PID" "$ISO_WATCH_START" 20
  ISO_WATCH_PID=""
}

# iso_leftover: what an earlier session in this slot left when it and its watchdog died: its TAKX (found by the slot's
# marker) and its work dir. (Its private display is reaped by private_display_leftover, from the slot's record.)
iso_leftover() {
  rm -f -- "$SLOTS_DIR/$SLOT.reserved"
  if [ -n "$(takx_pids)" ]; then stop_takx || return 1; fi
  if [ -e "$WORK" ]; then log "removing the work dir an earlier session left in slot $SLOT: $WORK"; rm -rf -- "$WORK" || return 1; fi
}

# iso_sweep: every other slot that is free (its lock can be taken now) and still holds what a dead session left (its
# TAKX, private display, work dir) is cleaned up the same way, so a leftover in a slot no session takes doesn't run on
# beside the owner's TAKX. Each slot's lock (fd 7) is held while it is cleaned, and released at once.
iso_sweep() {
  local d n own=("$SLOT" "$SLOT_DIR" "$STATE_DIR" "$WORK")
  for d in "$SLOTS_DIR"/[0-9]*/; do
    n=$(basename "$d")
    [[ $n =~ ^[0-9]+$ ]] && [ "$n" != "${own[0]}" ] || continue
    exec 7>>"$SLOTS_DIR/$n.lock" || continue
    if flock -n 7; then
      SLOT=$n SLOT_DIR=$SLOTS_DIR/$n STATE_DIR=$SLOTS_DIR/$n/state WORK=$SLOTS_DIR/$n/work
      if [ -n "$(takx_pids)" ] || [ -e "$WORK" ] || [ -s "$STATE_DIR/private-display" ]; then
        log "slot $n is free but an earlier session left things in it; cleaning them up"
        iso_leftover || warn "could not clean up slot $n"
        private_display_leftover
      fi
    fi
    exec 7>&-
    SLOT=${own[0]} SLOT_DIR=${own[1]} STATE_DIR=${own[2]} WORK=${own[3]}
  done
}

# The JVM's heap dumps, crash and replay logs and recordings: left out of an isolated copy at any depth. The same list
# as scripts/takx-ci-install.sh's DUMP_NAMES (its test checks they agree).
ISO_DUMP_NAMES=('*.hprof' '*.hprof.*' 'java_pid*' 'hs_err_pid*' 'replay_pid*' '*.jfr' '*.mdmp')

# iso_prepare: the session's copy of the install in $WORK/takx, and its isolation environment. TAKX_HOME points at the copy afterwards.
iso_prepare() {
  local t0 dst=$WORK/takx name j f
  t0=$(date +%s%N)
  mkdir -p "$dst" "$WORK"/{home,tmp,cache,config,share,state,jvm/bin} && chmod 700 "$WORK" || { log "cannot create $WORK"; return 1; }
  hook_dir_create "$WORK/hook" || return 1
  [ -f "$CLASSIC_STATE_DIR/handover" ] &&
    warn "a classic hand-over is in progress or blocked ($(tr '\n' ' ' <"$CLASSIC_STATE_DIR/handover")): its command may change $SRC_HOME while it is copied"
  # Everything but what is the owner's: the top-level logs and core dumps, nodeUUID.txt (the owner's TAKX node identity),
  # plugins/, where only the baseline and the --jars go (a classic session may have jars under test there now), and at
  # any depth the JVM's heap dumps, crash and replay logs and recordings (TAKX dumps its heap on an OOM into its working
  # directory, the install): ISO_DUMP_NAMES, removed after the copy.
  if ! tar -C "$SRC_HOME" --anchored --no-wildcards-match-slash --exclude='./*.log' --exclude='./*.log.[0-9]*' --exclude='./*.log.lck' \
    --exclude='./nodeUUID.txt' --exclude='./plugins/*' --exclude='./core' --exclude='./core.[0-9]*' \
    -cf - . | tar -C "$dst" -xf -; then
    log "could not copy $SRC_HOME to $dst"; return 1
  fi
  # Files only: the JRE has a directory legal/jdk.jfr/, and a module directory is named core.
  local dn=() p
  for p in "${ISO_DUMP_NAMES[@]}"; do dn+=(-o -name "$p"); done
  find "$dst" -type f \( -false "${dn[@]}" \) -delete || { log "could not clear dump files from $dst"; return 1; }
  for name in "${!BASE_SHA[@]}"; do
    if ! cp "$SRC_HOME/plugins/$name" "$dst/plugins/$name" 2>/dev/null || [ "$(sha_of "$dst/plugins/$name")" != "${BASE_SHA[$name]}" ]; then
      log "baseline jar missing or changed: $SRC_HOME/plugins/$name (sha256 differs from $BASELINE)"; return 1
    fi
  done
  for j in "${JARS[@]+"${JARS[@]}"}"; do
    name=$(basename "$j")
    if [ -n "${BASE_SHA[$name]:-}" ]; then log "--jar $name has the name of a stock plugin"; return 1; fi
    cp "$j" "$dst/plugins/$name" || return 1
    log "installed $name ($(sha_of "$j")) in the copy"
  done
  (cd "$dst/plugins" && sha256sum ./*.jar) >"$OUT/plugins-isolated.txt" 2>/dev/null
  ISO_ENV=(HOME="$WORK/home" TMPDIR="$WORK/tmp" XDG_CACHE_HOME="$WORK/cache" XDG_CONFIG_HOME="$WORK/config" XDG_DATA_HOME="$WORK/share"
    XDG_STATE_HOME="$WORK/state" INSTALL4J_JAVA_HOME_OVERRIDE="$WORK/jvm" INSTALL4J_NO_DB=true GSETTINGS_BACKEND=memory NO_AT_BRIDGE=1
    TAKX_REACTIVE_ISOLATED="$SLOT" TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR")
  # The copy's JVM options: its own heap cap, ProjectData, user.home (Java takes it from the password database, not
  # $HOME; JavaFX's WebView keeps its storage under it), java.io.tmpdir and the slot's marker. Never -Dinstance: TAKX
  # then reads instance-suffixed preference files, which ignore the auto-start entries. The session also passes
  # -J-Dprojectdata.dir (last wins), as a classic session does.
  for f in "$dst"/*.vmoptions; do
    { grep -v -E -e '^-(Xmx|Dprojectdata\.dir=|Duser\.home=|Djava\.io\.tmpdir=|Dinstance=|Dtakx\.reactive\.isolated=)' "$f" || true; } >"$f.new" && mv "$f.new" "$f" || return 1
  done
  printf '%s\n' "-Xmx$ISO_XMX" "-Dprojectdata.dir=$DATA_DIR" "-Duser.home=$WORK/home" "-Djava.io.tmpdir=$WORK/tmp" "$ISO_MARKER$SLOT_DIR" \
    >>"$dst/common.vmoptions" || return 1
  # The JVM the copy's launcher runs. The install's .install4j/pref_jre.cfg names the install's own JRE, so a plain copy
  # would run /opt/TAKX/jre/bin/java; the copy's names this wrapper instead (and so does INSTALL4J_JAVA_HOME_OVERRIDE).
  # The wrapper sets the isolation environment again (for a TAKX a hand-over command starts with its own environment),
  # the OOM score, and runs the copy's JRE under a renamed argv[0].
  {
    echo '#!/bin/bash'
    echo "# takx-session.sh --isolated (#150), slot $SLOT: the copy's JRE, with the slot's isolation environment."
    echo '{ echo 1000 >/proc/self/oom_score_adj; } 2>/dev/null'
    echo 'unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS'
    printf 'export %q\n' "${ISO_ENV[@]}"
    printf 'exec -a %q %q "$@"\n' "$dst/jre/bin/java-takx-isolated" "$dst/jre/bin/java"
  } >"$WORK/jvm/bin/java" && chmod 755 "$WORK/jvm/bin/java" && ln -s "$dst/jre/lib" "$WORK/jvm/lib" || return 1
  printf '%s\n' "$WORK/jvm" >"$dst/.install4j/pref_jre.cfg" || return 1
  ISO_FIXED_LIST=$(grep -o -E 'value="(udp|tcp)://[^"]*:[0-9]+"' "$dst/conf/DefaultProgramProperties.xml" | grep -o -E '[0-9]+"$' | tr -d '"' | sort -un | paste -sd' ')
  TAKX_HOME=$dst
  PLUGINS_DIR=$dst/plugins
  ISO_COPY_SECS=$(awk -v a="$t0" -v b="$(date +%s%N)" 'BEGIN { printf "%.1f", (b - a) / 1e9 }')
  log "isolated copy of $SRC_HOME in $dst (${ISO_COPY_SECS}s, $(du -sm "$dst" | cut -f1) MB): baseline plugins and the --jars, -Xmx$ISO_XMX, own home and tmpdir"
}

# iso_network_off FILE: every network input and output of TAKX's defaults (rx/program/CommonCommo/DefaultInputs and
# DefaultOutputs) disabled in the session's LocalProgramProperties.xml. They are fixed ports (CoT on TCP and UDP 4242 and
# 8087, SA multicast 6969, ...) that the owner's TAKX listens on too: whichever TAKX starts first would take the TCP ones.
iso_network_off() {
  local f=$1 io_awk
  io_awk='/<node name="(DefaultInputs|DefaultOutputs)">/ { io = 1; depth = 0 }
    io && /<node[ >]/ { depth++ }
    io && mode == "edit" && /<entry key="enabled" value="true"\/>/ { sub(/value="true"/, "value=\"false\"") }
    io && /<entry key="enabled" value="/ { n[$0 ~ /"true"/ ? "on" : "off"]++ }
    io && /<\/node>/ { if (--depth == 0) io = 0 }
    mode == "edit" { print }
    END { if (mode == "count") print n["on"] + 0, n["off"] + 0 }'
  awk -v mode=edit "$io_awk" "$f" >"$f.new" && mv "$f.new" "$f" || return 1
  read -r on off < <(awk -v mode=count "$io_awk" "$f")
  if [ "$on" != 0 ] || [ "$off" = 0 ]; then log "could not disable TAKX's network inputs and outputs in $f ($on still on, $off off)"; return 1; fi
}

# classic_lock_held: the global lock is held now. Read from /proc/locks: taking the lock to test it would make a
# classic session asking at that moment wait.
classic_lock_held() {
  local ino
  ino=$(stat -c %i "$LOCK_FILE" 2>/dev/null) || return 1
  grep -q -E "^[0-9]+: FLOCK +ADVISORY +WRITE +[0-9]+ [0-9a-f]+:[0-9a-f]+:$ino " /proc/locks
}
# classic_takx_ids: "pid:start" of every classic TAKX (the owner's or a classic session's), one line.
classic_takx_ids() { local p; for p in $(classic_takx_pids); do echo "$p:$(proc_start "$p")"; done | sort | paste -sd' '; }

# iso_watch [force]: every 5 s while an isolated session waits: note classic activity, which explains a change on the owner's side.
iso_watch() {
  [ "$ISO_WATCHING" = 1 ] || return 0
  [ "${1:-}" = force ] || [ $(($(now) - ISO_LAST_WATCH)) -ge 5 ] || return 0
  ISO_LAST_WATCH=$(now)
  local ids id
  if [ "$ISO_LOCK_SEEN" = 0 ] && classic_lock_held; then
    ISO_LOCK_SEEN=1
    log "a classic session holds the global lock ($(cat "$CLASSIC_STATE_DIR/holder" 2>/dev/null)); it may stop and restart the owner's TAKX, and this session carries on beside it"
  fi
  ids=$(classic_takx_ids)
  [ -n "$ids" ] && ISO_CLASSIC_SEEN=1
  [ "$ids" = "$ISO_CLASSIC_LAST" ] && return 0
  for id in $ids; do [[ " $ISO_CLASSIC_LAST " == *" $id "* ]] || { ISO_CLASSIC_STARTED=1; log "a classic TAKX started during the session (pid ${id%%:*})"; }; done
  for id in $ISO_CLASSIC_LAST; do [[ " $ids " == *" $id "* ]] || log "a classic TAKX exited during the session (pid ${id%%:*})"; done
  ISO_CLASSIC_LAST=$ids
}

# iso_owner_state DIR: the owner's side, as manifests in DIR: names, types, sizes and mtimes, and content hashes of the
# preference files, /tmp/jcommoncommo and the install.
iso_owner_state() {
  local d=$1 f
  mkdir -p "$d" || return 1
  { find /tmp/jcommoncommo -printf '%P %y %s %T@\n' 2>/dev/null | LC_ALL=C sort
    find /tmp/jcommoncommo -type f -exec sha256sum {} + 2>/dev/null | LC_ALL=C sort; } >"$d/jcommoncommo"
  # The other native libraries TAKX extracts (found by auditing an isolated TAKX's private dirs): takkernel's engine,
  # JOGL's, jSerialComm's (under java.io.tmpdir) and JavaCPP's ffmpeg (under user.home, with a lock file).
  find /tmp/takkernel /tmp/jogamp_[0-9]* /tmp/jSerialComm "$OWNER_HOME/.javacpp" -printf '%p %y %s %T@\n' 2>/dev/null | LC_ALL=C sort >"$d/owner-natives"
  for f in ProgramProperties.xml LocalProgramProperties.xml; do [ -f "$OWNER_DATA/$f" ] && sha256sum "$OWNER_DATA/$f"; done >"$d/owner-prefs"
  find "$OWNER_DATA" -printf '%P %y %s %T@\n' 2>/dev/null | LC_ALL=C sort >"$d/owner-projectdata"
  find "$OWNER_HOME/.java" "$OWNER_HOME/.openjfx" -printf '%p %y %s %T@\n' 2>/dev/null | LC_ALL=C sort >"$d/owner-java"
  install_manifest "$SRC_HOME" >"$d/install"
  tree_manifest "$SRC_HOME/plugins" >"$d/install-plugins"
}
iso_owner_before() {
  OWNER_DATA=$(owner_data_dir)
  OWNER_ROOT=$(dirname "$OWNER_DATA")
  iso_owner_state "$OUT/isolated/before" || return 1
  ISO_CLASSIC_FIRST=$(classic_takx_ids); ISO_CLASSIC_LAST=$ISO_CLASSIC_FIRST
  [ -n "$ISO_CLASSIC_FIRST" ] && ISO_CLASSIC_SEEN=1
  ISO_WATCHING=1
  iso_watch force
  log "owner's side recorded: classic TAKX running: ${ISO_CLASSIC_FIRST:-none}; owner's ProjectData $OWNER_DATA; /tmp/jcommoncommo; $SRC_HOME"
}

# iso_shared_path PATH: PATH is outside the session's own directories, in a place the owner's TAKX uses: the install,
# the owner's ProjectData, the owner's home, or a shared temp dir (JVM per-pid perf data and X sockets aside).
iso_shared_path() {
  case $1 in "$WORK"/*|"$OUT"/*|/tmp/hsperfdata_*/*|/tmp/.X11-unix/*) return 1 ;; esac
  case $1 in "$SRC_HOME"/*|"$OWNER_ROOT"/*|"$OWNER_HOME"/*|/tmp/*|/var/tmp/*|/dev/shm/*) return 0 ;; esac
  return 1
}
# iso_inspect PID: while the session's TAKX runs: files it maps or holds open for writing in a place it shares with the
# owner, and fixed ports it listens on. Each is a violation. Everything is kept in <out>/isolated/takx-<pid>.txt.
iso_inspect() {
  local pid=$1 out maps fds socks t fl port
  [ "$ISOLATED" = 1 ] && [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null || return 0
  # The copy's JVM wrapper is a bash script named java: for a few ms before its exec it carries the marker and TAKX's
  # main class, with bash as its executable and the hand-over command's environment. Not a TAKX yet: not sampled (#167).
  iso_is_jvm "$pid" || return 0
  out=$OUT/isolated/takx-$pid.txt
  maps=$(awk '$6 ~ /^\// {print $6}' "/proc/$pid/maps" 2>/dev/null | sort -u)
  # "<target> <flags>" for every open fd, from one find and one grep (a fork per fd takes seconds with ~400 fds).
  fds=$(awk 'NR == FNR { split($1, a, "/"); split(a[5], b, ":"); fl[b[1]] = $2; next } { n = $1; sub(/^[^ ]* /, ""); print $0, fl[n] }' \
    <(grep -H '^flags:' "/proc/$pid/fdinfo/"* 2>/dev/null) <(find "/proc/$pid/fd" -mindepth 1 -maxdepth 1 -printf '%f %l\n' 2>/dev/null) | sort -u)
  socks=$(ss -ltnupH 2>/dev/null | grep "pid=$pid,")
  printf '# %s: TAKX pid %s, run %s/%s\n## argv[0], exe\n%s\n%s\n## mapped files\n%s\n## open files and their flags (octal)\n%s\n## listening sockets\n%s\n' \
    "$(date -u +%FT%TZ)" "$pid" "$RUN" "$RUNS" "$(tr '\0' '\n' <"/proc/$pid/cmdline" 2>/dev/null | head -n1)" "$(readlink "/proc/$pid/exe")" \
    "$maps" "$fds" "$socks" >"$out"
  iso_settings "$pid"
  while IFS= read -r t; do
    [ -n "$t" ] && iso_shared_path "$t" && iso_shared "$t" "the session's TAKX (pid $pid) maps $t, a file it shares with the owner's TAKX"
  done <<<"$maps"
  while IFS= read -r t; do
    fl=${t##* } t=${t% *} # the flags are the last word; a target may contain spaces ("/memfd:x (deleted)")
    [[ $fl =~ ^[0-7]+$ ]] && [ $((8#$fl & 3)) -ne 0 ] && iso_shared_path "$t" && iso_shared "$t" "the session's TAKX (pid $pid) holds $t open for writing, a file it shares with the owner's TAKX"
  done <<<"$fds"
  for port in $(awk '{print $5}' <<<"$socks" | sed 's/.*://' | sort -un); do
    [[ " $ISO_FIXED_LIST " == *" $port "* ]] || continue
    [[ " ${ISO_FIXED_PORTS[*]+${ISO_FIXED_PORTS[*]}} " == *" $port "* ]] && continue
    ISO_FIXED_PORTS+=("$port"); iso_violation "the session's TAKX (pid $pid) listens on port $port, one of TAKX's fixed network ports, which the owner's TAKX uses too"
  done
  log "isolated TAKX pid $pid: $(grep -c . <<<"$maps") mapped files, $(grep -c . <<<"$fds") open files, $(grep -c . <<<"$socks") listening sockets, none on a fixed port or shared with the owner unless a violation is logged ($out)"
}
# iso_is_jvm PID: its executable is a java binary (the copy's JRE, even if since deleted), not the JVM wrapper's bash
# before it execs.
iso_is_jvm() {
  local exe
  exe=$(readlink "/proc/$1/exe" 2>/dev/null) || return 1
  exe=${exe% (deleted)} # a JVM whose binary was replaced or removed while it runs is still a JVM
  [ "${exe##*/}" = java ]
}
# iso_settings PID: the session's TAKX really runs with its own settings, read from the process itself: the last
# -Dprojectdata.dir, -Duser.home and -Djava.io.tmpdir on its command line (the JVM takes the last), the slot's marker,
# HOME and TMPDIR in its environment, its executable and working directory in the copy. Any other value is a violation:
# while the owner's TAKX runs, its own writes hide a leak in the before/after comparison of the owner's side, so this is
# what makes a leak fail the session.
ISO_SETTINGS_BAD=()
ISO_LAST_INSPECT=0
iso_settings() {
  local pid=$1 args envs k want got bad=()
  args=$(tr '\0' '\n' <"/proc/$pid/cmdline" 2>/dev/null)
  envs=$(tr '\0' '\n' <"/proc/$pid/environ" 2>/dev/null)
  for k in "-Dprojectdata.dir=$DATA_DIR" "-Duser.home=$WORK/home" "-Djava.io.tmpdir=$WORK/tmp"; do
    got=$(grep -- "^${k%%=*}=" <<<"$args" | tail -n1)
    [ "$(realpath -m "${got#*=}")" = "$(realpath -m "${k#*=}")" ] || bad+=("${k%%=*} is '${got#*=}', not ${k#*=}")
  done
  grep -qxF -- "$ISO_MARKER$SLOT_DIR" <<<"$args" || bad+=("no $ISO_MARKER$SLOT_DIR")
  for k in "HOME=$WORK/home" "TMPDIR=$WORK/tmp"; do
    got=$(grep -- "^${k%%=*}=" <<<"$envs" | tail -n1)
    [ "$got" = "$k" ] || bad+=("${k%%=*} is '${got#*=}', not ${k#*=}")
  done
  for k in exe cwd; do
    got=$(readlink "/proc/$pid/$k" 2>/dev/null)
    [[ $got == "$TAKX_HOME"/* || $got == "$TAKX_HOME" ]] || bad+=("its $k is '$got', not in the copy $TAKX_HOME")
  done
  for k in "${bad[@]+"${bad[@]}"}"; do
    [[ " ${ISO_SETTINGS_BAD[*]+${ISO_SETTINGS_BAD[*]}} " == *" $k "* ]] && continue
    ISO_SETTINGS_BAD+=("$k"); iso_violation "the session's TAKX (pid $pid) doesn't run with its own settings: $k"
  done
  if [ ${#bad[@]} -gt 0 ]; then ISO_CHECK[takx-settings]=NOT-OWN; return; fi
  [ "${ISO_CHECK[takx-settings]:-}" = NOT-OWN ] || ISO_CHECK[takx-settings]=own
  log "isolated TAKX pid $pid runs on its own ProjectData, user.home, java.io.tmpdir, HOME and TMPDIR, from the copy"
}
iso_shared() { # iso_shared PATH MESSAGE: a shared file, reported once
  [[ " ${ISO_SHARED[*]+${ISO_SHARED[*]}} " == *" $1 "* ]] && return 0
  ISO_SHARED+=("$1"); iso_violation "$2"
}

# iso_judge NAME EXPLAINED WHY: compare NAME's manifests from before and after. Unchanged; changed, and explained by
# classic activity (EXPLAINED=1; WHY names it); or a violation.
iso_judge() {
  local name=$1 explained=$2 why=$3 n
  if cmp -s "$OUT/isolated/before/$name" "$OUT/isolated/after/$name"; then ISO_CHECK[$name]=unchanged; return 0; fi
  diff "$OUT/isolated/before/$name" "$OUT/isolated/after/$name" >"$OUT/isolated/$name.diff"
  n=$(grep -c '^[<>]' "$OUT/isolated/$name.diff")
  if [ "$explained" = 1 ]; then
    ISO_CHECK[$name]="changed-$why"
    log "owner's side: $name changed ($n manifest lines, $OUT/isolated/$name.diff), ${why//-/ }: not this session's doing"
  else
    ISO_CHECK[$name]=CHANGED
    iso_violation "$name changed during the session, and no classic TAKX or session ran that could explain it ($n manifest lines differ: $OUT/isolated/$name.diff)"
  fi
}
# iso_owner_check: after the session's TAKX stopped: the owner's side against the record from before the run.
iso_owner_check() {
  [ "$ISO_WATCHING" = 1 ] || return 0
  iso_watch force
  iso_owner_state "$OUT/isolated/after"
  local ran=0 started=0 id
  [ "$ISO_CLASSIC_SEEN" = 1 ] || [ "$ISO_LOCK_SEEN" = 1 ] && ran=1
  [ "$ISO_CLASSIC_STARTED" = 1 ] || [ "$ISO_LOCK_SEEN" = 1 ] && started=1
  # A TAKX start rewrites /tmp/jcommoncommo; the owner's TAKX writes its ProjectData, preferences (on exit) and WebView
  # storage while it runs; a classic session installs jars in plugins/.
  iso_judge jcommoncommo "$started" by-a-classic-takx-start
  iso_judge owner-natives "$ran" while-a-classic-takx-ran
  iso_judge owner-prefs "$ran" while-a-classic-takx-ran
  iso_judge owner-projectdata "$ran" while-a-classic-takx-ran
  iso_judge owner-java "$ran" while-a-classic-takx-ran
  iso_judge install "$started" by-a-classic-session
  iso_judge install-plugins "$ISO_LOCK_SEEN" by-a-classic-session
  for id in $ISO_CLASSIC_FIRST; do
    [[ " $ISO_CLASSIC_LAST " == *" $id "* ]] && continue
    if [ "$ISO_LOCK_SEEN" = 1 ]; then log "the classic TAKX pid ${id%%:*} exited during the session while a classic session held the lock (it stops the owner's TAKX)"; continue; fi
    ISO_OWNER_DIED+=("${id%%:*}")
    warn "the owner's TAKX (pid ${id%%:*}) exited during the session, with no classic session running$( [ -f "$SRC_HOME/hs_err_pid${id%%:*}.log" ] && echo "; crash log $SRC_HOME/hs_err_pid${id%%:*}.log")"
  done
}
# iso_summary: summary.json's "isolated" object.
iso_summary() {
  local c checks="{}"
  [ "$ISOLATED" = 1 ] || { echo null; return; }
  for c in $ISO_CHECKS; do checks=$(jq -c --arg k "$c" --arg v "${ISO_CHECK[$c]:-not-checked}" '. + {($k): $v}' <<<"$checks"); done
  jq -n --argjson slot "${SLOT:-null}" --argjson slots "$SLOTS" --arg slotDir "$SLOT_DIR" --arg takxHome "$TAKX_HOME" --arg xmx "$ISO_XMX" \
    --arg copySecs "$ISO_COPY_SECS" --argjson checks "$checks" --arg first "$ISO_CLASSIC_FIRST" --arg last "$ISO_CLASSIC_LAST" \
    --argjson lockSeen "$ISO_LOCK_SEEN" --argjson classicSeen "$ISO_CLASSIC_SEEN" --argjson classicStarted "$ISO_CLASSIC_STARTED" \
    --argjson died "$(printf '%s\n' "${ISO_OWNER_DIED[@]+"${ISO_OWNER_DIED[@]}"}" | jq -R . | jq -s 'map(select(. != "") | tonumber)')" \
    --argjson shared "$(printf '%s\n' "${ISO_SHARED[@]+"${ISO_SHARED[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
    --argjson ports "$(printf '%s\n' "${ISO_FIXED_PORTS[@]+"${ISO_FIXED_PORTS[@]}"}" | jq -R . | jq -s 'map(select(. != "") | tonumber)')" \
    --argjson violations "$(printf '%s\n' "${ISO_VIOLATIONS[@]+"${ISO_VIOLATIONS[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
    'def pids($s): [$s | split(" ")[] | select(. != "") | split(":")[0] | tonumber];
     {slot: $slot, slots: $slots, slotDir: $slotDir, takxHome: $takxHome, xmx: $xmx,
      copySeconds: (if $copySecs == "" then null else ($copySecs | tonumber) end),
      classicTakx: {atStart: pids($first), atEnd: pids($last), exitedUnexplained: $died},
      classicActivity: {lockHeld: ($lockSeen == 1), takxRan: ($classicSeen == 1), takxStarted: ($classicStarted == 1)},
      checks: $checks, sharedFiles: $shared, fixedPorts: $ports, violations: $violations}'
}

# ---------------------------------------------------------------------------------- results & logs

run_cmd() {
  local out=$OUT/cmd.out rc
  [ "$RUNS" -gt 1 ] && out=$OUT/cmd.run$RUN.out
  log "running test command${RUN_TAG}: $CMD"
  # Isolated (#150): the command finds the copy (its takx.log, plugins/) through TAKX_HOME.
  local iso=()
  [ "$ISOLATED" = 1 ] && iso=(TAKX_HOME="$TAKX_HOME" TAKX_REACTIVE_ISOLATED="$SLOT")
  (exec env --default-signal=INT,TERM,HUP "${iso[@]+"${iso[@]}"}" TAKX_SESSION_DIR="$OUT" TAKX_REACTIVE_RESULTS_DIR="$RESULTS_DIR" TAKX_REACTIVE_CHECKS="$CHECKS" \
    TAKX_REACTIVE_RUN="$RUN" TAKX_REACTIVE_RUNS="$RUNS" TAKX_REACTIVE_ATTEMPT="$ATTEMPT" TAKX_SESSION_DEADLINE="$DEADLINE" TAKX_PID="$TAKX_PID" \
    TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR" setsid bash -c "$CMD" </dev/null >"$out" 2>&1 9>&-) &
  CMD_PID=$!; CMD_PGID=$CMD_PID; CMD_WHAT="test command$RUN_TAG"
  while kill -0 "$CMD_PID" 2>/dev/null; do
    if [ "$(time_left)" -le 0 ]; then
      CAP_HIT=1; log "session cap (${CAP}s) hit while the test command was running; killing it"
      thread_dump "cap hit while the test command was running"
      kill_cmd; break
    fi
    answer_dump_requests
    if ! display_check_server && ! kill -0 "$TAKX_PID" 2>/dev/null; then
      log "killing the test command: the X server is gone and TAKX has exited"; kill_cmd; break
    fi
    sleep 0.5
  done
  wait "$CMD_PID" 2>/dev/null
  rc=$?
  CMD_PID=""
  [ "$CAP_HIT" = 1 ] && rc=124
  log "test command${RUN_TAG} exited with $rc"
  # Over several runs the first non-zero exit is the one reported.
  if [ -z "$CMD_RC" ] || [ "$CMD_RC" = 0 ]; then CMD_RC=$rc; fi
}

# cmd_group: "PID ARGS" of every live process of this user still in the command's process group (setsid makes the
# command its group's leader), except a TAKX JVM and anything a TAKX started: a TAKX the command left running is
# stopped by stop_takx, which tells it apart from the owner's, and is never signalled here (#121).
cmd_group() {
  local takx
  takx=" $(takx_pids | tr '\n' ' ') "
  ps -e -o pid=,ppid=,pgid=,uid=,stat=,args= 2>/dev/null | awk -v g="$CMD_PGID" -v u="$(id -u)" -v takx="$takx" '
    { pid[$1] = 1; ppid[$1] = $2; pgid[$1] = $3; uid[$1] = $4; stat[$1] = $5; line = $0
      for (i = 1; i <= 5; i++) sub(/^ *[^ ]+/, "", line)
      sub(/^ +/, "", line); args[$1] = substr(line, 1, 160) }
    END {
      for (p in pid) {
        if (pgid[p] != g || uid[p] != u || stat[p] ~ /^Z/) continue
        skip = 0
        for (q = p; q > 1 && (q in pid); q = ppid[q]) if (index(takx, " " q " ")) { skip = 1; break }
        if (!skip) print p, args[p]
      }
    }'
}

describe_procs() { # "PID ARGS" lines -> "pid PID (ARGS), pid PID (ARGS)"
  local pid args out=""
  while read -r pid args; do out="$out${out:+, }pid $pid ($args)"; done <<<"$1"
  printf '%s' "$out"
}

# kill_cmd: kill the command's process group: SIGTERM, then SIGKILL after 5 s. Also after the command has exited on
# its own: whatever it left running in its group (a `dev serve &`, a listener, a sleep) would otherwise outlive the
# session and the lock (#121). A TAKX in the group is left to stop_takx (cmd_group). Logs what it kills.
kill_cmd() {
  [ -n "$CMD_PGID" ] || return 0
  local procs pids t0 sig
  procs=$(cmd_group)
  if [ -z "$procs" ]; then CMD_PGID=""; return 0; fi
  if [ -n "$CMD_PID" ]; then
    log "killing the $CMD_WHAT's process group $CMD_PGID: $(describe_procs "$procs")"
  else
    log "killing what the $CMD_WHAT left running in its process group $CMD_PGID: $(describe_procs "$procs")"
  fi
  for sig in TERM KILL; do
    pids=$(cut -d' ' -f1 <<<"$procs")
    # The whole group at once when nothing in it is spared (nothing forked in between escapes); one by one otherwise.
    if [ "$(takx_in_group)" = 0 ]; then
      kill "-$sig" -- "-$CMD_PGID" 2>/dev/null
    else
      # shellcheck disable=SC2086 # word splitting of the pid list is intended
      kill "-$sig" $pids 2>/dev/null
    fi
    [ "$sig" = KILL ] && break
    t0=$(now)
    while procs=$(cmd_group) && [ -n "$procs" ] && [ $(($(now) - t0)) -lt 5 ]; do sleep 0.2; done
    [ -n "$procs" ] || break
    log "still running 5s after SIGTERM, sending SIGKILL: $(cut -d' ' -f1 <<<"$procs" | paste -sd' ')"
  done
  CMD_PGID=""
}
# takx_in_group: how many processes in the command's group cmd_group spares (a TAKX, or what it started).
takx_in_group() {
  local all
  all=$(ps -e -o pgid=,uid=,stat= 2>/dev/null | awk -v g="$CMD_PGID" -v u="$(id -u)" '$1 == g && $2 == u && $3 !~ /^Z/' | wc -l)
  echo $((all - $(cmd_group | grep -c .)))
}

wait_results() {
  local e missing
  [ ${#EXPECTS[@]} -gt 0 ] || return 0
  log "waiting for results${RUN_TAG}: ${EXPECTS[*]}"
  while :; do
    missing=""
    for e in "${EXPECTS[@]}"; do [ -f "$RESULTS_DIR/$e.json" ] || missing="$missing $e"; done
    # A plugin that asked for a dump just before writing its results still gets it, while TAKX runs.
    [ -z "$missing" ] && { log "all expected results present${RUN_TAG}"; answer_dump_requests; return 0; }
    if [ "$(time_left)" -le 0 ]; then
      CAP_HIT=1; log "session cap (${CAP}s) hit${RUN_TAG}; results missing:$missing"
      thread_dump "cap hit, results missing:$missing"
      return 1
    fi
    if ! kill -0 "$TAKX_PID" 2>/dev/null; then log "TAKX exited before all results arrived; missing:$missing"; note_external_stop; return 1; fi
    answer_dump_requests
    warn_foreign_takx
    display_check_server || return 1
    sleep 0.5
  done
}

# evaluate: prints "pass fail skip missing invalid" counts and writes per-check lines to the session log.
CHECK_PASS=0 CHECK_FAIL=0 CHECK_SKIP=0 RES_MISSING=0 RES_INVALID=0 RES_FILES=0 PARTIAL_FILES=0
# With --runs N, every run's results dir is evaluated the same way, and every --expect counts as missing in
# each run it didn't arrive in (including runs never reached), so a session passes only if every run delivered.
evaluate_results() {
  local k
  if [ "$RUNS" = 1 ]; then evaluate_dir "$RESULTS_ROOT" ""; return; fi
  for k in $(seq 1 "$RUNS"); do evaluate_dir "$RESULTS_ROOT/run$k" "run$k/"; done
}
evaluate_dir() {
  local dir=$1 tag=$2 f e
  for e in "${EXPECTS[@]+"${EXPECTS[@]}"}"; do
    [ -f "$dir/$e.json" ] && continue
    RES_MISSING=$((RES_MISSING + 1)); log "results missing: $tag$e.json"
    # What the plugin had reported before it stopped (<id>.json.partial, rewritten after each check): its checks
    # are logged and counted, so a failure in it still fails the session, but the results still count as missing.
    if [ -f "$dir/$e.json.partial" ]; then
      log "partial results for $tag$e (the checks it reported before it stopped):"
      evaluate_file "$dir/$e.json.partial" "$tag$e(partial)"
      PARTIAL_FILES=$((PARTIAL_FILES + 1))
    fi
  done
  for f in "$dir"/*.json; do
    [ -e "$f" ] || continue
    RES_FILES=$((RES_FILES + 1))
    evaluate_file "$f" "$tag$(basename "$f" .json)"
  done
}
evaluate_file() {
  local f=$1 id=$2 counts p fl s bad
  if ! jq -se 'length == 1 and (.[0] | type == "object") and (.[0].checks | type == "array")' "$f" >/dev/null 2>&1 ||
    ! counts=$(jq -r '[.checks[] | .status] | "\(map(select(. == "pass")) | length) \(map(select(. == "fail")) | length) \(map(select(. == "skip")) | length) \(map(select(. != "pass" and . != "fail" and . != "skip")) | length)"' "$f" 2>/dev/null); then
    RES_INVALID=$((RES_INVALID + 1)); log "results invalid (not the results JSON shape): $f"; return
  fi
  read -r p fl s bad <<<"$counts"
  if [ $((p + fl + s + bad)) -eq 0 ]; then
    RES_INVALID=$((RES_INVALID + 1)); log "results invalid (no checks): $f"; return
  fi
  CHECK_PASS=$((CHECK_PASS + p)); CHECK_FAIL=$((CHECK_FAIL + fl + bad)); CHECK_SKIP=$((CHECK_SKIP + s))
  jq -r --arg id "$id" '.checks[] | "  \($id): \(.status | ascii_upcase) \(.id)\(if .detail then " - " + (.detail | tostring) else "" end)"' "$f" 2>/dev/null |
    while IFS= read -r line; do log "$line"; done
}

collect_logs() {
  if [ -n "$FIRST_LOG_SET" ]; then LOG_INODE=$FIRST_LOG_INODE; LOG_OFFSET=$FIRST_LOG_OFFSET; fi
  log_slice >"$OUT/takx.log" 2>/dev/null
  cp "$TAKX_HOME/error.log" "$OUT/error.log" 2>/dev/null
  cp "$TAKX_HOME/output.log" "$OUT/output.log" 2>/dev/null
  local p
  for p in "$DATA_DIR"/ProjectData/Projects/*/takx.log; do
    [ -f "$p" ] && cp "$p" "$OUT/project-takx.log"
  done
}

# -------------------------------------------------------------------------------------- lifecycle

on_signal() {
  INTERRUPTED=1
  log "interrupted by SIG$1 during stage '$STAGE'"
  if [ "$MODE" = hold ]; then FINAL_RC=0; else FINAL_RC=$EXIT_INTERRUPTED; fi
  exit "$FINAL_RC"
}

summary() {
  local verdict
  case $FINAL_RC in
    0) verdict=PASS ;; 1) verdict=FAIL ;; 2) verdict=NO-RESULTS ;; 3) verdict=TAKX-START-FAILED ;;
    4) verdict=NO-SLOT ;; 5) verdict=ENVIRONMENT-ERROR ;; 6) verdict="DISPLAY-LOST" ;; 130) verdict=INTERRUPTED ;; *) verdict=ERROR ;;
  esac
  [ "$MODE" = hold ] && verdict="HOLD-ENDED"
  local handover=null
  if [ "$MODE" = handover ]; then
    handover=$(jq -n --arg cmdRc "${CMD_RC:-}" --argjson starts "$HANDOVER_STARTS" --argjson left "$HANDOVER_LEFT" \
      --arg ownerData "$HANDOVER_OWNER_DATA" --arg pd "$DATA_DIR" --argjson installRestored "$HANDOVER_INSTALL_RESTORED" \
      --argjson installDiffers "$(printf '%s\n' "${HANDOVER_INSTALL_DIFFERS[@]+"${HANDOVER_INSTALL_DIFFERS[@]}"}" | jq -R . | jq -s 'map(select(. != "")) | unique')" \
      --argjson violations "$(printf '%s\n' "${HANDOVER_VIOLATIONS[@]+"${HANDOVER_VIOLATIONS[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
      --argjson removed "$(printf '%s\n' "${HANDOVER_REMOVED[@]+"${HANDOVER_REMOVED[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
      --argjson putBack "$(printf '%s\n' "${HANDOVER_PUT_BACK[@]+"${HANDOVER_PUT_BACK[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
      '{commandExit: (if $cmdRc == "" then null else ($cmdRc | tonumber) end), projectDataDir: $pd, takxStarts: $starts,
        takxLeftRunning: ($left == 1), ownerProjectData: $ownerData, installRestored: $installRestored, installDiffers: $installDiffers,
        violations: $violations, removed: $removed, putBack: $putBack}')
  fi
  jq -n --arg verdict "$verdict" --argjson exit "$FINAL_RC" --arg out "$OUT" --argjson secs "$(($(now) - START_TS))" \
    --argjson pass "$CHECK_PASS" --argjson fail "$CHECK_FAIL" --argjson skip "$CHECK_SKIP" \
    --argjson missing "$RES_MISSING" --argjson invalid "$RES_INVALID" --argjson capHit "$CAP_HIT" \
    --arg cmdRc "${CMD_RC:-}" --argjson baselineRestored "$BASELINE_OK" --argjson runs "$RUNS" --argjson runsDone "$RUNS_DONE" \
    --argjson partial "$PARTIAL_FILES" --argjson dumps "$DUMPS" --argjson externalStop "$EXTERNAL_STOP" \
    --argjson displayLost "$DISPLAY_LOST" --argjson attempts "$ATTEMPT" --arg ownerRestart "$OWNER_RESTART" --arg ownerStart "$OWNER_START" --arg displayAtCap "$DISPLAY_AT_CAP" \
    --argjson displayEvidence "$(printf '%s\n' "${DISPLAY_EVIDENCE[@]+"${DISPLAY_EVIDENCE[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
    --argjson handover "$handover" --argjson isolated "$(iso_summary)" --arg backend "$DISPLAY_BACKEND" --arg ownerDisplay "$OWNER_DISPLAY" --argjson ownerChanges "$OWNER_CHANGES" --argjson ownerLost "$OWNER_LOST" \
    --arg hookError "$HOOK_ERROR" --arg opJars "$OWNER_PLUGINS_JARS" --arg opAside "$OWNER_PLUGINS_ASIDE" --arg opDir "$OWNER_PLUGINS_DIR" --arg opOk "$OWNER_PLUGINS_OK" \
    --argjson sessionDisplays "$(printf '%s\n' "${PRIV_DISPLAYS[@]+"${PRIV_DISPLAYS[@]}"}" | jq -R . | jq -s 'map(select(. != ""))')" \
    '{verdict: $verdict, exit: $exit, out: $out, seconds: $secs, checks: {pass: $pass, fail: $fail, skip: $skip},
      results: {missing: $missing, invalid: $invalid, partial: $partial}, capHit: ($capHit == 1),
      cmdExit: (if $cmdRc == "" then null else ($cmdRc | tonumber) end), baselineRestored: ($baselineRestored == 1),
      runs: $runs, runsCompleted: $runsDone, threadDumps: $dumps, externalStop: ($externalStop == 1),
      displayLost: $displayLost, attempts: $attempts, displayEvidence: $displayEvidence, ownerRestart: $ownerRestart,
      ownerStart: (if $ownerStart == "" then null else $ownerStart end),
      displayAtCap: (if $displayAtCap == "" then null else $displayAtCap end), handover: $handover, isolated: $isolated,
      display: {backend: (if $backend == "" then null else $backend end), sessionDisplays: (if $backend == "real" then [$ownerDisplay] else $sessionDisplays end),
                ownerDisplay: $ownerDisplay, ownerDesktopChanges: $ownerChanges, ownerDisplayLost: ($ownerLost == 1)},
      hookError: (if $hookError == "" then null else $hookError end),
      ownerPlugins: (if $opJars == "" then null else {jars: ($opJars | tonumber), setAside: ($opAside | tonumber), dir: $opDir,
                     restored: (if $opOk == "" then null else ($opOk == "true") end)} end)}' \
    >"$OUT/summary.json" 2>/dev/null
  local line="takx-session: $verdict (exit $FINAL_RC) checks pass=$CHECK_PASS fail=$CHECK_FAIL skip=$CHECK_SKIP missing=$RES_MISSING"
  [ -n "${CMD_RC:-}" ] && line="$line cmd=$CMD_RC"
  [ "$RUNS" != 1 ] && line="$line runs=$RUNS_DONE/$RUNS"
  [ "$CAP_HIT" = 1 ] && line="$line cap-hit"
  [ -n "$HOOK_ERROR" ] && line="$line HOOK-NOT-OPENED"
  [ -n "$DISPLAY_AT_CAP" ] && [ "$DISPLAY_AT_CAP" != ok ] && line="$line display=$DISPLAY_AT_CAP"
  [ "$PARTIAL_FILES" -gt 0 ] && line="$line partial=$PARTIAL_FILES"
  [ "$DUMPS" -gt 0 ] && line="$line thread-dumps=$DUMPS"
  [ "$EXTERNAL_STOP" = 1 ] && line="$line takx-stopped-externally"
  [ "$DISPLAY_LOST" -gt 0 ] && line="$line display-lost=$DISPLAY_LOST attempts=$ATTEMPT"
  [ -n "$DISPLAY_BACKEND" ] && line="$line backend=$DISPLAY_BACKEND$( [ "$DISPLAY_BACKEND" = real ] && [ "$MODE" != hold ] && [ "$SESSION_DISPLAY_MODE" != real ] && echo "(NO-PRIVATE-DISPLAY)")"
  [ "$OWNER_CHANGES" -gt 0 ] && line="$line owner-desktop-changed=$OWNER_CHANGES"
  [ "$OWNER_LOST" = 1 ] && line="$line owner-display-lost(xephyr-host)"
  if [ "$MODE" = handover ]; then
    line="$line owner-data=$HANDOVER_OWNER_DATA takx-starts=$HANDOVER_STARTS"
    [ "$HANDOVER_LEFT" = 1 ] && line="$line takx-left-running"
    [ ${#HANDOVER_VIOLATIONS[@]} -gt 0 ] && line="$line VIOLATIONS=${#HANDOVER_VIOLATIONS[@]}"
    [ "$HANDOVER_INSTALL_RESTORED" = true ] || line="$line install=NOT-RESTORED"
  fi
  [ "$OWNER_RESTART" = pending ] && line="$line owner-takx=PENDING"
  if [ "$ISOLATED" = 1 ]; then
    line="$line isolated=slot${SLOT:-?}/$SLOTS"
    [ ${#ISO_VIOLATIONS[@]} -gt 0 ] && line="$line ISOLATION-VIOLATIONS=${#ISO_VIOLATIONS[@]}"
    [ ${#ISO_OWNER_DIED[@]} -gt 0 ] && line="$line OWNER-TAKX-EXITED"
    line="$line baseline=untouched(isolated) $(($(now) - START_TS))s out=$OUT"
  else
    line="$line plugins=$([ "$BASELINE_OK" = 1 ] && echo restored || echo NOT-RESTORED) $(($(now) - START_TS))s out=$OUT"
  fi
  echo "$line" >>"$SESSION_LOG"
  echo "$line"
}

BASELINE_OK=0
DISPLAY_AT_CAP=""     # ok, unresponsive or gone: the display when the cap was hit
OWNER_RESTART=none   # none (not due), restarted, left-to-waiter, pending (refused: owner-pending kept)
TOUCHED=0 # set once we start changing TAKX; before that, cleanup has nothing to undo
cleanup() {
  local rc=$?
  [ "$CLEANED" = 1 ] && return
  CLEANED=1
  trap '' INT TERM HUP # cleanup is bounded (stop <= 30s + 10s); don't let a second Ctrl-C skip it
  [ "$INTERRUPTED" = 1 ] || FINAL_RC=$rc
  if [ "$MODE" = hold ]; then
    if [ "$STAGE" = "owner display" ]; then log "hold refused; nothing was stopped or started, lock released"
    else log "hold ended; TAKX left running for the owner, lock released"; fi
    BASELINE_OK=1
    rm -f "$STATE_DIR/holder"
    summary
    exit "$FINAL_RC"
  fi
  STAGE=cleanup
  kill_cmd
  # A cap hit stays exit 2, but says what the display was doing then (#66 review round 2): a frozen or vanished X
  # server explains a TAKX that never answered.
  if [ "$CAP_HIT" = 1 ] && [ -n "$DISPLAY_TOOL" ] && [ -n "$DISPLAY_FP" ]; then
    case $(display_state) in yes) DISPLAY_AT_CAP=ok ;; slow) DISPLAY_AT_CAP=unresponsive ;; *) DISPLAY_AT_CAP=gone ;; esac
    [ "$(display_sock)" != "$(fp_field "$DISPLAY_FP" sock)" ] && DISPLAY_AT_CAP=gone
    log "display $DISPLAY at the cap: $DISPLAY_AT_CAP"
  fi
  if [ "$TOUCHED" = 0 ]; then private_display_stop; iso_watchdog_stop; rm -f "$STATE_DIR/holder"; summary; exit "$FINAL_RC"; fi
  [ "$ISOLATED" = 1 ] && iso_cleanup # exits
  # Hand-over: a TAKX on another ProjectData is SIGKILLed, not stopped cleanly (it would save into that data).
  if [ "$MODE" = handover ] && [ "$HANDOVER_SNAPPED" = 1 ]; then handover_watch; fi
  if [ -n "$TAKX_PID" ] || [ -n "$(takx_pids)" ]; then stop_takx; fi
  # Only once the session's TAKX has stopped cleanly: the private X server goes, DISPLAY is the owner's again (#126).
  private_display_stop
  if [ "$MODE" = handover ] && [ "$HANDOVER_SNAPPED" = 1 ]; then
    STAGE="hand-over restore"
    handover_restore "$OUT/handover"
    # Everything the command must not do fails the session, whatever its exit code and results said.
    if [ ${#HANDOVER_VIOLATIONS[@]} -gt 0 ] && [ "$FINAL_RC" != "$EXIT_INTERRUPTED" ]; then FINAL_RC=$EXIT_FAIL; fi
  elif [ "$MODE" = handover ] && [ "$ISOLATED" = 0 ] && [ ! -f "$STATE_DIR/handover" ]; then
    rm -rf "$HANDOVER_DIR" # a snapshot cut short before the command ran
  fi
  collect_logs
  # plugins/ back as it was before the session (#244): the jars under test out, the owner's own jars back, checked
  # against the record taken at the start. If that fails, the owner's TAKX is not restarted (launch_takx refuses).
  STAGE="plugins restore"
  if owner_plugins_ready; then
    BASELINE_OK=1; OWNER_PLUGINS_OK=true
  else
    OWNER_PLUGINS_OK=false
    warn "plugins/ is NOT as it was before the session: $(cd "$PLUGINS_DIR" && echo ./*.jar)"
    [ "$FINAL_RC" = 0 ] && FINAL_RC=$EXIT_ENV
  fi
  plugins_listing "$PLUGINS_DIR" >"$OUT/plugins-after.txt" 2>/dev/null
  restore_owner_prefs
  if [ "$KEEP_DATA" = 0 ] && [ -d "$DATA_DIR" ]; then rm -rf "$DATA_DIR"; fi
  hook_dir_remove
  if [ "$RESTORE" = always ] || { [ "$RESTORE" = auto ] && [ "$OWNER_WAS_RUNNING" = 1 ]; }; then
    TAKX_PID=""
    local waiters
    waiters=$(live_waiters)
    touch "$STATE_DIR/owner-pending"
    if [ "$waiters" -gt 0 ]; then
      OWNER_RESTART=left-to-waiter
      log "$waiters session(s) waiting for the lock; leaving the owner's TAKX for the last one to restart"
    else
      # After a lost display (#59): give the display a short, bounded chance to come back first, so the owner's
      # TAKX isn't left stopped until the next session. launch_takx still refuses a display that is gone.
      if [ -n "$DISPLAY_TOOL" ] && [ -n "${DISPLAY:-}" ] && ! display_reachable; then
        log "the display $DISPLAY is not answering; waiting up to ${OWNER_DISPLAY_WAIT}s before restarting the owner's TAKX"
        wait_for_display "$OWNER_DISPLAY_WAIT"
      fi
      log "restarting the owner's TAKX (the owner's plugins and ProjectData)"
      if launch_takx owner; then
        rm -f "$STATE_DIR/owner-pending"; OWNER_RESTART=restarted
      else
        OWNER_RESTART=pending
        warn "could not restart the owner's TAKX; $STATE_DIR/owner-pending stays, so the next session, a waiter giving up, or --hold restarts it"
      fi
    fi
  fi
  rm -f "$STATE_DIR/holder"
  summary
  exit "$FINAL_RC"
}

# iso_cleanup: the rest of cleanup for an isolated session. Its TAKX stopped (each looked at first, if still running),
# its display stopped, its logs collected, then the owner's side compared with the record from before the run. Nothing
# of the owner's is restored or restarted. The copy, home and tmpdir are removed, then the slot is freed.
iso_cleanup() {
  local p
  iso_handover_unreserve
  [ "$MODE" = handover ] && handover_watch
  for p in $(takx_pids); do iso_inspect "$p"; done
  if [ -n "$TAKX_PID" ] || [ -n "$(takx_pids)" ]; then stop_takx; fi
  private_display_stop
  collect_logs
  STAGE="owner's side"
  iso_owner_check
  [ "$MODE" = handover ] && HANDOVER_OWNER_DATA=${ISO_CHECK[owner-projectdata]:-not-checked}
  # Every violation fails the session, whatever the results said (as a hand-over violation does).
  if [ $((${#ISO_VIOLATIONS[@]} + ${#HANDOVER_VIOLATIONS[@]})) -gt 0 ] && [ "$FINAL_RC" != "$EXIT_INTERRUPTED" ]; then FINAL_RC=$EXIT_FAIL; fi
  BASELINE_OK=1 # the install's plugins/ is never touched
  hook_dir_remove # before the work dir: reads hook.json for a hook error and a short socket dir to remove (#172)
  if [ -d "$WORK" ]; then
    (cd "$WORK" && find home tmp cache config share state -printf '%p %y %s\n' 2>/dev/null) >"$OUT/isolated/private-dirs.txt"
    rm -rf -- "$WORK" && log "removed the slot's work dir $WORK (the copy, its home and tmpdir)"
  fi
  if [ "$KEEP_DATA" = 0 ] && [ -d "$DATA_DIR" ]; then rm -rf "$DATA_DIR"; fi
  iso_watchdog_stop
  rm -f "$STATE_DIR/holder"
  summary
  exit "$FINAL_RC"
}

# ----------------------------------------------------------------------------------------------- lock

load_baseline
[ ${#BASE_SHA[@]} -gt 0 ] || { log "baseline manifest $BASELINE lists no jars"; exit "$EXIT_ENV"; }

# A waiter that gives up (timeout, Ctrl-C) may be the one an earlier session left the owner's TAKX restart
# to. If the lock happens to be free by now, it does that restart itself before leaving.
waiter_give_up() {
  rm -f "$STATE_DIR/waiting.$$"
  [ -f "$STATE_DIR/owner-pending" ] || return 0
  flock -n 9 || return 0
  # Nothing to stop here, but no start is tried without the owner's display (#256): owner-pending stays.
  if ! owner_display_refuse "this waiter" "" ""; then log "the owner's TAKX restart is left for the next session"; return 0; fi
  log "restarting the owner's TAKX, left pending by an earlier session"
  # launch_takx puts plugins/ back first (a crashed holder can leave jars under test and the owner's set aside) and
  # refuses otherwise.
  if launch_takx owner; then rm -f "$STATE_DIR/owner-pending"; else log "left for the next session"; fi
}

# --hold always stops and restarts the owner's TAKX: without the owner's display it refuses at once, not after waiting
# for the lock (#256). Checked again once the lock is held.
if [ "$HOLD" = 1 ]; then owner_display_refuse "--hold" "" || exit "$EXIT_DISPLAY"; fi

if [ "$ISOLATED" = 1 ]; then
  # Isolated (#150): a slot instead of the global lock. A classic session (holding the global lock) may run at the same
  # time; neither sees the other's TAKX. Everything of the slot's is in its directory: STATE_DIR is the slot's own.
  slot_acquire; rc=$?
  if [ "$rc" = 1 ]; then
    echo "takx-session: SLOT TIMEOUT after ${LOCK_WAIT}s: all $SLOTS isolated slots busy ($(slot_holders)). TAKX was not touched." >&2
    exit "$EXIT_LOCK"
  fi
  [ "$rc" = 0 ] || exit "$EXIT_ENV"
  SLOT_DIR=$SLOTS_DIR/$SLOT
  WORK=$SLOT_DIR/work
  STATE_DIR=$SLOT_DIR/state
  mkdir -p "$STATE_DIR" || exit "$EXIT_ENV"
else
mkdir -p "$STATE_DIR"
exec 9>>"$LOCK_FILE"
if ! flock -n 9; then
  echo "takx-session: waiting up to ${LOCK_WAIT}s for $LOCK_FILE, held by: $(cat "$STATE_DIR/holder" 2>/dev/null || echo unknown)" >&2
  # Waiters register so the holder can skip restarting the owner's TAKX only to have it stopped again.
  touch "$STATE_DIR/waiting.$$"
  trap 'waiter_give_up; exit "$EXIT_INTERRUPTED"' INT TERM HUP
  if ! flock -w "$LOCK_WAIT" 9; then
    waiter_give_up
    echo "takx-session: LOCK TIMEOUT after ${LOCK_WAIT}s waiting for $LOCK_FILE (held by: $(cat "$STATE_DIR/holder" 2>/dev/null || echo unknown)). TAKX was not touched." >&2
    exit "$EXIT_LOCK"
  fi
  rm -f "$STATE_DIR/waiting.$$"
  trap - INT TERM HUP
fi
fi
# From here on we hold the lock (or the slot) until this process exits. Every child we start gets fd 9 closed, so
# neither TAKX nor the test command can keep the lock alive after we die.

START_TS=$(now)
DEADLINE=$((START_TS + CAP))
[ -n "$OUT" ] || OUT=$SESSION_ROOT/$(date -u +%Y%m%dT%H%M%SZ)-$$
mkdir -p "$OUT" || { echo "takx-session: cannot create $OUT" >&2; exit "$EXIT_ENV"; }
OUT=$(cd "$OUT" && pwd)
SESSION_LOG=$OUT/session.log
RESULTS_ROOT=$OUT/results
RESULTS_DIR=$RESULTS_ROOT
RUN_TAG=""
DATA_DIR=$OUT/takx-data
MODE=session; [ "$HOLD" = 1 ] && MODE=hold; [ "$HANDOVER_GIVEN" = 1 ] && MODE=handover
printf 'pid=%s mode=%s since=%s out=%s\n' "$$" "$MODE" "$(date -u +%FT%TZ)" "$OUT" >"$STATE_DIR/holder"
# Set (by stop_takx) before a session stops a TAKX it didn't start, removed only once the owner's TAKX is
# restarted, so a session that crashes or a waiter that dies can't leave the owner without TAKX.
[ -f "$STATE_DIR/owner-pending" ] && OWNER_WAS_RUNNING=1
log "$( [ "$ISOLATED" = 1 ] && echo "isolated slot $SLOT/$SLOTS acquired ($SLOTS_DIR/$SLOT.lock)" || echo "lock acquired ($LOCK_FILE)"), mode=$MODE, out=$OUT, cap=$( [ "$HOLD" = 1 ] && echo none || echo "${CAP}s")$( [ "$RUNS" != 1 ] && echo ", runs=$RUNS")"


trap cleanup EXIT
trap 'on_signal INT' INT
trap 'on_signal TERM' TERM
trap 'on_signal HUP' HUP

# ------------------------------------------------------------------------------------------- hold

if [ "$MODE" = hold ]; then
  DISPLAY_BACKEND=real # the owner uses TAKX on the real display (#126)
  # Checked again now that the lock is held (the display may have gone while waiting), before anything is stopped (#256).
  STAGE="owner display"; owner_display_refuse "--hold" "" || exit "$EXIT_DISPLAY"
  STAGE=stop; stop_takx first || { rc=$?; [ "$rc" = "$EXIT_DISPLAY" ] || rc=$EXIT_ENV; exit "$rc"; }
  handover_recover || exit "$EXIT_ENV"
  # The owner's own plugins (#244): what a killed session set aside is put back; nothing of the owner's is moved.
  STAGE=plugins; owner_plugins_ready || exit "$EXIT_ENV"
  STAGE=start; launch_takx owner || exit "$EXIT_START"
  rm -f "$STATE_DIR/owner-pending"
  record_takx "$TAKX_PID" owner
  cat >&2 <<EOF

TAKX is running (pid $TAKX_PID) on your own plugins and ProjectData. The TAKX lock is held,
with no time cap, until you end the hold by any of:
  - closing TAKX,
  - pressing Enter or Ctrl-C here (TAKX keeps running),
  - kill $$   (from another terminal).
Agents that need TAKX wait for the lock meanwhile.
EOF
  STAGE=hold
  while kill -0 "$TAKX_PID" 2>/dev/null; do
    if [ -t 0 ]; then
      if read -r -t 1 _; then log "Enter pressed"; break; fi
    else
      sleep 1
    fi
  done
  kill -0 "$TAKX_PID" 2>/dev/null || log "TAKX was closed"
  exit 0
fi

# ---------------------------------------------------------------------------------------- session

if [ "$ISOLATED" = 1 ]; then
  # What an earlier session in this slot left, then the slot's watchdog (before anything is created), then memory. The
  # cap starts after the memory wait.
  STAGE=slot
  TOUCHED=1
  iso_leftover || exit "$EXIT_ENV"
  iso_sweep
  iso_watchdog_start
  STAGE=memory
  iso_wait_memory "$LOCK_WAIT" || { log "not enough memory for an isolated TAKX within ${LOCK_WAIT}s; TAKX was not started"; exit "$EXIT_LOCK"; }
  DEADLINE=$(($(now) + CAP))
fi
# A display that is already gone: wait for it (bounded) before touching TAKX at all (#59). With Xvfb the session
# doesn't need the owner's display (#126); Xephyr and the real backend do.
private_display_leftover
if [ "$(display_backend_choice)" != xvfb ] && [ -n "${DISPLAY:-}" ] && [ "$(display_state)" = no ]; then
  STAGE="wait for display"
  DISPLAY_LOST=1
  log "the X display $DISPLAY does not accept connections; TAKX is not touched until it does"
  wait_for_display || exit "$EXIT_DISPLAY"
fi
# A classic session that will stop the owner's TAKX and restart it in cleanup must be able to (#256): checked before the
# private display starts and before anything of the owner's is stopped.
if [ "$ISOLATED" = 0 ] && owner_restart_due; then
  STAGE="owner display"
  owner_display_refuse "this session" ", or use --isolated (which never stops the owner's TAKX)" || exit "$EXIT_DISPLAY"
fi
# The session's own X server (#126): DISPLAY and XAUTHORITY point at it from here on, for TAKX, --cmd and the
# hand-over command. Stopped in cleanup, on every exit path.
STAGE="private display"
OWNER_FP=$(owner_display_fp)
private_display_start || exit $?
[ "$DISPLAY_BACKEND" = real ] || log "owner's display ${OWNER_DISPLAY:-<unset>}: $OWNER_FP"

if [ "$ISOLATED" = 1 ]; then
  # The owner's side is recorded before anything of this session's runs, then the copy is made. Nothing of the owner's
  # is stopped, reset or edited.
  STAGE=copy
  iso_owner_before || exit "$EXIT_ENV"
  iso_prepare || exit "$EXIT_ENV"
else
STAGE=stop
TOUCHED=1
# A refusal (#256: the owner's TAKX appeared after the check above) has stopped nothing: cleanup touches nothing either.
stop_takx first || { rc=$?; [ "$rc" = "$EXIT_DISPLAY" ] && TOUCHED=0 || rc=$EXIT_ENV; exit "$rc"; }
# An earlier hand-over whose session died is undone before this session changes anything (#78).
handover_recover || exit "$EXIT_ENV"
# The owner's plugins (#244): what a killed session set aside is put back first, then plugins/ is recorded, then the
# owner's own jars are set aside for this session's run (reset_plugins) and put back in cleanup.
STAGE=plugins
owner_plugins_ready || exit "$EXIT_ENV"
owner_plugins_snapshot || exit "$EXIT_ENV"
backup_owner_prefs
STAGE=reset
reset_plugins || exit "$EXIT_ENV"
install_jars || exit "$EXIT_ENV"
fi
seed_data || { log "could not seed $DATA_DIR"; exit "$EXIT_ENV"; }
# The panel test hook's directory (#150); an isolated session made it in its work dir.
if [ "$ISOLATED" = 0 ]; then hook_dir_classic || exit "$EXIT_ENV"; fi
log "panel test hook: TAKX_REACTIVE_TEST_HOOK=$HOOK_DIR (each dev runtime opens its hook in plugins/<plugin id>/ there; takx-reactive hook finds them)"
log "apps to start (${APP_MODE}): ${APPS[*]:-none}; expected results: ${EXPECTS[*]:-none}; checks: $CHECKS"

# One run = start TAKX on the session's ProjectData, run --cmd, wait for the results. Between runs TAKX is
# stopped with SIGTERM (TAKX saves its project, Docking.xml and preferences on a clean exit) and started again
# on the same ProjectData. plugins/ is not touched between runs, and the lock is held throughout.
# A run that can't finish (TAKX fails to start or stop cleanly, the cap) ends the loop with ABORT_RC; results
# already written are still evaluated, so a failing check from an earlier run still wins (exit 1).
# A run that fails before its results because the display went away sets LOST (#59): see the attempt loop below.
results_ok=1
CMD_RC=""
ABORT_RC=""
LOST=0
# lost_or STAGE RC: a failed run; a lost display if display_lost_check says so, else ABORT_RC=RC.
lost_or() {
  if display_lost_check "$1"; then LOST=1; else ABORT_RC=$2; fi
}
run_attempt() {
  for RUN in $(seq 1 "$RUNS"); do
    if [ "$RUNS" -gt 1 ]; then
      RUN_TAG=" (run $RUN/$RUNS)"
      RESULTS_DIR=$RESULTS_ROOT/run$RUN
      mkdir -p "$RESULTS_DIR" || exit "$EXIT_ENV"
    fi
    [ "$ATTEMPT" -gt 1 ] && RUN_TAG="$RUN_TAG (attempt $ATTEMPT/$MAX_ATTEMPTS)"
    if [ "$RUN" -gt 1 ]; then
      STAGE="restart $RUN"
      # TAKX must still be running: one that exited on its own (crash, kill) may not have saved its state.
      if [ -z "$TAKX_PID" ] || ! kill -0 "$TAKX_PID" 2>/dev/null; then
        log "TAKX (pid ${TAKX_PID:-none}) exited on its own during run $((RUN - 1)); it may not have saved its state, so later runs can't be trusted"
        lost_or "TAKX exited after run $((RUN - 1))" "$EXIT_START"; return
      fi
      kill_cmd # what run $((RUN - 1))'s test command left running (#121)
      log "stopping TAKX cleanly for run $RUN/$RUNS"
      STOP_KILLED=0 # only this stop counts; the session's first stop may have had to SIGKILL a leftover or owner TAKX
      stop_takx || exit "$EXIT_ENV"
      TAKX_PID=""
      if [ "$STOP_KILLED" = 1 ]; then
        log "TAKX needed SIGKILL to stop after run $((RUN - 1)); it may not have saved its state, so later runs can't be trusted"
        ABORT_RC=$EXIT_START; return
      fi
      for f in error.log output.log; do cp "$TAKX_HOME/$f" "$OUT/${f%.log}.run$((RUN - 1)).log" 2>/dev/null; done
      log "ProjectData after run $((RUN - 1)): $(find "$DATA_DIR/ProjectData" -name Docking.xml -printf '%P ' 2>/dev/null)(Docking.xml files)"
      if [ "$(time_left)" -le 0 ]; then CAP_HIT=1; log "session cap (${CAP}s) hit before run $RUN"; return; fi
    fi
    STAGE="start$RUN_TAG"
    mark_log_position
    DUMP_REQUESTS_SEEN=0
    RUN_START_TS=$(now)
    DISPLAY_GONE=0; DISPLAY_PROBE_WARNED=0
    DISPLAY_FP=$(display_fingerprint)
    log "display ${DISPLAY:-<unset>}: $DISPLAY_FP"
    if [ "$(fp_field "$DISPLAY_FP" x)" = no ]; then
      log "the X display $DISPLAY does not accept connections${RUN_TAG}"
      lost_or "display gone before TAKX started" "$EXIT_START"; return
    fi
    if [ "$ISOLATED" = 1 ] && ! iso_start_gate "$(time_left)"; then
      log "not enough memory for the isolated TAKX before the cap${RUN_TAG}; TAKX was not started"; ABORT_RC=$EXIT_LOCK; return
    fi
    launch_takx session || { iso_start_done; lost_or "TAKX did not start" "$EXIT_START"; return; }
    iso_start_done
    if ! wait_ready; then
      [ "$CAP_HIT" = 1 ] || lost_or "TAKX not started" "$EXIT_START"
      return
    fi

    STAGE="test$RUN_TAG"
    [ -n "$CMD" ] && run_cmd
    if [ "$DISPLAY_GONE" = 1 ]; then lost_or "display gone while the test command ran" "$EXIT_START"; return; fi
    [ "$CAP_HIT" = 1 ] || wait_results || results_ok=0
    if [ "$CAP_HIT" = 0 ] && [ "$results_ok" = 0 ]; then
      # Results missing because TAKX exited or the display went: a lost display is retried; anything else
      # keeps today's verdict (results missing, exit 2).
      if display_lost_check "results missing"; then LOST=1; fi
    fi
    if [ "$CAP_HIT" = 1 ] || [ "$results_ok" = 0 ]; then return; fi
    RUNS_DONE=$RUN
    iso_inspect "$TAKX_PID"
  done
}

# attempt_failed_checks: does any results file of this attempt (or partial file) already report a failing check?
attempt_failed_checks() {
  local f
  while IFS= read -r f; do
    jq -e '[.checks[]? | .status] | any(. != "pass" and . != "skip")' "$f" >/dev/null 2>&1 && return 0
  done < <(find "$RESULTS_ROOT" -type f \( -name '*.json' -o -name '*.json.partial' \) 2>/dev/null)
  return 1
}

# prepare_retry: stop what is left of attempt 1, keep its files in <out>/attempt1/, and start over from run 1 on a
# fresh throw-away ProjectData. plugins/ (baseline + jars under test) is unchanged, the lock stays held and the
# cap (DEADLINE) is the same.
prepare_retry() {
  local a=$OUT/attempt1 f
  STAGE="retry"
  kill_cmd # what attempt 1's test command left running (#121)
  if [ -n "$(takx_pids)" ]; then stop_takx || exit "$EXIT_ENV"; fi
  TAKX_PID=""
  mkdir -p "$a"
  [ -d "$RESULTS_ROOT" ] && mv "$RESULTS_ROOT" "$a/results"
  for f in "$OUT"/cmd*.out "$OUT"/launcher.out "$OUT"/error.run*.log "$OUT"/output.run*.log; do [ -e "$f" ] && mv "$f" "$a/"; done
  cp "$TAKX_HOME/error.log" "$a/error.log" 2>/dev/null
  cp "$TAKX_HOME/output.log" "$a/output.log" 2>/dev/null
  if [ "$KEEP_DATA" = 1 ] && [ -d "$DATA_DIR" ]; then mv "$DATA_DIR" "$a/takx-data"; else rm -rf "$DATA_DIR"; fi
  seed_data || { log "could not seed $DATA_DIR"; exit "$EXIT_ENV"; }
  RESULTS_DIR=$RESULTS_ROOT; RUN_TAG=""
  results_ok=1; CMD_RC=""; ABORT_RC=""; LOST=0; RUNS_DONE=0; EXTERNAL_STOP=0; FOREIGN_WARNED=""; DISPLAY_WM_WARNED=""
  ATTEMPT=$((ATTEMPT + 1))
  log "retrying the session (attempt $ATTEMPT/$MAX_ATTEMPTS) on a fresh ProjectData; attempt 1's files are in $a/"
}

# Attempts (#59): a run that fails before its results because the display went away is not TAKX's failure. The
# session waits (bounded) for the display, then starts over once. It doesn't retry if attempt 1 already reported
# a failing check (a failing check wins), or if the cap leaves less than RETRY_MIN seconds. A lost display that is
# not retried, or a second one, ends the session with exit 6.
while [ "$MODE" = session ]; do
  run_attempt
  [ "$LOST" = 1 ] || break
  if [ "$ATTEMPT" -ge "$MAX_ATTEMPTS" ]; then
    log "the display was lost again in attempt $ATTEMPT; not retrying"; ABORT_RC=$EXIT_DISPLAY; break
  fi
  if attempt_failed_checks; then
    log "attempt $ATTEMPT already reported a failing check; not retrying (a failing check wins)"; ABORT_RC=$EXIT_DISPLAY; break
  fi
  if [ -n "$(takx_pids)" ]; then STAGE="retry"; stop_takx || exit "$EXIT_ENV"; TAKX_PID=""; fi
  STAGE="wait for display"
  # A private display that died is not coming back: the retry gets a new one (#126).
  if [ "$DISPLAY_BACKEND" != real ] && ! private_display_alive; then
    if ! private_display_restart; then
      # At the cap the session ends with the cap's exit code, as documented, not the display's (#241).
      if [ "$CAP_HIT" = 1 ]; then ABORT_RC=$EXIT_NO_RESULTS; else log "could not start a new private display for the retry"; ABORT_RC=$EXIT_DISPLAY; fi
      break
    fi
  fi
  if ! wait_for_display; then ABORT_RC=$EXIT_DISPLAY; break; fi
  if [ "$(time_left)" -lt "$RETRY_MIN" ]; then
    log "only $(time_left)s of the ${CAP}s cap left (< ${RETRY_MIN}s); not retrying"; ABORT_RC=$EXIT_DISPLAY; break
  fi
  prepare_retry
done
[ "$MODE" = handover ] && run_handover
STAGE=evaluate
evaluate_results
# A hand-over violation (a TAKX on another ProjectData; the rest is found in cleanup) fails the session whatever
# the results say.
if [ ${#HANDOVER_VIOLATIONS[@]} -gt 0 ]; then exit "$EXIT_FAIL"; fi
if [ "$CHECK_FAIL" -gt 0 ]; then exit "$EXIT_FAIL"; fi
if [ -n "$ABORT_RC" ]; then exit "$ABORT_RC"; fi
if [ "$CAP_HIT" = 1 ] || [ "$results_ok" = 0 ] || [ "$RES_MISSING" -gt 0 ] || [ "$RES_INVALID" -gt 0 ] ||
  { { [ ${#EXPECTS[@]} -gt 0 ] || [ "$RES_FILES" -gt 0 ]; } && [ "$CHECK_PASS" -eq 0 ]; }; then
  [ "$CHECK_PASS" -eq 0 ] && log "no check passed; a session needs at least one passing check to pass"
  exit "$EXIT_NO_RESULTS"
fi
if [ -n "$CMD_RC" ] && [ "$CMD_RC" != 0 ]; then exit "$EXIT_FAIL"; fi
exit "$EXIT_PASS"
