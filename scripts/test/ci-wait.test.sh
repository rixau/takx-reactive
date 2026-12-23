#!/usr/bin/env bash
# Tests for scripts/ci-wait.sh (#367) against a stub gh on PATH: no network, no GitHub. The stub answers each REST
# endpoint from numbered files (<key>.1, <key>.2, … : the Nth call gets the highest file numbered N or below), so a
# case scripts how checks move over time: pending then green, pending then failed, never finishing, API errors that
# clear or don't, an older commit's runs mixed in, a PR head that moves, checks that appear late.
#
#   scripts/test/ci-wait.test.sh          (CI_WAIT_SCRIPT=<copy> runs another copy: mutation checks)

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT=${CI_WAIT_SCRIPT:-$REPO/scripts/ci-wait.sh}
WORK=$(mktemp -d "${TMPDIR:-/tmp}/ci-wait-test.XXXXXX"); trap 'rm -rf "$WORK"' EXIT
PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$WORK/out" 2>/dev/null | tail -15; }

A=aaaaaaa1111111111111111111111111111111aa  # a PR's head
B=bbbbbbb2222222222222222222222222222222bb  # the head after a push
OLD=0ld0000000000000000000000000000000000000
OLD=${OLD//l/1}                             # an older commit

mkdir -p "$WORK/bin"
cat > "$WORK/bin/gh" <<'STUB'
#!/usr/bin/env bash
# Stub gh: logs every call; answers `gh api <endpoint>` from $FAKE_GH/<key>.<n>[.err|.hang].
echo "$*" >> "$FAKE_GH/calls"
if [ "$1 $2" = "repo view" ]; then echo "o/r"; exit 0; fi
[ "$1" = api ] || { echo "stub gh: unexpected command: $*" >&2; exit 99; }
ep=$2
case $ep in
  */pulls/*) key=pull ;;
  */commits/*/check-runs*) s=${ep#*/commits/}; key=checks-${s:0:7} ;;
  */commits/*/status) s=${ep#*/commits/}; key=status-${s:0:7} ;;
  */commits/*) key=commit ;;
  */actions/runs\?head_sha=*) s=${ep#*head_sha=}; key=runs-${s:0:7} ;;
  */actions/runs/*/jobs*) key=jobs ;;
  */actions/runs/*) key=run ;;
  */actions/jobs/*/logs) j=${ep%/logs}; key=log-${j##*/} ;;
  *) echo "gh: Not Found (HTTP 404)" >&2; exit 1 ;;
esac
n=$(( $(cat "$FAKE_GH/count.$key" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$FAKE_GH/count.$key"
for ((i = n; i >= 1; i--)); do
  f=$FAKE_GH/$key.$i
  if [ -f "$f" ]; then cat "$f"; exit 0; fi
  if [ -f "$f.err" ]; then cat "$f.err" >&2; exit 1; fi
  if [ -f "$f.hang" ]; then exec sleep 30; fi
  if [ -f "$f.hangterm" ]; then trap '' TERM; exec sleep 30; fi   # ignores SIGTERM (inherited by sleep)
done
case $key in   # nothing scripted: GitHub's empty answers
  checks-*) echo '{"total_count":0,"check_runs":[]}' ;;
  runs-*) echo '{"total_count":0,"workflow_runs":[]}' ;;
  status-*) echo '{"state":"pending","total_count":0,"statuses":[]}' ;;
  *) echo "gh: Not Found (HTTP 404)" >&2; exit 1 ;;
esac
STUB
chmod +x "$WORK/bin/gh"

# Fixture builders. Specs are name:status:conclusion:id[:sha] (conclusion empty while running; sha defaults to $1).
checks() { local sha=$1; shift; printf '%s\n' "$@" | jq -Rn --arg sha "$sha" '{total_count: 0, check_runs: [inputs
  | split(":") | {id: (.[3] | tonumber), name: .[0], status: .[1], conclusion: (if .[2] == "" then null else .[2] end),
    head_sha: (.[4] // $sha), app: {slug: "github-actions"},
    html_url: "https://github.com/o/r/actions/runs/700/job/\(.[3])",
    details_url: "https://github.com/o/r/actions/runs/700/job/\(.[3])"}]}'; }
