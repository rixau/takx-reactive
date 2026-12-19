#!/usr/bin/env bash
# The multi-version fixture (#312) in TAKX: plugin A (this checkout's takx-reactive line) and plugin B (the pinned
# earlier line of compat-commit) with the JavaFX host alone (plugin.takx-reactive-javafx, #301), no shared runtime jar,
# each scenario in its own isolated TAKX session (scripts/takx-session.sh --isolated, 10 minute cap) beside any TAKX
# you have open, never touching it. e2e/mv-e2e.mjs drives each session through both plugins' own panel test hooks.
#
#   a-first  A's panel opens, its page loads; then B's
#   b-first  the other way round
#   both     both at once
#   hidpi    both at once in a TAKX started with -J-Dsun.java2d.uiScale=2 (a --hand-over that starts the copy's TAKX)
#
# Each scenario checks: each page reaches its own copy (runtime and bridge versions, relocated runtime class), the hook
# lists both, the docks settle and each panel shows (A docks right, B left; TAKX may stack them), each page's console lines are tagged
# with its own plugin and panel (no console:unknown), A -> B and B -> A inbox host events arrive with the sender in
# `from`, each page's swatch is painted at the scenario's scale in device pixels on the display (1x, or 2x for hidpi,
# where takx.log must also say glass.gtk.uiScale was set exactly once), A stops and starts while B's panel stays open
# and B's bridge answers throughout, A comes back and events flow again, and no ERROR from our code in takx.log. Then,
# once for the whole run: the owner's side is unchanged (as fixtures/arsenal-shaped/e2e/run.sh checks it).
#
# Usage: fixtures/multi-version/e2e/run.sh [--no-build] [--out DIR] [SCENARIO...]   (default: all four)
#   --no-build  use the JavaFX host jar, both plugins' jars and the CLI already built (CI builds them in an earlier step)
#   (default)   build them: ./gradlew :javafx-host:jar, fixtures/multi-version/build.sh, the CLI
# Prints one line per check; exit 0 only if every scenario passed. --out DIR keeps each session's output in DIR/<scenario>
# (default: a new temp dir, printed at the end). The install is $TAKX_HOME (default /opt/TAKX), only ever read.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
FIXTURE=$(cd "$HERE/.." && pwd)
ROOT=$(cd "$FIXTURE/../.." && pwd)
HV=$(tr -d '[:space:]' <"$ROOT/javafx-host/version.txt")
BUILD=1 OUT="" SCEN=()
while [ $# -gt 0 ]; do
  case $1 in
    --no-build) BUILD=0; shift ;;
    --out) OUT=${2:?--out needs a directory}; shift 2 ;;
    a-first|b-first|both|hidpi) SCEN+=("$1"); shift ;;
    -h|--help) sed -n '2,/^set -euo/{/^set -euo/d;s/^# \{0,1\}//;p}' "$0"; exit 0 ;;
    *) echo "multi-version e2e: unknown argument '$1'" >&2; exit 64 ;;
  esac
