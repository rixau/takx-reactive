#!/usr/bin/env bash
set -euo pipefail

# Tests for scripts/publish-example-ac2.sh (#156) against a local stand-in for Arsenal C2's upload API
# (scripts/test/fake-arsenal.py): no network, no token, no TAKX. Checks what the script sends (query, auth header,
# fields before the file, the file name) and how it reads each answer: a publish, a dry run, a re-push AC2 already
# holds, a refusal, error and warning lints, --require-supplied's lint (#380). And that it refuses unknown options,
# malformed values and any jar but the example (the JavaFX host's included, #380) before any request. And
# ac2-publish-example.sh, the ac2 job's upload step (#380). CI: test.yml's publish-example-scripts job.

SRC="$(cd "$(dirname "$0")/.." && pwd)"
PUB="$SRC/scripts/publish-example-ac2.sh"
T=$(mktemp -d)
SERVER_PID=""
cleanup() { [ -z "$SERVER_PID" ] || kill "$SERVER_PID" 2>/dev/null || true; rm -rf "$T"; }
trap cleanup EXIT
PASS=0; FAILS=0
ok() { echo "ok: $1"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $1"; FAILS=$((FAILS + 1)); }

F="$T/fake"; mkdir -p "$F"
python3 "$SRC/scripts/test/fake-arsenal.py" "$F" & SERVER_PID=$!
for _ in $(seq 1 50); do [ -f "$F/port" ] && break; sleep 0.1; done
[ -f "$F/port" ] || { echo "fake Arsenal C2 did not start"; exit 1; }
PORT=$(cat "$F/port")
export ARSENAL_URL="http://127.0.0.1:$PORT/api"
export ARSENAL_TOKEN="test-token-7f3a"
export ARSENAL_ORG="user_rixau"
unset ARSENAL_PLUGIN ARSENAL_NOTES GITHUB_STEP_SUMMARY

J="$T/jars"; mkdir -p "$J"
printf 'PK example' > "$J/plugin.takx-reactive-example-0.1.0.jar"
printf 'PK host' > "$J/plugin.takx-reactive-javafx-1.0.0.jar"
printf 'PK other' > "$J/takx-javafx-1.0.0.jar"
printf 'PK runtime' > "$J/plugin.takx-reactive-runtime-0.2.0.jar"
EX="$J/plugin.takx-reactive-example-0.1.0.jar"
HOST="$J/plugin.takx-reactive-javafx-1.0.0.jar"

# answer <status> <json>: what the fake answers next.
answer() { echo "$1" > "$F/status"; printf '%s' "$2" > "$F/response"; rm -f "$F/request.json"; }
published() {  # published <channel> [lints json]
    answer 201 "{\"version\":{\"packageName\":\"dev.atakreactive.takx.example\",\"versionCode\":null,\"release\":\"3\",\"channel\":\"$1\",\"releaseCreated\":true,\"artifactId\":\"takx-jar-civ-5.8.0\",\"lints\":${2:-[]}},\"filename\":\"x.jar\"}"
}
# run <label> <expect: ok|fail[:text]> <args...>: runs the script, checks its exit and (for fail:) its output.
run() {
    local label="$1" expect="$2"; shift 2
    local log="$T/out.log" rc=0
    rm -f "$F/request.json"
    "$PUB" "$@" > "$log" 2>&1 || rc=$?
    case "$expect" in
        ok) [ "$rc" = 0 ] && ok "$label" || bad "$label: exit $rc: $(tail -3 "$log" | tr '\n' ' ')" ;;
        fail*) local want="${expect#fail}"; want="${want#:}"
               if [ "$rc" != 0 ] && { [ -z "$want" ] || grep -qF -- "$want" "$log"; }; then ok "$label"
               else bad "$label: exit $rc: $(tail -3 "$log" | tr '\n' ' ')"; fi ;;
    esac
}
req() { jq -r "$1" "$F/request.json"; }
field() { jq -r --arg n "$1" '[.fields[] | select(.[0] == $n) | .[1]] | if length == 0 then "<none>" else .[0] end' "$F/request.json"; }
no_request() { [ ! -f "$F/request.json" ] && ok "  ...and nothing was sent" || bad "  ...a request was sent"; }

