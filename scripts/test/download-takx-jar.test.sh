#!/usr/bin/env bash
# Tests for scripts/download-takx-jar.sh (#263): --repo, --tag and --token-env (and the TAKX_RESOURCES_* variables),
# the validation that runs before any gh call, the errors naming repo, tag and token variable (never the token), and
# the pinned sha256s whatever the repo. A stub gh first on PATH serves made-up releases from a temp dir; the script
# runs from a copy in a made-up checkout whose pinned sha256s are rewritten to the made-up files'. No network, no
# real gh, nothing written outside the temp dir.
#
#   scripts/test/download-takx-jar.test.sh

set -uo pipefail
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/tmp" "$W/bin"; export TMPDIR=$W/tmp

PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$W/out" 2>/dev/null | tail -8; }
expect_rc() { if [ "$2" = "$3" ]; then ok "$1: exit $2"; else bad "$1: exit $2, wanted $3"; fi; }
check() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

# The stub gh. `auth status` succeeds only with STUB_GH_LOGGED_IN=1. `release download TAG --repo R --pattern N...
# --dir D` copies N from $W/releases/R/TAG/ (exit 1 "release not found" if that release is missing). Every call is
# logged with whether GH_TOKEN / GITHUB_TOKEN were in its environment, and GH_TOKEN's value, so the tests can check
# what gh was handed. The log is the test's own; the script's output is checked separately.
cat >"$W/bin/gh" <<'EOF'
#!/usr/bin/env bash
{ printf 'argv:'; printf ' %s' "$@"; printf '\n'
  printf 'env: GH_TOKEN=%s GITHUB_TOKEN=%s\n' "${GH_TOKEN-<unset>}" "${GITHUB_TOKEN-<unset>}"; } >>"$STUB_GH_LOG"
if [ "${1:-} ${2:-}" = "auth status" ]; then [ "${STUB_GH_LOGGED_IN:-0}" = 1 ]; exit; fi
[ "${1:-} ${2:-}" = "release download" ] || { echo "stub gh: unexpected call" >&2; exit 2; }
shift 2; tag=$1; shift; repo= dir=; pats=()
while [ $# -gt 0 ]; do
  case $1 in --repo) repo=$2; shift ;; --pattern) pats+=("$2"); shift ;; --dir) dir=$2; shift ;; *) echo "stub gh: bad arg $1" >&2; exit 2 ;; esac
  shift
done
src=$STUB_GH_RELEASES/$repo/$tag
[ -d "$src" ] || { echo "release not found" >&2; exit 1; }
for p in "${pats[@]}"; do [ -f "$src/$p" ] && cp "$src/$p" "$dir/"; done
exit 0
EOF
chmod +x "$W/bin/gh"
export STUB_GH_LOG=$W/gh.log STUB_GH_RELEASES=$W/releases
export PATH="$W/bin:$PATH"

# Made-up files under the real (public) compile jar names and the list's name, and a checkout whose script pins them.
NAMES=(platform-5.8.0.jar takkernel-engine-9.11.5.jar takkernel-shared-9.11.5.jar takx-jars-5.8.0.txt)
mkdir -p "$W/files"
for n in "${NAMES[@]}"; do echo "made-up content of $n" >"$W/files/$n"; done
C=$W/checkout
mkdir -p "$C/scripts"
cp "$REPO_DIR/scripts/download-takx-jar.sh" "$C/scripts/"
for n in "${NAMES[@]}"; do
  sha=$(sha256sum "$W/files/$n" | cut -d' ' -f1)
  sed -i -E "s/\"${n//./\\.} [0-9a-f]{64}\"/\"$n $sha\"/" "$C/scripts/download-takx-jar.sh"
done
check "the copy pins the made-up files' sha256s (4 rewritten)" \
  '[ "$(grep -cE "\"(platform|takkernel|takx-jars)[^ ]* [0-9a-f]{64}\"" "$C/scripts/download-takx-jar.sh")" = 4 ] && ! grep -q 24454baa "$C/scripts/download-takx-jar.sh"'

