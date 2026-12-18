#!/usr/bin/env bash
set -euo pipefail

# Downloads, from a release in a private GitHub repo (by default rixau/tak-ci-resources, release takx-5.8.0), into
# the gitignored takx/ folder:
#   - the TAKX jars that lib/, runtime/ and example/ compile against. The build
#     looks there after each jar's env var (TAKX_PLATFORM_JAR,
#     TAKX_KERNEL_ENGINE_JAR, TAKX_KERNEL_SHARED_JAR) and before a local
#     /opt/TAKX install;
#   - the TAKX jar list (takx-jars-5.8.0.txt), which the scaffold's jar guard
#     (TAKX_JAR_LIST), scripts/check-release.sh and
#     scripts/check-example-preview.sh read
#     (#112).
#
# Another organization can point it at its own copy of the release (#263): --repo, --tag, --token-env (or the
# TAKX_RESOURCES_* variables). The sha256s below are checked whatever the repo, so a copy must hold byte-identical
# files under the same names. Run with --help for the options.
#
# These files are TAKX's, or describe TAKX's internals: never commit them,
# never print the list, and never upload any of them as a CI artifact.

DEFAULT_REPO="rixau/tak-ci-resources"
DEFAULT_TAG="takx-5.8.0"
REPO="${TAKX_RESOURCES_REPO:-${DEFAULT_REPO}}"
TAG="${TAKX_RESOURCES_TAG:-${DEFAULT_TAG}}"
TOKEN_ENV="${TAKX_RESOURCES_TOKEN_ENV:-}"
# Whether a token variable was named at all (an empty name is an error, never "use the default token"; #283).
TOKEN_ENV_GIVEN=0
[ -z "${TAKX_RESOURCES_TOKEN_ENV+set}" ] || TOKEN_ENV_GIVEN=1

# name sha256. Keep the jars in step with the takxJars list in build.gradle.
JARS=(
    "platform-5.8.0.jar 24454baa99018ef08cc63b1129f0365025bf47231185a205acacb8b71ea0b242"
    "takkernel-engine-9.11.5.jar 694a3eced63c837db3ee8da70f55932cc0710f9efb30bfd300b10bda80c781f4"
    "takkernel-shared-9.11.5.jar 6d26bdeefcb2109f7d3b7e8178d446b637a9d3c7343db4038ff4deb10d0e2387"
)
# The TAKX jar list, written by scripts/generate-takx-jar-manifest.sh from a TAKX 5.8.0 install.
LIST="takx-jars-5.8.0.txt c1185a217fb4892d57e94fa81cb1cdfb0ada7678977c0c82fdce463533cd68cd"

