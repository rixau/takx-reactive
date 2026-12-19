#!/usr/bin/env bash
# Tests for scripts/publish-maven.sh and scripts/publish-npm.sh (#104). Nothing here reaches a real registry: the
# Maven bundle is a stand-in built with `jar`, signed with a throwaway key; Maven Central is a file:// directory; the
# Central Portal and the npm registry are a local fake (scripts/test/fake-registry.mjs) on 127.0.0.1. Every check that
# guards a publish is shown failing on a fixture with one thing wrong, and the real (--publish) paths are run against
# the fakes, so the upload, the status polling and the "same tarball" re-run logic are exercised too.
#
# Needs: a JDK (jar), gpg, python3, zip/unzip, curl, node/npm. No TAKX jar, no Gradle build, no network.
#
#   scripts/test/publish.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export CENTRAL_POLL_SECONDS=1
unset GITHUB_ACTIONS ACTIONS_ID_TOKEN_REQUEST_URL SIGNING_KEY SIGNING_PASSWORD SONATYPE_USERNAME SONATYPE_PASSWORD NODE_AUTH_TOKEN
# Anything that tries the internet fails fast instead of reaching a registry.
export https_proxy=http://127.0.0.1:9 HTTPS_PROXY=http://127.0.0.1:9 no_proxy=127.0.0.1,localhost NO_PROXY=127.0.0.1,localhost

V=$(tr -d '[:space:]' < "$REPO/version.txt")
# What the build publishes (#268, #311): `<kind> <groupId> <artifactId> <version> [<plugin artifactId>]`, the Gradle
# plugin and its marker included, and the JavaFX host (kind own-jar) at its own version.
COORDS=$("$REPO/scripts/publish-coords.sh")
PLUGIN=$(awk '$1 == "gradle-plugin" { print $3 }' <<< "$COORDS")
read -r _ MARKER_GROUP MARKER _ < <(awk '$1 == "marker"' <<< "$COORDS")
[ -n "$PLUGIN" ] && [ -n "$MARKER" ] || { echo "publish.test: publish-coords.sh lists no Gradle plugin and marker" >&2; exit 2; }
HV=$(tr -d '[:space:]' < "$REPO/javafx-host/version.txt")
grep -qx "own-jar dev.atakreactive takx-javafx $HV" <<< "$COORDS" \
  || { echo "publish.test: publish-coords.sh doesn't list the JavaFX host at javafx-host/version.txt" >&2; exit 2; }
COMMIT=0123456789abcdef0123456789abcdef01234567
WORK=$(mktemp -d)
FAKE_PID=''
trap '[ -n "$FAKE_PID" ] && kill "$FAKE_PID" 2>/dev/null; rm -rf "$WORK"' EXIT

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; [ -n "${2:-}" ] && sed 's/^/     | /' "$2" | tail -15; }
# expect <pass|fail> <name> <pattern or ''> <command...>: the command's exit and (when given) a line of its output.
expect() {
  local want=$1 name=$2 pattern=$3; shift 3
  local log="$WORK/last.log" code=0
  "$@" > "$log" 2>&1 || code=$?
  if { [ "$want" = pass ] && [ $code -eq 0 ]; } || { [ "$want" = fail ] && [ $code -ne 0 ]; }; then
    if [ -n "$pattern" ] && ! grep -qE -- "$pattern" "$log"; then bad "$name: no line matching /$pattern/" "$log"; return; fi
    ok "$name"
  else
    bad "$name: expected $want, exit $code" "$log"
  fi
}

# --------------------------------------------------------------------------------------------- Maven: the fixture

MVN="$REPO/scripts/publish-maven.sh"
STAGE="$WORK/staging"

# pom <groupId> <artifactId> <license name> <scm tag> [<packaging and dependencies XML>]: a POM as Gradle writes it.
pom() {
  cat <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$1</groupId>
  <artifactId>$2</artifactId>
  <version>${PV:-$V}</version>
  <name>$2</name>
  <description>fixture</description>
  <url>https://github.com/rixau/takx-reactive</url>
  <licenses><license><name>$3</name><url>https://example.invalid/license</url></license></licenses>
  <developers><developer><id>rixau</id></developer></developers>
  <scm>
    <connection>scm:git:https://github.com/rixau/takx-reactive.git</connection>
    <url>https://github.com/rixau/takx-reactive</url>
    <tag>$4</tag>
  </scm>${5:-}
</project>
EOF
}
# marker_deps <dependency lines...>: the marker's <packaging> and <dependencies>, one "<g>:<a>:<v>" per dependency.
marker_deps() {
  local dep
  printf '\n  <packaging>pom</packaging>\n  <dependencies>'
  for dep in "$@"; do
    IFS=: read -r g a v <<< "$dep"
    printf '<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version></dependency>' "$g" "$a" "$v"
  done
  printf '</dependencies>'
}

# deps_xml <dependency lines...>: a <dependencies> block, one "<g>:<a>:<v>[:<scope>]" per dependency.
deps_xml() {
  local dep g a v sc
  printf '\n  <dependencies>'
  for dep in "$@"; do
    IFS=: read -r g a v sc <<< "$dep"
    printf '<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version>%s</dependency>' "$g" "$a" "$v" "${sc:+<scope>$sc</scope>}"
  done
  printf '</dependencies>'
}
# The Gradle plugin's dependencies as Gradle writes them: its relocator's ASM (#303).
ASM_DEPS=(org.ow2.asm:asm:9.8:runtime org.ow2.asm:asm-commons:9.8:runtime)
# set_plugin_deps <dependency...>: rewrites the staged Gradle plugin POM's dependencies (none for none).
set_plugin_deps() {
  pom dev.atakreactive "$PLUGIN" MIT "$COMMIT" "$([ $# -gt 0 ] && deps_xml "$@")" > "$(plugin_dir)/$PLUGIN-$V.pom"
}