# A release at $1 (OWNER/NAME) tag $2 holding the made-up files; optional $3: a file whose bytes differ.
release() {
  mkdir -p "$W/releases/$1/$2"; cp "$W/files/"* "$W/releases/$1/$2/"
  [ -z "${3:-}" ] || echo "other bytes" >"$W/releases/$1/$2/$3"
}
release rixau/tak-ci-resources takx-5.8.0
release acme/takx-copy takx-5.8.0-acme
release acme/bad-copy takx-5.8.0 takkernel-engine-9.11.5.jar

SECRET=tok-$RANDOM-do-not-print-$RANDOM
# Runs the script with a clean token environment plus the given VAR=value words; $W/out has stdout+stderr.
run() {
  rm -rf "$C/takx"; : >"$STUB_GH_LOG"
  env -u GH_TOKEN -u GITHUB_TOKEN -u TAKX_RESOURCES_REPO -u TAKX_RESOURCES_TAG -u TAKX_RESOURCES_TOKEN_ENV \
    -u STUB_GH_LOGGED_IN "$@" >"$W/out" 2>&1
}
S=$C/scripts/download-takx-jar.sh
all_present() { for n in "${NAMES[@]}"; do cmp -s "$W/files/$n" "$C/takx/$n" || return 1; done; }
no_secret() { ! grep -qF "$SECRET" "$W/out"; }
gh_called() { grep -q '^argv: release download' "$STUB_GH_LOG"; }
no_gh() { [ ! -s "$STUB_GH_LOG" ]; }

echo "# defaults"
run GH_TOKEN="$SECRET" "$S"
expect_rc "defaults with GH_TOKEN" $? 0
check "...downloads from rixau/tak-ci-resources takx-5.8.0, all four files" \
  'grep -q "^argv: release download takx-5.8.0 --repo rixau/tak-ci-resources --pattern platform-5.8.0.jar --pattern takkernel-engine-9.11.5.jar --pattern takkernel-shared-9.11.5.jar --pattern takx-jars-5.8.0.txt --dir " "$STUB_GH_LOG"'
check "...verified into takx/" 'all_present'
check "...gh gets the caller's GH_TOKEN unchanged, and the output names the variable, not its value" \
  'grep -q "^env: GH_TOKEN=$SECRET " "$STUB_GH_LOG" && grep -q "token: GH_TOKEN" "$W/out" && no_secret'
check "...no temp folder left in takx/" '[ -z "$(find "$C/takx" -name ".download.*")" ]'

run GITHUB_TOKEN="$SECRET" "$S"
expect_rc "defaults with only GITHUB_TOKEN" $? 0
check "...says GITHUB_TOKEN, gh's environment untouched (no GH_TOKEN added)" \
  'grep -q "token: GITHUB_TOKEN" "$W/out" && grep -q "^env: GH_TOKEN=<unset> GITHUB_TOKEN=$SECRET$" "$STUB_GH_LOG" && no_secret'

run STUB_GH_LOGGED_IN=1 "$S"
expect_rc "defaults with gh auth login only" $? 0
check "...says gh auth login" 'grep -q "token: gh auth login" "$W/out" && all_present'

run "$S"
expect_rc "defaults, no token and gh not logged in" $? 1
check "...names repo, tag and the variables read; no download attempted" \
  'grep -q "rixau/tak-ci-resources (release takx-5.8.0) is private" "$W/out" && grep -q "GH_TOKEN and GITHUB_TOKEN are unset" "$W/out" && ! gh_called'

run GH_TOKEN="$SECRET" "$S" --list-only
expect_rc "--list-only" $? 0
check "...fetches only the list" 'grep -q "^argv: release download takx-5.8.0 --repo rixau/tak-ci-resources --pattern takx-jars-5.8.0.txt --dir " "$STUB_GH_LOG" && [ "$(ls "$C/takx")" = takx-jars-5.8.0.txt ]'

# Already present and verified: no gh call at all (cached CI runs).
run GH_TOKEN="$SECRET" "$S" && : >"$STUB_GH_LOG" && env -u GH_TOKEN -u GITHUB_TOKEN "$S" >"$W/out" 2>&1
expect_rc "second run with everything present, no token" $? 0
check "...calls no gh" 'no_gh && [ "$(grep -c "Already present and verified" "$W/out")" = 4 ]'

