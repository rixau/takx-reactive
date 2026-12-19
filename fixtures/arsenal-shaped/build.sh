#!/usr/bin/env bash
# build.sh: builds the Arsenal-shaped fixture (#184) the way a plugin outside the `init` scaffold is built: the web app
# in web/ with npm, then the plugin in plugin/ with its own Gradle build, which applies the takx-reactive Gradle plugin
# (dev.atakreactive.takx-reactive, #262) and bundles dev.atakreactive:takx-bridge and :takx-runtime, relocated (#303),
# all from a local Maven repository, then its bridge contract test, then checks that the plugin's jar guard still
# refuses a TAKX jar (check-jar-guard.sh, #266). Then the same plugin as a dev jar (-PtakxReactiveDevJar=true: the dev
# runtime, :takx-runtime-dev, with the panel test hook e2e/run.sh drives, #150). In TAKX either runs on the JavaFX host
# alone (plugin.takx-reactive-javafx, #309).
#
#   fixtures/arsenal-shaped/build.sh  -> fixtures/arsenal-shaped/plugin/build/libs/plugin.arsenal-shaped-fixture-0.1.0.jar
#                                        (release)
#                                        fixtures/arsenal-shaped/plugin/build/dev-libs/plugin.arsenal-shaped-fixture-0.1.0.jar
#                                        (dev: for the e2e only)
#
# By default it first runs `./gradlew publishToMavenLocal` from this checkout into a scratch Maven repository
# (build/fixture-m2 at the repo root), so the fixture is always built with this checkout's Gradle plugin, bridge and
# runtime and ~/.m2 is never written.
#
# Env: MAVEN_REPO_LOCAL  build against this local Maven repository instead (e.g. ~/.m2/repository after your own
#                        `./gradlew publishToMavenLocal`), without publishing. Its Gradle plugin, bridge and runtime
#                        jars (release and dev) must have been built from this checkout's gradle-plugin/, lib/ and
#                        runtime/ sources as they are now (check-fresh.sh compares content, #209), or the build stops and
#                        says to publish again.
#      TAKX_PLATFORM_JAR, TAKX_KERNEL_ENGINE_JAR, TAKX_KERNEL_SHARED_JAR, TAKX_HOME  where the TAKX compile jars are
#      (default: the repo's takx/, then $TAKX_HOME, then /opt/TAKX, only read)
#      TAKX_JAR_LIST  the TAKX jar list for the plugin's jar guard (default: the repo's takx/ list, if there)
# Needs Node 20+ and npm (the web build), Java 17+. Exit 0 with the jar built and checked.
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
V=$(tr -d '[:space:]' <"$ROOT/version.txt")
# The fixture jar's own stamp (#209): hashed before anything is built, so an edit during the build makes it stale.
FIXTURE_HASH=$("$HERE/source-hash.sh" fixture)
FIXTURE_SOURCES=$("$HERE/source-hash.sh" --paths fixture | paste -sd' ')
if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
  M2=$MAVEN_REPO_LOCAL
  for a in takx-bridge/$V/takx-bridge-$V.jar takx-runtime/$V/takx-runtime-$V.jar takx-runtime-dev/$V/takx-runtime-dev-$V.jar \
           takx-gradle-plugin/$V/takx-gradle-plugin-$V.jar \
           takx-reactive/dev.atakreactive.takx-reactive.gradle.plugin/$V/dev.atakreactive.takx-reactive.gradle.plugin-$V.pom; do
    [ -f "$M2/dev/atakreactive/$a" ] \
      || { echo "build.sh: dev.atakreactive/$a is not in $M2: run ./gradlew -Dmaven.repo.local=$M2 publishToMavenLocal at the repo root first" >&2; exit 1; }
  done
  again="publish again: ./gradlew -Dmaven.repo.local=$M2 publishToMavenLocal (or unset MAVEN_REPO_LOCAL to let build.sh do it)"
else
  M2=$ROOT/build/fixture-m2
  again="run build.sh again"
  echo "build.sh: publishToMavenLocal from this checkout into $M2"
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q -Dmaven.repo.local="$M2" publishToMavenLocal)
fi
# The Gradle plugin, bridge and runtime there must be this checkout's, by content: checked before the build and again
# after it, in case another worktree published into the same repository meanwhile.
check_m2() {
  "$HERE/check-fresh.sh" "$again" "$M2/dev/atakreactive/takx-bridge/$V/takx-bridge-$V.jar" bridge
  "$HERE/check-fresh.sh" "$again" "$M2/dev/atakreactive/takx-runtime/$V/takx-runtime-$V.jar" runtime
  "$HERE/check-fresh.sh" "$again" "$M2/dev/atakreactive/takx-runtime-dev/$V/takx-runtime-dev-$V.jar" runtime
  "$HERE/check-fresh.sh" "$again" "$M2/dev/atakreactive/takx-gradle-plugin/$V/takx-gradle-plugin-$V.jar" gradle-plugin
}
check_m2

