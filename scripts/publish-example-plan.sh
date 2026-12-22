#!/usr/bin/env bash
set -euo pipefail

# publish-example.yml's `plan` step: what this run builds and publishes, decided before anything is built. Reads the
# checkout in the current directory (example/version.txt, javafx-host/version.txt, license.txt, git) and writes to
# $GITHUB_OUTPUT:
#   sha, version, timestamp, host-version
#   mode          preview | rc | release (build these jars) | cleanup (the PR closed) | none
#   tag, suffix   the release tag / artifact name, and the example jar's version suffix
#   release       true when this run is to create a GitHub release (license-gate, then the release job)
#   license       license.txt's java= (PENDING when unset), or base:PENDING (a PR whose base has no licence)
#   ac2           publish | dry-run | none: what the ac2 job does (a publish also needs license-gate)
#   ac2-channel   alpha | rc | release
#
# GitHub releases:
#   - a same-repo PR: pre-release example-preview-pr<N> once license.txt's java= is set here AND on the PR's base;
#   - a push to main whose example/version.txt differs from the push's base: release example-v<version>, by itself,
#     when github.actor AND github.triggering_actor are the repository owner and java= isn't PENDING (as publish.yml
#     releases the libraries on the owner's version bump, #320, #322). A push by anyone else, a re-run by anyone
#     else, a PENDING licence or a base that can't be read builds and checks the jars only, with a notice;
#   - workflow_dispatch: a dry run, or with dry-run off the owner's release on main (the fallback for a push that
#     didn't release).
# The license-gate job (scripts/check-license.sh, strict) runs before any release, and publish-example-release.sh
# refuses PENDING and an example-v<version> that already exists. Tested in scripts/test-publish-example.sh.
#
# Env (from the workflow, never interpolated into a script): EVENT ACTION PR BEFORE REF DRY_RUN ACTOR (github.
# triggering_actor) PUSHER (github.actor) OWNER HAS_TOKEN GITHUB_OUTPUT.

: "${EVENT:?}" "${GITHUB_OUTPUT:?}"
ACTION=${ACTION:-} PR=${PR:-} BEFORE=${BEFORE:-} REF=${REF:-} DRY_RUN=${DRY_RUN:-} ACTOR=${ACTOR:-}
PUSHER=${PUSHER:-$ACTOR} OWNER=${OWNER:-} HAS_TOKEN=${HAS_TOKEN:-}

SHA=$(git rev-parse HEAD)
VERSION=$(tr -d '[:space:]' < example/version.txt)
# The example and host jars' licence: license.txt's java= line (#109).
java_license() { sed -n 's/^java=//p' | head -1 | tr -d '[:space:]'; }
LICENSE=$(java_license < license.txt 2>/dev/null || true)
out() { echo "$1=$2" >> "$GITHUB_OUTPUT"; echo "$1=$2"; }
out sha "$SHA"; out version "$VERSION"
LICENSE_OUT=${LICENSE:-PENDING}
RELEASE=false
# Arsenal C2 (#156): AC2 is what AC2 does, CHANNEL where. The commit time
# orders pre-release names (atak-reactive's scheme); javafx-host/version.txt is the host's version (#311).
AC2=none; CHANNEL=""
HOST_VERSION=$(tr -d '[:space:]' < javafx-host/version.txt 2>/dev/null || true)
out timestamp "$(git log -1 --format=%ct)"
out host-version "${HOST_VERSION:-none}"
if [ "$EVENT" = pull_request ] && [ "$ACTION" = closed ]; then
  out mode cleanup; out tag "example-preview-pr$PR"; out release false; out ac2 none; exit 0
fi
if [ "$HAS_TOKEN" != true ]; then
  echo "::notice title=publish-example skipped::CI_SDK_TOKEN is not available to this run (Dependabot?), so the example can't be built."
  out mode none; out release false; out ac2 none; exit 0
