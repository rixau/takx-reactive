#!/usr/bin/env bash
# Tests for the licence wiring (#100, per component since #109: #109): scripts/check-license.sh,
# the Gradle publish guard, the POM licence, the npm hooks (scripts/license-pack.mjs) and scripts/set-license.sh.
#   Part one: this checkout as it is (java=GPL-3.0-only, sdk=MIT, cli=MIT).
#   Part two: a temporary copy switched to PENDING, to show every publishing path still refuses then.
#   Part three: a temporary copy with wrong or missing licence texts, unknown ids and drift, each of which the gate
#   and the hooks must catch, and a switch of one component to another id.
#
#   scripts/test-check-license.sh            # needs Java and Node; the jar checks run when the TAKX jars are found
#
# Nothing is published: remote publish tasks are only planned (gradle -m) against a scratch file repository, and the
# npm publishes that aren't --dry-run point at a registry on 127.0.0.1:9 that refuses connections.
set -uo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
FAILS=0
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1"; FAILS=$((FAILS + 1)); }
expect() { local what=$1; shift; if "$@" >/dev/null 2>&1; then ok "$what"; else bad "$what"; fi; }

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
# Adds a file repository, so publish tasks other than Maven local exist (the build itself has none).
cat > "$TMP/scratch-repo.gradle" <<GRADLE
allprojects {
  plugins.withId('maven-publish') {
    publishing { repositories { maven { name = 'scratch'; url = uri('$TMP/repo') } } }
  }
}
GRADLE
# `gradle -m` only plans, but planning resolves the compile classpath, so it needs files where the TAKX jars go.
# Empty stand-ins let it plan on machines (and fork CI) without them; nothing is compiled or run.
: > "$TMP/stand-in.jar"
plan() { TAKX_PLATFORM_JAR=$TMP/stand-in.jar TAKX_KERNEL_ENGINE_JAR=$TMP/stand-in.jar TAKX_KERNEL_SHARED_JAR=$TMP/stand-in.jar \
  ./gradlew -m "$@"; }
REMOTE_TASKS=(:lib:publishTakxBridgePublicationToScratchRepository :runtime:publishTakxRuntimePublicationToScratchRepository
              :runtime:publishTakxRuntimeDevPublicationToScratchRepository)
POMS=(takxBridge:lib takxRuntime:runtime takxRuntimeDev:runtime)
GEN_POMS=(generatePomFileForTakxBridgePublication generatePomFileForTakxRuntimePublication generatePomFileForTakxRuntimeDevPublication)
# The Gradle plugin and its marker (#262, in the Central bundle since #268) carry the CLI's licence (cli=).
PLUGIN_POMS=(pluginMaven:gradle-plugin takxReactivePluginMarkerMaven:gradle-plugin)
PLUGIN_REMOTE_TASKS=(:gradle-plugin:publishPluginMavenPublicationToScratchRepository
                     :gradle-plugin:publishTakxReactivePluginMarkerMavenPublicationToScratchRepository)

pom_license() { sed -n '/<license>/,/<\/license>/p' "$1" | sed -n "s:.*<$2>\(.*\)</$2>.*:\1:p"; }
value() { sed -n "s/^$2=//p" "$1/license.txt"; }
# A copy of the checkout (tracked and untracked files, the TAKX jars if any, node_modules linked).
copy() {
  local c=$TMP/$1
  mkdir -p "$c"
  (cd "$ROOT" && git ls-files -co --exclude-standard -z | tar --null -T - -cf - | tar -xf - -C "$c")
  [ -d "$ROOT/takx" ] && cp -r "$ROOT/takx" "$c/takx"   # the gitignored TAKX jars, if the checkout has them
  for d in sdk cli; do [ -d "$ROOT/$d/node_modules" ] && ln -s "$ROOT/$d/node_modules" "$c/$d/node_modules"; done
  echo "$c"
}
# The packed tarball of <dir> (prepack's checks run; the SDK isn't rebuilt), extracted under $TMP/packed/<name>.
packed() { # <dir> <name>
  local out=$TMP/packed/$2 tgz
  rm -rf "$out"; mkdir -p "$out"
  (cd "$1" && node ../scripts/license-pack.mjs prepack >/dev/null 2>&1) || return 1
  tgz=$(cd "$1" && npm pack --ignore-scripts --pack-destination "$out" 2>/dev/null | tail -1) && [ -f "$out/$tgz" ] || return 1
  tar -xzf "$out/$tgz" -C "$out" && echo "$out/package"
}

