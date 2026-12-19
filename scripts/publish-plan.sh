#!/usr/bin/env bash
# publish-plan.sh: what a publish.yml run is, decided once in `plan` and re-checked by every later job (#104,
# #104, review round 1 of PR #131).
#
#   scripts/publish-plan.sh plan    writes dry-run, mode, commit, version, release-key, central-release to
#                                   $GITHUB_OUTPUT (and a line to $GITHUB_STEP_SUMMARY)
#   scripts/publish-plan.sh check   re-derives the same from trusted sources and fails unless the PLAN_* values
#                                   handed down from `plan` agree
#
# Every input arrives through the environment (never interpolated into the script), is validated against a closed
# set or a strict pattern before any use, and only validated values are ever written to $GITHUB_OUTPUT, each on one
# line of [A-Za-z0-9._-]. Anything else (a newline, %0A, `=`, `::`) fails the run.
#
# Environment (from the workflow; the IN_* are the dispatch inputs, empty on other events):
#   EVENT, ACTOR, TRIGGERING_ACTOR, OWNER, REF, SHA      github.event_name, .actor, .triggering_actor,
#                                                        .repository_owner, .ref, .sha
#   BEFORE                                               github.event.before (push only): the push's base commit
#   IN_DRY_RUN, IN_MODE, IN_RELEASE_KEY, IN_CENTRAL_RELEASE, IN_VERSION
#   check also: PLAN_DRY_RUN, PLAN_MODE, PLAN_COMMIT, PLAN_VERSION, PLAN_RELEASE_KEY, PLAN_CENTRAL_RELEASE
#   CENTRAL_REPO_URL (tests): where published-commit looks.
#   PLAN_GIT_DIR (tests): the git repository BEFORE and SHA are read from (default: this checkout).
#
# A real run is either
#   - a dispatch with dry-run false, from main or release/*, or
#   - a push to main whose version.txt differs from the push's base (github.event.before; for a merge that is main's
#     previous head, so a release branch merged with its bump counts) (#320).
# Both need github.actor AND github.triggering_actor to be the owner (a re-run by someone else keeps the original
# actor). A push by anyone else, a push to any other branch, a push whose base can't be read and every pull_request
# are dry runs. The `release` environment has no required reviewer: a real plan publishes without stopping, so this
# script and `gates` are what stop a run that shouldn't publish.
#
# A dry run with release-key=true signs with the release environment's real key (in maven-publish, without uploading).
# It used to wait for the owner's approval; it now needs the same owner and branch as a real run, or it is refused.

set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

die() {
  # The message may quote an input: strip anything that could start a workflow command or a new line.
  local m; m=$(printf '%s' "$*" | tr -c '[:print:]' '?' | sed 's/::/: :/g')
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error title=publish-plan::$m"; else echo "publish-plan: $m" >&2; fi
  exit 1
}
warn() {
  local m; m=$(printf '%s' "$*" | tr -c '[:print:]' '?' | sed 's/::/: :/g')
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::warning title=publish-plan::$m"; else echo "publish-plan: warning: $m" >&2; fi
}

CMD=${1:-}
case "$CMD" in plan|check) ;; *) echo "usage: $0 plan|check" >&2; exit 2 ;; esac

for v in EVENT ACTOR OWNER REF SHA; do [ -n "${!v:-}" ] || die "\$$v is not set"; done
TRIGGERING_ACTOR=${TRIGGERING_ACTOR:-$ACTOR}
[[ "$SHA" =~ ^[0-9a-f]{40}$ ]] || die "github.sha is not a commit SHA"

# one_of <name> <value> <default> <allowed...>: prints the value (or the default when empty), or fails.
one_of() {
  local name=$1 value=$2 def=$3 a; shift 3
  [ -n "$value" ] || { echo "$def"; return; }
  for a in "$@"; do [ "$value" = "$a" ] && { echo "$a"; return; }; done
  die "input $name must be one of: $* (got \"$value\")"
}
valid_version() { "$ROOT/scripts/check-release.sh" --semver "$1" > /dev/null 2>&1; }
# Warnings about the plan once, from `plan`; `check` re-derives the same silently.
plan_warn() { [ "$CMD" = plan ] && warn "$@"; return 0; }

