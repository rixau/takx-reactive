#!/usr/bin/env bash
# Tests for fixtures/arsenal-shaped/check-fresh.sh and source-hash.sh (#209): a jar is fresh only if its manifest's
# TAKX-Reactive-Source-Hash is the content hash of the checkout's sources now, whatever the file times or the
# checkout's path. Each case runs on made-up checkouts and jars in a temp dir (copies of the scripts, so ROOT is the
# made-up checkout), and also through build.sh (MAVEN_REPO_LOCAL) and run.sh --no-build, which must stop before
# building or starting anything. No Gradle, no TAKX, nothing written outside the temp dir.
#
#   scripts/test/check-fresh.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/tmp"; export TMPDIR=$W/tmp   # anything the scripts under test make goes in here too
V=9.9.9

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$W/log" 2>/dev/null | tail -6; }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }
check() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

# A made-up checkout at $1: the fixture's scripts (copied), and a few sources of each set.
checkout() {
  local c=$1 f=$1/fixtures/arsenal-shaped
  mkdir -p "$f/e2e" "$f/plugin/src/main/java" "$f/web/src" "$c/lib/src/main/java/b" "$c/runtime/src/main/java/r" \
    "$c/runtime/src/devOnly/java" "$c/runtime/build/libs" "$c/cli/dist" "$c/scripts" \
    "$c/gradle-plugin/src/main/java/g" "$c/javafx-host/src/main/java/h"
  cp "$REPO/fixtures/arsenal-shaped/"{check-fresh.sh,source-hash.sh,build.sh,check-jar-guard.sh} "$f/"
  cp "$REPO/fixtures/arsenal-shaped/e2e/run.sh" "$f/e2e/"
  echo $V >"$c/version.txt"
  # run.sh installs the example alongside (#189): it only needs its jar to exist.
  mkdir -p "$c/example/build/libs"; echo $V >"$c/example/version.txt"; echo 'jar' >"$c/example/build/libs/plugin.takx-reactive-example-$V.jar"
  echo 'jar' >"$c/example/build/libs/plugin.takx-reactive-example-$V-dev.jar"
  echo 'root build' >"$c/build.gradle"
  echo 'lib build' >"$c/lib/build.gradle"
  echo 'runtime build' >"$c/runtime/build.gradle"
  echo 'class A {}' >"$c/lib/src/main/java/b/A.java"
  echo 'class Gone {}' >"$c/lib/src/main/java/b/Gone.java"
  echo 'class R {}' >"$c/runtime/src/main/java/r/R.java"
  echo 'gradle plugin build' >"$c/gradle-plugin/build.gradle"
  echo 'class G {}' >"$c/gradle-plugin/src/main/java/g/G.java"
  echo 'class Hook {}' >"$c/runtime/src/devOnly/java/Hook.java"
  echo 1.0.0 >"$c/javafx-host/version.txt"
  echo 'host build' >"$c/javafx-host/build.gradle"
  echo 'class H {}' >"$c/javafx-host/src/main/java/h/H.java"
  echo 'class P {}' >"$f/plugin/src/main/java/P.java"
  echo 'plugin build' >"$f/plugin/build.gradle"
  echo 'app' >"$f/web/src/main.ts"
  echo '<html>' >"$f/web/index.html"
  echo '{}' >"$f/web/package-lock.json"
  echo 'cli' >"$c/cli/dist/index.cjs"
  printf '#!/bin/sh\necho "takx-session.sh must not start" >&2; exit 99\n' >"$c/scripts/takx-session.sh"
  chmod +x "$c/scripts/takx-session.sh"
}
# A jar at $3 stamped the way the build stamps it: the hash of checkout $1's SET $2 as it is now. Optional $4: a
# manifest without the stamp. With STAMP_BUILD set, also TAKX-Reactive-Runtime-Build: $STAMP_BUILD (a plugin jar).
stamp() {
  local c=$1 set=$2 jar=$3 hash paths
  hash=$("$c/fixtures/arsenal-shaped/source-hash.sh" "$set")
  paths=$("$c/fixtures/arsenal-shaped/source-hash.sh" --paths "$set" | paste -sd' ')
  mkdir -p "$(dirname "$jar")"
  python3 - "$jar" "$hash" "$paths" "${4:-}" <<'EOF'
import sys, zipfile, textwrap
jar, h, paths, plain = sys.argv[1:5]
attrs = [('Manifest-Version', '1.0'), ('Implementation-Version', '9.9.9')]
import os
if os.environ.get('STAMP_BUILD'):
    attrs.append(('TAKX-Reactive-Runtime-Build', os.environ['STAMP_BUILD']))
if not plain:
    attrs += [('TAKX-Reactive-Source-Hash', h), ('TAKX-Reactive-Sources', paths)]
def wrap(line):  # 72-byte manifest lines with continuation lines, as java.util.jar writes them
    out, first = [], True
    while line:
        n = 72 if first else 71
        out.append(('' if first else ' ') + line[:n]); line = line[n:]; first = False
    return '\r\n'.join(out)
mf = ''.join(wrap(f'{k}: {v}') + '\r\n' for k, v in attrs) + '\r\n'
with zipfile.ZipFile(jar, 'w') as z:
    z.writestr('META-INF/MANIFEST.MF', mf)
    z.writestr('x/Y.class', 'bytes')
EOF
}
fresh() { (cd "$1" && fixtures/arsenal-shaped/check-fresh.sh "REBUILD-HINT" "$2" "$3") >"$W/log" 2>&1; }

