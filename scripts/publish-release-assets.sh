#!/usr/bin/env bash
# publish-release-assets.sh: the files publish.yml's `release` job attaches to the GitHub release v<version> (#148).
#
# TAKX resolves an app plugin's @PluginDependency("plugin.takx-reactive-runtime") by a prefix of the jar's file name,
# so the runtime only works in TAKX as plugin.takx-reactive-runtime-<v>.jar, not under its Maven Central name
# takx-runtime-<v>.jar. The release carries the jars under the names TAKX needs, with the bytes Maven Central serves,
# and a SHA256SUMS listing every asset.
#
#   scripts/publish-release-assets.sh names [--version V]
#       Prints the jar mapping, one line per artifact: <artifactId> <Maven Central file> <release asset name>.
#   scripts/publish-release-assets.sh collect --out DIR [--mode fresh|resume-npm] [--staging DIR] [--npm DIR]
#                                             [--version V]
#       Fills DIR (which must not exist or be empty) with the release assets and DIR/SHA256SUMS:
#         takx-bridge-<v>.jar                         dev.atakreactive:takx-bridge:<v>
#         plugin.takx-reactive-runtime-<v>.jar        dev.atakreactive:takx-runtime:<v> (release build), renamed
#         plugin.takx-reactive-runtime-<v>-dev.jar    dev.atakreactive:takx-runtime-dev:<v> (dev build), renamed
#         takx-reactive-sdk-<v>.tgz, takx-reactive-cli-<v>.tgz   the npm tarballs, from --npm (default build/npm)
#       fresh (default): the jars come from the staged bundle (--staging, default build/staging-deploy), the bytes
#       maven-publish uploaded to Central. Where the staging carries a .sha256/.sha1 beside a jar, it must match.
#       resume-npm: the jars this run built are not byte-identical to Central's, so they are downloaded from
#       $CENTRAL_REPO_URL (default https://repo1.maven.org/maven2; file:// works) and checked against Central's .sha1,
#       and its .sha256 when Central serves one (versions published before 0.2.0 have none).
#       Every jar the build publishes for TAKX (kind `jar` in scripts/publish-coords.sh) must have a mapping, so a new
#       jar can't be left out. The Gradle plugin and its marker (#268) are not release assets: Gradle resolves them
#       from a Maven repository by the plugin id, never from a file.
#   scripts/publish-release-assets.sh runtime-sha256 [--mode fresh|resume-npm] [--staging DIR] [--version V]
#       Prints the sha256 of takx-runtime-<v>.jar, the bytes on Maven Central, for the CLI's install-runtime pin
#       (TAKX_REACTIVE_RUNTIME_SHA256, #182): fresh from the staged bundle, resume-npm from $CENTRAL_REPO_URL (checked
#       as collect checks it). Never from a rebuild. Only the hex goes to stdout.
#
# The sha256 of a runtime jar is the same under both names: Central's takx-runtime-<v>.jar.sha256 equals the
# SHA256SUMS line for plugin.takx-reactive-runtime-<v>.jar.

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

# artifactId -> release asset name. The runtime's names are runtime/build.gradle's archivesName and its -dev jar.
asset_name() {
  case "$1" in
    takx-bridge) echo "takx-bridge-$V.jar" ;;
    takx-runtime) echo "plugin.takx-reactive-runtime-$V.jar" ;;
    takx-runtime-dev) echo "plugin.takx-reactive-runtime-$V-dev.jar" ;;
    *) return 1 ;;
  esac
}
COORDS=$("$ROOT/scripts/publish-coords.sh" --root "$ROOT") || die "couldn't read the published coordinates from */build.gradle"
ARTIFACTS=$(awk '$1 == "jar" { print $3 }' <<< "$COORDS")
[ -n "$ARTIFACTS" ] || die "found no published jars in */build.gradle"
for a in $ARTIFACTS; do
  asset_name "$a" > /dev/null || die "the build publishes $a, which has no release asset name here (add it to asset_name)"
done

cmd_names() {
  local a
  for a in $ARTIFACTS; do echo "$a $a-$V.jar $(asset_name "$a")"; done
}

# check_sum <file> <sum kind> <expected> <what>: dies when they differ. <expected> is a checksum file's content: the hex,
# optionally followed by a file name.
check_sum() {
  local got want
  got=$(${2}sum "$1" | cut -d' ' -f1)
  want=$(echo "$3" | awk 'NR == 1 { print tolower($1) }')
  [ "$got" = "$want" ] || die "$4: $2 is $got, expected ${want:-nothing}"
}

# fetch_central <artifactId> <dest>: downloads <a>-<v>.jar from Central into <dest>, checked against Central's .sha1 and,
# when served, its .sha256.
fetch_central() {
  local a=$1 dest=$2 src sum
  src="$CENTRAL_REPO_URL/$GROUP_PATH/$a/$V/$a-$V.jar"
  curl -sfSL --max-time 600 --retry 3 -o "$dest" "$src" 2>/dev/null || die "$a: couldn't download $src"
  sum=$(curl -sfSL --max-time 60 --retry 3 "$src.sha1" 2>/dev/null) || die "$a: couldn't download $src.sha1"
  check_sum "$dest" sha1 "$sum" "$src"
  if sum=$(curl -sfSL --max-time 60 --retry 3 "$src.sha256" 2>/dev/null); then
    check_sum "$dest" sha256 "$sum" "$src"
  else
    say "$a: Central serves no .sha256 for $a-$V.jar (none before 0.2.0, #148); checked its .sha1 only"
  fi
}

# staged_jar <artifactId>: sets STAGED_JAR to the staged jar's path, after checking any .sha256/.sha1 beside it. (Not
# printed: die inside a command substitution would lose its ::error annotation.)
STAGED_JAR=''
staged_jar() {
  local src="$STAGING/$GROUP_PATH/$1/$V/$1-$V.jar" sum
  [ -s "$src" ] || die "$1: no staged jar at $src"
  for sum in sha256 sha1; do
    if [ -f "$src.$sum" ]; then check_sum "$src" "$sum" "$(cat "$src.$sum")" "staged $1-$V.jar"; fi
  done
  STAGED_JAR=$src
}

cmd_runtime_sha256() {
  local jar tmp
  if [ "$MODE" = fresh ]; then
    staged_jar takx-runtime
    jar=$STAGED_JAR
    say "takx-runtime-$V.jar <- $jar" >&2
  else
    tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
    jar="$tmp/takx-runtime-$V.jar"
    fetch_central takx-runtime "$jar" >&2
    say "takx-runtime-$V.jar <- $CENTRAL_REPO_URL" >&2
  fi
  sha256sum "$jar" | cut -d' ' -f1
}

cmd_collect() {
  [ -n "$OUT" ] || die "collect needs --out DIR"
  if [ -e "$OUT" ] && [ -n "$(ls -A "$OUT" 2>/dev/null)" ]; then die "$OUT is not empty"; fi
  mkdir -p "$OUT"
  local a src name tmp
  for a in $ARTIFACTS; do
    name=$(asset_name "$a")
    if [ "$MODE" = fresh ]; then
      staged_jar "$a"
      src=$STAGED_JAR
      cp "$src" "$OUT/$name"
    else
      src="$CENTRAL_REPO_URL/$GROUP_PATH/$a/$V/$a-$V.jar"
      tmp="$OUT/.$name.part"
      fetch_central "$a" "$tmp"
      mv "$tmp" "$OUT/$name"
    fi
    say "$name <- $src"
  done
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
  runtime-sha256) cmd_runtime_sha256 ;;
  *) die "unknown command $CMD (names, collect, runtime-sha256)" ;;
esac
