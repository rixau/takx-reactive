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
# Nothing may be created outside $WORK, even by a broken script under a mutation: the cwd's entries and the repo's git
# status are compared at the end.
CWD_BEFORE=$(ls -A) GIT_BEFORE=$(git -C "$REPO" status --porcelain 2>/dev/null)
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
  TAKX_SLOTS_DIR=$WORK/slots-usage TAKX_QUARANTINE_DIR=$WORK/quarantine TAKX_OWNER_STATE_DIR=$WORK/owner-state TAKX_HANDOVER_DIR=$WORK/handover \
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
# Written with a trailing slash, the symlink is still refused (#167: the path is made canonical only after this check).
TAKX_SLOTS_DIR=$WORK/slots-link/ "$SESSION" --isolated "${ARGS[@]}" --lock-wait 1 >"$WORK/log" 2>&1
expect_rc "symlinked slot dir with a trailing slash" $? 5
grep -q 'refusing to use it' "$WORK/log" && ok "a symlinked slot dir with a trailing slash reported as unsafe" || bad "trailing-slash symlink message"

# --- the script's functions, loaded on their own
# A one-line function (`f() { ...; }`) ends on its first line.
load() { local f; for f in "$@"; do eval "$(awk -v f="$f" '$0 ~ "^" f "\\(\\) \\{" {p = 1; if ($0 ~ /; }$/) {print; exit}} p {print} p && /^}/ {exit}' "$SESSION")"; done; }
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
# With FORKED=1 the fake keeps a forked copy of itself (a subshell that never execs) while it runs: what a real JVM's
# posix_spawn child is for a moment before it execs (#218, as #217's FakeTakx.setForkedChild). It has the fake's command
# line, comm and marker, and the fake as its parent; it ends within 0.1 s of the fake (or once the fake is a zombie).
fake() { # [FORKED=1] fake ARGV0 ARGS...
  local a0=$1 body='read -r -t 60 _ <>"$1"'; shift
  [ "${FORKED:-0}" = 1 ] && body='(while kill -0 $$ 2>/dev/null && ! grep -qs "^State:.*Z" /proc/$$/status; do sleep 0.1; done) & '$body
  mkdir -p "$WORK/bin"; [ -e "$WORK/bin/java" ] || ln -s "$(command -v bash)" "$WORK/bin/java"
  [ -p "$WORK/fifo" ] || mkfifo "$WORK/fifo"
  (exec -a "$a0" "$WORK/bin/java" -c "$body" "$a0" "$WORK/fifo" "$@") & FAKES+=($!)
}
# forked_child PID: PID's child that still has PID's command line, read from /proc without the code under test.
forked_child() {
  local c; for c in $(pgrep -P "$1"); do
    [ "$(tr '\0' ' ' <"/proc/$c/cmdline" 2>/dev/null)" = "$(tr '\0' ' ' <"/proc/$1/cmdline")" ] && echo "$c"
  done | head -n1
}
proc_start() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | cut -d' ' -f20; }
load runs_from_install takx_pids drop_forked_children classic_takx_pids iso_takx_pids classic_takx_ids
TAKX_PATTERN='^[^ ]*/java .*install4j\.org\.jboss\.modules\.Main_TAKX'
TAKX_MAIN_RE='install4j\.org\.jboss\.modules\.Main_TAKX'
FAKE_MARKER='-Dtakx.reactive.fake=' ISO_MARKER='-Dtakx.reactive.isolated=' SRC_HOME=$WORK/takx
# Each keeps a forked copy of itself (#218): every check below also proves the copy is never counted.
FORKED=1 fake "$WORK/takx/jre/bin/java" -Dprojectdata.dir=/x install4j.org.jboss.modules.Main_TAKX; owner=${FAKES[-1]}
FORKED=1 fake "$WORK/slot1/work/takx/jre/bin/java-takx-isolated" "-Dtakx.reactive.isolated=$WORK/slot1" install4j.org.jboss.modules.Main_TAKX; iso1=${FAKES[-1]}
FORKED=1 fake "$WORK/slot2/work/takx/jre/bin/java" "-Dtakx.reactive.isolated=$WORK/slot2" install4j.org.jboss.modules.Main_TAKX; iso2=${FAKES[-1]}
sleep 0.5
owner_c=$(forked_child "$owner") iso1_c=$(forked_child "$iso1") iso2_c=$(forked_child "$iso2")
[ -n "$owner_c" ] && [ -n "$iso1_c" ] && [ -n "$iso2_c" ] && [ "$(cat "/proc/$iso1_c/comm")" = java ] &&
  pgrep -f -- install4j.org.jboss.modules.Main_TAKX | grep -qx "$owner_c" && pgrep -f -- install4j.org.jboss.modules.Main_TAKX | grep -qx "$iso1_c" &&
  ok "precondition: each fake TAKX has a forked copy with its command line and comm, which pgrep matches (#218)" ||
  bad "no forked copies: owner $owner->'$owner_c', iso1 $iso1->'$iso1_c', iso2 $iso2->'$iso2_c'"
