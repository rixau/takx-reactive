#!/usr/bin/env bash
set -euo pipefail

# Checks a folder of example jars before it is uploaded anywhere public (publish-example.yml: the workflow
# artifact and the GitHub release), and the files a release ended up with. This repo is public and the TAKX jars
# CI compiles against are proprietary (#1), so a preview must carry our jars and
# nothing else:
#   - exactly plugin.takx-reactive-example-<v>.jar, the JavaFX host plugin.takx-reactive-javafx-<hv>.jar (since 0.3 the
#     example bundles its own runtime and needs only the host, #309, #311) and SHA256SUMS. A runtime jar is refused
#     (a library since 0.3, never installed on its own), and so is the example's -dev.jar (:example:devJar, which
#     carries the panel test hook);
#   - no file whose sha256 is a TAKX jar's (scripts/download-takx-jar.sh's list, and whatever is in takx/);
#   - no entry, in either jar or in a jar nested in one at any depth, in a directory a TAKX 5.8.0 jar has, and no
#     nested jar named or hashed like one: the private TAKX jar list (#88,
#     #112), $TAKX_JAR_LIST or takx/takx-jars-5.8.0.txt (scripts/download-takx-jar.sh).
#     Failures name the file, never what matched on the list: this output is a public CI log;
#   - the example jar bundles a release-build runtime (TAKX-Reactive-Runtime-Build: release), the host jar is the
#     JavaFX host (TAKX-Reactive-JavaFX-Host-Version), and SHA256SUMS matches the files;
#   - with EXPECT_EXAMPLE_VERSION set, the example jar's manifest says that version; with EXPECT_HOST_VERSION set, the
#     host's file name and manifest say that one;
#   - with FORBIDDEN_VALUE set (CI passes the TAKX download token), no file in either jar, at any depth, contains it.
#
# Usage: scripts/check-example-preview.sh <dir>
#        scripts/check-example-preview.sh --names <file name>...   (a release's asset names: the name rule only)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MANIFEST="${TAKX_JAR_LIST:-${ROOT}/takx/takx-jars-5.8.0.txt}"

fail() { echo "::error::check-example-preview: $*" >&2; exit 1; }

# The only names a preview or example release may hold.
check_names() {
    local ex=0 host=0 sums=0 n
    for n in "$@"; do
        case "$n" in
            plugin.takx-reactive-example-*-dev.jar) fail "$n is the example's dev build (panel test hook); previews ship the release jar" ;;
            plugin.takx-reactive-example-*.jar) ex=$((ex + 1)) ;;
            plugin.takx-reactive-javafx-*.jar) host=$((host + 1)) ;;
            plugin.takx-reactive-runtime-*.jar) fail "$n is a runtime jar: since 0.3 the example bundles its runtime and needs only the JavaFX host (plugin.takx-reactive-javafx-<version>.jar)" ;;
            SHA256SUMS) sums=$((sums + 1)) ;;
            *) fail "unexpected file '$n' (only the example jar, the JavaFX host jar and SHA256SUMS may be published)" ;;
        esac
    done
    [ "$ex" = 1 ] && [ "$host" = 1 ] && [ "$sums" = 1 ] \
        || fail "expected one example jar, one JavaFX host jar and SHA256SUMS; got: $*"
}

if [ "${1:-}" = --names ]; then
    shift
    check_names "$@"
    echo "check-example-preview: names ok: $*"
    exit 0
fi

DIR="${1:?usage: $0 <dir> | --names <name>...}"
[ -d "$DIR" ] || fail "$DIR is not a directory"
[ -f "$MANIFEST" ] || fail "no TAKX jar list at $MANIFEST: run scripts/download-takx-jar.sh --list-only, or set TAKX_JAR_LIST"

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
[ -s "$TMP/dirs" ] && [ -s "$TMP/jars" ] || fail "the TAKX jar list has no jars or directories"

