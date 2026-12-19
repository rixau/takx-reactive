#!/usr/bin/env bash
# Tests for scripts/check-release.sh (#101): every check is shown failing on a fixture with one wrong value, so the
# script can't pass vacuously, and the untouched fixture is shown passing every check.
#
# The fixture is a copy of what the checks read: version files, package.json/lockfiles, the built sdk/ and cli/
# dist/, init's templates and the Gradle build files. The jars are stand-ins compiled with javac (BridgeInfo and
# RuntimeBuildInfo with chosen values), so no TAKX jar and no Gradle build is needed.
#
# Needs: the SDK and CLI built (cd sdk && npm ci && npm run build; cd cli && npm ci && npm run build), node/npm,
# and a JDK (javac, jar, javap).
#
#   scripts/test/check-release.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CHECK="$REPO/scripts/check-release.sh"
unset GITHUB_ACTIONS TAKX_REACTIVE_LOCAL TAKX_JAR_LIST
export TAKX_REACTIVE_NO_UPDATE_CHECK=1

for f in sdk/dist/index.js cli/dist/index.cjs; do
  [ -f "$REPO/$f" ] || { echo "check-release.test: $f is missing: build the SDK and CLI first" >&2; exit 2; }
done

V=$(tr -d '[:space:]' < "$REPO/version.txt")
HV=$(tr -d '[:space:]' < "$REPO/javafx-host/version.txt")
HOST_LEVEL=$(sed -n 's/^level \([0-9][0-9]*\) .*/\1/p' "$REPO/javafx-host/api/host-api.txt" | sort -n | tail -1)
TAKX=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$REPO/build.gradle")
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# --------------------------------------------------------------------------------------------------- stand-in jars

# The stand-ins carry the root LICENSE as META-INF/LICENSE, as the real jars do once license.txt's java= is real
# (#109); NO_LICENSE=1 leaves it out.
add_license() { [ -n "${NO_LICENSE:-}" ] || { mkdir -p "$1/META-INF" && cp "$REPO/LICENSE" "$1/META-INF/LICENSE"; }; }

# fake_bridge_jar <jar> <bridge version> <takx version> [<extra class dir to merge>]
# With PKG=<package> the bridge is relocated there and the manifest says TAKX-Reactive-Package: <package>, as in a
# plugin jar that bundles it (#309).
fake_bridge_jar() {
  local d pkg=${PKG:-dev.atakreactive.takx}; d=$(mktemp -d "$WORK/jar.XXXX")
  local dir=${pkg//.//}/bridge
  mkdir -p "$d/src/$dir" "$d/out"; add_license "$d/out"
  cat > "$d/src/$dir/BridgeInfo.java" <<EOF
package $pkg.bridge;
public final class BridgeInfo {
    public static void main(String[] args) { System.out.println("bridge=$2"); System.out.println("takx=$3"); }
}
EOF
  if [ -n "${PKG:-}" ]; then printf 'TAKX-Reactive-Package: %s\n' "$PKG" >"$d/manifest"; else : >"$d/manifest"; fi
  javac -d "$d/out" "$d/src/$dir/BridgeInfo.java" && mkdir -p "$(dirname "$1")" && jar cfm "$1" "$d/manifest" -C "$d/out" .
}

# fake_runtime_jar <jar> <version>: the runtime library (#304). BUILD=release|dev (default: dev for a *-dev.jar), API
# (the host API level in the manifest and RuntimeBuildInfo.HOST_API, default 2), CLASS_API (HOST_API alone), HOOK=0|1
# (PanelTestHook.class; default: in a dev jar only) and EXTRA (more entries, e.g. lib/x.jar) change it.
fake_runtime_jar() {
  local d build hook api; d=$(mktemp -d "$WORK/jar.XXXX")
  case "$1" in *-dev.jar) build=${BUILD:-dev} ;; *) build=${BUILD:-release} ;; esac
  hook=${HOOK:-$([ "$build" = dev ] && echo 1 || echo 0)}
  api=${API-2}
  mkdir -p "$d/src/dev/atakreactive/takx/runtime" "$d/out"; add_license "$d/out"
  cat > "$d/src/dev/atakreactive/takx/runtime/RuntimeBuildInfo.java" <<EOF
package dev.atakreactive.takx.runtime;
final class RuntimeBuildInfo {
    static final String VERSION = "$2";
    static final boolean RELEASE = $([ "$build" = release ] && echo true || echo false);
    static final int HOST_API = ${CLASS_API:-${api:-2}};
    private RuntimeBuildInfo() {}
}
EOF
  if [ "$hook" = 1 ]; then
    printf 'package dev.atakreactive.takx.runtime;\nfinal class PanelTestHook {}\n' > "$d/src/dev/atakreactive/takx/runtime/PanelTestHook.java"
  fi
  { printf 'TAKX-Reactive-Build: %s\n' "$build"; [ -z "$api" ] || printf 'TAKX-Reactive-JavaFX-Api: %s\n' "$api"; } > "$d/manifest"
  for e in ${EXTRA:-}; do mkdir -p "$d/out/$(dirname "$e")" && printf x > "$d/out/$e"; done
  javac -d "$d/out" "$d/src/dev/atakreactive/takx/runtime/"*.java && mkdir -p "$(dirname "$1")" && jar cfm "$1" "$d/manifest" -C "$d/out" .
}

# fake_host_jar <jar> <host version>: the JavaFX host (#301): HostBuildInfo, the TakxJavaFx facade, the manifest (LEVEL,
# default host-api.txt's highest; MF_VERSION, default the version) and OpenJFX's linux jars and win overlays under lib/
# (SKIP: entries left out; EXTRA: more entries).
fake_host_jar() {
  local d level fx=21.0.5 m e; d=$(mktemp -d "$WORK/jar.XXXX")
  level=${LEVEL-$(sed -n 's/^level \([0-9][0-9]*\) .*/\1/p' "$REPO/javafx-host/api/host-api.txt" | sort -n | tail -1)}
  mkdir -p "$d/src/dev/atakreactive/takx/javafx" "$d/out"; add_license "$d/out"
  cat > "$d/src/dev/atakreactive/takx/javafx/HostBuildInfo.java" <<EOF
package dev.atakreactive.takx.javafx;
final class HostBuildInfo {
    static final String VERSION = "$2";
    static final String OPENJFX_VERSION = "$fx";
    private HostBuildInfo() {}
}
EOF
  printf 'package dev.atakreactive.takx.javafx;\npublic final class TakxJavaFx {}\n' > "$d/src/dev/atakreactive/takx/javafx/TakxJavaFx.java"
  javac -d "$d/out" "$d/src/dev/atakreactive/takx/javafx/"*.java || return 1
  for m in base graphics controls media web swing; do mkdir -p "$d/out/lib" && printf x > "$d/out/lib/javafx-$m-$fx-linux.jar"; done
  for m in graphics media web; do printf x > "$d/out/lib/javafx-$m-$fx-win-overlay.jar"; done
  for e in ${SKIP:-}; do rm -f "$d/out/$e"; done
  for e in ${EXTRA:-}; do mkdir -p "$d/out/$(dirname "$e")" && printf x > "$d/out/$e"; done
  { printf 'Implementation-Version: %s\nTAKX-Reactive-JavaFX-Host-Version: %s\n' "${MF_VERSION:-$2}" "${MF_VERSION:-$2}"
    [ -z "$level" ] || printf 'TAKX-Reactive-JavaFX-Api-Level: %s\nTAKX-Reactive-OpenJFX-Version: %s\n' "$level" "$fx"; } > "$d/manifest"
  mkdir -p "$(dirname "$1")" && jar cfm "$1" "$d/manifest" -C "$d/out" .
}

