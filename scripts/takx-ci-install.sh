#!/usr/bin/env bash
# takx-ci-install.sh: the TAKX install a CI runner runs isolated sessions on (#150, part 3).
#
# TAKX isn't public, so CI can't install it: the owner packs one from a full install, uploads it to a private release
# (like the compile jars, scripts/download-takx-jar.sh), and pins its sha256 here. Until that is done the `takx-e2e`
# CI job is skipped with a notice (`status` exits 3). See scripts/README.md, "TAKX in CI".
#
#   scripts/takx-ci-install.sh pack [--from DIR] [--drop FILE] --out FILE.tar.zst
#       Owner, once per TAKX version. Packs DIR (default $TAKX_HOME, then /opt/TAKX; only ever read) without what is
#       the owner's (top-level logs and crash dumps, nodeUUID.txt, the installer's log and the JRE path it recorded)
#       and with only the stock plugins of takx-baseline.txt in plugins/ (sha256-checked), checks the result
#       (`verify`), and writes a reproducible tar.zst. --drop FILE leaves out more: one path per line, relative to the
#       install (globs allowed, # comments); every line must match something. Prints the size, the sha256 and the
#       upload command; never the archive's contents.
#   scripts/takx-ci-install.sh verify DIR
#       DIR is an install an isolated session can run: launcher, JRE (runs `java -version`), TAKX 5.8.0's platform jar,
#       the files the session rewrites, exactly the stock plugins, nothing of the owner's, no symlink out of DIR.
#   scripts/takx-ci-install.sh fetch --dest DIR [--sha256 HEX]
#       CI. Downloads the pinned archive from the private release (GH_TOKEN: secrets.CI_SDK_TOKEN), checks its sha256
#       and its member names, extracts it into DIR (new or empty) and verifies it. --sha256 overrides the pin, for the
#       owner trying an upload before pinning it. Exit 3 if no sha256 is pinned or given.
#   scripts/takx-ci-install.sh status
#       Exit 0 if an archive is pinned, 3 if not (the CI job's gate), with one line saying which.
#
# The archive is TAKX: never commit it, never upload it as a CI artifact or cache (a public repo's caches are
# readable by fork PRs' workflows), never list its contents in a public log.
set -euo pipefail

REPO="rixau/tak-ci-resources"
TAG="takx-5.8.0"
ASSET="takx-install-5.8.0-linux-x64.tar.zst"
# The pinned archive's sha256. Empty: not uploaded yet, and the takx-e2e CI job is skipped (owner steps: scripts/README.md).
SHA256=""

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
BASELINE=${TAKX_BASELINE:-$ROOT/scripts/takx-baseline.txt}
# TAKX 5.8.0's platform jar, the public compile jar (scripts/download-takx-jar.sh pins the same sha256).
PLATFORM_JAR="load/platform-5.8.0.jar"
PLATFORM_SHA=${TAKX_CI_PLATFORM_SHA256:-24454baa99018ef08cc63b1129f0365025bf47231185a205acacb8b71ea0b242}
readonly EXIT_NOT_CONFIGURED=3

TMPS=()
trap 'for t in "${TMPS[@]+"${TMPS[@]}"}"; do rm -rf -- "$t"; done' EXIT
die() { echo "takx-ci-install: $*" >&2; exit 1; }
usage() { sed -n '2,/^set -euo/{/^set -euo/d;s/^# \{0,1\}//;p}' "$0" >&2; exit 64; }
sha_of() { sha256sum "$1" | cut -d' ' -f1; }

# What is the owner's and never goes into the archive, as tar --exclude patterns anchored at the install's root
# (the same as an isolated session's copy, plus the installer's own records, which name the owner's paths).
OWNER_EXCLUDES=(--exclude='./*.log' --exclude='./*.log.[0-9]*' --exclude='./*.log.lck' --exclude='./hs_err_pid*'
  --exclude='./nodeUUID.txt' --exclude='./.install4j/installation.log' --exclude='./.install4j/inst_jre.cfg'
  --exclude='./plugins/*' --exclude='./core' --exclude='./core.[0-9]*')
