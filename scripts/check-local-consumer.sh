#!/usr/bin/env bash
# check-local-consumer.sh: builds a plugin OUTSIDE this repo's Gradle build against the artifacts that
# `./gradlew publishToMavenLocal` installed, the way a plugin outside the scaffold consumes them before they are on
# Maven Central (#71), in the split model of 0.3 (#298, #308).
#
# The scratch project applies the takx-reactive Gradle plugin (dev.atakreactive.takx-reactive), resolved with its
# marker from the local Maven repository only, with the layout of a plugin outside the scaffold (no
# takx-reactive.json: pluginId, webDist and buildWeb=false in a takxReactive { } block). The plugin bundles the
# bridge and the runtime from the same repository, relocated into takxr.<plugin id>. The script then checks the jar:
# the relocated runtime and bridge at version.txt, nothing left in their own packages, the bundled-model manifest,
# web/, no JavaFX or TAKX jars, and that the relocated runtime's TakxPlugins.load still refuses an unrelocated runtime
# and the JavaFX host by content (#371). It also checks that the JavaFX host (dev.atakreactive:takx-javafx at
# javafx-host/version.txt), which TAKX needs beside such a plugin, is in the repository.
#
# Usage: scripts/check-local-consumer.sh [--example] [--out DIR]
#   (default)  a one-class plugin that uses ReactivePanel and TakxBridge, plus a web app that depends on the SDK
#              as an `npm pack` tarball (`file:` dependency), typechecked and built with Vite into the jar's web/.
#   --example  the example plugin's sources and its built web bundle (example/web/dist), giving an installable
#              plugin.takx-reactive-example-<v>.jar in DIR/build/libs (for scripts/takx-session.sh).
#   --out DIR  where to create the scratch project (default: a new temp dir). Must not exist or be empty.
#
# Env: MAVEN_REPO_LOCAL  the local Maven repository to read (default ~/.m2/repository), as for
#      ./gradlew -Dmaven.repo.local=<dir> publishToMavenLocal.
#
# Prerequisite: ./gradlew publishToMavenLocal, and Node/npm for the SDK (sdk/node_modules is installed if missing).
# TAKX jars are found like the repo's build: $TAKX_PLATFORM_JAR,
# $TAKX_KERNEL_ENGINE_JAR, $TAKX_KERNEL_SHARED_JAR, then takx/ in the repo, then /opt/TAKX.
set -euo pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
MODE=scratch
OUT=""
while [ $# -gt 0 ]; do
  case $1 in
    --example) MODE=example ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    -h|--help) sed -n '2,28p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 64 ;;
  esac
  shift
done