# fake_plugin_jar <jar> <version>: the Gradle plugin's PluginBuildInfo, with cli/LICENSE as META-INF/LICENSE (the plugin
# carries the CLI's licence, #262) unless NO_LICENSE=1.
fake_plugin_jar() {
  local d; d=$(mktemp -d "$WORK/jar.XXXX")
  mkdir -p "$d/src/dev/atakreactive/takx/gradle" "$d/out"
  [ -n "${NO_LICENSE:-}" ] || { mkdir -p "$d/out/META-INF" && cp "$REPO/cli/LICENSE" "$d/out/META-INF/LICENSE"; }
  cat > "$d/src/dev/atakreactive/takx/gradle/PluginBuildInfo.java" <<EOF
package dev.atakreactive.takx.gradle;
final class PluginBuildInfo {
    static final String VERSION = "$2";
    static final String TAKX_VERSION = "$TAKX";
    private PluginBuildInfo() {}
}
EOF
  javac -d "$d/out" "$d/src/dev/atakreactive/takx/gradle/PluginBuildInfo.java" && mkdir -p "$(dirname "$1")" && jar cf "$1" -C "$d/out" .
}

# ---------------------------------------------------------------------------------------------------------- fixture

TEMPLATE="$WORK/template"
build_template() {
  local t="$TEMPLATE"
  mkdir -p "$t/example" "$t/lib" "$t/runtime" "$t/gradle-plugin" "$t/sdk" "$t/cli/src"
  cp "$REPO/version.txt" "$REPO/build.gradle" "$t/"
  # The JavaFX host's version, API file (#310) and build file: publish-coords.sh lists it at its own version (#311).
  mkdir -p "$t/javafx-host/api" && cp "$REPO/javafx-host/version.txt" "$REPO/javafx-host/build.gradle" "$t/javafx-host/" && cp "$REPO/javafx-host/api/host-api.txt" "$t/javafx-host/api/"
  [ -f "$REPO/license.txt" ] && cp "$REPO/license.txt" "$t/"
  cp "$REPO/LICENSE" "$t/"
  # README.md's status line (readme-status): the fixture's says version.txt is in development, as on a release branch.
  printf '# takx-reactive\n\n> **Status: %s in development; 0.0.1 is released.**\n> - more\n' "$V" > "$t/README.md"
  cp "$REPO/example/version.txt" "$t/example/"
  cp "$REPO/lib/build.gradle" "$t/lib/"
  cp "$REPO/runtime/build.gradle" "$t/runtime/"
  # The takx-reactive Gradle plugin (#262): its build file and source, which the scaffold check reads (#265).
  mkdir -p "$t/gradle-plugin/src" && cp "$REPO/gradle-plugin/build.gradle" "$t/gradle-plugin/" && cp -r "$REPO/gradle-plugin/src/main" "$t/gradle-plugin/src/"
  for p in sdk cli; do cp -r "$REPO/$p/package.json" "$REPO/$p/package-lock.json" "$REPO/$p/LICENSE" "$REPO/$p/dist" "$t/$p/"; done
  cp -r "$REPO/cli/src/templates" "$t/cli/src/"
  cp "$REPO/cli/THIRD-PARTY-NOTICES" "$t/cli/"
  mkdir -p "$t/scripts" && cp "$REPO/scripts/license-pack.mjs" "$REPO/scripts/license-ids.json" "$t/scripts/"
  # The SDK's prepack rebuilds dist/ with tsup, which the fixture doesn't have (and must not undo the mutations);
  # it keeps #100's licence hook.
  node -e 'const f=process.argv[1], fs=require("fs"); const j=JSON.parse(fs.readFileSync(f));
    j.scripts.prepack = "node ../scripts/license-pack.mjs prepack";
    fs.writeFileSync(f, JSON.stringify(j, null, 2) + "\n");' "$t/sdk/package.json"
  fake_bridge_jar "$t/lib/build/libs/takx-bridge-$V.jar" "$V" "$TAKX"
  fake_runtime_jar "$t/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$V"
  fake_runtime_jar "$t/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" "$V"
  fake_host_jar "$t/javafx-host/build/libs/plugin.takx-reactive-javafx-$HV.jar" "$HV"
  PKG=takxr.takx_reactive_example fake_bridge_jar "$t/example/build/libs/plugin.takx-reactive-example-0.1.0.jar" "$V" "$TAKX"
  fake_plugin_jar "$t/gradle-plugin/build/libs/gradle-plugin-$V.jar" "$V"
}

FX=''
fresh() { FX="$WORK/fx.$RANDOM$RANDOM"; cp -r "$TEMPLATE" "$FX"; }
setjson() { # <file> <js statement on j>
  node -e 'const f=process.argv[1], fs=require("fs"); const j=JSON.parse(fs.readFileSync(f)); (0,eval)("(j)=>{"+process.argv[2]+"}")(j);
    fs.writeFileSync(f, JSON.stringify(j, null, 2) + "\n");' "$1" "$2"
}

# ---------------------------------------------------------------------------------------------------------- harness

PASSED=0
FAILED=0
OUT="$WORK/out"
ok() { PASSED=$((PASSED + 1)); echo "  ok   $1"; }
ko() { FAILED=$((FAILED + 1)); echo "  FAIL $1"; sed 's/^/       | /' "$OUT"; }

# expect_fail <name> <check> <message substring>: on the current fixture, <check> exits 1 and prints the message.
expect_fail() {
  "$CHECK" --root "$FX" "$2" >"$OUT" 2>&1; local code=$?
  if [ $code -eq 1 ] && grep -qF -- "$3" "$OUT"; then ok "$1"; else ko "$1 (exit $code, expected 1 and: $3)"; fi
}
# expect_pass <name> <check...>
expect_pass() {
  local name=$1; shift
  "$CHECK" --root "$FX" "$@" >"$OUT" 2>&1; local code=$?
  if [ $code -eq 0 ]; then ok "$name"; else ko "$name (exit $code, expected 0)"; fi
}

build_template

echo "baseline"
fresh; expect_pass "the untouched fixture passes every check" all
"$CHECK" --root "$FX" nope >"$OUT" 2>&1; [ $? -eq 2 ] && ok "an unknown check is a usage error (exit 2)" || ko "an unknown check is a usage error (exit 2)"

