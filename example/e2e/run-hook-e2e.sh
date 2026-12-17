#!/usr/bin/env bash
# The example driven only through the panel test hook (#150), in an isolated TAKX session beside the owner's TAKX.
# Builds the dev runtime, the example and the CLI from this checkout, then runs example/e2e/hook-e2e.mjs as the
# session's --cmd. The example runs none of its own checks (--checks none).
#
# Usage: example/e2e/run-hook-e2e.sh [--release] [--no-build] [takx-session.sh options, e.g. --out DIR]
#   --release   use the release runtime instead: the hook must be refused (TAKX's log says so, nothing is opened)
#   --no-build  use the jars and the CLI already built in this checkout (CI builds them in an earlier step, and a
#               runner that only runs TAKX needs no Gradle or TAKX compile jars)
# The install is $TAKX_HOME (default /opt/TAKX), only ever read: the session copies it (scripts/README.md, "TAKX in CI").
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
V=$(tr -d '[:space:]' <"$ROOT/version.txt")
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
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q :runtime:jar :runtime:devJar :example:jar)
  [ -f "$ROOT/cli/dist/index.cjs" ] || (cd "$ROOT/cli" && timeout 600 npm run build --silent)
fi

STAGE=$(mktemp -d "${TMPDIR:-/tmp}/hook-e2e.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
# The dev runtime is installed under the release jar's name (#148): two runtime jars would load JavaFX twice.
if [ "$MODE" = dev ]; then src=$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar
else src=$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar; fi
for f in "$src" "$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar" "$ROOT/cli/dist/index.cjs"; do
  [ -f "$f" ] || { echo "run-hook-e2e: $f is missing$([ "$BUILD" = 0 ] && echo ' (--no-build: build it first)')" >&2; exit 5; }
done
cp "$src" "$STAGE/plugin.takx-reactive-runtime-$V.jar"

args=()
[ "$MODE" = release ] && args=(--expect-refused)
rc=0
timeout 900 "$ROOT/scripts/takx-session.sh" --isolated \
  --jar "$STAGE/plugin.takx-reactive-runtime-$V.jar" --jar "$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar" \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --checks none --expect hook-e2e \
  --cmd "node $(printf %q "$ROOT/example/e2e/hook-e2e.mjs") ${args[*]:-}" "$@" || rc=$?
exit "$rc"
