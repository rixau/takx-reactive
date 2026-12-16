#!/usr/bin/env bash
# The example driven only through the panel test hook (#150), in an isolated TAKX session beside the owner's TAKX.
# Builds the dev runtime, the example and the CLI from this checkout, then runs example/e2e/hook-e2e.mjs as the
# session's --cmd. The example runs none of its own checks (--checks none).
#
# Usage: example/e2e/run-hook-e2e.sh [--release] [takx-session.sh options, e.g. --out DIR]
#   --release   use the release runtime instead: the hook must be refused (TAKX's log says so, nothing is opened)
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
V=$(tr -d '[:space:]' <"$ROOT/version.txt")
EV=$(tr -d '[:space:]' <"$ROOT/example/version.txt")
MODE=dev
if [ "${1:-}" = --release ]; then MODE=release; shift; fi

(cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q :runtime:jar :runtime:devJar :example:jar)
[ -f "$ROOT/cli/dist/index.cjs" ] || (cd "$ROOT/cli" && timeout 600 npm run build --silent)

STAGE=$(mktemp -d "${TMPDIR:-/tmp}/hook-e2e.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
# The dev runtime is installed under the release jar's name (#148): two runtime jars would load JavaFX twice.
if [ "$MODE" = dev ]; then src=$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar
else src=$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar; fi
cp "$src" "$STAGE/plugin.takx-reactive-runtime-$V.jar"

args=()
[ "$MODE" = release ] && args=(--expect-refused)
rc=0
timeout 900 "$ROOT/scripts/takx-session.sh" --isolated \
  --jar "$STAGE/plugin.takx-reactive-runtime-$V.jar" --jar "$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar" \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --checks none --expect hook-e2e \
  --cmd "node $(printf %q "$ROOT/example/e2e/hook-e2e.mjs") ${args[*]:-}" "$@" || rc=$?
exit "$rc"
