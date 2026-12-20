#!/usr/bin/env bash
set -euo pipefail

# Decides what publish-example.yml's ac2 job actually does on Arsenal C2 (#364, #380): the mode the plan asked for,
# after checking that Arsenal C2 offers the JavaFX host the example needs. Never turns a dry run into a publish.
#
# Usage: scripts/ac2-host-gate.sh --mode <publish|dry-run> --channel <alpha|rc|release> --host-version <x.y.z>
#
# The example declares @PluginDependency("plugin.takx-reactive-javafx"), and TAKX won't start it without that jar.
# Arsenal C2 reserves the host's name to its platform namespace (JAMMS-US/arsenal-c2#402, #451): only the platform
# publishes the host, as its own package, and its client installs it with the example. So this repo never uploads the
# host; it reads, anonymously, whether AC2 offers it at javafx-host/version.txt's version:
#   GET $ARSENAL_URL/plugins/$ARSENAL_HOST_PACKAGE/versions
# Offered: a release that isn't yanked, with a CIV jar that isn't yanked whose deploymentName is
# plugin.takx-reactive-javafx-<host version>.jar. An anonymous read lists only channels with a public grant, which are
# the ones AC2 supplies a platform library from.
#
#   publish plan,  host offered         publish
#   publish plan,  host not offered     alpha or rc: a dry run, with the reason; release: fails (exit 3)
#   publish plan,  AC2 didn't answer    the same as not offered, saying it couldn't tell
#   dry-run plan,  anything             a dry run (a host not offered is only a warning)
#
# Env: ARSENAL_URL (default https://arsenalc2.com/api), ARSENAL_HOST_PACKAGE (default com.arsenalc2.takx.javafx),
#      AC2_GATE_RETRIES (default 2: curl's retries of a timeout or a 5xx, 5 s apart; 30 s per try). No token: the read
#      is anonymous.
#
# Writes to $GITHUB_OUTPUT (when set) and prints, only once it has decided:
#   mode=publish|dry-run   what the example upload does
#   reason=<text>          why a publish plan became a dry run; empty otherwise
# Exits non-zero, writing nothing, when the job must stop (2: usage, 3: a release whose host AC2 doesn't offer).

die() { echo "::error title=Arsenal C2 host gate::$*" >&2; exit 2; }

MODE=""; CHANNEL=""; HV=""
while [ $# -gt 0 ]; do
  case "$1" in
    --mode|--channel|--host-version) [ $# -ge 2 ] || die "$1 needs a value"
      case "$1" in --mode) MODE=$2 ;; --channel) CHANNEL=$2 ;; --host-version) HV=$2 ;; esac; shift 2 ;;
    *) die "unknown argument $(printf '%s' "$1" | tr -cd 'A-Za-z0-9._-')" ;;
  esac
done
case "$MODE" in publish|dry-run) ;; *) die "--mode '$MODE' is not publish or dry-run" ;; esac
case "$CHANNEL" in alpha|rc|release) ;; *) die "--channel '$CHANNEL' is not alpha, rc or release" ;; esac
# The version ends up in the URL match and the reason, an output line: x.y.z only.
SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
[[ "$HV" =~ $SEMVER ]] || die "--host-version '$(printf '%s' "$HV" | tr -cd 'A-Za-z0-9._-')' is not MAJOR.MINOR.PATCH"
URL="${ARSENAL_URL:-https://arsenalc2.com/api}"
[[ "$URL" =~ ^https?://[A-Za-z0-9.:-]+(/[A-Za-z0-9._/-]*)?$ ]] || die "ARSENAL_URL is not a plain URL"
PKG="${ARSENAL_HOST_PACKAGE:-com.arsenalc2.takx.javafx}"
[[ ${#PKG} -le 200 && "$PKG" =~ ^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$ ]] || die "ARSENAL_HOST_PACKAGE is not a package name"
JAR="plugin.takx-reactive-javafx-$HV.jar"
RETRIES="${AC2_GATE_RETRIES:-2}"
[[ "$RETRIES" =~ ^[0-9]$ ]] || die "AC2_GATE_RETRIES is not 0-9"

W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
# offered | absent | unknown, and a few words on why.
STATUS=$(curl -sS -o "$W/body.json" -w '%{http_code}' --max-time 30 --retry "$RETRIES" --retry-delay 5 \
  -H 'Accept: application/json' "$URL/plugins/$PKG/versions" 2> "$W/curl.err") || STATUS=curl
case "$STATUS" in
  200)
    if HITS=$(jq -r --arg jar "$JAR" '[.versions[] | select(.yanked != true) | .artifacts[]
          | select(.platform == "takx" and .deploymentName == $jar and .yanked != true and .flavor == "CIV")] | length' \
          "$W/body.json" 2>/dev/null) && [[ "$HITS" =~ ^[0-9]+$ ]]; then
      if [ "$HITS" -gt 0 ]; then FOUND=offered; else FOUND=absent; WHY="$PKG has no live $JAR"; fi
    else FOUND=unknown; WHY="its answer for $PKG wasn't a version list"; fi ;;
  # No package, or none of its channels public: either way AC2 installs no host from it for the example's users.
  403|404) FOUND=absent; WHY="$PKG isn't readable (HTTP $STATUS): no such package, or no public channel" ;;
  curl) FOUND=unknown; WHY="the request failed" ;;
  *) FOUND=unknown; WHY="HTTP $STATUS" ;;
esac

REASON=""
if [ "$FOUND" = offered ]; then
  echo "Arsenal C2 offers the JavaFX host $HV ($PKG, $JAR)."
else
  if [ "$FOUND" = absent ]; then WHAT="Arsenal C2 doesn't offer the JavaFX host $HV the example needs"
  else WHAT="couldn't tell whether Arsenal C2 offers the JavaFX host $HV the example needs"; fi
  if [ "$MODE" = dry-run ]; then
    echo "::warning title=Arsenal C2 host::$WHAT ($WHY); a real upload would stop here."
  elif [ "$CHANNEL" = release ]; then
    echo "::error title=JavaFX host not on Arsenal C2::$WHAT ($WHY), and an example on the release channel without it won't start in TAKX. Nothing was uploaded. Wait until Arsenal C2 publishes the host (JAMMS-US/arsenal-c2#451), then run the release again." >&2
    exit 3
  else
    REASON="$WHAT ($WHY), so the upload to $CHANNEL is a dry run"
    echo "::notice title=Arsenal C2 dry run::$REASON."
    MODE=dry-run
  fi
fi

# Each value is one output line: one with a line break could set another output (a second mode=), so none is written.
for v in "$MODE" "$REASON"; do
  case "$v" in *$'\n'*|*$'\r'*) die "an output value has a line break; nothing written" ;; esac
done
out() { echo "$1=$2"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "$1=$2" >> "$GITHUB_OUTPUT"; }
out mode "$MODE"; out reason "$REASON"
