#!/usr/bin/env bash
# check-jar-guard.sh: the takx-reactive Gradle plugin's jar guard still refuses, in the fixture's own build (#266): the
# fixture built with one of TAKX's compile jars added as an `implementation` dependency (so it would be merged into the
# jar) must fail, and say why. The dependency is added from outside by a Gradle init script, as a plugin author's
# mistake would add it to build.gradle; the build runs in a temp dir (its own build and project cache directories), so
# plugin/build and the jar ../build.sh built are left alone. Run by ../build.sh after the fixture's build.
#
#   fixtures/arsenal-shaped/check-jar-guard.sh M2 VERSION WEB_DIST
# M2: the local Maven repository build.sh built against. The TAKX jar: $TAKX_PLATFORM_JAR, else the TAKX install's
# ($TAKX_HOME, then /opt/TAKX; only read), the plugin's own lookup order.
# Exit 0 the build was refused by the guard, 1 it wasn't (or failed for another reason).
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
M2=${1:?local Maven repository}; V=${2:?takx-reactive version}; WEB_DIST=${3:?web dist}

jar=${TAKX_PLATFORM_JAR:-}
if [ -z "$jar" ]; then
  for home in ${TAKX_HOME:+"$TAKX_HOME"} /opt/TAKX; do
    if [ -f "$home/load/platform-5.8.0.jar" ]; then jar=$home/load/platform-5.8.0.jar; break; fi
  done
fi
[ -n "$jar" ] && [ -f "$jar" ] || { echo "check-jar-guard: no TAKX compile jar found (TAKX_PLATFORM_JAR, TAKX_HOME, /opt/TAKX)" >&2; exit 1; }

W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
cat >"$W/add-takx-jar.gradle" <<'EOF'
// A TAKX compile jar as `implementation`: what the jar guard must refuse.
gradle.beforeProject { p -> p.layout.buildDirectory.set(new File(System.getenv('GUARD_CHECK_DIR'), 'build')) }
gradle.afterProject { p -> p.dependencies.add('implementation', p.files(System.getenv('GUARD_CHECK_JAR'))) }
EOF

echo "check-jar-guard: the fixture with a TAKX compile jar ($(basename "$jar")) as implementation must not build"
rc=0
GUARD_CHECK_DIR=$W GUARD_CHECK_JAR=$jar timeout 900 "$ROOT/gradlew" --no-daemon -q -p "$HERE/plugin" \
  --project-cache-dir "$W/project-cache" -I "$W/add-takx-jar.gradle" -Dmaven.repo.local="$M2" \
  -PtakxReactiveVersion="$V" -PwebDist="$WEB_DIST" jar >"$W/log" 2>&1 || rc=$?
if [ "$rc" = 0 ]; then
  echo "check-jar-guard: FAIL: the fixture built with $(basename "$jar") as an implementation dependency" >&2
  exit 1
fi
if ! grep -q "TAKX's own jars are on the runtime classpath" "$W/log" || ! grep -qF "$(basename "$jar")" "$W/log"; then
  echo "check-jar-guard: FAIL: the build failed (exit $rc), but not with the jar guard's refusal naming $(basename "$jar"):" >&2
  tail -n 30 "$W/log" >&2
  exit 1
fi
if find "$W/build" -name '*.jar' -path '*/libs/*' 2>/dev/null | grep -q .; then
  echo "check-jar-guard: FAIL: the refused build left a jar in build/libs" >&2
  exit 1
fi
echo "check-jar-guard: OK refused: $(grep -m1 "TAKX's own jars are on the runtime classpath" "$W/log" | sed 's/^[^A-Za-z]*//')"
