#!/usr/bin/env bash
# publish-coords.sh: the Maven coordinates the Gradle build publishes to Maven Central, one per line (#268, #311):
#
#   <kind> <groupId> <artifactId> <version> [<plugin artifactId>]
#
#   jar            a jar artifact of dev.atakreactive at version.txt (takx-bridge, takx-runtime, takx-runtime-dev): POM,
#                  jar, sources, javadoc, no dependencies
#   own-jar        a jar artifact released on its own version line, its project's <dir>/version.txt (the JavaFX host,
#                  dev.atakreactive:takx-javafx at javafx-host/version.txt, #298, #301): the same rules as a jar, but a
#                  release carries it only when that version isn't on Central yet; when it is, publish-maven.sh skips
#                  it if Central's jar is byte-identical and fails if not (bump <dir>/version.txt)
#   gradle-plugin  the Gradle plugin's jar (dev.atakreactive:takx-gradle-plugin, #262): the same rules as a jar
#   marker         a Gradle plugin marker <plugin id>:<plugin id>.gradle.plugin: POM only, with exactly one dependency,
#                  on dev.atakreactive:<plugin artifactId> at the same version (how `plugins { id '<plugin id>' }`
#                  resolves the plugin from a Maven repository)
#
# Read from */build.gradle, so a new publication can't be left out: every `artifactId = '<literal>'` line is an
# artifact of dev.atakreactive. A build.gradle that also has `id = '<plugin id>'` lines (java-gradle-plugin's
# gradlePlugin block) publishes a Gradle plugin: its one artifactId is the plugin jar, and each id adds a marker.
# A project with its own version.txt beside its build.gradle publishes at that version (kind own-jar); every other one
# at the root version.txt.
# publish-maven.sh, check-release.sh and publish-release-assets.sh all read this list.
#
#   scripts/publish-coords.sh [--root DIR]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
case "${1:-}" in
  '') ;;
  --root) [ $# -eq 2 ] || { echo "usage: $0 [--root DIR]" >&2; exit 2; }; ROOT=$2 ;;
  *) echo "usage: $0 [--root DIR]" >&2; exit 2 ;;
esac
GROUP=dev.atakreactive

die() { echo "publish-coords: $*" >&2; exit 1; }
[ -f "$ROOT/version.txt" ] || { echo "publish-coords: no version.txt in $ROOT" >&2; exit 1; }
V=$(tr -d '[:space:]' < "$ROOT/version.txt")
[[ "$V" =~ ^[0-9A-Za-z][0-9A-Za-z.-]*$ ]] || { echo "publish-coords: version.txt (\"$V\") is not a version" >&2; exit 1; }
literal() { grep -hoE "^\s*$1\s*=\s*'[^']+'" "$2" | sed -E "s/.*'([^']+)'/\1/" | sort -u || true; }

out=''
shopt -s nullglob
for f in "$ROOT"/*/build.gradle; do
  arts=$(literal artifactId "$f")
  ids=$(literal id "$f")
  if [ -z "$arts" ]; then
    [ -z "$ids" ] || die "${f#"$ROOT"/} declares Gradle plugin ids but no artifactId = '<literal>' line"
    continue
  fi
  kind=jar v=$V
  if [ -f "${f%/*}/version.txt" ]; then
    kind=own-jar v=$(tr -d '[:space:]' < "${f%/*}/version.txt")
    [[ "$v" =~ ^[0-9A-Za-z][0-9A-Za-z.-]*$ ]] || die "${f#"$ROOT"/}: ${f%/*}/version.txt (\"$v\") is not a version"
  fi
  if [ -z "$ids" ]; then
    for a in $arts; do out+="$kind $GROUP $a $v"$'\n'; done
    continue
  fi
  [ "$kind" = jar ] || die "${f#"$ROOT"/} publishes a Gradle plugin on its own version line (${f%/*}/version.txt): not supported"
  [ "$(echo "$arts" | wc -l)" = 1 ] \
    || die "${f#"$ROOT"/} publishes a Gradle plugin and more than one artifactId ($(echo "$arts" | paste -sd' ' -))"
  out+="gradle-plugin $GROUP $arts $V"$'\n'
  for id in $ids; do out+="marker $id $id.gradle.plugin $V $arts"$'\n'; done
done
[ -n "$out" ] || die "found no artifactIds in */build.gradle"
printf '%s' "$out" | sort -k3,3 -k2,2