# version_bumped: true when version.txt at SHA differs from version.txt at the push's base (BEFORE). Not HEAD~1: a
# push carrying the bump plus a follow-up commit would read as unchanged. A base that is missing, all zeros, or
# can't be fetched or read is "not bumped" (a dry run): the owner can still dispatch the release by hand.
version_bumped() {
  local dir=${PLAN_GIT_DIR:-$ROOT} before=${BEFORE:-} prev now
  if ! [[ "$before" =~ ^[0-9a-f]{40}$ ]] || [[ "$before" =~ ^0+$ ]]; then
    plan_warn "this push has no base commit to compare version.txt with: dry run (dispatch Publish by hand to release)"
    return 1
  fi
  git -C "$dir" cat-file -e "$before^{commit}" 2>/dev/null \
    || git -C "$dir" fetch --quiet --no-tags --depth=1 origin "$before" > /dev/null 2>&1 || true
  if ! prev=$(git -C "$dir" show "$before:version.txt" 2>/dev/null) || ! now=$(git -C "$dir" show "$SHA:version.txt" 2>/dev/null); then
    plan_warn "can't read version.txt at the push's base $before or at $SHA: dry run (dispatch Publish by hand to release)"
    return 1
  fi
  prev=$(printf '%s' "$prev" | tr -d '[:space:]'); now=$(printf '%s' "$now" | tr -d '[:space:]')
  [ "$prev" != "$now" ]
}

# ---- derive the plan from trusted sources and validated inputs
DRY=true MODE=fresh RELEASE_KEY=false CENTRAL=automatic IN_VER=''
if [ "$EVENT" = workflow_dispatch ]; then
  DRY=$(one_of dry-run "${IN_DRY_RUN:-}" true true false) || exit 1
  MODE=$(one_of mode "${IN_MODE:-}" fresh fresh resume-npm) || exit 1
  RELEASE_KEY=$(one_of release-key "${IN_RELEASE_KEY:-}" false true false) || exit 1
  CENTRAL=$(one_of central-release "${IN_CENTRAL_RELEASE:-}" automatic automatic manual) || exit 1
  IN_VER=${IN_VERSION:-}
  if [ -n "$IN_VER" ]; then
    valid_version "$IN_VER" || die "input version must be a canonical version like 0.1.0 or 0.2.0-rc.1 (check-release.sh's rule)"
    [ "$MODE" = resume-npm ] || die "input version is for mode resume-npm only"
  fi
  [ "$DRY" = true ] || RELEASE_KEY=false
fi

# The real signing key is the release environment's secret, and no reviewer stands in front of it any more: a dry run
# that asks for it must be the owner's, from main or release/*, like a real run.
if [ "$RELEASE_KEY" = true ]; then
  [ "$ACTOR" = "$OWNER" ] || die "only $OWNER can sign with the release key (github.actor is $ACTOR)"
  [ "$TRIGGERING_ACTOR" = "$OWNER" ] || die "only $OWNER can sign with the release key (this run was started by $TRIGGERING_ACTOR)"
  [[ "$REF" == refs/heads/main || "$REF" =~ ^refs/heads/release/[A-Za-z0-9._/-]+$ ]] \
    || die "a run with the release key runs from main or a release/* branch, not $REF"
fi

# A push to main that changes version.txt publishes (#320), when the owner pushed it; anyone else's is a dry run.
if [ "$EVENT" = push ] && [ "$REF" = refs/heads/main ] && version_bumped; then
  if [ "$ACTOR" = "$OWNER" ] && [ "$TRIGGERING_ACTOR" = "$OWNER" ]; then
    DRY=false
  else
    plan_warn "version.txt changed on main, but only $OWNER's push publishes (pushed by $ACTOR, run by $TRIGGERING_ACTOR): dry run"
  fi
fi

if [ "$DRY" = false ]; then
  { [ "$EVENT" = workflow_dispatch ] || { [ "$EVENT" = push ] && [ "$REF" = refs/heads/main ]; }; } \
    || die "only a workflow_dispatch or a push to main can publish"
  [ "$ACTOR" = "$OWNER" ] || die "only $OWNER can fire a real publish (github.actor is $ACTOR)"
  [ "$TRIGGERING_ACTOR" = "$OWNER" ] || die "only $OWNER can run a real publish (this run was started by $TRIGGERING_ACTOR)"
  [[ "$REF" == refs/heads/main || "$REF" =~ ^refs/heads/release/[A-Za-z0-9._/-]+$ ]] \
    || die "a real publish runs from main or a release/* branch, not $REF"
fi

FILE_VERSION=$(tr -d '[:space:]' < "$ROOT/version.txt")
VERSION=${IN_VER:-$FILE_VERSION}
valid_version "$VERSION" || die "version.txt (\"$VERSION\") is not a canonical version"
# The JavaFX host is released on its own version line (#298, #311): its version goes into a Central path, a POM, the
# release asset's file name and the CLI's pin, so it follows the same rule. (A resume builds the commit on Central,
# whose javafx-host/version.txt the build job reads; this checks this run's own.)
HOST_VERSION=$(tr -d '[:space:]' < "$ROOT/javafx-host/version.txt" 2>/dev/null)
valid_version "$HOST_VERSION" || die "javafx-host/version.txt (\"$HOST_VERSION\") is not a canonical version"

