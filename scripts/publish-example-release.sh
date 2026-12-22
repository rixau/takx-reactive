#!/usr/bin/env bash
set -euo pipefail

# Creates the GitHub release for publish-example.yml from a checked folder of jars (#105,
# #105). It runs no build.
#
#   MODE=preview|rc   pre-release TAG for a PR, replaced: the old one (and its tag) is deleted first.
#   MODE=release      release TAG (example-v<version>), created once: if that release already exists (the owner's push
#                     released it, or an earlier run did), this fails and changes nothing. A tag at SHA without a
#                     release (a create that failed half-way) gets its release.
#
# Never publishes while license.txt's java= (the example and runtime jars' licence, #109) is
# PENDING or missing (the workflow's license-gate job runs scripts/check-license.sh in strict mode before this). Never attaches to a tag on another commit: gh ignores --target for an existing tag, so
# that would publish SHA's jars under someone else's commit. Fails instead.
#
# Env: MODE TAG SHA DIR (the checked folder) TITLE NOTES (a file) GH_REPO, and GH_TOKEN for gh.

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
: "${MODE:?}" "${TAG:?}" "${SHA:?}" "${DIR:?}" "${TITLE:?}" "${NOTES:?}" "${GH_REPO:?}"
fail() { echo "::error::publish-example-release: $*" >&2; exit 1; }

LICENSE=$(sed -n 's/^java=//p' "${LICENSE_FILE:-$ROOT/license.txt}" 2>/dev/null | head -1 | tr -d '[:space:]' || true)
case "$LICENSE" in
    ''|PENDING) fail "license.txt's java= is '${LICENSE:-missing}': no GitHub release until the owner picks a license (#109)" ;;
esac
case "$MODE:$TAG" in
    preview:example-preview-pr[0-9]*|rc:example-preview-pr[0-9]*|release:example-v[0-9]*) ;;
    *) fail "mode '$MODE' can't publish tag '$TAG'" ;;
esac
[[ "$SHA" =~ ^[0-9a-f]{40}$ ]] || fail "'$SHA' is not a commit sha"

# The commit TAG points at (peeling an annotated tag), or nothing if there is no such tag.
tag_commit() {
    local obj
    obj=$(gh api "repos/$GH_REPO/git/matching-refs/tags/$TAG" \
        --jq ".[] | select(.ref == \"refs/tags/$TAG\") | .object.type + \" \" + .object.sha")
    case "$obj" in
        '') ;;
        commit\ *) echo "${obj#commit }" ;;
        tag\ *) gh api "repos/$GH_REPO/git/tags/${obj#tag }" --jq .object.sha ;;
        *) fail "tag $TAG points at '$obj'" ;;
    esac
}
release_exists() { gh release view "$TAG" --json tagName > /dev/null 2>&1; }

mapfile -t FILES < <(find "$DIR" -maxdepth 1 -type f | LC_ALL=C sort)

if [ "$MODE" = release ]; then
    AT=$(tag_commit)
    [ -z "$AT" ] || [ "$AT" = "$SHA" ] || fail "tag $TAG is on $AT, not $SHA; bump example/version.txt instead of moving a release"
    # One release per version: never re-upload over a published one (the push and a dispatch both reach here).
    release_exists && fail "release $TAG already exists; it is never replaced. To release again, bump example/version.txt"
    gh release create "$TAG" "${FILES[@]}" --target "$SHA" --title "$TITLE" --notes-file "$NOTES" --latest=false
else
    # One pre-release per PR: delete the last push's (and its tag), then create it at the new head.
    if release_exists; then gh release delete "$TAG" --cleanup-tag --yes; fi
    AT=$(tag_commit)
    [ -z "$AT" ] || [ "$AT" = "$SHA" ] || fail "tag $TAG is on $AT without a release; not attaching $SHA's jars to it"
    gh release create "$TAG" "${FILES[@]}" --target "$SHA" --prerelease --latest=false \
        --title "$TITLE" --notes-file "$NOTES"
fi

# What was published: the release's tag is on SHA, and it holds exactly the checked names.
AT=$(tag_commit)
[ "$AT" = "$SHA" ] || fail "after publishing, tag $TAG is on '${AT:-nothing}', not $SHA"
mapfile -t ASSETS < <(gh release view "$TAG" --json assets --jq '.assets[].name')
"$ROOT/scripts/check-example-preview.sh" --names "${ASSETS[@]}"
echo "publish-example-release: $TAG at $SHA: ${ASSETS[*]}"