# --- Refused before any request -------------------------------------------------------------------------------
answer 201 '{}'
run "unknown option refused" "fail:unknown option --dryrun" "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --dryrun; no_request
run "a second jar refused" "fail:one jar per push" "$EX" "$HOST" --version 0.1.0 --channel release; no_request
run "channel outside AC2's set refused" "fail:is not alpha, beta, rc or release" "$EX" --version 0.1.0 --channel nightly; no_request
run "version that is not x.y.z refused" "fail:is not MAJOR.MINOR.PATCH" "$EX" --version '0.1.0$(id)' --channel release; no_request
run "file name for another version refused" "fail:is not plugin.takx-reactive-example-0.1.1.jar" "$EX" --version 0.1.1 --channel release; no_request
run "the JavaFX host refused: only AC2's platform publishes it (#380)" "fail:is not plugin.takx-reactive-example-1.0.0.jar" "$HOST" --version 1.0.0 --channel alpha --timestamp 1700000003 --pr 12 --dry-run; no_request
run "host under Maven's name refused (#148)" "fail:is not plugin.takx-reactive-example" "$J/takx-javafx-1.0.0.jar" --version 1.0.0 --channel release; no_request
run "a 0.2 runtime jar refused (a library since 0.3, #311)" "fail:is not plugin.takx-reactive-example" "$J/plugin.takx-reactive-runtime-0.2.0.jar" --version 0.2.0 --channel release; no_request
run "--require-supplied without a value refused" "fail:--require-supplied needs a value" "$EX" --version 0.1.0 --channel release --require-supplied; no_request
run "--require-supplied with a name that isn't one refused" "fail:is not a @PluginDependency name" "$EX" --version 0.1.0 --channel release --require-supplied 'a")|x'; no_request
run "pre-release channel without a timestamp refused" "fail:--timestamp is required on alpha" "$EX" --version 0.1.0 --channel alpha --pr 12; no_request
run "non-numeric PR refused" "fail:is not a pull request number" "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --pr '12;x'; no_request
run "a PR on release refused" "fail:never publishes to release" "$EX" --version 0.1.0 --channel release --pr 12; no_request
run "missing jar refused" "fail:is not a file" "$J/plugin.takx-reactive-example-9.9.9.jar" --version 9.9.9 --channel release; no_request
ARSENAL_ORG='user_rixau&dryRun=0' run "org carrying a query refused" "fail:is not a namespace id" "$EX" --version 0.1.0 --channel release; no_request
ARSENAL_TOKEN='' run "no token refused (dry runs need one too)" "fail:ARSENAL_TOKEN is not set" "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --dry-run; no_request
ARSENAL_PLUGIN='Dev.Example' run "plugin name AC2 would refuse" "fail:is not a lowercase package name" "$EX" --version 0.1.0 --channel release; no_request

# --- What is sent -----------------------------------------------------------------------------------------------
published alpha
run "PR preview dry run" ok "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --pr 12 --dry-run
[ "$(req '.path')" = /api/upload ] && ok "  ...POST /api/upload" || bad "  ...path $(req '.path')"
[ "$(req '.query | map(join("=")) | join("&")')" = 'org=user_rixau&dryRun=1' ] && ok "  ...org and dryRun=1 in the query" || bad "  ...query $(req '.query')"
[ "$(req '.authorization')" = "Bearer test-token-7f3a" ] && ok "  ...bearer token" || bad "  ...auth $(req '.authorization')"
[ "$(field channel)" = alpha ] && ok "  ...channel alpha" || bad "  ...channel $(field channel)"
[ "$(field releaseName)" = 0.1.0-alpha.1700000000.pr.12 ] && ok "  ...release name 0.1.0-alpha.1700000000.pr.12" || bad "  ...release name $(field releaseName)"
[ "$(field plugin)" = dev.atakreactive.takx.example ] && ok "  ...plugin dev.atakreactive.takx.example" || bad "  ...plugin $(field plugin)"
[ "$(field promote)" = '<none>' ] && [ "$(field makeCurrent)" = '<none>' ] && ok "  ...no promote or makeCurrent (AC2 refuses both)" || bad "  ...sent promote/makeCurrent"
[ "$(req '.file.name') $(req '.file.filename') $(req '.file.type')" = "artifact plugin.takx-reactive-example-0.1.0.jar application/java-archive" ] \
    && ok "  ...the jar as artifact, under its own name" || bad "  ...file $(req '.file')"
