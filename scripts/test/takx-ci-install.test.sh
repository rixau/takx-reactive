#!/usr/bin/env bash
# Tests for scripts/takx-ci-install.sh (#150, part 3) on a made-up install (fake-takx-* names) and a stub gh: pack
# leaves out what is the owner's and reads the install only, is reproducible, applies a drop list and refuses a stale
# one; verify catches each problem it checks; status and fetch gate on the pinned sha256; fetch checks the sha256 and
# the archive's member names before extracting. No TAKX, no network, no secrets.
#
#   scripts/test/takx-ci-install.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="$REPO/scripts/takx-ci-install.sh"
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$W/log" 2>/dev/null | tail -6; }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }
check() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }
tree() { (cd "$1" && find . -printf '%p %y %s %T@ %m\n' | LC_ALL=C sort && find . -type f -exec sha256sum {} + | LC_ALL=C sort); }
files() { zstd -dc "$1" | tar -tvf - | awk '$1 ~ /^-/ {print $6}' | sed 's|^\./||' | LC_ALL=C sort; }
members() { zstd -dc "$1" | tar -tf - | sed 's|^\./||; s|/$||' | grep -v '^\.\?$' | LC_ALL=C sort; }

# --- a made-up install
S=$W/src
mkdir -p "$S"/{jre/bin,load,conf,plugins,.install4j,docs/sub,lib}
printf '#!/bin/sh\nexit 0\n' >"$S/TAKX"
printf '#!/bin/sh\necho "fake java"\nexit 0\n' >"$S/jre/bin/java"
chmod +x "$S/TAKX" "$S/jre/bin/java"
echo platform >"$S/load/platform-5.8.0.jar"
echo '-Xmx1g' >"$S/common.vmoptions"
echo /opt/fake/jre >"$S/.install4j/pref_jre.cfg"
echo '/home/someone/Downloads/installer/jre' >"$S/.install4j/inst_jre.cfg"
echo 'installed by someone' >"$S/.install4j/installation.log"
echo '<preferences/>' >"$S/conf/DefaultProgramProperties.xml"
echo stock1 >"$S/plugins/plugin.fake-takx-stock-1.0.jar"
echo stock2 >"$S/plugins/plugin.fake-takx-other-2.0.jar"
echo mine >"$S/plugins/plugin.owners-own-0.1.jar"
echo log >"$S/takx.log"; echo old >"$S/takx.log.1"; echo lck >"$S/takx.log.lck"; echo crash >"$S/hs_err_pid42.log"
echo uuid >"$S/nodeUUID.txt"
echo manual >"$S/docs/manual.zip"; echo x >"$S/docs/sub/x.txt"; echo lib >"$S/lib/fake-takx-lib.jar"
ln -s lib/fake-takx-lib.jar "$S/inside-link"
# The owner's TAKX's memory and crashes: a heap dump on OOM (no HeapDumpPath: the working directory, the install root),
# core files, crash and JIT replay logs, recordings; at the root and deeper. And what must not be taken for them: a
# directory named core, and jars whose names start with core.
mkdir -p "$S/lib/sub" "$S/modules/fake/core/main"
dumps=(java_pid4242.hprof core core.1234 replay_pid42.log rec.jfr crash.mdmp java_pid4242.hprof.1
  lib/sub/java_pid7.hprof lib/sub/core docs/core.77 lib/hs_err_pid3.log lib/sub/replay_pid8.log)
for f in "${dumps[@]}"; do echo "secret in memory" >"$S/$f"; done
mkdir -p "$S/jre/legal/jdk.jfr" "$S/jre/legal/jdk.management.jfr"
echo notice >"$S/jre/legal/jdk.jfr/LICENSE"; echo notice >"$S/jre/legal/jdk.management.jfr/LICENSE"
echo module >"$S/modules/fake/core/main/fake-takx-core-1.0.jar"; echo x >"$S/lib/core.jar"; echo x >"$S/lib/core-1.0.jar"
{ echo '# made-up stock plugins'
  (cd "$S/plugins" && sha256sum plugin.fake-takx-stock-1.0.jar plugin.fake-takx-other-2.0.jar); } >"$W/baseline.txt"
