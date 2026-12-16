#!/usr/bin/env bash
# Tests for scripts/takx-session.sh --isolated (#150) that need no TAKX: the usage rules, a slot timeout and an unsafe
# slot directory (exit before anything starts), TAKX's default network inputs and outputs disabled in a ProjectData
# file, and which processes a classic and an isolated session count as TAKX. The rest needs a real TAKX:
# scripts/probe/selftest.sh isolated isolated-parallel isolated-beside-classic isolated-kill isolated-kill-all ...
#
#   scripts/test/takx-session-isolated.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SESSION="$REPO/scripts/takx-session.sh"
WORK=$(mktemp -d)
FAKES=()
cleanup() { local p; for p in "${FAKES[@]+"${FAKES[@]}"}"; do kill "$p" 2>/dev/null; done; rm -rf "$WORK"; }
trap cleanup EXIT

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$WORK/log" 2>/dev/null | tail -6; }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }

# A stand-in install: the script checks only that its launcher is executable before it takes a slot.
mkdir -p "$WORK/takx" && printf '#!/bin/sh\nexit 1\n' >"$WORK/takx/TAKX" && chmod +x "$WORK/takx/TAKX"
touch "$WORK/a.jar"
# Every path the script could touch is a throw-away one, so even a broken usage rule never reaches the machine's real
# slot pool, lock, state, sessions, quarantine or hand-over snapshot.
export TAKX_HOME=$WORK/takx TAKX_STATE_DIR=$WORK/state TAKX_LOCK_FILE=$WORK/lock TAKX_SESSION_ROOT=$WORK/sessions \
  TAKX_SLOTS_DIR=$WORK/slots-usage TAKX_QUARANTINE_DIR=$WORK/quarantine TAKX_HANDOVER_DIR=$WORK/handover \
  TAKX_SPIKE_HOME=$WORK/spike TAKX_SESSION_DISPLAY=real TAKX_LOCK_WAIT=2 TAKX_SESSION_CAP=20
ARGS=(--jar "$WORK/a.jar" --app 'a.b/C' --expect c)

# --- usage
"$SESSION" --isolated --hold >"$WORK/log" 2>&1; expect_rc "--isolated --hold" $? 64
"$SESSION" --isolated --restore never "${ARGS[@]}" >"$WORK/log" 2>&1; expect_rc "--isolated --restore" $? 64
TAKX_SESSION_SLOTS=0 "$SESSION" --isolated "${ARGS[@]}" >"$WORK/log" 2>&1; expect_rc "TAKX_SESSION_SLOTS=0" $? 64
TAKX_SESSION_SLOTS=17 "$SESSION" --isolated "${ARGS[@]}" >"$WORK/log" 2>&1; expect_rc "TAKX_SESSION_SLOTS=17" $? 64
TAKX_ISOLATED_XMX='3g -Dx=y' "$SESSION" --isolated "${ARGS[@]}" >"$WORK/log" 2>&1; expect_rc "TAKX_ISOLATED_XMX with an extra option" $? 64
TAKX_ISOLATED_PEAK_MB=lots "$SESSION" --isolated "${ARGS[@]}" >"$WORK/log" 2>&1; expect_rc "TAKX_ISOLATED_PEAK_MB=lots" $? 64
TAKX_ISOLATED_HEADROOM_MB=-1 "$SESSION" --isolated "${ARGS[@]}" >"$WORK/log" 2>&1; expect_rc "TAKX_ISOLATED_HEADROOM_MB=-1" $? 64
[ ! -e "$WORK/slots-usage" ] && [ ! -e "$WORK/state" ] && ok "a refused usage creates nothing, not even in the throw-away dirs" || bad "a refused usage created state"

# --- every slot busy: exit 4 after --lock-wait, nothing created, the global lock never taken
mkdir -m 700 "$WORK/slots"
flock "$WORK/slots/1.lock" sleep 6 & FAKES+=($!)
flock "$WORK/slots/2.lock" sleep 6 & FAKES+=($!)
sleep 0.3
t0=$SECONDS
TAKX_SLOTS_DIR=$WORK/slots TAKX_SESSION_SLOTS=2 "$SESSION" --isolated "${ARGS[@]}" --lock-wait 2 --out "$WORK/out-busy" >"$WORK/log" 2>&1
expect_rc "all slots busy" $? 4
grep -q 'SLOT TIMEOUT after 2s: all 2 isolated slots busy' "$WORK/log" && [ $((SECONDS - t0)) -lt 10 ] && ok "slot timeout reported after --lock-wait" || bad "slot timeout message"
[ ! -e "$WORK/out-busy" ] && [ ! -e "$WORK/slots/1/work" ] && ok "nothing created while waiting" || bad "something was created"
[ ! -e "$WORK/lock" ] && [ ! -e "$WORK/state/holder" ] && ok "the global lock file was never opened" || bad "the global lock was used"

