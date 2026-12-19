#!/usr/bin/env bash
# The Arsenal-shaped fixture (#184) in an isolated TAKX session beside the owner's TAKX, driven only through the panel
# test hook (#150) of the dev runtime its dev jar bundles: e2e/fixture-e2e.mjs is the session's --cmd, the fixture runs
# no checks of its own (--checks none). TAKX gets the JavaFX host (plugin.takx-reactive-javafx, #301) and the plugins,
# each carrying its own runtime (#309): no shared runtime jar. After the session, the session's copies of TAKX's logs are checked for ERROR lines from the runtime
# or the fixture (TAKX's exit included). The example plugin is installed alongside, so a check can show that the
# fixture's slow async call leaves another plugin's panel responsive (#189). Its release jar by default: until one hook
# per plugin (#306), each dev runtime copy opens the session's one hook socket and the last one wins, so the fixture's
# must be the only one, and that check samples the fixture's page and calls only. ARSENAL_E2E_EXAMPLE_DEV=1 installs the
# example's dev jar (./gradlew :example:devJar) and samples its panel too; make it the default with #306. Prints one line per check; exit 0 only if
# every check passed: EXPECTED_CHECKS lines, all PASS. The store checks (#231) install plugins into the session's copy
# of TAKX only; owner-side-unchanged checks, before and after the session, that the install's plugins/ listing, the
# owner's TAKX (pid and start time) and /tmp/jcommoncommo are as they were.
#
# Usage: fixtures/arsenal-shaped/e2e/run.sh [--no-build] [takx-session.sh options, e.g. --out DIR]
#   --no-build  use the JavaFX host jar, the example jar, the fixture's dev jar and the CLI already built (CI builds
#               them in an earlier step)
#   (default)   build them: ./gradlew :javafx-host:jar :example:jar, fixtures/arsenal-shaped/build.sh (which publishes
#               this checkout's Gradle plugin, bridge and runtime to a scratch Maven repository first, or uses
#               $MAVEN_REPO_LOCAL), the CLI
# Either way the jars must have been built from this checkout's sources as they are now (check-fresh.sh, by content),
# or it stops and says what to rebuild.
# --out DIR keeps the session's output there (default: a new temp dir, printed at the end). The install is $TAKX_HOME
# (default /opt/TAKX), only ever read: the session copies it. Sessions are capped at 10 minutes.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
FIXTURE=$(cd "$HERE/.." && pwd)
ROOT=$(cd "$FIXTURE/../.." && pwd)
EV=$(tr -d '[:space:]' <"$ROOT/example/version.txt")
HV=$(tr -d '[:space:]' <"$ROOT/javafx-host/version.txt")
BUILD=1 OUT="" PASS=()
while [ $# -gt 0 ]; do
  case $1 in
    --no-build) BUILD=0; shift ;;
    --out) OUT=${2:?--out needs a directory}; shift 2 ;;
    *) PASS+=("$1"); shift ;;
  esac
done

if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q :javafx-host:jar "$([ "${ARSENAL_E2E_EXAMPLE_DEV:-0}" = 1 ] && echo :example:devJar || echo :example:jar)")
  timeout 1500 "$FIXTURE/build.sh"   # publishes this checkout's Gradle plugin, bridge and runtime first (or checks $MAVEN_REPO_LOCAL's)
  [ -d "$ROOT/cli/node_modules" ] || (cd "$ROOT/cli" && timeout 600 npm ci --no-audit --no-fund --loglevel=error)
  [ -f "$ROOT/cli/dist/index.cjs" ] || (cd "$ROOT/cli" && timeout 600 npm run build --silent)
fi

HOST=$ROOT/javafx-host/build/libs/plugin.takx-reactive-javafx-$HV.jar
# The fixture's dev jar (build.sh: -PtakxReactiveDevJar=true), under the release jar's name.
JAR=$FIXTURE/plugin/build/dev-libs/plugin.arsenal-shaped-fixture-0.1.0.jar
EXAMPLE_HOOK=${ARSENAL_E2E_EXAMPLE_DEV:-0}
case $EXAMPLE_HOOK in
  0) EX=$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar ;;
  1) EX=$ROOT/example/build/libs/plugin.takx-reactive-example-$EV-dev.jar ;;
  *) echo "arsenal-shaped e2e: ARSENAL_E2E_EXAMPLE_DEV must be 0 or 1, got '$EXAMPLE_HOOK'" >&2; exit 64 ;;
esac
for f in "$HOST" "$JAR" "$EX" "$ROOT/cli/dist/index.cjs"; do
  [ -f "$f" ] || { echo "arsenal-shaped e2e: $f is missing$([ "$BUILD" = 0 ] && echo ' (--no-build: build it first)')" >&2; exit 5; }