export TAKX_BASELINE=$W/baseline.txt
TAKX_CI_PLATFORM_SHA256=$(sha256sum "$S/load/platform-5.8.0.jar" | cut -d' ' -f1)
export TAKX_CI_PLATFORM_SHA256
unset TAKX_HOME
tree "$S" >"$W/src.before"

# --- pack
"$SCRIPT" pack --from "$S" --out "$W/a.tar.zst" >"$W/log" 2>&1; expect_rc "pack" $? 0
members "$W/a.tar.zst" >"$W/members"
check "the owner's logs, crash dumps, node identity and installer records are left out" \
  '! grep -q -E "^(takx\.log.*|hs_err_pid42\.log|nodeUUID\.txt|\.install4j/(installation\.log|inst_jre\.cfg))$" "$W/members"'
check "no heap dump, core file, crash or replay log or recording, at the root or deeper" \
  '! files "$W/a.tar.zst" | grep -q -E "(^|/)(java_pid[^/]*|core|core\.[0-9]+|replay_pid[^/]*|hs_err_pid[^/]*|[^/]*\.jfr|[^/]*\.mdmp)$"'
check "a directory named core and core*.jar files are kept" \
  'grep -qx modules/fake/core/main/fake-takx-core-1.0.jar "$W/members" && grep -qx lib/core.jar "$W/members" && grep -qx lib/core-1.0.jar "$W/members"'
check "directories named like a dump (the JRE's legal/jdk.jfr/) are kept with their files" \
  'grep -qx jre/legal/jdk.jfr/LICENSE "$W/members" && grep -qx jre/legal/jdk.management.jfr/LICENSE "$W/members"'
check "plugins/ holds only the stock plugins" \
  '[ "$(grep "^plugins/." "$W/members" | paste -sd" ")" = "plugins/plugin.fake-takx-other-2.0.jar plugins/plugin.fake-takx-stock-1.0.jar" ]'
check "the rest of the install is in (launcher, JRE, platform jar, docs, symlink)" \
  'grep -qx TAKX "$W/members" && grep -qx jre/bin/java "$W/members" && grep -qx load/platform-5.8.0.jar "$W/members" && grep -qx docs/manual.zip "$W/members" && grep -qx inside-link "$W/members"'
check "pack prints the sha256 and the upload command, not the contents" \
  'grep -q "^pack: sha256 [0-9a-f]\{64\}$" "$W/log" && grep -q "gh release upload takx-5.8.0 .* -R rixau/tak-ci-resources" "$W/log" && ! grep -q "manual.zip" "$W/log"'
check "no staging dir left next to the archive" '[ -z "$(find "$W" -maxdepth 1 -name ".takx-ci-install.*")" ]'
tree "$S" >"$W/src.after"
check "the install is only read (names, sizes, mtimes, modes, sha256 unchanged)" 'cmp -s "$W/src.before" "$W/src.after"'
sleep 1.1
"$SCRIPT" pack --from "$S" --out "$W/b.tar.zst" >"$W/log" 2>&1
check "pack is reproducible (same sha256 twice)" 'cmp -s "$W/a.tar.zst" "$W/b.tar.zst"'
TAKX_HOME=$S "$SCRIPT" pack --out "$W/home.tar.zst" >"$W/log" 2>&1
check "pack reads \$TAKX_HOME without --from" 'cmp -s "$W/a.tar.zst" "$W/home.tar.zst"'
"$SCRIPT" pack --from "$S" --out "$W/a.tar.zst" >"$W/log" 2>&1; expect_rc "pack over an existing archive" $? 1
"$SCRIPT" pack --from "$S" --out "$W/a.tar.gz" >"$W/log" 2>&1; expect_rc "pack to a name that isn't .tar.zst" $? 1
"$SCRIPT" pack --from "$W/nowhere" --out "$W/n.tar.zst" >"$W/log" 2>&1; expect_rc "pack from a dir with no TAKX launcher" $? 1

