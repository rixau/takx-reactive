#!/usr/bin/env bash
# check-local-consumer.sh: builds a plugin OUTSIDE this repo's Gradle build against the artifacts that
# `./gradlew publishToMavenLocal` installed in ~/.m2 (dev.atakreactive:takx-bridge, :takx-runtime), the way a
# plugin made by `takx-reactive init` consumes them before they are on Maven Central (#71).
#
# The scratch project resolves dev.atakreactive only from mavenLocal() (never this repo's projects), the bridge
# with `implementation` (merged into the plugin jar) and the runtime with `compileOnly`, plus the TAKX jars. It
# then checks the plugin jar carries the bridge and no runtime, JavaFX or TAKX classes.
#
# Usage: scripts/check-local-consumer.sh [--example] [--out DIR]
#   (default)  a one-class plugin that uses ReactivePanel and TakxBridge; compile and jar checks only.
#   --example  the example plugin's sources and its built web bundle (example/web/dist), giving an installable
#              plugin.takx-reactive-example-<v>.jar in DIR/build/libs (for scripts/takx-session.sh).
#   --out DIR  where to create the scratch project (default: a new temp dir). Must not exist or be empty.
#
# Prerequisite: ./gradlew publishToMavenLocal. TAKX jars are found like the repo's build: $TAKX_PLATFORM_JAR,
# $TAKX_KERNEL_ENGINE_JAR, $TAKX_KERNEL_SHARED_JAR, then takx/ in the repo, then /opt/TAKX.
set -euo pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
MODE=scratch
OUT=""
while [ $# -gt 0 ]; do
  case $1 in
    --example) MODE=example ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    -h|--help) sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 64 ;;
  esac
  shift
done

VERSION=$(tr -d '[:space:]' < "$REPO/version.txt")
TAKX_VERSION=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$REPO/build.gradle")
M2=${MAVEN_LOCAL:-$HOME/.m2/repository}/dev/atakreactive
for a in takx-bridge takx-runtime takx-runtime-dev; do
  [ -f "$M2/$a/$VERSION/$a-$VERSION.pom" ] \
    || { echo "dev.atakreactive:$a:$VERSION is not in ~/.m2; run ./gradlew publishToMavenLocal first" >&2; exit 1; }
done

find_jar() { # env var, file name, install path
  local env=$1 name=$2 install=$3
  if [ -n "${!env:-}" ]; then echo "${!env}"; return; fi
  for f in "$REPO/takx/$name" "$install"; do [ -f "$f" ] && { echo "$f"; return; }; done
  echo "$name not found (\$$env, $REPO/takx/, $install)" >&2; exit 1
}
KERNEL=/opt/TAKX/modules/gov/tak/kernel/main
TAKX_JARS="$(find_jar TAKX_PLATFORM_JAR "platform-$TAKX_VERSION.jar" "/opt/TAKX/load/platform-$TAKX_VERSION.jar"):$(
  find_jar TAKX_KERNEL_ENGINE_JAR takkernel-engine-9.11.5.jar "$KERNEL/takkernel-engine-9.11.5.jar"):$(
  find_jar TAKX_KERNEL_SHARED_JAR takkernel-shared-9.11.5.jar "$KERNEL/takkernel-shared-9.11.5.jar")"

if [ -z "$OUT" ]; then OUT=$(mktemp -d "${TMPDIR:-/tmp}/takx-consumer.XXXXXX"); fi
mkdir -p "$OUT"
[ -z "$(ls -A "$OUT")" ] || { echo "$OUT is not empty" >&2; exit 1; }
SRC=$OUT/src/main/java

if [ "$MODE" = example ]; then
  EXAMPLE_VERSION=$(tr -d '[:space:]' < "$REPO/example/version.txt")
  [ -f "$REPO/example/web/dist/index.html" ] \
    || { echo "example/web/dist is missing; run ./gradlew :example:webBuild first" >&2; exit 1; }
  NAME=plugin.takx-reactive-example
  PLUGIN_VERSION=$EXAMPLE_VERSION
  mkdir -p "$SRC" "$OUT/src/main/resources/web"
  cp -r "$REPO/example/src/main/java/." "$SRC/"
  cp -r "$REPO/example/src/main/resources/." "$OUT/src/main/resources/"
  cp -r "$REPO/example/web/dist/." "$OUT/src/main/resources/web/"
  # What example/build.gradle generates.
  cat > "$SRC/dev/atakreactive/takx/example/ExampleBuildInfo.java" <<EOF
package dev.atakreactive.takx.example;