ISOLATED=0
classic=" $(takx_pids | tr '\n' ' ') "
[[ $classic == *" $owner "* ]] && ok "a classic session counts the install's TAKX" || bad "classic pids:$classic (owner $owner)"
# Only this test's fakes are compared: a real TAKX running on the machine matches the classic pattern too.
ours() { local p; while read -r p; do grep -qaF -- "$WORK/" "/proc/$p/cmdline" 2>/dev/null && echo "$p"; done; }
[ "$(takx_pids | ours | tr '\n' ' ')" = "$owner " ] && ok "a classic session counts the install's TAKX once, not also its forked child (#218)" || bad "classic pids:$classic (owner $owner, child $owner_c)"
ids=" $(classic_takx_ids) "
[[ $ids == *" $owner:$(proc_start "$owner") "* && $ids != *" $owner_c:"* ]] && ok "the owner-TAKX snapshot holds only the JVM, not its forked child (#218)" || bad "classic_takx_ids:$ids (owner $owner, child $owner_c)"
[[ $classic != *" $iso1 "* ]] && ok "a classic session doesn't count an isolated TAKX (renamed argv[0])" || bad "classic counts $iso1"
[[ $classic != *" $iso2 "* ]] && ok "a classic session doesn't count an isolated TAKX (marker, argv[0] not renamed)" || bad "classic counts $iso2"
# The classic pattern of older versions of the script matches neither the renamed one.
! pgrep -f -- "$TAKX_PATTERN" | grep -qx "$iso1" && ok "the classic pattern itself doesn't match a renamed isolated TAKX" || bad "pattern matches $iso1"
ISOLATED=1 SLOT_DIR=$WORK/slot1
[ "$(takx_pids | tr '\n' ' ')" = "$iso1 " ] && ok "an isolated session counts only its slot's TAKX" || bad "slot1 pids: $(takx_pids | tr '\n' ' ')"
SLOT_DIR=$WORK/slot
[ -z "$(takx_pids)" ] && ok "a slot dir that is a prefix of another matches nothing" || bad "prefix matched: $(takx_pids)"
SLOT_DIR=$WORK/slot2
[ "$(takx_pids | tr '\n' ' ')" = "$iso2 " ] && ok "an isolated session counts its slot's TAKX once, not also its forked child (#218)" || bad "slot2 pids: $(takx_pids | tr '\n' ' ') (child $iso2_c)"
# The slot watchdog's own lookup (it stops a slot's TAKX once its session is gone): the JVM, not its forked child.
eval "$(awk '/^readonly ISO_WATCHDOG_SH=/ {p = 1; next} p && /^'"'"'$/ {exit} p' "$SESSION" | sed -n '/^takx() {/,/; }$/p')"
[ "$(takx "$ISO_MARKER$WORK/slot1" | tr '\n' ' ')" = "$iso1 " ] && ok "the slot watchdog finds the slot's TAKX once, not also its forked child (#218)" ||
  bad "watchdog takx: $(takx "$ISO_MARKER$WORK/slot1" | tr '\n' ' ') (iso1 $iso1, child $iso1_c)"
# drop_forked_children itself: a pid whose parent is listed is dropped, a pid that is gone is dropped, the rest kept.
true & gone=$!; wait $gone
[ "$(printf '%s\n' "$iso1_c" "$owner" "$gone" "$iso1" | drop_forked_children | tr '\n' ' ')" = "$owner $iso1 " ] &&
  ok "drop_forked_children keeps the topmost matches and drops a forked child and a gone pid" || bad "drop_forked_children: $(printf '%s\n' "$iso1_c" "$owner" "$gone" "$iso1" | drop_forked_children | tr '\n' ' ')"

