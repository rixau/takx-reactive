#!/usr/bin/env bash
# publish-coords.sh: the Maven coordinates the Gradle build publishes to Maven Central, one per line (#268):
#
#   <kind> <groupId> <artifactId> [<plugin artifactId>]
#
#   jar            a jar artifact of dev.atakreactive (takx-bridge, takx-runtime, takx-runtime-dev): POM, jar, sources,
#                  javadoc, no dependencies
#   gradle-plugin  the Gradle plugin's jar (dev.atakreactive:takx-gradle-plugin, #262): the same rules as a jar
#   marker         a Gradle plugin marker <plugin id>:<plugin id>.gradle.plugin: POM only, with exactly one dependency,
#                  on dev.atakreactive:<plugin artifactId> at the same version (how `plugins { id '<plugin id>' }`
#                  resolves the plugin from a Maven repository)
#
# Read from */build.gradle, so a new publication can't be left out: every `artifactId = '<literal>'` line is an
# artifact of dev.atakreactive. A build.gradle that also has `id = '<plugin id>'` lines (java-gradle-plugin's
# gradlePlugin block) publishes a Gradle plugin: its one artifactId is the plugin jar, and each id adds a marker.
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
literal() { grep -hoE "^\s*$1\s*=\s*'[^']+'" "$2" | sed -E "s/.*'([^']+)'/\1/" | sort -u || true; }

out=''
shopt -s nullglob
for f in "$ROOT"/*/build.gradle; do
  # The JavaFX host (dev.atakreactive:takx-javafx, #301) has its own version (javafx-host/version.txt), not version.txt,
  # and is released on its own schedule; it joins the release pipeline with #311. Until then it is not a coordinate
  # here, and publish-maven.sh stage leaves it out.
  [ "${f#"$ROOT"/}" = javafx-host/build.gradle ] && continue
  # build-logic/ is the repo's own build logic (#309: the in-repo example's bundling), an included build that is never
  # published; its Gradle plugin id is for this repo's build only.
  [ "${f#"$ROOT"/}" = build-logic/build.gradle ] && continue
  arts=$(literal artifactId "$f")
  ids=$(literal id "$f")
  if [ -z "$arts" ]; then
    [ -z "$ids" ] || die "${f#"$ROOT"/} declares Gradle plugin ids but no artifactId = '<literal>' line"
    continue
  fi
  if [ -z "$ids" ]; then
    for a in $arts; do out+="jar $GROUP $a"$'\n'; done
    continue
  fi
  [ "$(echo "$arts" | wc -l)" = 1 ] \
    || die "${f#"$ROOT"/} publishes a Gradle plugin and more than one artifactId ($(echo "$arts" | paste -sd' ' -))"
  out+="gradle-plugin $GROUP $arts"$'\n'
  for id in $ids; do out+="marker $id $id.gradle.plugin $arts"$'\n'; done
done
[ -n "$out" ] || die "found no artifactIds in */build.gradle"
printf '%s' "$out" | sort -k3,3 -k2,2