echo "versions"
fresh; echo "0.1" > "$FX/version.txt"
expect_fail "version.txt not major.minor.patch" versions 'version.txt is "0.1", not major.minor.patch'
fresh; echo "01.2.3" > "$FX/version.txt"
expect_fail "version.txt with a leading zero" versions 'version.txt is "01.2.3"'
fresh; echo "0.2.0+build.5" > "$FX/version.txt"
expect_fail "version.txt with build metadata" versions 'not major.minor.patch'
fresh; echo "0.2.0-rc.01" > "$FX/version.txt"
expect_fail "a pre-release number with a leading zero" versions 'pre-release identifier "01" has a leading zero'
fresh; echo "0.2.0-01" > "$FX/version.txt"
expect_fail "a numeric pre-release with a leading zero" versions 'pre-release identifier "01" has a leading zero'
fresh; echo "0.2.0-SNAPSHOT" > "$FX/version.txt"
expect_fail "version.txt a SNAPSHOT" versions "a SNAPSHOT can't be published"
fresh; setjson "$FX/sdk/package.json" 'j.version = "0.0.9"'
expect_fail "sdk/package.json differs" versions 'sdk/package.json version is "0.0.9"'
fresh; setjson "$FX/cli/package.json" 'j.version = "0.0.9"'
expect_fail "cli/package.json differs" versions 'cli/package.json version is "0.0.9"'
fresh; setjson "$FX/sdk/package-lock.json" 'j.version = "0.0.9"'
expect_fail "sdk/package-lock.json version differs" versions 'sdk/package-lock.json version is "0.0.9"'
fresh; setjson "$FX/cli/package-lock.json" 'j.packages[""].version = "0.0.9"'
expect_fail "cli/package-lock.json packages[\"\"] differs" versions 'cli/package-lock.json packages[""].version is "0.0.9"'
fresh; echo "0.2.0-rc.10.0a" > "$FX/version.txt"
for p in sdk cli; do
  setjson "$FX/$p/package.json" 'j.version = "0.2.0-rc.10.0a"'
  setjson "$FX/$p/package-lock.json" 'j.version = "0.2.0-rc.10.0a"; j.packages[""].version = "0.2.0-rc.10.0a"'
done
expect_pass "a pre-release everywhere passes" versions

echo "example-version"
fresh; echo "1.0" > "$FX/example/version.txt"
expect_fail "example/version.txt not semver" example-version 'example/version.txt is "1.0"'

echo "readme-status (#183)"
status() { sed -i "s|^> \*\*Status:.*|> **Status: $1**|" "$FX/README.md"; }
fresh; printf '# takx-reactive\n\n> **Status: 0.1.0, not released yet.**\n> - Nothing is published.\n' > "$FX/README.md"
expect_fail "the 0.1.0-era status line fails (#148)" readme-status "doesn't name version.txt's $V"
expect_fail "...and says why" readme-status "says a version isn't released"
fresh; status "$V, not released yet."; expect_fail "naming version.txt but \"not released\" fails" readme-status "says a version isn't released"
fresh; status "$V is unreleased."; expect_fail "\"unreleased\" fails" readme-status "says a version isn't released"
fresh; status "0.0.1, released."; expect_fail "an older released version fails" readme-status "doesn't name version.txt's $V"
fresh; status "1$V, released."; expect_fail "a longer version (1$V) isn't version.txt" readme-status "doesn't name version.txt's $V"
fresh; status "$V-rc.1, released."; expect_fail "a pre-release of it isn't version.txt" readme-status "doesn't name version.txt's $V"
fresh; status "$V.1, released."; expect_fail "$V.1 isn't version.txt" readme-status "doesn't name version.txt's $V"
fresh; sed -i '/Status:/d' "$FX/README.md"; expect_fail "no status line fails" readme-status "README.md has no status line"
fresh; rm "$FX/README.md"; expect_fail "no README.md fails" readme-status "README.md has no status line"
fresh; expect_pass "\"<V> in development; <older> is released\" passes" readme-status
grep -qF "says $V is in development; a publish run fails (readme-released)" "$OUT" && ok "...with a notice that a publish run fails" \
  || ko "...with a notice that a publish run fails"
fresh; status "$V, released."; expect_pass "\"<V>, released.\" passes" readme-status
fresh; expect_fail "readme-released: \"in development\" fails" readme-released "still says $V is in development"
fresh; status "$V in progress."; expect_fail "readme-released: \"in progress\" fails" readme-released "still says $V is in development"
fresh; status "0.1.0, not released yet."; expect_fail "readme-released: the stale line fails" readme-released "doesn't name version.txt's $V"
fresh; status "$V, released."; expect_pass "readme-released: \"<V>, released.\" passes" readme-released
cp "$REPO/README.md" "$FX/README.md"; expect_pass "this repo's README.md passes readme-status" readme-status

echo "sdk-dist"
fresh; sed -i "s/SDK_VERSION = true ? \"$V\"/SDK_VERSION = true ? \"0.0.0\"/" "$FX/sdk/dist/index.cjs"
expect_fail "CJS SDK_VERSION differs" sdk-dist 'sdk/dist/index.cjs stamps SDK_VERSION 0.0.0'
fresh; sed -i 's/SDK_VERSION = true ? "[^"]*"/SDK_VERSION = __X__/' "$FX/sdk/dist/index.js"
expect_fail "ESM SDK_VERSION unstamped" sdk-dist 'sdk/dist/index.js has no SDK_VERSION stamp'
fresh; rm "$FX/sdk/dist/index.js"
expect_fail "SDK not built" sdk-dist 'sdk/dist/index.js is missing'

echo "cli-dist"
fresh; sed -i "s/^var CLI_VERSION = \"$V\";/var CLI_VERSION = \"0.0.9\";/" "$FX/cli/dist/index.cjs"
expect_fail "the built CLI's --version differs" cli-dist "the built CLI's --version prints \"0.0.9\""
fresh; sed -i 's/return `${BIN_NAME} v${CLI_VERSION}`;/return `${BIN_NAME} v0.0.0`;/' "$FX/cli/dist/index.cjs"
expect_fail "the built CLI's banner differs" cli-dist "the built CLI's banner is \"takx-reactive v0.0.0\""
fresh; setjson "$FX/cli/package.json" 'j.name = "@takx-reactive/cli-renamed"'
expect_fail "the CLI's npx hint names another package" cli-dist 'npx @takx-reactive/cli-renamed@latest'
fresh; rm "$FX/cli/dist/index.cjs"
expect_fail "CLI not built" cli-dist 'cli/dist/index.cjs is missing'

