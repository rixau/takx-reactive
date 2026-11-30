#!/usr/bin/env bash
# Tests for the license wiring (#100): scripts/check-license.sh, the Gradle publish guard, the POM license, the npm
# hooks (scripts/license-pack.mjs) and scripts/set-license.sh. Part one runs on this checkout as it is (PENDING);
# part two switches a temporary copy to a real id with a fixture LICENSE, to show that the owner's change (#109) is
# scripts/set-license.sh plus the LICENSE text, and that the POMs, both npm pack manifests, the jars and the gate agree.
#
#   scripts/test-check-license.sh            # needs Java and Node; the jar checks run when the TAKX jars are found
#
# Nothing is published: remote publish tasks are only planned (gradle -m) against a scratch file repository, and npm
# publish is only ever run with --dry-run. The fixture LICENSE is not a license text.
set -uo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
FIXTURE_ID=MIT   # any id from takxLicenses; this does not choose the release's license
FAILS=0
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1"; FAILS=$((FAILS + 1)); }
expect() { local what=$1; shift; if "$@" >/dev/null 2>&1; then ok "$what"; else bad "$what"; fi; }

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
# Adds a file repository, so publish tasks other than Maven local exist (the build itself has none yet).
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

pom_license() { sed -n '/<license>/,/<\/license>/p' "$1" | sed -n "s:.*<$2>\(.*\)</$2>.*:\1:p"; }
# npm pack --json prints lifecycle script output (the SDK's build) on stdout before the JSON array.
pack_json() { (cd "$1" && npm pack --dry-run --json "${@:2}" 2>/dev/null) | sed -n '/^\[$/,$p'; }