# --- a fresh build passes; the Groovy and bash hashes are the same formula (spot-check: an empty set)
A=$W/a
checkout "$A"
stamp "$A" bridge "$A/m2/bridge.jar"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "fresh bridge jar" $? 0
stamp "$A" runtime "$A/m2/runtime.jar"
fresh "$A" "$A/m2/runtime.jar" runtime; expect_rc "fresh runtime jar" $? 0
check "the hash is sha256 over 'sha256  path' lines in byte order (find | sort | sha256sum)" \
  '[ "$("$A/fixtures/arsenal-shaped/source-hash.sh" bridge)" = "$(cd "$A" && find lib/src/main lib/build.gradle build.gradle version.txt -type f | LC_ALL=C sort | xargs sha256sum | sha256sum | cut -d" " -f1)" ]'
check "a hash doesn't depend on where the checkout is" \
  '[ "$("$A/fixtures/arsenal-shaped/source-hash.sh" runtime)" = "$(cp -a "$A" "$W/elsewhere" && "$W/elsewhere/fixtures/arsenal-shaped/source-hash.sh" runtime)" ]'
rm -rf "$W/elsewhere"
# File times play no part: touching every source after the build still passes.
find "$A/lib" -type f -exec touch -d '+1 hour' {} +
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "sources touched after the build, same content" $? 0

# --- an edited source is refused, even when its time says it's older than the jar
cp "$A/lib/src/main/java/b/A.java" "$W/A.java.orig"
echo 'class A { int x; }' >"$A/lib/src/main/java/b/A.java"
touch -d '2001-01-01' "$A/lib/src/main/java/b/A.java"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "edited source (backdated)" $? 1
check "  the message says how to rebuild" 'grep -q "REBUILD-HINT" "$W/log"'
cp "$W/A.java.orig" "$A/lib/src/main/java/b/A.java"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "edit undone" $? 0
echo 'x' >>"$A/runtime/src/devOnly/java/Hook.java"
fresh "$A" "$A/m2/runtime.jar" runtime; expect_rc "edited dev-only runtime source" $? 1
stamp "$A" runtime "$A/m2/runtime.jar"