[ "$(req '.file.sha256')" = "$(sha256sum "$EX" | cut -d' ' -f1)" ] && ok "  ...the jar's bytes" || bad "  ...file bytes differ"
[ "$(req '.fields_after_file | length')" = 0 ] && ok "  ...every field before the file" || bad "  ...fields after the file: $(req '.fields_after_file')"
grep -q "would publish dev.atakreactive.takx.example release 3" "$T/out.log" && ok "  ...reports what would be published" || bad "  ...output: $(cat "$T/out.log")"
! grep -q test-token-7f3a "$T/out.log" && ok "  ...token not printed" || bad "  ...token printed"

published rc
run "release candidate" ok "$EX" --version 0.1.0 --channel rc --timestamp 1700000001 --pr 13
[ "$(req '.query | map(join("=")) | join("&")')" = 'org=user_rixau' ] && ok "  ...no dryRun on a real push" || bad "  ...query $(req '.query')"
[ "$(field releaseName)" = 0.1.0-rc.1700000001.pr.13 ] && ok "  ...release name 0.1.0-rc.1700000001.pr.13" || bad "  ...release name $(field releaseName)"
grep -q "^published " "$T/out.log" && ok "  ...reports published" || bad "  ...output: $(cat "$T/out.log")"

published release
run "release" ok "$EX" --version 0.1.0 --channel release --timestamp 1700000002
[ "$(field releaseName)" = 0.1.0 ] && ok "  ...release name is the bare version" || bad "  ...release name $(field releaseName)"

published release
ARSENAL_NOTES='<etc/passwd and @file' run "notes starting with < sent as text" ok "$EX" --version 0.1.0 --channel release
[ "$(field releaseNotes)" = '<etc/passwd and @file' ] && ok "  ...verbatim, not read as a file" || bad "  ...notes $(field releaseNotes)"

