#!/usr/bin/env bash
set -euo pipefail

# Downloads, from a release in the private rixau/tak-ci-resources repo, into
# the gitignored takx/ folder:
#   - the TAKX jars that lib/, runtime/ and example/ compile against. The build
#     looks there after each jar's env var (TAKX_PLATFORM_JAR,
#     TAKX_KERNEL_ENGINE_JAR, TAKX_KERNEL_SHARED_JAR) and before a local
#     /opt/TAKX install;
#   - the TAKX jar list (takx-jars-5.8.0.txt), which the scaffold's jar guard
#     (TAKX_JAR_LIST), scripts/check-release.sh and
#     scripts/check-example-preview.sh read
#     (docs/decisions/112-takx-jar-list-private.md).
#
# Usage: ./scripts/download-takx-jar.sh [--list-only]
#   --list-only  only the TAKX jar list (for jobs that build no Java).
# Requires: gh CLI, and GH_TOKEN (CI: secrets.CI_SDK_TOKEN) or `gh auth login`.
#
# These files are TAKX's, or describe TAKX's internals: never commit them,
# never print the list, and never upload any of them as a CI artifact.

REPO="rixau/tak-ci-resources"
TAG="takx-5.8.0"

# name sha256. Keep the jars in step with the takxJars list in build.gradle.
JARS=(
    "platform-5.8.0.jar 24454baa99018ef08cc63b1129f0365025bf47231185a205acacb8b71ea0b242"
    "takkernel-engine-9.11.5.jar 694a3eced63c837db3ee8da70f55932cc0710f9efb30bfd300b10bda80c781f4"
    "takkernel-shared-9.11.5.jar 6d26bdeefcb2109f7d3b7e8178d446b637a9d3c7343db4038ff4deb10d0e2387"
)
# The TAKX jar list, written by scripts/generate-takx-jar-manifest.sh from a TAKX 5.8.0 install.
LIST="takx-jars-5.8.0.txt c1185a217fb4892d57e94fa81cb1cdfb0ada7678977c0c82fdce463533cd68cd"

case "${1:-}" in
    "") JARS+=("${LIST}") ;;
    --list-only) JARS=("${LIST}") ;;
    *) echo "usage: $0 [--list-only]" >&2; exit 64 ;;
esac

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="${ROOT}/takx"

verify() { # file sha256
    echo "$2  $1" | sha256sum --check --status
}

# Check every file first; collect the ones that are missing or bad.
MISSING=()
for entry in "${JARS[@]}"; do
    read -r name sha <<<"${entry}"
    if [ -f "${DEST}/${name}" ]; then
        if verify "${DEST}/${name}" "${sha}"; then
            echo "Already present and verified: takx/${name}"
            continue
        fi
        echo "warning: takx/${name} has the wrong sha256; downloading again" >&2
        rm -f "${DEST:?}/${name}"
    fi
    MISSING+=("${entry}")
done

if [ "${#MISSING[@]}" -eq 0 ]; then
    exit 0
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

PATTERNS=()
for entry in "${MISSING[@]}"; do
    read -r name _ <<<"${entry}"
    PATTERNS+=(--pattern "${name}")
done

echo "Downloading ${#MISSING[@]} file(s) from ${REPO} release ${TAG}..."
gh release download "${TAG}" --repo "${REPO}" "${PATTERNS[@]}" --dir "${TMP}"

FAILED=0
for entry in "${MISSING[@]}"; do
    read -r name sha <<<"${entry}"
    if [ ! -f "${TMP}/${name}" ]; then
        echo "error: ${name} was not downloaded" >&2
        FAILED=1
    elif ! verify "${TMP}/${name}" "${sha}"; then
        echo "error: sha256 mismatch for ${name}" >&2
        echo "  expected ${sha}" >&2
        echo "  got      $(sha256sum "${TMP}/${name}" | cut -d' ' -f1)" >&2
        FAILED=1
    else
        mv "${TMP}/${name}" "${DEST}/${name}"
        echo "Downloaded and verified: takx/${name}"
    fi
done
exit "${FAILED}"
