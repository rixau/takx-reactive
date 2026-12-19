#!/usr/bin/env bash
# publish-release-assets.sh: the files publish.yml's `release` job attaches to the GitHub release v<version> (#148,
# #311).
#
# Since 0.3 (#298) the one jar a TAKX user installs is the JavaFX host, dev.atakreactive:takx-javafx at its own version
# (javafx-host/version.txt). TAKX resolves @PluginDependency("plugin.takx-reactive-javafx") by a prefix of the jar's file
# name, so the host only works in TAKX as plugin.takx-reactive-javafx-<hv>.jar, not under its Maven Central name
# takx-javafx-<hv>.jar. The release carries it under the name TAKX needs, with the bytes Maven Central serves, beside
# the npm tarballs and a SHA256SUMS listing every asset. The runtime and the bridge are libraries each plugin bundles
# (the Gradle plugin resolves them from Central), so they are no longer release assets.
#
#   scripts/publish-release-assets.sh names [--version V]
#       Prints the jar mapping, one line per jar asset: <artifactId> <Maven Central file> <release asset name>.
#   scripts/publish-release-assets.sh collect --out DIR [--mode fresh|resume-npm] [--staging DIR] [--npm DIR]
#                                             [--version V]
#       Fills DIR (which must not exist or be empty) with the release assets and DIR/SHA256SUMS:
#         plugin.takx-reactive-javafx-<hv>.jar        dev.atakreactive:takx-javafx:<hv>, renamed
#         takx-reactive-sdk-<v>.tgz, takx-reactive-cli-<v>.tgz   the npm tarballs, from --npm (default build/npm)
#       fresh (default): the host comes from the staged bundle (--staging, default build/staging-deploy), the bytes
#       maven-publish uploads to Central, or that Central already serves when publish-maven.sh skips a host version
#       it holds byte-identical. Where the staging carries a .sha256/.sha1 beside the jar, it must match.
#       resume-npm: the jar this run built may not be the bytes on Central, so it is downloaded from
#       $CENTRAL_REPO_URL (default https://repo1.maven.org/maven2; file:// works) and checked against Central's .sha1,
#       and its .sha256 when Central serves one.
#       Every jar the build publishes (kind jar or own-jar in scripts/publish-coords.sh) must be either a release asset
#       or a known library here, so a new jar can't be left out unnoticed. The Gradle plugin and its marker (#268) are
#       not release assets: Gradle resolves them from a Maven repository by the plugin id, never from a file.
#   scripts/publish-release-assets.sh host-sha256 [--mode fresh|resume-npm] [--staging DIR]
#       Prints the sha256 of takx-javafx-<hv>.jar, the bytes on Maven Central, for the CLI's install-runtime pin
#       (TAKX_REACTIVE_JAVAFX_HOST_SHA256, #307): fresh from the staged bundle, resume-npm from $CENTRAL_REPO_URL
#       (checked as collect checks it). Never from a jar this run built outside the staging. Only the hex goes to stdout.
#
# The sha256 of the host is the same under both names: Central's takx-javafx-<hv>.jar.sha256 equals the SHA256SUMS
# line for plugin.takx-reactive-javafx-<hv>.jar, and the CLI's pin.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CENTRAL_REPO_URL="${CENTRAL_REPO_URL:-https://repo1.maven.org/maven2}"
GROUP_PATH=dev/atakreactive

die() {
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error title=publish-release-assets::$*"; else echo "publish-release-assets: $*" >&2; fi
  exit 1
}
say() { echo "publish-release-assets: $*"; }

[ $# -ge 1 ] || { sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 2; }
CMD=$1; shift
OUT='' MODE=fresh STAGING="$ROOT/build/staging-deploy" NPM_DIR="$ROOT/build/npm" V=''
while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT=$(realpath -m "$2"); shift 2 ;;
    --mode) MODE=$2; shift 2 ;;
    --staging) STAGING=$(realpath -m "$2"); shift 2 ;;
    --npm) NPM_DIR=$(realpath -m "$2"); shift 2 ;;
    --version) V=$2; shift 2 ;;
    -h|--help) sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
done
[ -n "$V" ] || V=$(tr -d '[:space:]' < "$ROOT/version.txt")
[ -n "$V" ] || die "version.txt is empty"
case "$MODE" in fresh|resume-npm) ;; *) die "--mode must be fresh or resume-npm, got \"$MODE\"" ;; esac

# The jars the build publishes: kind jar (at version.txt) and own-jar (at its own version), `<artifactId> <version>`.
COORDS=$("$ROOT/scripts/publish-coords.sh" --root "$ROOT") || die "couldn't read the published coordinates from */build.gradle"
JARS=$(awk -v v="$V" '$1 == "jar" { print $3, v } $1 == "own-jar" { print $3, $4 }' <<< "$COORDS")
[ -n "$JARS" ] || die "found no published jars in */build.gradle"

# asset_name <artifactId> <version>: the release asset name, or "-" for a library (on Central only, never attached).
asset_name() {
  case "$1" in
    takx-javafx) echo "plugin.takx-reactive-javafx-$2.jar" ;;
    # Bundled and relocated into each plugin by the Gradle plugin since 0.3 (#298, #304, #311): nothing to install.
    takx-bridge|takx-runtime|takx-runtime-dev) echo - ;;
    *) return 1 ;;
  esac
}
ASSETS='' # `<artifactId> <version> <asset name>` for each jar that is a release asset
while read -r a av; do
  name=$(asset_name "$a" "$av") \
    || die "the build publishes $a, which is neither a release asset nor a known library here (add it to asset_name)"
  [ "$name" = - ] || ASSETS+="$a $av $name"$'\n'
