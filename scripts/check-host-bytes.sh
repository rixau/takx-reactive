#!/usr/bin/env bash
# check-host-bytes.sh (#356): the JavaFX host jar's bytes don't depend on takx-reactive's version or on unrelated root
# build changes. The host has its own version (javafx-host/version.txt), and a release skips it when Maven Central
# already holds byte-identical jars at that version (#311), so an untouched host must rebuild byte-identical across
# takx-reactive releases.
#
# Builds :javafx-host:jar, :sourcesJar and :javadocJar three times, each in its own copy of this checkout (tracked and
# untracked files, no build output; takx/ too when present, for the TAKX compile jars):
#   a  the checkout as it is, umask 022;
#   b  another takx-reactive release with no host change: version.txt bumped, an unrelated edit to the root
#      build.gradle, license.txt and README.md, umask 002 (the checkout's file modes must not leak into the jar);
#   c  a host change (a comment in a host source), so the check can tell bytes apart at all.
# Passes when a and b give the same sha256 for all three jars and c's jar differs from a's. On a difference it lists the
# entries that differ.
#
#   scripts/check-host-bytes.sh [--keep]
# --keep leaves the copies in the work directory (printed). TMPDIR picks where the work directory goes (default /tmp).
# CHECK_HOST_BYTES_GRADLE_ARGS replaces the Gradle options (default: --no-daemon -q -Dorg.gradle.jvmargs=-Xmx1g);
# CHECK_HOST_BYTES_TIMEOUT caps each build in seconds (default 1200). Exit 0 same bytes, 1 they differ, 2 usage or a
# failed build.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
KEEP=0
case ${1:-} in
  '') ;;
  --keep) KEEP=1 ;;
  *) echo "usage: check-host-bytes.sh [--keep]" >&2; exit 2 ;;
esac
read -r -a GRADLE_ARGS <<<"${CHECK_HOST_BYTES_GRADLE_ARGS:---no-daemon -q -Dorg.gradle.jvmargs=-Xmx1g}"
TIMEOUT=${CHECK_HOST_BYTES_TIMEOUT:-1200}
HV=$(tr -d '[:space:]' <"$ROOT/javafx-host/version.txt")
[ -n "$HV" ] || { echo "check-host-bytes: javafx-host/version.txt is empty" >&2; exit 2; }
V=$(tr -d '[:space:]' <"$ROOT/version.txt")
HOST_SRC=javafx-host/src/main/java/dev/atakreactive/takx/javafx/TakxJavaFx.java
[ -f "$ROOT/$HOST_SRC" ] || { echo "check-host-bytes: no $HOST_SRC" >&2; exit 2; }

W=$(mktemp -d "${TMPDIR:-/tmp}/check-host-bytes.XXXXXX")
cleanup() {
  if [ "$KEEP" = 1 ]; then echo "check-host-bytes: kept $W"
  else case $W in */check-host-bytes.*) [ -d "$W" ] && rm -rf "$W" ;; esac
  fi
}
trap cleanup EXIT

# A copy of the checkout at $1: the files git knows or would add (tracked and untracked, not ignored), so no build/,
# .gradle/ or node_modules/; plus takx/ (ignored), where scripts/download-takx-jar.sh puts the TAKX compile jars.
copy() {
  mkdir -p "$1"
  (cd "$ROOT" && git ls-files -z -co --exclude-standard | tar --null --ignore-failed-read -T - -cf -) | tar -xf - -C "$1"
  if [ -d "$ROOT/takx" ]; then cp -r "$ROOT/takx" "$1/"; fi
}

# Builds the host's jars in copy $1 with umask $2.
build() {
  local d=$1 mask=$2 log=$W/build-$(basename "$1").log
  echo "check-host-bytes: building the host in $(basename "$d") (umask $mask)"
  if ! (cd "$d" && umask "$mask" && timeout "$TIMEOUT" ./gradlew "${GRADLE_ARGS[@]}" \
        :javafx-host:jar :javafx-host:sourcesJar :javafx-host:javadocJar) >"$log" 2>&1; then
    echo "check-host-bytes: the build in $(basename "$d") failed:" >&2
    tail -n 30 "$log" >&2
    exit 2
  fi
}