# --drop
printf '# leave these out\ndocs\nlib/*.jar   # a glob\n\n' >"$W/drop"
"$SCRIPT" pack --from "$S" --drop "$W/drop" --out "$W/d.tar.zst" >"$W/log" 2>&1; expect_rc "pack --drop" $? 0
members "$W/d.tar.zst" >"$W/members"
check "--drop leaves out each line's paths and keeps the rest" \
  '! grep -q "^docs" "$W/members" && ! grep -q "^lib/[^/]*\.jar$" "$W/members" && grep -qx lib/sub "$W/members" && grep -qx jre/bin/java "$W/members"'
printf 'docs\nno-such-dir\n' >"$W/drop-stale"
"$SCRIPT" pack --from "$S" --drop "$W/drop-stale" --out "$W/s.tar.zst" >"$W/log" 2>&1; expect_rc "a drop line that matches nothing" $? 1
check "a stale drop list writes nothing and says which line" '[ ! -e "$W/s.tar.zst" ] && grep -q "no-such-dir. matches nothing" "$W/log"'
printf '../outside\n' >"$W/drop-up"
"$SCRIPT" pack --from "$S" --drop "$W/drop-up" --out "$W/u.tar.zst" >"$W/log" 2>&1; expect_rc "a drop line leaving the install" $? 1
# A drop list that takes something an isolated session needs fails verify, and writes nothing.
printf 'conf\n' >"$W/drop-conf"
"$SCRIPT" pack --from "$S" --drop "$W/drop-conf" --out "$W/c.tar.zst" >"$W/log" 2>&1; expect_rc "a drop list that removes what a session needs" $? 1
check "...writes nothing" '[ ! -e "$W/c.tar.zst" ] && grep -q "no conf/DefaultProgramProperties.xml" "$W/log"'
# A dump under an innocent name is caught by its contents: pack fails and writes nothing.
{ printf 'JAVA PROFILE 1.0.2\0'; head -c 2000000 /dev/zero; } >"$S/lib/innocent.bin"
"$SCRIPT" pack --from "$S" --out "$W/h.tar.zst" >"$W/log" 2>&1; expect_rc "pack with a heap dump under another name" $? 1
check "...writes nothing and says why" '[ ! -e "$W/h.tar.zst" ] && grep -q "contents are a heap dump" "$W/log"'
rm "$S/lib/innocent.bin"
mv "$S/plugins/plugin.fake-takx-other-2.0.jar" "$W/away.jar"
"$SCRIPT" pack --from "$S" --out "$W/m.tar.zst" >"$W/log" 2>&1; expect_rc "pack with a stock plugin missing" $? 1
mv "$W/away.jar" "$S/plugins/plugin.fake-takx-other-2.0.jar"

# --- verify
V=$W/v; mkdir "$V"; zstd -dc "$W/a.tar.zst" | tar -C "$V" -xf -
"$SCRIPT" verify "$V" >"$W/log" 2>&1; expect_rc "verify a packed install" $? 0
vfail() { # name setup undo: verify fails after setup, passes again after undo
  eval "$2"; "$SCRIPT" verify "$V" >"$W/log" 2>&1; expect_rc "verify: $1" $? 1; eval "$3"
}
vfail "an owner's log" 'echo x >"$V/takx.log"' 'rm "$V/takx.log"'
vfail "a crash dump" 'echo x >"$V/hs_err_pid7.log"' 'rm "$V/hs_err_pid7.log"'
vfail "the node identity" 'echo x >"$V/nodeUUID.txt"' 'rm "$V/nodeUUID.txt"'
vfail "the installer's log" 'echo x >"$V/.install4j/installation.log"' 'rm "$V/.install4j/installation.log"'
vfail "a plugin that isn't stock" 'echo x >"$V/plugins/plugin.owners-own-0.1.jar"' 'rm "$V/plugins/plugin.owners-own-0.1.jar"'
vfail "a changed stock plugin" 'echo y >>"$V/plugins/plugin.fake-takx-stock-1.0.jar"' 'echo stock1 >"$V/plugins/plugin.fake-takx-stock-1.0.jar"'
vfail "a missing stock plugin" 'mv "$V/plugins/plugin.fake-takx-stock-1.0.jar" "$W/s1"' 'mv "$W/s1" "$V/plugins/plugin.fake-takx-stock-1.0.jar"'
for f in java_pid1.hprof core core.99 replay_pid1.log x.jfr x.mdmp java_pid1.hprof.2 lib/sub/java_pid2.hprof lib/sub/core lib/core.5 lib/hs_err_pid1.log; do
  vfail "a dump or crash file: $f" "echo x >\"\$V/$f\"" "rm \"\$V/$f\""
