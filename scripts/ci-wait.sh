#!/usr/bin/env bash
# ci-wait.sh: waits, with a deadline, until every check of a PR's head commit (or of one workflow run, or of one
# commit) has finished, then says how it went (#367). The one way agents wait for CI (runbook #319): hand-written
# `until gh pr checks …` loops hung for hours, because this machine's gh 2.45 has no `gh pr checks --json` and
# `gh pr checks` exits non-zero whenever a check failed.
#
#   scripts/ci-wait.sh (--pr N | --run ID | --sha SHA) [--timeout SECONDS] [-R owner/repo]
#                      [--interval SECONDS] [--grace SECONDS] [--log-lines N]
#
# Only `gh api` (REST) and `gh repo view`, so any gh from 2.45 on works:
#   --pr N     the PR's head SHA (re-read on every poll: a push moves the wait to the new head), then as --sha.
#   --sha SHA  that commit's check runs (latest attempt), its workflow runs and its commit statuses, each filtered to
#              exactly that SHA, so an older commit's runs never count.
#   --run ID   that workflow run and its jobs.
# Right after a push nothing may exist yet: the script waits up to --grace seconds (default 180) for a first check.
#
# Exit codes: 0 every check finished green (success, skipped and neutral count as green); 1 finished with failures,
# each failed job printed with its URL and the end of its log, and a Maven Central 429 flagged "rate-limited, rerun
# once" only when the 429 caused the job's last failure; 2 the deadline passed (--timeout, default 2700 s = 45 min,
# including a gh call the deadline cut short) or no check appeared within --grace; 3 a gh/API error that retries
# didn't cure (network errors and 5xx retried with backoff, bounded by the deadline; 4xx at once); 64 usage.
#
# The whole run ends within --timeout plus 10 s: every gh call is capped by the time left (and by
# CI_WAIT_CALL_TIMEOUT), killed 5 s after its cap if it ignores SIGTERM, and none starts after the deadline. Failed
# jobs' logs are fetched only in the time left; once the deadline has passed they are skipped, and the report says so.
#
# Knobs for tests: CI_WAIT_RETRIES (tries per call, default 4), CI_WAIT_RETRY_DELAY (first backoff in seconds,
# doubling, default 5), CI_WAIT_CALL_TIMEOUT (seconds per gh call, default 60). Tested in test/ci-wait.test.sh.
set -uo pipefail

usage() {
  sed -n '7,8p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
  echo "Exit: 0 green, 1 failures, 2 timed out, 3 gh/API error, 64 usage. See the header of ${BASH_SOURCE[0]##*/}."
}
bad_usage() { echo "ci-wait: $1" >&2; usage >&2; exit 64; }

MODE='' TARGET='' REPO=${GH_REPO:-} TIMEOUT=2700 INTERVAL=30 GRACE=180 LOG_LINES=40
need_value() { [ $# -ge 2 ] && [ -n "$2" ] || bad_usage "$1 needs a value"; }
set_mode() { [ -z "$MODE" ] || bad_usage "give exactly one of --pr, --run, --sha"; MODE=$1 TARGET=$2; }
while [ $# -gt 0 ]; do
  case $1 in
    --pr) need_value "$@"; set_mode pr "$2"; shift 2 ;;
    --run) need_value "$@"; set_mode run "$2"; shift 2 ;;
    --sha) need_value "$@"; set_mode sha "$2"; shift 2 ;;
    --timeout) need_value "$@"; TIMEOUT=$2; shift 2 ;;
    --interval) need_value "$@"; INTERVAL=$2; shift 2 ;;
    --grace) need_value "$@"; GRACE=$2; shift 2 ;;
    --log-lines) need_value "$@"; LOG_LINES=$2; shift 2 ;;
    -R|--repo) need_value "$@"; REPO=$2; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) bad_usage "unknown argument: $1" ;;
  esac
done
[ -n "$MODE" ] || bad_usage "give one of --pr N, --run ID, --sha SHA"
case $MODE in
  pr|run) [[ $TARGET =~ ^[1-9][0-9]{0,19}$ ]] || bad_usage "--$MODE needs a number, not '$TARGET'" ;;
  sha) [[ $TARGET =~ ^[0-9a-fA-F]{7,40}$ ]] || bad_usage "--sha needs 7 to 40 hex digits, not '$TARGET'" ;;