# make_bundle <dir> <license name> <scm tag>: what `stage` leaves, with stand-in jars: every jar artifact (the JavaFX
# host at its own version) and the Gradle plugin with a POM, jar, sources and javadoc (the plugin's POM depending on
# ASM), and the plugin marker as a POM depending on the plugin. $HOST_CONTENT varies the host jar's bytes.
make_bundle() {
  local dir=$1 license=$2 tag=$3 kind g a cv target d stamp PV
  rm -rf "$dir" "$dir.pubkey.asc"
  while read -r kind g a cv target; do
    PV=$cv
    d="$dir/${g//.//}/$a/$cv"; mkdir -p "$d" "$WORK/m"
    if [ "$kind" = marker ]; then
      pom "$g" "$a" "$license" "$tag" "$(marker_deps "dev.atakreactive:$target:$cv")" > "$d/$a-$cv.pom"
      continue
    fi
    stamp=release; [ "$a" = takx-runtime-dev ] && stamp=dev
    printf 'Manifest-Version: 1.0\nTAKX-Reactive-Build: %s\n' "$stamp" > "$WORK/m/MANIFEST.MF"
    rm -rf "$WORK/c"; mkdir -p "$WORK/c/dev"; echo "class $a" > "$WORK/c/dev/A.class"
    [ "$a" = takx-javafx ] && echo "${HOST_CONTENT:-host}" > "$WORK/c/dev/host.txt"
    jar cfm "$d/$a-$cv.jar" "$WORK/m/MANIFEST.MF" -C "$WORK/c" .
    jar cf "$d/$a-$cv-sources.jar" -C "$WORK/c" .
    jar cf "$d/$a-$cv-javadoc.jar" -C "$WORK/c" .
    if [ "$kind" = gradle-plugin ]; then pom "$g" "$a" "$license" "$tag" "$(deps_xml "${ASM_DEPS[@]}")" > "$d/$a-$cv.pom"
    else pom "$g" "$a" "$license" "$tag" > "$d/$a-$cv.pom"; fi
  done <<< "$COORDS"
}
signed_bundle() { make_bundle "$STAGE" "${1:-MIT}" "${2:-$COMMIT}" && "$MVN" sign --dir "$STAGE" --throwaway > /dev/null 2>&1; }
bridge_dir() { echo "$STAGE/dev/atakreactive/takx-bridge/$V"; }
host_dir() { echo "${1:-$STAGE}/dev/atakreactive/takx-javafx/$HV"; }
plugin_dir() { echo "$STAGE/dev/atakreactive/$PLUGIN/$V"; }
marker_dir() { echo "$STAGE/${MARKER_GROUP//.//}/$MARKER/$V"; }
marker_pom() { echo "$(marker_dir)/$MARKER-$V.pom"; }
# set_marker_deps <dependency...>: rewrites the staged marker POM's dependencies ("<g>:<a>:<v>" each; none for none).
set_marker_deps() {
  pom "$MARKER_GROUP" "$MARKER" MIT "$COMMIT" "$(marker_deps "$@")" > "$(marker_pom)"
}
# plugin_jar_with <path in the jar> <content> [<which jar: '' (the jar), sources, javadoc>]: the plugin's stand-in jar
# with one more entry.
plugin_jar_with() {
  local t; t=$(mktemp -d "$WORK/pj.XXXX"); mkdir -p "$t/$(dirname "$1")"; printf '%s\n' "$2" > "$t/$1"
  echo "class x" > "$t/A.class"
  jar cf "$(plugin_dir)/$PLUGIN-$V${3:+-$3}.jar" -C "$t" .
}

echo "# publish-maven.sh verify"
signed_bundle
expect pass "a complete signed bundle verifies (strict)" 'is ok \(strict\)' "$MVN" verify --dir "$STAGE" --strict --commit "$COMMIT"
expect pass "sign names the key it used" 'signing with key [0-9A-F]{16}' "$MVN" sign --dir "$STAGE" --throwaway

signed_bundle PENDING
expect pass "a PENDING license only warns without --strict" 'license is "PENDING' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"
expect fail "a PENDING license fails --strict" 'license is "PENDING' "$MVN" verify --dir "$STAGE" --strict --commit "$COMMIT"

signed_bundle MIT ffffffffffffffffffffffffffffffffffffffff
expect fail "another commit in <scm><tag> fails --strict" 'expected the commit' "$MVN" verify --dir "$STAGE" --strict --commit "$COMMIT"

signed_bundle; rm "$(bridge_dir)/takx-bridge-$V.jar.asc"
expect fail "a missing .asc fails" 'has no \.asc' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

signed_bundle; echo tampered >> "$(bridge_dir)/takx-bridge-$V.pom"
expect fail "a file changed after signing fails its signature" 'not a valid signature' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

signed_bundle; echo 0000 > "$(bridge_dir)/takx-bridge-$V.jar.sha1"
expect fail "a wrong checksum fails" 'sha1 doesn.t match' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

# #148: Central serves a .sha256 and .sha512 only when the bundle carries them, and consumers pin the runtime by sha256.
signed_bundle
missing=0
for f in $(find "$STAGE/dev" -type f ! -name '*.asc' ! -name '*.md5' ! -name '*.sha*'); do
  for sum in sha256 sha512; do
    [ "$(cat "$f.$sum" 2>/dev/null)" = "$(${sum}sum "$f" | cut -d' ' -f1)" ] || missing=$((missing + 1))
  done
done
[ "$(find "$STAGE/dev" -name '*.sha256' | wc -l)" -gt 0 ] && [ $missing = 0 ] \
  && ok "sign writes a .sha256 and a .sha512 (bare hex) beside every artifact file" \
  || bad "sign left $missing .sha256/.sha512 files missing or wrong"
signed_bundle; rm "$STAGE/dev/atakreactive/takx-runtime/$V/takx-runtime-$V.jar.sha256"
expect fail "a missing .sha256 fails" "takx-runtime-$V\.jar has no \.sha256" "$MVN" verify --dir "$STAGE" --commit "$COMMIT"
signed_bundle; sha256sum "$(bridge_dir)/takx-bridge-$V.pom" | cut -d' ' -f1 > "$STAGE/dev/atakreactive/takx-runtime/$V/takx-runtime-$V.jar.sha256"
expect fail "a wrong .sha256 fails" "takx-runtime-$V\.jar\.sha256 doesn.t match" "$MVN" verify --dir "$STAGE" --commit "$COMMIT"
signed_bundle; echo 0000 > "$(bridge_dir)/takx-bridge-$V-sources.jar.sha512"
expect fail "a wrong .sha512 fails" 'sources\.jar\.sha512 doesn.t match' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"
signed_bundle; rm "$(bridge_dir)/takx-bridge-$V.pom.sha512"
expect fail "a missing .sha512 fails" 'pom has no \.sha512' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

signed_bundle; rm "$(bridge_dir)/takx-bridge-$V-javadoc.jar"*
expect fail "a missing javadoc jar fails" 'javadoc\.jar is missing' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

signed_bundle; rm -r "$STAGE/dev/atakreactive/takx-runtime-dev"
expect fail "a missing artifact fails" 'staged artifacts are' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

signed_bundle; touch "$STAGE/dev/atakreactive/takx-bridge/maven-metadata-local.xml"
expect fail "a stray file in the bundle fails" 'unexpected file' "$MVN" verify --dir "$STAGE" --commit "$COMMIT"

make_bundle "$STAGE" MIT "$COMMIT"
sed -i 's|</scm>|</scm><dependencies><dependency><groupId>org.openjfx</groupId><artifactId>javafx-web</artifactId></dependency></dependencies>|' "$(bridge_dir)/takx-bridge-$V.pom"
expect fail "a POM with a dependency fails" 'declares dependencies \(org.openjfx:javafx-web\)' "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

make_bundle "$STAGE" MIT "$COMMIT"; sed -i 's|<description>fixture</description>||' "$(bridge_dir)/takx-bridge-$V.pom"
expect fail "a POM without a description fails" 'no <description>' "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

make_bundle "$STAGE" MIT "$COMMIT"; sed -i 's|<developers>.*</developers>||' "$(bridge_dir)/takx-bridge-$V.pom"
expect fail "a POM without a developer fails" 'no <developers>' "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

make_bundle "$STAGE" MIT "$COMMIT"; d="$STAGE/dev/atakreactive/takx-runtime/$V"
printf 'Manifest-Version: 1.0\nTAKX-Reactive-Build: dev\n' > "$WORK/m/MANIFEST.MF"; jar cfm "$d/takx-runtime-$V.jar" "$WORK/m/MANIFEST.MF" -C "$WORK/c" .
expect fail "a dev build staged as takx-runtime fails" 'must be a release build' "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

make_bundle "$STAGE" MIT "$COMMIT"; mkdir -p "$WORK/t/lib"; echo x > "$WORK/t/lib/platform-5.8.0.jar"
jar cf "$(bridge_dir)/takx-bridge-$V.jar" -C "$WORK/t" .
expect fail "a nested TAKX jar fails" 'bundles a TAKX jar' "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

echo "# publish-maven.sh verify: the JavaFX host at its own version (#311)"
signed_bundle
expect pass "a bundle with the JavaFX host at javafx-host/version.txt verifies (strict)" 'is ok \(strict\)' \
  "$MVN" verify --dir "$STAGE" --strict --commit "$COMMIT"