done
big() { { printf "$1"; head -c 2000000 /dev/zero; } >"$V/lib/renamed.bin"; }
vfail "a heap dump under another name (by content)" 'big "JAVA PROFILE 1.0.2\0"' 'rm "$V/lib/renamed.bin"'
vfail "a flight recording under another name (by content)" 'big "FLR\0"' 'rm "$V/lib/renamed.bin"'
vfail "an ELF core file under another name (by content)" 'big "\177ELF\2\1\1\0\0\0\0\0\0\0\0\0\4\0"' 'rm "$V/lib/renamed.bin"'
big "\177ELF\2\1\1\0\0\0\0\0\0\0\0\0\3\0"
"$SCRIPT" verify "$V" >"$W/log" 2>&1; expect_rc "verify: a large ELF shared library is not a core file" $? 0
rm "$V/lib/renamed.bin"
vfail "a symlink out of the install" 'ln -s /etc/passwd "$V/out-link"' 'rm "$V/out-link"'
vfail "a relative symlink out of the install" 'ln -s ../../etc "$V/lib/up-link"' 'rm "$V/lib/up-link"'
vfail "another TAKX version's platform jar" 'echo other >"$V/load/platform-5.8.0.jar"' 'echo platform >"$V/load/platform-5.8.0.jar"'
vfail "no launcher" 'chmod -x "$V/TAKX"' 'chmod +x "$V/TAKX"'
vfail "a JRE that doesn't run" 'printf "#!/bin/sh\nexit 1\n" >"$V/jre/bin/java"' 'printf "#!/bin/sh\nexit 0\n" >"$V/jre/bin/java"'
vfail "no vmoptions" 'mv "$V/common.vmoptions" "$W/vm"' 'mv "$W/vm" "$V/common.vmoptions"'
"$SCRIPT" verify "$V" >"$W/log" 2>&1; expect_rc "verify passes again after every undo" $? 0

# --- takx-session.sh's isolated copy leaves out the same dump and crash files
check "takx-session.sh's isolated copy leaves out the same dump and crash names (ISO_DUMP_NAMES = DUMP_NAMES)" \
  '[ -n "$(sed -n "s/^DUMP_NAMES=(\(.*\))$/\1/p" "$SCRIPT")" ] && [ "$(sed -n "s/^DUMP_NAMES=(\(.*\))$/\1/p" "$SCRIPT")" = "$(sed -n "s/^ISO_DUMP_NAMES=(\(.*\))$/\1/p" "$REPO/scripts/takx-session.sh")" ]'
for p in ./core './core.[0-9]*'; do
  check "takx-session.sh's isolated copy leaves out $p too" "grep -qF -- \"--exclude='$p'\" \"$REPO/scripts/takx-session.sh\""
done

# --- status and fetch: the pin
"$SCRIPT" status >"$W/log" 2>&1; expect_rc "status as committed (an install is pinned)" $? 0
check "the committed pin is a sha256" 'grep -q -E "^SHA256=\"[0-9a-f]{64}\"$" "$SCRIPT"'
# Copies with nothing pinned and with this test's archive pinned (their own ROOT is $W; the baseline comes from
# TAKX_BASELINE).
mkdir "$W/scripts" "$W/unpinned" && PINNED=$W/scripts/takx-ci-install.sh UNPINNED=$W/unpinned/takx-ci-install.sh
sed 's/^SHA256="[^"]*"/SHA256=""/' "$SCRIPT" >"$UNPINNED"
bash "$UNPINNED" status >"$W/log" 2>&1; expect_rc "status with nothing pinned" $? 3
check "status says what the owner has to do" 'grep -q "no TAKX install is pinned for CI yet" "$W/log"'
bash "$UNPINNED" fetch --dest "$W/f0" >"$W/log" 2>&1; expect_rc "fetch with nothing pinned" $? 3
check "...downloads and creates nothing" '[ ! -e "$W/f0" ]'
SHA=$(sha256sum "$W/a.tar.zst" | cut -d' ' -f1)
sed "s/^SHA256=\"[^\"]*\"/SHA256=\"$SHA\"/" "$SCRIPT" >"$PINNED"
bash "$PINNED" status >"$W/log" 2>&1; expect_rc "status with a sha256 pinned" $? 0