echo "# another organization's copy"
run ACME_CI_TOKEN="$SECRET" "$S" --repo acme/takx-copy --tag takx-5.8.0-acme --token-env ACME_CI_TOKEN
expect_rc "--repo --tag --token-env" $? 0
check "...gh release download gets the repo and tag" \
  'grep -q "^argv: release download takx-5.8.0-acme --repo acme/takx-copy --pattern platform-5.8.0.jar" "$STUB_GH_LOG" && all_present'
check "...the named variable is handed to gh as GH_TOKEN, and is never printed" \
  'grep -q "^env: GH_TOKEN=$SECRET GITHUB_TOKEN=<unset>$" "$STUB_GH_LOG" && grep -q "token: ACME_CI_TOKEN" "$W/out" && no_secret'
check "...the token is never on gh's command line" '! grep "^argv:" "$STUB_GH_LOG" | grep -qF "$SECRET"'
check "...gh auth status is not consulted" '! grep -q "^argv: auth" "$STUB_GH_LOG"'

run ACME_CI_TOKEN="$SECRET" GH_TOKEN=caller-gh-token "$S" --repo=acme/takx-copy --tag=takx-5.8.0-acme --token-env=ACME_CI_TOKEN --list-only
expect_rc "--opt=value forms, combined with --list-only, GH_TOKEN also set" $? 0
check "...the named variable wins over the caller's GH_TOKEN; only the list" \
  'grep -q "^env: GH_TOKEN=$SECRET " "$STUB_GH_LOG" && grep -q "^argv: release download takx-5.8.0-acme --repo acme/takx-copy --pattern takx-jars-5.8.0.txt --dir " "$STUB_GH_LOG" && no_secret'

run TAKX_RESOURCES_REPO=acme/takx-copy TAKX_RESOURCES_TAG=takx-5.8.0-acme TAKX_RESOURCES_TOKEN_ENV=ACME_CI_TOKEN ACME_CI_TOKEN="$SECRET" "$S"
expect_rc "TAKX_RESOURCES_REPO/TAG/TOKEN_ENV" $? 0
check "...gh gets them" 'grep -q "^argv: release download takx-5.8.0-acme --repo acme/takx-copy " "$STUB_GH_LOG" && grep -q "^env: GH_TOKEN=$SECRET " "$STUB_GH_LOG" && all_present && no_secret'

run TAKX_RESOURCES_REPO=acme/elsewhere TAKX_RESOURCES_TAG=nope GH_TOKEN="$SECRET" "$S" --repo acme/takx-copy --tag takx-5.8.0-acme
expect_rc "options win over the environment" $? 0
check "...gh gets the options' repo and tag" 'grep -q "^argv: release download takx-5.8.0-acme --repo acme/takx-copy " "$STUB_GH_LOG"'

run "$S" --repo acme/takx-copy --tag takx-5.8.0-acme --token-env ACME_CI_TOKEN
expect_rc "--token-env naming an unset variable" $? 1
check "...names the variable, repo and tag; no gh call" \
  'grep -q "ACME_CI_TOKEN (from --token-env) is empty or unset; acme/takx-copy (release takx-5.8.0-acme) is private" "$W/out" && no_gh'

run ACME_CI_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 "$S" --repo acme/missing --tag takx-5.8.0 --token-env ACME_CI_TOKEN
expect_rc "release not found" $? 1
check "...names the repo, tag and token variable, never the token" \
  'grep -q "release takx-5.8.0 not found in acme/missing, or the token (ACME_CI_TOKEN) cannot read that repo" "$W/out" && no_secret && [ ! -e "$C/takx/platform-5.8.0.jar" ]'

run GH_TOKEN="$SECRET" "$S" --repo acme/bad-copy
expect_rc "a copy with different bytes" $? 1
check "...sha256 mismatch for that file, naming the repo; the good ones kept, the bad one not" \
  'grep -q "sha256 mismatch for takkernel-engine-9.11.5.jar from acme/bad-copy (release takx-5.8.0)" "$W/out" && [ ! -e "$C/takx/takkernel-engine-9.11.5.jar" ] && cmp -s "$W/files/platform-5.8.0.jar" "$C/takx/platform-5.8.0.jar" && no_secret'