# iso_mem_state: every running isolated TAKX (any slot: the two fakes with a marker, not the install's) reserves what it
# may still grow by, ISO_PEAK less its RSS, out of MemAvailable.
load iso_mem_state
ISO_PEAK=1000000 SLOTS_DIR=$WORK/no-pool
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
# #172: a short socket dir a killed TAKX left (named in hook.json) is removed with the hook dir; anything else it names
# (not takx-hook-<n>, a symlink) is left alone. A hook that did not open is warned about and kept for summary.json.
log() { echo "$*" >>"$WORK/log"; }; warn() { log "WARNING: $*"; }
HOOK_ERROR=""
hook_dir_create "$WORK/h172/hook"; mkdir -m 700 "$WORK/h172/takx-hook-123" "$WORK/h172/keep"; touch "$WORK/h172/takx-hook-123/hook.sock"
printf '{"pid":1,"socket":"%s","token":"t"}' "$WORK/h172/takx-hook-123/hook.sock" >"$HOOK_DIR/hook.json"
hook_dir_remove; [ ! -e "$WORK/h172/hook" ] && [ ! -e "$WORK/h172/takx-hook-123" ] && [ -z "$HOOK_ERROR" ] &&
  ok "hook_dir_remove removes a short socket dir hook.json names (#172)" || bad "short socket dir left: $(ls "$WORK/h172")"
ln -s "$WORK/h172/keep" "$WORK/h172/takx-hook-456"
for target in "$WORK/h172/keep" "$WORK/h172/takx-hook-456"; do
  hook_dir_create "$WORK/h172/hook"; printf '{"pid":1,"socket":"%s/hook.sock","token":"t"}' "$target" >"$HOOK_DIR/hook.json"; hook_dir_remove
done
[ -d "$WORK/h172/keep" ] && [ -L "$WORK/h172/takx-hook-456" ] && ok "hook_dir_remove leaves a socket dir that isn't a real takx-hook-<n>" ||
  bad "removed what hook.json named: $(ls "$WORK/h172")"
hook_dir_create "$WORK/h172/hook"; printf '{"pid":1,"error":"hook.sock is 177 bytes (#172)"}' >"$HOOK_DIR/hook.json"; : >"$WORK/log"
hook_dir_remove; [ "$HOOK_ERROR" = "hook.sock is 177 bytes (#172)" ] && grep -q 'WARNING: the panel test hook did not open: hook.sock is 177' "$WORK/log" &&
  ok "a hook that did not open is warned about and kept for summary.json (hookError)" || bad "hook error: '$HOOK_ERROR'"
# #306: one hook per plugin in <dir>/plugins/<id>/: each one's short socket dir is removed, each failure is warned
# about and joined in hookError as "<plugin>: <why>"; a symlinked plugin dir is not followed.
hook_dir_create "$WORK/h306/hook"; mkdir -m 700 -p "$HOOK_DIR/plugins/alpha" "$HOOK_DIR/plugins/beta" "$WORK/h306/takx-hook-77" "$WORK/h306/other/takx-hook-88"
touch "$WORK/h306/takx-hook-77/hook.sock" "$WORK/h306/other/takx-hook-88/hook.sock"; ln -s "$WORK/h306/other" "$HOOK_DIR/plugins/gamma"
printf '{"pid":1,"plugin":"alpha","socket":"%s","token":"t"}' "$WORK/h306/takx-hook-77/hook.sock" >"$HOOK_DIR/plugins/alpha/hook.json"
printf '{"pid":1,"plugin":"beta","error":"no short dir (#172)"}' >"$HOOK_DIR/plugins/beta/hook.json"
printf '{"pid":1,"plugin":"gamma","socket":"%s","token":"t"}' "$WORK/h306/other/takx-hook-88/hook.sock" >"$WORK/h306/other/hook.json"
: >"$WORK/log"; HOOK_ERROR=""
hook_dir_remove; [ ! -e "$WORK/h306/hook" ] && [ ! -e "$WORK/h306/takx-hook-77" ] && [ -d "$WORK/h306/other/takx-hook-88" ] &&
  [ "$HOOK_ERROR" = "beta: no short dir (#172)" ] && grep -q 'WARNING: the panel test hook of beta did not open: no short dir' "$WORK/log" &&
  ok "hook_dir_remove reads every plugin's hook.json (#306): short socket dirs removed, errors kept per plugin" ||
  bad "per-plugin hook dirs: error '$HOOK_ERROR', left: $(ls "$WORK/h306")"