jars=("plugin.takx-reactive-javafx-$HV.jar" "plugin.takx-reactive-javafx-$HV-sources.jar"
      "plugin.takx-reactive-javafx-$HV-javadoc.jar")
sha() { sha256sum "$1/javafx-host/build/libs/$2" | cut -d' ' -f1; }

# The entries two jars differ in (name, bytes, time, Unix mode), for the failure message.
diff_jars() {
  python3 - "$1" "$2" <<'EOF'
import sys, zipfile
a, b = (zipfile.ZipFile(p) for p in sys.argv[1:3])
ia = {i.filename: i for i in a.infolist()}
ib = {i.filename: i for i in b.infolist()}
for n in sorted(set(ia) | set(ib)):
    x, y = ia.get(n), ib.get(n)
    if x is None or y is None:
        print(f"     {n}: only in {'b' if x is None else 'a'}")
    elif (x.CRC, x.file_size) != (y.CRC, y.file_size):
        print(f"     {n}: other bytes")
        if n == 'META-INF/MANIFEST.MF':
            main = lambda z: z.read(n).decode().replace('\r\n ', '').replace('\n ', '').splitlines()
            for l in sorted(set(main(a)) ^ set(main(b))):
                print(f"       {l}")
    elif (x.date_time, x.external_attr, x.compress_type, x.extra) != (y.date_time, y.external_attr, y.compress_type, y.extra):
        print(f"     {n}: same bytes, other time, mode or zip metadata ({oct(x.external_attr >> 16)} vs {oct(y.external_attr >> 16)})")
if [i.filename for i in a.infolist()] != [i.filename for i in b.infolist()]:
    print("     the entry order differs")
EOF
}

A=$W/a B=$W/b C=$W/c
copy "$A"; copy "$B"; copy "$C"

# b: the next takx-reactive release, with root changes that aren't the host's.
echo "$V-hostbytes.1" >"$B/version.txt"
cat >>"$B/build.gradle" <<'EOF'

// check-host-bytes.sh: an edit to the root build that isn't the host's.
ext.checkHostBytesUnrelated = 'unrelated'
EOF
printf '# check-host-bytes.sh: an edit that is not the host'"'"'s\n' >>"$B/license.txt"
printf '\ncheck-host-bytes.sh: an edit that is not the host'"'"'s\n' >>"$B/README.md"
cmp -s "$A/version.txt" "$B/version.txt" && { echo "check-host-bytes: b has the same version.txt" >&2; exit 2; }
cmp -s "$A/build.gradle" "$B/build.gradle" && { echo "check-host-bytes: b has the same build.gradle" >&2; exit 2; }
# c: a host change.
printf '\n// check-host-bytes.sh: a host change\n' >>"$C/$HOST_SRC"

build "$A" 022
build "$B" 002
build "$C" 022

fails=0
for j in "${jars[@]}"; do
  sa=$(sha "$A" "$j"); sb=$(sha "$B" "$j")
  if [ "$sa" = "$sb" ]; then
    echo "ok   $j: $sa for takx-reactive $V and $V-hostbytes.1"
  else
    echo "FAIL $j differs between takx-reactive $V ($sa) and $V-hostbytes.1 ($sb), with no host change:"
    diff_jars "$A/javafx-host/build/libs/$j" "$B/javafx-host/build/libs/$j"
    fails=$((fails + 1))
  fi
done
sa=$(sha "$A" "${jars[0]}"); sc=$(sha "$C" "${jars[0]}")
if [ "$sa" != "$sc" ]; then
  echo "ok   ${jars[0]}: a host change gives other bytes ($sc)"
else
  echo "FAIL ${jars[0]}: a host change ($HOST_SRC) gives the same bytes, so this check can't tell builds apart"
  fails=$((fails + 1))
fi
if [ "$fails" -gt 0 ]; then
  echo "check-host-bytes: the host jar depends on something outside the host; see 'What goes into the host jar' in" \
    "javafx-host/build.gradle and docs/releasing.md" >&2
  exit 1
fi
echo "check-host-bytes: host $HV rebuilds byte-identical across takx-reactive versions"