# --- a slot directory that isn't this user's own directory is refused (exit 5)
ln -s "$WORK/slots" "$WORK/slots-link"
TAKX_SLOTS_DIR=$WORK/slots-link "$SESSION" --isolated "${ARGS[@]}" --lock-wait 1 >"$WORK/log" 2>&1
expect_rc "symlinked slot dir" $? 5
grep -q 'refusing to use it' "$WORK/log" && ok "unsafe slot dir reported" || bad "unsafe slot dir message"

# --- the script's functions, loaded on their own
load() { local f; for f in "$@"; do eval "$(awk -v f="$f" '$0 ~ "^" f "\\(\\) \\{" {p = 1} p {print} p && /^}/ {exit}' "$SESSION")"; done; }
log() { echo "$*" >>"$WORK/fn.log"; }

# iso_network_off: every enabled entry under DefaultInputs/DefaultOutputs (any depth) is off; nothing else changes.
load iso_network_off
cat >"$WORK/props.xml" <<'XML'
<preferences><root type="user"><node name="rx"><node name="program"><node name="CommonCommo">
  <map><entry key="enabled" value="true"/></map>
  <node name="DefaultInputs">
    <map/>
    <node name="Default"><map><entry key="uri" value="udp://0.0.0.0:4242"/><entry key="enabled" value="true"/></map></node>
    <node name="Default TCP">
      <map>
        <entry key="uri" value="tcp://0.0.0.0:4242"/>
        <entry key="enabled" value="true"/>
      </map>
    </node>
  </node>
  <node name="DefaultOutputs">
    <map/>
    <node name="SA Multicast">
      <map>
        <entry key="uri" value="udp://239.2.3.1:6969"/>
        <entry key="enabled" value="true"/>
      </map>
    </node>
  </node>
  <node name="Other"><map><entry key="enabled" value="true"/></map></node>
</node></node></node></root></preferences>
XML
cp "$WORK/props.xml" "$WORK/props.orig"
if iso_network_off "$WORK/props.xml"; then ok "iso_network_off succeeded"; else bad "iso_network_off failed"; fi
[ "$(grep -c 'value="false"' "$WORK/props.xml")" = 3 ] && ok "every input and output is off, one-line and multi-line nodes alike" || bad "$(grep -c 'value="false"' "$WORK/props.xml") off"
[ "$(diff "$WORK/props.orig" "$WORK/props.xml" | grep -c '^>')" = 3 ] && grep -q '<node name="Other"><map><entry key="enabled" value="true"/>' "$WORK/props.xml" &&
  ok "nothing outside DefaultInputs and DefaultOutputs changed" || bad "other lines changed: $(diff "$WORK/props.orig" "$WORK/props.xml")"
# A file without them (another TAKX version) is refused, so the session stops (exit 5) instead of running with fixed ports.
printf '<preferences><node name="rx"><map><entry key="enabled" value="true"/></map></node></preferences>\n' >"$WORK/none.xml"
! iso_network_off "$WORK/none.xml" && grep -q 'could not disable' "$WORK/fn.log" && ok "a file with no network defaults is refused" || bad "no network defaults accepted"

# classic_takx_pids / iso_takx_pids: fake TAKX processes: bash run through a symlink named java (so its comm is java,
# like a JVM's) under the argv[0] TAKX's would have, waiting on a fifo; pgrep sees the command line TAKX's would have.
fake() { # fake ARGV0 ARGS...
  local a0=$1; shift
  mkdir -p "$WORK/bin"; [ -e "$WORK/bin/java" ] || ln -s "$(command -v bash)" "$WORK/bin/java"
  [ -p "$WORK/fifo" ] || mkfifo "$WORK/fifo"
  (exec -a "$a0" "$WORK/bin/java" -c 'read -r -t 60 _ <>"$1"' "$a0" "$WORK/fifo" "$@") & FAKES+=($!)
}
proc_start() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f20; }
load runs_from_install takx_pids classic_takx_pids iso_takx_pids
TAKX_PATTERN='^[^ ]*/java .*install4j\.org\.jboss\.modules\.Main_TAKX'
TAKX_MAIN_RE='install4j\.org\.jboss\.modules\.Main_TAKX'
FAKE_MARKER='-Dtakx.reactive.fake=' ISO_MARKER='-Dtakx.reactive.isolated=' SRC_HOME=$WORK/takx
fake "$WORK/takx/jre/bin/java" -Dprojectdata.dir=/x install4j.org.jboss.modules.Main_TAKX; owner=${FAKES[-1]}
fake "$WORK/slot1/work/takx/jre/bin/java-takx-isolated" "-Dtakx.reactive.isolated=$WORK/slot1" install4j.org.jboss.modules.Main_TAKX; iso1=${FAKES[-1]}
fake "$WORK/slot2/work/takx/jre/bin/java" "-Dtakx.reactive.isolated=$WORK/slot2" install4j.org.jboss.modules.Main_TAKX; iso2=${FAKES[-1]}
sleep 0.5
ISOLATED=0
classic=" $(takx_pids | tr '\n' ' ') "
[[ $classic == *" $owner "* ]] && ok "a classic session counts the install's TAKX" || bad "classic pids:$classic (owner $owner)"
[[ $classic != *" $iso1 "* ]] && ok "a classic session doesn't count an isolated TAKX (renamed argv[0])" || bad "classic counts $iso1"
[[ $classic != *" $iso2 "* ]] && ok "a classic session doesn't count an isolated TAKX (marker, argv[0] not renamed)" || bad "classic counts $iso2"
# The classic pattern of older versions of the script matches neither the renamed one.
! pgrep -f -- "$TAKX_PATTERN" | grep -qx "$iso1" && ok "the classic pattern itself doesn't match a renamed isolated TAKX" || bad "pattern matches $iso1"
ISOLATED=1 SLOT_DIR=$WORK/slot1
[ "$(takx_pids | tr '\n' ' ')" = "$iso1 " ] && ok "an isolated session counts only its slot's TAKX" || bad "slot1 pids: $(takx_pids | tr '\n' ' ')"
SLOT_DIR=$WORK/slot
[ -z "$(takx_pids)" ] && ok "a slot dir that is a prefix of another matches nothing" || bad "prefix matched: $(takx_pids)"

