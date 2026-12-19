#!/usr/bin/env bash
# takx-ci-e2e.sh: the runtime in a real TAKX, as CI runs it (#150, part 3): isolated sessions (scripts/takx-session.sh
# --isolated) on the TAKX install at $TAKX_HOME (CI: scripts/takx-ci-install.sh fetch), against the jars and the CLI
# already built in this checkout. Each session installs the JavaFX host (plugin.takx-reactive-javafx, #301) and the
# plugins, which carry their own runtime (#309); never a shared runtime jar. Prints only what may go in a public log.
#
#   TAKX_HOME=/path/to/install scripts/takx-ci-e2e.sh [--out DIR] [SUITE...]
#
# Suites (default: all five):
#   hook            the example's dev jar driven only through its own runtime's panel test hook
#                   (example/e2e/run-hook-e2e.sh)
#   hook-release    the example's release jar refuses the hook (run-hook-e2e.sh --release)
#   example-all     the example's own checks, `--checks all` (Test page, demo pages, panel lifecycle), its release jar
#   arsenal-fixture the Arsenal-shaped fixture driven through its own runtime's test hook (fixtures/arsenal-shaped/e2e/
#                   run.sh, #184), with the example's dev jar alongside
#   multi-version   two plugins on different takx-reactive runtime versions in one TAKX (fixtures/multi-version/e2e/
#                   run.sh, #312): A first, B first, both at once, and HiDPI, four sessions; needs xwd (x11-apps)
# Every session installs the JavaFX host and the plugins, each with its own runtime (#309). Build first:
# ./gradlew :javafx-host:jar :example:jar :example:devJar, fixtures/arsenal-shaped/build.sh,
# fixtures/multi-version/build.sh, and the CLI.
#
# Public logs: a session's console lines are printed with every line that names something on the private TAKX jar
# list removed ($TAKX_JAR_LIST, else takx/takx-jars-<v>.txt; scripts/download-takx-jar.sh --list-only). Without the
# list only the verdict lines are printed. TAKX's own logs (takx.log, error.log, output.log) are never printed, only
# counted: they name TAKX's internals (#140). Their copies stay in --out (default: a temp dir, removed at the end
# unless --out is given) for a local rerun. Never upload --out as a CI artifact.
#
# Exit 0 if every suite passed, else 1 (each suite still runs). 64 on bad usage, 5 without a TAKX install.
set -uo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
EV=$(tr -d '[:space:]' <"$ROOT/example/version.txt")
TAKX=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$ROOT/build.gradle")
OUT="" KEEP=0 SUITES=()
while [ $# -gt 0 ]; do
  case $1 in
    --out) OUT=${2:?--out needs a directory}; KEEP=1; shift 2 ;;
    hook|hook-release|example-all|arsenal-fixture|multi-version) SUITES+=("$1"); shift ;;
    -h|--help) sed -n '2,/^set -uo/{/^set -uo/d;s/^# \{0,1\}//;p}' "$0"; exit 0 ;;
    *) echo "takx-ci-e2e: unknown argument '$1'" >&2; exit 64 ;;
  esac
