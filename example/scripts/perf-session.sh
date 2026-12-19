#!/usr/bin/env bash
# Runs the example's Perf harness (#103) headlessly in TAKX through scripts/takx-session.sh, then prints the tables
# example/web/scripts/perf-table.ts makes from the raw JSON it wrote (<out>/perf/perf-run<k>.json).
#
#   example/scripts/perf-session.sh [--checks perf|perf-scenario|perf-compare] [--out DIR] [-- extra takx-session args]
#
# Settings go in the environment, as TAKX_REACTIVE_PERF_<NAME> (PerfConfig.java): ITEMS, HZ, PHASE_MS, CHURN_MS,
# COMPARE_MS, PING_MS, SAMPLE_MS, RUNS, ROUND_TRIPS, COMPARE_REPS, SETTLE_MS, LEAK_RSS_MB. Build the jars first, the
# example with the harness in it: ./gradlew :javafx-host:jar :example:jar -PexamplePerf=true (a plain example jar has no
# Perf page; its session fails perf-build). TAKX gets only the host and the example: the example jar bundles the
# release runtime (the default build; :example:devJar bundles the dev one), so its numbers are release numbers (#310).
# Several sessions of one cell: pass all their perf-run*.json to example/web/scripts/perf-table.ts to pool them. One session must stay within takx-session.sh's
# 10-minute cap: split long measurements into several sessions (for example perf-scenario, then perf-compare per load).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CHECKS=perf
OUT=""
EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    --checks) CHECKS=$2; shift 2 ;;
    --out) OUT=$2; shift 2 ;;
    --) shift; EXTRA=("$@"); break ;;
    *) echo "usage: $0 [--checks perf|perf-scenario|perf-compare] [--out DIR] [-- takx-session args]" >&2; exit 64 ;;
  esac
done
HOST_VERSION=$(tr -d '[:space:]' < "$ROOT/javafx-host/version.txt")
EXAMPLE_VERSION=$(tr -d '[:space:]' < "$ROOT/example/version.txt")
# The JavaFX host and the example, which bundles its own runtime (#309).
HOST_JAR="$ROOT/javafx-host/build/libs/plugin.takx-reactive-javafx-$HOST_VERSION.jar"
EXAMPLE_JAR="$ROOT/example/build/libs/plugin.takx-reactive-example-$EXAMPLE_VERSION.jar"
for j in "$HOST_JAR" "$EXAMPLE_JAR"; do
  [ -f "$j" ] || { echo "no $j: run ./gradlew :javafx-host:jar :example:jar -PexamplePerf=true" >&2; exit 64; }
done
[ -n "$OUT" ] || OUT="/tmp/takx-reactive-sessions/perf-$(date -u +%Y%m%dT%H%M%SZ)-$$"

set +e
"$ROOT/scripts/takx-session.sh" --jar "$HOST_JAR" --jar "$EXAMPLE_JAR" \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example \
  --checks "$CHECKS" --out "$OUT" "${EXTRA[@]}"
code=$?
set -e
shopt -s nullglob
files=("$OUT"/perf/perf-run*.json)
if [ ${#files[@]} -gt 0 ]; then
  node --experimental-strip-types --disable-warning=ExperimentalWarning "$ROOT/example/web/scripts/perf-table.ts" "${files[@]}"
else
  echo "no perf JSON in $OUT/perf" >&2
fi
exit $code