public final class ExampleBuildInfo
{
    public static final String VERSION = "$EXAMPLE_VERSION";
    public static final String TAKX_REACTIVE_VERSION = "$VERSION";

    private ExampleBuildInfo()
    {
    }
}
EOF
else
  NAME=plugin.scratch-consumer
  PLUGIN_VERSION=0.0.1
  mkdir -p "$SRC/scratch"
  cat > "$SRC/scratch/ScratchPanel.java" <<'EOF'
package scratch;

import dev.atakreactive.takx.bridge.TakxBridge;
import dev.atakreactive.takx.runtime.ReactivePanel;
import gov.takx.api.configuration.IProgramEnvironment;

/** Compiles only if the bridge and the runtime resolve from ~/.m2. */
public final class ScratchPanel
{
    private ScratchPanel()
    {
    }

    public static ReactivePanel create(IProgramEnvironment env)
    {
        return ReactivePanel.builder("scratch-consumer", ScratchPanel.class).bridge(new TakxBridge(env)).build();
    }
}
EOF
fi

cat > "$OUT/settings.gradle" <<'EOF'
rootProject.name = 'takx-consumer'
EOF
cat > "$OUT/build.gradle" <<'EOF'
// A plugin outside the takx-reactive repo, consuming its locally installed artifacts.
plugins { id 'java' }

def takxReactive = providers.gradleProperty('takxReactiveVersion').get()

repositories {
    // dev.atakreactive comes only from ~/.m2 (./gradlew publishToMavenLocal in takx-reactive), never Central.
    mavenLocal { content { includeGroup 'dev.atakreactive' } }
    mavenCentral { content { excludeGroup 'dev.atakreactive' } }
}

dependencies {
    implementation "dev.atakreactive:takx-bridge:${takxReactive}"   // merged into the plugin jar
    compileOnly "dev.atakreactive:takx-runtime:${takxReactive}"     // TAKX loads it from its own plugin jar
    compileOnly files(providers.gradleProperty('takxJars').get().split(':'))
    // What TAKX 5.8.0 ships under /opt/TAKX/modules.
    compileOnly 'jakarta.inject:jakarta.inject-api:2.0.1'
    compileOnly 'jakarta.enterprise:jakarta.enterprise.cdi-api:4.0.1'
    compileOnly 'org.slf4j:slf4j-api:2.0.17'
}

version = providers.gradleProperty('pluginVersion').get()
base { archivesName = providers.gradleProperty('pluginName').get() }

tasks.withType(JavaCompile).configureEach {
    options.release = 17
    options.compilerArgs += ['-proc:none']
    options.encoding = 'UTF-8'
}

jar {
    from({ configurations.runtimeClasspath.collect { zipTree(it) } }) { exclude 'META-INF/**' }
}
EOF

echo "Scratch project: $OUT ($MODE, dev.atakreactive:*:$VERSION from ~/.m2)"
"$REPO/gradlew" -q -p "$OUT" jar --no-daemon \
  -PtakxReactiveVersion="$VERSION" -PtakxJars="$TAKX_JARS" -PpluginName="$NAME" -PpluginVersion="$PLUGIN_VERSION"

JAR=$OUT/build/libs/$NAME-$PLUGIN_VERSION.jar
[ -f "$JAR" ] || { echo "no $JAR" >&2; exit 1; }
LIST=$(unzip -Z1 "$JAR")
grep -qx 'dev/atakreactive/takx/bridge/TakxBridge.class' <<<"$LIST" \
  || { echo "$JAR does not carry the bridge" >&2; exit 1; }
BAD=$(grep -E '^dev/atakreactive/takx/runtime/|^javafx/|javafx-.*\.jar$|(platform|client|bootstrap|takkernel-.*)-[0-9.]+\.jar$' <<<"$LIST" || true)
[ -z "$BAD" ] || { echo "$JAR bundles the runtime, JavaFX or TAKX jars:" >&2; head -5 <<<"$BAD" >&2; exit 1; }
if [ "$MODE" = example ]; then
  grep -qx 'web/index.html' <<<"$LIST" || { echo "$JAR has no web/index.html" >&2; exit 1; }
fi
OUT_BRIDGE=$(java -cp "$JAR" dev.atakreactive.takx.bridge.BridgeInfo)
grep -qx "bridge=$VERSION" <<<"$OUT_BRIDGE" || { echo "bridge in $JAR reports: $OUT_BRIDGE" >&2; exit 1; }
echo "OK: $JAR (bridge $VERSION merged in; no runtime, JavaFX or TAKX classes)"