esac
[[ $TIMEOUT =~ ^[1-9][0-9]{0,6}$ ]] || bad_usage "--timeout needs whole seconds (1 or more), not '$TIMEOUT'"
[[ $INTERVAL =~ ^[1-9][0-9]{0,5}$ ]] || bad_usage "--interval needs whole seconds (1 or more), not '$INTERVAL'"
[[ $GRACE =~ ^[0-9]{1,6}$ ]] || bad_usage "--grace needs whole seconds, not '$GRACE'"
[[ $LOG_LINES =~ ^[1-9][0-9]{0,4}$ ]] || bad_usage "--log-lines needs a number, not '$LOG_LINES'"
RETRIES=${CI_WAIT_RETRIES:-4} RETRY_DELAY=${CI_WAIT_RETRY_DELAY:-5} CALL_TIMEOUT=${CI_WAIT_CALL_TIMEOUT:-60}
[[ $RETRIES =~ ^[1-9][0-9]?$ && $RETRY_DELAY =~ ^[0-9]{1,4}$ && $CALL_TIMEOUT =~ ^[1-9][0-9]{0,4}$ ]] \
  || bad_usage "CI_WAIT_RETRIES, CI_WAIT_RETRY_DELAY and CI_WAIT_CALL_TIMEOUT must be whole numbers"
KILL_AFTER=5   # seconds a gh call that ignores SIGTERM gets before SIGKILL
for tool in gh jq timeout; do
  command -v "$tool" > /dev/null || { echo "ci-wait: needs $tool on PATH" >&2; exit 3; }
done

START=$(date +%s)
DEADLINE=$((START + TIMEOUT))
WORK=$(mktemp -d "${TMPDIR:-/tmp}/ci-wait.XXXXXX") || exit 3
trap 'rm -rf "$WORK"' EXIT
log() { echo "[ci-wait +$(( $(date +%s) - START ))s] $*"; }
WHAT="--$MODE $TARGET" STATE='' RUNNING=''
# A deadline that cuts a poll short reports the last full poll, as the normal timeout does (#397).
timed_out() { log "$WHAT: timed out after ${TIMEOUT}s${STATE:+ with $STATE; still running: ${RUNNING:-none}}: $1"; exit 2; }

# gh_capped <out> <err> <gh args...>: gh, capped by CI_WAIT_CALL_TIMEOUT and by the time left (SIGKILL KILL_AFTER s
# after the cap). Never starts after the deadline (returns 124). CUT=1 when the deadline, not the per-call cap, set it.
gh_capped() {
  local out=$1 err=$2 left
  shift 2
  left=$((DEADLINE - $(date +%s))) CUT=0 CALL=$CALL_TIMEOUT
  if [ "$left" -le 0 ]; then CUT=1; echo "the deadline had passed" > "$err"; return 124; fi
  if [ "$left" -lt "$CALL" ]; then CALL=$left CUT=1; fi
  timeout -k "$KILL_AFTER" "$CALL" gh "$@" > "$out" 2> "$err"
}
deadline_cut() { [ "$CUT" = 1 ] && { [ "$1" = 124 ] || [ "$1" = 137 ]; }; }

if [ -z "$REPO" ]; then
  rc=0; gh_capped "$WORK/repo" "$WORK/err" repo view --json nameWithOwner --jq .nameWithOwner || rc=$?
  deadline_cut "$rc" && timed_out "gh repo view was cut off at the deadline"
  REPO=$(cat "$WORK/repo")
  [ "$rc" = 0 ] && [ -n "$REPO" ] || bad_usage "can't tell the repository from this directory; pass -R owner/repo"
