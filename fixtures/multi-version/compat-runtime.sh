#!/usr/bin/env bash
# compat-runtime.sh: plugin B's takx-reactive line (#312). Publishes the takx-reactive Gradle plugin, bridge and runtime
# (release and dev) of the pinned earlier release/0.3.0 commit in compat-commit into a Maven repository, stamped with a
# version of their own, 0.3.0-compat.<short sha>, so plugin B bundles a runtime that is a different version (and
# different code) from the HEAD runtime plugin A bundles. Built in a temporary git worktree of that commit, removed at
# the end; the version is written into that worktree's version.txt only, so the Gradle plugin, bridge and runtime agree
# on it (the Gradle plugin's guard requires runtime == bridge == takxReactive.version).
#
#   fixtures/multi-version/compat-runtime.sh <maven repo dir>   # prints the version on its last line
#   fixtures/multi-version/compat-runtime.sh --version          # only prints the version
#
# A repository that already holds that version's artifacts, published by this script from that commit (its stamp file),
# is reused as it is. Env: the TAKX compile jars as for the root build (TAKX_PLATFORM_JAR, ...; default: the repo's
# takx/, then /opt/TAKX, only read). Never writes ~/.m2: the repository is the argument (-Dmaven.repo.local).
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
PIN=$(tr -d '[:space:]' <"$HERE/compat-commit")
[[ $PIN =~ ^[0-9a-f]{40}$ ]] || { echo "compat-runtime: $HERE/compat-commit must hold a full commit id, got '$PIN'" >&2; exit 64; }
BASE=$(tr -d '[:space:]' <"$ROOT/version.txt")
BASE=${BASE%%-*}
V="$BASE-compat.${PIN:0:7}"
if [ "${1:-}" = --version ]; then echo "$V"; exit 0; fi
M2=${1:?usage: compat-runtime.sh <maven repo dir>}
mkdir -p "$M2"
M2=$(cd "$M2" && pwd)

STAMP=$M2/dev/atakreactive/.compat-$V
want=(takx-bridge/$V/takx-bridge-$V.jar takx-runtime/$V/takx-runtime-$V.jar takx-runtime-dev/$V/takx-runtime-dev-$V.jar
      takx-gradle-plugin/$V/takx-gradle-plugin-$V.jar
      takx-reactive/dev.atakreactive.takx-reactive.gradle.plugin/$V/dev.atakreactive.takx-reactive.gradle.plugin-$V.pom)
have=1
for a in "${want[@]}"; do [ -f "$M2/dev/atakreactive/$a" ] || have=0; done
if [ "$have" = 1 ] && [ "$(cat "$STAMP" 2>/dev/null)" = "$PIN" ]; then
  echo "compat-runtime: $V already in $M2 (from $PIN)"
  echo "$V"
  exit 0
fi

# The commit: in this clone already, or fetched by id (CI checks out one commit only).
if ! git -C "$ROOT" cat-file -e "$PIN^{commit}" 2>/dev/null; then
  echo "compat-runtime: fetching $PIN"
  timeout 300 git -C "$ROOT" fetch -q --depth 1 origin "$PIN"
fi
WORK=$(mktemp -d "${TMPDIR:-/tmp}/mv-compat.XXXXXX")
cleanup() {
  git -C "$ROOT" worktree remove --force "$WORK/src" >/dev/null 2>&1 || true
  git -C "$ROOT" worktree prune >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT
git -C "$ROOT" worktree add -q --detach "$WORK/src" "$PIN"
echo "$V" >"$WORK/src/version.txt"

# The TAKX compile jars scripts/download-takx-jar.sh put in this checkout's takx/ (CI), as fixtures/arsenal-shaped/build.sh does.
TAKX=$ROOT/takx
[ -z "${TAKX_PLATFORM_JAR:-}" ] && [ -f "$TAKX/platform-5.8.0.jar" ] && export TAKX_PLATFORM_JAR=$TAKX/platform-5.8.0.jar
[ -z "${TAKX_KERNEL_ENGINE_JAR:-}" ] && [ -f "$TAKX/takkernel-engine-9.11.5.jar" ] && export TAKX_KERNEL_ENGINE_JAR=$TAKX/takkernel-engine-9.11.5.jar
[ -z "${TAKX_KERNEL_SHARED_JAR:-}" ] && [ -f "$TAKX/takkernel-shared-9.11.5.jar" ] && export TAKX_KERNEL_SHARED_JAR=$TAKX/takkernel-shared-9.11.5.jar
[ -z "${TAKX_JAR_LIST:-}" ] && [ -f "$TAKX/takx-jars-5.8.0.txt" ] && export TAKX_JAR_LIST=$TAKX/takx-jars-5.8.0.txt

echo "compat-runtime: building takx-reactive $V from $PIN (Gradle plugin, bridge, runtime and dev runtime) into $M2"
rm -f "$STAMP"
(cd "$WORK/src" && timeout 900 ./gradlew --no-daemon -q -Dmaven.repo.local="$M2" \
  :lib:publishToMavenLocal :runtime:publishToMavenLocal :gradle-plugin:publishToMavenLocal)
for a in "${want[@]}"; do
  [ -f "$M2/dev/atakreactive/$a" ] || { echo "compat-runtime: the build did not publish dev.atakreactive/$a" >&2; exit 1; }
done
echo "$PIN" >"$STAMP"
echo "$V"