# --- a change that only deletes a source is refused; so are an added and a renamed one
rm "$A/lib/src/main/java/b/Gone.java"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "deleted-only source" $? 1
stamp "$A" bridge "$A/m2/bridge.jar"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "rebuilt after the delete" $? 0
echo 'class New {}' >"$A/lib/src/main/java/b/New.java"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "added source" $? 1
stamp "$A" bridge "$A/m2/bridge.jar"
mv "$A/lib/src/main/java/b/New.java" "$A/lib/src/main/java/b/Renamed.java"
fresh "$A" "$A/m2/bridge.jar" bridge; expect_rc "renamed source" $? 1
stamp "$A" bridge "$A/m2/bridge.jar"

# --- a checkout under a folder named build: its sources still count
B=$W/build/home/build/co
checkout "$B"
stamp "$B" bridge "$B/m2/bridge.jar"
fresh "$B" "$B/m2/bridge.jar" bridge; expect_rc "checkout under build/: fresh" $? 0
echo 'class A { int y; }' >"$B/lib/src/main/java/b/A.java"
fresh "$B" "$B/m2/bridge.jar" bridge; expect_rc "checkout under build/: edited source" $? 1
stamp "$B" bridge "$B/m2/bridge.jar"
rm "$B/lib/src/main/java/b/Gone.java"
fresh "$B" "$B/m2/bridge.jar" bridge; expect_rc "checkout under build/: deleted-only source" $? 1

# --- worktrees sharing one Maven repository: another worktree's jar, published after this one's edits, is refused
M2=$W/shared-m2/dev/atakreactive
O=$W/other
checkout "$O"                                       # another worktree, on an older branch
echo 'class A { /* mine */ }' >"$A/lib/src/main/java/b/A.java"; echo 'class R { /* mine */ }' >"$A/runtime/src/main/java/r/R.java"
stamp "$A" bridge "$M2/takx-bridge/$V/takx-bridge-$V.jar"; stamp "$A" runtime "$M2/takx-runtime/$V/takx-runtime-$V.jar"
stamp "$A" runtime "$M2/takx-runtime-dev/$V/takx-runtime-dev-$V.jar"   # the dev runtime the fixture's dev jar bundles (#309)
fresh "$A" "$M2/takx-bridge/$V/takx-bridge-$V.jar" bridge; expect_rc "shared repo: this worktree's own publish" $? 0
touch -d '-1 hour' "$A/lib/src/main/java/b/A.java" "$A/runtime/src/main/java/r/R.java"
stamp "$O" bridge "$M2/takx-bridge/$V/takx-bridge-$V.jar"; stamp "$O" runtime "$M2/takx-runtime/$V/takx-runtime-$V.jar"
check "  (the other worktree's jar is newer than this one's sources)" '[ "$M2/takx-bridge/$V/takx-bridge-$V.jar" -nt "$A/lib/src/main/java/b/A.java" ]'
fresh "$A" "$M2/takx-bridge/$V/takx-bridge-$V.jar" bridge; expect_rc "shared repo: another worktree's bridge" $? 1
fresh "$A" "$M2/takx-runtime/$V/takx-runtime-$V.jar" runtime; expect_rc "shared repo: another worktree's runtime" $? 1
# ... and through build.sh, which must stop before building anything (no npm, no Gradle). The Gradle plugin there is
# this worktree's, so the bridge is what it refuses.
GP=$M2/takx-gradle-plugin/$V/takx-gradle-plugin-$V.jar
MARKER=$M2/takx-reactive/dev.atakreactive.takx-reactive.gradle.plugin/$V/dev.atakreactive.takx-reactive.gradle.plugin-$V.pom
stamp "$A" gradle-plugin "$GP"; mkdir -p "$(dirname "$MARKER")"; echo '<project/>' >"$MARKER"
(cd "$A" && MAVEN_REPO_LOCAL="$W/shared-m2" PATH="$W/nobin:$PATH" timeout 60 fixtures/arsenal-shaped/build.sh) >"$W/log" 2>&1
expect_rc "build.sh MAVEN_REPO_LOCAL=<shared repo with another worktree's jars>" $? 1
check "  says to publish again" 'grep -q "publish again" "$W/log" && ! grep -q "web app (npm)" "$W/log"'