echo "# validation, before any gh call"
for bad_repo in 'acme' 'acme/x/y' '/x' 'acme/' 'acme/x;id' 'acme/$(id)' 'acme/x y' '-acme/x' 'acme/..' 'acme/x`id`' $'acme/x\nid' '--help/x'; do
  run GH_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 "$S" --repo "$bad_repo"
  rc=$?
  if [ "$rc" = 64 ] && no_gh && grep -q "must be OWNER/NAME" "$W/out"; then ok "refuses --repo $(printf %q "$bad_repo")"; else bad "--repo $(printf %q "$bad_repo"): exit $rc"; fi
done
run GH_TOKEN="$SECRET" TAKX_RESOURCES_REPO='acme/x|id' "$S"
expect_rc "a bad TAKX_RESOURCES_REPO" $? 64
check "...no gh call" 'no_gh'
for bad_tag in '' '-x' '--help' 'v1;id' 'v1 2' 'v1/../x' '$(id)'; do
  run GH_TOKEN="$SECRET" "$S" --tag "$bad_tag"
  rc=$?
  if [ "$rc" = 64 ] && no_gh; then ok "refuses --tag $(printf %q "$bad_tag")"; else bad "--tag $(printf %q "$bad_tag"): exit $rc"; fi
done
for bad_var in '1TOKEN' 'A-B' 'A B' 'X;id' '$(id)' 'GH_TOKEN}' 'A=B'; do
  run GH_TOKEN="$SECRET" "$S" --token-env "$bad_var"
  rc=$?
  if [ "$rc" = 64 ] && no_gh && grep -q "must be an environment variable name" "$W/out"; then ok "refuses --token-env $(printf %q "$bad_var")"; else bad "--token-env $(printf %q "$bad_var"): exit $rc"; fi
done
# Validation runs even when every file is present (so a typo is never silently ignored).
run GH_TOKEN="$SECRET" "$S" && : >"$STUB_GH_LOG" && GH_TOKEN="$SECRET" "$S" --repo bad >"$W/out" 2>&1
expect_rc "a bad --repo with every file already present" $? 64
check "...no gh call" 'no_gh'
for args in "--repo" "--tag" "--token-env" "--bogus" "extra"; do
  run "$S" $args
  rc=$?
  if [ "$rc" = 64 ] && no_gh; then ok "usage error: $args"; else bad "usage error $args: exit $rc"; fi
done

echo "# an empty --token-env is an error, never the default token (#283)"
# GH_TOKEN/GITHUB_TOKEN are set and gh is logged in, so a fall-back would succeed: only a refusal passes.
for form in "--token-env=" "--token-env ''" "TAKX_RESOURCES_TOKEN_ENV=''" "TAKX_RESOURCES_TOKEN_ENV='' --token-env ''"; do
  case $form in
    --token-env=) run GH_TOKEN="$SECRET" GITHUB_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 "$S" --token-env= ;;
    "--token-env ''") run GH_TOKEN="$SECRET" GITHUB_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 "$S" --token-env "" ;;
    "TAKX_RESOURCES_TOKEN_ENV=''") run GH_TOKEN="$SECRET" GITHUB_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 TAKX_RESOURCES_TOKEN_ENV= "$S" ;;
    *) run GH_TOKEN="$SECRET" GITHUB_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 TAKX_RESOURCES_TOKEN_ENV= "$S" --token-env "" ;;
  esac
  rc=$?
  if [ "$rc" = 64 ] && no_gh && grep -q -- "--token-env (or TAKX_RESOURCES_TOKEN_ENV) is empty" "$W/out" && no_secret && [ ! -e "$C/takx" ]; then
    ok "refuses an empty token variable: $form"
  else bad "empty token variable $form: exit $rc"; fi
