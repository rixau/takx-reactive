#!/usr/bin/env bash
set -euo pipefail

# Downloads the TAKX platform jar that lib/, runtime/ and example/ compile
# against, from a release in the private rixau/atak-ci-resources repo, into the
# gitignored takx/ folder (the build looks there second, after
# $TAKX_PLATFORM_JAR and before /opt/TAKX/load).
#
# Usage: ./scripts/download-takx-jar.sh
# Requires: gh CLI, and GH_TOKEN (CI: secrets.CI_SDK_TOKEN) or `gh auth login`.
#
# The jar is TAKX's, not ours: never commit it and never upload it as a CI
# artifact.

REPO="rixau/atak-ci-resources"
TAG="takx-5.8.0"
JAR="platform-5.8.0.jar"
SHA256="24454baa99018ef08cc63b1129f0365025bf47231185a205acacb8b71ea0b242"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="${ROOT}/takx"
OUT="${DEST}/${JAR}"

verify() {
    echo "${SHA256}  $1" | sha256sum --check --status
}

if [ -f "${OUT}" ]; then
    if verify "${OUT}"; then
        echo "Already present and verified: ${OUT}"
        exit 0
    fi
    echo "warning: ${OUT} has the wrong sha256; downloading again" >&2
    rm -f "${OUT}"
fi

# The release lives in a private repo, so an unauthenticated gh reports it as
# "release not found", which reads as a missing asset rather than a missing
# token. Say what is actually wrong.
if [ -z "${GH_TOKEN:-}${GITHUB_TOKEN:-}" ] && ! gh auth status >/dev/null 2>&1; then
    echo "error: not authenticated to GitHub; ${REPO} is private." >&2
    echo "  Set GH_TOKEN (CI: secrets.CI_SDK_TOKEN) or run: gh auth login" >&2
    exit 1
fi

mkdir -p "${DEST}"
TMP="$(mktemp -d "${DEST}/.download.XXXXXX")"
trap 'rm -rf "${TMP}"' EXIT

echo "Downloading ${JAR} from ${REPO} release ${TAG}..."
gh release download "${TAG}" --repo "${REPO}" --pattern "${JAR}" --dir "${TMP}"

if ! verify "${TMP}/${JAR}"; then
    echo "error: sha256 mismatch for ${JAR}" >&2
    echo "  expected ${SHA256}" >&2
    echo "  got      $(sha256sum "${TMP}/${JAR}" | cut -d' ' -f1)" >&2
    exit 1
fi

mv "${TMP}/${JAR}" "${OUT}"
echo "Downloaded and verified: ${OUT}"
