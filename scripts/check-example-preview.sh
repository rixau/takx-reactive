#!/usr/bin/env bash
set -euo pipefail

# Checks a folder of example jars before it is uploaded anywhere public (publish-example.yml: the workflow
# artifact and the GitHub release), and the files a release ended up with. This repo is public and the TAKX jars
# CI compiles against are proprietary (docs/decisions/0000-ci-takx-jar.md), so a preview must carry our jars and
# nothing else:
#   - exactly plugin.takx-reactive-example-<v>.jar, plugin.takx-reactive-runtime-<v>.jar and SHA256SUMS;
#   - no file whose sha256 is a TAKX jar's (scripts/download-takx-jar.sh's list, and whatever is in takx/);
#   - no entry, in either jar or in a jar nested in one, in a directory a TAKX 5.8.0 jar has, and no nested jar
#     named like one: the scaffold's jar guard data (docs/decisions/88-takx-jar-manifest.md);
#   - the runtime is a release build, and SHA256SUMS matches the files;
#   - with EXPECT_EXAMPLE_VERSION set, the example jar's manifest says that version;
#   - with FORBIDDEN_VALUE set (CI passes the TAKX download token), no entry of either jar contains it.
#
# Usage: scripts/check-example-preview.sh <dir>
#        scripts/check-example-preview.sh --names <file name>...   (a release's asset names: the name rule only)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MANIFEST="${ROOT}/cli/src/templates/plugin/gradle/takx-reactive/takx-jars-5.8.0.txt"

fail() { echo "::error::check-example-preview: $*" >&2; exit 1; }

# The only names a preview or example release may hold.
check_names() {
    local ex=0 rt=0 sums=0 n
    for n in "$@"; do
        case "$n" in
            plugin.takx-reactive-example-*.jar) ex=$((ex + 1)) ;;
            plugin.takx-reactive-runtime-*-dev.jar) fail "$n is the dev runtime; previews ship the release build" ;;
            plugin.takx-reactive-runtime-*.jar) rt=$((rt + 1)) ;;
            SHA256SUMS) sums=$((sums + 1)) ;;
            *) fail "unexpected file '$n' (only the example jar, the runtime jar and SHA256SUMS may be published)" ;;
        esac
    done
    [ "$ex" = 1 ] && [ "$rt" = 1 ] && [ "$sums" = 1 ] \
        || fail "expected one example jar, one runtime jar and SHA256SUMS; got: $*"
}

if [ "${1:-}" = --names ]; then
    shift
    check_names "$@"
    echo "check-example-preview: names ok: $*"
    exit 0
fi

DIR="${1:?usage: $0 <dir> | --names <name>...}"
[ -d "$DIR" ] || fail "$DIR is not a directory"
[ -f "$MANIFEST" ] || fail "no TAKX jar manifest at $MANIFEST"

mapfile -t NAMES < <(cd "$DIR" && find . -mindepth 1 -printf '%P\n' | LC_ALL=C sort)
check_names "${NAMES[@]}"
for n in "${NAMES[@]}"; do [ -f "$DIR/$n" ] && [ ! -L "$DIR/$n" ] || fail "$n is not a regular file"; done

(cd "$DIR" && sha256sum --check --strict --quiet SHA256SUMS) || fail "SHA256SUMS does not match the files"
[ "$(wc -l < "$DIR/SHA256SUMS")" = 2 ] || fail "SHA256SUMS should list exactly the two jars"