echo "cli-pin"
# The pin is what tsup's define inlines (cli/tsup.config.ts, TAKX_REACTIVE_JAVAFX_HOST_SHA256); a release build has a hex.
# Its expected value is the host Central serves (#311): CLI_PIN_EXPECTED (publish.yml sets it from
# publish-release-assets.sh host-sha256), else the staged bundle's takx-javafx jar. Never javafx-host/build/libs.
HV=$(tr -d '[:space:]' < "$REPO/javafx-host/version.txt")
STAGED_HOST=build/staging-deploy/dev/atakreactive/takx-javafx/$HV/takx-javafx-$HV.jar
BUILT_HOST=javafx-host/build/libs/plugin.takx-reactive-javafx-$HV.jar
HOST_JAR=$BUILT_HOST  # the built host, as host-jar (#310) checks it
pin_cli() { sed -i -E "s/^var JAVAFX_HOST_SHA256_PIN = .*;/var JAVAFX_HOST_SHA256_PIN = $1;/" "$FX/cli/dist/index.cjs"; }
put_host() { # <path in the fixture> <content>
  mkdir -p "$(dirname "$FX/$1")"
  printf '%s' "$2" > "$FX/$1"
}
STAGED_SUM=$(printf 'staged host' | sha256sum | cut -d' ' -f1)
fresh; pin_cli null; put_host "$STAGED_HOST" 'staged host'
expect_fail "a CLI built without a pin" cli-pin "the built CLI pins no sha256 for plugin.takx-reactive-javafx-$HV.jar"
fresh; pin_cli "\"$STAGED_SUM\""; put_host "$STAGED_HOST" 'staged host'
expect_pass "a CLI pinned to the staged host's sha256" cli-pin
grep -qF "($STAGED_HOST)" "$OUT" && ok "  ... and it names the staged jar as the source" || ko "cli-pin doesn't name the staged jar"
fresh; pin_cli "\"$STAGED_SUM\""; put_host "$STAGED_HOST" 'another host'
expect_fail "a CLI pinned to another jar's sha256" cli-pin "pins plugin.takx-reactive-javafx-$HV.jar to $STAGED_SUM, but $STAGED_HOST is"
# A host a Gradle build left in build/libs is not what Central serves: it never counts (#307's interim source, #311).
fresh; pin_cli "\"$STAGED_SUM\""; put_host "$BUILT_HOST" 'staged host'
expect_fail "only a built host in javafx-host/build/libs, nothing staged" cli-pin "$STAGED_HOST is missing: stage the bundle first"
fresh; pin_cli "\"$STAGED_SUM\""; put_host "$STAGED_HOST" 'staged host'; put_host "$BUILT_HOST" 'another host'
expect_pass "a built host with other bytes beside the staged one doesn't matter" cli-pin
fresh; pin_cli "\"$STAGED_SUM\""
CLI_PIN_EXPECTED=$STAGED_SUM expect_pass "CLI_PIN_EXPECTED (publish.yml: host-sha256) equal to the pin, nothing staged" cli-pin
CLI_PIN_EXPECTED=$(printf x | sha256sum | cut -d' ' -f1) expect_fail "CLI_PIN_EXPECTED differs from the pin" cli-pin 'but $CLI_PIN_EXPECTED is'
put_host "$STAGED_HOST" 'another host'
CLI_PIN_EXPECTED=$STAGED_SUM expect_pass "CLI_PIN_EXPECTED wins over the staged jar (resume-npm: Central's bytes)" cli-pin
fresh; pin_cli "\"$STAGED_SUM\""; put_host "$STAGED_HOST" 'staged host'; rm "$FX/javafx-host/version.txt"
expect_fail "no javafx-host/version.txt" cli-pin 'javafx-host/version.txt is missing or empty'