done
[ ${#SUITES[@]} -gt 0 ] || SUITES=(hook hook-release example-all arsenal-fixture multi-version)
[ -n "${TAKX_HOME:-}" ] && [ -x "$TAKX_HOME/TAKX" ] || { echo "takx-ci-e2e: TAKX_HOME must be a TAKX install (scripts/takx-ci-install.sh fetch)" >&2; exit 5; }
if [ -z "$OUT" ]; then OUT=$(mktemp -d "${TMPDIR:-/tmp}/takx-ci-e2e.XXXXXX"); else mkdir -p "$OUT"; fi
OUT=$(cd "$OUT" && pwd)
[ "$KEEP" = 1 ] || trap 'rm -rf "$OUT"' EXIT

# What may not be printed: the list's tokens (scripts/takx-list-tokens.sh), in a file outside the output.
LIST=${TAKX_JAR_LIST:-$ROOT/takx/takx-jars-$TAKX.txt}
TOKENS=""
if [ -f "$LIST" ]; then
  TOKENS=$(mktemp); trap 'rm -f "$TOKENS"; [ "$KEEP" = 1 ] || rm -rf "$OUT"' EXIT
  "$ROOT/scripts/takx-list-tokens.sh" "$LIST" "$ROOT/build.gradle" >"$TOKENS" || { echo "takx-ci-e2e: can't read the TAKX jar list" >&2; exit 5; }
else
  echo "takx-ci-e2e: no TAKX jar list ($LIST): printing verdict lines only"
fi
# scrub FILE [LINES]: its last LINES lines, without a line naming anything on the list; without the list, nothing.
scrub() {
  local lines kept n
  [ -f "$1" ] || return 0
  if [ -z "$TOKENS" ]; then echo "  ($(grep -c . "$1") lines not shown: no TAKX jar list to check them against)"; return 0; fi
  lines=$(tail -n "${2:-40}" "$1")
  kept=$(grep -v -F -f "$TOKENS" <<<"$lines" || true)
  n=$(( $(grep -c . <<<"$lines") - $(grep -c . <<<"$kept") ))
  [ -z "$kept" ] || sed 's/^/  /' <<<"$kept"
  [ "$n" = 0 ] || echo "  ($n line(s) naming TAKX internals hidden)"
}
# takx_logs DIR: counts only.
takx_logs() {
  local f
  for f in takx.log error.log output.log; do
    [ -f "$1/$f" ] && echo "  $f: $(grep -c . "$1/$f") lines, $(grep -c -E ' (ERROR|SEVERE) ' "$1/$f") ERROR/SEVERE, $(grep -c -E 'Exception' "$1/$f") naming an exception (not shown: TAKX's internals; rerun locally to read it)"
  done
  return 0
}

RC=0 SUMMARY=()
run_suite() { # name command...
  local name=$1 dir=$OUT/$1 t0 rc verdict; shift
  echo "::group::takx-ci-e2e: $name"
  t0=$(date +%s)
  "$@" --out "$dir/session" >"$OUT/$name.console" 2>&1; rc=$?
  verdict=$(grep -E '^takx-session: ' "$OUT/$name.console" | tail -n1)
  scrub "$OUT/$name.console" 60
  if [ "$rc" != 0 ]; then
    echo "takx-ci-e2e: $name failed (exit $rc). The test command's output, the failed checks and TAKX's logs:"
    scrub "$dir/session/cmd.out" 40
    for f in "$dir"/session/results/*.json; do
      [ -f "$f" ] && jq -r '.checks[]? | select(.status != "pass") | "  \(.status) \(.id): \(.detail // "" | tostring | .[0:300])"' "$f" 2>/dev/null >"$OUT/$name.failed" && scrub "$OUT/$name.failed" 40
    done
    takx_logs "$dir/session"
  fi
  echo "::endgroup::"
  SUMMARY+=("$name: ${verdict:-no verdict (exit $rc)} [$(($(date +%s) - t0))s]")
  [ "$rc" = 0 ] || RC=1
}

HV=$(tr -d '[:space:]' <"$ROOT/javafx-host/version.txt")
HOST=$ROOT/javafx-host/build/libs/plugin.takx-reactive-javafx-$HV.jar
EX=$ROOT/example/build/libs/plugin.takx-reactive-example-$EV.jar
for s in "${SUITES[@]}"; do
  mkdir -p "$OUT/$s"
  case $s in
    hook) run_suite hook timeout --kill-after=30 1200 "$ROOT/example/e2e/run-hook-e2e.sh" --no-build ;;
    hook-release) run_suite hook-release timeout --kill-after=30 1200 "$ROOT/example/e2e/run-hook-e2e.sh" --release --no-build ;;
    example-all)
      for f in "$HOST" "$EX"; do [ -f "$f" ] || { echo "takx-ci-e2e: $f is missing (build it first)" >&2; exit 5; }; done
      "$ROOT/fixtures/arsenal-shaped/check-fresh.sh" "rebuild: ./gradlew :javafx-host:jar :example:jar" "$HOST" host || exit 5
      "$ROOT/fixtures/arsenal-shaped/check-fresh.sh" "rebuild: ./gradlew :example:jar" "$EX" example || exit 5
      run_suite example-all timeout --kill-after=30 1500 "$ROOT/scripts/takx-session.sh" --isolated --jar "$HOST" --jar "$EX" \
        --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --checks all --cap 1200 ;;
    arsenal-fixture) run_suite arsenal-fixture timeout --kill-after=30 1200 "$ROOT/fixtures/arsenal-shaped/e2e/run.sh" --no-build ;;
    # Four sessions of up to 10 minutes each (about 1 minute each in practice).
    multi-version) run_suite multi-version timeout --kill-after=30 2700 "$ROOT/fixtures/multi-version/e2e/run.sh" --no-build ;;
  esac
done

echo "takx-ci-e2e: TAKX install $TAKX_HOME"
printf 'takx-ci-e2e: %s\n' "${SUMMARY[@]}"
[ "$RC" = 0 ] && echo "takx-ci-e2e: PASS" || echo "takx-ci-e2e: FAIL"
exit "$RC"