for f in "takx-javafx-$HV.pom" "takx-javafx-$HV.jar" "takx-javafx-$HV-sources.jar" "takx-javafx-$HV-javadoc.jar"; do
  f="$(host_dir)/$f"
  [ -s "$f" ] && [ -s "$f.asc" ] && [ -s "$f.sha256" ] || { bad "the staged host has no signed ${f##*/}"; f=''; break; }
done
[ -n "$f" ] && ok "... its POM, jar, sources and javadoc are signed and checksummed"
make_bundle "$STAGE" MIT "$COMMIT"; mv "$(host_dir)" "$STAGE/dev/atakreactive/takx-javafx/$V"
expect fail "the host staged at version.txt instead of its own version fails" "takx-javafx: no dev/atakreactive/takx-javafx/$HV/" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; sed -i "s|<version>$HV</version>|<version>$V</version>|" "$(host_dir)/takx-javafx-$HV.pom"
expect fail "a host POM at another version fails" "takx-javafx: POM <version> is \"$V\", expected \"$HV\"" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; rm "$(host_dir)/takx-javafx-$HV-sources.jar"
expect fail "a host without its sources jar fails" "takx-javafx: takx-javafx-$HV-sources.jar is missing" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

echo "# publish-maven.sh verify: the Gradle plugin and its marker (#268)"
signed_bundle
expect pass "the bundle carries the plugin and its marker and verifies (strict)" 'is ok \(strict\)' \
  "$MVN" verify --dir "$STAGE" --strict --commit "$COMMIT"
for f in "$(marker_pom)" "$(plugin_dir)/$PLUGIN-$V.jar" "$(plugin_dir)/$PLUGIN-$V-sources.jar" "$(plugin_dir)/$PLUGIN-$V-javadoc.jar"; do
  for x in asc md5 sha1 sha256 sha512; do [ -s "$f.$x" ] || { bad "sign left no ${f##*/}.$x"; f=''; break 2; }; done
done
[ -n "$f" ] && ok "sign covers the plugin's files and the marker POM (.asc, .md5, .sha1, .sha256, .sha512)"
signed_bundle; rm -r "$(marker_dir)"
expect fail "a missing marker fails" "staged artifacts are .*, the build publishes .*$MARKER" "$MVN" verify --dir "$STAGE" --commit "$COMMIT"
signed_bundle; rm -r "$(plugin_dir)"
expect fail "a missing plugin artifact fails" "$PLUGIN: no dev/atakreactive/$PLUGIN/$V/" "$MVN" verify --dir "$STAGE" --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_marker_deps "dev.atakreactive:takx-bridge:$V"
expect fail "a marker depending on another artifact fails" "exactly one dependency, dev.atakreactive:$PLUGIN:$V, but declares dev.atakreactive:takx-bridge:$V" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_marker_deps "dev.atakreactive:$PLUGIN:0.0.1"
expect fail "a marker depending on the plugin at another version fails" "but declares dev.atakreactive:$PLUGIN:0.0.1" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_marker_deps "org.example:$PLUGIN:$V"
expect fail "a marker depending on the plugin's name in another group fails" "but declares org.example:$PLUGIN:$V" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_marker_deps "dev.atakreactive:$PLUGIN:$V" "org.openjfx:javafx-web:21"
expect fail "a marker with an extra dependency fails" "but declares dev.atakreactive:$PLUGIN:$V, org.openjfx:javafx-web:21" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_marker_deps
expect fail "a marker without a dependency fails" 'exactly one dependency, .*, but declares none' \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_marker_deps "dev.atakreactive:$PLUGIN:$V"
sed -i 's|</version></dependency>|</version><scope>test</scope></dependency>|' "$(marker_pom)"
expect fail "a marker whose dependency is test-scoped fails" 'must be a plain jar dependency' "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; sed -i 's|<packaging>pom</packaging>|<packaging>jar</packaging>|' "$(marker_pom)"
expect fail "a marker POM with <packaging>jar fails" "$MARKER: a plugin marker's <packaging> must be pom, not \"jar\"" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; echo x > "$(marker_dir)/$MARKER-$V.jar"
expect fail "a marker with a jar fails (POM-only)" "a plugin marker is POM-only, but the bundle has $MARKER-$V.jar" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; sed -i 's|<description>fixture</description>||' "$(marker_pom)"
expect fail "a marker POM without a description fails" "$MARKER: POM has no <description>" "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; sed -i "s|<tag>$COMMIT</tag>|<tag>ffffffffffffffffffffffffffffffffffffffff</tag>|" "$(marker_pom)"
expect fail "a marker built from another commit fails --strict" "$MARKER: POM <scm><tag> is \"ffff" "$MVN" verify --dir "$STAGE" --unsigned --strict --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; plugin_jar_with lib/platform-5.8.0.jar x
expect fail "a plugin jar carrying a TAKX jar fails" "$PLUGIN: $PLUGIN-$V.jar bundles a TAKX jar \(lib/platform-5.8.0.jar\)" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; plugin_jar_with dev/atakreactive/takx/gradle/takx-jars-5.8.0.txt 'jar fake.jar'
expect fail "a plugin jar carrying the TAKX jar list fails" "$PLUGIN-$V.jar carries the TAKX jar list" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; plugin_jar_with jars.txt "$(printf 'takx-version 5.8.0\njar fake.jar')" sources
expect fail "a plugin sources jar carrying a renamed TAKX jar list fails" "$PLUGIN-$V-sources.jar carries a TAKX jar list \(jars.txt has a takx-version line\)" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; plugin_jar_with lib/some-library-1.0.jar x
expect fail "a plugin jar carrying any nested jar fails" "bundles a jar \(lib/some-library-1.0.jar\): the Gradle plugin carries none" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; plugin_jar_with javafx/scene/Node.class x
expect fail "a plugin jar carrying JavaFX fails" "$PLUGIN-$V.jar bundles JavaFX classes" "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_plugin_deps "${ASM_DEPS[@]}" dev.atakreactive:takx-bridge:"$V"
expect fail "a plugin POM with a dependency beside ASM fails" \
  "$PLUGIN: the Gradle plugin's POM must declare exactly org.ow2.asm:asm, org.ow2.asm:asm-commons, but declares org.ow2.asm:asm:9.8, org.ow2.asm:asm-commons:9.8, dev.atakreactive:takx-bridge:$V" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_plugin_deps
expect fail "a plugin POM without ASM fails" "$PLUGIN: the Gradle plugin's POM must declare exactly .*, but declares none" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_plugin_deps org.ow2.asm:asm:9.8 org.ow2.asm:asm-commons:'[9.0,10.0)'
expect fail "a plugin POM with an ASM version range fails" "$PLUGIN: the Gradle plugin's ASM dependencies must share one fixed version" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; set_plugin_deps org.ow2.asm:asm:9.8:test org.ow2.asm:asm-commons:9.8
expect fail "a plugin POM with a test-scoped ASM fails" "$PLUGIN: the Gradle plugin's ASM dependencies must be plain jar dependencies" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; sed -i 's|</scm>|</scm><dependencies><dependency><groupId>org.ow2.asm</groupId><artifactId>asm</artifactId><version>9.8</version></dependency></dependencies>|' "$(bridge_dir)/takx-bridge-$V.pom"
expect fail "ASM is allowed in the Gradle plugin's POM only" "takx-bridge: POM declares dependencies \(org.ow2.asm:asm\)" \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; rm "$(plugin_dir)/$PLUGIN-$V-javadoc.jar"
expect fail "a plugin without its javadoc jar fails" "$PLUGIN: $PLUGIN-$V-javadoc.jar is missing" "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"
make_bundle "$STAGE" MIT "$COMMIT"; d="$STAGE/dev/atakreactive/takx-reactive"; mkdir -p "$d/stray/$V"; cp "$(marker_pom)" "$d/stray/$V/stray-$V.pom"
expect fail "an artifact the build doesn't publish, beside the marker, fails" 'unexpected file in the bundle: dev/atakreactive/takx-reactive/stray/' \
  "$MVN" verify --dir "$STAGE" --unsigned --commit "$COMMIT"