# The JVM's and the kernel's crash and diagnostic files, at any depth (tar patterns matched against each name's last
# component). TAKX's JVM options turn on -XX:+HeapDumpOnOutOfMemoryError with no HeapDumpPath, so after an OOM a heap
# dump of the owner's running TAKX (its connections, credentials, positions) lands in its working directory, the
# install root, as do hs_err_pid*.log, the JIT's replay_pid*.log and the kernel's core dumps. scripts/takx-session.sh's
# isolated copy leaves out the same (its iso_prepare; scripts/test/takx-ci-install.test.sh checks both lists agree).
DUMP_NAMES=('*.hprof' '*.hprof.*' 'java_pid*' 'hs_err_pid*' 'replay_pid*' '*.jfr' '*.mdmp')
DUMP_EXCLUDES=(--no-anchored)
for p in "${DUMP_NAMES[@]}"; do DUMP_EXCLUDES+=(--exclude="$p"); done
DUMP_EXCLUDES+=(--anchored)
# find(1) tests for the same names, plus core files (core, core.<pid>) at any depth; files only, since a directory
# may be named core.
dump_find() {
  local p args=()
  for p in "${DUMP_NAMES[@]}"; do args+=(-o -name "$p"); done
  find "$1" -regextype posix-extended -type f \( -regex '.*/core(\.[0-9]+)?' "${args[@]}" \) "${@:2}"
}
# dump_by_content DIR: files over 1 MiB that are a heap dump ("JAVA PROFILE"), a flight recording ("FLR\0") or an ELF
# core file (e_type 4), whatever their name. A dump of a JVM is never smaller.
dump_by_content() {
  local f h
  while IFS= read -r -d '' f; do
    h=$(head -c 18 "$f" | od -An -tx1 -v | tr -d ' \n')
    case $h in 4a4156412050524f46494c45*|464c5200*) echo x ;; 7f454c46????????????????????????0400) echo x ;; esac
  done < <(find "$1" -type f -size +1M -print0)
}

# baseline_jars: "<sha256> <name>" of every stock plugin.
baseline_jars() { grep -v -E '^[[:space:]]*(#|$)' "$BASELINE" | awk '{print $1, $2}'; }