# One jar, then every jar nested in it, at any depth (the host has lib/javafx-graphics-*.jar!/javafx-swt.jar):
# no entry in a TAKX directory, no nested jar named or hashed like a TAKX jar, and (FORBIDDEN_VALUE) no file at
# any level containing the token (nested jars are searched as unpacked jars, not as bytes). Each jar is unpacked once, into its own folder; NESTED counts the nested jars.
NESTED=0
MAX_DEPTH=8
scan_jar() { # jar label depth
    local jar=$1 label=$2 depth=$3 work hits inner s
    [ "$depth" -le "$MAX_DEPTH" ] || fail "$label: jars nested deeper than $MAX_DEPTH levels"
    work=$(mktemp -d "$TMP/j.XXXXXX")
    unzip -Z1 "$jar" > "$work.entries" 2>/dev/null || fail "$label is not a readable jar"
    hits=$(grep -v '^META-INF/' "$work.entries" | grep -v '/$' | sed 's|[^/]*$||' | LC_ALL=C sort -u \
        | grep -Fx -f "$TMP/dirs" || true)
    [ -z "$hits" ] || fail "$label has entries in $(echo "$hits" | grep -c .) TAKX directories (compare with the TAKX jar list locally)"
    if grep -qE '(^|/)(platform|takkernel-(engine|shared))-[0-9.]+\.jar$' "$work.entries"; then
        fail "$label bundles a TAKX jar"
    fi
    if grep '\.jar$' "$work.entries" | sed 's|.*/||' | grep -qFx -f "$TMP/jars"; then
        fail "$label bundles a jar named like one TAKX ships"
    fi
    unzip -q -o "$jar" -d "$work" 2>/dev/null || fail "$label could not be unpacked"
    if [ -n "${FORBIDDEN_VALUE:-}" ] && grep -rqF --exclude="*.jar" -- "$FORBIDDEN_VALUE" "$work"; then
        fail "$label contains the CI token"
    fi
    while IFS= read -r inner; do
        [ -n "$inner" ] || continue
        [ -f "$work/$inner" ] || fail "$label!/$inner was not unpacked"
        s=$(sha256sum "$work/$inner" | cut -d' ' -f1)
        if echo "$TAKX_SHAS" | grep -qx "$s"; then fail "$label!/$inner is a TAKX jar (sha256 $s)"; fi
        NESTED=$((NESTED + 1))
        scan_jar "$work/$inner" "$label!/$inner" $((depth + 1))
    done < <(grep '\.jar$' "$work.entries" || true)
    rm -rf "$work" "$work.entries"
}

for n in "${NAMES[@]}"; do
    case "$n" in *.jar) ;; *) continue ;; esac
    NESTED=0
    scan_jar "$DIR/$n" "$n" 0
    echo "check-example-preview: $n: $(( $(stat -c %s "$DIR/$n") / 1024 )) KB, no TAKX entries, $NESTED nested jar(s) checked at any depth${FORBIDDEN_VALUE:+, no token}"
done

mf() { unzip -p "$1" META-INF/MANIFEST.MF | tr -d '\r' | sed -n "s/^$2: //p"; }
HOST=$(ls "$DIR"/plugin.takx-reactive-javafx-*.jar)
EX=$(ls "$DIR"/plugin.takx-reactive-example-*.jar)
[ "$(mf "$EX" TAKX-Reactive-Runtime-Build)" = release ] \
    || fail "$(basename "$EX") doesn't bundle a release-build runtime (TAKX-Reactive-Runtime-Build: $(mf "$EX" TAKX-Reactive-Runtime-Build))"
HOST_V=$(mf "$HOST" TAKX-Reactive-JavaFX-Host-Version)
[ -n "$HOST_V" ] || fail "$(basename "$HOST") is not the JavaFX host (no TAKX-Reactive-JavaFX-Host-Version in its manifest)"
[ "$(basename "$HOST")" = "plugin.takx-reactive-javafx-$HOST_V.jar" ] \
    || fail "$(basename "$HOST") says host version $HOST_V in its manifest"
if [ -n "${EXPECT_HOST_VERSION:-}" ]; then
    [ "$HOST_V" = "$EXPECT_HOST_VERSION" ] || fail "$(basename "$HOST") is host $HOST_V, expected $EXPECT_HOST_VERSION"
fi
if [ -n "${EXPECT_EXAMPLE_VERSION:-}" ]; then
    got=$(mf "$EX" Implementation-Version)
    [ "$got" = "$EXPECT_EXAMPLE_VERSION" ] \
        || fail "$(basename "$EX") manifest says '$got', expected '$EXPECT_EXAMPLE_VERSION'"
    echo "check-example-preview: $(basename "$EX") Implementation-Version $got"
fi
echo "check-example-preview: ok ($DIR)"
