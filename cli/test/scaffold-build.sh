#!/usr/bin/env bash
# scaffold-build.sh: scaffolds a plugin with the built CLI (`init --local <this repo>`) and builds it with real Gradle
# against the artifacts in ~/.m2, then checks the jar and the build's switches (#72):
#   1. ./gradlew jar: jar contents (plugin class, bridge merged in, web/ bundle; no runtime, JavaFX or TAKX jars).
#   2. A second run with nothing changed: webBuild is up to date.
#   2b. `takx-reactive build` (#74) runs the same Gradle build: the jar it reports has the same entries and CRCs as
#      ./gradlew jar's, it passes the CLI's jar check, and stdout carries only the jar path.
#   2c. `takx-reactive dev install` (#76) on a stand-in TAKX install whose launcher fails: real Gradle builds the dev jar
#      (-PtakxReactiveDevJar=true, no web build) and resolves dev.atakreactive:takx-runtime-dev from ~/.m2; both are
#      installed (the runtime under its plain name, a dev build); a second run rebuilds nothing.
#   3. takxReactive.buildWeb=false with the bundle present and failing node/npm/npx stubs first on PATH: builds.
#   4. takxReactive.buildWeb=false without web/dist: fails with the "commit web/dist" message.
#   5. buildWeb=true and a web build that produces no bundle: fails with the "produced no bundle" message.
#   6. index.html with a root-absolute asset URL: fails; a dev jar (-PtakxReactiveDevJar=true) skips the check.
#   7. The runtime as an `implementation` dependency: the jar task fails (it would bundle the runtime).
#   8. TAKX's own jars (docs/decisions/88-takx-jar-manifest.md), with the TAKX install's jars plus the committed TAKX
#      jar manifest (only where an install is present, else every case reports "skip") and with the manifest alone
#      (always, as in CI). Each time: a compile jar as an `implementation` dependency, renamed (so only the entry check
#      sees it) and whole under resources; android-port as is and renamed; gdaldata (data files only) renamed; client
#      as is. Then a partial TAKX_HOME (only load/platform-5.8.0.jar): android-port, renamed and as is. The jar task
#      fails every time. Without the install, the non-compile jars are made from the manifest's directories. Last:
#      without the manifest, the jar fails and says why, install or not.
#
# Usage: cli/test/scaffold-build.sh [--self-check] [--out DIR]
#   --self-check  scaffold with the headless self-check overlay (as the TAKX session does).
#   --out DIR     where to scaffold (default: a new temp dir); left in place for inspection.
#
# Prerequisites: `npm run build` in cli/, `./gradlew publishToMavenLocal` in this repo, sdk/node_modules (for
# `npm pack`), and the TAKX jars ($TAKX_PLATFORM_JAR etc., the repo's takx/ folder, or /opt/TAKX).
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

[ -n "$OUT" ] || OUT=$(mktemp -d "${TMPDIR:-/tmp}/takx-scaffold.XXXXXX")
P=$OUT/scaffold-check
V=$(tr -d '[:space:]' < "$REPO/version.txt")
ID=dev.scaffoldcheck.app
JAR=$P/build/libs/plugin.$ID-0.1.0.jar
fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { echo "ok: $*"; }
gradle() { (cd "$P" && ./gradlew --console=plain --no-daemon "$@"); }

TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$CLI" init "$P" --yes --local "$REPO" --package dev.scaffoldcheck.app \
  --name 'Scaffold Check' "${SELF_CHECK[@]}"

# 1. The jar.
gradle jar > "$OUT/build1.log" 2>&1 || { tail -40 "$OUT/build1.log"; fail "./gradlew jar"; }
[ -f "$JAR" ] || fail "no $JAR"
LIST=$(unzip -Z1 "$JAR")
for f in web/index.html web/takxready-counter.js dev/scaffoldcheck/app/ScaffoldCheckPlugin.class \
  dev/scaffoldcheck/app/TakxReactiveBuildInfo.class icons/plugin.png dev/atakreactive/takx/bridge/TakxBridge.class; do
  grep -qx "$f" <<<"$LIST" || fail "$JAR has no $f"
