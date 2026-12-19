#!/usr/bin/env bash
# check-takx-leaks.sh: fails if any tracked file names what the private TAKX jar list names (a jar, with or without
# its version, or a package directory in slash or dotted form), other than what may stay public: the three compile
# jars and the packages this repo's code imports from them, and the Maven dependencies build.gradle compiles against
# (#140, #112). CI runs it with the downloaded list; fork PRs can't.
# Reports each file and a count, never what matched: the output is a public CI log.
#
# Usage: scripts/check-takx-leaks.sh [TAKX jar list]   (default: $TAKX_JAR_LIST, then takx/takx-jars-<v>.txt)
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
TAKX=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$ROOT/build.gradle")
LIST=${1:-${TAKX_JAR_LIST:-$ROOT/takx/takx-jars-$TAKX.txt}}
[ -f "$LIST" ] || { echo "check-takx-leaks: no TAKX jar list at $LIST (scripts/download-takx-jar.sh --list-only)" >&2; exit 1; }

# Tracked files that may match, and why. Paths only.
ALLOWED=(
  # imports the Jandex test dependency (Maven Central), which TAKX also ships
  lib/src/test/java/dev/atakreactive/takx/bridge/JandexIndexTest.java
  # builds atak-reactive's ATAK reference fixture: Android and ATAK names, not TAKX's
  sdk/src/__tests__/fixtures/geo-reference-gen/generate.sh
  # import ASM (org.ow2.asm, Maven Central), the Gradle plugin's relocator dependency (#303)
  gradle-plugin/src/main/java/dev/atakreactive/takx/gradle/PluginDependencies.java
  gradle-plugin/src/main/java/dev/atakreactive/takx/gradle/Relocator.java
)

TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
"$ROOT/scripts/takx-list-tokens.sh" "$LIST" "$ROOT/build.gradle" > "$TMP/tokens"
BAD=0
while IFS= read -r -d '' f; do
  for a in "${ALLOWED[@]}"; do [ "$f" = "$a" ] && continue 2; done
  [ -f "$ROOT/$f" ] || continue
  n=$(grep -c -F -f "$TMP/tokens" "$ROOT/$f" 2>/dev/null || true)
  if [ "${n:-0}" != 0 ]; then echo "check-takx-leaks: $f names TAKX internals from the list ($n line(s); compare locally)"; BAD=1; fi
done < <(cd "$ROOT" && git ls-files -z)
[ "$BAD" = 0 ] && echo "check-takx-leaks: ok: no tracked file names anything on the TAKX jar list ($(grep -c '^jar ' "$LIST") jars)"
exit "$BAD"
