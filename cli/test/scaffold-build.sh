#!/usr/bin/env bash
# scaffold-build.sh: scaffolds a plugin with the built CLI (`init --local <this repo>`) and builds it with real Gradle
# through the takx-reactive Gradle plugin (#262, #265), which settings.gradle resolves like the bridge and the runtime
# from the local Maven repository (~/.m2, or $MAVEN_REPO_LOCAL), then checks the jar and the build's switches (#72):
#   0. The scaffold applies the plugin by id (no takx-reactive.gradle, no `apply from`), at takxReactive.version, and
#      Gradle resolves dev.atakreactive:takx-gradle-plugin:<version.txt>. The plugin class depends on the JavaFX host
#      (#308). With $MAVEN_REPO_LOCAL, init checked that repository (no "is not in" warning) and recorded it in
#      gradle.properties (systemProp.maven.repo.local), so every build of the scaffold reads it.
#   1. ./gradlew jar: jar contents (plugin class, the runtime and bridge bundled and relocated into takxr.<id>, #303,
#      web/ bundle; nothing unrelocated, no JavaFX or TAKX jars), and the manifest's TAKX-Reactive-Model: bundled.
#   2. A second run with nothing changed: webBuild is up to date.
#   2b. `takx-reactive build` (#74) runs the same Gradle build: the jar it reports has the same entries and CRCs as
#      ./gradlew jar's, it passes the CLI's jar check, and stdout carries only the jar path.
#   2c. `takx-reactive dev install` (#76, #307) on a stand-in TAKX install whose launcher fails: without the JavaFX host
#      it refuses before building; with a stand-in host it builds the dev jar with real Gradle (-PtakxReactiveDevJar=true,
#      no web build; the dev runtime bundled, TAKX-Reactive-Runtime-Build: dev) and installs only that jar (no runtime
#      swap); a second run rebuilds nothing.
#   3. takxReactive.buildWeb=false with the bundle present and failing node/npm/npx stubs first on PATH: builds.
#   4. takxReactive.buildWeb=false without web/dist: fails with the "commit web/dist" message.
#   5. buildWeb=true and a web build that produces no bundle: fails with the "produced no bundle" message.
#   6. index.html with a root-absolute asset URL: fails; a dev jar (-PtakxReactiveDevJar=true) skips the check.
#   7. The runtime as an `implementation` dependency: the jar task fails (the plugin bundles it itself, relocated).
#   8. TAKX's own jars (#88, #112), with each of the jar
#      guard's sources:
#      - [install] the TAKX install alone (only where one is present);
#      - [list] the private TAKX jar list alone (TAKX_JAR_LIST, or the repo's takx/ folder where
#        scripts/download-takx-jar.sh puts it in CI; with only an install, one is generated from it into the output
#        folder), then three of the install's real jars, renamed, against it;
#      - [partial TAKX_HOME] only load/platform-5.8.0.jar, plus the list for the jars it lacks;
#      - [neither] no install and no list: a clean plugin builds with one "NOT CHECKED" warning, and the compile jars
#        are still refused;
#      - [synthetic list] a made-up list (always, so fork PRs check the list path too), from the environment and from
#        a property; and a list that is missing, for another TAKX version, or malformed.
#      The TAKX cases: a compile jar as an `implementation` dependency, renamed (so only the entry check sees it) and
#      whole under resources; then jars picked from the list by role, so that this public script names none: the one
#      with the most directories, as is and renamed; the one with the fewest, renamed; and the first of the list
#      (from load/), as is. Without the install, those jars are made from the list's directories. The jar task fails
#      every time. A case that can't run prints "skip: ...", never "ok: ...".
#      On a failure, logs are printed without any line naming something on the list (CI logs are public).
#
# Usage: cli/test/scaffold-build.sh [--self-check] [--out DIR]
#   --self-check  scaffold with the headless self-check overlay (as the TAKX session does).
#   --out DIR     where to scaffold (default: a new temp dir); left in place for inspection.
#
# Prerequisites: `npm run build` in cli/, `./gradlew publishToMavenLocal` in this repo (the bridge, the runtime and
# the Gradle plugin), sdk/node_modules (for `npm pack`), and the TAKX jars ($TAKX_PLATFORM_JAR etc., the repo's takx/
# folder, or /opt/TAKX). Optional: the private TAKX jar list ($TAKX_JAR_LIST, or takx/takx-jars-5.8.0.txt from
# scripts/download-takx-jar.sh).
#
# Env: MAVEN_REPO_LOCAL  a local Maven repository to use instead of ~/.m2 (./gradlew -Dmaven.repo.local=<dir>
#      publishToMavenLocal first). init --local records it in the scaffold's gradle.properties
#      (systemProp.maven.repo.local, #308), so every Gradle run of the scaffold, the CLI's included, reads it; the
#      script adds org.gradle.daemon=false there.
set -euo pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CLI=$REPO/cli/dist/index.cjs
SELF_CHECK=()
OUT=""
while [ $# -gt 0 ]; do
  case $1 in
    --self-check) SELF_CHECK=(--self-check) ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    *) echo "unknown option: $1" >&2; exit 64 ;;
  esac
  shift
done
[ -f "$CLI" ] || { echo "no $CLI: run npm run build in cli/" >&2; exit 1; }