echo "scaffold"
PLUGIN_SRC=gradle-plugin/src/main/java/dev/atakreactive/takx/gradle/TakxReactivePlugin.java
fresh; sed -i 's/"dev\.atakreactive:takx-bridge:"/"dev.atakreactive:takx-bridge-x:"/' "$FX/$PLUGIN_SRC"
expect_fail "the Gradle plugin depends on an unpublished artifact" scaffold "the Gradle plugin references dev.atakreactive:takx-bridge-x, which the build doesn't publish"
expect_fail "the Gradle plugin lacks the bridge" scaffold "the Gradle plugin doesn't depend on dev.atakreactive:takx-bridge"
fresh; sed -i "s/^version = rootProject.repoVersion$/version = '0.0.9'/" "$FX/gradle-plugin/build.gradle"
expect_fail "the Gradle plugin isn't at version.txt" scaffold "gradle-plugin/build.gradle doesn't take its version from version.txt"
fresh; sed -i "s/id = 'dev.atakreactive.takx-reactive'/id = 'dev.atakreactive.other'/" "$FX/gradle-plugin/build.gradle"
expect_fail "the build publishes no takx-reactive Gradle plugin" scaffold "the build publishes no Gradle plugin dev.atakreactive.takx-reactive"
expect_fail "the scaffold applies an unpublished plugin" scaffold "the scaffold applies the Gradle plugin dev.atakreactive.takx-reactive, which the build doesn't publish"
# T: the fresh fixture's templates (set after each fresh).
fresh; T=$FX/cli/dist/templates/plugin; printf '// old\n' > "$T/takx-reactive.gradle"
expect_fail "the scaffold still has takx-reactive.gradle" scaffold "the scaffold has takx-reactive.gradle"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s|^\(        mavenLocal .*\) // @if:local$|\\1|" "$T/settings.gradle.tmpl"
expect_fail "a non-local scaffold's settings.gradle uses ~/.m2 (the @if:local tag lost)" scaffold "a non-local scaffold's settings.gradle resolves from mavenLocal()"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s/version takxReactiveVersion$/version '0.0.9'/" "$T/settings.gradle.tmpl"
expect_fail "settings.gradle pins the plugin to another version" scaffold 'resolves the Gradle plugin dev.atakreactive.takx-reactive at version "0.0.9"'
expect_fail "settings.gradle doesn't use takxReactive.version" scaffold "settings.gradle doesn't resolve dev.atakreactive.takx-reactive at takxReactive.version"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s/version takxReactiveVersion$/version '$V'/" "$T/settings.gradle.tmpl"
expect_fail "a literal version, even the right one, isn't takxReactive.version" scaffold "settings.gradle doesn't resolve dev.atakreactive.takx-reactive at takxReactive.version"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s/gradleProperty('takxReactive.version')/gradleProperty('other.version')/" "$T/settings.gradle.tmpl"
expect_fail "settings.gradle reads another property" scaffold "settings.gradle doesn't resolve dev.atakreactive.takx-reactive at takxReactive.version"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s/^    id 'dev.atakreactive.takx-reactive'$/    id 'java'/" "$T/build.gradle.tmpl"
expect_fail "build.gradle doesn't apply the plugin" scaffold "build.gradle doesn't apply the Gradle plugin dev.atakreactive.takx-reactive by id"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s/^    id 'dev.atakreactive.takx-reactive'$/&\n    id 'dev.atakreactive.extras' version '0.0.9'/" "$T/build.gradle.tmpl"
expect_fail "build.gradle applies another, unpublished plugin" scaffold "the scaffold applies the Gradle plugin dev.atakreactive.extras, which the build doesn't publish"
expect_fail "build.gradle applies a plugin at another version" scaffold 'resolves the Gradle plugin dev.atakreactive.extras at version "0.0.9"'
addep() { sed -i "s|^dependencies {$|&\n    $1|" "$T/build.gradle.tmpl"; }
fresh; T=$FX/cli/dist/templates/plugin; addep "implementation 'dev.atakreactive:takx-extras:$V'"
expect_fail "the scaffold depends on an unpublished artifact" scaffold "references dev.atakreactive:takx-extras, which the build doesn't publish"
fresh; T=$FX/cli/dist/templates/plugin; addep "compileOnly 'dev.atakreactive:takx-runtime:0.0.9'"
expect_fail "the scaffold pins the runtime to another version" scaffold "references dev.atakreactive:takx-runtime:0.0.9, not version $V"
fresh; T=$FX/cli/dist/templates/plugin; addep "implementation group: 'dev.atakreactive', name: 'takx-extras', version: takxReactiveVersion"
expect_fail "map notation: an unpublished artifact" scaffold "references dev.atakreactive:takx-extras (map notation), which the build doesn't publish"
fresh; T=$FX/cli/dist/templates/plugin; addep "implementation group: 'dev.atakreactive', name: 'takx-bridge', version: '0.0.9'"
expect_fail "map notation: another version" scaffold 'dev.atakreactive:takx-bridge at version "0.0.9" (map notation)'
fresh; T=$FX/cli/dist/templates/plugin; addep "implementation group: 'dev.atakreactive', name: 'takx-bridge', version: takxReactiveVersion"
expect_pass "map notation: a published artifact at takxReactiveVersion passes" scaffold
fresh; T=$FX/cli/dist/templates/plugin; addep "implementation([group: 'dev.atakreactive'] + extras)"
expect_fail "map notation without a name" scaffold "has a dev.atakreactive dependency without a name"
fresh; T=$FX/cli/dist/templates/plugin; addep "configurations.all { resolutionStrategy.eachDependency { d -> if (d.requested.group == 'dev.atakreactive') d.useVersion '0.0.9' } }"
expect_fail "a version override on the group" scaffold "overrides dependency resolution, which can repoint dev.atakreactive"
fresh; T=$FX/cli/dist/templates/plugin; addep "configurations.all { resolutionStrategy.dependencySubstitution { substitute module('dev.atakreactive:takx-bridge') using module('dev.other:x:1') } }"
expect_fail "a module substitution" scaffold "overrides dependency resolution"
fresh; T=$FX/cli/dist/templates/plugin; addep "def g = 'dev.atakreactive'"
expect_fail "an unreadable use of the group" scaffold "uses dev.atakreactive in a way this check can't read: def g = 'dev.atakreactive'"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "/artifactId = 'takx-runtime-dev'/d" "$FX/runtime/build.gradle"
expect_fail "the CLI's dev runtime isn't published" scaffold "references dev.atakreactive:takx-runtime-dev, which the build doesn't publish"
fresh; T=$FX/cli/dist/templates/plugin; sed -i "s/group = 'dev.atakreactive'/group = 'dev.other'/" "$FX/build.gradle"
expect_fail "the build publishes another group" scaffold 'build.gradle publishes group "dev.other"'
fresh; T=$FX/cli/dist/templates/plugin; sed -i 's/{{takxReactiveVersion}}/0.0.9/' "$FX/cli/dist/templates/plugin/gradle.properties.tmpl"
expect_fail "gradle.properties builds against another version" scaffold 'takxReactive.version="0.0.9"'
fresh; T=$FX/cli/dist/templates/plugin; sed -i 's/^takxReactive.mavenLocal=true # @if:local$/takxReactive.mavenLocal=true/' "$FX/cli/dist/templates/plugin/gradle.properties.tmpl"
expect_fail "a non-local scaffold uses ~/.m2" scaffold 'a non-local scaffold sets takxReactive.mavenLocal=true'
fresh; T=$FX/cli/dist/templates/plugin; sed -i 's/"{{sdkDependency}}"/"^{{sdkDependency}}"/' "$FX/cli/dist/templates/plugin/web/package.json.tmpl"
expect_fail "the SDK dependency is a range" scaffold "expected exactly \"$V\""
fresh; T=$FX/cli/dist/templates/plugin; TAKX_REACTIVE_LOCAL="$REPO" expect_pass "TAKX_REACTIVE_LOCAL in the environment doesn't make it a local scaffold" scaffold

echo "pack"
fresh; echo 'test("x")' > "$FX/sdk/dist/index.test.js"
expect_fail "the SDK ships a test" pack "sdk's npm package ships a test file: dist/index.test.js"
fresh; echo 'X=1' > "$FX/cli/dist/.env"
expect_fail "the CLI ships a .env" pack "cli's npm package ships a key or credentials file: dist/.env"
for f in id_rsa server.pem tls.key key.p12 release.jks credentials.json secrets.json .git-credentials .aws/credentials .netrc .env.production; do  # (npm itself never packs .npmrc)
  fresh; mkdir -p "$(dirname "$FX/cli/dist/$f")"; echo x > "$FX/cli/dist/$f"
  expect_fail "the CLI ships dist/$f" pack "cli's npm package ships a key or credentials file: dist/$f"
done
fresh; echo x > "$FX/cli/dist/templates/bundle.zip"
expect_fail "the CLI ships a zip" pack "cli's npm package ships an archive: dist/templates/bundle.zip"
fresh; mkdir -p "$FX/cli/dist/templates/takx" && echo jar > "$FX/cli/dist/templates/takx/platform-$TAKX.jar"
expect_fail "the CLI ships a TAKX jar" pack "cli's npm package ships the TAKX folder: dist/templates/takx/platform-$TAKX.jar"
fresh; echo jar > "$FX/cli/dist/templates/plugin/fake-takx-core-1.0.jar"
expect_fail "the CLI ships a jar" pack "cli's npm package ships an archive: dist/templates/plugin/fake-takx-core-1.0.jar"
fresh; mkdir -p "$FX/sdk/src" && echo 'export {}' > "$FX/sdk/src/index.ts"; setjson "$FX/sdk/package.json" 'j.files.push("src")'
expect_fail "the SDK ships sources" pack "sdk's npm package ships sources: src/index.ts"
# The TAKX jar list is private (#140): a synthetic one stands in for it here.
FAKE_LIST="$WORK/fake-takx-jars.txt"
cat > "$FAKE_LIST" <<LIST
takx-version $TAKX
jar platform-$TAKX.jar
 fake/takx/api/
jar fake-takx-core-1.0.jar
 fake/takx/core/
 fake/takx/core/impl/