echo "build.sh: web app (npm)"
(cd "$HERE/web" && timeout 600 npm ci --no-audit --no-fund --loglevel=error && timeout 300 npm run --silent build)
"$HERE/check-no-sdk.sh"

# The TAKX compile jars and jar list scripts/download-takx-jar.sh put in the repo's takx/ (CI), for the Gradle plugin,
# which looks for them in their env vars, then $TAKX_HOME and /opt/TAKX.
TAKX=$ROOT/takx
[ -z "${TAKX_PLATFORM_JAR:-}" ] && [ -f "$TAKX/platform-5.8.0.jar" ] && export TAKX_PLATFORM_JAR=$TAKX/platform-5.8.0.jar
[ -z "${TAKX_KERNEL_ENGINE_JAR:-}" ] && [ -f "$TAKX/takkernel-engine-9.11.5.jar" ] && export TAKX_KERNEL_ENGINE_JAR=$TAKX/takkernel-engine-9.11.5.jar
[ -z "${TAKX_KERNEL_SHARED_JAR:-}" ] && [ -f "$TAKX/takkernel-shared-9.11.5.jar" ] && export TAKX_KERNEL_SHARED_JAR=$TAKX/takkernel-shared-9.11.5.jar
[ -z "${TAKX_JAR_LIST:-}" ] && [ -f "$TAKX/takx-jars-5.8.0.txt" ] && export TAKX_JAR_LIST=$TAKX/takx-jars-5.8.0.txt

echo "build.sh: plugin (its own Gradle build with the takx-reactive Gradle plugin, dev.atakreactive:*:$V from $M2)"
timeout 900 "$ROOT/gradlew" --no-daemon -q -p "$HERE/plugin" -Dmaven.repo.local="$M2" \
  -PtakxReactiveVersion="$V" -PwebDist="$HERE/web/dist" -PtakxSourceHash="$FIXTURE_HASH" -PtakxSources="$FIXTURE_SOURCES" \
  clean jar test

JAR=$HERE/plugin/build/libs/plugin.arsenal-shaped-fixture-0.1.0.jar
DEV_JAR=$HERE/plugin/build/dev-libs/plugin.arsenal-shaped-fixture-0.1.0.jar
# check_jar JAR BUILD: no SDK in its page, the bridge as the Gradle plugin relocated it (#303: takxr.<plugin id, [.-]
# to _>.bridge) reports this version, and the runtime build the jar says it bundles (release or dev).
check_jar() {
  [ -f "$1" ] || { echo "build.sh: no $1" >&2; exit 1; }
  "$HERE/check-no-sdk.sh" "$1"
  local bridge build
  bridge=$(java -cp "$1" takxr.arsenal_shaped_fixture.bridge.BridgeInfo)
  grep -qx "bridge=$V" <<<"$bridge" || { echo "build.sh: the bridge in $1 reports: $bridge" >&2; exit 1; }
  build=$(unzip -p "$1" META-INF/MANIFEST.MF | tr -d '\r' | sed -n 's/^TAKX-Reactive-Runtime-Build: //p')
  [ "$build" = "$2" ] || { echo "build.sh: $1 says TAKX-Reactive-Runtime-Build: $build, expected $2" >&2; exit 1; }
}
check_jar "$JAR" release
"$HERE/check-jar-guard.sh" "$M2" "$V" "$HERE/web/dist"

echo "build.sh: dev jar (-PtakxReactiveDevJar=true: the dev runtime, with the panel test hook the e2e drives)"
rm -f "$DEV_JAR"
timeout 900 "$ROOT/gradlew" --no-daemon -q -p "$HERE/plugin" -Dmaven.repo.local="$M2" \
  -PtakxReactiveVersion="$V" -PwebDist="$HERE/web/dist" -PtakxSourceHash="$FIXTURE_HASH" -PtakxSources="$FIXTURE_SOURCES" \
  -PtakxReactiveDevJar=true jar
check_jar "$DEV_JAR" dev
[ -f "$JAR" ] || { echo "build.sh: the dev build removed $JAR" >&2; exit 1; }

check_m2
"$HERE/check-fresh.sh" "run build.sh again (a source changed during the build)" "$JAR" fixture
"$HERE/check-fresh.sh" "run build.sh again (a source changed during the build)" "$DEV_JAR" fixture
echo "build.sh: OK $JAR (runtime and bridge $V bundled, relocated; built from this checkout's sources)"
echo "build.sh: OK $DEV_JAR (the same with the dev runtime: for the e2e only)"