# iso_mem_state: every running isolated TAKX (any slot: the two fakes with a marker, not the install's) reserves what it
# may still grow by, ISO_PEAK less its RSS, out of MemAvailable.
load iso_mem_state
ISO_PEAK=1000000
read -r usable psi avail reserve < <(iso_mem_state)
[ "$reserve" -gt 1990000 ] && [ "$reserve" -le 2000000 ] && [ "$usable" = $((avail - reserve)) ] &&
  ok "the memory gate reserves the peak less the RSS of each of the 2 running isolated TAKX ($reserve MB), not the install's" || bad "reserve $reserve usable $usable avail $avail"

# hook_dir_create / hook_dir_classic / hook_dir_remove (#150): the panel test hook's directory is the session's own,
# mode 700 whatever the umask; a classic session's is <out>/hook unless the socket path would be too long.
load hook_dir_create hook_dir_classic hook_dir_remove
HOOK_DIR=""
(umask 000 && hook_dir_create "$WORK/hookdir/hook") && HOOK_DIR=$WORK/hookdir/hook
[ "$(stat -c %a "$WORK/hookdir/hook")" = 700 ] && ok "the hook dir is mode 700 even with umask 000" || bad "hook dir mode $(stat -c %a "$WORK/hookdir/hook")"
OUT=$WORK/o; mkdir -p "$OUT"; HOOK_DIR=""
hook_dir_classic && [ "$HOOK_DIR" = "$WORK/o/hook" ] && ok "a classic session's hook dir is <out>/hook" || bad "classic hook dir $HOOK_DIR"
OUT=$WORK/$(printf 'x%.0s' $(seq 90)); mkdir -p "$OUT"; HOOK_DIR=""
TMPDIR=$WORK hook_dir_classic && [[ $HOOK_DIR == "$WORK"/takx-hook.* ]] && [ "$(stat -c %a "$HOOK_DIR")" = 700 ] &&
  ok "a long --out gets a short temp hook dir (a socket path has ~107 bytes)" || bad "long out: $HOOK_DIR"
touch "$HOOK_DIR/hook.json"; hook_dir_remove; [ ! -e "$HOOK_DIR" ] && ok "hook_dir_remove removes it" || bad "hook dir left"
grep -q 'TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR"' "$SESSION" && [ "$(grep -c 'TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR"' "$SESSION")" = 5 ] &&
  grep -q -- '-u TAKX_REACTIVE_TEST_HOOK' "$SESSION" &&
  ok "the hook dir goes to both session TAKX launches, the copy's JVM wrapper, --cmd and --hand-over; never the owner's TAKX" ||
  bad "TAKX_REACTIVE_TEST_HOOK wiring: $(grep -c 'TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR"' "$SESSION")"

echo
echo "takx-session-isolated.test: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