LIST
fresh; mkdir -p "$FX/cli/dist/templates/plugin/gradle/takx-reactive"; cp "$FAKE_LIST" "$FX/cli/dist/templates/plugin/gradle/takx-reactive/takx-jars-$TAKX.txt"
expect_fail "the CLI ships a TAKX jar list (no list at hand)" pack "cli's npm package ships a TAKX jar list: dist/templates/plugin/gradle/takx-reactive/takx-jars-$TAKX.txt"
fresh; cp "$FAKE_LIST" "$FX/cli/dist/templates/notes.txt"
expect_fail "the CLI ships a list under another name" pack "cli's npm package ships a TAKX jar list: dist/templates/notes.txt has a takx-version line"
fresh; echo '// see fake/takx/core/impl/ for why' >> "$FX/cli/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_fail "the CLI names a directory from the list" pack "cli's npm package names TAKX jars or package directories from the TAKX jar list: dist/index.cjs (1 line(s)"
fresh; echo 'module.exports.x = "fake-takx-core-1.0.jar";' >> "$FX/sdk/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_fail "the SDK names a jar from the list" pack "sdk's npm package names TAKX jars or package directories from the TAKX jar list: dist/index.cjs"
fresh; mkdir -p "$FX/takx"; cp "$FAKE_LIST" "$FX/takx/takx-jars-$TAKX.txt"; echo '// fake/takx/core/' >> "$FX/cli/dist/index.cjs"
expect_fail "the list in takx/ is used without TAKX_JAR_LIST" pack "cli's npm package names TAKX jars or package directories"
grep -qF 'fake/takx/core/' "$OUT" && ko "the failure printed the matched name" || ok "the failure doesn't print what matched"
fresh; echo 'const k = "fake.takx.core.impl.Thing";' >> "$FX/cli/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_fail "the CLI names a listed package in dotted form" pack "cli's npm package names TAKX jars or package directories from the TAKX jar list: dist/index.cjs"
fresh; echo 'const j = "fake-takx-core.jar";' >> "$FX/cli/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_fail "the CLI names a listed jar without its version" pack "cli's npm package names TAKX jars"
fresh; echo 'const r = /(platform|fake-takx-core)-[0-9.]+\.jar$/;' >> "$FX/cli/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_fail "the CLI names a listed jar in a regex alternation" pack "cli's npm package names TAKX jars"
fresh; echo 'import "fake.takx.api.Plugin"; // a compile jar package, dotted' >> "$FX/cli/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_pass "a compile jar's package in dotted form is allowed" pack
fresh; echo '// fake/takx/api/ (a compile jar: public API)' >> "$FX/cli/dist/index.cjs"
TAKX_JAR_LIST="$FAKE_LIST" expect_pass "the compile jars' directories are allowed" pack
fresh
TAKX_JAR_LIST="$FAKE_LIST" expect_pass "clean packages pass against the list" pack
grep -qF 'checked both packages against the TAKX jar list (2 jars)' "$OUT" && ok "  ...and say so" || ko "no 'checked against the list' note"
fresh; rm "$FX/cli/dist/templates/plugin/web/vite.config.ts"
expect_fail "the CLI lacks a template file" pack "cli's npm package is missing dist/templates/plugin/web/vite.config.ts"
fresh; rm "$FX/sdk/dist/index.d.ts"
expect_fail "the SDK lacks its types" pack "sdk's npm package is missing dist/index.d.ts"
fresh; setjson "$FX/cli/package.json" 'j.version = "0.0.9"'
expect_fail "the CLI packs another version" pack "cli packs version \"0.0.9\""
# Per-component licences (#109): the fixture is licensed as the checkout is. pending <c>
# switches one component back, as scripts/set-license.sh <c> PENDING leaves it.
pending() {
  sed -i "s/^$1=.*/$1=PENDING/" "$FX/license.txt"
  [ "$1" = java ] || setjson "$FX/$1/package.json" 'j.license = "PENDING"; j.private = true'
}
fresh
expect_pass "each package ships its own LICENSE" pack
fresh; rm "$FX/sdk/LICENSE"
expect_fail "the SDK without its LICENSE" pack "sdk/LICENSE is not the MIT text"
# The packed file list is checked on its own too, here with the prepack licence hook removed.
fresh; rm "$FX/cli/LICENSE"; setjson "$FX/cli/package.json" 'delete j.scripts.prepack'
expect_fail "the CLI packing without its LICENSE" pack "cli's npm package is missing LICENSE"
fresh; rm "$FX/cli/THIRD-PARTY-NOTICES"
expect_fail "the CLI without the Gradle wrapper's notice" pack "cli's npm package is missing THIRD-PARTY-NOTICES"
fresh; cp "$REPO/LICENSE" "$FX/sdk/LICENSE"
expect_fail "the SDK shipping the GPL text under an MIT license" pack "sdk/LICENSE is not the MIT text"
fresh; setjson "$FX/cli/package.json" 'j.license = "GPL-3.0-only"'
expect_fail "cli/package.json disagreeing with license.txt" pack 'cli/package.json says "license": "GPL-3.0-only", license.txt says cli=MIT'
fresh; pending cli
expect_pass "a local run with cli=PENDING and private passes" pack
grep -qF 'cli/package.json is "private": true' "$OUT" && ok "  ... and reports private" || ko "a local run reports private"

echo "bridge-jar"
fresh; fake_bridge_jar "$FX/lib/build/libs/takx-bridge-$V.jar" 0.0.0 "$TAKX"
expect_fail "the bridge jar reports another version" bridge-jar 'the bridge jar reports bridge=0.0.0'
fresh; fake_bridge_jar "$FX/lib/build/libs/takx-bridge-$V.jar" "$V" 5.7.0
expect_fail "the bridge jar reports another TAKX" bridge-jar 'the bridge jar reports takx=5.7.0'
fresh; rm "$FX/lib/build/libs/takx-bridge-$V.jar"
expect_fail "the bridge jar isn't built" bridge-jar "takx-bridge-$V.jar is missing"
fresh; NO_LICENSE=1 fake_bridge_jar "$FX/lib/build/libs/takx-bridge-$V.jar" "$V" "$TAKX"
expect_fail "the bridge jar without META-INF/LICENSE" bridge-jar "the bridge jar has no META-INF/LICENSE"
pending java
expect_pass "  ... is fine while java=PENDING" bridge-jar

echo "runtime-jars"
fresh; fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" 0.0.0
expect_fail "the dev runtime reports another version" runtime-jars "the dev runtime jar's RuntimeBuildInfo has"
fresh; fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" unknown
expect_fail "the release runtime reports another version" runtime-jars "the release runtime jar's RuntimeBuildInfo has"
fresh; rm "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar"
expect_fail "the release runtime isn't built" runtime-jars "plugin.takx-reactive-runtime-$V.jar is missing"
fresh; NO_LICENSE=1 fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" "$V"
expect_fail "the dev runtime without META-INF/LICENSE" runtime-jars "the dev runtime jar has no META-INF/LICENSE"
fresh; BUILD=dev fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$V"
expect_fail "the release runtime stamped as a dev build" runtime-jars "the release runtime jar says TAKX-Reactive-Build: dev, expected release"
fresh; HOOK=1 fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$V"
expect_fail "the release runtime with the panel test hook (#150)" runtime-jars "the release runtime jar contains the panel test hook"
fresh; HOOK=0 fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" "$V"
expect_fail "the dev runtime without the panel test hook" runtime-jars "the dev runtime jar lacks the panel test hook"
fresh; EXTRA="lib/javafx-web-21.0.5-linux.jar" fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$V"
expect_fail "the runtime library bundling OpenJFX (#304)" runtime-jars "the release runtime jar carries JavaFX or JavaFX host files"
fresh; EXTRA="dev/atakreactive/takx/javafx/TakxJavaFx.class" fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" "$V"
expect_fail "the runtime library carrying the JavaFX host" runtime-jars "the dev runtime jar carries JavaFX or JavaFX host files"
fresh; API='' fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$V"
expect_fail "the runtime without TAKX-Reactive-JavaFX-Api" runtime-jars "the release runtime jar has no TAKX-Reactive-JavaFX-Api"
fresh; API=1 CLASS_API=2 fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$V"
expect_fail "the manifest's host API isn't RuntimeBuildInfo.HOST_API" runtime-jars "its manifest says TAKX-Reactive-JavaFX-Api: 1"
fresh; API=$((HOST_LEVEL + 1)) fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" "$V"
expect_fail "the runtime needs a host API this checkout's host doesn't have" runtime-jars "needs JavaFX host API $((HOST_LEVEL + 1)), javafx-host/api/host-api.txt only goes up to $HOST_LEVEL"
fresh; rm "$FX/javafx-host/api/host-api.txt"
expect_fail "no host-api.txt to check the runtime's level against" runtime-jars "javafx-host/api/host-api.txt is missing or has no level"

