#!/usr/bin/env bash
# check-no-sdk.sh: the fixture's page carries no @takx-reactive/sdk code (#184).
#
#   fixtures/arsenal-shaped/check-no-sdk.sh [JAR]     the jar's web/ (default: the page as built, web/dist)
#
# Fails if the web app depends on the SDK (package.json, package-lock.json, node_modules) or if the bundle contains any
# of the SDK's string markers below. Each marker is first checked to be in the SDK's sources (sdk/src), so the check
# can't pass because a marker went stale. Prints one line; exit 0 clean, 1 SDK found, 5 setup error.
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
# String literals that survive minification, from sdk/src/events.ts (the event global every SDK bundle installs),
# sdk/src/bridge/hostEventRules.ts and sdk/src/bridge/native.ts.
MARKERS=('[takx] Error in ' '__takxHostEvent' 'getBridgeVersion')

for m in "${MARKERS[@]}"; do
  grep -rqF -- "$m" "$ROOT/sdk/src" --include='*.ts' --exclude-dir=__tests__ \
    || { echo "check-no-sdk: marker '$m' is no longer in sdk/src: update MARKERS" >&2; exit 5; }
done

for f in package.json package-lock.json; do
  if [ -f "$HERE/web/$f" ] && grep -qF '@takx-reactive/sdk' "$HERE/web/$f"; then
    echo "check-no-sdk: FAIL web/$f names @takx-reactive/sdk"; exit 1
  fi
done
if [ -e "$HERE/web/node_modules/@takx-reactive" ]; then echo "check-no-sdk: FAIL web/node_modules/@takx-reactive exists"; exit 1; fi

TMP=$(mktemp -d "${TMPDIR:-/tmp}/check-no-sdk.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
if [ $# -ge 1 ]; then
  [ -f "$1" ] || { echo "check-no-sdk: no jar $1" >&2; exit 5; }
  unzip -q "$1" 'web/*' -d "$TMP" || { echo "check-no-sdk: $1 has no web/" >&2; exit 5; }
  WEB=$TMP/web
else
  WEB=$HERE/web/dist
fi
[ -f "$WEB/index.html" ] || { echo "check-no-sdk: no index.html in $WEB" >&2; exit 5; }
n=$(find "$WEB" -type f \( -name '*.js' -o -name '*.mjs' -o -name '*.html' \) | wc -l)
[ "$n" -gt 0 ] || { echo "check-no-sdk: no scripts in $WEB" >&2; exit 5; }
for m in "${MARKERS[@]}"; do
  hit=$(grep -rlF -- "$m" "$WEB" || true)
  [ -z "$hit" ] || { echo "check-no-sdk: FAIL the bundle contains SDK marker '$m' (${hit//$WEB\//web/})"; exit 1; }
done
echo "check-no-sdk: OK no @takx-reactive/sdk dependency and none of ${#MARKERS[@]} SDK markers in $n bundle file(s)"