# Known TAKX jar hashes: the pinned list, plus any jar in takx/ (where CI downloads them).
TAKX_SHAS=$(sed -n 's/^ *"[^ ]*\.jar \([0-9a-f]\{64\}\)".*/\1/p' "${ROOT}/scripts/download-takx-jar.sh")
[ "$(echo "$TAKX_SHAS" | grep -c .)" -ge 3 ] || fail "could not read the TAKX jar hashes from download-takx-jar.sh"
if compgen -G "${ROOT}/takx/*.jar" > /dev/null; then
    TAKX_SHAS+=$'\n'$(sha256sum "${ROOT}"/takx/*.jar | cut -d' ' -f1)
fi
for n in "${NAMES[@]}"; do
    s=$(sha256sum "$DIR/$n" | cut -d' ' -f1)
    if echo "$TAKX_SHAS" | grep -qx "$s"; then fail "$n is a TAKX jar (sha256 $s)"; fi
done

TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
sed -n 's/^ //p' "$MANIFEST" | LC_ALL=C sort -u > "$TMP/dirs"
sed -n 's/^jar //p' "$MANIFEST" | LC_ALL=C sort -u > "$TMP/jars"
[ -s "$TMP/dirs" ] && [ -s "$TMP/jars" ] || fail "the TAKX jar manifest has no jars or directories"

# Entries of a jar in a TAKX directory; nested jars are checked the same way, one level down.
check_jar() { # jar label
    local jar=$1 label=$2 hits nested
    unzip -Z1 "$jar" > "$TMP/entries" || fail "$label is not a readable jar"
    hits=$(grep -v '^META-INF/' "$TMP/entries" | grep -v '/$' | sed 's|[^/]*$||' | LC_ALL=C sort -u \
        | grep -Fx -f "$TMP/dirs" || true)
    [ -z "$hits" ] || fail "$label has entries in TAKX directories: $(echo "$hits" | head -5 | tr '\n' ' ')"
    if grep -E '(^|/)(platform|client|bootstrap|takkernel-[a-z]+)-[0-9.]+\.jar$' "$TMP/entries"; then
        fail "$label bundles a TAKX jar"
    fi
    nested=$(grep '\.jar$' "$TMP/entries" || true)
    if [ -n "$nested" ] && echo "$nested" | sed 's|.*/||' | grep -Fx -f "$TMP/jars"; then
        fail "$label bundles a jar named like one TAKX ships"
    fi
    echo "$nested"
}

for n in "${NAMES[@]}"; do
    case "$n" in *.jar) ;; *) continue ;; esac
    nested=$(check_jar "$DIR/$n" "$n")
    count=0
    while IFS= read -r inner; do
        [ -n "$inner" ] || continue
        unzip -p "$DIR/$n" "$inner" > "$TMP/inner.jar"
        s=$(sha256sum "$TMP/inner.jar" | cut -d' ' -f1)
        if echo "$TAKX_SHAS" | grep -qx "$s"; then fail "$n!/$inner is a TAKX jar"; fi
        check_jar "$TMP/inner.jar" "$n!/$inner" > /dev/null
        count=$((count + 1))
    done <<< "$nested"
    if [ -n "${FORBIDDEN_VALUE:-}" ]; then
        rm -rf "$TMP/x" && mkdir "$TMP/x" && unzip -q "$DIR/$n" -d "$TMP/x"
        if grep -rqF -- "$FORBIDDEN_VALUE" "$TMP/x"; then fail "$n contains the CI token"; fi
    fi
    echo "check-example-preview: $n: $(( $(stat -c %s "$DIR/$n") / 1024 )) KB, no TAKX entries, $count nested jar(s) checked"
done

mf() { unzip -p "$1" META-INF/MANIFEST.MF | tr -d '\r' | sed -n "s/^$2: //p"; }
RT=$(ls "$DIR"/plugin.takx-reactive-runtime-*.jar)
EX=$(ls "$DIR"/plugin.takx-reactive-example-*.jar)
[ "$(mf "$RT" TAKX-Reactive-Build)" = release ] || fail "$(basename "$RT") is not a release build"
if [ -n "${EXPECT_EXAMPLE_VERSION:-}" ]; then
    got=$(mf "$EX" Implementation-Version)
    [ "$got" = "$EXPECT_EXAMPLE_VERSION" ] \
        || fail "$(basename "$EX") manifest says '$got', expected '$EXPECT_EXAMPLE_VERSION'"
    echo "check-example-preview: $(basename "$EX") Implementation-Version $got"
fi
echo "check-example-preview: ok ($DIR)"