# A Gradle plugin whose id (so its marker's group) is outside dev.atakreactive: a fixture root, since the coordinates
# come from */build.gradle. Its bundle is otherwise complete.
OR="$WORK/outside-root"; mkdir -p "$OR/scripts" "$OR/p"
cp "$REPO/scripts/publish-maven.sh" "$REPO/scripts/publish-coords.sh" "$OR/scripts/"; echo "$V" > "$OR/version.txt"
printf "gradlePlugin { plugins { x {\n  id = 'org.example.takx'\n} } }\nartifactId = '$PLUGIN'\n" > "$OR/p/build.gradle"
OS="$WORK/outside-staging"; rm -rf "$OS"
d="$OS/dev/atakreactive/$PLUGIN/$V"; mkdir -p "$d"
for f in "$PLUGIN-$V.jar" "$PLUGIN-$V-sources.jar" "$PLUGIN-$V-javadoc.jar"; do jar cf "$d/$f" -C "$WORK/c" .; done
pom dev.atakreactive "$PLUGIN" MIT "$COMMIT" "$(deps_xml "${ASM_DEPS[@]}")" > "$d/$PLUGIN-$V.pom"
d="$OS/org/example/takx/org.example.takx.gradle.plugin/$V"; mkdir -p "$d"
pom org.example.takx org.example.takx.gradle.plugin MIT "$COMMIT" "$(marker_deps "dev.atakreactive:$PLUGIN:$V")" > "$d/org.example.takx.gradle.plugin-$V.pom"
expect fail "a marker whose group is outside dev.atakreactive fails" 'org.example.takx:org.example.takx.gradle.plugin: the group is outside dev.atakreactive' \
  "$OR/scripts/publish-maven.sh" verify --dir "$OS" --unsigned --commit "$COMMIT"
grep -c 'FAIL' "$WORK/last.log" | grep -qx 1 && ok "... and that is its only problem (the fixture is otherwise valid)" \
  || bad "... the outside-group fixture has other problems" "$WORK/last.log"

echo "# publish-coords.sh"
CR="$WORK/coords-root"; mkdir -p "$CR/a" "$CR/p" "$CR/h"; echo 9.9.9 > "$CR/version.txt"
printf "artifactId = 'takx-a'\n" > "$CR/a/build.gradle"
printf "gradlePlugin { plugins { x {\n  id = 'dev.atakreactive.x'\n} } }\nartifactId = 'takx-x-plugin'\n" > "$CR/p/build.gradle"
# A project with its own version.txt (the JavaFX host, #311).
printf "artifactId = 'takx-h'\n" > "$CR/h/build.gradle"; echo 2.1.0 > "$CR/h/version.txt"
expect pass "lists a jar, a Gradle plugin and its marker, with their version" "^marker dev\.atakreactive\.x dev\.atakreactive\.x\.gradle\.plugin 9\.9\.9 takx-x-plugin\$" \
  "$REPO/scripts/publish-coords.sh" --root "$CR"
grep -qx 'gradle-plugin dev.atakreactive takx-x-plugin 9.9.9' "$WORK/last.log" && grep -qx 'jar dev.atakreactive takx-a 9.9.9' "$WORK/last.log" \
  && ok "... and the plugin jar and the plain jar by kind, at version.txt" || bad "... kinds or versions are wrong" "$WORK/last.log"
grep -qx 'own-jar dev.atakreactive takx-h 2.1.0' "$WORK/last.log" \
  && ok "... and a project with its own version.txt as an own-jar at that version" || bad "... the own-version project is wrong" "$WORK/last.log"
printf '\n' > "$CR/h/version.txt"
expect fail "refuses an empty own version.txt" 'h/version.txt \(""\) is not a version' "$REPO/scripts/publish-coords.sh" --root "$CR"
echo '1.0/../x' > "$CR/h/version.txt"
expect fail "refuses an own version.txt that isn't one token" 'is not a version' "$REPO/scripts/publish-coords.sh" --root "$CR"
rm "$CR/h/version.txt"
expect pass "... without it, the project publishes at version.txt" '^jar dev\.atakreactive takx-h 9\.9\.9$' "$REPO/scripts/publish-coords.sh" --root "$CR"
rm -r "$CR/h"
echo 1.0.0 > "$CR/p/version.txt"
expect fail "refuses a Gradle plugin on its own version line" 'publishes a Gradle plugin on its own version line' "$REPO/scripts/publish-coords.sh" --root "$CR"
rm "$CR/p/version.txt"
printf "artifactId = 'takx-x-other'\n" >> "$CR/p/build.gradle"
expect fail "refuses a Gradle plugin project with two artifactIds" 'more than one artifactId' "$REPO/scripts/publish-coords.sh" --root "$CR"
printf "gradlePlugin { plugins { x {\n  id = 'dev.atakreactive.x'\n} } }\n" > "$CR/p/build.gradle"
expect fail "refuses plugin ids without a literal artifactId" "declares Gradle plugin ids but no artifactId" "$REPO/scripts/publish-coords.sh" --root "$CR"

echo "# publish-maven.sh sign"
make_bundle "$STAGE" MIT "$COMMIT"
expect fail "sign without a key or --throwaway refuses" 'no signing key' "$MVN" sign --dir "$STAGE"
# A key exported the way the owner stores it (armoured, with a passphrase) is imported and used.
export GNUPGHOME="$WORK/gnupg"; mkdir -m 700 "$GNUPGHOME"
gpg --batch --quiet --pinentry-mode loopback --passphrase pw --quick-gen-key 'fixture <f@invalid>' rsa3072 sign 1d 2>/dev/null
KEY=$(gpg --batch --pinentry-mode loopback --passphrase pw --armor --export-secret-keys 2>/dev/null)
KEYID=$(gpg --batch --with-colons --list-secret-keys 2>/dev/null | awk -F: '$1 == "sec" { print $5; exit }')
unset GNUPGHOME
expect pass "sign imports \$SIGNING_KEY and names it" "signing with key $KEYID" env SIGNING_KEY="$KEY" SIGNING_PASSWORD=pw "$MVN" sign --dir "$STAGE"
expect pass "... and its signatures verify" 'is ok' "$MVN" verify --dir "$STAGE" --strict --commit "$COMMIT"
expect fail "a wrong \$SIGNING_PASSWORD fails" 'failed|couldn.t be imported' env SIGNING_KEY="$KEY" SIGNING_PASSWORD=nope "$MVN" sign --dir "$STAGE"
expect fail "--throwaway with \$SIGNING_KEY set refuses" 'refusing to guess' env SIGNING_KEY="$KEY" "$MVN" sign --dir "$STAGE" --throwaway

# ------------------------------------------------------------------------------- Maven: own-versions (the host)

