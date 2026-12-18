#!/usr/bin/env bash
# source-hash.sh: the content hash of a set of sources (#209), the same one the root build.gradle's takxSourceHash
# stamps into the bridge and runtime jars (TAKX-Reactive-Source-Hash) and build.sh into the fixture jar: sha256 of
# `<sha256 of file>  <path>` lines, one per regular file under PATHS (relative to ROOT; a missing path adds nothing),
# sorted by path in byte order. File times and where the checkout lives play no part.
#
#   fixtures/arsenal-shaped/source-hash.sh [--root DIR] --paths SET   the repo-root-relative paths of SET, one line
#   fixtures/arsenal-shaped/source-hash.sh [--root DIR] SET|PATH...   the hash of SET (bridge, runtime, gradle-plugin,
#                                                                      fixture) or PATHs
# ROOT defaults to this checkout (two levels up). Keep the bridge, runtime and gradle-plugin lists in step with
# lib/build.gradle, runtime/build.gradle and gradle-plugin/build.gradle: check-fresh.sh refuses a jar whose TAKX-Reactive-Sources differs from the list here.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ "${1:-}" = --root ]; then ROOT=$(cd "${2:?--root needs a directory}" && pwd); shift 2; fi
LIST=0
if [ "${1:-}" = --paths ]; then LIST=1; shift; fi
[ $# -gt 0 ] || { echo "usage: source-hash.sh [--root DIR] [--paths] SET|PATH..." >&2; exit 2; }

BRIDGE=(lib/src/main lib/build.gradle build.gradle version.txt)
RUNTIME=(runtime/src/main runtime/src/devOnly runtime/src/legal runtime/build.gradle build.gradle version.txt)
GRADLE_PLUGIN=(gradle-plugin/src/main gradle-plugin/build.gradle build.gradle version.txt)
F=fixtures/arsenal-shaped
# The fixture jar merges in the bridge, compiles against the runtime and is built by the Gradle plugin (#266), so their
# sources count too.
FIXTURE=("${BRIDGE[@]}" runtime/src/main runtime/src/devOnly runtime/build.gradle gradle-plugin/src/main gradle-plugin/build.gradle
  "$F/plugin/src/main" "$F/plugin/src/storeItem" "$F/plugin/build.gradle" "$F/plugin/settings.gradle" "$F/plugin/gradle.properties"
  "$F/web/src" "$F/web/index.html" "$F/web/package.json" "$F/web/package-lock.json" "$F/web/vite.config.ts" "$F/web/tsconfig.json")
case $1 in
  bridge) set -- "${BRIDGE[@]}" ;;
  runtime) set -- "${RUNTIME[@]}" ;;
  gradle-plugin) set -- "${GRADLE_PLUGIN[@]}" ;;
  fixture) set -- "${FIXTURE[@]}" ;;
esac
if [ "$LIST" = 1 ]; then printf '%s\n' "$@"; exit 0; fi

cd "$ROOT"
for p in "$@"; do
  case $p in /*|../*|*/../*|..) echo "source-hash.sh: $p is not a path inside the checkout" >&2; exit 2 ;; esac
done
existing=()
for p in "$@"; do [ -e "$p" ] && existing+=("$p"); done
{ [ ${#existing[@]} -eq 0 ] || find "${existing[@]}" -type f -print0; } | LC_ALL=C sort -zu | xargs -0 -r sha256sum \
  | sha256sum | cut -d' ' -f1
