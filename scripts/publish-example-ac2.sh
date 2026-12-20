#!/usr/bin/env bash
set -euo pipefail

# Publishes the example plugin jar to Arsenal C2 (#156). Modelled on rixau/atak-reactive's scripts/publish-example.sh:
# the HTTP call `arsenal push` makes, without the CLI. Never the JavaFX host the example runs on: Arsenal C2 reserves
# its name to the platform, which publishes it itself (JAMMS-US/arsenal-c2#402, #451; #380).
#
# Usage: scripts/publish-example-ac2.sh <jar> --version <x.y.z> --channel <alpha|beta|rc|release>
#                                       [--timestamp <unix seconds>] [--pr <n>] [--dry-run] [--require-supplied <name>]
#
#   <jar>        plugin.takx-reactive-example-<version>.jar. Any other name is refused, the JavaFX host's and a 0.2
#                runtime jar's included.
#   --version    the version in the jar's file name (example/version.txt).
#   --channel    the AC2 channel. The release name is the bare version on `release`, and on every other channel
#                <version>-<channel>.<timestamp>[.pr.<n>] (atak-reactive's scheme: later pushes sort higher, across
#                PRs too, and every push of one commit gets the same name).
#   --timestamp  the built commit's timestamp (git log -1 --format=%ct); required on every channel but `release`.
#   --pr         the pull request number, for a preview's release name.
#   --dry-run    AC2 extracts and lints the jar and publishes nothing (dryRun=1). Needs a token all the same.
#   --require-supplied <name>  a takx_dependency_not_supplied lint for @PluginDependency("<name>") (AC2 carries no
#                library the example's users would get under that name) exits 4 instead of being a warning (#380).
#
# Env:
#   ARSENAL_TOKEN   API token with the publish scope. Required (dry runs too). Sent in a header file, never argv.
#   ARSENAL_ORG     the namespace (user_rixau, org_...). Required.
#   ARSENAL_PLUGIN  the AC2 plugin a TAKX jar's first push creates (AC2 #385): default dev.atakreactive.takx.example.
#                   Sent on every push; AC2 accepts the name of the plugin a family is already linked to.
#   ARSENAL_NOTES   release notes (optional).
#   ARSENAL_URL     API base (default https://arsenalc2.com/api). Keep /api: the bare origin serves the portal.
#
# AC2 reads everything else off the jar: the @AppPlugin family (its identity), @PluginSpecification version,
# minimumSupportedVersion, @PluginDescriptor name, TAKX-Flavor (none: CIV) and the signer (none: loads on CIV/GOV).
# Exit 0 on a publish, a passing dry run, or a build AC2 already holds; 4 on --require-supplied's lint; 1 on anything
# else, or an error-level lint.

usage() { sed -n '8,22p' "$0" | sed 's/^# \{0,1\}//' >&2; }
die() { echo "error: $*" >&2; exit 1; }

JAR=""; VERSION=""; CHANNEL=""; TS=""; PR=""; DRY_RUN=""; REQUIRE=""
while [ $# -gt 0 ]; do
    case "$1" in
        --version) [ $# -ge 2 ] || die "--version needs a value"; VERSION="$2"; shift 2 ;;
        --channel) [ $# -ge 2 ] || die "--channel needs a value"; CHANNEL="$2"; shift 2 ;;
        --timestamp) [ $# -ge 2 ] || die "--timestamp needs a value"; TS="$2"; shift 2 ;;
        --pr) [ $# -ge 2 ] || die "--pr needs a value"; PR="$2"; shift 2 ;;
        --dry-run) DRY_RUN=1; shift ;;
        --require-supplied) [ $# -ge 2 ] || die "--require-supplied needs a value"; REQUIRE="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        # Refuse rather than ignore: a typo'd --dryrun would otherwise publish.
        -*) die "unknown option $1" ;;
        *) [ -z "$JAR" ] || die "one jar per push (got $JAR and $1)"; JAR="$1"; shift ;;
    esac
