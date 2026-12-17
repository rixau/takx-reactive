#!/usr/bin/env bash
# check-fresh.sh: fails when a built jar is older than any of the sources it was built from, so the fixture is never
# built against, or run with, bits from an older build of this checkout (version.txt stays the same for a whole
# release, so the version alone can't tell). Compares modification times: a checkout, an edit or a branch switch makes
# a source newer than the jar.
#
#   fixtures/arsenal-shaped/check-fresh.sh 'HOW TO REBUILD' JAR SOURCE...   (SOURCE: files or directories)
# Exit 0 fresh, 1 stale (names the first newer file and how to rebuild), 5 no such jar.
set -euo pipefail
hint=${1:?how to rebuild}; jar=${2:?jar}; shift 2
[ -f "$jar" ] || { echo "check-fresh: no $jar: $hint" >&2; exit 5; }
newer=$(find "$@" -type f -newer "$jar" -not -path '*/node_modules/*' -not -path '*/build/*' -not -path '*/dist/*' -print -quit 2>/dev/null || true)
if [ -n "$newer" ]; then
  echo "check-fresh: $jar is older than ${newer#"$PWD"/} (built from an older checkout): $hint" >&2
  exit 1
fi