fi
[[ $REPO =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || bad_usage "-R needs owner/repo, not '$REPO'"

# api <out file> <endpoint> [gh api args...]: the response in <out file>; exit 2 when the deadline cuts it short,
# exit 3 on an API error. A 4xx other than 403/429 (rate limits) fails at once; anything else is tried
# CI_WAIT_RETRIES times with doubling backoff, never past the deadline.
api() {
  local out=$1 endpoint=$2 try=1 delay=$RETRY_DELAY left rc why
  shift 2
  while :; do
    rc=0; gh_capped "$out" "$WORK/err" api "$endpoint" "$@" || rc=$?
    [ "$rc" = 0 ] && return 0
    deadline_cut "$rc" && timed_out "gh api $endpoint was cut off at the deadline"
    why=$(grep -v '^[[:space:]]*$' "$WORK/err" | tail -1)
    [ -n "$why" ] || why="gh api exited $rc (124/137: cut off after ${CALL}s)"
    if grep -Eq 'HTTP 4[0-9][0-9]' "$WORK/err" && ! grep -Eq 'HTTP (403|429)' "$WORK/err"; then
      echo "ci-wait: gh api $endpoint failed: $why" >&2; exit 3
    fi
    if [ "$try" -ge "$RETRIES" ]; then
      echo "ci-wait: gh api $endpoint failed after $try tries: $why" >&2; exit 3
    fi
    left=$((DEADLINE - $(date +%s)))
    if [ "$left" -le "$delay" ]; then
      timed_out "no time left to retry gh api $endpoint after: $why"
    fi
    echo "ci-wait: gh api $endpoint failed (try $try of $RETRIES): $why; trying again in ${delay}s" >&2
    sleep "$delay"; try=$((try + 1)); delay=$((delay * 2))
  done
}

# Full SHA for a short one (the runs filter needs all 40 digits).
if [ "$MODE" = sha ]; then
  TARGET=$(echo "$TARGET" | tr 'A-F' 'a-f')
  if [ ${#TARGET} -lt 40 ]; then
    api "$WORK/commit.json" "repos/$REPO/commits/$TARGET"
    TARGET=$(jq -r '.sha // empty' "$WORK/commit.json")
    [[ $TARGET =~ ^[0-9a-f]{40}$ ]] || { echo "ci-wait: no commit for that SHA in $REPO" >&2; exit 3; }
  fi
fi

# One line per check in $WORK/items.tsv, fields split by \x1f (a tab would merge empty fields in `read`):
#   kind  name  done(true/false)  conclusion  url  job id (Actions check runs)  run id
REC='def rec: map(tostring | gsub("[\n\r\u001f]"; " ")) | join("\u001f");'
FS=$'\x1f'

# collect_sha <sha>: the commit's workflow runs, check runs (latest attempts) and statuses, that SHA's only.
collect_sha() {
  local sha=$1
  api "$WORK/runs.json" "repos/$REPO/actions/runs?head_sha=$sha&per_page=100"
  api "$WORK/checks.json" "repos/$REPO/commits/$sha/check-runs?filter=latest&per_page=100" --paginate
  api "$WORK/status.json" "repos/$REPO/commits/$sha/status"
  jq -rn --arg sha "$sha" \
    --slurpfile runs "$WORK/runs.json" --slurpfile checks "$WORK/checks.json" --slurpfile status "$WORK/status.json" "$REC"'
    def runid: (. // "") | (capture("/actions/runs/(?<r>[0-9]+)") | .r) // "";
    ( [$runs[].workflow_runs[]? | select(.head_sha == $sha)
        | ["run", .name, (.status == "completed"), (.conclusion // ""), .html_url, "", (.id | tostring)]]
    + [$checks[].check_runs[]? | select(.head_sha == $sha)
        | ["check", .name, (.status == "completed"), (.conclusion // ""), (.html_url // .details_url // ""),
           (if .app.slug == "github-actions" then (.id | tostring) else "" end), (.details_url | runid)]]
    + [$status[].statuses[]?
        | ["status", .context, (.state != "pending"), .state, (.target_url // ""), "", ""]] )
    | .[] | rec' > "$WORK/items.tsv" \
    || { echo "ci-wait: GitHub's answer for $sha wasn't the JSON expected" >&2; exit 3; }
}

# collect_run <id>: the run itself, then its jobs once it has finished (same TSV shape).
collect_run() {
  api "$WORK/run.json" "repos/$REPO/actions/runs/$1"
  jq -r "$REC"'["run", .name, (.status == "completed"), (.conclusion // ""), .html_url, "", (.id | tostring)]
    | rec' "$WORK/run.json" > "$WORK/items.tsv" \
    || { echo "ci-wait: GitHub's answer for run $1 wasn't the JSON expected" >&2; exit 3; }
  if [ "$(cut -d"$FS" -f3 "$WORK/items.tsv")" = true ]; then
    api "$WORK/jobs.json" "repos/$REPO/actions/runs/$1/jobs?filter=latest&per_page=100" --paginate
    jq -rn --slurpfile jobs "$WORK/jobs.json" "$REC"'$jobs[].jobs[]?
      | ["check", .name, (.status == "completed"), (.conclusion // ""), .html_url, (.id | tostring), (.run_id | tostring)]
      | rec' >> "$WORK/items.tsv" \
      || { echo "ci-wait: GitHub's answer for run $1's jobs wasn't the JSON expected" >&2; exit 3; }
  fi
}

green() { case $1 in success|skipped|neutral) return 0 ;; *) return 1 ;; esac; }

# The end of a failed job's log: the lines up to its last ##[error] (after it come only post-job steps), else the
# last ones. Flagged as rate-limited only when a Maven Central 429 caused that last failure: a 429 line inside the
# printed window or in Gradle's last "What went wrong" block, after the failing step's start and after
# gradlew-429.sh's last "trying again" (a 429 that was retried, followed by a real error, is not the cause). Fetched only in the time left before the deadline.
show_log() {
  local job=$1 run=$2 n from cut wrong rc=0
  gh_capped "$WORK/job.log" "$WORK/err" api "repos/$REPO/actions/jobs/$job/logs" || rc=$?
  if [ "$rc" != 0 ]; then
    if [ "$CUT" = 1 ] && grep -qx 'the deadline had passed' "$WORK/err"; then
      echo "    (log skipped: the --timeout deadline has passed; open the URL above)"
    elif deadline_cut "$rc"; then echo "    (log cut off at the --timeout deadline; open the URL above)"
    else echo "    (no log: $(tail -1 "$WORK/err"))"; fi
    return
  fi
  sed -i 's/^[0-9]\{4\}-[0-9][0-9]-[0-9][0-9]T[0-9:.]*Z //' "$WORK/job.log"
  n=$(grep -n '^##\[error\]' "$WORK/job.log" | tail -1 | cut -d: -f1)
  [ -n "$n" ] || n=$(wc -l < "$WORK/job.log")
  echo "    --- log, last $LOG_LINES lines up to line $n ---"
  head -n "$n" "$WORK/job.log" | tail -n "$LOG_LINES" | sed 's/^/    | /'
  from=$(( n > LOG_LINES ? n - LOG_LINES + 1 : 1 ))
  cut=$(head -n "$n" "$WORK/job.log" | grep -n -E '^##\[group\]Run |rate-limited this runner; trying again' | tail -1 | cut -d: -f1)
  cut=${cut:-0}
  # Gradle's last "What went wrong" block counts too, even when it starts above the printed window.
  wrong=$(head -n "$n" "$WORK/job.log" | grep -n '^\* What went wrong:' | tail -1 | cut -d: -f1)
  [ -n "$wrong" ] && [ "$wrong" -lt "$from" ] && from=$wrong   # then cut below still applies
  [ "$cut" -ge "$from" ] && from=$((cut + 1))
  if sed -n "${from},${n}p" "$WORK/job.log" | grep -i '429' | grep -Eqi 'maven|sonatype|Received status code 429'; then
    echo "    RATE-LIMITED: Maven Central answered 429 (Too Many Requests). Not this change's fault: rerun once"
    echo "    (gh run rerun ${run:-<run id>} --failed -R $REPO); if it fails the same way again, it's real."
  fi
}

report_failures() {
  local kind name done concl url job run shown_runs=' '
  while IFS=$FS read -r kind name done concl url job run; do
    [ "$kind" = run ] && continue
    green "$concl" && continue
    echo "FAILED: $name ($concl) $url"
    [ -n "$run" ] && shown_runs+="$run "
    if [ -n "$job" ]; then show_log "$job" "$run"; fi
  done < "$WORK/items.tsv"
  # A failed run none of whose jobs failed (a startup failure, a cancelled run): print the run itself.
  while IFS=$FS read -r kind name done concl url job run; do
    [ "$kind" = run ] || continue
    green "$concl" && continue
    case $shown_runs in *" $run "*) continue ;; esac
    echo "FAILED: workflow run $name ($concl) $url"
  done < "$WORK/items.tsv"
}

SHA='' SHA_SINCE=$START LAST='' POLLED=0 pending=''
while :; do
  if [ "$POLLED" = 1 ] && [ "$(date +%s)" -ge "$DEADLINE" ]; then
    log "$WHAT: timed out after ${TIMEOUT}s with $STATE; still running: ${pending:-none}"; exit 2
  fi
  POLLED=1
  case $MODE in
    pr)
      api "$WORK/pull.json" "repos/$REPO/pulls/$TARGET"
      head=$(jq -r '.head.sha // empty' "$WORK/pull.json")
      [[ $head =~ ^[0-9a-f]{40}$ ]] || { echo "ci-wait: PR #$TARGET has no head SHA in GitHub's answer" >&2; exit 3; }
      if [ "$head" != "$SHA" ]; then
        [ -n "$SHA" ] && log "PR #$TARGET's head moved from ${SHA:0:7} to ${head:0:7}: waiting for the new head's checks"
        [ -z "$SHA" ] && log "PR #$TARGET in $REPO, head ${head:0:7}"
        # A new head has no full poll yet: a deadline cut-off reports it, not the old head's checks (#397).
        SHA=$head SHA_SINCE=$(date +%s) LAST='' STATE='' RUNNING='' WHAT="PR #$TARGET (${head:0:7})"
      fi
      collect_sha "$SHA"; WHAT="PR #$TARGET (${SHA:0:7})" ;;
    sha) SHA=$TARGET; collect_sha "$SHA"; WHAT="commit ${SHA:0:7}" ;;
    run) collect_run "$TARGET"; WHAT="run $TARGET" ;;
  esac

  total=$(wc -l < "$WORK/items.tsv")
  done_n=$(awk -F"$FS" '$3 == "true"' "$WORK/items.tsv" | wc -l)
  failed_n=$(awk -F"$FS" '$3 == "true" && $4 != "success" && $4 != "skipped" && $4 != "neutral"' "$WORK/items.tsv" | wc -l)
  pending=$(awk -F"$FS" '$3 != "true" { print $2 }' "$WORK/items.tsv" | LC_ALL=C sort -u | head -6 | paste -sd, - | sed 's/,/, /g')
  now=$(date +%s)

  if [ "$total" -gt 0 ] && [ "$done_n" -eq "$total" ]; then
    if [ "$failed_n" -eq 0 ]; then
      log "$WHAT: all $total checks finished, all green"; exit 0
    fi
    log "$WHAT: all $total checks finished, $failed_n failed"
    report_failures
    exit 1
  fi

  state="$done_n/$total finished, $failed_n failed"; STATE=$state RUNNING=$pending
  if [ "$state" != "$LAST" ]; then
    if [ "$total" -eq 0 ]; then log "$WHAT: no checks yet (waiting up to ${GRACE}s for the first)"
    else log "$WHAT: $state; running: $pending"; fi
    LAST=$state
  fi
  if [ "$total" -eq 0 ] && [ $((now - SHA_SINCE)) -ge "$GRACE" ]; then
    log "$WHAT: no check or workflow run appeared within ${GRACE}s (--grace); is CI configured for it?"
    if [ "$MODE" = pr ] && [ "$(jq -r '.mergeable_state // empty' "$WORK/pull.json")" = dirty ]; then
      log "PR #$TARGET conflicts with its base branch: GitHub runs no pull_request workflows until it is rebased"
    fi
    exit 2
  fi
  if [ "$now" -ge "$DEADLINE" ]; then
    log "$WHAT: timed out after ${TIMEOUT}s with $state; still running: ${pending:-none}"; exit 2
  fi
  left=$((DEADLINE - now)); nap=$INTERVAL
  [ "$left" -lt "$nap" ] && nap=$left
  if [ "$total" -eq 0 ]; then g=$((SHA_SINCE + GRACE - now)); [ "$g" -gt 0 ] && [ "$g" -lt "$nap" ] && nap=$g; fi
  sleep "$nap"
done