done
grep -q '^web/assets/.*\.js$' <<<"$LIST" || fail "$JAR has no web/assets/*.js"
BAD=$(grep -E '^dev/atakreactive/takx/runtime/|^javafx/|javafx-.*\.jar$|(platform|client|bootstrap|takkernel-.*)-[0-9.]+\.jar$' <<<"$LIST" || true)
[ -z "$BAD" ] || fail "$JAR bundles the runtime, JavaFX or TAKX jars: $(head -3 <<<"$BAD")"
if [ ${#SELF_CHECK[@]} -eq 0 ]; then
  ! grep -q 'SelfCheck' <<<"$LIST" || fail "a scaffold without --self-check has self-check classes"
else
  grep -qx 'dev/scaffoldcheck/app/TakxReactiveSelfCheck.class' <<<"$LIST" || fail "no self-check class"
fi
[ "$(java -cp "$JAR" dev.atakreactive.takx.bridge.BridgeInfo | sed -n 's/^bridge=//p')" = "$V" ] || fail "bridge version"
javap -constants -cp "$JAR" dev.scaffoldcheck.app.TakxReactiveBuildInfo | grep -qF "PLUGIN_ID = \"$ID\"" \
  || fail "TakxReactiveBuildInfo.PLUGIN_ID"
grep -qF "\"$V\"" "$P"/web/dist/assets/*.js || fail "the bundle does not carry SDK version $V"
ok "jar: $(wc -l <<<"$LIST") entries, plugin class, bridge $V merged in, web/ bundle; no runtime, JavaFX or TAKX jars"

# 2. Up to date.
gradle jar > "$OUT/build2.log" 2>&1 || { tail -40 "$OUT/build2.log"; fail "second ./gradlew jar"; }
grep -q '^> Task :webBuild UP-TO-DATE' "$OUT/build2.log" || { cat "$OUT/build2.log"; fail "webBuild not up to date"; }
ok "an unchanged web/ is up to date"

# 2b. takx-reactive build = ./gradlew jar.
contents() { unzip -v "$1" | awk '$7 ~ /^[0-9a-f]{8}$/ { print $7, $8 }' | sort; }
cp "$JAR" "$OUT/gradlew-jar.jar"
rm -rf "$P/build/libs"
(cd "$P/web/src" && TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$CLI" build) > "$OUT/cli-build.out" 2> "$OUT/cli-build.log" \
  || { tail -40 "$OUT/cli-build.log"; fail "takx-reactive build"; }
[ "$(cat "$OUT/cli-build.out")" = "$JAR" ] || fail "takx-reactive build printed '$(cat "$OUT/cli-build.out")', not $JAR"
grep -q "^✓ Built build/libs/plugin.$ID-0.1.0.jar (" "$OUT/cli-build.log" || { cat "$OUT/cli-build.log"; fail "no size line"; }
[ "$(contents "$JAR")" = "$(contents "$OUT/gradlew-jar.jar")" ] \
  || { diff <(contents "$OUT/gradlew-jar.jar") <(contents "$JAR") | head; fail "takx-reactive build's jar differs from ./gradlew jar's"; }
ok "takx-reactive build: same $(contents "$JAR" | wc -l) entries and CRCs as ./gradlew jar; jar check passed"

# 2c. takx-reactive dev install: real Gradle for the dev jar and the dev runtime. The stand-in install has the real
# platform jar (the jar guard reads it) and a launcher that fails, so the CLI installs and then reports that TAKX
# didn't start. Nothing outside $OUT is touched: its own state dir, ProjectData and lock file.
FAKE=$OUT/dev-takx
mkdir -p "$FAKE/load" "$FAKE/plugins" "$OUT/dev-data/ProjectData"
ln -sf "${TAKX_PLATFORM_JAR:-/opt/TAKX/load/platform-5.8.0.jar}" "$FAKE/load/platform-5.8.0.jar"
printf '#!/bin/sh\nexit 3\n' > "$FAKE/TAKX" && chmod +x "$FAKE/TAKX"
dev_install() {
  (cd "$P" && TAKX_REACTIVE_NO_UPDATE_CHECK=1 TAKX_HOME="$FAKE" XDG_STATE_HOME="$OUT/dev-state" TAKX_LOCK_FILE="$OUT/no.lock" \
    TAKX_PROJECTDATA_DIR="$OUT/dev-data" node "$CLI" dev install --no-autostart </dev/null)
}
if dev_install > "$OUT/dev1.log" 2>&1; then cat "$OUT/dev1.log"; fail "dev install succeeded with a launcher that fails"; fi
grep -q "Building the dev jar: ./gradlew jar takxReactiveDevRuntime -PtakxReactiveDevJar=true" "$OUT/dev1.log" \
  || { tail -40 "$OUT/dev1.log"; fail "dev install didn't build the dev jar and runtime"; }
grep -q "Installed for dev, but TAKX didn't start" "$OUT/dev1.log" || { tail -20 "$OUT/dev1.log"; fail "no start failure message"; }
[ "$(ls "$FAKE/plugins")" = "$(printf 'plugin.%s-0.1.0.jar\nplugin.takx-reactive-runtime-%s.jar' "$ID" "$V")" ] \
  || { ls -la "$FAKE/plugins"; fail "dev install didn't install exactly the dev jar and the runtime"; }
unzip -p "$FAKE/plugins/plugin.takx-reactive-runtime-$V.jar" META-INF/MANIFEST.MF | grep -q '^TAKX-Reactive-Build: dev' \
  || fail "the installed runtime isn't the dev build"
if unzip -Z1 "$FAKE/plugins/plugin.$ID-0.1.0.jar" | grep -q '^web/index.html$' && ! [ -f "$P/web/dist/index.html" ]; then
  fail "the dev jar has a web bundle it didn't build"
fi
if dev_install > "$OUT/dev2.log" 2>&1; then fail "second dev install succeeded with a launcher that fails"; fi
grep -q "Java side unchanged" "$OUT/dev2.log" || { tail -20 "$OUT/dev2.log"; fail "second dev install rebuilt"; }
if grep -q "./gradlew" "$OUT/dev2.log"; then tail -20 "$OUT/dev2.log"; fail "second dev install ran Gradle"; fi
ok "takx-reactive dev install: real Gradle built the dev jar and resolved the dev runtime; nothing rebuilt the second time"

# 3. buildWeb=false, bundle present, no usable Node.
STUBS=$OUT/failing-node
mkdir -p "$STUBS"
for t in node npm npx; do printf '#!/bin/sh\necho "%s called" >> "%s/calls"\nexit 97\n' "$t" "$STUBS" > "$STUBS/$t"; chmod +x "$STUBS/$t"; done
sed -i 's/^takxReactive.buildWeb=true$/takxReactive.buildWeb=false/' "$P/gradle.properties"
grep -qx 'takxReactive.buildWeb=false' "$P/gradle.properties" || fail "could not set the switch"
rm -f "$JAR"
touch "$P/web/src/App.tsx" # a web/ change that would otherwise run the web build
PATH="$STUBS:$PATH" gradle jar > "$OUT/build3.log" 2>&1 || { tail -40 "$OUT/build3.log"; fail "buildWeb=false build"; }
[ ! -f "$STUBS/calls" ] || fail "buildWeb=false still called: $(cat "$STUBS/calls")"
grep -q '^> Task :webBuild SKIPPED' "$OUT/build3.log" || fail "webBuild not skipped"
grep -qx web/index.html <<<"$(unzip -Z1 "$JAR")" || fail "buildWeb=false jar has no web/index.html"
ok "buildWeb=false: no node/npm/npx called, the committed bundle is in the jar"

# 4. buildWeb=false, no bundle.
mv "$P/web/dist" "$OUT/dist.saved"
if PATH="$STUBS:$PATH" gradle jar > "$OUT/build4.log" 2>&1; then fail "buildWeb=false without web/dist built"; fi
grep -q 'takxReactive.buildWeb=false skips the web build: build web/' "$OUT/build4.log" \
  || { tail -30 "$OUT/build4.log"; fail "no buildWeb=false message"; }
ok "buildWeb=false without web/dist fails: commit web/dist"

# 5. buildWeb=true, the web build writes nothing.
sed -i 's/^takxReactive.buildWeb=false$/takxReactive.buildWeb=true/' "$P/gradle.properties"
cp "$P/web/package.json" "$OUT/package.json.saved"
sed -i 's/"build": "tsc --noEmit && vite build"/"build": "node -e 0"/' "$P/web/package.json"
if gradle jar > "$OUT/build5.log" 2>&1; then fail "a web build without a bundle built a jar"; fi
grep -q 'the web build produced no bundle' "$OUT/build5.log" || { tail -30 "$OUT/build5.log"; fail "no 'no bundle' message"; }
ok "a web build that produces no bundle fails"
cp "$OUT/package.json.saved" "$P/web/package.json"

# 6. Root-absolute assets; a dev jar skips the check.
sed -i 's/^takxReactive.buildWeb=true$/takxReactive.buildWeb=false/' "$P/gradle.properties"
rm -rf "$P/web/dist" && mv "$OUT/dist.saved" "$P/web/dist"
sed -i 's#src="\./assets/#src="/assets/#' "$P/web/dist/index.html"
if gradle jar > "$OUT/build6.log" 2>&1; then fail "root-absolute assets built a jar"; fi
grep -q 'loads root-absolute URLs \[/assets/' "$OUT/build6.log" || { tail -30 "$OUT/build6.log"; fail "no root-absolute message"; }
gradle jar -PtakxReactiveDevJar=true > "$OUT/build6b.log" 2>&1 || { tail -30 "$OUT/build6b.log"; fail "dev jar"; }
grep -q '^> Task :checkWebBundle SKIPPED' "$OUT/build6b.log" || fail "a dev jar ran the bundle check"
ok "root-absolute asset URLs fail the jar; a dev jar skips the check"
sed -i 's#src="/assets/#src="./assets/#' "$P/web/dist/index.html"

# 7. The runtime bundled by mistake.
cp "$P/build.gradle" "$OUT/build.gradle.saved"
printf '\ndependencies { implementation "dev.atakreactive:takx-runtime:%s" }\n' "$V" >> "$P/build.gradle"
if gradle jar > "$OUT/build7.log" 2>&1; then fail "a jar bundling the runtime built"; fi
grep -q 'it bundles JavaFX, the runtime or TAKX jars' "$OUT/build7.log" || { tail -30 "$OUT/build7.log"; fail "no bundling message"; }
[ ! -f "$JAR" ] || fail "the bad jar was left in build/libs"
cp "$OUT/build.gradle.saved" "$P/build.gradle"
ok "a jar bundling the runtime fails and is removed"

# 8. TAKX's own jars, with each of the guard's sources.
SHARED=${TAKX_KERNEL_SHARED_JAR:-${TAKX_HOME:-/opt/TAKX}/modules/gov/tak/kernel/main/takkernel-shared-9.11.5.jar}
[ -f "$SHARED" ] || fail "no TAKX kernel jar at $SHARED for step 8"
# Every entry of it is TAKX's, and each is refused (the guard ignores META-INF/** and module-info.class).
SHARED_ENTRIES=$(unzip -Z1 "$SHARED" | grep -v '/$' | grep -v '^META-INF/' | grep -cvx 'module-info.class')
MANIFEST=$P/gradle/takx-reactive/takx-jars-5.8.0.txt
[ -f "$MANIFEST" ] || fail "the scaffold has no TAKX jar manifest at $MANIFEST"
TAKX_INSTALL=""
for h in "${TAKX_HOME:-}" /opt/TAKX; do
  if [ -n "$h" ] && [ -f "$h/load/platform-5.8.0.jar" ]; then TAKX_INSTALL=$h; break; fi
done
skip() { echo "skip: $*"; }
add_impl() { cp "$OUT/build.gradle.saved" "$P/build.gradle"; printf '\ndependencies { implementation files("%s") }\n' "$1" >> "$P/build.gradle"; }
GUARD=()
expect_refused() { # log name, what, pattern the message must contain
  if gradle jar "${GUARD[@]}" > "$OUT/$1.log" 2>&1; then fail "$2 built a jar"; fi
  grep -qE "$3" "$OUT/$1.log" || { tail -30 "$OUT/$1.log"; fail "$2: no message matching $3"; }
  grep -qF "TAKX jar guard: $GUARD_SOURCE" "$OUT/$1.log" || { grep 'TAKX jar guard' "$OUT/$1.log"; fail "$2: the guard did not use $GUARD_SOURCE"; }
  [ ! -f "$JAR" ] || fail "$2: the bad jar was left in build/libs"
}
# A stand-in for a TAKX jar the build machine doesn't have, made from the manifest: a class in each of its
# directories. TAKX's bytes never leave the install.
from_manifest() { # jar name in the manifest, output jar
  local d=$OUT/from-manifest/$1 list=$OUT/from-manifest/$1.list e f
  rm -rf "$d" && mkdir -p "$d"
  awk -v j="$1" '/^jar /{n=$2; sub(/.*\//,"",n); on=(n==j); next} /^ / && on {print substr($0,2)}' "$MANIFEST" > "$list"
  [ -s "$list" ] || fail "$1 is not in $MANIFEST"
  while IFS= read -r e; do
    mkdir -p "$d/$e" && printf 'not TAKX code\n' > "$d/${e}TakxGuardProbe.class"
  done < "$list"
  rm -f "$2" && (cd "$d" && jar --create --file "$2" .)
}
takx_jar() { # source, jar name, path under the install: prints a jar to use
  if [ "$1" = install ]; then echo "$TAKX_INSTALL/$3"; return; fi
  mkdir -p "$OUT/from-manifest/jars"
  from_manifest "$2" "$OUT/from-manifest/jars/$2" && echo "$OUT/from-manifest/jars/$2"
}
guard_cases() { # install (the install's jars and the manifest, the default) | manifest (the manifest alone)
  local src=$1 android gdaldata client
  if [ "$src" = install ]; then
    GUARD=()
    GUARD_SOURCE="the TAKX 5.8.0 install at $(cd "$TAKX_INSTALL" && pwd -P), and the jar manifest gradle/takx-reactive/takx-jars-5.8.0.txt for the 0 of its"
  else
    GUARD=(-PtakxReactive.takxJarGuard=manifest)
    GUARD_SOURCE="the TAKX 5.8.0 jar manifest gradle/takx-reactive/takx-jars-5.8.0.txt"
  fi
  # 8a. A compile jar as an `implementation` dependency: named before anything is packed.
  add_impl "$SHARED"
  expect_refused "build8a-$src" "[$src] takkernel-shared as implementation" "TAKX's own jars are on the runtime classpath.*takkernel-shared-9.11.5.jar"
  # 8b. The same jar under another name: its entries, unpacked into the plugin jar, are matched against TAKX's.
  cp "$SHARED" "$OUT/renamed-library.jar"
  add_impl "$OUT/renamed-library.jar"
  expect_refused "build8b-$src" "[$src] a renamed TAKX jar" "bundles JavaFX, the runtime or TAKX jars or classes \\($SHARED_ENTRIES entries\\)"
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  # 8c. A whole TAKX jar among the resources.
  mkdir -p "$P/src/main/resources/lib"
  cp "$SHARED" "$P/src/main/resources/lib/"
  expect_refused "build8c-$src" "[$src] a whole TAKX jar in resources" 'lib/takkernel-shared-9.11.5.jar'
  rm -rf "$P/src/main/resources/lib"
  # 8d/8e. A third-party jar of the kernel module (android.*), renamed (only the entry check can see it) and as is.
  android=$(takx_jar "$src" android-port-7.0.1.jar modules/gov/tak/kernel/main/android-port-7.0.1.jar)
  cp "$android" "$OUT/my-android.jar"
  add_impl "$OUT/my-android.jar"
  expect_refused "build8d-$src" "[$src] android-port (renamed) as implementation" 'TAKX jars or classes \([0-9]+ entries\): \[android/'
  add_impl "$android"
  expect_refused "build8e-$src" "[$src] android-port as implementation" "TAKX's own jars are on the runtime classpath.*android-port-7.0.1.jar"
  # 8f. A jar of data files only (no classes): matched by exact path.
  gdaldata=$(takx_jar "$src" gdaldata-5.2.0.jar modules/gov/tak/kernel/main/gdaldata-5.2.0.jar)
  cp "$gdaldata" "$OUT/my-gdal-data.jar"
  add_impl "$OUT/my-gdal-data.jar"
  expect_refused "build8f-$src" "[$src] gdaldata (renamed) as implementation" 'TAKX jars or classes \([0-9]+ entries\): \[gdal/data/'
  # 8g. TAKX's client jar, as is.
  client=$(takx_jar "$src" client-5.8.0.jar load/client-5.8.0.jar)
  add_impl "$client"
  expect_refused "build8g-$src" "[$src] client as implementation" "TAKX's own jars are on the runtime classpath.*client-5.8.0.jar"
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  ok "[$src] TAKX's own jars fail the jar: takkernel-shared as a dependency, renamed and in resources; android-port as is and renamed; gdaldata renamed; client"
}
if [ -n "$TAKX_INSTALL" ]; then
  guard_cases install
  # The manifest against TAKX's real jars, too: renamed, android-port's and gdaldata's real entries are refused.
  GUARD=(-PtakxReactive.takxJarGuard=manifest)
  GUARD_SOURCE="the TAKX 5.8.0 jar manifest"
  for j in modules/gov/tak/kernel/main/android-port-7.0.1.jar modules/gov/tak/kernel/main/gdaldata-5.2.0.jar modules/gov/tak/kernel/main/jassimp-5.2.0-tak.jar; do
    cp "$TAKX_INSTALL/$j" "$OUT/renamed-real.jar"
    add_impl "$OUT/renamed-real.jar"
    expect_refused build8-real "[manifest] $(basename "$j") (real, renamed)" 'TAKX jars or classes \([0-9]+ entries\)'
  done
  cp "$OUT/build.gradle.saved" "$P/build.gradle"
  ok "[manifest] TAKX's real android-port, gdaldata and jassimp, renamed, fail the jar"
  ANDROID_REAL=$TAKX_INSTALL/modules/gov/tak/kernel/main/android-port-7.0.1.jar
else
  skip "[install] TAKX's own jars from the TAKX install: no TAKX 5.8.0 install here (\$TAKX_HOME, /opt/TAKX)"
  skip "[manifest] the manifest against TAKX's real jars: no TAKX 5.8.0 install here"
fi
guard_cases manifest
# 8h. A partial TAKX_HOME: load/platform-5.8.0.jar and nothing else. The jars it lacks still come from the manifest.
PARTIAL=$OUT/partial-takx
rm -rf "$PARTIAL" && mkdir -p "$PARTIAL/load"
cp "${TAKX_PLATFORM_JAR:-${TAKX_INSTALL:-/opt/TAKX}/load/platform-5.8.0.jar}" "$PARTIAL/load/platform-5.8.0.jar"
android=${ANDROID_REAL:-$(takx_jar manifest android-port-7.0.1.jar -)}
GUARD=()
# With /opt/TAKX installed too, its jars count as well (CI has none, so there the manifest stands in for them).
GUARD_SOURCE="the TAKX 5.8.0 install at $(cd "$PARTIAL" && pwd -P)"
cp "$android" "$OUT/my-android.jar"
add_impl "$OUT/my-android.jar"
(export TAKX_HOME=$PARTIAL; expect_refused build8h "[partial TAKX_HOME] android-port (renamed)" 'TAKX jars or classes \([0-9]+ entries\): \[android/')
add_impl "$android"
(export TAKX_HOME=$PARTIAL; expect_refused build8h2 "[partial TAKX_HOME] android-port" "TAKX's own jars are on the runtime classpath.*android-port-7.0.1.jar")
if [ -z "$TAKX_INSTALL" ]; then
  grep -qE "TAKX jar guard: the TAKX 5.8.0 install at [^,]*, and the jar manifest .* for the 16[0-9] of its 169 jars the install lacks" "$OUT/build8h.log" \
    || { grep 'TAKX jar guard' "$OUT/build8h.log"; fail "the partial TAKX_HOME did not fall back to the manifest per jar"; }
fi
cp "$OUT/build.gradle.saved" "$P/build.gradle"
ok "[partial TAKX_HOME] a TAKX_HOME with only load/platform-5.8.0.jar: android-port, renamed and as is, fails the jar"
# 8i. No manifest: the jar fails and says why, before anything is packed, install or not.
mv "$MANIFEST" "$OUT/takx-jars.saved"
GUARD=()
if gradle jar > "$OUT/build8i.log" 2>&1; then fail "a jar built without the TAKX jar manifest"; fi
grep -q "Can't tell which jars TAKX 5.8.0 ships.*gradle/takx-reactive/takx-jars-5.8.0.txt is missing" "$OUT/build8i.log" \
  || { tail -30 "$OUT/build8i.log"; fail "no missing-manifest message"; }
[ ! -f "$JAR" ] || fail "a jar was left in build/libs without a guard"
mv "$OUT/takx-jars.saved" "$MANIFEST"
ok "without the TAKX jar manifest, the jar fails and says why${TAKX_INSTALL:+ (even with the TAKX install)}"

# Back to the scaffold as generated, rebuilt, for the caller (e.g. a TAKX session).
sed -i 's/^takxReactive.buildWeb=false$/takxReactive.buildWeb=true/' "$P/gradle.properties"
gradle jar > "$OUT/build9.log" 2>&1 || { tail -40 "$OUT/build9.log"; fail "final ./gradlew jar"; }
echo "PASS: $JAR"