done
# --token-env "$NAME" with NAME unset, the case the ticket names.
unset NAME
run GH_TOKEN="$SECRET" "$S" --repo acme/takx-copy --tag takx-5.8.0-acme --token-env "${NAME:-}"
expect_rc '--token-env "$NAME" with NAME unset, against another repo' $? 64
check "...no gh call, so the default token never reaches that repo" 'no_gh && no_secret'
# Even with every file present, an empty name is a usage error (as any other bad value).
run GH_TOKEN="$SECRET" "$S" && : >"$STUB_GH_LOG" && env -u GH_TOKEN TAKX_RESOURCES_TOKEN_ENV= "$S" >"$W/out" 2>&1
expect_rc "an empty TAKX_RESOURCES_TOKEN_ENV with every file already present" $? 64
check "...no gh call" 'no_gh'
# An option still wins over an empty variable, and an empty option over a set one.
run ACME_CI_TOKEN="$SECRET" TAKX_RESOURCES_TOKEN_ENV= "$S" --repo acme/takx-copy --tag takx-5.8.0-acme --token-env ACME_CI_TOKEN
expect_rc "an empty TAKX_RESOURCES_TOKEN_ENV overridden by --token-env VAR" $? 0
check "...the named variable is handed to gh" 'grep -q "^env: GH_TOKEN=$SECRET " "$STUB_GH_LOG" && all_present && no_secret'
run GH_TOKEN="$SECRET" TAKX_RESOURCES_TOKEN_ENV=ACME_CI_TOKEN ACME_CI_TOKEN="$SECRET" "$S" --token-env ""
expect_rc '--token-env "" over a set TAKX_RESOURCES_TOKEN_ENV' $? 64
check "...no gh call" 'no_gh'

echo "# validation is ASCII-only whatever the locale (#283)"
# Under en_US.UTF-8, bash's [A-Za-z] matches é; the script must refuse it anyway. Prefer a locale where the bug shows.
UTF=
for l in en_US.UTF-8 en_US.utf8 en_GB.UTF-8 de_DE.UTF-8 C.UTF-8; do
  if LC_ALL=$l bash -c '[[ "é" =~ ^[A-Za-z]$ ]]' 2>/dev/null; then UTF=$l; break; fi
done
if [ -z "$UTF" ]; then
  UTF=C.UTF-8
  echo "note: no installed locale where bash's [A-Za-z] matches é; the cases below run under $UTF and only show no regression"
else
  ok "$UTF exhibits the non-ASCII range match the script must guard against"
fi
for case_ in "--tag aé" "--tag takx-5.8.0é" "--repo acmé/takx-copy" "--repo acme/tåkx" "--token-env TOKÉN"; do
  read -r opt val <<<"$case_"
  run GH_TOKEN="$SECRET" STUB_GH_LOGGED_IN=1 TOKÉN="$SECRET" LC_ALL="$UTF" "$S" "$opt" "$val" 2>/dev/null
  rc=$?
  if [ "$rc" = 64 ] && no_gh && grep -q "^error: $opt " "$W/out"; then ok "refuses $opt $val under LC_ALL=$UTF"; else bad "$opt $val under LC_ALL=$UTF: exit $rc"; fi
done
run GH_TOKEN="$SECRET" LC_ALL="$UTF" TAKX_RESOURCES_TAG=takx-5.8.0é "$S"
expect_rc "a non-ASCII TAKX_RESOURCES_TAG under LC_ALL=$UTF" $? 64
check "...no gh call" 'no_gh'
run GH_TOKEN="$SECRET" LC_ALL="$UTF" "$S" --repo acme/takx-copy --tag takx-5.8.0-acme
expect_rc "ASCII repo and tag under LC_ALL=$UTF still download" $? 0
check "...all present" 'all_present'

echo "# help"
run "$S" --help
expect_rc "--help" $? 0
documents() {
  local w
  for w in --list-only "--repo OWNER/NAME" TAKX_RESOURCES_REPO rixau/tak-ci-resources "--tag TAG" TAKX_RESOURCES_TAG \
    takx-5.8.0 "--token-env VAR" TAKX_RESOURCES_TOKEN_ENV GITHUB_TOKEN; do grep -qF -- "$w" "$W/out" || return 1; done
}
check "...documents every option, its variable and default" documents
check "...calls no gh" 'no_gh'

echo
echo "download-takx-jar: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
