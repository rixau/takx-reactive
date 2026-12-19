#!/usr/bin/env bash
# build.sh: builds the multi-version fixture (#312): plugin A on this checkout's takx-reactive line and plugin B on the
# pinned earlier line of compat-commit (compat-runtime.sh), both as dev jars (the dev runtime, with the panel test
# hook the e2e drives), each with its own runtime and bridge bundled and relocated by the Gradle plugin of its line.
#
#   fixtures/multi-version/build.sh  -> fixtures/multi-version/plugin/build/a/libs/plugin.multi-version-a-0.1.0.jar
#                                       fixtures/multi-version/plugin/build/b/libs/plugin.multi-version-b-0.1.0.jar
#
# Plugin A's Gradle plugin, bridge and runtime: by default `./gradlew publishToMavenLocal` from this checkout into the
# scratch repository build/fixture-m2 at the repo root (as fixtures/arsenal-shaped/build.sh does); with
# MAVEN_REPO_LOCAL, that repository as it is (CI: ~/.m2 after the job's own publishToMavenLocal), checked to be this
# checkout's by content (check-fresh.sh). Plugin B's: compat-runtime.sh into MV_COMPAT_REPO (default
# build/multi-version-compat-m2 at the repo root), built once per pinned commit. ~/.m2 is never written here.
#
# Env: TAKX_PLATFORM_JAR, TAKX_KERNEL_ENGINE_JAR, TAKX_KERNEL_SHARED_JAR, TAKX_HOME, TAKX_JAR_LIST as for
# fixtures/arsenal-shaped/build.sh (default: the repo's takx/, then /opt/TAKX, only read). Java 17+. No npm.
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
FRESH=$ROOT/fixtures/arsenal-shaped/check-fresh.sh
V=$(tr -d '[:space:]' <"$ROOT/version.txt")

if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
  M2=$MAVEN_REPO_LOCAL
  again="publish again: ./gradlew -Dmaven.repo.local=$M2 publishToMavenLocal (or unset MAVEN_REPO_LOCAL to let build.sh do it)"
else
  M2=$ROOT/build/fixture-m2
  again="run build.sh again"
  echo "build.sh: publishToMavenLocal from this checkout into $M2"
  (cd "$ROOT" && timeout 900 ./gradlew --no-daemon -q -Dmaven.repo.local="$M2" :lib:publishToMavenLocal :runtime:publishToMavenLocal :gradle-plugin:publishToMavenLocal)
fi
check_m2() {
  "$FRESH" "$again" "$M2/dev/atakreactive/takx-bridge/$V/takx-bridge-$V.jar" bridge
  "$FRESH" "$again" "$M2/dev/atakreactive/takx-runtime-dev/$V/takx-runtime-dev-$V.jar" runtime
  "$FRESH" "$again" "$M2/dev/atakreactive/takx-gradle-plugin/$V/takx-gradle-plugin-$V.jar" gradle-plugin
}
check_m2

COMPAT_M2=${MV_COMPAT_REPO:-$ROOT/build/multi-version-compat-m2}
CV=$(timeout 1200 "$HERE/compat-runtime.sh" "$COMPAT_M2" | tail -n1)
[ "$CV" = "$("$HERE/compat-runtime.sh" --version)" ] || { echo "build.sh: compat-runtime.sh did not finish" >&2; exit 1; }
[ "$CV" != "$V" ] || { echo "build.sh: plugin B's line ($CV) must differ from this checkout's ($V)" >&2; exit 1; }

TAKX=$ROOT/takx
[ -z "${TAKX_PLATFORM_JAR:-}" ] && [ -f "$TAKX/platform-5.8.0.jar" ] && export TAKX_PLATFORM_JAR=$TAKX/platform-5.8.0.jar
[ -z "${TAKX_KERNEL_ENGINE_JAR:-}" ] && [ -f "$TAKX/takkernel-engine-9.11.5.jar" ] && export TAKX_KERNEL_ENGINE_JAR=$TAKX/takkernel-engine-9.11.5.jar
[ -z "${TAKX_KERNEL_SHARED_JAR:-}" ] && [ -f "$TAKX/takkernel-shared-9.11.5.jar" ] && export TAKX_KERNEL_SHARED_JAR=$TAKX/takkernel-shared-9.11.5.jar
[ -z "${TAKX_JAR_LIST:-}" ] && [ -f "$TAKX/takx-jars-5.8.0.txt" ] && export TAKX_JAR_LIST=$TAKX/takx-jars-5.8.0.txt

# build VARIANT LINE REPO: the variant's dev jar, then checks that it bundles LINE's dev runtime and bridge, relocated.
build() {
  local variant=$1 line=$2 repo=$3 jar pkg got
  jar=$HERE/plugin/build/$variant/libs/plugin.multi-version-$variant-0.1.0.jar
  pkg=takxr/multi_version_$variant
  echo "build.sh: plugin $variant on takx-reactive $line (from $repo)"
  rm -f "$jar"
  timeout 900 "$ROOT/gradlew" --no-daemon -q -p "$HERE/plugin" -Dmaven.repo.local="$repo" \
    -PtakxReactiveVersion="$line" -Pvariant="$variant" -PtakxReactiveDevJar=true clean jar
  [ -f "$jar" ] || { echo "build.sh: no $jar" >&2; exit 1; }
  got=$(unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r')
  grep -qx "TAKX-Reactive-Version: $line" <<<"$got" || { echo "build.sh: $jar is not stamped TAKX-Reactive-Version: $line" >&2; exit 1; }
  grep -qx "TAKX-Reactive-Runtime-Build: dev" <<<"$got" || { echo "build.sh: $jar does not bundle the dev runtime" >&2; exit 1; }
  got=$(java -cp "$jar" "${pkg//\//.}.bridge.BridgeInfo" | sed -n 's/^bridge=//p')
  [ "$got" = "$line" ] || { echo "build.sh: the bridge in $jar reports $got, expected $line" >&2; exit 1; }
  unzip -l "$jar" | grep -q " $pkg/runtime/ReactivePanel.class\$" || { echo "build.sh: $jar has no runtime relocated to $pkg" >&2; exit 1; }
  echo "build.sh: OK $jar (takx-reactive $line, dev runtime and bridge relocated into ${pkg//\//.})"
}
build a "$V" "$M2"
build b "$CV" "$COMPAT_M2"
check_m2
# B must bundle different runtime *code*, not only another version string: a compat-commit whose runtime sources are
# the same as this checkout's would make the suite prove nothing. runtime-differs.py compares the two relocated
# runtimes class by class (package names normalised, the classes that carry the version left out) and fails if they
# are the same.
python3 "$HERE/runtime-differs.py" \
  "$HERE/plugin/build/a/libs/plugin.multi-version-a-0.1.0.jar" a "$V" \
  "$HERE/plugin/build/b/libs/plugin.multi-version-b-0.1.0.jar" b "$CV" \
  || { echo "build.sh: plugin B's runtime ($CV, compat-commit) is the same code as plugin A's ($V): pin an earlier commit (README.md, \"Plugin B's runtime\")" >&2; exit 1; }
