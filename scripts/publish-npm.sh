#!/usr/bin/env bash
# publish-npm.sh: the npm half of publish.yml (#104, docs/decisions/104-publish-workflow.md). Runs only after the jars
# are on Maven Central (rixau/atak-reactive PR #42): npm must never advertise coordinates that aren't published.
#
#   scripts/publish-npm.sh pack [--out DIR]
#       `npm pack` sdk/ then cli/ into DIR (default build/npm), lifecycle scripts included (prepack builds dist/ and
#       checks the package's own LICENSE). Needs `npm ci` in both first. These tarballs are what gets published, byte for byte.
#   scripts/publish-npm.sh publish (--dry-run | --publish) [--out DIR]
#       Publishes DIR's two tarballs, the SDK first (the CLI's scaffold pins it). For each: the tarball's package.json
#       must have version.txt, its license.txt line (sdk= or cli=, docs/decisions/109-licenses.md) and no
#       "private" (#100), and carry LICENSE; a pre-release goes to dist-tag
#       `next`, anything else to `latest` (#101). A version npm already has (or had) fails, unless it is this very
#       tarball (same integrity): that is a re-run of a half-done npm job, and the package is skipped.
#       --dry-run warns about all of that instead of failing and runs `npm publish --dry-run`, which uploads nothing.
#       --publish needs npm auth: $NODE_AUTH_TOKEN (the NPM_TOKEN secret, via setup-node's .npmrc) or npm trusted
#       publishing (OIDC, `id-token: write`, npm >= 11.5.1). Adds --provenance when GitHub's OIDC is available.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
die() {
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error title=publish-npm::$*"; else echo "publish-npm: $*" >&2; fi
  exit 1
}
warn() {
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::warning title=publish-npm::$*"; else echo "publish-npm: warning: $*" >&2; fi
}
say() { echo "publish-npm: $*"; }

[ $# -ge 1 ] || { sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 2; }
CMD=$1; shift
OUT="$ROOT/build/npm" MODE=''
while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT=$(realpath -m "$2"); shift 2 ;;
    --dry-run) MODE=dry-run; shift ;;
    --publish) MODE=publish; shift ;;
    -h|--help) sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
done

V=$(tr -d '[:space:]' < "$ROOT/version.txt")
# license.txt's id for sdk or cli (docs/decisions/109-licenses.md); PENDING when the line is missing.
license_of() { local v; v=$(sed -n "s/^$1=//p" "$ROOT/license.txt" | head -1 | tr -d '[:space:]'); echo "${v:-PENDING}"; }
PKGS=(sdk cli)

# @takx-reactive/sdk@0.1.0 -> takx-reactive-sdk-0.1.0.tgz (npm's name for a scoped package's tarball).
tarball() { local name; name=$(node -p "require('$ROOT/$1/package.json').name"); name=${name#@}; echo "$OUT/${name//\//-}-$V.tgz"; }

cmd_pack() {
  rm -rf "$OUT"; mkdir -p "$OUT"
  local pkg t
  for pkg in "${PKGS[@]}"; do
    (cd "$ROOT/$pkg" && npm pack --pack-destination "$OUT" >/dev/null) || die "npm pack failed in $pkg/"
    t=$(tarball "$pkg")
    [ -f "$t" ] || die "npm pack in $pkg/ didn't write ${t#"$ROOT"/}: $(ls "$OUT" | paste -sd' ' -)"
    say "packed ${t#"$ROOT"/} ($(stat -c %s "$t") bytes)"
  done
}

cmd_publish() {
  [ -n "$MODE" ] || die "publish needs --dry-run or --publish"
  if [ "$MODE" = dry-run ]; then problem() { warn "$* (a real publish would stop here)"; }
  else problem() { die "$*"; }; fi

  local tag=latest
  [[ "$V" == *-* ]] && tag=next
  local provenance=()
  if [ "$MODE" = publish ] && [ -n "${ACTIONS_ID_TOKEN_REQUEST_URL:-}" ]; then provenance=(--provenance); fi

  local pkg t meta name ver lic priv integrity state published_integrity LICENSE
  for pkg in "${PKGS[@]}"; do
    LICENSE=$(license_of "$pkg")
    t=$(tarball "$pkg")
    [ -f "$t" ] || die "no ${t#"$ROOT"/}: run \`$0 pack\` first"
    # What npm will publish is the package.json inside the tarball, not the working tree's.
    meta=$(tar -xOzf "$t" package/package.json) || die "${t##*/} has no package/package.json"
    read -r name ver lic priv < <(printf '%s' "$meta" | node -e '
      const j = JSON.parse(require("fs").readFileSync(0, "utf8"));
      console.log([j.name, j.version, j.license, j.private === undefined ? "-" : String(j.private)].join(" "))')
    [ "$ver" = "$V" ] || die "${t##*/} is $name@$ver, version.txt is $V"
    [ "$lic" = "$LICENSE" ] || die "${t##*/} says license \"$lic\", license.txt says $pkg=$LICENSE"
    [ "$LICENSE" != PENDING ] || problem "license.txt says $pkg=PENDING (#109): $name must not be published"
    [ "$priv" = - ] || problem "$name's package.json has \"private\": $priv: npm refuses it (scripts/set-license.sh removes it with a real license)"
    if [ "$LICENSE" != PENDING ]; then
      # The list first: with pipefail, `tar | grep -q` fails when grep stops early and tar gets SIGPIPE.
      grep -qx 'package/LICENSE' <<<"$(tar -tzf "$t")" || problem "${t##*/} has no LICENSE"
    fi
    integrity="sha512-$(openssl dgst -sha512 -binary "$t" | base64 -w0)"

    # Already on npm (or published and unpublished)? Only this very tarball may be skipped.
    state=$(npm view "$name" time --json 2>&1) || {
      if echo "$state" | grep -q E404; then state='{}'; else die "couldn't ask npm about $name: $(echo "$state" | head -2 | paste -sd' ' -)"; fi
    }
    if printf '%s' "$state" | V="$V" node -e 'const t = JSON.parse(require("fs").readFileSync(0, "utf8"));
        process.exit(Object.prototype.hasOwnProperty.call(t, process.env.V) ? 0 : 1)'; then
      published_integrity=$(npm view "$name@$V" dist.integrity 2>/dev/null || true)
      if [ -n "$published_integrity" ] && [ "$published_integrity" = "$integrity" ]; then
        say "$name@$V is already on npm from this same tarball (a re-run): skipping it"
        continue
      fi
      problem "$name@$V is already on npm$([ -z "$published_integrity" ] && echo ' (published and unpublished)'), from another tarball: a version can never be reused (bump version.txt)"
    fi

    say "$([ "$MODE" = dry-run ] && echo 'DRY RUN: ')publishing ${t##*/} as $name@$V with dist-tag $tag ($integrity)"
    local args=(publish "$t" --access public --tag "$tag" "${provenance[@]}")
    [ "$MODE" = dry-run ] && args+=(--dry-run)
    npm "${args[@]}" || die "npm publish of $name@$V failed$([ "$pkg" = cli ] && echo ': the SDK is out; re-run the failed job (same tarballs) to finish')"
  done
  [ "$MODE" = dry-run ] && say "DRY RUN: nothing was published"
  return 0
}

case "$CMD" in
  pack) cmd_pack ;;
  publish) cmd_publish ;;
  *) die "unknown command $CMD (pack, publish)" ;;
esac
