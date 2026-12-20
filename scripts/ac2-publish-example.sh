#!/usr/bin/env bash
set -euo pipefail

# publish-example.yml's ac2 job, after the host gate (#364, #380): uploads the checked example jar to Arsenal C2 in the
# gate's mode, and writes what ran for the PR comment. No arguments; everything comes from the environment.
#
#   AC2              the gate's mode: publish | dry-run (anything else fails)
#   REASON           the gate's reason a publish became a dry run (may be empty)
#   CHANNEL          alpha | rc | release
#   COMMIT_TIME      the built commit's unix time
#   EXAMPLE_VERSION  example/version.txt;   FULL_VERSION  with the preview suffix, for the notes
#   HOST_VERSION     javafx-host/version.txt, for the notes;   SHA  the built commit;   PR  the PR number, or empty
#   PREVIEW_DIR      the checked jars (default preview)
#   ARSENAL_TOKEN, ARSENAL_ORG, ARSENAL_URL  as for publish-example-ac2.sh
#
# A publish first runs a dry run with --require-supplied plugin.takx-reactive-javafx (#380, the second signal): when
# AC2's takx_dependency_not_supplied lint says it doesn't supply the host, alpha and rc stay a dry run with the reason
# and the release channel fails, with nothing published. Only a dry run that passes is followed by the real push.
#
# Writes to $GITHUB_OUTPUT (when set): mode (what ran), reason (one line), summary (one line for the PR comment); and
# the upload log to $GITHUB_STEP_SUMMARY (when set). Exits non-zero when an upload fails or a release stops.

HERE="$(cd "$(dirname "$0")" && pwd)"
PUB="$HERE/publish-example-ac2.sh"
HOST_DEP=plugin.takx-reactive-javafx

case "${AC2:-}" in publish|dry-run) ;; *) echo "::error::The host gate decided no mode ('${AC2:-}')."; exit 1 ;; esac
REASON="${REASON:-}"
EX="${PREVIEW_DIR:-preview}/plugin.takx-reactive-example-$EXAMPLE_VERSION.jar"
ARGS=(--version "$EXAMPLE_VERSION" --channel "$CHANNEL" --timestamp "$COMMIT_TIME")
[ -z "${PR:-}" ] || ARGS+=(--pr "$PR")
if [ -n "${PR:-}" ]; then NOTE=" (preview of #$PR, $SHA)"; else NOTE=" ($SHA)"; fi
export ARSENAL_NOTES="takx-reactive example $FULL_VERSION$NOTE. Runs on the takx-reactive JavaFX host $HOST_VERSION (plugin.takx-reactive-javafx-$HOST_VERSION.jar), which Arsenal C2 installs with it: see the README's example section."

LOG=$(mktemp); trap 'rm -f "$LOG"' EXIT
if [ "$AC2" = publish ]; then
  rc=0
  "$PUB" "$EX" "${ARGS[@]}" --dry-run --require-supplied "$HOST_DEP" | tee "$LOG" || rc=$?
  case "$rc" in
    0) ;;
    4) if [ "$CHANNEL" = release ]; then
         echo "::error title=JavaFX host not on Arsenal C2::Arsenal C2's push lint says it doesn't supply the JavaFX host the example needs, and an example on the release channel without it won't start in TAKX. Nothing was published (JAMMS-US/arsenal-c2#451)."
         exit 1
       fi
       REASON="Arsenal C2's push lint says it doesn't supply the JavaFX host $HOST_VERSION the example needs, so the upload to $CHANNEL is a dry run"
       echo "::notice title=Arsenal C2 dry run::$REASON."
       AC2=dry-run ;;
    *) exit "$rc" ;;
  esac
fi
if [ "$AC2" = publish ]; then
  "$PUB" "$EX" "${ARGS[@]}" | tee -a "$LOG"
elif [ ! -s "$LOG" ]; then
  "$PUB" "$EX" "${ARGS[@]}" --dry-run | tee "$LOG"
fi

LINE=$(grep -E '^(would publish|published) ' "$LOG" | tail -1 || true)
[ -n "$LINE" ] || LINE=$(grep -oE 'already on Arsenal C2::.*' "$LOG" | tail -1 | sed 's/^already on Arsenal C2:://' || true)
out() { echo "$1=$2"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "$1=$2" >> "$GITHUB_OUTPUT"; }
out mode "$AC2"
out reason "$(printf '%s' "$REASON" | tr -d '\r\n')"
out summary "$(printf '%s' "$LINE" | tr -cd 'A-Za-z0-9 ._()#,:+-' | head -c 300)"
[ -z "${GITHUB_STEP_SUMMARY:-}" ] || { echo "### Arsenal C2 ($AC2)"; echo; echo '```'; cat "$LOG"; echo '```'; } >> "$GITHUB_STEP_SUMMARY"