# --- How answers are read ---------------------------------------------------------------------------------------
answer 409 '{"error":"artifact_already_exists","detail":{},"hint":"x"}'
run "re-push of the same bytes is not an error" ok "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --pr 12
grep -q "already on Arsenal C2" "$T/out.log" && ok "  ...says so" || bad "  ...output: $(cat "$T/out.log")"
# What AC2 answers when it holds these exact bytes (it compares sha256 across the plugin), on release too.
answer 409 '{"error":"artifact_already_exists","detail":{"artifactId":"takx-jar-civ-5.8.0","release":"3","versionName":"0.1.0","platform":"takx","flavor":"CIV","minTakx":"5.8.0"},"hint":"x"}'
run "release: the same artifact already on AC2 is not an error" ok "$EX" --version 0.1.0 --channel release
grep -q "same sha256" "$T/out.log" && ok "  ...says it is the same bytes" || bad "  ...output: $(cat "$T/out.log")"
# What AC2 answers when the release holds a jar of this variant with other bytes.
VARIANT='{"error":"release_variant_taken","detail":{"artifactId":"takx-jar-civ-5.8.0","release":"3","versionName":"0.1.0","platform":"takx","flavor":"CIV","minTakx":"5.8.0"},"hint":"x"}'
answer 409 "$VARIANT"
run "pre-release: a rebuild of a commit already published is not an error" ok "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --pr 12
answer 409 "$VARIANT"
run "release: a different build already under <v> fails, asking for a bump" "fail:Bump the version" "$EX" --version 0.1.0 --channel release
grep -q "::error title=Arsenal C2 already has a different 0.1.0::" "$T/out.log" && ok "  ...as an ::error" || bad "  ...output: $(cat "$T/out.log")"
answer 409 '{"error":"release_name_taken","detail":{}}'
run "other conflicts fail" "fail:release_name_taken" "$EX" --version 0.1.0 --channel release
answer 422 '{"error":"takx_library_reserved","hint":"The name is reserved."}'
run "AC2 refusing the jar fails, with its reason" "fail:takx_library_reserved" "$EX" --version 0.1.0 --channel alpha --timestamp 1700000003 --dry-run
answer 401 '{"error":"unauthenticated"}'
run "a bad token fails" "fail:HTTP 401" "$EX" --version 0.1.0 --channel release
published alpha '[{"level":"warn","code":"takx_developer_key","message":"Signed with the TAKX developer key."}]'
run "warning lint is an annotation, not a failure" ok "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --dry-run
grep -q "::warning title=takx_developer_key::" "$T/out.log" && ok "  ...as ::warning" || bad "  ...output: $(cat "$T/out.log")"
published alpha '[{"level":"error","code":"wont_load_takx","message":"This MIL jar is not signed."}]'
run "error lint fails" "fail:::error title=wont_load_takx::" "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --dry-run
# --require-supplied (#380): AC2's own lint that no library it carries supplies the JavaFX host is exit 4, and only then.
NOT_SUPPLIED='{"level":"warn","code":"takx_dependency_not_supplied","message":"This jar declares @PluginDependency(\"plugin.takx-reactive-javafx\") and the registry carries no library whose file name starts with \"plugin.takx-reactive-javafx\" that this namespace publishes on alpha or a more stable channel."}'
OTHER_NOT_SUPPLIED='{"level":"warn","code":"takx_dependency_not_supplied","message":"This jar declares @PluginDependency(\"plugin.other\") and the registry carries no library."}'
req_supplied() { # <label> <expected exit> <lints json> [extra args]
    local label=$1 want=$2 rc=0; published alpha "$3"; shift 3
    "$PUB" "$EX" --version 0.1.0 --channel alpha --timestamp 1700000000 --dry-run "$@" > "$T/out.log" 2>&1 || rc=$?
    [ "$rc" = "$want" ] && ok "$label" || bad "$label: exit $rc, wanted $want: $(tail -3 "$T/out.log" | tr '\n' ' ')"
}
req_supplied "--require-supplied: the host not supplied exits 4" 4 "[$NOT_SUPPLIED]" --require-supplied plugin.takx-reactive-javafx
grep -q "::warning title=Arsenal C2 doesn't supply plugin.takx-reactive-javafx::" "$T/out.log" && ok "  ...and says so" || bad "  ...output: $(cat "$T/out.log")"
req_supplied "--require-supplied: no such lint passes" 0 "[]" --require-supplied plugin.takx-reactive-javafx
req_supplied "--require-supplied: the lint for another dependency passes" 0 "[$OTHER_NOT_SUPPLIED]" --require-supplied plugin.takx-reactive-javafx
req_supplied "--require-supplied: a prefix of the name doesn't match" 0 "[$NOT_SUPPLIED]" --require-supplied plugin.takx-reactive
req_supplied "without --require-supplied the lint is only a warning" 0 "[$NOT_SUPPLIED]"
req_supplied "--require-supplied: an error lint still exits 1" 1 "[$NOT_SUPPLIED,{\"level\":\"error\",\"code\":\"wont_load_takx\",\"message\":\"x\"}]" --require-supplied plugin.takx-reactive-javafx
ARSENAL_URL="http://127.0.0.1:9/api" run "unreachable AC2 fails" "fail:the request to" "$EX" --version 0.1.0 --channel release

# --- ac2-publish-example.sh (#380): the ac2 job's upload step, after the host gate ---------------------------------
# Against the same fake: which requests it makes (a dry run first, then the real push), and what it writes for the
# PR comment. requests.jsonl holds every POST, in order.
WRAP="$SRC/scripts/ac2-publish-example.sh"
step() { # <gate mode> <channel> <lints json> [gate reason]: sets S_RC, S_LOG, S_REQS ("dry real" ...), S_OUT
    published "$2" "$3"; rm -f "$F/requests.jsonl"; : > "$T/gh-out"; : > "$T/gh-sum"; S_RC=0
    local pr=12; [ "$2" != release ] || pr=""
    AC2="$1" REASON="${4:-}" CHANNEL="$2" COMMIT_TIME=1700000000 EXAMPLE_VERSION=0.1.0 FULL_VERSION=0.1.0-pr12+abc1234 \
        HOST_VERSION=1.0.0 SHA=abc1234 PR="$pr" PREVIEW_DIR="$J" GITHUB_OUTPUT="$T/gh-out" GITHUB_STEP_SUMMARY="$T/gh-sum" \
        "$WRAP" > "$T/step.log" 2>&1 || S_RC=$?
    S_LOG=$(cat "$T/step.log"); S_OUT=$(cat "$T/gh-out")
    S_REQS=$([ -f "$F/requests.jsonl" ] && jq -r 'if any(.query[]; .[0] == "dryRun") then "dry" else "real" end' "$F/requests.jsonl" | tr '\n' ' ' | sed 's/ $//' || true)
}
sout() { sed -n "s/^$1=//p" "$T/gh-out"; }
for ch in alpha rc release; do
  step publish "$ch" '[]'
  [ "$S_RC" = 0 ] && [ "$S_REQS" = "dry real" ] && [ "$(sout mode)" = publish ] && [ -z "$(sout reason)" ] \
     && [[ "$(sout summary)" == "published "* ]] \
     && ok "step: publish on $ch, no lint: a dry run, then the real push; mode=publish" \
     || bad "step: publish on $ch: exit $S_RC, requests '$S_REQS', out '$S_OUT', log '$S_LOG'"