done <<< "$JARS"
ASSETS=${ASSETS%$'\n'}
[ -n "$ASSETS" ] || die "no published jar is a release asset (the JavaFX host should be)"
# The JavaFX host's version (javafx-host/version.txt, through publish-coords.sh).
HV=$(awk '$1 == "takx-javafx" { print $2 }' <<< "$ASSETS")

cmd_names() {
  local a av name
  while read -r a av name; do echo "$a $a-$av.jar $name"; done <<< "$ASSETS"
}

# check_sum <file> <sum kind> <expected> <what>: dies when they differ. <expected> is a checksum file's content: the hex,
# optionally followed by a file name.
check_sum() {
  local got want
  got=$(${2}sum "$1" | cut -d' ' -f1)
  want=$(echo "$3" | awk 'NR == 1 { print tolower($1) }')
  [ "$got" = "$want" ] || die "$4: $2 is $got, expected ${want:-nothing}"
}

# fetch_central <artifactId> <version> <dest>: downloads <a>-<v>.jar from Central into <dest>, checked against Central's
# .sha1 and, when served, its .sha256.
fetch_central() {
  local a=$1 av=$2 dest=$3 src sum
  src="$CENTRAL_REPO_URL/$GROUP_PATH/$a/$av/$a-$av.jar"
  curl -sfSL --max-time 600 --retry 3 -o "$dest" "$src" 2>/dev/null || die "$a: couldn't download $src"
  sum=$(curl -sfSL --max-time 60 --retry 3 "$src.sha1" 2>/dev/null) || die "$a: couldn't download $src.sha1"
  check_sum "$dest" sha1 "$sum" "$src"
  if sum=$(curl -sfSL --max-time 60 --retry 3 "$src.sha256" 2>/dev/null); then
    check_sum "$dest" sha256 "$sum" "$src"
  else
    say "$a: Central serves no .sha256 for $a-$av.jar; checked its .sha1 only"
  fi
}

# staged_jar <artifactId> <version>: sets STAGED_JAR to the staged jar's path, after checking any .sha256/.sha1 beside
# it. (Not printed: die inside a command substitution would lose its ::error annotation.)
STAGED_JAR=''
staged_jar() {
  local src="$STAGING/$GROUP_PATH/$1/$2/$1-$2.jar" sum
  [ -s "$src" ] || die "$1: no staged jar at $src"
  for sum in sha256 sha1; do
    if [ -f "$src.$sum" ]; then check_sum "$src" "$sum" "$(cat "$src.$sum")" "staged $1-$2.jar"; fi
  done
  STAGED_JAR=$src
}

cmd_host_sha256() {
  local jar tmp
  [ -n "$HV" ] || die "the build publishes no JavaFX host (dev.atakreactive:takx-javafx)"
  if [ "$MODE" = fresh ]; then
    staged_jar takx-javafx "$HV"
    jar=$STAGED_JAR
    say "takx-javafx-$HV.jar <- $jar" >&2
  else
    tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
    jar="$tmp/takx-javafx-$HV.jar"
    fetch_central takx-javafx "$HV" "$jar" >&2
    say "takx-javafx-$HV.jar <- $CENTRAL_REPO_URL" >&2
  fi
  sha256sum "$jar" | cut -d' ' -f1
}

cmd_collect() {
  [ -n "$OUT" ] || die "collect needs --out DIR"
  if [ -e "$OUT" ] && [ -n "$(ls -A "$OUT" 2>/dev/null)" ]; then die "$OUT is not empty"; fi
  mkdir -p "$OUT"
  local a av src name tmp
  while read -r a av name; do
    if [ "$MODE" = fresh ]; then
      staged_jar "$a" "$av"
      src=$STAGED_JAR
      cp "$src" "$OUT/$name"
    else
      src="$CENTRAL_REPO_URL/$GROUP_PATH/$a/$av/$a-$av.jar"
      tmp="$OUT/.$name.part"
      fetch_central "$a" "$av" "$tmp"
      mv "$tmp" "$OUT/$name"
    fi
    say "$name <- $src"
  done <<< "$ASSETS"
  local p t
  for p in sdk cli; do
    t="$NPM_DIR/takx-reactive-$p-$V.tgz"
    [ -s "$t" ] || die "no npm tarball at $t (scripts/publish-npm.sh pack)"
    cp "$t" "$OUT/"
    say "${t##*/} <- $t"
  done
  (cd "$OUT" && find . -maxdepth 1 -type f ! -name SHA256SUMS ! -name '.*' -printf '%f\n' | LC_ALL=C sort \
    | xargs sha256sum > SHA256SUMS)
  say "SHA256SUMS:"
  sed 's/^/  /' "$OUT/SHA256SUMS"
}

case "$CMD" in
  names) cmd_names ;;
  collect) cmd_collect ;;
  host-sha256) cmd_host_sha256 ;;
  *) die "unknown command $CMD (names, collect, host-sha256)" ;;
esac