# ... and a stale dev runtime alone (#309: build.sh also builds the fixture's dev jar, which bundles it)
stamp "$A" bridge "$M2/takx-bridge/$V/takx-bridge-$V.jar"; stamp "$A" runtime "$M2/takx-runtime/$V/takx-runtime-$V.jar"
stamp "$O" runtime "$M2/takx-runtime-dev/$V/takx-runtime-dev-$V.jar"
(cd "$A" && MAVEN_REPO_LOCAL="$W/shared-m2" PATH="$W/nobin:$PATH" timeout 60 fixtures/arsenal-shaped/build.sh) >"$W/log" 2>&1
expect_rc "build.sh MAVEN_REPO_LOCAL=<repo with another worktree's dev runtime>" $? 1
check "  names the dev runtime, says to publish again, builds nothing" \
  'grep -q "takx-runtime-dev" "$W/log" && grep -q "publish again" "$W/log" && ! grep -q "web app (npm)" "$W/log"'

# --- the Gradle plugin (#266): the fixture is built with it, so a stale one is refused like the bridge and runtime
stamp "$A" bridge "$M2/takx-bridge/$V/takx-bridge-$V.jar"; stamp "$A" runtime "$M2/takx-runtime/$V/takx-runtime-$V.jar"
stamp "$A" runtime "$M2/takx-runtime-dev/$V/takx-runtime-dev-$V.jar"
fresh "$A" "$GP" gradle-plugin; expect_rc "shared repo: this worktree's Gradle plugin" $? 0
echo 'class G { /* edited */ }' >"$A/gradle-plugin/src/main/java/g/G.java"
fresh "$A" "$GP" gradle-plugin; expect_rc "Gradle plugin jar older than a gradle-plugin/ edit" $? 1
(cd "$A" && MAVEN_REPO_LOCAL="$W/shared-m2" PATH="$W/nobin:$PATH" timeout 60 fixtures/arsenal-shaped/build.sh) >"$W/log" 2>&1
expect_rc "build.sh MAVEN_REPO_LOCAL=<repo with a stale Gradle plugin>" $? 1
check "  names the Gradle plugin, says to publish again, builds nothing" \
  'grep -q "takx-gradle-plugin" "$W/log" && grep -q "publish again" "$W/log" && ! grep -q "web app (npm)" "$W/log"'
stamp "$A" gradle-plugin "$GP"
rm "$MARKER"
(cd "$A" && MAVEN_REPO_LOCAL="$W/shared-m2" PATH="$W/nobin:$PATH" timeout 60 fixtures/arsenal-shaped/build.sh) >"$W/log" 2>&1
expect_rc "build.sh MAVEN_REPO_LOCAL=<repo without the Gradle plugin's marker>" $? 1
check "  says to publish first, builds nothing" 'grep -q "publishToMavenLocal at the repo root first" "$W/log" && ! grep -q "web app (npm)" "$W/log"'