usage() {
    cat <<EOF
Usage: $0 [--list-only] [--repo OWNER/NAME] [--tag TAG] [--token-env VAR]

Downloads the TAKX compile jars and the TAKX jar list into takx/ and checks each file's pinned sha256.

  --list-only        only the TAKX jar list (for jobs that build no Java).
  --repo OWNER/NAME  the private repo holding the release (env TAKX_RESOURCES_REPO; default ${DEFAULT_REPO}).
  --tag TAG          the release tag (env TAKX_RESOURCES_TAG; default ${DEFAULT_TAG}).
  --token-env VAR    the environment variable holding the GitHub token, handed to gh as GH_TOKEN
                     (env TAKX_RESOURCES_TOKEN_ENV; default GH_TOKEN, then GITHUB_TOKEN, then \`gh auth login\`).
                     An empty VAR (or an empty TAKX_RESOURCES_TOKEN_ENV) is an error, not the default.
  -h, --help         this help.

Options may also be written --repo=OWNER/NAME. Options win over the environment.
The sha256s are pinned in this script whatever the repo: a copy must hold byte-identical files.
Requires: the gh CLI. CI here sets GH_TOKEN from secrets.CI_SDK_TOKEN.
EOF
}

die_usage() { echo "error: $1" >&2; echo "usage: $0 [--list-only] [--repo OWNER/NAME] [--tag TAG] [--token-env VAR] (--help)" >&2; exit 64; }

LIST_ONLY=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --list-only) LIST_ONLY=1 ;;
        --repo|--tag|--token-env)
            [ "$#" -ge 2 ] || die_usage "$1 needs a value"
            case "$1" in --repo) REPO=$2 ;; --tag) TAG=$2 ;; --token-env) TOKEN_ENV=$2; TOKEN_ENV_GIVEN=1 ;; esac
            shift ;;
        --repo=*) REPO=${1#--repo=} ;;
        --tag=*) TAG=${1#--tag=} ;;
        --token-env=*) TOKEN_ENV=${1#--token-env=}; TOKEN_ENV_GIVEN=1 ;;
        -h|--help) usage; exit 0 ;;
        *) die_usage "unknown argument: $1" ;;
    esac
    shift
done

# Validate before anything reaches gh. Values are checked against a whitelist, never evaluated, and only the
# variable's name is ever printed, never its value. The whitelists are ASCII whatever the caller's locale: under
# en_US.UTF-8, bash's [A-Za-z] also matches letters such as é, so the checks run with LC_ALL=C (#283).
validate() {
    local LC_ALL=C
    if ! [[ "${REPO}" =~ ^[A-Za-z0-9]([A-Za-z0-9-]{0,38})/[A-Za-z0-9._-]{1,100}$ ]] || [[ "${REPO#*/}" =~ ^\.{1,2}$ ]]; then
        die_usage "--repo (or TAKX_RESOURCES_REPO) must be OWNER/NAME: ASCII letters, digits and - in OWNER; ASCII letters, digits, . _ - in NAME"
    fi
    if ! [[ "${TAG}" =~ ^[A-Za-z0-9][A-Za-z0-9._+-]{0,127}$ ]]; then
        die_usage "--tag (or TAKX_RESOURCES_TAG) must start with an ASCII letter or digit and hold only ASCII letters, digits and . _ + -"
    fi
    if [ "${TOKEN_ENV_GIVEN}" = 1 ] && [ -z "${TOKEN_ENV}" ]; then
        # Named but empty, e.g. --token-env "$NAME" with NAME unset: never fall back to GH_TOKEN/GITHUB_TOKEN.
        die_usage "--token-env (or TAKX_RESOURCES_TOKEN_ENV) is empty; name the environment variable holding the token, or leave it out to use GH_TOKEN/GITHUB_TOKEN"
    fi
    if [ -n "${TOKEN_ENV}" ] && ! [[ "${TOKEN_ENV}" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
        die_usage "--token-env (or TAKX_RESOURCES_TOKEN_ENV) must be an environment variable name ([A-Za-z_][A-Za-z0-9_]*, ASCII)"
    fi
}
validate

if [ "${LIST_ONLY}" = 1 ]; then JARS=("${LIST}"); else JARS+=("${LIST}"); fi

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

# Where the token comes from. The release lives in a private repo, so an unauthenticated gh reports it as
# "release not found", which reads as a missing asset rather than a missing token. Say what is actually wrong.
WHERE="${REPO} (release ${TAG})"
if [ -n "${TOKEN_ENV}" ]; then
    # Read from the environment by its validated name (printenv, not this script's own variables); never evaluated.
    TOKEN="$(printenv -- "${TOKEN_ENV}" || true)"
    if [ -z "${TOKEN}" ]; then
        echo "error: not authenticated to GitHub: ${TOKEN_ENV} (from --token-env) is empty or unset; ${WHERE} is private." >&2
        echo "  Set ${TOKEN_ENV} to a token that can read ${REPO}." >&2
        exit 1
    fi
    TOKEN_FROM="${TOKEN_ENV}"
elif [ -n "${GH_TOKEN:-}" ]; then
    TOKEN_FROM="GH_TOKEN"
elif [ -n "${GITHUB_TOKEN:-}" ]; then
    TOKEN_FROM="GITHUB_TOKEN"
elif gh auth status >/dev/null 2>&1; then
    TOKEN_FROM="gh auth login"
else
    echo "error: not authenticated to GitHub: GH_TOKEN and GITHUB_TOKEN are unset and gh is not logged in; ${WHERE} is private." >&2
    echo "  Set GH_TOKEN (CI: secrets.CI_SDK_TOKEN), name another variable with --token-env, or run: gh auth login" >&2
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

echo "Downloading ${#MISSING[@]} file(s) from ${REPO} release ${TAG} (token: ${TOKEN_FROM})..."
GH_RC=0
if [ -n "${TOKEN_ENV}" ]; then
    # In gh's environment only, never on a command line.
    GH_TOKEN="${TOKEN}" gh release download "${TAG}" --repo "${REPO}" "${PATTERNS[@]}" --dir "${TMP}" 2>"${TMP}/.gh-stderr" || GH_RC=$?
else
    gh release download "${TAG}" --repo "${REPO}" "${PATTERNS[@]}" --dir "${TMP}" 2>"${TMP}/.gh-stderr" || GH_RC=$?
fi
if [ "${GH_RC}" != 0 ]; then
    cat "${TMP}/.gh-stderr" >&2
    if grep -qiE 'not found|HTTP 404|could not resolve' "${TMP}/.gh-stderr"; then
        echo "error: release ${TAG} not found in ${REPO}, or the token (${TOKEN_FROM}) cannot read that repo." >&2
    else
        echo "error: gh release download from ${WHERE} failed (exit ${GH_RC}; token: ${TOKEN_FROM})." >&2
    fi
    exit 1
fi

FAILED=0
for entry in "${MISSING[@]}"; do
    read -r name sha <<<"${entry}"
    if [ ! -f "${TMP}/${name}" ]; then
        echo "error: ${name} was not downloaded from ${WHERE}" >&2
        FAILED=1
    elif ! verify "${TMP}/${name}" "${sha}"; then
        echo "error: sha256 mismatch for ${name} from ${WHERE}" >&2
        echo "  expected ${sha}" >&2
        echo "  got      $(sha256sum "${TMP}/${name}" | cut -d' ' -f1)" >&2
        FAILED=1
    else
        mv "${TMP}/${name}" "${DEST}/${name}"
        echo "Downloaded and verified: takx/${name}"
    fi
done
exit "${FAILED}"
