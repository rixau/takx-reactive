#!/usr/bin/env bash
# The Arsenal-shaped fixture (#184) in an isolated TAKX session beside the owner's TAKX, driven only through the dev
# runtime's panel test hook (#150): e2e/fixture-e2e.mjs is the session's --cmd, the fixture runs no checks of its own
# (--checks none). After the session, the session's copies of TAKX's logs are checked for ERROR lines from the runtime
# or the fixture (TAKX's exit included). The example plugin is installed alongside, so a check can show that the
# fixture's slow async call leaves another plugin's panel responsive (#189). Prints one line per check; exit 0 only if
# every check passed.
#
# Usage: fixtures/arsenal-shaped/e2e/run.sh [--no-build] [takx-session.sh options, e.g. --out DIR]
#   --no-build  use the dev runtime jar, the example jar, the fixture jar and the CLI already built (CI builds them in
#               an earlier step)
#   (default)   build them: ./gradlew :runtime:devJar :example:jar, fixtures/arsenal-shaped/build.sh (which publishes this
#               checkout's bridge and runtime to a scratch Maven repository first, or uses $MAVEN_REPO_LOCAL), the CLI
# Either way the jars must have been built from this checkout's sources as they are now (check-fresh.sh, by content),
# or it stops and says what to rebuild.
# --out DIR keeps the session's output there (default: a new temp dir, printed at the end). The install is $TAKX_HOME
# (default /opt/TAKX), only ever read: the session copies it. Sessions are capped at 10 minutes.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
FIXTURE=$(cd "$HERE/.." && pwd)
ROOT=$(cd "$FIXTURE/../.." && pwd)
V=$(tr -d '[:space:]' <"$ROOT/version.txt")
EV=$(tr -d '[:space:]' <"$ROOT/example/version.txt")
BUILD=1 OUT="" PASS=()
while [ $# -gt 0 ]; do
  case $1 in
    --no-build) BUILD=0; shift ;;
    --out) OUT=${2:?--out needs a directory}; shift 2 ;;
    *) PASS+=("$1"); shift ;;
  esac
done

if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q :runtime:devJar :example:jar)
  timeout 1500 "$FIXTURE/build.sh"   # publishes this checkout's bridge and runtime first (or checks $MAVEN_REPO_LOCAL's)
  [ -d "$ROOT/cli/node_modules" ] || (cd "$ROOT/cli" && timeout 600 npm ci --no-audit --no-fund --loglevel=error)
  [ -f "$ROOT/cli/dist/index.cjs" ] || (cd "$ROOT/cli" && timeout 600 npm run build --silent)
fi

RT=$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar
JAR=$FIXTURE/plugin/build/libs/plugin.arsenal-shaped-fixture-0.1.0.jar
EX=$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar
for f in "$RT" "$JAR" "$EX" "$ROOT/cli/dist/index.cjs"; do
  [ -f "$f" ] || { echo "arsenal-shaped e2e: $f is missing$([ "$BUILD" = 0 ] && echo ' (--no-build: build it first)')" >&2; exit 5; }
done
# Either way the jars must have been built from this checkout's sources as they are now (a jar from an older build
# passes the version check: version.txt is the same for the whole release). By content, not file times (#209).
"$FIXTURE/check-fresh.sh" "rebuild: ./gradlew :runtime:devJar" "$RT" runtime
"$FIXTURE/check-fresh.sh" "rebuild: fixtures/arsenal-shaped/build.sh" "$JAR" fixture
STAGE=$(mktemp -d "${TMPDIR:-/tmp}/arsenal-e2e.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
# The dev runtime under the release jar's name (#148): two runtime jars would load JavaFX twice.
cp "$RT" "$STAGE/plugin.takx-reactive-runtime-$V.jar"
if [ -z "$OUT" ]; then OUT=$(mktemp -d "${TMPDIR:-/tmp}/arsenal-e2e-session.XXXXXX"); fi
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)

rc=0
timeout --kill-after=30 900 "$ROOT/scripts/takx-session.sh" --isolated --cap 600 \
  --jar "$STAGE/plugin.takx-reactive-runtime-$V.jar" --jar "$JAR" --jar "$EX" \
  --app 'dev.atakreactive.takx.fixture.arsenal/Arsenal-shaped fixture' --app 'dev.atakreactive.takx.example/takx-reactive Example' \
  --checks none --expect arsenal-shaped-e2e \
  --cmd "FIXTURE_JAR=$(printf %q "$JAR") node $(printf %q "$HERE/fixture-e2e.mjs")" \
  --out "$OUT" ${PASS[@]+"${PASS[@]}"} || rc=$?

# The session's console shows the session's lines; the checks' own lines are in cmd.out.
grep -E '^(PASS|FAIL) ' "$OUT/cmd.out" 2>/dev/null || echo "arsenal-shaped e2e: no check lines in $OUT/cmd.out"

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
echo "arsenal-shaped e2e: session output in $OUT"
[ "$rc" = 0 ] && echo "arsenal-shaped e2e: PASS" || echo "arsenal-shaped e2e: FAIL (exit $rc)"
exit "$rc"