echo "host-jar"
fresh; fake_host_jar "$FX/$HOST_JAR" 0.9.0
expect_fail "the host's HostBuildInfo reports another version" host-jar "the JavaFX host jar's HostBuildInfo has"
fresh; MF_VERSION=0.9.0 fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host's manifest names another version" host-jar "the JavaFX host jar says TAKX-Reactive-JavaFX-Host-Version: 0.9.0"
fresh; LEVEL=$((HOST_LEVEL + 1)) fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host declares an API level host-api.txt doesn't have" host-jar "TAKX-Reactive-JavaFX-Api-Level: $((HOST_LEVEL + 1)), javafx-host/api/host-api.txt's highest level is $HOST_LEVEL"
fresh; LEVEL='' fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host without an API level" host-jar "the JavaFX host jar says TAKX-Reactive-JavaFX-Api-Level: ,"
fresh; SKIP="lib/javafx-web-21.0.5-win-overlay.jar" fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host without Windows WebKit (#102)" host-jar "no lib/javafx-web-*-win-overlay.jar"
fresh; SKIP="lib/javafx-graphics-21.0.5-linux.jar" fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host without Linux graphics" host-jar "no lib/javafx-graphics-*-linux.jar"
fresh; SKIP="dev/atakreactive/takx/javafx/TakxJavaFx.class" fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host without its facade" host-jar "has no TakxJavaFx"
fresh; EXTRA="dev/atakreactive/takx/runtime/ReactiveRuntime.class" fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host carrying the runtime (each plugin bundles its own, #298)" host-jar "carries the takx-reactive runtime or bridge"
fresh; rm "$FX/$HOST_JAR"
expect_fail "the host jar isn't built" host-jar "plugin.takx-reactive-javafx-$HV.jar is missing"
fresh; echo "1.0" > "$FX/javafx-host/version.txt"
expect_fail "javafx-host/version.txt not semver" host-jar 'javafx-host/version.txt is "1.0"'
fresh; NO_LICENSE=1 fake_host_jar "$FX/$HOST_JAR" "$HV"
expect_fail "the host jar without META-INF/LICENSE" host-jar "the JavaFX host jar has no META-INF/LICENSE"
fresh; expect_pass "the host jar is checked by the jars group" jars
grep -qF "ok   [host-jar]" "$OUT" && ok "  ... host-jar ran in it" || ko "the jars group didn't run host-jar"

echo "jar checks without unzip (the Windows runners' Git Bash has none)"
fresh; CHECK_RELEASE_UNZIP=0 expect_pass "every jar check passes with the JDK's jar alone" jars
fresh; CHECK_RELEASE_UNZIP=0 HOOK=0 fake_runtime_jar "$FX/runtime/build/libs/plugin.takx-reactive-runtime-$V-dev.jar" "$V"
CHECK_RELEASE_UNZIP=0 expect_fail "  ... and still fails a wrong jar" runtime-jars "the dev runtime jar lacks the panel test hook"
fresh; NO_LICENSE=1 fake_host_jar "$FX/$HOST_JAR" "$HV"
CHECK_RELEASE_UNZIP=0 expect_fail "  ... and reads META-INF/LICENSE" host-jar "the JavaFX host jar has no META-INF/LICENSE"

echo "example-jar"
fresh; PKG=takxr.takx_reactive_example fake_bridge_jar "$FX/example/build/libs/plugin.takx-reactive-example-0.1.0.jar" 0.0.0 "$TAKX"
expect_fail "the example's bridge reports another version" example-jar 'the bridge inside the example jar reports bridge=0.0.0'
fresh; fake_bridge_jar "$FX/example/build/libs/plugin.takx-reactive-example-0.1.0.jar" "$V" "$TAKX"
expect_fail "the example jar doesn't bundle the bridge (no TAKX-Reactive-Package, #309)" example-jar 'the example jar has no TAKX-Reactive-Package'
fresh; PKG=takxr.takx_reactive_example fake_bridge_jar "$FX/example/build/libs/plugin.takx-reactive-example-0.1.0-dev.jar" 0.0.0 "$TAKX"
expect_pass "the example's dev jar beside the release jar is not checked (#309)" example-jar
fresh; rm "$FX"/example/build/libs/*.jar
expect_fail "the example jar isn't built" example-jar 'no example/build/libs/plugin.takx-reactive-example-*.jar'
fresh; NO_LICENSE=1 PKG=takxr.takx_reactive_example fake_bridge_jar "$FX/example/build/libs/plugin.takx-reactive-example-0.1.0.jar" "$V" "$TAKX"
expect_fail "the example jar without META-INF/LICENSE" example-jar "the example jar has no META-INF/LICENSE"

echo "gradle-plugin-jar"
fresh; fake_plugin_jar "$FX/gradle-plugin/build/libs/gradle-plugin-$V.jar" 0.0.1
expect_fail "the Gradle plugin jar reports another version" gradle-plugin-jar "VERSION = \"0.0.1\";\", version.txt is \"$V\""
fresh; rm "$FX/gradle-plugin/build/libs/gradle-plugin-$V.jar"
expect_fail "the Gradle plugin jar isn't built" gradle-plugin-jar "gradle-plugin/build/libs/gradle-plugin-$V.jar is missing"
fresh; NO_LICENSE=1 fake_plugin_jar "$FX/gradle-plugin/build/libs/gradle-plugin-$V.jar" "$V"
expect_fail "the Gradle plugin jar without META-INF/LICENSE" gradle-plugin-jar "the Gradle plugin jar has no META-INF/LICENSE equal to cli/LICENSE"
pending cli
expect_pass "  ... is fine while cli=PENDING" gradle-plugin-jar
fresh; d=$(mktemp -d "$WORK/jar.XXXX"); mkdir -p "$d/META-INF"; cp "$REPO/LICENSE" "$d/META-INF/LICENSE"
(cd "$d" && unzip -q "$FX/gradle-plugin/build/libs/gradle-plugin-$V.jar" 'dev/*' && jar cf "$FX/gradle-plugin/build/libs/gradle-plugin-$V.jar" .)
expect_fail "the Gradle plugin jar carrying the root (java=) LICENSE" gradle-plugin-jar "no META-INF/LICENSE equal to cli/LICENSE"

echo "registry checks (npm and curl stubbed)"
# A publish run also requires README.md to say the version is released (readme-released, #183).
sed -i "s|^> \*\*Status:.*|> **Status: $V, released.**|" "$TEMPLATE/README.md"
STUB="$WORK/stub"; mkdir -p "$STUB"
# stub <`npm view <pkg> time --json` output> <its exit code> <`npm view <pkg>@<v> version` output> <curl HTTP code>
stub() {
  printf '%s' "$1" > "$STUB/time.out"; printf '%s' "$3" > "$STUB/version.out"
  cat > "$STUB/npm" <<EOF
#!/bin/sh
[ "\$1" = view ] || exec $(command -v npm) "\$@"
case "\$3" in
  time) cat "$STUB/time.out"; echo; exit $2 ;;
  version) cat "$STUB/version.out"; echo; exit 0 ;;
esac
exit 1
EOF
  printf '#!/bin/sh\necho %s\n' "$4" > "$STUB/curl"
  chmod +x "$STUB/npm" "$STUB/curl"
}
TIME_FREE='{"created":"2026-01-01T00:00:00.000Z","0.0.1":"2026-01-01T00:00:00.000Z"}'
TIME_USED="{\"created\":\"2026-01-01T00:00:00.000Z\",\"$V\":\"2026-01-02T00:00:00.000Z\"}"
# Publish runs (any registry check) also need a real licence for every component and no "private" (#100, #109).
stub "npm error code E404" 1 "" 404
fresh; pending sdk
PATH="$STUB:$PATH" expect_fail "a publish run while sdk=PENDING" unpublished "license.txt says sdk=PENDING"
PATH="$STUB:$PATH" expect_fail "a resume run while sdk=PENDING" unpublished-npm "license.txt says sdk=PENDING"
fresh; pending java
PATH="$STUB:$PATH" expect_fail "a publish run while java=PENDING" unpublished "license.txt says java=PENDING"
fresh; sed -i '/^cli=/d' "$FX/license.txt"
PATH="$STUB:$PATH" expect_fail "a publish run with no cli= line" unpublished "license.txt says cli=PENDING (or has no cli= line)"
fresh; sed -i "s|^> \*\*Status:.*|> **Status: $V in development; 0.0.1 is released.**|" "$FX/README.md"
PATH="$STUB:$PATH" expect_fail "a publish run while README.md says $V is in development" unpublished "still says $V is in development"
PATH="$STUB:$PATH" expect_fail "a resume run while README.md says $V is in development" unpublished-npm "still says $V is in development"
fresh; setjson "$FX/cli/package.json" 'j.private = true'
PATH="$STUB:$PATH" expect_fail "a publish run with a private package" unpublished "cli/package.json has \"private\": true"
fresh
stub "npm error code E404" 1 "" 404; PATH="$STUB:$PATH" expect_pass "a version on neither registry passes" unpublished
stub "$TIME_FREE" 0 "" 404; PATH="$STUB:$PATH" expect_pass "a package with other versions passes" unpublished-npm
stub "$TIME_USED" 0 "$V" 404; PATH="$STUB:$PATH" expect_fail "a version already on npm" unpublished-npm "@takx-reactive/sdk@$V is already on npm"
stub "$TIME_USED" 0 "" 404; PATH="$STUB:$PATH" expect_fail "a version unpublished from npm is still used" unpublished-npm "@takx-reactive/sdk@$V was published to npm and unpublished"
stub "npm error code E404" 1 "" 200; PATH="$STUB:$PATH" expect_fail "a version already on Maven Central" unpublished "dev.atakreactive:takx-bridge:$V is already on Maven Central"
grep -qF "dev.atakreactive:takx-gradle-plugin:$V is already on Maven Central" "$OUT" \
  && grep -qF "dev.atakreactive.takx-reactive:dev.atakreactive.takx-reactive.gradle.plugin:$V is already on Maven Central" "$OUT" \
  && ok "  ... the Gradle plugin and its marker are checked too (#268)" || ko "unpublished-maven doesn't check the Gradle plugin and its marker"
stub "npm error code ETIMEDOUT" 1 "" 000; PATH="$STUB:$PATH" expect_fail "an unreachable npm fails, not passes" unpublished-npm "couldn't ask npm"
PATH="$STUB:$PATH" expect_fail "an unreachable Central fails, not passes" unpublished-maven "couldn't ask Maven Central"
# Finishing a half-done publish (#104): the jars are on Central, npm failed. Only the npm half is required unused.
stub "npm error code E404" 1 "" 200
PATH="$STUB:$PATH" expect_pass "resume: jars on Central, npm free passes published-maven + unpublished-npm" published-maven unpublished-npm
stub "npm error code E404" 1 "" 404
PATH="$STUB:$PATH" expect_fail "resume refuses npm while the jars aren't on Central" published-maven "dev.atakreactive:takx-bridge:$V is not on Maven Central"
grep -qF "dev.atakreactive.takx-reactive:dev.atakreactive.takx-reactive.gradle.plugin:$V is not on Maven Central" "$OUT" \
  && ok "  ... nor while the plugin marker isn't" || ko "published-maven doesn't check the plugin marker"
grep -qF "dev.atakreactive:takx-javafx:$HV is not on Maven Central" "$OUT" \
  && ok "  ... nor while the JavaFX host isn't, at javafx-host/version.txt (#311)" || ko "published-maven doesn't check the host at its version"
# The JavaFX host on its own version line (#311): curl answers 200 for the host's POM at $HV only, 404 for the rest.
host_stub() { # <code for the host at $HV> <code for everything else>
  cat > "$STUB/curl" <<EOF
#!/bin/sh
for a; do case "\$a" in */takx-javafx/$HV/takx-javafx-$HV.pom) echo $1; exit 0 ;; esac; done
echo $2
EOF
  chmod +x "$STUB/curl"
}
stub "npm error code E404" 1 "" 404; host_stub 200 404
PATH="$STUB:$PATH" expect_pass "a fresh release whose host version is already on Central passes unpublished" unpublished
grep -qF "dev.atakreactive:takx-javafx:$HV is already on Maven Central: publish-maven.sh skips it if this build's jar is byte-identical" "$OUT" \
  && ok "  ... and says the publish skips it if byte-identical" || ko "unpublished-maven doesn't report the host on Central"
host_stub 404 200
PATH="$STUB:$PATH" expect_fail "a host asked for at version.txt instead of its own fails published-maven" published-maven "dev.atakreactive:takx-javafx:$HV is not on Maven Central"
host_stub 200 200
PATH="$STUB:$PATH" expect_pass "resume: everything (the host at $HV) on Central passes published-maven" published-maven

echo
echo "check-release.test: $PASSED passed, $FAILED failed"
[ $FAILED -eq 0 ]