verify() {
  local d=$1 fails=0 name sha n got l t
  bad() { echo "verify: FAIL: $*" >&2; fails=$((fails + 1)); }
  [ -d "$d" ] || die "verify: $d is not a directory"
  d=$(cd "$d" && pwd)
  [ -x "$d/TAKX" ] || bad "no executable TAKX launcher"
  if [ -x "$d/jre/bin/java" ]; then
    if [ "${TAKX_CI_VERIFY_RUN:-1}" = 1 ]; then
      timeout 60 "$d/jre/bin/java" -version >/dev/null 2>&1 || bad "the JRE doesn't run (jre/bin/java -version)"
    fi
  else
    bad "no executable jre/bin/java"
  fi
  if [ ! -f "$d/$PLATFORM_JAR" ]; then bad "no $PLATFORM_JAR: not a TAKX 5.8.0 install"
  elif [ "$(sha_of "$d/$PLATFORM_JAR")" != "$PLATFORM_SHA" ]; then bad "$PLATFORM_JAR is not TAKX 5.8.0's (sha256 differs)"; fi
  # What an isolated session reads or rewrites in its copy (scripts/takx-session.sh iso_prepare, seed_data).
  for f in common.vmoptions .install4j/pref_jre.cfg conf/DefaultProgramProperties.xml; do
    [ -f "$d/$f" ] || bad "no $f"
  done
  # Exactly the stock plugins: the session copies only those, and anything else would be the owner's.
  n=0
  while read -r sha name; do
    n=$((n + 1))
    if [ ! -f "$d/plugins/$name" ]; then bad "stock plugin $name missing"
    elif [ "$(sha_of "$d/plugins/$name")" != "$sha" ]; then bad "stock plugin $name differs from $BASELINE"; fi
  done < <(baseline_jars)
  [ "$n" -gt 0 ] || bad "$BASELINE lists no plugins"
  got=$(find "$d/plugins" -mindepth 1 -maxdepth 1 -printf '%f\n' 2>/dev/null | while read -r name; do
    baseline_jars | awk -v n="$name" '$2 == n {f = 1} END {exit !f}' || echo "$name"; done | grep -c . || true)
  [ "$got" = 0 ] || bad "plugins/ has $got file(s) that aren't stock plugins"
  # Nothing of the owner's.
  got=$(find "$d" -maxdepth 1 \( -name '*.log' -o -name '*.log.[0-9]*' -o -name '*.log.lck' -o -name nodeUUID.txt \) | grep -c . || true)
  [ "$got" = 0 ] || bad "$got top-level log or node identity file(s) (the owner's)"
  got=$(dump_find "$d" -print | grep -c . || true)
  [ "$got" = 0 ] || bad "$got heap dump, core dump, crash log or JVM recording file(s) by name (the owner's TAKX's memory or crash)"
  got=$(dump_by_content "$d" | grep -c . || true)
  [ "$got" = 0 ] || bad "$got file(s) whose contents are a heap dump, core dump or flight recording (the owner's TAKX's memory)"
  for f in .install4j/installation.log .install4j/inst_jre.cfg; do [ ! -e "$d/$f" ] || bad "$f is there (names the owner's paths)"; done
  # No symlink that leaves the install.
  got=0
  while IFS= read -r -d '' l; do
    t=$(readlink -m "$l")
    [[ $t == "$d"/* ]] || got=$((got + 1))
  done < <(find "$d" -type l -print0)
  [ "$got" = 0 ] || bad "$got symlink(s) point outside the install"
  if [ "$fails" -gt 0 ]; then echo "verify: $d: $fails problem(s)" >&2; return 1; fi
  echo "verify: ok: $d ($(du -sm "$d" | cut -f1) MB, $n stock plugins)"
}

pack() {
  local from=${TAKX_HOME:-/opt/TAKX} drop="" out="" stage excl=() line n sha name f
  while [ $# -gt 0 ]; do
    case $1 in
      --from) from=${2:?--from needs a directory}; shift 2 ;;
      --drop) drop=${2:?--drop needs a file}; shift 2 ;;
      --out) out=${2:?--out needs a file}; shift 2 ;;
      *) usage ;;
    esac
  done
  [ -n "$out" ] || usage
  [[ $out == *.tar.zst ]] || die "pack: --out must end in .tar.zst"
  [ ! -e "$out" ] || die "pack: $out exists"
  [ -x "$from/TAKX" ] || die "pack: no TAKX launcher at $from/TAKX"
  command -v zstd >/dev/null || die "pack: zstd is not installed"
  from=$(cd "$from" && pwd)
  if [ -n "$drop" ]; then
    [ -f "$drop" ] || die "pack: no drop list $drop"
    while IFS= read -r line; do
      line=${line%%#*}; line=$(sed 's/[[:space:]]*$//;s|^\./||;s|/$||' <<<"$line")
      [ -n "$line" ] || continue
      [[ $line != /* && $line != *..* ]] || die "pack: drop list line '$line' isn't a path inside the install"
      # Every line must still match something, so a stale list (another TAKX version) is noticed.
      n=$(cd "$from" && compgen -G "$line" | grep -c . || true)
      [ "$n" -gt 0 ] || die "pack: drop list line '$line' matches nothing in $from"
      excl+=(--exclude="./$line")
    done <"$drop"
  fi
  stage=$(mktemp -d "$(dirname "$out")/.takx-ci-install.XXXXXX"); TMPS+=("$stage")
  mkdir "$stage/install"
  tar -C "$from" --anchored --no-wildcards-match-slash "${OWNER_EXCLUDES[@]}" "${DUMP_EXCLUDES[@]}" "${excl[@]+"${excl[@]}"}" -cf - . |
    tar -C "$stage/install" -xf -
  # Core files below the root (tar can't tell a core file from a directory named core). Their directories keep the
  # install's mtimes, so the archive stays reproducible.
  while IFS= read -r -d '' f; do
    rm -f -- "$f"; touch -r "$from/$(dirname "${f#"$stage/install/"}")" "$(dirname "$f")"
  done < <(dump_find "$stage/install" -print0)
  mkdir -p "$stage/install/plugins"
  while read -r sha name; do
    cp -p "$from/plugins/$name" "$stage/install/plugins/$name" 2>/dev/null || die "pack: stock plugin $name missing in $from/plugins"
  done < <(baseline_jars)
  touch -r "$from/plugins" "$stage/install/plugins" # its mtime is the install's, not the copy's: reproducible
  verify "$stage/install" || die "pack: the packed install doesn't verify; nothing written"
  # Reproducible: sorted names, numeric root ownership, the install's own mtimes.
  tar -C "$stage/install" --sort=name --owner=0 --group=0 --numeric-owner -cf - . | zstd -q -19 -T0 -o "$stage/out.tar.zst"
  mv "$stage/out.tar.zst" "$out"
  sha=$(sha_of "$out")
  echo "pack: wrote $out ($(du -m "$out" | cut -f1) MB compressed, $(du -sm "$stage/install" | cut -f1) MB installed)"
  echo "pack: sha256 $sha"
  echo "pack: to use it in CI (owner): upload it as $ASSET, then pin the sha256 in scripts/takx-ci-install.sh (SHA256=):"
  [ "$(basename "$out")" = "$ASSET" ] || echo "  mv $(printf %q "$out") $(printf %q "$(dirname "$out")/$ASSET")"
  echo "  gh release upload $TAG $(printf %q "$(dirname "$out")/$ASSET") -R $REPO"
}

fetch() {
  local dest="" sha=$SHA256 tmp bad
  while [ $# -gt 0 ]; do
    case $1 in
      --dest) dest=${2:?--dest needs a directory}; shift 2 ;;
      --sha256) sha=${2:?--sha256 needs a value}; shift 2 ;;
      *) usage ;;
    esac
  done
  [ -n "$dest" ] || usage
  if [ -z "$sha" ]; then
    echo "takx-ci-install: no TAKX install is pinned for CI (SHA256 in $0 is empty); see scripts/README.md, \"TAKX in CI\"" >&2
    exit "$EXIT_NOT_CONFIGURED"
  fi
  [[ $sha =~ ^[0-9a-f]{64}$ ]] || die "fetch: '$sha' is not a sha256"
  [ ! -e "$dest" ] || [ -z "$(ls -A "$dest")" ] || die "fetch: $dest is not empty"
  if [ -z "${GH_TOKEN:-}${GITHUB_TOKEN:-}" ] && ! gh auth status >/dev/null 2>&1; then
    die "fetch: not authenticated to GitHub; $REPO is private. Set GH_TOKEN (CI: secrets.CI_SDK_TOKEN) or run: gh auth login"
  fi
  mkdir -p "$dest"
  tmp=$(mktemp -d "$(dirname "$(cd "$dest" && pwd)")/.takx-ci-fetch.XXXXXX"); TMPS+=("$tmp")
  echo "fetch: downloading $ASSET from $REPO release $TAG..."
  timeout 900 gh release download "$TAG" --repo "$REPO" --pattern "$ASSET" --dir "$tmp" ||
    die "fetch: download failed (is $ASSET on release $TAG of $REPO?)"
  [ -f "$tmp/$ASSET" ] || die "fetch: $ASSET was not downloaded"
  [ "$(sha_of "$tmp/$ASSET")" = "$sha" ] || die "fetch: sha256 mismatch for $ASSET (expected $sha, got $(sha_of "$tmp/$ASSET"))"
  # Member names: relative, no "..". Counted, never printed.
  bad=$(zstd -dc "$tmp/$ASSET" | tar -tf - | grep -c -E '^/|(^|/)\.\.(/|$)' || true)
  [ "$bad" = 0 ] || die "fetch: the archive has $bad member(s) with an absolute path or '..'; not extracted"
  zstd -dc "$tmp/$ASSET" | tar -C "$dest" --no-same-owner -xf -
  verify "$dest"
}

status() {
  if [ -n "$SHA256" ]; then echo "takx-ci-install: $ASSET on $REPO release $TAG is pinned (sha256 $SHA256)"; return 0; fi
  echo "takx-ci-install: no TAKX install is pinned for CI yet (owner steps: scripts/README.md, \"TAKX in CI\")"
  return "$EXIT_NOT_CONFIGURED"
}

cmd=${1:-}; [ $# -gt 0 ] && shift
case $cmd in
  pack) pack "$@" ;;
  verify) [ $# = 1 ] || usage; verify "$1" ;;
  fetch) fetch "$@" ;;
  status) [ $# = 0 ] || usage; status ;;
  *) usage ;;
esac