# The repo's takx/ folder (scripts/download-takx-jar.sh, as in CI) counts like the root build.gradle's lookup.
set_jar() { # env var, file name
  if [ -z "${!1:-}" ] && [ -f "$REPO/takx/$2" ]; then export "$1=$REPO/takx/$2"; fi
}
set_jar TAKX_PLATFORM_JAR platform-5.8.0.jar
set_jar TAKX_KERNEL_ENGINE_JAR takkernel-engine-9.11.5.jar
set_jar TAKX_KERNEL_SHARED_JAR takkernel-shared-9.11.5.jar
set_jar TAKX_JAR_LIST takx-jars-5.8.0.txt

[ -n "$OUT" ] || OUT=$(mktemp -d "${TMPDIR:-/tmp}/takx-scaffold.XXXXXX")
mkdir -p "$OUT" && OUT=$(cd "$OUT" && pwd -P)
P=$OUT/scaffold-check
V=$(tr -d '[:space:]' < "$REPO/version.txt")
ID=dev.scaffoldcheck.app
JAR=$P/build/libs/plugin.$ID-0.1.0.jar
# Where the Gradle plugin relocates the runtime and the bridge (#303): takxr.<plugin id, [.-] to _>.
RELOC=takxr.${ID//[.-]/_}
fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { echo "ok: $*"; }
# What the private TAKX jar list names (its jars, but the compile jars, and its directories): hidden from anything
# printed. Filled from the list given, and in step 8 from the one it uses.
REDACT=$OUT/redact.tokens
redact_from() { # list
  { sed -n 's/^jar //p' "$1" | grep -vxE '(platform-5\.8\.0|takkernel-(engine|shared)-9\.11\.5)\.jar' | sed 's/\.jar$//'
    sed -n 's/^ //p' "$1"; } > "$REDACT" || true
}
: > "$REDACT"
[ -z "${TAKX_JAR_LIST:-}" ] || [ ! -f "$TAKX_JAR_LIST" ] || redact_from "$TAKX_JAR_LIST"
show() { # log [lines]: its tail, without a line that names anything on the TAKX jar list
  local lines kept
  lines=$(tail -n "${2:-30}" "$1")
  kept=$lines
  if [ -s "$REDACT" ]; then kept=$(grep -v -F -f "$REDACT" <<<"$lines" || true); fi
  [ -z "$kept" ] || echo "$kept"
  [ "$kept" = "$lines" ] || echo "[lines naming TAKX internals hidden; see $1]"
}
gradle() { (cd "$P" && ./gradlew --console=plain --no-daemon "$@"); }

TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$CLI" init "$P" --yes --local "$REPO" --package dev.scaffoldcheck.app \
  --name 'Scaffold Check' "${SELF_CHECK[@]}" 2> "$OUT/init.log" || { cat "$OUT/init.log" >&2; fail "init --local"; }
cat "$OUT/init.log" >&2

# 0. The Gradle plugin, by id, resolved at takxReactive.version.
[ ! -e "$P/takx-reactive.gradle" ] || fail "init wrote takx-reactive.gradle"
grep -qx "    id 'dev.atakreactive.takx-reactive'" "$P/build.gradle" || fail "build.gradle doesn't apply the plugin by id"
! grep -qE "apply\s*\(?\s*from|takx-reactive\.gradle'" "$P/build.gradle" || fail "build.gradle applies a script"
grep -qx "        id 'dev.atakreactive.takx-reactive' version takxReactiveVersion" "$P/settings.gradle" \
  || fail "settings.gradle doesn't resolve the plugin at takxReactiveVersion"
grep -qx "takxReactive.version=$V" "$P/gradle.properties" || fail "gradle.properties: takxReactive.version isn't $V"
grep -qF '@PluginDependency("plugin.takx-reactive-javafx")' "$P/src/main/java/dev/scaffoldcheck/app/ScaffoldCheckPlugin.java" \
  || fail "the plugin class doesn't depend on the JavaFX host"
if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
  # #308: init --local checks the repository the build will read, and records one named only in the environment.
  if grep -q ' is not in ' "$OUT/init.log"; then
    show "$OUT/init.log" 20; fail "init --local warned about artifacts \$MAVEN_REPO_LOCAL holds"
  fi
  grep -qxF "systemProp.maven.repo.local=$(cd "$MAVEN_REPO_LOCAL" && pwd)" "$P/gradle.properties" \
    || fail "init --local didn't record \$MAVEN_REPO_LOCAL in gradle.properties"
  printf '\n# scaffold-build.sh: no daemon\norg.gradle.daemon=false\n' >> "$P/gradle.properties"
  ok "init --local found every artifact in \$MAVEN_REPO_LOCAL and recorded it in gradle.properties"
elif grep -q '^systemProp\.maven\.repo\.local' "$P/gradle.properties"; then
  fail "init --local recorded a Maven repository though none was named"
fi
gradle buildEnvironment > "$OUT/build0.log" 2>&1 || { show "$OUT/build0.log" 40; fail "./gradlew buildEnvironment"; }
grep -qF "dev.atakreactive.takx-reactive:dev.atakreactive.takx-reactive.gradle.plugin:$V" "$OUT/build0.log" \
  && grep -qF "dev.atakreactive:takx-gradle-plugin:$V" "$OUT/build0.log" \
  || { cat "$OUT/build0.log"; fail "Gradle didn't resolve the plugin's marker and dev.atakreactive:takx-gradle-plugin:$V"; }
ok "the scaffold builds with the Gradle plugin dev.atakreactive.takx-reactive $V (by id; no takx-reactive.gradle)"

# 1. The jar.
gradle jar > "$OUT/build1.log" 2>&1 || { show "$OUT/build1.log" 40; fail "./gradlew jar"; }
[ -f "$JAR" ] || fail "no $JAR"
LIST=$(unzip -Z1 "$JAR")
for f in web/index.html web/takxready-counter.js dev/scaffoldcheck/app/ScaffoldCheckPlugin.class \
  dev/scaffoldcheck/app/TakxReactiveBuildInfo.class icons/plugin.png icons/plugin_tab.png "${RELOC//.//}/bridge/TakxBridge.class" \
  "${RELOC//.//}/runtime/ReactiveRuntime.class"; do
  grep -qx "$f" <<<"$LIST" || fail "$JAR has no $f"
done
grep -q '^web/assets/.*\.js$' <<<"$LIST" || fail "$JAR has no web/assets/*.js"
BAD=$(grep -E '^dev/atakreactive/takx/(runtime|bridge)/|^javafx/|javafx-.*\.jar$|(platform|takkernel-(engine|shared))-[0-9.]+\.jar$' <<<"$LIST" || true)
[ -z "$BAD" ] || fail "$JAR bundles an unrelocated runtime or bridge, JavaFX or TAKX jars: $(head -3 <<<"$BAD")"
unzip -p "$JAR" META-INF/MANIFEST.MF | tr -d '\r' | grep -qx 'TAKX-Reactive-Model: bundled' || fail "$JAR: no TAKX-Reactive-Model: bundled"
if [ -n "${TAKX_JAR_LIST:-}" ] && grep '\.jar$' <<<"$LIST" | sed 's|.*/||' | grep -qFx -f <(sed -n 's/^jar //p' "$TAKX_JAR_LIST"); then
  fail "$JAR bundles a jar named like one on the TAKX jar list"
fi
if [ ${#SELF_CHECK[@]} -eq 0 ]; then
  ! grep -q 'SelfCheck' <<<"$LIST" || fail "a scaffold without --self-check has self-check classes"
else
  grep -qx 'dev/scaffoldcheck/app/TakxReactiveSelfCheck.class' <<<"$LIST" || fail "no self-check class"
fi
[ "$(java -cp "$JAR" "$RELOC.bridge.BridgeInfo" | sed -n 's/^bridge=//p')" = "$V" ] || fail "bridge version"
javap -constants -cp "$JAR" dev.scaffoldcheck.app.TakxReactiveBuildInfo | grep -qF "PLUGIN_ID = \"$ID\"" \
  || fail "TakxReactiveBuildInfo.PLUGIN_ID"
grep -qF "\"$V\"" "$P"/web/dist/assets/*.js || fail "the bundle does not carry SDK version $V"
ok "jar: $(wc -l <<<"$LIST") entries, plugin class, runtime and bridge $V bundled in $RELOC, web/ bundle; no JavaFX or TAKX jars"

# 2. Up to date.
gradle jar > "$OUT/build2.log" 2>&1 || { show "$OUT/build2.log" 40; fail "second ./gradlew jar"; }
grep -q '^> Task :webBuild UP-TO-DATE' "$OUT/build2.log" || { cat "$OUT/build2.log"; fail "webBuild not up to date"; }
ok "an unchanged web/ is up to date"

# 2b. takx-reactive build = ./gradlew jar.
contents() { unzip -v "$1" | awk '$7 ~ /^[0-9a-f]{8}$/ { print $7, $8 }' | sort; }
cp "$JAR" "$OUT/gradlew-jar.jar"
rm -rf "$P/build/libs"
(cd "$P/web/src" && TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$CLI" build) > "$OUT/cli-build.out" 2> "$OUT/cli-build.log" \
  || { show "$OUT/cli-build.log" 40; fail "takx-reactive build"; }
[ "$(cat "$OUT/cli-build.out")" = "$JAR" ] || fail "takx-reactive build printed '$(cat "$OUT/cli-build.out")', not $JAR"
grep -q "^✓ Built build/libs/plugin.$ID-0.1.0.jar (" "$OUT/cli-build.log" || { cat "$OUT/cli-build.log"; fail "no size line"; }
[ "$(contents "$JAR")" = "$(contents "$OUT/gradlew-jar.jar")" ] \
  || { diff <(contents "$OUT/gradlew-jar.jar") <(contents "$JAR") | head; fail "takx-reactive build's jar differs from ./gradlew jar's"; }
ok "takx-reactive build: same $(contents "$JAR" | wc -l) entries and CRCs as ./gradlew jar; jar check passed"

# 2c. takx-reactive dev install: real Gradle for the dev jar, which bundles the dev runtime (#307: no runtime swap). The
# stand-in install has the real platform jar (the jar guard reads it), a stand-in JavaFX host (the manifest and a class
# preflight reads) and a launcher that fails, so the CLI installs and then reports that TAKX didn't start. Nothing
# outside $OUT is touched: its own state dir, ProjectData and lock file.
FAKE=$OUT/dev-takx
mkdir -p "$FAKE/load" "$FAKE/plugins" "$OUT/dev-data/ProjectData"
ln -sf "${TAKX_PLATFORM_JAR:-/opt/TAKX/load/platform-5.8.0.jar}" "$FAKE/load/platform-5.8.0.jar"
printf '#!/bin/sh\nexit 3\n' > "$FAKE/TAKX" && chmod +x "$FAKE/TAKX"
dev_install() {
  (cd "$P" && TAKX_REACTIVE_NO_UPDATE_CHECK=1 TAKX_HOME="$FAKE" XDG_STATE_HOME="$OUT/dev-state" TAKX_LOCK_FILE="$OUT/no.lock" \
    TAKX_PROJECTDATA_DIR="$OUT/dev-data" node "$CLI" dev install --no-autostart </dev/null)
}
if dev_install > "$OUT/dev0.log" 2>&1; then cat "$OUT/dev0.log"; fail "dev install succeeded without the JavaFX host"; fi
grep -q "Preflight failed (host.present)" "$OUT/dev0.log" || { show "$OUT/dev0.log" 20; fail "dev install without the host didn't fail preflight"; }
[ -z "$(ls "$FAKE/plugins")" ] || fail "dev install without the host changed plugins/"
HOSTD=$OUT/stand-in-host
mkdir -p "$HOSTD/dev/atakreactive/takx/javafx"
: > "$HOSTD/dev/atakreactive/takx/javafx/TakxJavaFx.class"
printf 'TAKX-Reactive-JavaFX-Host-Version: 1.0.0\nTAKX-Reactive-JavaFX-Api-Level: 2\n' > "$OUT/host.mf"
(cd "$HOSTD" && jar cfm "$FAKE/plugins/plugin.takx-reactive-javafx-1.0.0.jar" "$OUT/host.mf" dev) || fail "making the stand-in host"
if dev_install > "$OUT/dev1.log" 2>&1; then cat "$OUT/dev1.log"; fail "dev install succeeded with a launcher that fails"; fi
grep -q "Building the dev jar: ./gradlew jar -PtakxReactiveDevJar=true" "$OUT/dev1.log" \
  || { show "$OUT/dev1.log" 40; fail "dev install didn't build the dev jar"; }
grep -q "Installed for dev, but TAKX didn't start" "$OUT/dev1.log" || { show "$OUT/dev1.log" 20; fail "no start failure message"; }
[ "$(ls "$FAKE/plugins")" = "$(printf 'plugin.%s-0.1.0.jar\nplugin.takx-reactive-javafx-1.0.0.jar' "$ID")" ] \
  || { ls -la "$FAKE/plugins"; fail "dev install didn't install exactly the dev jar beside the host"; }
unzip -p "$FAKE/plugins/plugin.$ID-0.1.0.jar" META-INF/MANIFEST.MF | tr -d '\r' | grep -q '^TAKX-Reactive-Runtime-Build: dev$' \
  || fail "the installed dev jar doesn't bundle the dev runtime"
if unzip -Z1 "$FAKE/plugins/plugin.$ID-0.1.0.jar" | grep -q '^web/index.html$' && ! [ -f "$P/web/dist/index.html" ]; then
  fail "the dev jar has a web bundle it didn't build"
fi
if dev_install > "$OUT/dev2.log" 2>&1; then fail "second dev install succeeded with a launcher that fails"; fi
grep -q "Java side unchanged" "$OUT/dev2.log" || { show "$OUT/dev2.log" 20; fail "second dev install rebuilt"; }
if grep -q "./gradlew" "$OUT/dev2.log"; then show "$OUT/dev2.log" 20; fail "second dev install ran Gradle"; fi
ok "takx-reactive dev install: refused without the host; real Gradle built the dev jar (dev runtime bundled), only it was installed; nothing rebuilt the second time"

# 3. buildWeb=false, bundle present, no usable Node.
STUBS=$OUT/failing-node
mkdir -p "$STUBS"
for t in node npm npx; do printf '#!/bin/sh\necho "%s called" >> "%s/calls"\nexit 97\n' "$t" "$STUBS" > "$STUBS/$t"; chmod +x "$STUBS/$t"; done
sed -i 's/^takxReactive.buildWeb=true$/takxReactive.buildWeb=false/' "$P/gradle.properties"
grep -qx 'takxReactive.buildWeb=false' "$P/gradle.properties" || fail "could not set the switch"
rm -f "$JAR"
touch "$P/web/src/App.tsx" # a web/ change that would otherwise run the web build
PATH="$STUBS:$PATH" gradle jar > "$OUT/build3.log" 2>&1 || { show "$OUT/build3.log" 40; fail "buildWeb=false build"; }
[ ! -f "$STUBS/calls" ] || fail "buildWeb=false still called: $(cat "$STUBS/calls")"
grep -q '^> Task :webBuild SKIPPED' "$OUT/build3.log" || fail "webBuild not skipped"
grep -qx web/index.html <<<"$(unzip -Z1 "$JAR")" || fail "buildWeb=false jar has no web/index.html"
ok "buildWeb=false: no node/npm/npx called, the committed bundle is in the jar"

# 4. buildWeb=false, no bundle.
mv "$P/web/dist" "$OUT/dist.saved"
if PATH="$STUBS:$PATH" gradle jar > "$OUT/build4.log" 2>&1; then fail "buildWeb=false without web/dist built"; fi
grep -q 'takxReactive.buildWeb=false skips the web build: build web/' "$OUT/build4.log" \
  || { show "$OUT/build4.log" 30; fail "no buildWeb=false message"; }
ok "buildWeb=false without web/dist fails: commit web/dist"

# 5. buildWeb=true, the web build writes nothing.
sed -i 's/^takxReactive.buildWeb=false$/takxReactive.buildWeb=true/' "$P/gradle.properties"
cp "$P/web/package.json" "$OUT/package.json.saved"
sed -i 's/"build": "tsc --noEmit && vite build"/"build": "node -e 0"/' "$P/web/package.json"
if gradle jar > "$OUT/build5.log" 2>&1; then fail "a web build without a bundle built a jar"; fi
grep -q 'the web build produced no bundle' "$OUT/build5.log" || { show "$OUT/build5.log" 30; fail "no 'no bundle' message"; }
ok "a web build that produces no bundle fails"
cp "$OUT/package.json.saved" "$P/web/package.json"

# 6. Root-absolute assets; a dev jar skips the check.
sed -i 's/^takxReactive.buildWeb=true$/takxReactive.buildWeb=false/' "$P/gradle.properties"
rm -rf "$P/web/dist" && mv "$OUT/dist.saved" "$P/web/dist"
sed -i 's#src="\./assets/#src="/assets/#' "$P/web/dist/index.html"
if gradle jar > "$OUT/build6.log" 2>&1; then fail "root-absolute assets built a jar"; fi
grep -q 'loads root-absolute URLs \[/assets/' "$OUT/build6.log" || { show "$OUT/build6.log" 30; fail "no root-absolute message"; }
gradle jar -PtakxReactiveDevJar=true > "$OUT/build6b.log" 2>&1 || { show "$OUT/build6b.log" 30; fail "dev jar"; }
grep -q '^> Task :checkWebBundle SKIPPED' "$OUT/build6b.log" || fail "a dev jar ran the bundle check"
ok "root-absolute asset URLs fail the jar; a dev jar skips the check"
sed -i 's#src="/assets/#src="./assets/#' "$P/web/dist/index.html"

# 7. The runtime bundled by mistake.
cp "$P/build.gradle" "$OUT/build.gradle.saved"
printf '\ndependencies { implementation "dev.atakreactive:takx-runtime:%s" }\n' "$V" >> "$P/build.gradle"
if gradle jar > "$OUT/build7.log" 2>&1; then fail "a jar bundling the runtime built"; fi
grep -q '\[dev.atakreactive:takx-runtime\] on the runtime classpath' "$OUT/build7.log" || { show "$OUT/build7.log" 30; fail "no bundling message"; }
[ ! -f "$JAR" ] || fail "the bad jar was left in build/libs"
cp "$OUT/build.gradle.saved" "$P/build.gradle"
ok "a jar bundling the runtime fails and is removed"

# 8. TAKX's own jars, with each of the guard's sources.
SHARED=${TAKX_KERNEL_SHARED_JAR:-${TAKX_HOME:-/opt/TAKX}/modules/gov/tak/kernel/main/takkernel-shared-9.11.5.jar}
[ -f "$SHARED" ] || fail "no TAKX kernel jar at $SHARED for step 8"
# Every entry of it is TAKX's, and each is refused (the guard ignores META-INF/** and module-info.class).
SHARED_ENTRIES=$(unzip -Z1 "$SHARED" | grep -v '/$' | grep -v '^META-INF/' | grep -cvx 'module-info.class')
COMPILE_JARS="platform-5.8.0.jar takkernel-engine-9.11.5.jar takkernel-shared-9.11.5.jar"
TAKX_INSTALL=""
for h in "${TAKX_HOME:-}" /opt/TAKX; do
  if [ -n "$h" ] && [ -f "$h/load/platform-5.8.0.jar" ]; then TAKX_INSTALL=$(cd "$h" && pwd -P); break; fi
done
# The list the cases are picked from: the one given (CI: downloaded), else one generated from the install, read-only.
CASE_LIST=${TAKX_JAR_LIST:-}
if [ -z "$CASE_LIST" ] && [ -n "$TAKX_INSTALL" ]; then
  CASE_LIST=$OUT/takx-jars-5.8.0.txt
  "$REPO/scripts/generate-takx-jar-manifest.sh" "$TAKX_INSTALL" --out "$CASE_LIST" > /dev/null || fail "could not generate a TAKX jar list from $TAKX_INSTALL"
fi
skip() { echo "skip: $*"; }
add_impl() { cp "$OUT/build.gradle.saved" "$P/build.gradle"; printf '\ndependencies { implementation files("%s") }\n' "$1" >> "$P/build.gradle"; }
GUARD=()
# How each case runs gradle: TAKX_JAR_LIST set to $CASE_ENV_LIST, or unset when it is empty.
CASE_ENV_LIST=""
run_gradle() { # log name, gradle args...
  local log=$1; shift
  if [ -n "$CASE_ENV_LIST" ]; then TAKX_JAR_LIST=$CASE_ENV_LIST gradle jar "${GUARD[@]}" "$@" > "$OUT/$log.log" 2>&1
  else (unset TAKX_JAR_LIST; gradle jar "${GUARD[@]}" "$@") > "$OUT/$log.log" 2>&1; fi
}
expect_refused() { # log name, what, pattern the message must contain
  if run_gradle "$1"; then fail "$2 built a jar"; fi
  grep -qE "$3" "$OUT/$1.log" || { show "$OUT/$1.log"; fail "$2: no message matching the expected one"; }
  grep -qF "TAKX jar guard: $GUARD_SOURCE" "$OUT/$1.log" || { grep 'TAKX jar guard' "$OUT/$1.log"; fail "$2: the guard did not use $GUARD_SOURCE"; }
  [ ! -f "$JAR" ] || fail "$2: the bad jar was left in build/libs"
}
# The case jars, by role, from the list (never by name: this script is public).
list_jars() { # the list: "<number of directories> <jar>" for each jar but the compile jars, in list order
  awk -v skip=" $COMPILE_JARS " '/^jar /{ if (n != "") print c, n; n = $2; c = 0; if (index(skip, " " n " ")) n = ""; next }
    /^ / && n != "" { c++ } END { if (n != "") print c, n }' "$1"
}
if [ -n "$CASE_LIST" ]; then
  redact_from "$CASE_LIST"
  CLASS_JAR=$(list_jars "$CASE_LIST" | awk '$1 > 0' | sort -s -k1,1nr | awk 'NR == 1 { print $2 }')
  DATA_JAR=$(list_jars "$CASE_LIST" | awk -v not="$CLASS_JAR" '$1 > 0 && $2 != not' | sort -s -k1,1n | awk 'NR == 1 { print $2 }')
  LOAD_JAR=$(list_jars "$CASE_LIST" | awk -v a="$CLASS_JAR" -v b="$DATA_JAR" '$2 != a && $2 != b && !done { print $2; done = 1 }')
  [ -n "$CLASS_JAR" ] && [ -n "$DATA_JAR" ] && [ -n "$LOAD_JAR" ] || fail "the TAKX jar list has too few jars for step 8"
  JAR_COUNT=$(grep -c '^jar ' "$CASE_LIST")
fi
# A stand-in for a TAKX jar the build machine doesn't have, made from the list: a class in each of its directories.
# TAKX's bytes never leave the install.
from_list() { # list, jar name in it, output jar
  local d=$OUT/from-list/$2 dirs=$OUT/from-list/$2.dirs e
  rm -rf "$d" && mkdir -p "$d"
  awk -v j="$2" '/^jar /{on=($2==j); next} /^ / && on {print substr($0,2)}' "$1" > "$dirs"
  [ -s "$dirs" ] || fail "a jar picked from the list has no directories"
  while IFS= read -r e; do
    mkdir -p "$d/$e" && printf 'not TAKX code\n' > "$d/${e}TakxGuardProbe.class"
  done < "$dirs"
  rm -f "$3" && (cd "$d" && jar --create --file "$3" .)
}
takx_jar() { # source (install|list), jar name: prints a jar to use
  local f
  if [ "$1" = install ]; then
    f=$(cd "$TAKX_INSTALL" && find load modules -type f -name "$2" -print -quit)
    [ -n "$f" ] || fail "a jar picked from the list is not in the install"
    echo "$TAKX_INSTALL/$f"; return
  fi
  mkdir -p "$OUT/from-list/jars"
  from_list "$CASE_LIST" "$2" "$OUT/from-list/jars/$2" && echo "$OUT/from-list/jars/$2"
}
compile_jar_cases() { # label
  # A compile jar as an `implementation` dependency: named before anything is packed.
  add_impl "$SHARED"
  expect_refused "build8a-$1" "[$1] takkernel-shared as implementation" "TAKX's own jars are on the runtime classpath.*takkernel-shared-9.11.5.jar"
  # The same jar under another name: its entries, unpacked into the plugin jar, are matched against TAKX's.
  cp "$SHARED" "$OUT/renamed-library.jar"
  add_impl "$OUT/renamed-library.jar"
  expect_refused "build8b-$1" "[$1] a renamed TAKX jar" "bundles JavaFX, the JavaFX host, an unrelocated runtime or TAKX jars or classes \\($SHARED_ENTRIES entries\\)"
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  # A whole TAKX jar among the resources.
  mkdir -p "$P/src/main/resources/lib"
  cp "$SHARED" "$P/src/main/resources/lib/"
  expect_refused "build8c-$1" "[$1] a whole TAKX jar in resources" 'lib/takkernel-shared-9.11.5.jar'
  rm -rf "$P/src/main/resources/lib"
}
guard_cases() { # install (the install alone) | list (the list alone)
  local src=$1 j
  if [ "$src" = install ]; then
    GUARD=(); CASE_ENV_LIST=""
    GUARD_SOURCE="the TAKX 5.8.0 install at $TAKX_INSTALL"
  else
    GUARD=(-PtakxReactive.takxJarGuard=no-install); CASE_ENV_LIST=$CASE_LIST
    GUARD_SOURCE="the TAKX 5.8.0 jar list $CASE_LIST ($JAR_COUNT jars; the TAKX install not used)"
  fi
  compile_jar_cases "$src"
  # The jar with the most directories, renamed (only the entry check can see it) and as is.
  j=$(takx_jar "$src" "$CLASS_JAR")
  cp "$j" "$OUT/my-library.jar"
  add_impl "$OUT/my-library.jar"
  expect_refused "build8d-$src" "[$src] the TAKX jar with the most directories (renamed) as implementation" 'TAKX jars or classes \([0-9]+ entries\)'
  add_impl "$j"
  expect_refused "build8e-$src" "[$src] the TAKX jar with the most directories as implementation" "TAKX's own jars are on the runtime classpath.*$CLASS_JAR"
  # The jar with the fewest directories, renamed.
  j=$(takx_jar "$src" "$DATA_JAR")
  cp "$j" "$OUT/my-data.jar"
  add_impl "$OUT/my-data.jar"
  expect_refused "build8f-$src" "[$src] the TAKX jar with the fewest directories (renamed) as implementation" 'TAKX jars or classes \([0-9]+ entries\)'
  # The first jar of the list (load/), as is.
  j=$(takx_jar "$src" "$LOAD_JAR")
  add_impl "$j"
  expect_refused "build8g-$src" "[$src] the first TAKX jar of the list as implementation" "TAKX's own jars are on the runtime classpath.*$LOAD_JAR"
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  ok "[$src] TAKX's own jars fail the jar: takkernel-shared as a dependency, renamed and in resources; three jars picked from the list by role, as is and renamed"
}
if [ -n "$TAKX_INSTALL" ]; then
  guard_cases install
else
  skip "[install] TAKX's own jars from the TAKX install: no TAKX 5.8.0 install here (\$TAKX_HOME, /opt/TAKX)"
fi
if [ -n "$CASE_LIST" ]; then
  guard_cases list
  if [ -n "$TAKX_INSTALL" ]; then
    # The list against TAKX's real jars, too: renamed, their real entries are refused.
    GUARD=(-PtakxReactive.takxJarGuard=no-install); CASE_ENV_LIST=$CASE_LIST
    GUARD_SOURCE="the TAKX 5.8.0 jar list $CASE_LIST"
    for j in "$CLASS_JAR" "$DATA_JAR" "$LOAD_JAR"; do
      cp "$(takx_jar install "$j")" "$OUT/renamed-real.jar"
      add_impl "$OUT/renamed-real.jar"
      expect_refused build8-real "[list] a real TAKX jar, renamed" 'TAKX jars or classes \([0-9]+ entries\)'
    done
    cp "$OUT/build.gradle.saved" "$P/build.gradle"
    ok "[list] three of TAKX's real jars, renamed, fail the jar against the list alone"
  fi
  # 8h. A partial TAKX_HOME: load/platform-5.8.0.jar and nothing else. The jars it lacks come from the list.
  PARTIAL=$OUT/partial-takx
  rm -rf "$PARTIAL" && mkdir -p "$PARTIAL/load"
  cp "${TAKX_PLATFORM_JAR:-${TAKX_INSTALL:-/opt/TAKX}/load/platform-5.8.0.jar}" "$PARTIAL/load/platform-5.8.0.jar"
  if [ -n "$TAKX_INSTALL" ]; then j=$(takx_jar install "$CLASS_JAR"); else j=$(takx_jar list "$CLASS_JAR"); fi
  GUARD=(); CASE_ENV_LIST=$CASE_LIST
  # With /opt/TAKX installed too, its jars count as well (CI has none, so there the list stands in for them).
  GUARD_SOURCE="the TAKX 5.8.0 install at $(cd "$PARTIAL" && pwd -P)"
  cp "$j" "$OUT/my-library.jar"
  add_impl "$OUT/my-library.jar"
  (export TAKX_HOME=$PARTIAL; expect_refused build8h "[partial TAKX_HOME] the TAKX jar with the most directories (renamed)" 'TAKX jars or classes \([0-9]+ entries\)')
  add_impl "$j"
  (export TAKX_HOME=$PARTIAL; expect_refused build8h2 "[partial TAKX_HOME] the TAKX jar with the most directories" "TAKX's own jars are on the runtime classpath.*$CLASS_JAR")
  if [ -z "$TAKX_INSTALL" ]; then
    grep -qE "TAKX jar guard: the TAKX 5.8.0 install at [^,]*, and the TAKX jar list .* for the [0-9]+ of its $JAR_COUNT jars the install lacks" "$OUT/build8h.log" \
      || { grep 'TAKX jar guard' "$OUT/build8h.log"; fail "the partial TAKX_HOME did not fall back to the list per jar"; }
  fi
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  ok "[partial TAKX_HOME] a TAKX_HOME with only load/platform-5.8.0.jar, plus the list: a TAKX jar, renamed and as is, fails the jar"
else
  skip "[list] TAKX's own jars from the TAKX jar list: no list (\$TAKX_JAR_LIST, takx/takx-jars-5.8.0.txt) and no install to generate one from"
  skip "[partial TAKX_HOME] needs the TAKX jar list"
fi

# 8i. Neither an install nor a list: a clean plugin builds, with one warning saying what wasn't checked and how to
# enable it; the compile jars are still refused.
GUARD=(-PtakxReactive.takxJarGuard=no-install); CASE_ENV_LIST=""
cp "$OUT/build.gradle.saved" "$P/build.gradle"
run_gradle build8i || { show "$OUT/build8i.log"; fail "[neither] a clean plugin didn't build without a TAKX install or list"; }
[ -f "$JAR" ] || fail "[neither] no jar"
grep -qF "TAKX jar guard: only the 3 TAKX jars compiled against" "$OUT/build8i.log" || { grep 'TAKX jar guard' "$OUT/build8i.log"; fail "[neither] no source line"; }
[ "$(grep -c 'TAKX jar guard: NOT CHECKED' "$OUT/build8i.log")" = 1 ] || { grep 'TAKX jar guard' "$OUT/build8i.log"; fail "[neither] not exactly one warning"; }
grep -q "NOT CHECKED: .*no TAKX 5.8.0 install .* and no TAKX jar list. To check it, install TAKX 5.8.0 .* takxReactive.takxJarList .* TAKX_JAR_LIST" "$OUT/build8i.log" \
  || { grep 'TAKX jar guard' "$OUT/build8i.log"; fail "[neither] the warning doesn't say what wasn't checked and how to enable it"; }
GUARD_SOURCE="only the 3 TAKX jars compiled against"
rm -f "$JAR"
compile_jar_cases neither
cp "$OUT/build.gradle.saved" "$P/build.gradle"
ok "[neither] no TAKX install or list: a clean plugin builds with one NOT CHECKED warning; the compile jars still fail the jar"

# 8j. A made-up list (no TAKX data), so the list path is checked even without the private one (fork PRs).
FAKE_LIST=$OUT/fake-takx-jars.txt
cat > "$FAKE_LIST" <<'LIST'
# A synthetic TAKX jar list for scaffold-build.sh.
takx-version 5.8.0
jar fake-takx-core-1.0.jar
 fake/takx/core/
 fake/takx/core/impl/
jar fake-takx-data-1.0.jar
 fake/takx/data/res/
LIST
FAKE_SRC=$OUT/fake-takx-src
rm -rf "$FAKE_SRC" && mkdir -p "$FAKE_SRC/fake/takx/core/impl" "$FAKE_SRC/fake/takx/other"
printf 'x' > "$FAKE_SRC/fake/takx/core/impl/Impl.class"
printf 'x' > "$FAKE_SRC/fake/takx/other/Fine.class"
(cd "$FAKE_SRC" && jar --create --file "$OUT/fake-takx-core-1.0.jar" .)
cp "$OUT/fake-takx-core-1.0.jar" "$OUT/innocent-name.jar"
GUARD=(-PtakxReactive.takxJarGuard=no-install); CASE_ENV_LIST=$FAKE_LIST
GUARD_SOURCE="the TAKX 5.8.0 jar list $FAKE_LIST (2 jars; the TAKX install not used)"
add_impl "$OUT/innocent-name.jar"
expect_refused build8j "[synthetic list] a jar with an entry in a listed directory" 'TAKX jars or classes \(1 entries\): \[fake/takx/core/impl/Impl.class\]'
add_impl "$OUT/fake-takx-core-1.0.jar"
expect_refused build8j2 "[synthetic list] a jar named like a listed one" "TAKX's own jars are on the runtime classpath.*fake-takx-core-1.0.jar"
# The list as a gradle property, relative to the project, instead of the environment variable.
cp "$FAKE_LIST" "$P/fake-list.txt"
CASE_ENV_LIST=""; GUARD=(-PtakxReactive.takxJarGuard=no-install -PtakxReactive.takxJarList=fake-list.txt)
GUARD_SOURCE="the TAKX 5.8.0 jar list $P/fake-list.txt"
expect_refused build8j3 "[synthetic list, property] a jar named like a listed one" "TAKX's own jars are on the runtime classpath.*fake-takx-core-1.0.jar"
rm -f "$P/fake-list.txt"
# A list that is missing, for another version, or malformed fails the build and says why (never naming a line).
bad_list() { # log, what, list file, pattern
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  GUARD=(-PtakxReactive.takxJarGuard=no-install); CASE_ENV_LIST=$3
  if run_gradle "$1"; then fail "$2: built a jar"; fi
  grep -qE "$4" "$OUT/$1.log" || { show "$OUT/$1.log"; fail "$2: no message matching $4"; }
}
bad_list build8k "[synthetic list] a missing list" "$OUT/no-such-list.txt" 'The TAKX jar list .*no-such-list.txt .* is not a file'
sed 's/^takx-version 5.8.0$/takx-version 9.9.9/' "$FAKE_LIST" > "$OUT/fake-other-version.txt"
bad_list build8k2 "[synthetic list] a list for another TAKX version" "$OUT/fake-other-version.txt" 'is a TAKX jar list for TAKX 9.9.9, not 5.8.0'
printf 'takx-version 5.8.0\njar fake-takx-core-1.0.jar\nsecret-looking line\n' > "$OUT/fake-malformed.txt"
bad_list build8k3 "[synthetic list] a malformed list" "$OUT/fake-malformed.txt" 'fake-malformed.txt:3: not a TAKX jar list line'
! grep -q 'secret-looking' "$OUT/build8k3.log" || fail "[synthetic list] the error printed the list's line"
GUARD=(); CASE_ENV_LIST=""
cp "$OUT/build.gradle.saved" "$P/build.gradle"
ok "[synthetic list] a made-up list refuses its jars by name and by directory, from TAKX_JAR_LIST or takxReactive.takxJarList; a missing, other-version or malformed list fails and says why"

# Back to the scaffold as generated, rebuilt, for the caller (e.g. a TAKX session).
sed -i 's/^takxReactive.buildWeb=false$/takxReactive.buildWeb=true/' "$P/gradle.properties"
gradle jar > "$OUT/build9.log" 2>&1 || { show "$OUT/build9.log" 40; fail "final ./gradlew jar"; }
echo "PASS: $JAR"
