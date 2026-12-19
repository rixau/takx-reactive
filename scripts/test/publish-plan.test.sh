#!/usr/bin/env bash
# Tests for scripts/publish-plan.sh (#104, review round 1 of PR #131): no input can inject plan's outputs, a real run
# needs the owner as actor and triggering actor and main/release/*, so does a dry run with release-key=true (the
# release environment has no reviewer), a push to main publishes only when it changes
# version.txt (#320), and `check` refuses any plan output that doesn't match what it re-derives. Offline: Maven
# Central is a file:// fixture, the pushes' history a git fixture.
#
#   scripts/test/publish-plan.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PLAN="$REPO/scripts/publish-plan.sh"
unset GITHUB_ACTIONS GITHUB_STEP_SUMMARY IN_DRY_RUN IN_MODE IN_RELEASE_KEY IN_CENTRAL_RELEASE IN_VERSION BEFORE PLAN_GIT_DIR
V=$(tr -d '[:space:]' < "$REPO/version.txt")
SHA=1111111111111111111111111111111111111111
OTHER=2222222222222222222222222222222222222222
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
export CENTRAL_REPO_URL="file://$WORK/central-empty"
OUT="$WORK/out"

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$WORK/log" | tail -8; sed 's/^/     out| /' "$OUT" 2>/dev/null | head -8; }

# run <plan|check> VAR=value...: a dispatch by the owner on main, dry run by default, plus overrides.
run() {
  local cmd=$1; shift
  : > "$OUT"
  env EVENT=workflow_dispatch ACTOR=rixau TRIGGERING_ACTOR=rixau OWNER=rixau REF=refs/heads/main SHA=$SHA \
    GITHUB_OUTPUT="$OUT" "$@" "$PLAN" "$cmd" > "$WORK/log" 2>&1
}
# Outputs are exactly six key=token lines.
outputs_safe() {
  [ "$(wc -l < "$OUT")" -eq 6 ] && ! grep -vqE '^(dry-run|mode|commit|version|release-key|central-release)=[A-Za-z0-9._-]+$' "$OUT"
}
out() { sed -n "s/^$1=//p" "$OUT"; }
refused() { # <name> VAR=value...: plan fails and writes no output at all
  local name=$1; shift
  if run plan "$@"; then bad "$name: was accepted"; elif [ -s "$OUT" ]; then bad "$name: refused, but wrote outputs"; else ok "$name"; fi
}

echo "# injection through inputs"
NL=$'\n' CR=$'\r'
for payload in "$V${NL}dry-run=false" "$V${NL}commit=$OTHER" "$V${CR}${NL}dry-run=false" "$V%0Adry-run=false" \
               "$V%0D%0Adry-run=false" "dry-run=false" "$V=false" "::set-output name=dry-run::false" \
               "$V${NL}::set-output name=dry-run::false" "$V ${NL}" " $V" "$V<<EOF${NL}dry-run=false${NL}EOF" "0.1.0-rc.01" "\$(id)"; do
  refused "version $(printf '%q' "$payload") is refused" IN_MODE=resume-npm IN_VERSION="$payload"
done
for var in IN_DRY_RUN IN_MODE IN_RELEASE_KEY IN_CENTRAL_RELEASE; do
  for payload in "true${NL}dry-run=false" "false%0Acommit=$OTHER" "::set-output name=dry-run::false" "x=y" "True"; do
    refused "$var $(printf '%q' "$payload") is refused" "$var=$payload"
  done
done
refused "version without mode resume-npm is refused" IN_VERSION="$V"

echo "# plan"
if run plan EVENT=pull_request && outputs_safe && [ "$(out dry-run)" = true ] && [ "$(out commit)" = $SHA ]; then
  ok "a pull_request is a dry run of its own commit"; else bad "pull_request plan"; fi
if run plan EVENT=pull_request IN_DRY_RUN=false && [ "$(out dry-run)" = true ]; then
  ok "only a dispatch reads dry-run"; else bad "pull_request with IN_DRY_RUN=false"; fi
if run plan && outputs_safe && [ "$(out dry-run)" = true ] && [ "$(out version)" = "$V" ]; then
  ok "a dispatch defaults to a dry run"; else bad "default dispatch"; fi
if run plan IN_DRY_RUN=false && outputs_safe && [ "$(out dry-run)" = false ]; then
  ok "the owner's dispatch from main can be real"; else bad "owner real plan"; fi
if run plan IN_DRY_RUN=false REF=refs/heads/release/0.1.0 && [ "$(out dry-run)" = false ]; then
  ok "... and from release/*"; else bad "owner real plan on release/0.1.0"; fi
