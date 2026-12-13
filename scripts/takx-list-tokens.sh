#!/usr/bin/env bash
# takx-list-tokens.sh: prints what the private TAKX jar list names, one fixed string per line, in every form code or
# docs would carry it, for `grep -F -f` (scripts/check-release.sh pack, scripts/check-takx-leaks.sh; #140,
# docs/decisions/112-takx-jar-list-private.md). Never print its output anywhere public: it is the list.
#
# Usage: scripts/takx-list-tokens.sh <TAKX jar list> [build.gradle]
set -euo pipefail
LIST=${1:?usage: $0 <TAKX jar list> [build.gradle]}
GRADLE=${2:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/build.gradle}
TAKX=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$GRADLE" 2>/dev/null)
[ -f "$LIST" ] || { echo "no TAKX jar list at $LIST" >&2; exit 1; }
# What the list names, in every form code or docs would carry it: each jar's file name, its name without the version
# followed by ".jar" (and, unless it is a short word, by "-<digit>" or in a regex alternation), and each directory in slash form and as a dotted package ("a/b/" -> "a.b.").
# Public, so left out: the three compile jars (build.gradle names them; plugins import their API) and the jars of
# the Maven dependencies build.gradle compiles against (takxShippedDeps), with every directory they have.
public_jars=" platform-${TAKX}.jar takkernel-engine-9.11.5.jar takkernel-shared-9.11.5.jar "
public_jars+=$(sed -n "s/^ *'[^':]*:\([^':]*\):\([^':]*\)',\{0,1\}$/\1-\2.jar /p" "$GRADLE" 2>/dev/null | tr -d '\n')
awk -v pub="$public_jars" '
  /^jar /{ on = !index(pub, " " $2 " "); n = $2; if (on) jars[n] = 1; next }
  /^ / { d = substr($0, 2); if (on) dirs[d] = 1; else pubdirs[d] = 1 }
  END {
    for (j in jars) {
      print j; b = j; sub(/\.jar$/, "", b); sub(/-[0-9].*$/, "", b)
      print b ".jar"
      # Versionless with a version after it, or in a regex alternation: only for names that are not a short common
      # word (a 4-letter base would match "test-1" in any fixture), so 6+ characters or compound.
      if (length(b) >= 6 || b ~ /[-.]/) {
        for (i = 0; i <= 9; i++) print b "-" i
        print "|" b "|"; print "|" b ")"; print "(" b "|"
      }
    }
    for (d in dirs) if (!(d in pubdirs)) { print d; p = d; gsub("/", ".", p); print p }
  }' "$LIST" | LC_ALL=C sort -u