# The commits this run may build: this run's own commit, or (resume-npm) the one the jars on Central were built from.
CENTRAL_COMMIT=''
if [ "$MODE" = resume-npm ]; then
  CENTRAL_COMMIT=$("$ROOT/scripts/publish-maven.sh" published-commit --version "$VERSION" 2>/dev/null) || CENTRAL_COMMIT=''
  [ -z "$CENTRAL_COMMIT" ] || [[ "$CENTRAL_COMMIT" =~ ^[0-9a-f]{40}$ ]] || die "published-commit printed something that isn't a commit"
fi

# ---- plan: write the outputs
if [ "$CMD" = plan ]; then
  COMMIT=$SHA
  if [ "$MODE" = resume-npm ]; then
    if [ -n "$CENTRAL_COMMIT" ]; then
      COMMIT=$CENTRAL_COMMIT
      echo "Resuming $VERSION: the jars on Central were built from $COMMIT; npm is built from it too."
    elif [ "$DRY" = true ]; then
      warn "Dry run of resume-npm: $VERSION isn't on Central (or has no commit in its POMs), so a real resume would stop here. Using $SHA."
    else
      "$ROOT/scripts/publish-maven.sh" published-commit --version "$VERSION"; exit 1
    fi
  fi
  out=${GITHUB_OUTPUT:-/dev/stdout}
  put() { # <key> <value>: one validated line
    [[ "$1" =~ ^(dry-run|mode|commit|version|release-key|central-release)$ ]] || die "refusing to write output $1"
    [[ "$2" =~ ^[A-Za-z0-9._-]+$ ]] || die "refusing to write $1: value isn't one safe token"
    printf '%s=%s\n' "$1" "$2" >> "$out"
  }
  put dry-run "$DRY"; put mode "$MODE"; put commit "$COMMIT"; put version "$VERSION"
  put release-key "$RELEASE_KEY"; put central-release "$CENTRAL"
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
      echo "### Publish $VERSION: $([ "$DRY" = true ] && echo 'DRY RUN, nothing is published' || echo 'REAL PUBLISH')"
      echo "mode \`$MODE\`, commit \`$COMMIT\`, event \`$EVENT\`, central release \`$CENTRAL\`$([ "$RELEASE_KEY" = true ] && echo ', signed with the release key')"
      echo "JavaFX host \`$HOST_VERSION\` (javafx-host/version.txt): carried when Central doesn't have it yet, skipped when Central holds it byte-identical, a failure when Central holds other bytes (#311)"
    } >> "$GITHUB_STEP_SUMMARY"
  fi
  exit 0
fi

# ---- check: what `plan` handed down must be what we derive here
for v in PLAN_DRY_RUN PLAN_MODE PLAN_COMMIT PLAN_VERSION PLAN_RELEASE_KEY PLAN_CENTRAL_RELEASE; do
  [[ "${!v:-}" =~ ^[A-Za-z0-9._-]+$ ]] || die "plan output $v is missing or not one safe token"
done
[ "$PLAN_DRY_RUN" = "$DRY" ] || die "plan says dry-run=$PLAN_DRY_RUN, the run's inputs say $DRY"
[ "$PLAN_MODE" = "$MODE" ] || die "plan says mode=$PLAN_MODE, the run's inputs say $MODE"
[ "$PLAN_RELEASE_KEY" = "$RELEASE_KEY" ] || die "plan says release-key=$PLAN_RELEASE_KEY, the run's inputs say $RELEASE_KEY"
[ "$PLAN_CENTRAL_RELEASE" = "$CENTRAL" ] || die "plan says central-release=$PLAN_CENTRAL_RELEASE, the run's inputs say $CENTRAL"
[ "$PLAN_VERSION" = "$VERSION" ] || die "plan says version=$PLAN_VERSION, expected $VERSION"
if [ "$PLAN_COMMIT" = "$SHA" ] && { [ "$MODE" = fresh ] || [ "$DRY" = true ] || [ "$CENTRAL_COMMIT" = "$SHA" ]; }; then
  :
elif [ "$MODE" = resume-npm ] && [ -n "$CENTRAL_COMMIT" ] && [ "$PLAN_COMMIT" = "$CENTRAL_COMMIT" ]; then
  :
else
  die "plan says commit=$PLAN_COMMIT, which is neither this run's commit ($SHA) nor (resume-npm) the one on Central (${CENTRAL_COMMIT:-none})"
fi
echo "publish-plan: plan confirmed: dry-run=$DRY mode=$MODE version=$VERSION commit=$PLAN_COMMIT"
