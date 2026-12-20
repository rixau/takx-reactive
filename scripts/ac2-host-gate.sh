#!/usr/bin/env bash
set -euo pipefail

# Decides what publish-example.yml's ac2 job actually does on Arsenal C2 (#364): the mode the plan asked for, after
# the JavaFX host gate (#311, #360). Never turns a dry run into a publish.
#
# Usage: scripts/ac2-host-gate.sh <plugin.takx-reactive-javafx-<hv>.jar> --mode <publish|dry-run>
#                                 --channel <alpha|rc|release> [--publish-host <value of vars.AC2_PUBLISH_HOST>]
#
#   --publish-host other than 'true' (the default, until AC2 hosts library jars, JAMMS-US/arsenal-c2#402): the host
#     isn't uploaded and isn't checked, and every upload is a dry run (an example AC2 installs without its host can't
#     load, #311). The plan already makes it one; this repeats it so the job can't publish on its own.
#   --publish-host true: the host is uploaded first, then the example, and only a host version Maven Central already
#     holds with these bytes goes (scripts/check-host-on-central.sh --require-on-central):
#       publish plan,  check exit 0   publish both
#       publish plan,  check exit 3   (not on Central yet) alpha or rc: a dry run of both; release: fails
#       dry-run plan,  check exit 0/3 a dry run of both (the check only warns)
#       any plan,      check exit 1/2 (other bytes on Central, an error) fails
#
# Writes to $GITHUB_OUTPUT (when set) and prints, only once it has decided:
#   mode=publish|dry-run   what the uploads do
#   upload-host=true|false whether the host jar is uploaded before the example
#   reason=<text>          why a publish plan became a dry run; empty otherwise
# Exits non-zero, writing nothing, when the job must stop.

die() { echo "::error title=Arsenal C2 host gate::$*" >&2; exit 2; }

JAR=""; MODE=""; CHANNEL=""; PUBLISH_HOST=""
while [ $# -gt 0 ]; do
  case "$1" in
    --mode|--channel|--publish-host) [ $# -ge 2 ] || die "$1 needs a value"
      case "$1" in --mode) MODE=$2 ;; --channel) CHANNEL=$2 ;; --publish-host) PUBLISH_HOST=$2 ;; esac; shift 2 ;;
    --*) die "unknown option $1" ;;
    *) [ -z "$JAR" ] || die "one host jar only"; JAR=$1; shift ;;
  esac
done
[ -n "$JAR" ] || die "no host jar given"
case "$MODE" in publish|dry-run) ;; *) die "--mode '$MODE' is not publish or dry-run" ;; esac
case "$CHANNEL" in alpha|rc|release) ;; *) die "--channel '$CHANNEL' is not alpha, rc or release" ;; esac
HV=$(basename "$JAR"); HV=${HV#plugin.takx-reactive-javafx-}; HV=${HV%.jar}
# The version ends up in the reason, an output line: x.y.z only, so a file name can't add lines of its own (#364).
SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
[[ "$HV" =~ $SEMVER ]] || die "$(basename "$JAR" | tr -cd 'A-Za-z0-9._-') is not plugin.takx-reactive-javafx-<MAJOR.MINOR.PATCH>.jar"

UPLOAD_HOST=false; REASON=""
if [ "$PUBLISH_HOST" != true ]; then
  if [ "$MODE" = publish ]; then
    REASON="Arsenal C2 can't install the JavaFX host the example needs yet (#311)"
    echo "::warning title=Arsenal C2 dry run::$REASON, so this upload is a dry run."
    MODE=dry-run
  fi
else
  UPLOAD_HOST=true
  CHECK="$(cd "$(dirname "$0")" && pwd)/check-host-on-central.sh"
  rc=0
  if [ "$MODE" = publish ]; then
    "$CHECK" "$JAR" --require-on-central || rc=$?
  else
    "$CHECK" "$JAR" --dry-run --require-on-central || rc=$?
  fi
  case "$rc" in
    0) ;;
    3) if [ "$MODE" = dry-run ]; then
         echo "::warning title=Arsenal C2 dry run::JavaFX host $HV isn't on Maven Central yet; a real upload would stop here (#360)."
       elif [ "$CHANNEL" = release ]; then
         echo "::error title=JavaFX host not on Maven Central::JavaFX host $HV isn't on Maven Central yet, and Arsenal C2's release channel takes only a host Central holds. Publish the host to Central first (docs/releasing.md, #360)." >&2
         exit 3
       else
         REASON="JavaFX host $HV isn't on Maven Central yet, so neither it nor the example goes to Arsenal C2's $CHANNEL channel (#360)"
         echo "::warning title=Arsenal C2 dry run::$REASON: this upload is a dry run."
         MODE=dry-run
       fi ;;
    *) echo "::error title=Arsenal C2 host gate::check-host-on-central.sh exited $rc for $(basename "$JAR"), so nothing goes to Arsenal C2." >&2
       exit "$rc" ;;
  esac
fi

# Each value is one output line: one with a line break could set another output (a second mode=), so none is written.
for v in "$MODE" "$UPLOAD_HOST" "$REASON"; do
  case "$v" in *$'\n'*|*$'\r'*) die "an output value has a line break; nothing written" ;; esac
done
out() { echo "$1=$2"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "$1=$2" >> "$GITHUB_OUTPUT"; }
out mode "$MODE"; out upload-host "$UPLOAD_HOST"; out reason "$REASON"