OUT=$WORK/$(printf 'y%.0s' $(seq 50)); mkdir -p "$OUT"; HOOK_DIR=""
TMPDIR=$WORK hook_dir_classic && [[ $HOOK_DIR == "$WORK"/takx-hook.* ]] &&
  ok "a classic hook dir keeps room for plugins/<id>/hook.sock (#306)" || bad "classic hook dir with no room for plugins/<id>: $HOOK_DIR"
hook_dir_remove
grep -q 'hookError: (if $hookError' "$SESSION" && grep -B3 'if \[ -d "\$WORK" \]; then' "$SESSION" | grep -q '^  hook_dir_remove' &&
  ok "summary.json has hookError; an isolated session's cleanup runs hook_dir_remove before removing its work dir" || bad "hookError/iso_cleanup wiring"
grep -q 'TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR"' "$SESSION" && [ "$(grep -c 'TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR"' "$SESSION")" = 5 ] &&
  grep -q -- '-u TAKX_REACTIVE_TEST_HOOK' "$SESSION" &&
  ok "the hook dir goes to both session TAKX launches, the copy's JVM wrapper, --cmd and --hand-over; never the owner's TAKX" ||
  bad "TAKX_REACTIVE_TEST_HOOK wiring: $(grep -c 'TAKX_REACTIVE_TEST_HOOK="$HOOK_DIR"' "$SESSION")"

# --- #167: a slots dir written differently (relative, trailing slashes) is made canonical when a slot is taken, so a
# correct session's TAKX, whose exe, cwd and files the kernel reports resolved, passes the settings check.
RWORK=$(realpath "$WORK")
load now slot_acquire slot_holders iso_is_jvm iso_settings iso_shared_path iso_shared iso_violation iso_inspect
warn() { log "WARNING: $*"; }
LOCK_WAIT=2 SLOTS=3
SLOTS_DIR="pool//"
(cd "$WORK" && slot_acquire && exec 9>&- && echo "$SLOT $SLOTS_DIR") >"$WORK/acq" 2>>"$WORK/fn.log"
[ "$(cat "$WORK/acq")" = "1 $RWORK/pool" ] && ok "a relative slots dir with trailing slashes is made canonical: $(cat "$WORK/acq")" ||
  bad "slot_acquire gave '$(cat "$WORK/acq")', wanted '1 $RWORK/pool'"
# The settings check below uses its own absolute paths under $WORK, never what slot_acquire returned (a broken
# slot_acquire would return a relative path and make the test write into the cwd).
SLOTS_DIR=$RWORK/pool SLOT=1
SLOT_DIR=$SLOTS_DIR/$SLOT WORK_SAVE=$WORK
WORK=$SLOT_DIR/work TAKX_HOME=$SLOT_DIR/work/takx OUT=$RWORK/iso-out DATA_DIR=$RWORK/iso-out/takx-data
mkdir -p "$TAKX_HOME/jre/bin" "$WORK/home" "$WORK/tmp" "$WORK/jvm/bin" "$OUT/isolated" "$DATA_DIR"
cp "$(command -v bash)" "$TAKX_HOME/jre/bin/java"
mkfifo "$WORK/fifo"
SRC_HOME=$RWORK/takx OWNER_ROOT=$RWORK/owner-data OWNER_HOME=$RWORK/owner-home RUN=1 RUNS=1 ISO_FIXED_LIST="4242"
ISO_VIOLATIONS=() ISO_SHARED=() ISO_FIXED_PORTS=() ISO_SETTINGS_BAD=(); declare -A ISO_CHECK=()
# A correct isolated TAKX: the copy's JRE (a java binary), cwd in the copy, its own settings.
(cd "$TAKX_HOME" && export HOME="$WORK/home" TMPDIR="$WORK/tmp" && exec -a "$TAKX_HOME/jre/bin/java-takx-isolated" "$TAKX_HOME/jre/bin/java" \
  -c 'read -r -t 60 _ <"$1"' x "$WORK/fifo" "-Dprojectdata.dir=$DATA_DIR" "-Duser.home=$WORK/home" "-Djava.io.tmpdir=$WORK/tmp" \
  "$ISO_MARKER$SLOT_DIR" install4j.org.jboss.modules.Main_TAKX </dev/null >/dev/null 2>&1) & FAKES+=($!); good=${FAKES[-1]}
sleep 0.5
[ "$(iso_takx_pids | tr '\n' ' ')" = "$good " ] && ok "the slot's TAKX is found by its marker" || bad "slot pids: $(iso_takx_pids | tr '\n' ' ')"
iso_inspect "$good"
[ "${ISO_CHECK[takx-settings]:-}" = own ] && [ ${#ISO_VIOLATIONS[@]} = 0 ] &&
  ok "a correct session's TAKX passes the settings check with the slots dir written as 'pool//'" ||
  bad "settings: ${ISO_CHECK[takx-settings]:-unset}, violations: ${ISO_VIOLATIONS[*]+${ISO_VIOLATIONS[*]}}"
kill "$good" 2>/dev/null; wait "$good" 2>/dev/null

# --- #167: the copy's JVM wrapper (a bash script named java) carries the marker and the main class for a few ms before
# it execs, with bash as its exe and the command's environment. It is never sampled as the session's TAKX.
printf '#!/bin/bash\nread -r -t 60 _ <"$1"\n' >"$WORK/jvm/bin/java"; chmod 755 "$WORK/jvm/bin/java"
(cd "$RWORK" && exec env HOME="$RWORK/owner-home" TMPDIR=/tmp "$WORK/jvm/bin/java" "$WORK/fifo" "$ISO_MARKER$SLOT_DIR" \
  install4j.org.jboss.modules.Main_TAKX </dev/null >/dev/null 2>&1) & FAKES+=($!); wrapper=${FAKES[-1]}
sleep 0.5
ISO_VIOLATIONS=() ISO_SETTINGS_BAD=(); ISO_CHECK=()
[ "$(cat "/proc/$wrapper/comm")" = java ] && [ "$(iso_takx_pids | tr '\n' ' ')" = "$wrapper " ] &&
  ok "precondition: the wrapper looks like the slot's TAKX by comm, marker and main class (exe $(readlink "/proc/$wrapper/exe"))" ||
  bad "wrapper not matched: comm $(cat "/proc/$wrapper/comm" 2>/dev/null), pids $(iso_takx_pids | tr '\n' ' ')"
iso_inspect "$wrapper"
[ -z "${ISO_CHECK[takx-settings]:-}" ] && [ ${#ISO_VIOLATIONS[@]} = 0 ] && ok "the wrapper before its exec is not sampled: no violation" ||
  bad "wrapper sampled: settings ${ISO_CHECK[takx-settings]:-unset}, violations: ${ISO_VIOLATIONS[*]+${ISO_VIOLATIONS[*]}}"
kill "$wrapper" 2>/dev/null; wait "$wrapper" 2>/dev/null
# A JVM whose java binary was deleted (or replaced) while it runs: the kernel reports '<path>/java (deleted)'. Still sampled.
mkdir -p "$RWORK/del"; cp "$(command -v bash)" "$RWORK/del/java"
("$RWORK/del/java" -c 'read -r -t 60 _ <"$1"' x "$WORK/fifo" </dev/null >/dev/null 2>&1) & FAKES+=($!); deleted=${FAKES[-1]}
sleep 0.3; rm -f "$RWORK/del/java"
[[ $(readlink "/proc/$deleted/exe") == *"/java (deleted)" ]] && iso_is_jvm "$deleted" &&
  ok "a JVM whose binary was deleted is still a JVM ($(readlink "/proc/$deleted/exe"))" || bad "deleted binary: exe '$(readlink "/proc/$deleted/exe")', iso_is_jvm $(iso_is_jvm "$deleted" && echo yes || echo no)"
kill "$deleted" 2>/dev/null; wait "$deleted" 2>/dev/null
WORK=$WORK_SAVE

# --- #167: a hand-over's TAKX goes through the memory gate: the hand-over reserves a peak for its slot, which every
# other session's gate counts while that slot has no TAKX (and by its RSS once one runs); a dead session's counts nothing.
load iso_wait_memory iso_start_gate iso_start_done iso_handover_reserve iso_handover_unreserve
ISO_PEAK=1000000 ISO_HEADROOM=0 ISO_MAX_PSI=101 SLOTS_DIR=$RWORK/respool
mkdir -p "$SLOTS_DIR"
fake "$RWORK/respool/2/work/takx/jre/bin/java-takx-isolated" "$ISO_MARKER$RWORK/respool/2" install4j.org.jboss.modules.Main_TAKX
sleep 0.5
read -r _ _ _ r0 < <(iso_mem_state)
printf '%s %s\n' "$$" "$(proc_start $$)" >"$SLOTS_DIR/3.reserved"
read -r _ _ _ r1 < <(iso_mem_state)
d=$((r1 - r0)); [ "$d" -ge 999990 ] && [ "$d" -le 1000010 ] && ok "a live hand-over's reservation for a slot with no TAKX counts a full peak (+$d MB)" || bad "reservation added $d MB"
rm -f "$SLOTS_DIR/3.reserved"
printf '%s %s\n' "$$" "$(proc_start $$)" >"$SLOTS_DIR/2.reserved"
read -r _ _ _ r2 < <(iso_mem_state)
d=$((r2 - r0)); [ "${d#-}" -le 10 ] && ok "a reservation for a slot whose TAKX runs isn't counted twice (+$d MB)" || bad "slot 2 counted twice: +$d MB"
rm -f "$SLOTS_DIR/2.reserved"
sleep 30 & dead=$!; dead_st=$(proc_start $dead); kill $dead; wait $dead 2>/dev/null
printf '%s %s\n' "$dead" "$dead_st" >"$SLOTS_DIR/3.reserved"
read -r _ _ _ r3 < <(iso_mem_state)
d=$((r3 - r0)); [ "${d#-}" -le 10 ] && ok "a reservation whose session is gone counts nothing (+$d MB)" || bad "dead reservation added $d MB"
rm -f "$SLOTS_DIR/3.reserved"
ISO_PEAK=1 SLOT=4 DEADLINE=$(($(now) + 20))
iso_handover_reserve 5 && [ "$(cat "$SLOTS_DIR/4.reserved")" = "$$ $(proc_start $$)" ] && flock -n "$SLOTS_DIR/start.lock" true &&
  ok "iso_handover_reserve takes the gate, writes the slot's reservation and releases the start lock" || bad "iso_handover_reserve: $(cat "$SLOTS_DIR/4.reserved" 2>&1)"
iso_handover_unreserve; [ ! -e "$SLOTS_DIR/4.reserved" ] && ok "iso_handover_unreserve removes it" || bad "reservation left"
ISO_PEAK=1000000000
! iso_handover_reserve 1 && [ ! -e "$SLOTS_DIR/4.reserved" ] && ok "no room: no reservation, the gate gives up" || bad "reserved without room"
# Wiring: an isolated hand-over reserves before its command runs and drops the reservation once the command ends.
r=$(grep -n 'iso_handover_reserve "$(time_left)"' "$SESSION" | cut -d: -f1); c=$(grep -n 'setsid bash -c "$HANDOVER_CMD"' "$SESSION" | cut -d: -f1)
u=$(awk -v c="$c" 'NR > c && /iso_handover_unreserve/ {print NR; exit}' "$SESSION")
[ -n "$r" ] && [ -n "$c" ] && [ -n "$u" ] && [ "$r" -lt "$c" ] && grep -A3 '^iso_cleanup() {' "$SESSION" | grep -q iso_handover_unreserve &&
  ok "run_handover reserves before the command (line $r < $c), unreserves after it (line $u) and in cleanup" || bad "hand-over wiring: reserve $r, command $c, unreserve $u"

[ "$(ls -A)" = "$CWD_BEFORE" ] && [ "$(git -C "$REPO" status --porcelain 2>/dev/null)" = "$GIT_BEFORE" ] &&
  ok "nothing was created outside the test's temp dir (cwd and git status unchanged)" ||
  bad "files appeared outside the temp dir: $(diff <(echo "$CWD_BEFORE") <(ls -A) | grep '^>'; diff <(echo "$GIT_BEFORE") <(git -C "$REPO" status --porcelain) | grep '^>')"

echo
echo "takx-session-isolated.test: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