runs() { local sha=$1; shift; printf '%s\n' "$@" | jq -Rn --arg sha "$sha" '{total_count: 0, workflow_runs: [inputs
  | split(":") | {id: (.[3] | tonumber), name: .[0], status: .[1], conclusion: (if .[2] == "" then null else .[2] end),
    head_sha: (.[4] // $sha), html_url: "https://github.com/o/r/actions/runs/\(.[3])"}]}'; }
pull() { printf '{"number":12,"state":"open","head":{"sha":"%s"}}\n' "$1"; }
JOBLOG='2026-12-19T11:24:40.1Z > Task :gradle-plugin:compileJava
2026-12-19T11:24:43.3Z Could not GET '"'"'https://repo.maven.apache.org/maven2/org/ow2/asm/asm/9.8/asm-9.8.pom'"'"'. Received status code 429 from server: Too Many Requests
2026-12-19T11:24:43.5Z BUILD FAILED in 1m 11s
2026-12-19T11:24:43.6Z ##[error]Process completed with exit code 1.
2026-12-19T11:24:44.2Z Post job cleanup: after-the-error-line'

# fresh: a new stub state for the next case.
fresh() { rm -rf "$WORK/gh"; mkdir -p "$WORK/gh"; : > "$WORK/gh/calls"; }
# run <expected exit> [args...]: runs the script on the stub, output in $WORK/out, seconds taken in $TOOK.
run() {
  local want=$1 rc=0 t0; shift; t0=$(date +%s)
  env -u GH_REPO PATH="$WORK/bin:$PATH" FAKE_GH="$WORK/gh" CI_WAIT_RETRY_DELAY="${RD:-0}" CI_WAIT_RETRIES="${RT:-3}" \
    CI_WAIT_CALL_TIMEOUT="${CT:-10}" timeout 60 "$SCRIPT" "$@" > "$WORK/out" 2>&1 || rc=$?
  TOOK=$(( $(date +%s) - t0 ))
  [ "$rc" = "$want" ] || { echo "     (exit $rc, wanted $want)"; return 1; }
}
has() { grep -qF -- "$1" "$WORK/out"; }
called() { grep -qF -- "$1" "$WORK/gh/calls"; }
FAST=(-R o/r --interval 1)

# --- pending, then green -------------------------------------------------------------------------------------------
fresh; pull "$A" > "$WORK/gh/pull.1"
checks "$A" "build:in_progress::501" "lint:queued::502" > "$WORK/gh/checks-aaaaaaa.1"
checks "$A" "build:completed:success:501" "lint:completed:skipped:502" "docs:completed:neutral:503" > "$WORK/gh/checks-aaaaaaa.3"
runs "$A" "Test:in_progress::700" > "$WORK/gh/runs-aaaaaaa.1"
runs "$A" "Test:completed:success:700" > "$WORK/gh/runs-aaaaaaa.3"
if run 0 --pr 12 "${FAST[@]}" && has "all 4 checks finished, all green" && has "0/3 finished" \
  && called "api repos/o/r/pulls/12" && called "repos/o/r/commits/$A/check-runs?filter=latest" \
  && called "repos/o/r/actions/runs?head_sha=$A" && ! grep -qv '^api ' "$WORK/gh/calls"; then
  ok "pending, then green (skipped and neutral count as green): exit 0, only gh api REST calls"
else bad "pending, then green"; fi

# --- pending, then failed: name, URL, the log up to its last ##[error], the 429 flag -------------------------------
fresh; pull "$A" > "$WORK/gh/pull.1"
checks "$A" "build:in_progress::501" "unit:in_progress::502" > "$WORK/gh/checks-aaaaaaa.1"
checks "$A" "build:completed:failure:501" "unit:completed:success:502" > "$WORK/gh/checks-aaaaaaa.2"
runs "$A" "Test:in_progress::700" > "$WORK/gh/runs-aaaaaaa.1"
runs "$A" "Test:completed:failure:700" > "$WORK/gh/runs-aaaaaaa.2"
printf '%s\n' "$JOBLOG" > "$WORK/gh/log-501.1"
if run 1 --pr 12 "${FAST[@]}" && has "all 3 checks finished, 2 failed" \
  && has "FAILED: build (failure) https://github.com/o/r/actions/runs/700/job/501" \
  && has "| BUILD FAILED in 1m 11s" && has "| ##[error]Process completed" && ! has "after-the-error-line" \
  && ! has "2026-12-19T" && has "RATE-LIMITED: Maven Central answered 429" && has "gh run rerun 700 --failed -R o/r" \
  && ! has "FAILED: unit" && ! has "FAILED: workflow run Test"; then
  ok "pending, then failed: exit 1, failed job's name, URL, log tail up to ##[error], Maven Central 429 flagged"
else bad "pending, then failed"; fi

fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
printf 'compiling\nerror: cannot find symbol\n##[error]Process completed with exit code 1.\n' > "$WORK/gh/log-501.1"
if run 1 --sha "$A" "${FAST[@]}" && has "error: cannot find symbol" && ! has "RATE-LIMITED"; then
  ok "a failure without a 429 isn't flagged as rate-limited"
else bad "a failure without a 429"; fi

fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
seq 1 100 | sed 's/^/line /' > "$WORK/gh/log-501.1"
if run 1 --sha "$A" "${FAST[@]}" --log-lines 5 && has "| line 100" && has "| line 96" && ! has "| line 95"; then
  ok "a log without ##[error]: its last --log-lines lines"
else bad "a log without ##[error]"; fi

fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
echo "gh: Not Found (HTTP 404)" > "$WORK/gh/log-501.1.err"
if run 1 --sha "$A" "${FAST[@]}" && has "FAILED: build" && has "(no log: gh: Not Found (HTTP 404))"; then
  ok "a log that can't be fetched still reports the failure (exit 1, not 3)"
else bad "a log that can't be fetched"; fi

fresh; runs "$A" "Publish:completed:startup_failure:701" > "$WORK/gh/runs-aaaaaaa.1"
if run 1 --sha "$A" "${FAST[@]}" && has "FAILED: workflow run Publish (startup_failure) https://github.com/o/r/actions/runs/701"; then
  ok "a failed workflow run without a failed job (startup failure) is reported"
else bad "a failed run without failed jobs"; fi

fresh; checks "$A" "build:completed:cancelled:501" > "$WORK/gh/checks-aaaaaaa.1"
printf '##[error]The operation was canceled.\n' > "$WORK/gh/log-501.1"
if run 1 --sha "$A" "${FAST[@]}" && has "FAILED: build (cancelled)"; then ok "cancelled counts as failed"
else bad "cancelled"; fi

fresh; echo '{"state":"pending","total_count":1,"statuses":[{"context":"ext/ci","state":"pending","target_url":"https://ci.example/1"}]}' > "$WORK/gh/status-aaaaaaa.1"
echo '{"state":"failure","total_count":1,"statuses":[{"context":"ext/ci","state":"failure","target_url":"https://ci.example/1"}]}' > "$WORK/gh/status-aaaaaaa.2"
if run 1 --sha "$A" "${FAST[@]}" && has "0/1 finished" && has "FAILED: ext/ci (failure) https://ci.example/1"; then
  ok "commit statuses (not GitHub Actions) are waited for and reported too"
else bad "commit statuses"; fi

# --- never finishing: the deadline ---------------------------------------------------------------------------------
fresh; checks "$A" "build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"
runs "$A" "Test:in_progress::700" > "$WORK/gh/runs-aaaaaaa.1"
if run 2 --sha "$A" "${FAST[@]}" --timeout 3 && has "timed out after 3s" && has "still running: Test, build" && [ "$TOOK" -le 8 ]; then
  ok "never finishing: exit 2 at --timeout (${TOOK}s for --timeout 3)"
else bad "never finishing (took ${TOOK:-?}s)"; fi

# The same, with the race forced (#397): every check-runs call after the first hangs, so the poll that straddles the
# deadline is the one cut off.
fresh; checks "$A" "build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"; : > "$WORK/gh/checks-aaaaaaa.2.hang"
runs "$A" "Test:in_progress::700" > "$WORK/gh/runs-aaaaaaa.1"
if CT=30 run 2 --sha "$A" "${FAST[@]}" --timeout 3 && has "timed out after 3s" && has "still running: Test, build" \
  && has "check-runs?filter=latest&per_page=100 was cut off at the deadline" && [ "$TOOK" -le 5 ]; then
  ok "never finishing, last poll cut off at the deadline: exit 2, still says what was running (${TOOK}s)"
else bad "never finishing, poll cut off (took ${TOOK:-?}s)"; fi

fresh; checks "$A" "build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"
if run 2 --sha "$A" -R o/r --timeout 2 && [ "$TOOK" -le 6 ]; then
  ok "the deadline cuts the poll interval short (default 30s interval, --timeout 2: ${TOOK}s)"
else bad "deadline vs interval (took ${TOOK:-?}s)"; fi

# --- right after a push: nothing yet, then checks ------------------------------------------------------------------
fresh; checks "$A" "build:completed:success:501" > "$WORK/gh/checks-aaaaaaa.3"
runs "$A" "Test:completed:success:700" > "$WORK/gh/runs-aaaaaaa.3"
if run 0 --sha "$A" "${FAST[@]}" --grace 10 && has "no checks yet" && has "all 2 checks finished, all green"; then
  ok "checks that appear a few polls after the push are waited for (grace)"
else bad "late checks within grace"; fi

fresh
if run 2 --sha "$A" "${FAST[@]}" --grace 2 && has "no check or workflow run appeared within 2s" && [ "$TOOK" -le 6 ]; then
  ok "no checks at all: exit 2 after --grace, not a green 0 (${TOOK}s)"
else bad "no checks within grace"; fi

fresh; printf '{"number":12,"state":"open","mergeable_state":"dirty","head":{"sha":"%s"}}\n' "$A" > "$WORK/gh/pull.1"
if run 2 --pr 12 "${FAST[@]}" --grace 1 && has "conflicts with its base branch: GitHub runs no pull_request workflows"; then
  ok "no checks on a PR that conflicts with its base: says so (seen on PR #368's first push)"
else bad "conflicting PR"; fi
fresh; pull "$A" > "$WORK/gh/pull.1"
if run 2 --pr 12 "${FAST[@]}" --grace 1 && ! has "conflicts with its base"; then ok "a PR without conflicts doesn't get that hint"
else bad "no conflict hint"; fi

# --- stale SHAs: an older commit's runs never count ----------------------------------------------------------------
fresh; pull "$A" > "$WORK/gh/pull.1"
checks "$A" "build:completed:success:501" "build:in_progress::401:$OLD" > "$WORK/gh/checks-aaaaaaa.1"
runs "$A" "Test:completed:success:700" "Test:in_progress::600:$OLD" > "$WORK/gh/runs-aaaaaaa.1"
checks "$OLD" "build:in_progress::401" > "$WORK/gh/checks-0100000.1"
if run 0 --pr 12 "${FAST[@]}" --timeout 10 && has "all 2 checks finished, all green" && ! called "$OLD"; then
  ok "an older commit's runs in GitHub's answer are ignored; only the head SHA is queried"
else bad "stale-SHA runs"; fi

fresh; pull "$A" > "$WORK/gh/pull.1"; pull "$B" > "$WORK/gh/pull.3"
checks "$A" "build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"
checks "$B" "build:completed:success:511" > "$WORK/gh/checks-bbbbbbb.1"
runs "$B" "Test:completed:success:710" > "$WORK/gh/runs-bbbbbbb.1"
if run 0 --pr 12 "${FAST[@]}" --timeout 20 && has "head moved from aaaaaaa to bbbbbbb" && has "PR #12 (bbbbbbb): all 2 checks finished, all green"; then
  ok "a push during the wait moves it to the new head"
else bad "PR head moves"; fi

# The new head's first poll cut off at the deadline: no stale list from the old head (#397 review).
fresh; pull "$A" > "$WORK/gh/pull.1"; pull "$B" > "$WORK/gh/pull.3"
checks "$A" "old-build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"
runs "$A" "Test:in_progress::700" > "$WORK/gh/runs-aaaaaaa.1"; : > "$WORK/gh/checks-bbbbbbb.1.hang"
if CT=30 run 2 --pr 12 "${FAST[@]}" --timeout 5 && has "head moved from aaaaaaa to bbbbbbb" \
  && has "PR #12 (bbbbbbb): timed out after 5s: gh api repos/o/r/commits/$B/check-runs?filter=latest&per_page=100 was cut off" \
  && ! has "still running: Test, old-build:" && [ "$TOOK" -le 7 ]; then
  ok "the head moves, then the new head's first poll is cut off: reports the new head, not the old one's checks (${TOOK}s)"
else bad "head moves, then cut off (took ${TOOK:-?}s)"; fi

# --- API errors ----------------------------------------------------------------------------------------------------
fresh; echo "gh: Server Error (HTTP 502)" > "$WORK/gh/runs-aaaaaaa.1.err"
runs "$A" "Test:completed:success:700" > "$WORK/gh/runs-aaaaaaa.2"
if run 0 --sha "$A" "${FAST[@]}" && has "failed (try 1 of 3): gh: Server Error (HTTP 502); trying again" && has "all green"; then
  ok "a 502 is retried, then the wait goes on"
else bad "transient 502"; fi

fresh; echo 'error connecting to api.github.com' > "$WORK/gh/runs-aaaaaaa.1.err"
if RD=1 run 3 --sha "$A" "${FAST[@]}" && has "failed after 3 tries: error connecting to api.github.com" \
  && [ "$(cat "$WORK/gh/count.runs-aaaaaaa")" = 3 ] && [ "$TOOK" -le 8 ]; then
  ok "a network error that doesn't clear: exit 3 after 3 tries with backoff (1s, 2s: ${TOOK}s)"
else bad "persistent network error"; fi

fresh; echo 'gh: API rate limit exceeded (HTTP 403)' > "$WORK/gh/runs-aaaaaaa.1.err"
runs "$A" "Test:completed:success:700" > "$WORK/gh/runs-aaaaaaa.2"
if run 0 --sha "$A" "${FAST[@]}" && has "rate limit exceeded (HTTP 403); trying again"; then ok "a 403 rate limit is retried"
else bad "403 rate limit"; fi

fresh
if run 3 --pr 99 "${FAST[@]}" && has "pulls/99 failed: gh: Not Found (HTTP 404)" && [ "$(cat "$WORK/gh/count.pull")" = 1 ]; then
  ok "a 404 (no such PR) fails at once with exit 3, no retries"
else bad "404"; fi

fresh; : > "$WORK/gh/runs-aaaaaaa.1.hang"
if CT=1 RT=2 run 3 --sha "$A" "${FAST[@]}" && has "failed after 2 tries" && [ "$TOOK" -le 8 ]; then
  ok "a gh call that hangs is cut off (CI_WAIT_CALL_TIMEOUT) and counts as a failed try (${TOOK}s)"
else bad "hanging gh (took ${TOOK:-?}s)"; fi

fresh; echo '<html>Unicorn!</html>' > "$WORK/gh/runs-aaaaaaa.1"
if run 3 --sha "$A" "${FAST[@]}" && has "wasn't the JSON expected"; then ok "an answer that isn't JSON: exit 3"
else bad "non-JSON answer"; fi

# --- the deadline bounds every call (#368 review) -----------------------------------------------------------------
fresh; checks "$A" "build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"
runs "$A" "Test:in_progress::700" > "$WORK/gh/runs-aaaaaaa.1"; : > "$WORK/gh/runs-aaaaaaa.2.hang"
if CT=30 run 2 --sha "$A" "${FAST[@]}" --timeout 3 && has "timed out after 3s with 0/2 finished, 0 failed; still running: Test, build" \
  && has "actions/runs?head_sha=$A&per_page=100 was cut off at the deadline" && [ "$TOOK" -le 5 ]; then
  ok "a call that hangs near the deadline is capped by the time left, not CI_WAIT_CALL_TIMEOUT: exit 2 (${TOOK}s for --timeout 3)"
else bad "call capped by the time left (took ${TOOK:-?}s)"; fi

fresh; : > "$WORK/gh/pull.1.hang"
if CT=30 run 2 --pr 12 "${FAST[@]}" --timeout 2 && has "pulls/12 was cut off at the deadline" && ! has "failed after" \
  && [ "$TOOK" -le 4 ]; then
  ok "a call the deadline cuts short exits 2 (timed out), not 3 (${TOOK}s)"
else bad "deadline-cut call exit code (took ${TOOK:-?}s)"; fi

fresh; checks "$A" "a:completed:failure:501" "b:completed:failure:502" "c:completed:failure:503" \
  "d:completed:failure:504" "e:completed:failure:505" > "$WORK/gh/checks-aaaaaaa.1"
for j in 501 502 503 504 505; do : > "$WORK/gh/log-$j.1.hang"; done
if CT=30 run 1 --sha "$A" "${FAST[@]}" --timeout 4 && has "FAILED: e (failure)" \
  && [ "$(grep -c 'log cut off at the --timeout deadline\|log skipped: the --timeout deadline has passed' "$WORK/out")" = 5 ] \
  && has "log skipped" && [ "$TOOK" -le 6 ]; then
  ok "five failed jobs whose logs hang: still exit 1 within --timeout (logs cut, then skipped; ${TOOK}s for --timeout 4)"
else bad "hanging log fetches (took ${TOOK:-?}s)"; fi

fresh; checks "$A" "build:in_progress::501" > "$WORK/gh/checks-aaaaaaa.1"; : > "$WORK/gh/runs-aaaaaaa.1.hangterm"
if CT=1 RT=1 run 3 --sha "$A" "${FAST[@]}" && [ "$TOOK" -le 8 ]; then
  ok "a gh that ignores SIGTERM is killed (timeout -k): ${TOOK}s for a 1s call cap"
else bad "TERM-ignoring gh (took ${TOOK:-?}s)"; fi

fresh; : > "$WORK/gh/repo.1.hang"
mv "$WORK/bin/gh" "$WORK/bin/gh.real"
cat > "$WORK/bin/gh" <<'HANG'
#!/usr/bin/env bash
if [ "$1 $2" = "repo view" ]; then echo "repo view" >> "$FAKE_GH/calls"; exec sleep 30; fi
exec "$(dirname "$0")/gh.real" "$@"
HANG
chmod +x "$WORK/bin/gh"
if CT=30 run 2 --sha "$A" --interval 1 --timeout 2 && has "gh repo view was cut off at the deadline" && [ "$TOOK" -le 4 ]; then
  ok "gh repo view (no -R) is bounded by the deadline too (${TOOK}s)"
else bad "unbounded gh repo view (took ${TOOK:-?}s)"; fi
mv "$WORK/bin/gh.real" "$WORK/bin/gh"

# --- the 429 flag only when a 429 caused the last failure ----------------------------------------------------------
fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
cat > "$WORK/gh/log-501.1" <<'LOG'
Could not GET 'https://repo.maven.apache.org/maven2/org/ow2/asm/asm/9.8/asm-9.8.pom'. Received status code 429 from server: Too Many Requests
BUILD FAILED in 1m 2s
##[warning]Maven Central rate-limited this runner; trying again in 120s
> Task :gradle-plugin:compileJava FAILED
error: cannot find symbol
BUILD FAILED in 40s
##[error]Process completed with exit code 1.
LOG
if run 1 --sha "$A" "${FAST[@]}" && has "error: cannot find symbol" && ! has "RATE-LIMITED"; then
  ok "a 429 that gradlew-429.sh retried, then a real compile error: not flagged as rate-limited"
else bad "429 then real error"; fi

fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
{ echo "Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429 from server"
  seq 1 10 | sed 's/^/test output /'; echo "1 test failed"; echo "##[error]Process completed with exit code 1."; } > "$WORK/gh/log-501.1"
if run 1 --sha "$A" "${FAST[@]}" --log-lines 3 && has "1 test failed" && ! has "RATE-LIMITED"; then
  ok "a 429 above the printed window isn't the cause: not flagged"
else bad "429 outside the window"; fi

fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
printf '%s\n' "##[group]Run ./gradlew build" "Received status code 429 from server: Too Many Requests" "BUILD SUCCESSFUL" \
  "##[group]Run npm test" "1 test failed" "##[error]Process completed with exit code 1." > "$WORK/gh/log-501.1"
if run 1 --sha "$A" "${FAST[@]}" && has "1 test failed" && ! has "RATE-LIMITED"; then
  ok "a 429 in an earlier step isn't the cause: not flagged"
else bad "429 in an earlier step"; fi

fresh; checks "$A" "build:completed:failure:501" > "$WORK/gh/checks-aaaaaaa.1"
{ echo "* What went wrong:"; echo "Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429 from server"
  seq 1 10 | sed 's/^/* Try: /'; echo "BUILD FAILED in 1m"; echo "##[error]Process completed with exit code 1."; } > "$WORK/gh/log-501.1"
if run 1 --sha "$A" "${FAST[@]}" --log-lines 3 && has "RATE-LIMITED"; then
  ok "a 429 in Gradle's last \"What went wrong\" block is flagged even above the printed window"
else bad "429 as Gradle's failure cause"; fi

# --- --run and --sha -----------------------------------------------------------------------------------------------
fresh; echo '{"id":700,"name":"Test","status":"in_progress","conclusion":null,"html_url":"https://github.com/o/r/actions/runs/700"}' > "$WORK/gh/run.1"
echo '{"id":700,"name":"Test","status":"completed","conclusion":"failure","html_url":"https://github.com/o/r/actions/runs/700"}' > "$WORK/gh/run.2"
echo '{"total_count":2,"jobs":[{"id":501,"run_id":700,"name":"build","status":"completed","conclusion":"failure","html_url":"https://github.com/o/r/actions/runs/700/job/501"},{"id":502,"run_id":700,"name":"unit","status":"completed","conclusion":"success","html_url":"https://github.com/o/r/actions/runs/700/job/502"}]}' > "$WORK/gh/jobs.1"
printf '%s\n' "$JOBLOG" > "$WORK/gh/log-501.1"
if run 1 --run 700 "${FAST[@]}" && has "run 700: all 3 checks finished, 2 failed" && has "FAILED: build (failure)" \
  && has "RATE-LIMITED" && ! has "FAILED: workflow run" && called "actions/runs/700/jobs?filter=latest"; then
  ok "--run: waits for the run, then reports its failed jobs with logs"
else bad "--run failure"; fi

fresh; echo '{"id":700,"name":"Test","status":"completed","conclusion":"success","html_url":"https://github.com/o/r/actions/runs/700"}' > "$WORK/gh/run.1"
echo '{"total_count":1,"jobs":[{"id":502,"run_id":700,"name":"unit","status":"completed","conclusion":"success","html_url":"u"}]}' > "$WORK/gh/jobs.1"
if run 0 --run 700 "${FAST[@]}" && has "all green"; then ok "--run: a green run exits 0"; else bad "--run green"; fi

fresh; printf '{"sha":"%s"}\n' "$A" > "$WORK/gh/commit.1"
checks "$A" "build:completed:success:501" > "$WORK/gh/checks-aaaaaaa.1"
if run 0 --sha AAAAAAA1 "${FAST[@]}" && called "repos/o/r/commits/aaaaaaa1" && called "check-runs" && called "head_sha=$A"; then
  ok "--sha with a short SHA: resolved to the full one first"
else bad "short SHA"; fi

fresh; checks "$A" "build:completed:success:501" > "$WORK/gh/checks-aaaaaaa.1"
if run 0 --sha "$A" --interval 1 && called "repo view"; then ok "without -R, the repository comes from gh repo view"
else bad "repo from gh repo view"; fi

# --- usage: exit 64, no gh call ------------------------------------------------------------------------------------
usage_case() { # <message> <args...>
  local msg=$1; shift; fresh
  if run 64 "$@" && has "$msg" && [ ! -s "$WORK/gh/calls" ]; then ok "usage: ${*:-(no arguments)} → 64"
  else bad "usage: $*"; fi
}
usage_case "give one of --pr N" -R o/r
usage_case "exactly one of" --pr 1 --sha "$A" -R o/r
usage_case "--pr needs a number" --pr 12abc -R o/r
usage_case "--sha needs 7 to 40 hex" --sha 'abc;rm' -R o/r
usage_case "--timeout needs whole seconds" --pr 1 --timeout 0 -R o/r
usage_case "--timeout needs whole seconds" --pr 1 --timeout 5m -R o/r
usage_case "--interval needs" --pr 1 --interval 0 -R o/r
usage_case "-R needs owner/repo" --pr 1 -R 'o/r/../x'
usage_case "unknown argument" --pr 1 --watch -R o/r
usage_case "--pr needs a value" --pr

echo
echo "$PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