refused "a real run by another actor is refused" IN_DRY_RUN=false ACTOR=mallory
refused "a re-run started by someone else (triggering_actor) is refused" IN_DRY_RUN=false TRIGGERING_ACTOR=mallory
refused "a real run from a feature branch is refused" IN_DRY_RUN=false REF=refs/heads/loop/x
refused "a real run from a tag is refused" IN_DRY_RUN=false REF=refs/tags/v$V
refused "a real run from release/ with odd characters is refused" IN_DRY_RUN=false "REF=refs/heads/release/a${NL}b"
if run plan IN_RELEASE_KEY=true IN_DRY_RUN=false && [ "$(out release-key)" = false ]; then
  ok "release-key only applies to dry runs"; else bad "release-key on a real run"; fi
refused "a malformed github.sha is refused" SHA=abc
if run plan IN_RELEASE_KEY=true && outputs_safe && [ "$(out dry-run)" = true ] && [ "$(out release-key)" = true ]; then
  ok "the owner's dry run can ask for the release key"; else bad "owner release-key dry run"; fi
if run plan IN_RELEASE_KEY=true REF=refs/heads/release/0.3.0 && [ "$(out release-key)" = true ]; then
  ok "... also from release/*"; else bad "owner release-key dry run on release/0.3.0"; fi
# No reviewer guards the release environment any more: release-key=true reaches the real signing key.
refused "release-key by another actor is refused" IN_RELEASE_KEY=true ACTOR=mallory TRIGGERING_ACTOR=mallory
refused "release-key by another actor, re-run by the owner, is refused" IN_RELEASE_KEY=true ACTOR=mallory
refused "release-key re-run by someone else (triggering_actor) is refused" IN_RELEASE_KEY=true TRIGGERING_ACTOR=mallory
refused "release-key from a feature branch is refused" IN_RELEASE_KEY=true REF=refs/heads/loop/x

echo "# push to main: real only when version.txt changed since the push's base (#320)"
# History: A (an older version) -> B (bumps to $V) -> C (a follow-up, same version) on main; a release branch off A
# that bumps to $V, merged into A with a merge commit M (its first parent is A, the push's base).
FIX="$WORK/history"
g() { git -C "$FIX" -c user.name=t -c user.email=t@example.invalid -c commit.gpgsign=false "$@" > /dev/null 2>&1; }
git init -q -b main "$FIX"
echo 0.0.1 > "$FIX/version.txt"; g add version.txt; g commit -m A; A=$(git -C "$FIX" rev-parse HEAD)
g checkout -q -b release/x; echo "$V" > "$FIX/version.txt"; g commit -am R1
g checkout -q main; g merge --no-ff -m M release/x; M=$(git -C "$FIX" rev-parse HEAD)
g reset -q --hard "$A"; echo "$V" > "$FIX/version.txt"; g commit -am B; B=$(git -C "$FIX" rev-parse HEAD)
echo x > "$FIX/other"; g add other; g commit -m C; C=$(git -C "$FIX" rev-parse HEAD)
printf '  %s \n\n' "$V" > "$FIX/version.txt"; g commit -am D; D=$(git -C "$FIX" rev-parse HEAD)
[ -n "$A" ] && [ -n "$B" ] && [ -n "$C" ] && [ -n "$D" ] && [ -n "$M" ] && [ "$(git -C "$FIX" rev-parse "$M^1")" = "$A" ] \
  || { echo "FAIL could not build the git fixture"; exit 1; }