# ---- Part one: this checkout ------------------------------------------------------------------------------------
VALUE=$(tr -d '[:space:]' < "$ROOT/license.txt")
echo "== this checkout (license.txt: $VALUE)"
if [ "$VALUE" = PENDING ]; then
  out=$("$ROOT/scripts/check-license.sh" 2>&1); rc=$?
  [ $rc -ne 0 ] && grep -q 'license.txt is PENDING' <<<"$out" && ok "gate (strict) refuses while PENDING (exit $rc)" \
    || bad "gate (strict) did not refuse while PENDING: exit $rc"
  out=$("$ROOT/scripts/check-license.sh" --warn 2>&1); rc=$?
  [ $rc -eq 0 ] && grep -q 'license.txt is PENDING' <<<"$out" && ok "gate --warn prints the problem and exits 0" \
    || bad "gate --warn: exit $rc"
  for p in takxBridge:lib takxRuntime:runtime takxRuntimeDev:runtime; do
    pom=$ROOT/${p#*:}/build/publications/${p%%:*}/pom-default.xml
    [ "$(pom_license "$pom" name)" = 'PENDING: license not chosen yet' ] && ok "${p%%:*} POM keeps the placeholder" \
      || bad "${p%%:*} POM license: $(pom_license "$pom" name)"
  done
  out=$(cd "$ROOT" && plan -I "$TMP/scratch-repo.gradle" "${REMOTE_TASKS[@]}" 2>&1); rc=$?
  [ $rc -ne 0 ] && grep -q 'Refusing to publish' <<<"$out" && ok "Gradle refuses publishing to a remote repository while PENDING" \
    || bad "Gradle remote publish while PENDING: exit $rc"
  [ ! -e "$TMP/repo" ] && ok "nothing reached the scratch repository" || bad "the scratch repository was written"
  out=$(cd "$ROOT" && plan publishToMavenLocal 2>&1); rc=$?
  [ $rc -eq 0 ] && ok "publishToMavenLocal is still allowed while PENDING" || bad "publishToMavenLocal refused: $out"
  for d in sdk cli; do
    out=$(cd "$ROOT/$d" && npm publish --dry-run 2>&1); rc=$?
    [ $rc -ne 0 ] && grep -q 'refusing to publish' <<<"$out" && ok "$d: npm publish refused while PENDING (prepublishOnly)" \
      || bad "$d: npm publish --dry-run was not refused: exit $rc"
  done
  out=$(cd "$ROOT/cli" && npm pack --dry-run --json 2>&1); rc=$?
  [ $rc -eq 0 ] && grep -q 'packed without a LICENSE' <<<"$out" && ok "cli: npm pack still works while PENDING, with a notice" \
    || bad "cli: npm pack while PENDING: exit $rc"
else
  echo "(license.txt is not PENDING: the PENDING checks are skipped; part two still runs)"
fi

# ---- Part two: a copy switched to a real id -----------------------------------------------------------------------
echo "== temporary copy switched to $FIXTURE_ID"
COPY=$TMP/copy
mkdir -p "$COPY"
(cd "$ROOT" && git ls-files -co --exclude-standard -z | tar --null -T - -cf - | tar -xf - -C "$COPY")
[ -d "$ROOT/takx" ] && cp -r "$ROOT/takx" "$COPY/takx"   # the gitignored TAKX jars, if the checkout has them
for d in sdk cli; do [ -d "$ROOT/$d/node_modules" ] && ln -s "$ROOT/$d/node_modules" "$COPY/$d/node_modules"; done
rm -f "$COPY/LICENSE"

# A real id without LICENSE text fails the build and the gate; so does an id Gradle doesn't know.
"$COPY/scripts/set-license.sh" "$FIXTURE_ID" >/dev/null
out=$(cd "$COPY" && ./gradlew -q generatePomFileForTakxBridgePublication 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q 'there is no LICENSE file' <<<"$out" && ok "a real id without LICENSE fails the build" || bad "no LICENSE: build exit $rc"
out=$(cd "$COPY" && scripts/check-license.sh 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q 'no LICENSE file' <<<"$out" && ok "gate fails without LICENSE" || bad "gate without LICENSE: exit $rc"
printf 'Fixture LICENSE for scripts/test-check-license.sh. Not a license text.\n' > "$COPY/LICENSE"
printf 'Not-A-Known-Id\n' > "$COPY/license.txt"
out=$(cd "$COPY" && ./gradlew -q generatePomFileForTakxBridgePublication 2>&1); rc=$?
[ $rc -ne 0 ] && grep -q "neither PENDING nor a known SPDX id" <<<"$out" && ok "an unknown id fails the build" || bad "unknown id: build exit $rc"
expect "set-license.sh rejects an unknown id" bash -c "! '$COPY/scripts/set-license.sh' Not-A-Known-Id"

# The owner's change: one command plus the LICENSE text.
"$COPY/scripts/set-license.sh" "$FIXTURE_ID" >/dev/null
out=$(cd "$COPY" && ./gradlew -q generatePomFileForTakxBridgePublication generatePomFileForTakxRuntimePublication \
  generatePomFileForTakxRuntimeDevPublication 2>&1) || bad "POM generation failed: $out"
for p in takxBridge:lib takxRuntime:runtime takxRuntimeDev:runtime; do
  pom=$COPY/${p#*:}/build/publications/${p%%:*}/pom-default.xml
  [ "$(pom_license "$pom" name)" = "$FIXTURE_ID" ] && [ "$(pom_license "$pom" url)" = https://opensource.org/license/mit ] &&
    ok "${p%%:*} POM: <license> $FIXTURE_ID with its URL" || bad "${p%%:*} POM license: $(pom_license "$pom" name) $(pom_license "$pom" url)"
done
for d in sdk cli; do
  # With node_modules the real prepack runs (the SDK's builds dist/); without, only the LICENSE copy is run by hand.
  if [ -e "$COPY/$d/node_modules" ]; then json=$(pack_json "$COPY/$d")
  else (cd "$COPY/$d" && node ../scripts/license-pack.mjs prepack); json=$(pack_json "$COPY/$d" --ignore-scripts); fi
  lic=$(node -p "require('$COPY/$d/package.json').license")
  if [ "$lic" = "$FIXTURE_ID" ] && node -e 'const j=JSON.parse(process.argv[1]); process.exit(j[0].files.some(f=>f.path==="LICENSE")?0:1)' "$json"; then
    ok "$d: npm pack --dry-run has \"license\": $FIXTURE_ID and LICENSE"
  else
    bad "$d: npm pack manifest: license $lic, files $(node -e 'console.log(JSON.parse(process.argv[1])[0].files.map(f=>f.path).join(" "))' "$json" 2>/dev/null)"
  fi
  out=$(cd "$COPY/$d" && node ../scripts/license-pack.mjs publish 2>&1) && ok "$d: prepublishOnly lets a real license through" || bad "$d: prepublishOnly: $out"
done
out=$(cd "$COPY" && plan -I "$TMP/scratch-repo.gradle" "${REMOTE_TASKS[@]}" 2>&1) \
  && ok "Gradle plans the remote publish once the license is real" || bad "remote publish still refused: $(tail -5 <<<"$out")"

# The jars carry META-INF/LICENSE (needs the TAKX jars to compile).
if (cd "$COPY" && ./gradlew -q :lib:jar :runtime:jar :runtime:devJar >"$TMP/jars.log" 2>&1); then
  for jar in "$COPY"/lib/build/libs/takx-bridge-*.jar "$COPY"/runtime/build/libs/plugin.takx-reactive-runtime-*.jar; do
    unzip -p "$jar" META-INF/LICENSE 2>/dev/null | cmp -s - "$COPY/LICENSE" && ok "$(basename "$jar"): META-INF/LICENSE" \
      || bad "$(basename "$jar"): no META-INF/LICENSE"
  done
elif grep -qE 'not found. Looked in|does not point at a file' "$TMP/jars.log"; then
  echo "skip jar META-INF/LICENSE checks: the TAKX jars aren't available here"
else
  bad "building the jars failed: $(tail -5 "$TMP/jars.log")"
fi

out=$(cd "$COPY" && scripts/check-license.sh 2>&1); rc=$?
[ $rc -eq 0 ] && ok "gate (strict) passes once everything says $FIXTURE_ID" || bad "gate with $FIXTURE_ID: exit $rc: $out"

# Drift: package.json differing from license.txt fails the gate and the npm hooks.
node -e "const f='$COPY/cli/package.json',j=require(f);j.license='Apache-2.0';require('fs').writeFileSync(f,JSON.stringify(j,null,2)+'\n')"
out=$(cd "$COPY" && scripts/check-license.sh --warn 2>&1); rc=$?
[ $rc -eq 0 ] && grep -q 'cli/package.json says "license": "Apache-2.0"' <<<"$out" && ok "gate reports package.json drift (--warn exits 0)" \
  || bad "drift --warn: exit $rc"
expect "gate (strict) fails on package.json drift" bash -c "! (cd '$COPY' && scripts/check-license.sh)"
expect "npm prepack fails on package.json drift" bash -c "! (cd '$COPY/cli' && node ../scripts/license-pack.mjs prepack)"

echo
[ $FAILS -eq 0 ] && { echo "all license checks passed"; exit 0; }
echo "$FAILS license check(s) failed"; exit 1
