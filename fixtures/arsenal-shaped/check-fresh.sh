#!/usr/bin/env bash
# check-fresh.sh: fails unless a built jar was built from this checkout's sources as they are now, so the fixture is
# never built against, or run with, bits from an older build or another checkout (version.txt stays the same for a whole
# release, so the version alone can't tell). Compares content, not file times (#209): the jar's manifest carries the
# content hash of the sources it was built from (TAKX-Reactive-Source-Hash, over the paths in TAKX-Reactive-Sources;
# stamped by the root build.gradle's takxSourceHash for the bridge, runtime, Gradle plugin, JavaFX host and example jars, and by
# build.sh for the fixture jars), and this recomputes it from the checkout with source-hash.sh. So an edit, a deleted source, a branch switch or
# another worktree's publish into a shared Maven repository is caught, whatever the file times or the checkout's path.
#
#   fixtures/arsenal-shaped/check-fresh.sh [--root DIR] 'HOW TO REBUILD' JAR SET
#   (SET: bridge, runtime, gradle-plugin, host, example or fixture)
# Exit 0 fresh, 1 stale or unstamped (says why and how to rebuild), 5 no such jar.
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOTARG=()
if [ "${1:-}" = --root ]; then ROOTARG=(--root "${2:?--root needs a directory}"); shift 2; fi
hint=${1:?how to rebuild}; jar=${2:?jar}; set=${3:?source set: bridge, runtime, gradle-plugin, host, example or fixture}
[ -f "$jar" ] || { echo "check-fresh: no $jar: $hint" >&2; exit 5; }

# The main section of the manifest, with its 72-byte continuation lines joined.
manifest=$(unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' \
  | awk 'NF==0 {exit} /^ / {line = line substr($0, 2); next} {if (line != "") print line; line = $0} END {if (line != "") print line}') \
  || manifest=""
attr() { sed -n "s/^$1: //p" <<<"$manifest" | head -n1; }
got_hash=$(attr TAKX-Reactive-Source-Hash)
got_paths=$(attr TAKX-Reactive-Sources)
want_paths=$("$HERE/source-hash.sh" ${ROOTARG[@]+"${ROOTARG[@]}"} --paths "$set" | paste -sd' ')

if [ -z "$got_hash" ]; then
  echo "check-fresh: $jar carries no TAKX-Reactive-Source-Hash (built before #209, or not by this build): $hint" >&2
  exit 1
fi
if [ "$got_paths" != "$want_paths" ]; then
  echo "check-fresh: $jar was stamped over other sources ($got_paths), expected $want_paths (built from another branch): $hint" >&2
  exit 1
fi
want_hash=$("$HERE/source-hash.sh" ${ROOTARG[@]+"${ROOTARG[@]}"} "$set")
if [ "$got_hash" != "$want_hash" ]; then
  echo "check-fresh: $jar was built from other sources than this checkout's $set sources ($want_paths): an edit, a" \
    "deleted file, another branch or another worktree's build: $hint" >&2
  exit 1
fi