done
jq -e 'select(.query | any(.[0] == "dryRun")) | [.fields[] | select(.[0] == "releaseNotes")] | length == 1' "$F/requests.jsonl" > /dev/null \
    && grep -q '"plugin.takx-reactive-example-0.1.0.jar"' "$F/requests.jsonl" && ok "  ...both of the example jar, with notes" || bad "  ...requests: $(cat "$F/requests.jsonl")"
for ch in alpha rc; do
  step publish "$ch" "[$NOT_SUPPLIED]"
  [ "$S_RC" = 0 ] && [ "$S_REQS" = dry ] && [ "$(sout mode)" = dry-run ] \
     && [[ "$(sout reason)" == *"push lint says it doesn't supply the JavaFX host 1.0.0"*"upload to $ch is a dry run" ]] \
     && [[ "$(sout summary)" == "would publish "* ]] && [[ "$S_LOG" == *"::notice title=Arsenal C2 dry run::"* ]] \
     && ok "step: publish on $ch, host not supplied: only the dry run; mode=dry-run with the reason" \
     || bad "step: lint on $ch: exit $S_RC, requests '$S_REQS', out '$S_OUT', log '$S_LOG'"
done
step publish release "[$NOT_SUPPLIED]"
[ "$S_RC" != 0 ] && [ "$S_REQS" = dry ] && [ -z "$S_OUT" ] && [[ "$S_LOG" == *"::error title=JavaFX host not on Arsenal C2::"* ]] \
   && ok "step: publish on release, host not supplied: fails, nothing pushed, no mode written" \
   || bad "step: lint on release: exit $S_RC, requests '$S_REQS', out '$S_OUT', log '$S_LOG'"
step publish alpha "[$OTHER_NOT_SUPPLIED]"
[ "$S_RC" = 0 ] && [ "$S_REQS" = "dry real" ] && [ "$(sout mode)" = publish ] \
   && ok "step: another dependency's lint doesn't stop the real push" || bad "step: other lint: exit $S_RC, '$S_REQS', '$S_OUT'"
for ch in alpha release; do
  step dry-run "$ch" "[$NOT_SUPPLIED]" "the gate's reason"
  [ "$S_RC" = 0 ] && [ "$S_REQS" = dry ] && [ "$(sout mode)" = dry-run ] && [ "$(sout reason)" = "the gate's reason" ] \
     && ok "step: a dry run from the gate on $ch: one dry run, the gate's reason passed on" \
     || bad "step: dry run on $ch: exit $S_RC, requests '$S_REQS', out '$S_OUT', log '$S_LOG'"
done
step none alpha '[]'
[ "$S_RC" != 0 ] && [ -z "$S_REQS" ] && [ -z "$S_OUT" ] && ok "step: a mode the gate never writes fails before any request" \
   || bad "step: mode none: exit $S_RC, '$S_REQS', '$S_OUT'"
answer 401 '{"error":"unauthenticated"}'; rm -f "$F/requests.jsonl"; : > "$T/gh-out"; S_RC=0
AC2=publish CHANNEL=alpha COMMIT_TIME=1700000000 EXAMPLE_VERSION=0.1.0 FULL_VERSION=0.1.0 HOST_VERSION=1.0.0 SHA=abc PR=12 \
    PREVIEW_DIR="$J" GITHUB_OUTPUT="$T/gh-out" "$WRAP" > "$T/step.log" 2>&1 || S_RC=$?
[ "$S_RC" != 0 ] && [ "$(wc -l < "$F/requests.jsonl")" = 1 ] && [ ! -s "$T/gh-out" ] \
   && ok "step: a dry run AC2 refuses fails before the real push" || bad "step: 401: exit $S_RC, $(wc -l < "$F/requests.jsonl") requests"

echo "test-publish-example-ac2: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