VERSION=$(tr -d '[:space:]' < "$REPO/version.txt")
TAKX_VERSION=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$REPO/build.gradle")
HOST_VERSION=$(tr -d '[:space:]' < "$REPO/javafx-host/version.txt")
REPO_LOCAL=${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}
[ -d "$REPO_LOCAL" ] || { echo "$REPO_LOCAL does not exist; run ./gradlew -Dmaven.repo.local=$REPO_LOCAL publishToMavenLocal first" >&2; exit 1; }
REPO_LOCAL=$(cd "$REPO_LOCAL" && pwd)
M2=$REPO_LOCAL/dev/atakreactive
for a in takx-bridge:$VERSION takx-runtime:$VERSION takx-runtime-dev:$VERSION takx-gradle-plugin:$VERSION takx-javafx:$HOST_VERSION; do
  v=${a#*:} a=${a%%:*}
  [ -f "$M2/$a/$v/$a-$v.pom" ] || {
    echo "dev.atakreactive:$a:$v is not in $REPO_LOCAL; run ./gradlew -Dmaven.repo.local=$REPO_LOCAL publishToMavenLocal first" >&2
    exit 1
  }
done
[ -f "$M2/takx-reactive/dev.atakreactive.takx-reactive.gradle.plugin/$VERSION/dev.atakreactive.takx-reactive.gradle.plugin-$VERSION.pom" ] \
  || { echo "the Gradle plugin's marker (dev.atakreactive.takx-reactive) $VERSION is not in $REPO_LOCAL" >&2; exit 1; }

find_jar() { # env var, file name, install path
  local env=$1 name=$2 install=$3
  if [ -n "${!env:-}" ]; then echo "${!env}"; return; fi
  for f in "$REPO/takx/$name" "$install"; do [ -f "$f" ] && { echo "$f"; return; }; done
  echo "$name not found (\$$env, $REPO/takx/, $install)" >&2; exit 1
}
KERNEL=/opt/TAKX/modules/gov/tak/kernel/main
# The Gradle plugin reads the same variables (then $TAKX_HOME, then /opt/TAKX).
TAKX_PLATFORM_JAR=$(find_jar TAKX_PLATFORM_JAR "platform-$TAKX_VERSION.jar" "/opt/TAKX/load/platform-$TAKX_VERSION.jar")
TAKX_KERNEL_ENGINE_JAR=$(find_jar TAKX_KERNEL_ENGINE_JAR takkernel-engine-9.11.5.jar "$KERNEL/takkernel-engine-9.11.5.jar")
TAKX_KERNEL_SHARED_JAR=$(find_jar TAKX_KERNEL_SHARED_JAR takkernel-shared-9.11.5.jar "$KERNEL/takkernel-shared-9.11.5.jar")
export TAKX_PLATFORM_JAR TAKX_KERNEL_ENGINE_JAR TAKX_KERNEL_SHARED_JAR
# The private TAKX jar list for the jar guard, where scripts/download-takx-jar.sh put it (as in CI).
if [ -z "${TAKX_JAR_LIST:-}" ] && [ -f "$REPO/takx/takx-jars-$TAKX_VERSION.txt" ]; then export TAKX_JAR_LIST=$REPO/takx/takx-jars-$TAKX_VERSION.txt; fi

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
  PLUGIN_ID=takx-reactive-example
  mkdir -p "$SRC" "$OUT/src/main/resources" "$OUT/web-dist"
  cp -r "$REPO/example/src/main/java/." "$SRC/"
  cp -r "$REPO/example/src/main/resources/." "$OUT/src/main/resources/"
  cp -r "$REPO/example/web/dist/." "$OUT/web-dist/"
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
  PLUGIN_ID=scratch-consumer
  PLUGIN_VERSION=0.0.1
  mkdir -p "$SRC/scratch"
  cat > "$SRC/scratch/ScratchPanel.java" <<'EOF'
package scratch;

import dev.atakreactive.takx.bridge.TakxBridge;
import dev.atakreactive.takx.runtime.ReactivePanel;
import gov.takx.api.configuration.IProgramEnvironment;

/** Compiles only if the bridge and the runtime resolve from the local Maven repository. */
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
  # The plugin class: in 0.3 it depends on the JavaFX host, which the Gradle plugin checks (#303).
  cat > "$SRC/scratch/ScratchPlugin.java" <<'EOF'
package scratch;

import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.PluginDependency;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.support.SupportedPlatformVersion;

@AppPlugin(
        spec = @PluginSpecification(family = "scratch", type = "Scratch Consumer", version = "0.0.1",
                iconPath = "", minimumSupportedVersion = SupportedPlatformVersion.V5_8),
        descriptor = @PluginDescriptor(name = "Scratch Consumer", description = "Scratch Consumer"))
@PluginDependency("plugin.takx-reactive-javafx")
public class ScratchPlugin extends AAppPlugin
{
    @Override
    public void start()
    {
    }

    @Override
    public void stop()
    {
    }

    @Override
    public void shutdown()
    {
    }
}
EOF

  # The SDK the way a plugin outside the repo gets it before npm: `npm pack` (prepack builds dist/), then a file:
  # dependency. Typechecking and bundling against the installed package catch a broken files/exports/types/prepack.
  [ -d "$REPO/sdk/node_modules" ] || (cd "$REPO/sdk" && npm ci --no-audit --no-fund >/dev/null)
  TGZ=$(cd "$REPO/sdk" && npm pack --silent --pack-destination "$OUT" | tail -1)
  [ -f "$OUT/$TGZ" ] || { echo "npm pack in sdk/ produced no tarball" >&2; exit 1; }
  WEB=$OUT/web
  mkdir -p "$WEB/src"
  cat > "$WEB/package.json" <<WEBEOF
{
  "name": "scratch-consumer-web",
  "private": true,
  "type": "module",
  "scripts": { "build": "tsc --noEmit && vite build" },
  "dependencies": {
    "@takx-reactive/sdk": "file:../$TGZ",
    "react": "^19.1.0",
    "react-dom": "^19.1.0"
  },
  "devDependencies": {
    "@types/react": "^19.1.0",
    "@types/react-dom": "^19.1.0",
    "@vitejs/plugin-react": "^4.4.1",
    "typescript": "~5.8.3",
    "vite": "^6.3.5"
  }
}
WEBEOF
  cat > "$WEB/tsconfig.json" <<'WEBEOF'
{
  "compilerOptions": {
    "target": "ES2020", "lib": ["ES2020", "DOM"], "module": "ESNext", "moduleResolution": "bundler",
    "jsx": "react-jsx", "strict": true, "noEmit": true, "isolatedModules": true
  },
  "include": ["src"]
}
WEBEOF
  cat > "$WEB/vite.config.ts" <<'WEBEOF'
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({ base: './', plugins: [react()] });
WEBEOF
  cat > "$WEB/index.html" <<'WEBEOF'
<!doctype html>
<html><head><meta charset="UTF-8" /><title>scratch</title></head>
<body><div id="root"></div><script type="module" src="./src/main.tsx"></script></body></html>
WEBEOF
  cat > "$WEB/src/main.tsx" <<'WEBEOF'
import { createRoot } from 'react-dom/client';
import { getVersionInfo, useDropdownVisible } from '@takx-reactive/sdk';

function App() {
  const visible: boolean = useDropdownVisible();
  return <p>{visible ? 'visible' : 'hidden'} {JSON.stringify(getVersionInfo())}</p>;
}

createRoot(document.getElementById('root')!).render(<App />);
WEBEOF
  (cd "$WEB" && npm install --no-audit --no-fund --loglevel=error >/dev/null && npm run --silent build >/dev/null) \
    || { echo "the scratch web app did not build against $TGZ" >&2; exit 1; }
  grep -qF "\"$VERSION\"" "$WEB"/dist/assets/*.js \
    || { echo "the bundle does not carry SDK version $VERSION" >&2; exit 1; }
  mkdir -p "$OUT/web-dist"
  cp -r "$WEB/dist/." "$OUT/web-dist/"
fi

cat > "$OUT/settings.gradle" <<'EOF'
// A plugin outside the takx-reactive repo, consuming its locally installed artifacts.
pluginManagement {
    repositories {
        // The Gradle plugin and its marker only from the local Maven repository (./gradlew publishToMavenLocal in
        // takx-reactive), never Central; Central for the plugin's own dependencies (ASM).
        mavenLocal { content { includeGroupByRegex 'dev\\.atakreactive(\\..*)?' } }
        mavenCentral { content { excludeGroupByRegex 'dev\\.atakreactive(\\..*)?' } }
    }
    plugins {
        id 'dev.atakreactive.takx-reactive' version providers.gradleProperty('takxReactiveVersion').get()
    }
}
rootProject.name = 'takx-consumer'
EOF
cat > "$OUT/gradle.properties" <<'EOF'
# dev.atakreactive (the bridge and the runtime the plugin bundles) from the local Maven repository too.
takxReactive.mavenLocal=true
EOF
cat > "$OUT/build.gradle" <<'EOF'
// The layout of a plugin outside the scaffold: no takx-reactive.json, the web app built elsewhere.
plugins { id 'dev.atakreactive.takx-reactive' }

version = providers.gradleProperty('pluginVersion').get()

takxReactive {
    pluginId = providers.gradleProperty('pluginId').get()
    webDist = file('web-dist')
    buildWeb = false
}
EOF

echo "Scratch project: $OUT ($MODE, dev.atakreactive:*:$VERSION from $REPO_LOCAL)"
"$REPO/gradlew" -q -p "$OUT" jar --no-daemon "-Dmaven.repo.local=$REPO_LOCAL" \
  -PtakxReactiveVersion="$VERSION" -PpluginId="$PLUGIN_ID" -PpluginVersion="$PLUGIN_VERSION"

JAR=$OUT/build/libs/$NAME-$PLUGIN_VERSION.jar
[ -f "$JAR" ] || { echo "no $JAR" >&2; exit 1; }
RELOC=takxr.${PLUGIN_ID//[.-]/_}
LIST=$(unzip -Z1 "$JAR")
for f in "${RELOC//.//}/bridge/TakxBridge.class" "${RELOC//.//}/runtime/ReactiveRuntime.class" web/index.html; do
  grep -qx "$f" <<<"$LIST" || { echo "$JAR has no $f" >&2; exit 1; }
done
BAD=$(grep -E '^dev/atakreactive/takx/(runtime|bridge|javafx)/|^javafx/|javafx-.*\.jar$|(platform|takkernel-(engine|shared))-[0-9.]+\.jar$' <<<"$LIST" || true)
[ -z "$BAD" ] || { echo "$JAR bundles an unrelocated runtime or bridge, the JavaFX host, JavaFX or TAKX jars:" >&2; head -5 <<<"$BAD" >&2; exit 1; }
MF=$(unzip -p "$JAR" META-INF/MANIFEST.MF | tr -d '\r')
for line in "TAKX-Reactive-Model: bundled" "TAKX-Reactive-Version: $VERSION" "TAKX-Reactive-Runtime-Build: release" "TAKX-Reactive-Package: $RELOC"; do
  grep -qxF "$line" <<<"$MF" || { echo "$JAR's manifest has no '$line'" >&2; exit 1; }
done
OUT_BRIDGE=$(java -cp "$JAR" "$RELOC.bridge.BridgeInfo")
grep -qx "bridge=$VERSION" <<<"$OUT_BRIDGE" || { echo "bridge in $JAR reports: $OUT_BRIDGE" >&2; exit 1; }
# TakxPlugins.load's content rules, run from the relocated runtime in this jar (#371): the relocator rewrites every
# string naming the runtime's package, so a marker it could reach would look for the plugin's own runtime instead of
# an unrelocated one. Through the relocated takxr.<id>.runtime.PluginJars: a 0.1/0.2 runtime under another name, the
# real 0.3 runtime library and the real JavaFX host (renamed) are refused; this plugin's own jar (its relocated
# runtime) under another name is not.
PROBE=$OUT/probe
mkdir -p "$PROBE/plugins"
cat > "$PROBE/RefusalProbe.java" <<'EOF'
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** args: plugin jar, relocated package, runtime library jar, host jar, an empty plugins folder. Exits 1 on any failure. */
public class RefusalProbe
{
    static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] a) throws Exception
    {
        Path pluginJar = Path.of(a[0]);
        Path dir = Path.of(a[4]).toRealPath();
        try (URLClassLoader cl = new URLClassLoader(new URL[] {pluginJar.toUri().toURL()}, null))
        {
            Class<?> c = cl.loadClass(a[1] + ".runtime.PluginJars");
            Method content = c.getDeclaredMethod("contentRefusal", Path.class);
            Method refusal = c.getDeclaredMethod("refusal", Path.class, Path.class);
            content.setAccessible(true);
            refusal.setAccessible(true);
            Path legacy = dir.resolve("plugin.renamed-0.2.0.jar");
            try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(legacy)))
            {
                z.putNextEntry(new ZipEntry("dev/atakreactive/takx/runtime/ReactiveRuntime.class"));
                z.closeEntry();
            }
            Path lib = Files.copy(Path.of(a[2]), dir.resolve("plugin.lib-1.0.jar"), StandardCopyOption.REPLACE_EXISTING);
            Path host = Files.copy(Path.of(a[3]), dir.resolve("plugin.fx-1.0.jar"), StandardCopyOption.REPLACE_EXISTING);
            Path own = Files.copy(pluginJar, dir.resolve("plugin.other-1.0.jar"), StandardCopyOption.REPLACE_EXISTING);
            refused(content, legacy, "holds an unrelocated takx-reactive runtime");
            refused(content, lib, "holds an unrelocated takx-reactive runtime");
            refused(content, host, "holds the takx-reactive JavaFX host");
            // The reverse (#371): another jar with a relocated runtime, e.g. another build of this plugin, is not one.
            check(own.getFileName() + " (a relocated runtime) by content", content.invoke(null, own), null);
            check(own.getFileName() + " by name", refusal.invoke(null, own, dir), null);
            Path named = Files.copy(legacy, dir.resolve("plugin.takx-reactive-runtime-0.2.0.jar"), StandardCopyOption.REPLACE_EXISTING);
            String byName = (String) refusal.invoke(null, named, dir);
            if (byName == null || !byName.contains("Rebuild the plugins that need it on takx-reactive 0.3") || byName.contains("install-runtime"))
                FAILURES.add(named.getFileName() + " by name: " + byName);
            java.lang.reflect.Field f = c.getDeclaredField("RUNTIME_PACKAGE");
            f.setAccessible(true);
            check("the relocated RUNTIME_PACKAGE", f.get(null), "dev/atakreactive/takx/runtime/");
            if (!FAILURES.isEmpty())
            {
                FAILURES.forEach(x -> System.err.println("FAIL " + c.getName() + ": " + x));
                System.exit(1);
            }
            System.out.println("refused by content from " + c.getName() + ": " + legacy.getFileName() + ", "
                + lib.getFileName() + " (the 0.3 runtime library), " + host.getFileName() + " (the JavaFX host); not "
                + own.getFileName() + " (a relocated runtime)");
        }
    }

    static void refused(Method content, Path jar, String part) throws Exception
    {
        String why = (String) content.invoke(null, jar);
        if (why == null || !why.contains(part)) FAILURES.add(jar.getFileName() + " not refused (" + part + "): " + why);
    }

    static void check(String what, Object got, Object want)
    {
        if (want == null ? got != null : !want.equals(got)) FAILURES.add(what + ": " + got + ", expected " + want);
    }
}
EOF
java "$PROBE/RefusalProbe.java" "$JAR" "$RELOC" "$M2/takx-runtime/$VERSION/takx-runtime-$VERSION.jar" \
  "$M2/takx-javafx/$HOST_VERSION/takx-javafx-$HOST_VERSION.jar" "$PROBE/plugins" \
  || { echo "$JAR: the relocated runtime's TakxPlugins.load content rules are wrong (#371)" >&2; exit 1; }
echo "OK: $JAR (runtime and bridge $VERSION bundled in $RELOC; nothing unrelocated, no JavaFX or TAKX classes${TGZ:+; web/ built against $TGZ}; JavaFX host $HOST_VERSION in $REPO_LOCAL)"