# ---- Part one: this checkout --------------------------------------------------------------------------------------
echo "== this checkout (java=$(value "$ROOT" java), sdk=$(value "$ROOT" sdk), cli=$(value "$ROOT" cli))"
[ "$(value "$ROOT" java)" = GPL-3.0-only ] && [ "$(value "$ROOT" sdk)" = MIT ] && [ "$(value "$ROOT" cli)" = MIT ] \
  && ok "license.txt: java=GPL-3.0-only, sdk=MIT, cli=MIT (#109)" || bad "license.txt isn't the owner's #109 choice"
out=$("$ROOT/scripts/check-license.sh" 2>&1); rc=$?
[ $rc -eq 0 ] && ok "gate (strict) passes" || bad "gate (strict): exit $rc: $out"
for p in "${POMS[@]}"; do
  pom=$ROOT/${p#*:}/build/publications/${p%%:*}/pom-default.xml
  [ "$(pom_license "$pom" name)" = GPL-3.0-only ] && [ "$(pom_license "$pom" url)" = https://www.gnu.org/licenses/gpl-3.0.txt ] &&
    ok "${p%%:*} POM: <license> GPL-3.0-only with its URL" || bad "${p%%:*} POM license: $(pom_license "$pom" name) $(pom_license "$pom" url)"
done
for p in "${PLUGIN_POMS[@]}"; do
  pom=$ROOT/${p#*:}/build/publications/${p%%:*}/pom-default.xml
  [ "$(pom_license "$pom" name)" = MIT ] && [ "$(pom_license "$pom" url)" = https://opensource.org/license/mit ] &&
    ok "${p%%:*} POM (the Gradle plugin): <license> MIT (cli=) with its URL" || bad "${p%%:*} POM license: $(pom_license "$pom" name) $(pom_license "$pom" url)"
done
out=$(cd "$ROOT" && plan -I "$TMP/scratch-repo.gradle" "${REMOTE_TASKS[@]}" "${PLUGIN_REMOTE_TASKS[@]}" 2>&1) \
  && ok "Gradle plans the remote publish (the licence is real)" || bad "remote publish refused: $(tail -5 <<<"$out")"
[ ! -e "$TMP/repo" ] && ok "nothing reached the scratch repository (planned only)" || bad "the scratch repository was written"
for d in sdk cli; do
  if pkg=$(packed "$ROOT/$d" "$d"); then
    [ "$(node -p "require('$pkg/package.json').license")" = MIT ] && node -e "process.exit('private' in require('$pkg/package.json') ? 1 : 0)" \
      && ok "$d: the tarball's package.json says MIT and isn't private" || bad "$d: the tarball's package.json: $(cat "$pkg/package.json" | head -5)"
    node "$ROOT/scripts/license-pack.mjs" text MIT "$pkg/LICENSE" && grep -qx 'Copyright (c) 2026 takx-reactive contributors' "$pkg/LICENSE" \
      && ok "$d: the tarball's LICENSE is the MIT text, takx-reactive contributors" || bad "$d: the tarball's LICENSE isn't $d/LICENSE's MIT text"
  else
    bad "$d: npm pack failed"
  fi
  out=$(cd "$ROOT/$d" && node ../scripts/license-pack.mjs publish 2>&1) && ok "$d: prepublishOnly lets MIT through" || bad "$d: prepublishOnly: $out"
done
cp "$ROOT/license.txt" "$TMP/license.before"
for args in 'java FOO' 'sdk pending' 'cli MIT|Apache' 'sdk MIT OR Apache-2.0' 'npm MIT' 'MIT'; do
  read -r c id <<<"$args"
  expect "set-license.sh rejects '$args' and changes nothing" \
    bash -c '! "$0" "$1" "$2" && cmp -s "$3" "$4"' "$ROOT/scripts/set-license.sh" "$c" "$id" "$TMP/license.before" "$ROOT/license.txt"
done

# ---- Part two: a copy switched to PENDING -------------------------------------------------------------------------
echo "== temporary copy switched to PENDING"
C=$(copy pending)
for c in java sdk cli; do "$C/scripts/set-license.sh" "$c" PENDING >/dev/null || bad "set-license.sh $c PENDING failed"; done
for d in sdk cli; do
  [ "$(node -p "require('$C/$d/package.json').private")" = true ] && [ "$(node -p "require('$C/$d/package.json').license")" = PENDING ] \
    && ok "$d: set-license.sh $d PENDING sets \"license\": \"PENDING\" and \"private\": true" || bad "$d: not PENDING and private"
done
out=$(cd "$C" && scripts/check-license.sh 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q 'license.txt says sdk=PENDING' <<<"$out" && grep -q 'license.txt says java=PENDING' <<<"$out" \
  && ok "gate (strict) refuses while PENDING (exit $rc)" || bad "gate (strict) did not refuse while PENDING: exit $rc"
out=$(cd "$C" && scripts/check-license.sh --warn 2>&1); rc=$?
[ $rc -eq 0 ] && grep -q 'license.txt says cli=PENDING' <<<"$out" && ok "gate --warn prints the problem and exits 0" || bad "gate --warn: exit $rc"
for p in "${POMS[@]}"; do
  pom=$C/${p#*:}/build/publications/${p%%:*}/pom-default.xml
  [ "$(pom_license "$pom" name)" = 'PENDING: license not chosen yet' ] && ok "${p%%:*} POM keeps the placeholder" \
    || bad "${p%%:*} POM license: $(pom_license "$pom" name)"
done
for p in "${PLUGIN_POMS[@]}"; do
  pom=$C/${p#*:}/build/publications/${p%%:*}/pom-default.xml
  [ "$(pom_license "$pom" name)" = 'PENDING: license not chosen yet' ] && ok "${p%%:*} POM (the Gradle plugin) keeps the placeholder" \
    || bad "${p%%:*} POM license: $(pom_license "$pom" name)"
done
out=$(cd "$C" && plan -I "$TMP/scratch-repo.gradle" "${PLUGIN_REMOTE_TASKS[@]}" 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q 'Refusing to publish :gradle-plugin:' <<<"$out" && grep -q 'cli=PENDING' <<<"$out" \
  && ok "Gradle refuses publishing the Gradle plugin and its marker to a remote repository while cli=PENDING" \
  || bad "Gradle remote publish of the plugin while cli=PENDING: exit $rc"
out=$(cd "$C" && plan -I "$TMP/scratch-repo.gradle" "${REMOTE_TASKS[@]}" 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q 'Refusing to publish' <<<"$out" && ok "Gradle refuses publishing to a remote repository while java=PENDING" \
  || bad "Gradle remote publish while PENDING: exit $rc"
[ ! -e "$TMP/repo" ] && ok "nothing reached the scratch repository" || bad "the scratch repository was written"
out=$(cd "$C" && plan publishToMavenLocal 2>&1); rc=$?
[ $rc -eq 0 ] && ok "publishToMavenLocal is still allowed while java=PENDING" || bad "publishToMavenLocal refused: $out"
for d in sdk cli; do
  out=$(cd "$C/$d" && npm publish --dry-run 2>&1); rc=$?
  [ $rc -ne 0 ] && grep -q 'refusing to publish' <<<"$out" && ok "$d: npm publish refused while PENDING (prepublishOnly)" \
    || bad "$d: npm publish --dry-run was not refused: exit $rc"
done
# The hard guard: "private": true. npm and pnpm refuse it on paths that skip prepublishOnly (--ignore-scripts, a
# packed tarball). These run without --dry-run (npm's dry-run doesn't check "private"), so they point at a registry
# that refuses connections (port 9) with a fake token and a throw-away npmrc: if the guard failed, nothing could
# be published, and the missing EPRIVATE fails the test.
printf 'registry=http://127.0.0.1:9/\n//127.0.0.1:9/:_authToken=fake\n' > "$TMP/npmrc"
dead() { NPM_CONFIG_USERCONFIG=$TMP/npmrc NPM_CONFIG_REGISTRY=http://127.0.0.1:9/ "$@" --registry http://127.0.0.1:9/; }
for d in sdk cli; do
  out=$(cd "$C/$d" && dead npm publish --ignore-scripts 2>&1)
  grep -q EPRIVATE <<<"$out" && ok "$d: npm publish --ignore-scripts refused (EPRIVATE)" || bad "$d: npm publish --ignore-scripts: $(tail -3 <<<"$out")"
done
mkdir -p "$TMP/tgz"
if tgz=$(cd "$C/cli" && npm pack --ignore-scripts --pack-destination "$TMP/tgz" 2>/dev/null | tail -1) && [ -f "$TMP/tgz/$tgz" ]; then
  tar -xzOf "$TMP/tgz/$tgz" package/package.json | node -e 'let s="";process.stdin.on("data",c=>s+=c).on("end",()=>process.exit(JSON.parse(s).private===true?0:1))' \
    && ok "cli: the packed tarball carries \"private\": true" || bad "cli: the packed tarball isn't private"
  out=$(cd "$TMP/tgz" && dead npm publish "./$tgz" 2>&1)
  grep -q EPRIVATE <<<"$out" && ok "cli: npm publish of the packed tarball refused (EPRIVATE)" || bad "cli: tarball publish: $(tail -3 <<<"$out")"
else
  bad "cli: npm pack failed"
fi
# pnpm 9 into the temp dir (from the normal registry), so the publish itself only ever sees the dead one.
PNPM=
if npm install --prefix "$TMP/pnpm" --no-audit --no-fund --silent pnpm@9 >/dev/null 2>&1; then PNPM=$TMP/pnpm/node_modules/.bin/pnpm
elif command -v pnpm >/dev/null; then PNPM=$(command -v pnpm); fi
if [ -n "$PNPM" ]; then
  out=$(cd "$C/sdk" && dead "$PNPM" publish --no-git-checks --ignore-scripts 2>&1)
  grep -qE 'EPRIVATE|private' <<<"$out" && ! grep -q ECONNREFUSED <<<"$out" && ok "sdk: pnpm publish --ignore-scripts refused (private)" \
    || bad "sdk: pnpm publish --ignore-scripts: $(tail -3 <<<"$out")"
else
  echo "skip pnpm publish check: pnpm isn't available (none installed, and pnpm@9 could not be fetched)"
fi
out=$(cd "$C/cli" && node ../scripts/license-pack.mjs prepack 2>&1); rc=$?
[ $rc -eq 0 ] && grep -q "LICENSE isn't checked" <<<"$out" && ok "cli: npm pack still works while PENDING, with a notice" \
  || bad "cli: prepack while PENDING: exit $rc"
# Back to the owner's choice with set-license.sh: "private" goes, and the gate passes again.
"$C/scripts/set-license.sh" java GPL-3.0-only >/dev/null && "$C/scripts/set-license.sh" sdk MIT >/dev/null && "$C/scripts/set-license.sh" cli MIT >/dev/null
for d in sdk cli; do
  node -e "process.exit('private' in require('$C/$d/package.json') ? 1 : 0)" \
    && ok "$d: set-license.sh $d MIT removed \"private\"" || bad "$d: still private after set-license.sh $d MIT"
done
expect "license.txt is the checkout's again after set-license.sh" cmp -s "$C/license.txt" "$ROOT/license.txt"
out=$(cd "$C" && scripts/check-license.sh 2>&1); rc=$?
[ $rc -eq 0 ] && ok "gate (strict) passes again" || bad "gate after switching back: exit $rc: $(grep FAIL <<<"$out")"

# ---- Part three: wrong texts, unknown ids, drift, another id ------------------------------------------------------
echo "== temporary copy with mistakes"
C=$(copy mistakes)
gate_fails() { # <what> <message>
  local out rc; out=$(cd "$C" && scripts/check-license.sh 2>&1); rc=$?
  [ $rc -ne 0 ] && grep -qF -- "$2" <<<"$out" && ok "gate fails: $1" || bad "gate on $1: exit $rc: $(grep -m3 FAIL <<<"$out")"
}
# A real java= without the root LICENSE fails the build and the gate.
mv "$C/LICENSE" "$TMP/LICENSE.saved"
out=$(cd "$C" && ./gradlew -q generatePomFileForTakxBridgePublication 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q 'there is no LICENSE file' <<<"$out" && ok "java=GPL-3.0-only without LICENSE fails the build" || bad "no LICENSE: build exit $rc"
gate_fails "no root LICENSE" 'LICENSE is not the GPL-3.0-only text'
mv "$TMP/LICENSE.saved" "$C/LICENSE"
# The wrong text in the right place.
cp "$C/sdk/LICENSE" "$C/LICENSE"
gate_fails "the MIT text as the root LICENSE under java=GPL-3.0-only" 'LICENSE is not the GPL-3.0-only text'
cp "$ROOT/LICENSE" "$C/LICENSE"; cp "$ROOT/LICENSE" "$C/sdk/LICENSE"
gate_fails "the GPL text as sdk/LICENSE under sdk=MIT" 'sdk/LICENSE is not the MIT text'
expect "npm prepack refuses the GPL text as sdk/LICENSE" bash -c "! (cd '$C/sdk' && node ../scripts/license-pack.mjs prepack)"
expect "npm prepublishOnly refuses it too" bash -c "! (cd '$C/sdk' && node ../scripts/license-pack.mjs publish)"
sed 's/2026 takx-reactive contributors/<year> <copyright holders>/' "$ROOT/sdk/LICENSE" > "$C/sdk/LICENSE"
gate_fails "the MIT template's placeholder copyright" 'sdk/LICENSE has no "Copyright (c) <year> takx-reactive contributors" line'
cp "$ROOT/sdk/LICENSE" "$C/sdk/LICENSE"
rm "$C/cli/LICENSE"
gate_fails "no cli/LICENSE" 'cli/LICENSE is not the MIT text'
expect "npm prepack refuses a missing cli/LICENSE" bash -c "! (cd '$C/cli' && node ../scripts/license-pack.mjs prepack)"
cp "$ROOT/cli/LICENSE" "$C/cli/LICENSE"
# Unknown ids and a malformed license.txt.
cp "$C/license.txt" "$TMP/license.saved"
sed -i 's/^java=.*/java=Not-A-Known-Id/' "$C/license.txt"
out=$(cd "$C" && ./gradlew -q generatePomFileForTakxBridgePublication 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q "neither PENDING nor a known SPDX id" <<<"$out" && ok "an unknown java= id fails the build" || bad "unknown id: build exit $rc"
gate_fails "an unknown java= id" "java=Not-A-Known-Id: 'Not-A-Known-Id' is neither PENDING nor a known SPDX id"
cp "$TMP/license.saved" "$C/license.txt"; sed -i '/^java=/d' "$C/license.txt"
out=$(cd "$C" && ./gradlew -q generatePomFileForTakxBridgePublication 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q "exactly one java=" <<<"$out" && ok "no java= line fails the build" || bad "no java= line: build exit $rc"
gate_fails "no java= line" 'no java= line'
cp "$TMP/license.saved" "$C/license.txt"; echo 'npm=MIT' >> "$C/license.txt"
gate_fails "an unknown component" 'unknown component "npm"'
cp "$TMP/license.saved" "$C/license.txt"; echo 'sdk=Apache-2.0' >> "$C/license.txt"
gate_fails "a component set twice" 'sdk is set twice'
cp "$TMP/license.saved" "$C/license.txt"
for id in FOO pending; do
  sed -i "s/^cli=.*/cli=$id/" "$C/license.txt"
  node -e "const f='$C/cli/package.json',j=require(f);j.license='$id';require('fs').writeFileSync(f,JSON.stringify(j,null,2)+'\n')"
  expect "npm prepublishOnly refuses cli=$id" bash -c "! (cd '$C/cli' && node ../scripts/license-pack.mjs publish)"
  expect "gate refuses cli=$id" bash -c "! (cd '$C' && scripts/check-license.sh >/dev/null 2>&1)"
done
cp "$TMP/license.saved" "$C/license.txt"
"$C/scripts/set-license.sh" cli MIT >/dev/null
# Drift: package.json differing from license.txt fails the gate and the npm hooks.
node -e "const f='$C/cli/package.json',j=require(f);j.license='Apache-2.0';require('fs').writeFileSync(f,JSON.stringify(j,null,2)+'\n')"
out=$(cd "$C" && scripts/check-license.sh --warn 2>&1); rc=$?
[ $rc -eq 0 ] && grep -q 'cli/package.json says "license": "Apache-2.0", license.txt says cli=MIT' <<<"$out" \
  && ok "gate reports package.json drift (--warn exits 0)" || bad "drift --warn: exit $rc"
gate_fails "package.json drift" 'cli/package.json says "license": "Apache-2.0"'
expect "npm prepack fails on package.json drift" bash -c "! (cd '$C/cli' && node ../scripts/license-pack.mjs prepack)"
"$C/scripts/set-license.sh" cli MIT >/dev/null
# One component switched alone: set-license.sh java MIT plus the MIT text changes the POMs and nothing on npm.
"$C/scripts/set-license.sh" java MIT >/dev/null; cp "$C/sdk/LICENSE" "$C/LICENSE"
[ "$(value "$C" java)" = MIT ] && [ "$(value "$C" sdk)" = MIT ] && [ "$(value "$C" cli)" = MIT ] && cmp -s "$C/sdk/package.json" "$ROOT/sdk/package.json" \
  && ok "set-license.sh java MIT changes only the java= line" || bad "set-license.sh java MIT changed more: $(cat "$C/license.txt")"
out=$(cd "$C" && ./gradlew -q "${GEN_POMS[@]}" 2>&1) || bad "POM generation failed: $out"
for p in "${POMS[@]}"; do
  pom=$C/${p#*:}/build/publications/${p%%:*}/pom-default.xml
  [ "$(pom_license "$pom" name)" = MIT ] && [ "$(pom_license "$pom" url)" = https://opensource.org/license/mit ] &&
    ok "${p%%:*} POM follows java=: <license> MIT with its URL" || bad "${p%%:*} POM license: $(pom_license "$pom" name) $(pom_license "$pom" url)"
done
"$C/scripts/set-license.sh" java GPL-3.0-only >/dev/null; cp "$ROOT/LICENSE" "$C/LICENSE"

# The jars carry META-INF/LICENSE (needs the TAKX jars to compile).
if (cd "$C" && ./gradlew -q :lib:jar :lib:sourcesJar :lib:javadocJar :runtime:jar :runtime:devJar >"$TMP/jars.log" 2>&1); then
  for jar in "$C"/lib/build/libs/takx-bridge-*.jar "$C"/runtime/build/libs/plugin.takx-reactive-runtime-*.jar; do
    unzip -p "$jar" META-INF/LICENSE 2>/dev/null | cmp -s - "$ROOT/LICENSE" && ok "$(basename "$jar"): META-INF/LICENSE is the GPL text" \
      || bad "$(basename "$jar"): no META-INF/LICENSE"
  done
  # The runtime bundles no third-party code since #304 (OpenJFX and its notices are the JavaFX host's).
  for jar in "$C"/runtime/build/libs/plugin.takx-reactive-runtime-*.jar; do
    unzip -Z1 "$jar" | grep -qx META-INF/THIRD-PARTY-NOTICES && bad "$(basename "$jar"): has META-INF/THIRD-PARTY-NOTICES, but bundles no third-party code" \
      || ok "$(basename "$jar"): no third-party notices (nothing third-party bundled)"
  done
elif grep -qE 'not found. Looked in|does not point at a file' "$TMP/jars.log"; then
  echo "skip jar META-INF/LICENSE checks: the TAKX jars aren't available here"
else
  bad "building the jars failed: $(tail -5 "$TMP/jars.log")"
fi

echo
[ $FAILS -eq 0 ] && { echo "all license checks passed"; exit 0; }
echo "$FAILS license check(s) failed"; exit 1
