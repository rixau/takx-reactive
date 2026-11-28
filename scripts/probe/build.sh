#!/usr/bin/env bash
# Builds the session probe plugin (plugin.takxprobe-0.1.0.jar) with plain javac, like the spike's build.sh.
# Usage: scripts/probe/build.sh   -> prints the jar path on the last line
# Env: TAKX_HOME (default /opt/TAKX), JDK17 (default /usr/lib/jvm/java-17-openjdk-amd64)
set -euo pipefail
cd "$(dirname "$0")"
TAKX=${TAKX_HOME:-/opt/TAKX}
JDK=${JDK17:-/usr/lib/jvm/java-17-openjdk-amd64}
OUT=build
JAR=$OUT/plugin.takxprobe-0.1.0.jar

rm -rf "$OUT/classes" && mkdir -p "$OUT/classes"
CP="$TAKX/load/platform-5.8.0.jar:$(find "$TAKX/modules" -name '*.jar' | tr '\n' ':')"
mapfile -t SRC < <(find src -name '*.java')
"$JDK/bin/javac" --release 17 -proc:none -nowarn -d "$OUT/classes" -cp "$CP" "${SRC[@]}"
rm -f "$JAR"
cp -r resources/. "$OUT/classes/"
"$JDK/bin/jar" --create --file "$JAR" -C "$OUT/classes" .
echo "$PWD/$JAR"