PUSH=(EVENT=push PLAN_GIT_DIR="$FIX")
real_push() { # <name> VAR=value...: plan is a real run of SHA
  local name=$1; shift
  if run plan "${PUSH[@]}" "$@" && outputs_safe && [ "$(out dry-run)" = false ] && [ "$(out mode)" = fresh ] \
     && [ "$(out release-key)" = false ] && [ "$(out central-release)" = automatic ]; then ok "$name"; else bad "$name"; fi
}
dry_push() { # <name> <expected log text or ''> VAR=value...: plan succeeds and is a dry run
  local name=$1 want=$2; shift 2
  if run plan "${PUSH[@]}" "$@" && outputs_safe && [ "$(out dry-run)" = true ] \
     && { [ -z "$want" ] || grep -q "$want" "$WORK/log"; }; then ok "$name"; else bad "$name"; fi
}
real_push "the owner's push to main that bumps version.txt is a real run" BEFORE=$A SHA=$B
if [ "$(out commit)" = "$B" ]; then ok "... of the pushed commit"; else bad "real push commit"; fi
real_push "... also when the bump comes with a follow-up commit (compared with the base, not HEAD~1)" BEFORE=$A SHA=$C
real_push "... and for a release branch merged with a merge commit" BEFORE=$A SHA=$M
dry_push "a push to main that doesn't change version.txt is a dry run" "" BEFORE=$B SHA=$C
dry_push "... even with dispatch inputs set" "" BEFORE=$B SHA=$C IN_DRY_RUN=false
dry_push "a push that only changes whitespace in version.txt is a dry run" "" BEFORE=$C SHA=$D
dry_push "a push to release/* that bumps version.txt is a dry run" "" BEFORE=$A SHA=$B REF=refs/heads/release/0.3.0
dry_push "a push to another branch that bumps version.txt is a dry run" "" BEFORE=$A SHA=$B REF=refs/heads/loop/x
dry_push "a pull_request that bumps version.txt is a dry run" "" BEFORE=$A SHA=$B EVENT=pull_request
dry_push "a fork pull_request that bumps version.txt is a dry run" "" BEFORE=$A SHA=$B EVENT=pull_request ACTOR=mallory TRIGGERING_ACTOR=mallory
dry_push "a push to main by someone else that bumps version.txt is a dry run" "only rixau's push publishes" BEFORE=$A SHA=$B ACTOR=mallory TRIGGERING_ACTOR=mallory
dry_push "... and so is the owner's push re-run by someone else" "only rixau's push publishes" BEFORE=$A SHA=$B TRIGGERING_ACTOR=mallory
dry_push "a push with an all-zero base is a dry run" "no base commit" BEFORE=0000000000000000000000000000000000000000 SHA=$B
dry_push "a push with no base is a dry run" "no base commit" BEFORE= SHA=$B
dry_push "a push with a malformed base is a dry run" "no base commit" "BEFORE=$A${NL}x" SHA=$B
dry_push "a push whose base can't be found is a dry run" "can't read version.txt" BEFORE=$OTHER SHA=$B

echo "# resume-npm (Central as a file:// fixture)"
CENTRAL="$WORK/central"
# Every coordinate the build publishes at its version, the Gradle plugin's marker (#268) and the JavaFX host (#311)
# included. The host was published by an earlier release, from another commit: a resume ignores it.
while read -r kind g a cv _; do
  mkdir -p "$CENTRAL/${g//.//}/$a/$cv"
  tag=$OTHER; [ "$kind" = own-jar ] && tag=4444444444444444444444444444444444444444
  printf '<project xmlns="http://maven.apache.org/POM/4.0.0"><scm><tag>%s</tag></scm></project>\n' $tag \
    > "$CENTRAL/${g//.//}/$a/$cv/$a-$cv.pom"
done < <("$REPO/scripts/publish-coords.sh")
refused "a real resume with nothing on Central is refused" IN_DRY_RUN=false IN_MODE=resume-npm
if run plan IN_MODE=resume-npm && [ "$(out commit)" = $SHA ] && grep -q "a real resume would stop" "$WORK/log"; then
  ok "a dry resume with nothing on Central warns and uses its own commit"; else bad "dry resume, empty Central"; fi
if run plan CENTRAL_REPO_URL="file://$CENTRAL" IN_DRY_RUN=false IN_MODE=resume-npm && outputs_safe && [ "$(out commit)" = $OTHER ]; then
  ok "a real resume builds the commit recorded in the POMs on Central (a host from an earlier release ignored)"; else bad "real resume plan"; fi

echo "# the JavaFX host's version (#311)"
# A copy of the scripts the plan runs, with a javafx-host/version.txt of our choosing.
HR="$WORK/host-root"; mkdir -p "$HR/scripts" "$HR/javafx-host"
cp "$REPO/scripts/publish-plan.sh" "$REPO/scripts/check-release.sh" "$REPO/scripts/publish-maven.sh" "$REPO/scripts/publish-coords.sh" "$HR/scripts/"
cp "$REPO/version.txt" "$HR/"
host_plan() { echo "$1" > "$HR/javafx-host/version.txt"; PLAN="$HR/scripts/publish-plan.sh" run plan; }
PLAN0=$PLAN
for bad_hv in "" "1.0" "1.0.0-SNAPSHOT" "01.0.0" "1.0.0${NL}dry-run=false"; do
  if PLAN="$HR/scripts/publish-plan.sh"; host_plan "$bad_hv"; then bad "javafx-host/version.txt $(printf '%q' "$bad_hv") was accepted"
  elif [ -s "$OUT" ]; then bad "javafx-host/version.txt $(printf '%q' "$bad_hv"): refused, but wrote outputs"
  else ok "javafx-host/version.txt $(printf '%q' "$bad_hv") is refused"; fi