done
[ ${#SCEN[@]} -gt 0 ] || SCEN=(a-first b-first both hidpi)

if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q :javafx-host:jar)
  timeout 2400 "$FIXTURE/build.sh"
  [ -d "$ROOT/cli/node_modules" ] || (cd "$ROOT/cli" && timeout 600 npm ci --no-audit --no-fund --loglevel=error)
  [ -f "$ROOT/cli/dist/index.cjs" ] || (cd "$ROOT/cli" && timeout 600 npm run build --silent)
fi

HOST=$ROOT/javafx-host/build/libs/plugin.takx-reactive-javafx-$HV.jar
JAR_A=$FIXTURE/plugin/build/a/libs/plugin.multi-version-a-0.1.0.jar
JAR_B=$FIXTURE/plugin/build/b/libs/plugin.multi-version-b-0.1.0.jar
for f in "$HOST" "$JAR_A" "$JAR_B" "$ROOT/cli/dist/index.cjs"; do
  [ -f "$f" ] || { echo "multi-version e2e: $f is missing$([ "$BUILD" = 0 ] && echo ' (--no-build: build it first)')" >&2; exit 5; }
done
"$ROOT/fixtures/arsenal-shaped/check-fresh.sh" "rebuild: ./gradlew :javafx-host:jar" "$HOST" host
# The lines the jars say they bundle: A's must be this checkout's, B's the pinned one (build.sh checked the bridges).
line_of() { unzip -p "$1" META-INF/MANIFEST.MF | tr -d '\r' | sed -n 's/^TAKX-Reactive-Version: //p'; }
MV_A_LINE=$(line_of "$JAR_A") MV_B_LINE=$(line_of "$JAR_B")
want_a=$(tr -d '[:space:]' <"$ROOT/version.txt") want_b=$("$FIXTURE/compat-runtime.sh" --version)
[ "$MV_A_LINE" = "$want_a" ] || { echo "multi-version e2e: plugin A is on $MV_A_LINE, not $want_a: rebuild: fixtures/multi-version/build.sh" >&2; exit 1; }
[ "$MV_B_LINE" = "$want_b" ] || { echo "multi-version e2e: plugin B is on $MV_B_LINE, not $want_b: rebuild: fixtures/multi-version/build.sh" >&2; exit 1; }
export MV_A_LINE MV_B_LINE

STAGE=$(mktemp -d "${TMPDIR:-/tmp}/mv-e2e.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
if [ -z "$OUT" ]; then OUT=$(mktemp -d "${TMPDIR:-/tmp}/mv-e2e-session.XXXXXX"); fi
mkdir -p "$OUT/results"
OUT=$(cd "$OUT" && pwd)

SRC_HOME=${TAKX_HOME:-/opt/TAKX}
# owner_side DIR: the install's plugins/ listing, the owner's TAKX JVMs (the install's own java) with their start
# times, and /tmp/jcommoncommo's hashes (as fixtures/arsenal-shaped/e2e/run.sh).
owner_side() {
  mkdir -p "$1"
  ls -l --time-style=full-iso "$SRC_HOME/plugins" >"$1/plugins" 2>&1 || true
  local p
  for p in $(pgrep -x java || true); do
    [ "$(readlink "/proc/$p/exe" 2>/dev/null)" = "$SRC_HOME/jre/bin/java" ] && echo "$p $(ps -o lstart= -p "$p")"
  done >"$1/takx"
  { find /tmp/jcommoncommo -type f -exec sha256sum {} + 2>/dev/null || true; } | LC_ALL=C sort >"$1/jcommoncommo"
}
owner_side "$STAGE/owner-side/before"

E2E="node $(printf %q "$HERE/mv-e2e.mjs")"
APPS=(--app 'dev.atakreactive.takx.fixture.multiversion.a/Multi-version fixture A'
      --app 'dev.atakreactive.takx.fixture.multiversion.b/Multi-version fixture B')
rc=0 SUMMARY=() VIOLATIONS=0
for s in "${SCEN[@]}"; do
  dir=$OUT/$s k=1
  while [ -e "$dir" ]; do k=$((k + 1)); dir=$OUT/$s-$k; done   # a scenario named twice runs twice
  gate=$(mktemp -d "$STAGE/gate.XXXXXX")
  t0=$(date +%s)
  if [ "$s" = hidpi ]; then
    # The session hands TAKX to this command (#78), which starts the isolated copy's TAKX with Java2D at 2x, as
    # scripts/README.md's "HiDPI sessions" does, and then runs the checks. -Dprojectdata.dir last (the last one wins).
    mode=(--hand-over "cd \"\$TAKX_HOME\" && { ./TAKX -J-Dsun.java2d.uiScale=2 \"-J-Dprojectdata.dir=\$TAKX_PROJECTDATA_DIR\" >/dev/null 2>&1 & } && $E2E hidpi")
    log=handover.out
  else
    mode=(--cmd "$E2E $s")
    log=cmd.out
  fi
  src=0
  TAKX_MV_GATE_DIR=$gate timeout --kill-after=30 900 "$ROOT/scripts/takx-session.sh" --isolated --cap 600 \
    --jar "$HOST" --jar "$JAR_A" --jar "$JAR_B" "${APPS[@]}" --checks none --expect multi-version-e2e \
    "${mode[@]}" --out "$dir" >"$dir.console" 2>&1 || src=$?
  grep -E '^(PASS|FAIL) ' "$dir/$log" 2>/dev/null || echo "FAIL $s/no-checks: no check lines in $dir/$log"
  n=$(grep -c -E '^(PASS|FAIL) ' "$dir/$log" 2>/dev/null || true)
  nfail=$(grep -c -E '^FAIL ' "$dir/$log" 2>/dev/null || true)
  [ -f "$dir/results/multi-version-e2e.json" ] && cp "$dir/results/multi-version-e2e.json" "$OUT/results/multi-version-$(basename "$dir").json"
  v=$(jq -r '(.isolated.violations // []) | length' "$dir/summary.json" 2>/dev/null || echo "?")
  [ "$v" = 0 ] || VIOLATIONS=1
  verdict=$(grep -E '^takx-session: ' "$dir.console" | tail -n1)
  SUMMARY+=("$(basename "$dir"): ${n:-0} checks, ${nfail:-0} failed, session exit $src, isolation violations $v [$(($(date +%s) - t0))s] ${verdict#takx-session: }")
  if [ "$src" != 0 ] || [ "${nfail:-0}" != 0 ] || [ "${n:-0}" = 0 ] || [ "$v" != 0 ]; then rc=1; fi
done
cat "$OUT"/*/cmd.out "$OUT"/*/handover.out 2>/dev/null >"$OUT/cmd.out" || true

owner_side "$STAGE/owner-side/after"
cp -r "$STAGE/owner-side" "$OUT/" 2>/dev/null || true
changed=()
for f in plugins takx jcommoncommo; do cmp -s "$STAGE/owner-side/before/$f" "$STAGE/owner-side/after/$f" || changed+=("$f"); done
leaked=$(ls "$SRC_HOME/plugins" 2>/dev/null | grep -E '^plugin\.multi-version-' || true)
if [ -n "$leaked" ]; then
  echo "FAIL owner-side-unchanged: fixture jars in $SRC_HOME/plugins: $(paste -sd' ' <<<"$leaked")"; rc=1
elif [ "$VIOLATIONS" != 0 ]; then
  echo "FAIL owner-side-unchanged: a session reports isolation violations (summary.json isolated.violations)"; rc=1
elif [ ${#changed[@]} -gt 0 ]; then
  classic=no
  for f in "$OUT"/*/summary.json; do
    [ "$(jq -r 'if (.isolated.classicActivity.lockHeld or .isolated.classicActivity.takxStarted) then "yes" else "no" end' "$f" 2>/dev/null)" = yes ] && classic=yes
  done
  if [ "$classic" = yes ]; then
    echo "PASS owner-side-unchanged: no fixture jar in $SRC_HOME/plugins; ${changed[*]} changed while a classic session ran (its doing)"
  else
    echo "FAIL owner-side-unchanged: ${changed[*]} changed during the run, and no classic session ran ($OUT/owner-side)"; rc=1
  fi
else
  echo "PASS owner-side-unchanged: $SRC_HOME/plugins listing, the owner's TAKX ($(awk '{print $1}' "$STAGE/owner-side/after/takx" | paste -sd, | sed 's/^$/none running/')) and /tmp/jcommoncommo identical before and after"
fi

printf 'multi-version e2e: %s\n' "${SUMMARY[@]}"
echo "multi-version e2e: A on takx-reactive $MV_A_LINE, B on $MV_B_LINE; session output in $OUT"
# The last line in takx-session's form, for scripts/takx-ci-e2e.sh's summary.
[ "$rc" = 0 ] && echo "takx-session: PASS (multi-version: ${#SCEN[@]} sessions)" || echo "takx-session: FAIL (multi-version, exit $rc)"
exit "$rc"