# --- run.sh --no-build refuses a stale JavaFX host or fixture jar, or a fixture release jar, before starting a session
# (#309: the session installs the host and the fixture's dev jar, which bundles the runtime with the test hook)
HJ=$A/javafx-host/build/libs/plugin.takx-reactive-javafx-1.0.0.jar
FJ=$A/fixtures/arsenal-shaped/plugin/build/dev-libs/plugin.arsenal-shaped-fixture-0.1.0.jar
echo 'class H { /* other */ }' >"$O/javafx-host/src/main/java/h/H.java"
stamp "$O" host "$HJ"; STAMP_BUILD=dev stamp "$A" fixture "$FJ"
(cd "$A" && timeout 60 fixtures/arsenal-shaped/e2e/run.sh --no-build) >"$W/log" 2>&1
expect_rc "run.sh --no-build: JavaFX host jar from another checkout" $? 1
check "  says to rebuild the host, starts no session" 'grep -q "javafx-host:jar" "$W/log" && ! grep -q "must not start" "$W/log"'
stamp "$A" host "$HJ"
# The example's dev jar (#309): one built before an edit of its own sources, or of the runtime it bundles, is refused.
EJ=$A/example/build/libs/plugin.takx-reactive-example-$V-dev.jar
mkdir -p "$A/example/src/main/java"; echo 'class E {}' >"$A/example/src/main/java/E.java"
stamp "$A" example "$EJ"
echo 'class E { /* edited after the example was built */ }' >"$A/example/src/main/java/E.java"
(cd "$A" && timeout 60 fixtures/arsenal-shaped/e2e/run.sh --no-build) >"$W/log" 2>&1
expect_rc "run.sh --no-build: example jar older than an example edit" $? 1
check "  says to rebuild the example, starts no session" 'grep -q ":example:jar :example:devJar" "$W/log" && ! grep -q "must not start" "$W/log"'
stamp "$A" example "$EJ"
check "  the example set covers the runtime it bundles" \
  '[ "$("$A/fixtures/arsenal-shaped/source-hash.sh" --paths example | grep -cx "runtime/src/main")" = 1 ]'
STAMP_BUILD=release stamp "$A" fixture "$FJ"
(cd "$A" && timeout 60 fixtures/arsenal-shaped/e2e/run.sh --no-build) >"$W/log" 2>&1
expect_rc "run.sh --no-build: the fixture's release jar where the dev jar belongs" $? 1
check "  says it is not a dev jar, starts no session" 'grep -q "not a dev jar" "$W/log" && ! grep -q "must not start" "$W/log"'
STAMP_BUILD=dev stamp "$A" fixture "$FJ"
echo 'more app' >>"$A/fixtures/arsenal-shaped/web/src/main.ts"
(cd "$A" && timeout 60 fixtures/arsenal-shaped/e2e/run.sh --no-build) >"$W/log" 2>&1
expect_rc "run.sh --no-build: fixture jar older than a web edit" $? 1
check "  says to run build.sh, starts no session" 'grep -q "arsenal-shaped/build.sh" "$W/log" && ! grep -q "must not start" "$W/log"'
echo 'class Lib {}' >"$A/lib/src/main/java/b/Lib.java"; stamp "$A" fixture "$FJ"
fresh "$A" "$FJ" fixture; expect_rc "fixture jar after rebuilding" $? 0
rm "$A/lib/src/main/java/b/Lib.java"
fresh "$A" "$FJ" fixture; expect_rc "fixture jar: a bridge source deleted (the bridge is merged in)" $? 1
echo 'class Lib {}' >"$A/lib/src/main/java/b/Lib.java"
echo 'class G { /* again */ }' >"$A/gradle-plugin/src/main/java/g/G.java"
fresh "$A" "$FJ" fixture; expect_rc "fixture jar: a Gradle plugin source edited (it builds the jar)" $? 1

# --- jars that can't be checked
fresh "$A" "$W/none.jar" bridge; expect_rc "no such jar" $? 5
stamp "$A" bridge "$W/plain.jar" plain
fresh "$A" "$W/plain.jar" bridge; expect_rc "a jar without the stamp (built before #209)" $? 1
stamp "$A" bridge "$W/b.jar"
fresh "$A" "$W/b.jar" runtime; expect_rc "a jar stamped over another set's sources" $? 1
check "  names both lists" 'grep -q "stamped over other sources" "$W/log"'
echo 'not a zip' >"$W/junk.jar"
fresh "$A" "$W/junk.jar" bridge; expect_rc "not a jar" $? 1

echo "$PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