done
# Either way the jars must have been built from this checkout's sources as they are now (a jar from an older build
# passes the version check: version.txt is the same for the whole release). By content, not file times (#209).
"$FIXTURE/check-fresh.sh" "rebuild: ./gradlew :javafx-host:jar" "$HOST" host
"$FIXTURE/check-fresh.sh" "rebuild: fixtures/arsenal-shaped/build.sh" "$JAR" fixture
# The dev jar, not the release one: the hook is in the fixture's own runtime now.
build=$(unzip -p "$JAR" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' | sed -n 's/^TAKX-Reactive-Runtime-Build: //p')
[ "$build" = dev ] || { echo "arsenal-shaped e2e: $JAR is not a dev jar (TAKX-Reactive-Runtime-Build: ${build:-none}): rebuild: fixtures/arsenal-shaped/build.sh" >&2; exit 1; }
STAGE=$(mktemp -d "${TMPDIR:-/tmp}/arsenal-e2e.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
if [ -z "$OUT" ]; then OUT=$(mktemp -d "${TMPDIR:-/tmp}/arsenal-e2e-session.XXXXXX"); fi
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)

# fixture-e2e.mjs's checks plus this script's two (takx-log-no-error-at-exit, owner-side-unchanged).
EXPECTED_CHECKS=26
SRC_HOME=${TAKX_HOME:-/opt/TAKX}
# owner_side DIR: the install's plugins/ listing, the owner's TAKX JVMs (the install's own java; an isolated copy runs
# its own copy of it) with their start times, and /tmp/jcommoncommo's hashes.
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

rc=0
timeout --kill-after=30 900 "$ROOT/scripts/takx-session.sh" --isolated --cap 600 \
  --jar "$HOST" --jar "$JAR" --jar "$EX" \
  --app 'dev.atakreactive.takx.fixture.arsenal/Arsenal-shaped fixture' --app 'dev.atakreactive.takx.example/takx-reactive Example' \
  --checks none --expect arsenal-shaped-e2e \
  --cmd "FIXTURE_JAR=$(printf %q "$JAR") EXAMPLE_HOOK=$EXAMPLE_HOOK node $(printf %q "$HERE/fixture-e2e.mjs")" \
  --out "$OUT" ${PASS[@]+"${PASS[@]}"} || rc=$?

# The session's console shows the session's lines; the checks' own lines are in cmd.out.
grep -E '^(PASS|FAIL) ' "$OUT/cmd.out" 2>/dev/null || echo "arsenal-shaped e2e: no check lines in $OUT/cmd.out"
N=$(grep -c -E '^(PASS|FAIL) ' "$OUT/cmd.out" 2>/dev/null || true)

# The owner's side, after the session (#231): the store's jars went only into the session's copy.
owner_side "$STAGE/owner-side/after"
changed=()
cp -r "$STAGE/owner-side" "$OUT/" 2>/dev/null || true
for f in plugins takx jcommoncommo; do cmp -s "$STAGE/owner-side/before/$f" "$STAGE/owner-side/after/$f" || changed+=("$f"); done
leaked=$(ls "$SRC_HOME/plugins" 2>/dev/null | grep -E '^plugin\.arsenal-store-' || true)
iso=$(jq -c '.isolated // {}' "$OUT/summary.json" 2>/dev/null || echo '{}')
classic=$(jq -r 'if (.classicActivity.lockHeld or .classicActivity.takxStarted) then "yes" else "no" end' <<<"$iso" 2>/dev/null || echo no)
violations=$(jq -r '(.violations // []) | length' <<<"$iso" 2>/dev/null || echo "?")
N=$((N + 1))
if [ -n "$leaked" ]; then
  echo "FAIL owner-side-unchanged: store jars in $SRC_HOME/plugins: $(paste -sd' ' <<<"$leaked")"; rc=1
elif [ "$violations" != 0 ]; then
  echo "FAIL owner-side-unchanged: the session reports $violations isolation violation(s) (summary.json isolated.violations)"; rc=1
elif [ ${#changed[@]} -gt 0 ] && [ "$classic" != yes ]; then
  echo "FAIL owner-side-unchanged: ${changed[*]} changed during the session, and no classic session ran ($OUT/owner-side)"
  for f in "${changed[@]}"; do diff "$STAGE/owner-side/before/$f" "$STAGE/owner-side/after/$f" | head -n 6 | sed 's/^/  /'; done
  rc=1
elif [ ${#changed[@]} -gt 0 ]; then
  echo "PASS owner-side-unchanged: no store jar in $SRC_HOME/plugins; ${changed[*]} changed while a classic session ran (its doing, summary.json isolated.classicActivity)"
else
  echo "PASS owner-side-unchanged: $SRC_HOME/plugins listing ($(grep -c . "$STAGE/owner-side/after/plugins") lines), the owner's TAKX ($(awk '{print $1}' "$STAGE/owner-side/after/takx" | paste -sd, | sed 's/^$/none running/')) and /tmp/jcommoncommo ($(grep -c . "$STAGE/owner-side/after/jcommoncommo") files) identical before and after"
fi

# TAKX's logs from the whole session, its exit included: no ERROR from the runtime or the fixture.
logs=()
for f in takx.log error.log output.log launcher.out; do [ -f "$OUT/$f" ] && logs+=("$OUT/$f"); done
if [ ${#logs[@]} -eq 0 ]; then
  echo "FAIL takx-log-no-error-at-exit: no TAKX logs in $OUT"; rc=1
else
  lrc=0; bad=$(node "$HERE/fixture-e2e.mjs" --our-errors "${logs[@]}") || lrc=$?
  case $lrc in
    0) echo "PASS takx-log-no-error-at-exit: the fixture's start() and runtime lines are there, none at ERROR in ${#logs[@]} log(s), TAKX's exit included" ;;
    2) echo "FAIL takx-log-no-error-at-exit: $bad (the check would see nothing)"; rc=1 ;;
    *) echo "FAIL takx-log-no-error-at-exit: $(grep -c . <<<"$bad") line(s):"; head -n 5 <<<"$bad" | sed 's/^/  /'; rc=1 ;;
  esac
fi
N=$((N + 1))
if [ "$N" != "$EXPECTED_CHECKS" ]; then
  echo "FAIL check-count: $N checks ran, $EXPECTED_CHECKS expected (fixtures/arsenal-shaped/README.md, \"Checks\")"; rc=1
fi
echo "arsenal-shaped e2e: session output in $OUT"
[ "$rc" = 0 ] && echo "arsenal-shaped e2e: PASS" || echo "arsenal-shaped e2e: FAIL (exit $rc)"
exit "$rc"
