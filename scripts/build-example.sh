#!/usr/bin/env bash
set -euo pipefail

# Builds the example plugin jar and the release runtime jar it installs with, from this checkout, and stages them
# with a SHA256SUMS in <out dir> for publish-example.yml. The example builds the bridge (lib/) and the SDK from
# source, so the jars carry this checkout's library code. Then checks the folder with check-example-preview.sh.
#
# Usage: scripts/build-example.sh <out dir>
# Env:   EXAMPLE_VERSION_SUFFIX  appended to example/version.txt in the example jar's manifest ("-pr12+0fd87e3");
#                                empty for a release.
# Needs the TAKX jars to compile against (scripts/download-takx-jar.sh, or a local /opt/TAKX).

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:?usage: $0 <out dir>}"
SUFFIX="${EXAMPLE_VERSION_SUFFIX:-}"
V=$(tr -d '[:space:]' < "$ROOT/version.txt")
EV=$(tr -d '[:space:]' < "$ROOT/example/version.txt")

# checkBuildStamps checks both runtime jars' build stamps, lib/ set and notices (docs/decisions/102-*.md). No
# tests: test.yml runs them on the same commit.
(cd "$ROOT" && ./gradlew --no-daemon :runtime:checkBuildStamps :example:jar -PexampleVersionSuffix="$SUFFIX")

rm -rf "$OUT" && mkdir -p "$OUT"
cp "$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar" "$OUT/"
cp "$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V.jar" "$OUT/"
(cd "$OUT" && sha256sum plugin.takx-reactive-example-"$EV".jar plugin.takx-reactive-runtime-"$V".jar > SHA256SUMS)

EXPECT_EXAMPLE_VERSION="$EV$SUFFIX" "$ROOT/scripts/check-example-preview.sh" "$OUT"