echo "# publish-maven.sh own-versions: the JavaFX host (#311)"
signed_bundle
HC="$WORK/central-host"; rm -rf "$HC"; mkdir -p "$HC"
expect pass "a host version Central doesn't have: the bundle carries it" "takx-javafx:$HV is not on Central yet: the bundle carries it" \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE"
# Central holding exactly the staged host: what a release after the one that published it sees (#301: reproducible).
put_central_host() { rm -rf "$HC"; mkdir -p "$(dirname "$(host_dir "$HC")")"; cp -r "$(host_dir "${1:-$STAGE}")" "$(host_dir "$HC")"; }
put_central_host
expect pass "the same host version on Central, byte-identical: skipped" "takx-javafx:$HV is on Central with this build's bytes .*skipped" \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE"
rm "$(host_dir "$HC")/takx-javafx-$HV.jar.sha256"
expect pass "... checked by Central's .sha1 when it serves no .sha256" 'skipped, not uploaded again' \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE"
put_central_host; echo 0000 > "$(host_dir "$HC")/takx-javafx-$HV.jar.sha256"
expect fail "the same sha1 but another sha256 on Central fails" "already on Maven Central with other bytes \(sha256 0000" \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE"
put_central_host; rm "$(host_dir "$HC")/takx-javafx-$HV.jar.sha1"
expect fail "a host on Central without a readable .sha1 fails" "takx-javafx-$HV.jar.sha1 couldn't be read" \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE"
# Central holds this host version with other bytes: the host changed and javafx-host/version.txt wasn't bumped.
put_central_host; HOST_CONTENT=changed signed_bundle
expect fail "the same host version on Central with other bytes fails, asking for a version bump" \
  "takx-javafx:$HV is already on Maven Central with other bytes .*bump .*javafx-host/version.txt" \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE"
expect fail "... with --dry-run too, so a PR changing the host without a bump goes red" "takx-javafx:$HV is already on Maven Central with other bytes" \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" own-versions --dir "$STAGE" --dry-run
grep -q 'A real run would stop here' "$WORK/last.log" && bad "... but it was only a warning" "$WORK/last.log" || ok "... as an error, not a warning"
expect fail "a Central that doesn't answer fails" "couldn't ask https://127.0.0.1:9/maven2 whether dev.atakreactive:takx-javafx:$HV is there" \
  env CENTRAL_REPO_URL=https://127.0.0.1:9/maven2 "$MVN" own-versions --dir "$STAGE"
expect pass "... and only warns with --dry-run" "couldn't ask .*A real run would stop here" \
  env CENTRAL_REPO_URL=https://127.0.0.1:9/maven2 "$MVN" own-versions --dir "$STAGE" --dry-run
expect fail "own-versions with nothing staged fails" 'nothing staged' "$MVN" own-versions --dir "$WORK/nothing-staged"
signed_bundle

# ------------------------------------------------------------------------------------------- Maven: upload (fake)

FAKE="$REPO/scripts/test/fake-registry.mjs"
start_fake() { # <config json> -> sets FAKE_URL; the fake logs requests to $WORK/fake.log
  [ -n "$FAKE_PID" ] && kill "$FAKE_PID" 2>/dev/null && wait "$FAKE_PID" 2>/dev/null
  echo "$1" > "$WORK/fake.json"; rm -f "$WORK/fake.port" "$WORK/fake.log"
  node "$FAKE" "$WORK/fake.json" "$WORK/fake.port" "$WORK/fake.log" & FAKE_PID=$!
  for _ in $(seq 50); do [ -s "$WORK/fake.port" ] && break; sleep 0.1; done
  FAKE_URL="http://127.0.0.1:$(cat "$WORK/fake.port")"
  # npm talks to the fake only, with a fake token (publish needs one before it sends anything).
  printf 'registry=%s/\n//127.0.0.1:%s/:_authToken=fake-token\n' "$FAKE_URL" "$(cat "$WORK/fake.port")" > "$WORK/npmrc"
  export NPM_CONFIG_USERCONFIG="$WORK/npmrc"
}

echo "# publish-maven.sh upload"
# Central (for own-versions) without the host: the bundle carries it. Set per test where it matters.
export CENTRAL_REPO_URL="file://$WORK/central-none"; mkdir -p "$WORK/central-none"
signed_bundle PENDING
expect pass "upload --dry-run with a PENDING license warns and uploads nothing" 'DRY RUN: would POST' \
  "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --dry-run
for f in "takx-runtime/$V/takx-runtime-$V.jar.sha256" "takx-runtime/$V/takx-runtime-$V.jar.sha512" \
         "takx-runtime-dev/$V/takx-runtime-dev-$V.jar.sha256" "takx-bridge/$V/takx-bridge-$V.pom.sha256" \
         "$PLUGIN/$V/$PLUGIN-$V.jar.asc" "$PLUGIN/$V/$PLUGIN-$V-javadoc.jar" \
         "${MARKER_GROUP#dev.atakreactive.}/$MARKER/$V/$MARKER-$V.pom" "${MARKER_GROUP#dev.atakreactive.}/$MARKER/$V/$MARKER-$V.pom.asc" \
         "takx-javafx/$HV/takx-javafx-$HV.jar" "takx-javafx/$HV/takx-javafx-$HV.jar.sha256"; do
  grep -qx "  dev/atakreactive/$f" "$WORK/last.log" || { bad "... the dry run's bundle listing has no $f" "$WORK/last.log"; f=''; break; }
done
[ -n "$f" ] && ok "... and its bundle zip carries the .sha256 and .sha512 files, the Gradle plugin and its marker, and the JavaFX host"
expect fail "upload --publish with a PENDING license stops before any request" 'license is "PENDING' \
  env SONATYPE_USERNAME=u SONATYPE_PASSWORD=p CENTRAL_PORTAL_URL=http://127.0.0.1:9 "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish
expect fail "upload without --dry-run or --publish refuses" 'needs --dry-run or --publish' "$MVN" upload --dir "$STAGE" --commit "$COMMIT"
signed_bundle
expect fail "upload --publish without a Central token refuses" 'no Central Portal token' "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish

start_fake '{"portal":{"user":"u","password":"p","states":["VALIDATING","PUBLISHED"]}}'
expect pass "upload --publish posts the bundle and waits for PUBLISHED" 'deployment dep-1: PUBLISHED' \
  env SONATYPE_USERNAME=u SONATYPE_PASSWORD=p CENTRAL_PORTAL_URL="$FAKE_URL" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish
if grep -q "upload publishingType=AUTOMATIC name=takx-reactive-$V" "$WORK/fake.log" \
   && [ "$(unzip -Z1 "$WORK/fake.log.bundle.zip" | grep -v '/$' | sort)" = "$(cd "$STAGE" && find dev -type f | sort)" ]; then
  ok "... as one AUTOMATIC bundle holding exactly the staged, signed files"
else bad "... the fake portal didn't get the staged bundle" "$WORK/fake.log"; fi
unzip -Z1 "$WORK/fake.log.bundle.zip" | grep -qx "dev/atakreactive/takx-javafx/$HV/takx-javafx-$HV.jar" \
  && ok "... the JavaFX host included, since Central doesn't have $HV yet" || bad "... the bundle has no host" "$WORK/fake.log"

# The host version already on Central (#311): byte-identical, it isn't uploaded again; other bytes stop the upload.
put_central_host
start_fake '{"portal":{"user":"u","password":"p","states":["PUBLISHED"]}}'
expect pass "upload --publish skips a host Central already holds byte-identical" "takx-javafx:$HV is on Central with this build's bytes" \
  env CENTRAL_REPO_URL="file://$HC" SONATYPE_USERNAME=u SONATYPE_PASSWORD=p CENTRAL_PORTAL_URL="$FAKE_URL" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish
