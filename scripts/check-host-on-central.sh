#!/usr/bin/env bash
set -euo pipefail

# Refuses a JavaFX host jar whose version is already on Maven Central with other bytes (#311): Central never replaces
# a version, so a host built from a checkout that changed it without bumping javafx-host/version.txt must not go out
# under that version anywhere (the example kit, its pre-release, Arsenal C2). Not on Central, or byte-identical: ok.
# The decision is publish-maven.sh own-versions', on a throw-away Maven layout holding only this jar.
#
# Usage: scripts/check-host-on-central.sh <plugin.takx-reactive-javafx-<hv>.jar> [--dry-run] [--require-on-central]
#   The jar's name must carry javafx-host/version.txt's version. --dry-run: a Central that doesn't answer clearly is
#   a warning (a preview); without it, a failure (before an upload). Other bytes fail either way.
#   --require-on-central (#360; the Arsenal C2 host upload): the version must already be on Central, byte-identical.
#   Not on Central yet exits 3 (so a caller can tell it from other bytes), or only warns with --dry-run. Without it, a
#   version not on Central yet could carry any bytes into Arsenal C2 under a version Central later publishes others for.
# Env: CENTRAL_REPO_URL (default https://repo1.maven.org/maven2; file:// works), as for publish-maven.sh.

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="${1:?usage: $0 <host jar> [--dry-run] [--require-on-central]}"; shift
OPTS=()
for a in "$@"; do
  case "$a" in --dry-run|--require-on-central) OPTS+=("$a") ;; *) echo "check-host-on-central: unknown argument $a" >&2; exit 2 ;; esac
done
HV=$(tr -d '[:space:]' < "$ROOT/javafx-host/version.txt")
[ "$(basename "$JAR")" = "plugin.takx-reactive-javafx-$HV.jar" ] \
    || { echo "::error::check-host-on-central: $(basename "$JAR") is not plugin.takx-reactive-javafx-$HV.jar (javafx-host/version.txt)" >&2; exit 1; }
[ -s "$JAR" ] || { echo "::error::check-host-on-central: $JAR is missing or empty" >&2; exit 1; }
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/staging/dev/atakreactive/takx-javafx/$HV"
cp "$JAR" "$T/staging/dev/atakreactive/takx-javafx/$HV/takx-javafx-$HV.jar"
"$ROOT/scripts/publish-maven.sh" own-versions --dir "$T/staging" "${OPTS[@]}"
