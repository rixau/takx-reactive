#!/usr/bin/env bash
# build.sh: builds the Arsenal-shaped fixture (#184) the way a plugin outside the `init` scaffold is built: the web app
# in web/ with npm, then the plugin in plugin/ with its own Gradle build against dev.atakreactive:takx-bridge and
# :takx-runtime from a local Maven repository, then its bridge contract test.
#
#   fixtures/arsenal-shaped/build.sh       -> fixtures/arsenal-shaped/plugin/build/libs/plugin.arsenal-shaped-fixture-0.1.0.jar
#
# By default it first runs `./gradlew publishToMavenLocal` from this checkout into a scratch Maven repository
# (build/fixture-m2 at the repo root), so the fixture is always built against this checkout's bridge and runtime and
# ~/.m2 is never written.
#
# Env: MAVEN_REPO_LOCAL  build against this local Maven repository instead (e.g. ~/.m2/repository after your own
#                        `./gradlew publishToMavenLocal`), without publishing. Its bridge and runtime jars must have been
#                        built from this checkout's lib/ and runtime/ sources as they are now (check-fresh.sh compares
#                        content, #209), or the build stops and says to publish again.
#      TAKX_PLATFORM_JAR, TAKX_KERNEL_ENGINE_JAR, TAKX_KERNEL_SHARED_JAR, TAKX_HOME  where the TAKX compile jars are
#      (default: the repo's takx/, then /opt/TAKX, only read)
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
  for a in takx-bridge takx-runtime; do
    [ -f "$M2/dev/atakreactive/$a/$V/$a-$V.jar" ] \
      || { echo "build.sh: dev.atakreactive:$a:$V is not in $M2: run ./gradlew -Dmaven.repo.local=$M2 publishToMavenLocal at the repo root first" >&2; exit 1; }
  done
  again="publish again: ./gradlew -Dmaven.repo.local=$M2 publishToMavenLocal (or unset MAVEN_REPO_LOCAL to let build.sh do it)"
else
  M2=$ROOT/build/fixture-m2
  again="run build.sh again"
  echo "build.sh: publishToMavenLocal from this checkout into $M2"
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q -Dmaven.repo.local="$M2" publishToMavenLocal)
fi
# The bridge and runtime there must be this checkout's, by content: checked before the build and again after it, in
# case another worktree published into the same repository meanwhile.
check_m2() {
  "$HERE/check-fresh.sh" "$again" "$M2/dev/atakreactive/takx-bridge/$V/takx-bridge-$V.jar" bridge
  "$HERE/check-fresh.sh" "$again" "$M2/dev/atakreactive/takx-runtime/$V/takx-runtime-$V.jar" runtime
}
check_m2

echo "build.sh: web app (npm)"
(cd "$HERE/web" && timeout 600 npm ci --no-audit --no-fund --loglevel=error && timeout 300 npm run --silent build)
"$HERE/check-no-sdk.sh"

echo "build.sh: plugin (its own Gradle build, dev.atakreactive:*:$V from $M2)"
timeout 900 "$ROOT/gradlew" --no-daemon -q -p "$HERE/plugin" -Dmaven.repo.local="$M2" \
  -PtakxReactiveVersion="$V" -PwebDist="$HERE/web/dist" -PtakxSourceHash="$FIXTURE_HASH" -PtakxSources="$FIXTURE_SOURCES" \
  clean jar test

JAR=$HERE/plugin/build/libs/plugin.arsenal-shaped-fixture-0.1.0.jar
[ -f "$JAR" ] || { echo "build.sh: no $JAR" >&2; exit 1; }
"$HERE/check-no-sdk.sh" "$JAR"
BRIDGE=$(java -cp "$JAR" dev.atakreactive.takx.bridge.BridgeInfo)
grep -qx "bridge=$V" <<<"$BRIDGE" || { echo "build.sh: the bridge in $JAR reports: $BRIDGE" >&2; exit 1; }
check_m2
"$HERE/check-fresh.sh" "run build.sh again (a source changed during the build)" "$JAR" fixture
echo "build.sh: OK $JAR (bridge $V merged in, built from this checkout's sources)"
