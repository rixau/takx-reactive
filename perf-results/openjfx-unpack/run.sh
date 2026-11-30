#!/usr/bin/env bash
# Times OpenJFX's native-library unpack (#106; #1 "Known risks": JavaFX unpacks 108 MB of native libraries).
# OpenJFX's NativeLibLoader copies each .so out of its jar into <user.home>/.openjfx/cache/<version>/ and loads it
# from there. Each run uses a fresh user.home: "cold" is the first load (no cache), "warm" the second (cache present).
# Needs no display and no TAKX. Writes JSON lines to stdout.
#
#   perf-results/openjfx-unpack/run.sh <runtime jar> [runs] > perf-results/0.1.0/openjfx-unpack.jsonl
set -euo pipefail
JAR=$1; RUNS=${2:-10}
JAVA=${JAVA:-java}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
(cd "$W" && unzip -q "$JAR" 'lib/*-linux.jar')
javac --release 17 -d "$W/out" "$(dirname "$0")/UnpackCost.java"
CP="$W/out:$(ls "$W"/lib/*.jar | tr '\n' ':')"
for i in $(seq 1 "$RUNS"); do
  H="$W/home$i"; mkdir -p "$H"; sync
  for c in cold warm; do
    printf '{"run":%d,"cache":"%s","r":%s}\n' "$i" "$c" "$("$JAVA" -Duser.home="$H" -cp "$CP" UnpackCost | tail -1)"
  done
  echo "{\"run\":$i,\"cacheMb\":$(du -sm "$H/.openjfx/cache" | cut -f1)}"
  rm -rf "$H"
done