done
[ -n "$JAR" ] || { usage; die "no jar given"; }

# Every value that reaches the URL, a form field or a file name is held to a closed shape first.
[[ "$VERSION" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || die "--version '$VERSION' is not MAJOR.MINOR.PATCH"
case "$CHANNEL" in alpha|beta|rc|release) ;; *) die "--channel '$CHANNEL' is not alpha, beta, rc or release" ;; esac
[ -z "$TS" ] || [[ "$TS" =~ ^[1-9][0-9]{0,11}$ ]] || die "--timestamp '$TS' is not a unix time"
[ -z "$PR" ] || [[ "$PR" =~ ^[1-9][0-9]{0,9}$ ]] || die "--pr '$PR' is not a pull request number"
[ -z "$REQUIRE" ] || [[ "$REQUIRE" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,199}$ ]] \
    || die "--require-supplied '$REQUIRE' is not a @PluginDependency name"
: "${ARSENAL_TOKEN:?ARSENAL_TOKEN is not set}"
: "${ARSENAL_ORG:?ARSENAL_ORG is not set}"
[[ "$ARSENAL_ORG" =~ ^[A-Za-z0-9_-]{1,100}$ ]] || die "ARSENAL_ORG '$ARSENAL_ORG' is not a namespace id"
URL="${ARSENAL_URL:-https://arsenalc2.com/api}"
[[ "$URL" =~ ^https?://[A-Za-z0-9.:-]+(/[A-Za-z0-9._/-]*)?$ ]] || die "ARSENAL_URL '$URL' is not a plain URL"
[[ "$ARSENAL_TOKEN" != *$'\n'* && "$ARSENAL_TOKEN" != *$'\r'* ]] || die "ARSENAL_TOKEN holds a line break"

[ -f "$JAR" ] || die "$JAR is not a file"
NAME=$(basename "$JAR")
[ "$NAME" = "plugin.takx-reactive-example-$VERSION.jar" ] || die "$NAME is not plugin.takx-reactive-example-$VERSION.jar"
KIND=example
PLUGIN="${ARSENAL_PLUGIN:-dev.atakreactive.takx.example}"
# AC2's rule for a new TAKX plugin's name (packageNameProblem in @arsenalc2/shared).
[[ ${#PLUGIN} -le 200 && "$PLUGIN" =~ ^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$ ]] \
    || die "ARSENAL_PLUGIN '$PLUGIN' is not a lowercase package name (com.vendor.plugin)"

if [ "$CHANNEL" = release ]; then
    [ -z "$PR" ] || die "a pull request never publishes to release"
    RELEASE_NAME="$VERSION"
else
    [ -n "$TS" ] || die "--timestamp is required on $CHANNEL (the release name orders pushes by it)"
    RELEASE_NAME="$VERSION-$CHANNEL.$TS${PR:+.pr.$PR}"
fi
[ ${#RELEASE_NAME} -le 64 ] || die "release name $RELEASE_NAME is longer than AC2's 64 characters"

QUERY="org=$ARSENAL_ORG"
[ -z "$DRY_RUN" ] || QUERY="$QUERY&dryRun=1"

W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
chmod 700 "$W"
BODY="$W/body.json"
# The token goes in a header file, so it is never in curl's argv (ps, /proc/<pid>/cmdline).
printf 'Authorization: Bearer %s\n' "$ARSENAL_TOKEN" > "$W/auth"

echo "$([ -n "$DRY_RUN" ] && echo checking || echo pushing) $NAME -> $ARSENAL_ORG ($CHANNEL, release $RELEASE_NAME, plugin $PLUGIN)"

# Fields before the file: AC2 reads the fields it has when the file part starts. --form-string, never -F, for text:
# -F reads a value starting with @ or < as a file name. No `promote` or `makeCurrent`: AC2 refuses both (#349).
NOTES_ARGS=()
[ -z "${ARSENAL_NOTES:-}" ] || NOTES_ARGS=(--form-string "releaseNotes=$ARSENAL_NOTES")
STATUS=$(curl -sS -o "$BODY" -w '%{http_code}' --max-time 900 -X POST "$URL/upload?$QUERY" \
    -H "@$W/auth" \
    --form-string "channel=$CHANNEL" \
    --form-string "releaseName=$RELEASE_NAME" \
    --form-string "plugin=$PLUGIN" \
    "${NOTES_ARGS[@]}" \
    -F "artifact=@$JAR;filename=$NAME;type=application/java-archive") \
    || die "the request to $URL/upload failed (curl exit $?)"

error_code() { jq -r '.error? // empty' "$BODY" 2>/dev/null || true; }

if [ "$STATUS" = 409 ]; then
    case "$(error_code)" in
        # AC2 matched these exact bytes (sha256) to a build it holds: a re-run of the publish job. The same artifact.
        artifact_already_exists)
            echo "::notice title=already on Arsenal C2::$NAME is already published, byte for byte (same sha256); nothing new to push."
            exit 0 ;;
        # The release already holds a jar for this TAKX-Flavor and minimum TAKX, and it is NOT these bytes (same
        # bytes would be artifact_already_exists, which AC2 checks first, by sha256). On a pre-release channel the
        # release name carries the commit time, so it is a rebuild of the same commit: that commit is already there.
        # On `release` the name is the bare version, so the jar there may be another commit's build (a bump pushed
        # to main, then the owner's run from a later main): AC2 <v> and GitHub example-v<v> would differ. Fail.
        release_variant_taken)
            if [ "$CHANNEL" = release ]; then
                echo "::error title=Arsenal C2 already has a different $VERSION::release $RELEASE_NAME on $ARSENAL_ORG already holds an example jar with different bytes (AC2 found no build with this sha256), possibly built from another commit. Nothing was replaced. Bump the version (example/version.txt) to publish this build."
                exit 1
            fi
            echo "::notice title=already on Arsenal C2::release $RELEASE_NAME already holds an example jar of this commit for this flavor and minimum TAKX; not replacing it."
            exit 0 ;;
    esac
fi

if [ "$STATUS" -lt 200 ] || [ "$STATUS" -ge 300 ]; then
    # The body is AC2's JSON refusal (error, detail, hint); it never echoes the token.
    echo "::error title=Arsenal C2 refused the $KIND jar::HTTP $STATUS: $(head -c 800 "$BODY" | tr '\n' ' ')"
    exit 1
fi

VERB="$([ -n "$DRY_RUN" ] && echo 'would publish' || echo published)"
jq -r --arg verb "$VERB" --arg name "$RELEASE_NAME" \
    '"\($verb) \(.version.packageName) release \(.version.release) (\($name)) on \(.version.channel), artifact \(.version.artifactId)"' "$BODY"

# Lints are AC2's findings about the jar. An error-level one fails the job; the rest become annotations.
jq -r '.version.lints[]? | "\(.level)\t\(.code)\t\(.message)"' "$BODY" | tr -d '\r' \
    | while IFS=$'\t' read -r level code message; do
        case "$level" in
            error) echo "::error title=$code::$message" ;;
            warn|warning) echo "::warning title=$code::$message" ;;
            *) echo "::notice title=$code::$message" ;;
        esac
    done
if jq -e '[.version.lints[]? | select(.level == "error")] | length > 0' "$BODY" > /dev/null; then
    exit 1
fi
# The second signal for the JavaFX host (#380): AC2's own lint says no library it carries supplies the dependency.
if [ -n "$REQUIRE" ] && jq -e --arg dep "@PluginDependency(\"$REQUIRE\")" \
        '[.version.lints[]? | select(.code == "takx_dependency_not_supplied" and ((.message // "") | contains($dep)))] | length > 0' \
        "$BODY" > /dev/null; then
    echo "::warning title=Arsenal C2 doesn't supply $REQUIRE::AC2 says no library it carries for this jar's users supplies @PluginDependency(\"$REQUIRE\")."
    exit 4
fi
