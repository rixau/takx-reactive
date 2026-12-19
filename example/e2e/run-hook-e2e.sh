#!/usr/bin/env bash
# The example driven only through the panel test hook (#150), in an isolated TAKX session beside the owner's TAKX.
# Builds the JavaFX host, the example's dev jar (its own runtime bundled, with the hook, #309) and the CLI from this
# checkout, then runs example/e2e/hook-e2e.mjs as the session's --cmd. TAKX gets the host and the example; no runtime
# jar. The example runs none of its own checks (--checks none).
#
# Usage: example/e2e/run-hook-e2e.sh [--release] [--no-build] [takx-session.sh options, e.g. --out DIR]
#   --release   use the example's release jar instead: the hook must be refused (TAKX's log says so, nothing is opened)
#   --no-build  use the jars and the CLI already built in this checkout (CI builds them in an earlier step, and a
#               runner that only runs TAKX needs no Gradle or TAKX compile jars)
# The install is $TAKX_HOME (default /opt/TAKX), only ever read: the session copies it (scripts/README.md, "TAKX in CI").
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
HV=$(tr -d '[:space:]' <"$ROOT/javafx-host/version.txt")
EV=$(tr -d '[:space:]' <"$ROOT/example/version.txt")
MODE=dev BUILD=1
while [ $# -gt 0 ]; do
  case $1 in
    --release) MODE=release; shift ;;
    --no-build) BUILD=0; shift ;;
    *) break ;;
  esac
done

if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q :javafx-host:jar :example:jar :example:devJar)
  [ -f "$ROOT/cli/dist/index.cjs" ] || (cd "$ROOT/cli" && timeout 600 npm run build --silent)
fi

HOST=$ROOT/javafx-host/build/libs/plugin.takx-reactive-javafx-$HV.jar
# The example's dev jar (:example:devJar: the dev runtime, with the hook) or its release jar (the hook is refused).
if [ "$MODE" = dev ]; then EX=$ROOT/example/build/libs/plugin.takx-reactive-example-$EV-dev.jar
else EX=$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar; fi
for f in "$HOST" "$EX" "$ROOT/cli/dist/index.cjs"; do
  [ -f "$f" ] || { echo "run-hook-e2e: $f is missing$([ "$BUILD" = 0 ] && echo ' (--no-build: build it first)')" >&2; exit 5; }
done
# Built from this checkout's sources as they are now, by content (#209): the example's own, and the runtime and bridge
# it bundles (#309); and the host.
"$ROOT/fixtures/arsenal-shaped/check-fresh.sh" "rebuild: ./gradlew :example:jar :example:devJar" "$EX" example
"$ROOT/fixtures/arsenal-shaped/check-fresh.sh" "rebuild: ./gradlew :javafx-host:jar" "$HOST" host

args=()
[ "$MODE" = release ] && args=(--expect-refused)
rc=0
timeout 900 "$ROOT/scripts/takx-session.sh" --isolated \
  --jar "$HOST" --jar "$EX" \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --checks none --expect hook-e2e \
  --cmd "node $(printf %q "$ROOT/example/e2e/hook-e2e.mjs") ${args[*]:-}" "$@" || rc=$?
exit "$rc"