if [ "$(unzip -Z1 "$WORK/fake.log.bundle.zip" | grep -v '/$' | sort)" = "$(cd "$STAGE" && find dev -type f ! -path "dev/atakreactive/takx-javafx/*" | sort)" ]; then
  ok "... the bundle holds every staged file but the host's"
else bad "... the bundle isn't the staging minus the host" "$WORK/fake.log"; fi
HOST_CONTENT=changed signed_bundle
start_fake '{"portal":{"user":"u","password":"p","states":["PUBLISHED"]}}'
expect fail "upload --publish refuses a host version Central holds with other bytes" 'other bytes' \
  env CENTRAL_REPO_URL="file://$HC" SONATYPE_USERNAME=u SONATYPE_PASSWORD=p CENTRAL_PORTAL_URL="$FAKE_URL" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish
if grep -q '^POST' "$WORK/fake.log" 2>/dev/null; then bad "... but it posted to the portal" "$WORK/fake.log"; else ok "... before any request to the portal"; fi
expect fail "upload --dry-run of that bundle fails too" 'other bytes' \
  env CENTRAL_REPO_URL="file://$HC" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --dry-run
grep -q 'DRY RUN: would POST' "$WORK/last.log" && bad "... after zipping it anyway" "$WORK/last.log" || ok "... before zipping a bundle"
# A Central answering 5xx is neither "absent" nor "present": a real run stops, a dry run warns and carries the host.
start_fake '{"central":{"status":503}}'
expect fail "own-versions: a Central answering 503 fails, never reads as absent" "couldn't ask .*takx-javafx:$HV is there \(error HTTP 503" \
  env CENTRAL_REPO_URL="$FAKE_URL/maven2" "$MVN" own-versions --dir "$STAGE"
grep -q 'is not on Central yet' "$WORK/last.log" && bad "... but it said the host isn't on Central" "$WORK/last.log" || ok "... and doesn't call the host absent"
expect pass "... and only warns with --dry-run" "couldn't ask .*HTTP 503.*A real run would stop here" \
  env CENTRAL_REPO_URL="$FAKE_URL/maven2" "$MVN" own-versions --dir "$STAGE" --dry-run
grep -q "^GET /maven2/dev/atakreactive/takx-javafx/$HV/takx-javafx-$HV.pom" "$WORK/fake.log" && ok "... after asking the fake Central for the host's POM" \
  || bad "... it never asked the fake Central" "$WORK/fake.log"
signed_bundle
start_fake '{"portal":{"user":"u","password":"p","states":["VALIDATED"]}}'
expect pass "upload --publish --manual stops at VALIDATED and says what to do" 'press Publish' \
  env SONATYPE_USERNAME=u SONATYPE_PASSWORD=p CENTRAL_PORTAL_URL="$FAKE_URL" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish --manual
grep -q 'publishingType=USER_MANAGED' "$WORK/fake.log" && ok "... as USER_MANAGED" || bad "... not USER_MANAGED" "$WORK/fake.log"
start_fake '{"portal":{"user":"u","password":"p","states":["FAILED"]}}'
expect fail "a deployment Central refuses fails the job" 'Central refused deployment dep-1' \
  env SONATYPE_USERNAME=u SONATYPE_PASSWORD=p CENTRAL_PORTAL_URL="$FAKE_URL" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish
expect fail "a wrong token is refused" 'upload refused \(HTTP 401\)' \
  env SONATYPE_USERNAME=u SONATYPE_PASSWORD=wrong CENTRAL_PORTAL_URL="$FAKE_URL" "$MVN" upload --dir "$STAGE" --commit "$COMMIT" --publish

echo "# publish-maven.sh published-commit / wait-central (Central as a file:// directory)"
CENTRAL="$WORK/central"; mkdir -p "$CENTRAL"
expect fail "nothing on Central: nothing to resume" 'nothing to resume' env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
make_bundle "$CENTRAL" MIT "$COMMIT"
expect pass "every artifact on Central from one commit: prints it" "^$COMMIT\$" env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
sed -i "s|<tag>$COMMIT</tag>|<tag>ffffffffffffffffffffffffffffffffffffffff</tag>|" "$CENTRAL/dev/atakreactive/takx-runtime/$V/takx-runtime-$V.pom"
expect fail "artifacts from different commits can't be resumed" 'different commits' env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
make_bundle "$CENTRAL" MIT "$COMMIT"
sed -i "s|<tag>$COMMIT</tag>|<tag>ffffffffffffffffffffffffffffffffffffffff</tag>|" "$CENTRAL/${MARKER_GROUP//.//}/$MARKER/$V/$MARKER-$V.pom"
expect fail "... nor a marker from another commit than the jars" 'different commits' env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
make_bundle "$CENTRAL" MIT "$COMMIT"
sed -i "s|<tag>$COMMIT</tag>|<tag>ffffffffffffffffffffffffffffffffffffffff</tag>|" "$(host_dir "$CENTRAL")/takx-javafx-$HV.pom"
expect pass "a host an earlier release published (another commit) doesn't count (#311)" "^$COMMIT\$" env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
rm -r "$(host_dir "$CENTRAL")"
expect pass "... nor does a host that isn't on Central" "^$COMMIT\$" env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
make_bundle "$CENTRAL" MIT "$COMMIT"; rm -r "$CENTRAL/${MARKER_GROUP//.//}"
expect fail "the marker not on Central: nothing to resume" "$MARKER_GROUP:$MARKER:$V is not on" env CENTRAL_REPO_URL="file://$CENTRAL" "$MVN" published-commit
start_fake "{\"central\":{\"present\":[\"takx-bridge\",\"takx-runtime\",\"takx-runtime-dev\",\"takx-javafx\",\"$PLUGIN\",\"$MARKER\"]}}"
expect pass "wait-central returns once every POM is served (the plugin, its marker and the host too)" 'every artifact is on' env CENTRAL_REPO_URL="$FAKE_URL/maven2" "$MVN" wait-central --timeout 1
grep -q "^GET /maven2/${MARKER_GROUP//.//}/$MARKER/$V/$MARKER-$V.pom" "$WORK/fake.log" && grep -q "^GET /maven2/dev/atakreactive/$PLUGIN/$V/" "$WORK/fake.log" \
  && ok "... after asking for the marker's and the plugin's POMs" || bad "... it never asked for the marker or the plugin" "$WORK/fake.log"
grep -q "^GET /maven2/dev/atakreactive/takx-javafx/$HV/takx-javafx-$HV.pom" "$WORK/fake.log" \
  && ok "... and for the host's at javafx-host/version.txt ($HV)" || bad "... it never asked for the host at $HV" "$WORK/fake.log"
start_fake "{\"central\":{\"present\":[\"takx-bridge\",\"takx-runtime\",\"takx-runtime-dev\",\"$PLUGIN\",\"$MARKER\"]}}"
expect fail "wait-central times out naming a missing host" 'takx-javafx \(404\)' env CENTRAL_REPO_URL="$FAKE_URL/maven2" "$MVN" wait-central --timeout 0
start_fake '{"central":{"present":["takx-bridge","takx-runtime","takx-runtime-dev"]}}'
expect fail "wait-central times out naming a missing plugin and marker" "$MARKER \(404\).*$PLUGIN \(404\)|$PLUGIN \(404\).*$MARKER \(404\)" \
  env CENTRAL_REPO_URL="$FAKE_URL/maven2" "$MVN" wait-central --timeout 0
start_fake '{"central":{"present":["takx-bridge"]}}'
expect fail "wait-central times out naming what's missing" 'takx-runtime \(404\)' env CENTRAL_REPO_URL="$FAKE_URL/maven2" "$MVN" wait-central --timeout 0

# ----------------------------------------------------------------------------- GitHub release assets (#148)

echo "# publish-release-assets.sh"
REL="$REPO/scripts/publish-release-assets.sh"
NPMD="$WORK/npm-tgz"; mkdir -p "$NPMD"
for p in sdk cli; do echo "tarball $p" > "$NPMD/takx-reactive-$p-$V.tgz"; done
# Since 0.3 (#298, #311): the JavaFX host under its TAKX name, the npm tarballs and SHA256SUMS. No runtime, no bridge.
HOST_ASSET="plugin.takx-reactive-javafx-$HV.jar"
HOST_JAR="dev/atakreactive/takx-javafx/$HV/takx-javafx-$HV.jar"
WANT_ASSETS=$(printf '%s\n' "$HOST_ASSET" "takx-reactive-cli-$V.tgz" "takx-reactive-sdk-$V.tgz" | LC_ALL=C sort)
# assets_ok <out dir> <staging or central dir>: the three assets under their release names, each the source's bytes,
# and SHA256SUMS lists exactly them and checks.
assets_ok() {
  local out=$1 src=$2 a
  [ "$(cd "$out" && ls | grep -v '^SHA256SUMS$' | LC_ALL=C sort)" = "$WANT_ASSETS" ] || return 1
  [ "$(awk '{ print $2 }' "$out/SHA256SUMS" | LC_ALL=C sort)" = "$WANT_ASSETS" ] || return 1
  (cd "$out" && sha256sum --quiet -c SHA256SUMS) || return 1
  cmp -s "$out/$HOST_ASSET" "$src/$HOST_JAR" || return 1
  for a in sdk cli; do cmp -s "$out/takx-reactive-$a-$V.tgz" "$NPMD/takx-reactive-$a-$V.tgz" || return 1; done
  # The host's line in SHA256SUMS is the hash the CLI pins, and the one Central serves beside takx-javafx.
  [ "$(awk -v n="$HOST_ASSET" '$2 == n { print $1 }' "$out/SHA256SUMS")" = "$(sha256sum "$src/$HOST_JAR" | cut -d' ' -f1)" ]
}

expect pass "names maps takx-javafx (at javafx-host/version.txt) to the name TAKX resolves" "^takx-javafx takx-javafx-$HV\.jar $HOST_ASSET\$" "$REL" names
[ "$(wc -l < "$WORK/last.log")" = 1 ] && ok "... and nothing else: the runtime and the bridge are libraries, not assets" \
  || bad "... names lists more than the host" "$WORK/last.log"

signed_bundle
OUTD="$WORK/assets"; rm -rf "$OUTD"
expect pass "collect (fresh) takes the staged host and renames it" "$HOST_ASSET <- .*takx-javafx-$HV\.jar" \
  "$REL" collect --out "$OUTD" --staging "$STAGE" --npm "$NPMD"
assets_ok "$OUTD" "$STAGE" && ok "... three assets under their names, the staged bytes, all in SHA256SUMS" \
  || bad "... the assets or SHA256SUMS are wrong" "$WORK/last.log"
if ls "$OUTD" | grep -qE 'runtime|bridge|^takx-javafx'; then bad "... a runtime, bridge or Maven-named host jar is attached too"; else ok "... and no runtime, bridge or Maven-named host jar"; fi
expect fail "collect refuses a non-empty --out" 'is not empty' "$REL" collect --out "$OUTD" --staging "$STAGE" --npm "$NPMD"
rm -rf "$OUTD"; echo 0000 > "$STAGE/$HOST_JAR.sha256"
expect fail "collect (fresh) refuses a staged host that doesn't match its .sha256" 'staged takx-javafx-[^ ]*: sha256 is' \
  "$REL" collect --out "$OUTD" --staging "$STAGE" --npm "$NPMD"
signed_bundle; rm -rf "$OUTD" "$NPMD/takx-reactive-cli-$V.tgz"
expect fail "collect refuses a missing npm tarball" "no npm tarball at .*takx-reactive-cli-$V\.tgz" \
  "$REL" collect --out "$OUTD" --staging "$STAGE" --npm "$NPMD"
echo "tarball cli" > "$NPMD/takx-reactive-cli-$V.tgz"

# A jar the build publishes that is neither an asset nor a known library is refused, so a new one can't be left out.
AR="$WORK/assets-root"; mkdir -p "$AR/scripts" "$AR/x"
cp "$REL" "$REPO/scripts/publish-coords.sh" "$AR/scripts/"; cp "$REPO/version.txt" "$AR/"
for d in lib runtime javafx-host gradle-plugin; do mkdir -p "$AR/$d"; cp "$REPO/$d/build.gradle" "$AR/$d/"; done
cp "$REPO/javafx-host/version.txt" "$AR/javafx-host/"
expect pass "(the fixture root's coordinates map)" "^takx-javafx " "$AR/scripts/publish-release-assets.sh" names
printf "artifactId = 'takx-new'\n" > "$AR/x/build.gradle"
expect fail "a published jar with no asset or library entry is refused" 'publishes takx-new, which is neither a release asset nor a known library' \
  "$AR/scripts/publish-release-assets.sh" names

# host-sha256: the CLI's install-runtime pin (#307, #311). fresh: the staged host; stdout carries only the hex.
want=$(sha256sum "$STAGE/$HOST_JAR" | cut -d' ' -f1)
if [ "$("$REL" host-sha256 --staging "$STAGE" 2>/dev/null)" = "$want" ]; then ok "host-sha256 (fresh) prints the staged takx-javafx jar's sha256, alone on stdout"
else bad "host-sha256 (fresh) doesn't print the staged host's sha256"; fi
echo 0000 > "$STAGE/$HOST_JAR.sha256"
expect fail "host-sha256 (fresh) refuses a staged host that doesn't match its .sha256" 'staged takx-javafx-[^ ]*: sha256 is' \
  "$REL" host-sha256 --staging "$STAGE"
signed_bundle
expect fail "host-sha256 (fresh) without a staged host fails" 'takx-javafx: no staged jar' "$REL" host-sha256 --staging "$WORK/nothing-staged"
expect fail "runtime-sha256 is gone (the runtime is no longer pinned or attached)" 'unknown command runtime-sha256' "$REL" runtime-sha256

# resume-npm: the host comes from Central (a file:// directory here), never from the rebuilt staging.
RC="$WORK/central-rel"; make_bundle "$RC" MIT "$COMMIT"; "$MVN" sign --dir "$RC" --throwaway > /dev/null 2>&1
rm -rf "$OUTD"; make_bundle "$STAGE" MIT "$COMMIT"; echo rebuilt > "$STAGE/$HOST_JAR"
expect pass "collect (resume-npm) downloads the host from Central" "$HOST_ASSET <- file://$RC/$HOST_JAR" \
  env CENTRAL_REPO_URL="file://$RC" "$REL" collect --mode resume-npm --out "$OUTD" --staging "$STAGE" --npm "$NPMD"
assets_ok "$OUTD" "$RC" && ok "... Central's bytes under the TAKX name (not the rebuilt jar), all in SHA256SUMS" \
  || bad "... the assets aren't Central's bytes" "$WORK/last.log"
rm -rf "$OUTD"; rm "$RC/$HOST_JAR.sha256"
expect pass "collect (resume-npm) of a host Central has no .sha256 for checks the .sha1" 'no \.sha256 for .*checked its \.sha1 only' \
  env CENTRAL_REPO_URL="file://$RC" "$REL" collect --mode resume-npm --out "$OUTD" --npm "$NPMD"
rm -rf "$OUTD"; echo garbage >> "$RC/$HOST_JAR"
expect fail "collect (resume-npm) refuses a download that doesn't match Central's .sha1" 'takx-javafx-[^ ]*\.jar: sha1 is' \
  env CENTRAL_REPO_URL="file://$RC" "$REL" collect --mode resume-npm --out "$OUTD" --npm "$NPMD"
rm -rf "$OUTD"; sha1sum "$RC/$HOST_JAR" | cut -d' ' -f1 > "$RC/$HOST_JAR.sha1"
echo 0000 > "$RC/$HOST_JAR.sha256"
expect fail "... or Central's .sha256" 'takx-javafx-[^ ]*\.jar: sha256 is' \
  env CENTRAL_REPO_URL="file://$RC" "$REL" collect --mode resume-npm --out "$OUTD" --npm "$NPMD"
# host-sha256 (resume-npm): Central's bytes, checked, never the rebuilt staging.
rm -f "$RC/$HOST_JAR.sha256"
want=$(sha256sum "$RC/$HOST_JAR" | cut -d' ' -f1)
if [ "$(CENTRAL_REPO_URL="file://$RC" "$REL" host-sha256 --mode resume-npm --staging "$STAGE" 2>/dev/null)" = "$want" ] \
  && ! cmp -s "$RC/$HOST_JAR" "$STAGE/$HOST_JAR"; then ok "host-sha256 (resume-npm) prints the sha256 of Central's host, not the rebuild's"
else bad "host-sha256 (resume-npm) doesn't print Central's sha256"; fi
echo 0000 > "$RC/$HOST_JAR.sha256"
expect fail "host-sha256 (resume-npm) refuses a host that doesn't match Central's .sha256" 'takx-javafx-[^ ]*\.jar: sha256 is' \
  env CENTRAL_REPO_URL="file://$RC" "$REL" host-sha256 --mode resume-npm
rm -rf "$OUTD" "$RC/dev/atakreactive/takx-javafx"
expect fail "collect (resume-npm) fails when the host isn't on Central" "takx-javafx: couldn.t download" \
  env CENTRAL_REPO_URL="file://$RC" "$REL" collect --mode resume-npm --out "$OUTD" --npm "$NPMD"
expect fail "host-sha256 (resume-npm) fails when the host isn't on Central" "takx-javafx: couldn.t download" \
  env CENTRAL_REPO_URL="file://$RC" "$REL" host-sha256 --mode resume-npm

# ------------------------------------------------------------------------------------------------------------ npm

echo "# publish-npm.sh"
# A fixture root (version.txt, license.txt, both package.json) with hand-made tarballs, so both the PENDING and the
# published-licence paths can be tested whatever the checkout's licences are.
FR="$WORK/root"; mkdir -p "$FR/scripts" "$FR/sdk" "$FR/cli" "$FR/build/npm"
cp "$REPO/scripts/publish-npm.sh" "$FR/scripts/"
echo "$V" > "$FR/version.txt"
make_tarball() { # <pkg> <license> [private]
  local name="@takx-reactive/$1" p="$WORK/pkg-$1/package"
  rm -rf "$WORK/pkg-$1"; mkdir -p "$p"
  node -e 'const [n, v, l, priv] = process.argv.slice(1); const j = { name: n, version: v, license: l };
    if (priv) j.private = true; console.log(JSON.stringify(j, null, 2));' "$name" "$V" "$2" "${3:-}" > "$p/package.json"
  cp "$p/package.json" "$FR/$1/package.json"
  echo "license text" > "$p/LICENSE"; echo "module.exports = 1" > "$p/index.js"
  tar -czf "$FR/build/npm/takx-reactive-$1-$V.tgz" -C "$WORK/pkg-$1" package
}
integrity() { echo "sha512-$(openssl dgst -sha512 -binary "$FR/build/npm/takx-reactive-$1-$V.tgz" | base64 -w0)"; }
NPM_PUB="$FR/scripts/publish-npm.sh"

printf 'java=PENDING\nsdk=PENDING\ncli=PENDING\n' > "$FR/license.txt"; make_tarball sdk PENDING private; make_tarball cli PENDING private
start_fake '{"npm":{}}'
expect pass "npm --dry-run while PENDING and private warns and continues" 'DRY RUN: nothing was published' \
  env NPM_CONFIG_REGISTRY="$FAKE_URL/" "$NPM_PUB" publish --dry-run
expect fail "npm --publish while PENDING refuses before npm publish" 'license.txt says sdk=PENDING' \
  env NPM_CONFIG_REGISTRY="$FAKE_URL/" "$NPM_PUB" publish --publish
if grep -q '^PUT' "$WORK/fake.log" 2>/dev/null; then bad "... but something was PUT to the registry" "$WORK/fake.log"; else ok "... and nothing was PUT"; fi

printf 'java=GPL-3.0-only\nsdk=MIT\ncli=MIT\n' > "$FR/license.txt"; make_tarball sdk MIT private; make_tarball cli MIT
expect fail "npm --publish of a \"private\" tarball refuses" '"private": true' env NPM_CONFIG_REGISTRY="$FAKE_URL/" "$NPM_PUB" publish --publish
make_tarball sdk MIT
expect fail "npm without --dry-run or --publish refuses" 'needs --dry-run or --publish' "$NPM_PUB" publish

start_fake "{\"npm\":{\"@takx-reactive/sdk\":{\"$V\":\"$(integrity sdk)\"},\"@takx-reactive/cli\":{\"$V\":\"$(integrity cli)\"}}}"
expect pass "npm re-run: both already published from these tarballs are skipped" 'cli@[^ ]* is already on npm from this same tarball' \
  env NPM_CONFIG_REGISTRY="$FAKE_URL/" "$NPM_PUB" publish --publish
if grep -q '^PUT' "$WORK/fake.log"; then bad "... but something was PUT" "$WORK/fake.log"; else ok "... and nothing was PUT"; fi

start_fake "{\"npm\":{\"@takx-reactive/sdk\":{\"$V\":\"sha512-other\"}}}"
expect fail "npm: the version is on npm from another tarball" 'sdk@[^ ]* is already on npm, from another tarball' \
  env NPM_CONFIG_REGISTRY="$FAKE_URL/" "$NPM_PUB" publish --publish
start_fake "{\"npm\":{\"@takx-reactive/cli\":{\"0.0.1\":\"sha512-old\",\"$V\":null}}}"
expect fail "npm: a version that was unpublished can't be reused" 'published and unpublished' \
  env NPM_CONFIG_REGISTRY="$FAKE_URL/" "$NPM_PUB" publish --publish
grep -q '^PUT /@takx-reactive%2fsdk' "$WORK/fake.log" && ok "... after the SDK, which was free, went out (sdk first, then cli)" \
  || bad "... the SDK wasn't published first" "$WORK/fake.log"

start_fake '{"npm":{}}'
expect pass "npm --publish of a pre-release uses dist-tag next" 'with dist-tag next' bash -c "
  echo '$V-rc.1' > '$FR/version.txt'
  for p in sdk cli; do node -e 'const f=process.argv[1]; const j=require(f); j.version=process.argv[2]; require(\"fs\").writeFileSync(f, JSON.stringify(j))' '$FR/'\$p/package.json '$V-rc.1'; done
  cd '$WORK' && for p in sdk cli; do cp '$FR/'\$p/package.json pkg-\$p/package/package.json; tar -czf '$FR/build/npm/takx-reactive-'\$p-'$V-rc.1.tgz' -C pkg-\$p package; done
  NPM_CONFIG_REGISTRY='$FAKE_URL/' '$NPM_PUB' publish --dry-run"

echo
echo "publish.test: $PASS passed, $FAILS failed"
[ $FAILS -eq 0 ]