fi
case "$EVENT" in
  pull_request)
    git fetch --no-tags --depth=1 origin "$BEFORE" 2>/dev/null || true
    BASE=$(git show "$BEFORE:example/version.txt" 2>/dev/null | tr -d '[:space:]' || true)
    out tag "example-preview-pr$PR"
    if [ -n "$BASE" ] && [ "$BASE" != "$VERSION" ]; then
      echo "example/version.txt $BASE -> $VERSION: release candidate"
      out mode rc; out suffix "-rc+${SHA:0:7}"; CHANNEL=rc
    else
      out mode preview; out suffix "-pr$PR+${SHA:0:7}"; CHANNEL=alpha
    fi
    # The base's licence too: a PR can't turn releases on for itself (the one that sets the licence, #141).
    BASE_LICENSE=$(git show "$BEFORE:license.txt" 2>/dev/null | java_license || true)
    if [ "${LICENSE:-PENDING}" = PENDING ]; then
      echo "::notice title=Preview is a workflow artifact only::license.txt's java= is PENDING, so no pre-release is created (#109)."
    elif [ "${BASE_LICENSE:-PENDING}" = PENDING ]; then
      echo "::notice title=Preview is a workflow artifact only::the base branch's license.txt has no real java= licence yet, so this PR gets no pre-release; PRs opened after it lands will (#141)."
      LICENSE_OUT=base:PENDING
    else
      RELEASE=true
    fi
    # The same gate as the pre-release: a PR whose licence (or base's) is PENDING is an AC2 dry run.
    AC2=$([ "$RELEASE" = true ] && echo publish || echo dry-run) ;;
  workflow_dispatch)
    out tag "example-v$VERSION"; out mode release
    CHANNEL=release; AC2=dry-run
    if [ "$DRY_RUN" != true ]; then
      [ "$REF" = refs/heads/main ] || { echo "::error::A release is published from main only; run with dry-run on $REF."; exit 1; }
      [ "$ACTOR" = "$OWNER" ] || { echo "::error::Only $OWNER may publish an example release; $ACTOR can run a dry run."; exit 1; }
      RELEASE=true; AC2=publish
    fi ;;
  push)
    # The version bump releases by itself when the owner pushed it (as publish.yml does for the libraries, #320,
    # #322). Never HEAD~1: a push carrying the bump plus a follow-up commit would read as unchanged.
    git fetch --no-tags --depth=1 origin "$BEFORE" 2>/dev/null || true
    BASE_READ=false; BASE=""
    if git cat-file -e "$BEFORE^{commit}" 2>/dev/null; then
      BASE_READ=true; BASE=$(git show "$BEFORE:example/version.txt" 2>/dev/null | tr -d '[:space:]' || true)
    fi
    if [ "$BASE_READ" = true ] && [ "$BASE" = "$VERSION" ]; then
      echo "::notice title=publish-example skipped::example/version.txt is still $VERSION."
      out mode none
    else
      out mode release; out tag "example-v$VERSION"
      # Arsenal C2's release channel follows the bump, as in atak-reactive (#156); licence permitting.
      CHANNEL=release
      AC2=$([ "${LICENSE:-PENDING}" = PENDING ] && echo dry-run || echo publish)
      BY_HAND="$OWNER can run Publish example on main with dry-run off to release example-v$VERSION."
      if [ "$BASE_READ" != true ]; then
        # A force push or a lost base: whether this push bumped the version can't be told, so build and check only.
        echo "::notice title=Example $VERSION built, not released::The push's base can't be read, so this run doesn't release. $BY_HAND"
      elif [ "$ACTOR" != "$OWNER" ] || [ "$PUSHER" != "$OWNER" ]; then
        echo "::notice title=Example $VERSION built, not released::Only a push by $OWNER releases by itself (pushed by $PUSHER, run by $ACTOR). $BY_HAND"
      elif [ "${LICENSE:-PENDING}" = PENDING ]; then
        echo "::notice title=Example $VERSION built, not released::license.txt's java= is PENDING, so no release is created (#109)."
      elif [ "$REF" != refs/heads/main ]; then
        echo "::notice title=Example $VERSION built, not released::A release is published from main only, not $REF."
      else
        echo "example/version.txt ${BASE:-?} -> $VERSION, pushed by $OWNER: release example-v$VERSION"
        RELEASE=true
      fi
    fi ;;
  *) echo "::error::unexpected event $EVENT"; exit 1 ;;
esac
# Both versions end up in file names, release names and form fields: x.y.z only.
SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
if [ "$AC2" != none ] && { ! [[ "$VERSION" =~ $SEMVER ]] || ! [[ "$HOST_VERSION" =~ $SEMVER ]]; }; then
  echo "::warning title=Arsenal C2 skipped::example/version.txt or javafx-host/version.txt is not MAJOR.MINOR.PATCH."
  AC2=none
fi
out license "$LICENSE_OUT"; out release "$RELEASE"; out ac2 "$AC2"; out ac2-channel "$CHANNEL"
