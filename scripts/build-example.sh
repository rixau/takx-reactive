#!/usr/bin/env bash
set -euo pipefail

# Builds the example plugin jar and the JavaFX host jar it runs on, from this checkout, and stages them with a
# SHA256SUMS in <out dir> for publish-example.yml. Since 0.3 the example bundles its own relocated runtime and bridge
# (#309) and needs only the host in TAKX, plugin.takx-reactive-javafx-<hv>.jar at javafx-host/version.txt (#298, #311);
# the runtime is a library, not something to install. The example builds the bridge (lib/), the runtime and the SDK
# from source, so the jars carry this checkout's library code. Then checks the folder with check-example-preview.sh.
#
# Usage: scripts/build-example.sh <out dir>
# Env:   EXAMPLE_VERSION_SUFFIX  appended to example/version.txt in the example jar's manifest ("-pr12+0fd87e3");
#                                empty for a release.
# Needs the TAKX jars to compile against (scripts/download-takx-jar.sh, or a local /opt/TAKX).

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:?usage: $0 <out dir>}"
SUFFIX="${EXAMPLE_VERSION_SUFFIX:-}"
HV=$(tr -d '[:space:]' < "$ROOT/javafx-host/version.txt")
EV=$(tr -d '[:space:]' < "$ROOT/example/version.txt")
EX="plugin.takx-reactive-example-$EV.jar"
HOST="plugin.takx-reactive-javafx-$HV.jar"

# checkHostJar checks the host's lib/ set (OpenJFX for linux and the Windows overlay), natives and notices (#102,
# #301); the example's jar task runs the Gradle plugin's bundle and release-jar checks (#309). No tests: test.yml runs
# them on the same commit. Only the release example jar (:example:jar), never :example:devJar's test-hook build.
"$ROOT/scripts/gradlew-429.sh" --no-daemon :javafx-host:checkHostJar :example:jar -PexampleVersionSuffix="$SUFFIX"

rm -rf "$OUT" && mkdir -p "$OUT"
cp "$ROOT/example/build/libs/$EX" "$OUT/"
cp "$ROOT/javafx-host/build/libs/$HOST" "$OUT/"
(cd "$OUT" && sha256sum "$EX" "$HOST" > SHA256SUMS)

EXPECT_EXAMPLE_VERSION="$EV$SUFFIX" EXPECT_HOST_VERSION="$HV" "$ROOT/scripts/check-example-preview.sh" "$OUT"
# The host goes out labelled javafx-host/version.txt: refuse it when Central already holds that version with other
# bytes (a host change without a version bump, #311). A Central that doesn't answer only warns here; the ac2 job checks
# again, strictly, before it uploads the host.
"$ROOT/scripts/check-host-on-central.sh" "$OUT/$HOST" --dry-run