# A stub gh: `auth status` and `release download TAG --repo R --pattern NAME --dir D` (copies $FAKE_ASSET).
mkdir "$W/bin"
cat >"$W/bin/gh" <<'GH'
#!/bin/sh
echo "gh $*" >>"$GH_LOG"
[ "$1 $2" = "auth status" ] && exit 0
[ "$1 $2" = "release download" ] || exit 2
while [ $# -gt 0 ]; do case $1 in --pattern) name=$2; shift ;; --dir) dir=$2; shift ;; esac; shift; done
cp "$FAKE_ASSET" "$dir/$name"
GH
chmod +x "$W/bin/gh"
export GH_LOG=$W/gh.log GH_TOKEN=fake
fetch() { PATH="$W/bin:$PATH" FAKE_ASSET=$1 bash "$PINNED" fetch --dest "$2" "${@:3}" >"$W/log" 2>&1; }
fetch "$W/a.tar.zst" "$W/f1"; expect_rc "fetch the pinned archive" $? 0
check "...from the private release, by the pinned name" 'grep -q "release download takx-5.8.0 --repo rixau/tak-ci-resources --pattern takx-install-5.8.0-linux-x64.tar.zst" "$GH_LOG"'
check "...extracted and verified" '[ -x "$W/f1/TAKX" ] && grep -q "^verify: ok" "$W/log"'
check "...and no download dir left" '[ -z "$(find "$W" -maxdepth 1 -name ".takx-ci-fetch.*")" ]'
fetch "$W/d.tar.zst" "$W/f2"; expect_rc "fetch an archive whose sha256 isn't the pinned one" $? 1
check "...extracts nothing" '[ -z "$(ls -A "$W/f2" 2>/dev/null)" ] && grep -q "sha256 mismatch" "$W/log"'
fetch "$W/a.tar.zst" "$W/f1"; expect_rc "fetch into a dir that isn't empty" $? 1
python3 - "$W/evil.tar" <<'PY'
import io, sys, tarfile
with tarfile.open(sys.argv[1], 'w') as t:
    for name in ('./TAKX', '../escaped'):
        data = b'x'; info = tarfile.TarInfo(name); info.size = len(data); t.addfile(info, io.BytesIO(data))
PY
zstd -q "$W/evil.tar" -o "$W/evil.tar.zst"
fetch "$W/evil.tar.zst" "$W/f3" --sha256 "$(sha256sum "$W/evil.tar.zst" | cut -d' ' -f1)"; expect_rc "fetch an archive with a '..' member" $? 1
check "...extracts nothing and writes nothing outside" '[ -z "$(ls -A "$W/f3" 2>/dev/null)" ] && [ ! -e "$W/escaped" ] && grep -q "absolute path or" "$W/log"'
PATH="$W/bin:$PATH" FAKE_ASSET=$W/d.tar.zst "$SCRIPT" fetch --dest "$W/f4" --sha256 "$(sha256sum "$W/d.tar.zst" | cut -d' ' -f1)" >"$W/log" 2>&1
expect_rc "fetch --sha256 overrides an empty pin (owner trying an upload)" $? 0
"$SCRIPT" fetch --dest "$W/f5" --sha256 nothex >"$W/log" 2>&1; expect_rc "fetch --sha256 that isn't one" $? 1
"$SCRIPT" bogus >"$W/log" 2>&1; expect_rc "an unknown command" $? 64

echo "takx-ci-install: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
