#!/usr/bin/env bash
# gradlew-429.sh: ./gradlew ARGS, tried again when Maven Central rate-limits the runner. CI runners share addresses,
# and Central answers them 429 (Too Many Requests) for longer than Gradle's ~1 minute of retries (gradle.properties).
# The takx-reactive Gradle plugin's ASM (#303) comes from Central, and every build of the example jar needs it (#309:
# the example is bundled and relocated with the Gradle plugin's own code). A 429, and only a 429, gets two more tries,
# 2 and 4 minutes later; any other failure fails at once, with Gradle's exit code.
#
#   scripts/gradlew-429.sh :example:jar ...
set -uo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
LOG=$(mktemp "${TMPDIR:-/tmp}/gradlew-429.XXXXXX")
trap 'rm -f "$LOG"' EXIT
for wait in 120 240 0; do
  rc=0; (cd "$ROOT" && ./gradlew "$@") 2>&1 | tee "$LOG" || rc=$?
  [ "$rc" = 0 ] && exit 0
  if [ "$wait" = 0 ] || ! grep -q 'Received status code 429 from server' "$LOG"; then exit "$rc"; fi
  echo "::warning title=Maven Central 429::Maven Central rate-limited this runner; trying again in ${wait}s"
  sleep "$wait"
done