done
PLAN="$HR/scripts/publish-plan.sh"
if host_plan 1.2.3 && outputs_safe && ! grep -q 1.2.3 "$OUT"; then ok "a canonical host version plans (and isn't an output)"; else bad "host 1.2.3"; fi
SUM="$WORK/summary"; : > "$SUM"
if GITHUB_STEP_SUMMARY="$SUM" host_plan 1.2.3 && grep -q 'JavaFX host `1.2.3`' "$SUM"; then ok "... and the run summary names it"; else bad "summary has no host version"; fi
rm -f "$HR/javafx-host/version.txt"
if run plan; then bad "a checkout without javafx-host/version.txt plans"; else ok "a checkout without javafx-host/version.txt is refused"; fi
PLAN=$PLAN0

echo "# check"
P=(PLAN_DRY_RUN=true PLAN_MODE=fresh PLAN_COMMIT=$SHA PLAN_VERSION="$V" PLAN_RELEASE_KEY=false PLAN_CENTRAL_RELEASE=automatic)
if run check "${P[@]}"; then ok "check accepts the plan it would make"; else bad "check of a good plan"; fi
check_refuses() { local name=$1; shift; if run check "$@"; then bad "$name: was accepted"; else ok "$name"; fi; }
check_refuses "check refuses dry-run=false on a dry-run dispatch" "${P[@]}" PLAN_DRY_RUN=false
check_refuses "check refuses dry-run=false on a pull_request" "${P[@]}" EVENT=pull_request PLAN_DRY_RUN=false
check_refuses "check refuses another commit" "${P[@]}" PLAN_COMMIT=$OTHER
check_refuses "check refuses another version" "${P[@]}" PLAN_VERSION=9.9.9
check_refuses "check refuses a multi-line value" "${P[@]}" "PLAN_VERSION=$V${NL}dry-run=false"
check_refuses "check refuses mode=resume-npm on a fresh run" "${P[@]}" PLAN_MODE=resume-npm
check_refuses "check refuses a missing output" "${P[@]}" PLAN_CENTRAL_RELEASE=
check_refuses "check refuses a real plan re-run by someone else" "${P[@]}" PLAN_DRY_RUN=false IN_DRY_RUN=false TRIGGERING_ACTOR=mallory
check_refuses "check refuses a release-key plan re-run by someone else" "${P[@]}" PLAN_RELEASE_KEY=true IN_RELEASE_KEY=true TRIGGERING_ACTOR=mallory
if run check "${P[@]}" PLAN_RELEASE_KEY=true IN_RELEASE_KEY=true; then ok "check accepts the owner's release-key plan"; else bad "check owner release-key"; fi
PP=("${PUSH[@]}" PLAN_DRY_RUN=false PLAN_MODE=fresh PLAN_COMMIT="$B" PLAN_VERSION="$V" PLAN_RELEASE_KEY=false
    PLAN_CENTRAL_RELEASE=automatic BEFORE="$A" SHA="$B")
if run check "${PP[@]}"; then ok "check accepts a real plan of the owner's bump on main"; else bad "check real push"; fi
check_refuses "check refuses a real plan of a push that doesn't change version.txt" "${PP[@]}" BEFORE=$B SHA=$C PLAN_COMMIT=$C
check_refuses "check refuses a real plan of a push to release/*" "${PP[@]}" REF=refs/heads/release/0.3.0
check_refuses "check refuses a real plan of a push by someone else" "${PP[@]}" ACTOR=mallory
check_refuses "check refuses a real plan of the owner's push re-run by someone else" "${PP[@]}" TRIGGERING_ACTOR=mallory
check_refuses "check refuses a dry plan of the owner's bump on main" "${PP[@]}" PLAN_DRY_RUN=true
R=(CENTRAL_REPO_URL="file://$CENTRAL" IN_DRY_RUN=false IN_MODE=resume-npm PLAN_DRY_RUN=false PLAN_MODE=resume-npm
   PLAN_VERSION="$V" PLAN_RELEASE_KEY=false PLAN_CENTRAL_RELEASE=automatic)
if run check "${R[@]}" PLAN_COMMIT=$OTHER; then ok "check accepts a real resume of the commit on Central"; else bad "check real resume"; fi
check_refuses "check refuses a real resume of this run's commit instead" "${R[@]}" PLAN_COMMIT=$SHA
check_refuses "check refuses a real resume of any other commit" "${R[@]}" PLAN_COMMIT=3333333333333333333333333333333333333333

echo
echo "publish-plan.test: $PASS passed, $FAILS failed"
[ $FAILS -eq 0 ]
