#!/usr/bin/env bash
# The license publish gate (#100, docs/decisions/100-license-source.md). Exits non-zero while license.txt is PENDING,
# or while the POMs, sdk/ and cli/ package.json, the LICENSE file, the npm tarballs or the built jars disagree with it.
#
#   scripts/check-license.sh           strict: the gate a publish runs first
#   scripts/check-license.sh --warn    prints the same problems but exits 0 (CI, until the owner picks a license, #109)
#
# Needs Java (it generates the three POMs with Gradle; no TAKX jars needed) and Node/npm (npm pack --dry-run).
# The jars are checked when ./gradlew build has built them, and skipped with a notice otherwise.
set -uo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
WARN=0
case "${1:-}" in
  '') ;;
  --warn|--dry-run) WARN=1 ;;
  *) echo "usage: $0 [--warn]" >&2; exit 2 ;;
esac
[ $# -le 1 ] || { echo "usage: $0 [--warn]" >&2; exit 2; }

PENDING=PENDING
PLACEHOLDER='PENDING: license not chosen yet'
PROBLEMS=()
problem() { PROBLEMS+=("$1"); }
note() { echo "check-license: $1"; }

# --- the value --------------------------------------------------------------------------------------------------
LICENSE_TXT="$ROOT/license.txt"
[ -f "$LICENSE_TXT" ] || { echo "check-license: no license.txt at the repo root" >&2; exit 1; }
VALUE=$(tr -d '[:space:]' < "$LICENSE_TXT")
if [ -z "$VALUE" ] || [ "$(grep -c . "$LICENSE_TXT")" -ne 1 ]; then
  problem "license.txt must hold one line: an SPDX id or $PENDING"
fi
note "license.txt: ${VALUE:-<empty>}"
# The one validity rule (also used by set-license.sh and the npm hooks; Gradle reads the same scripts/license-ids.json).
if [ -n "$VALUE" ] && ! msg=$(node "$ROOT/scripts/license-pack.mjs" valid "$VALUE" 2>&1); then problem "${msg#license: }"; fi
[ "$VALUE" = "$PENDING" ] && problem "license.txt is $PENDING: the owner hasn't picked a license (#109); nothing may be published"

# --- package.json and lockfiles ------------------------------------------------------------------------------------
for d in sdk cli; do
  got=$(node -p "require('$ROOT/$d/package.json').license ?? '<none>'")
  [ "$got" = "$VALUE" ] || problem "$d/package.json says \"license\": \"$got\", license.txt says $VALUE (scripts/set-license.sh sets both)"
  got=$(node -p "require('$ROOT/$d/package-lock.json').packages[''].license ?? '<none>'")
  [ "$got" = "$VALUE" ] || problem "$d/package-lock.json's root says \"license\": \"$got\", license.txt says $VALUE"
  # "private": true exactly while PENDING: npm and pnpm refuse a private package whatever the flags (--ignore-scripts,
  # a packed tarball). A publish workflow must also see it absent before it publishes.
  got=$(node -p "require('$ROOT/$d/package.json').private === true")
  want=false; [ "$VALUE" = "$PENDING" ] && want=true
  [ "$got" = "$want" ] || problem "$d/package.json: \"private\": true must be set exactly while license.txt is $PENDING (scripts/set-license.sh)"
  for hook in 'prepack:license-pack.mjs prepack' 'prepublishOnly:license-pack.mjs publish'; do
    script=$(node -p "require('$ROOT/$d/package.json').scripts?.['${hook%%:*}'] ?? ''")
    [[ "$script" == *"${hook#*:}"* ]] || problem "$d/package.json's ${hook%%:*} script doesn't run ${hook#*:}"
  done
done

# --- POMs ----------------------------------------------------------------------------------------------------------
POMS=(lib/build/publications/takxBridge/pom-default.xml
      runtime/build/publications/takxRuntime/pom-default.xml
      runtime/build/publications/takxRuntimeDev/pom-default.xml)
rm -f "${POMS[@]/#/$ROOT/}"
if out=$(cd "$ROOT" && ./gradlew -q generatePomFileForTakxBridgePublication generatePomFileForTakxRuntimePublication \
    generatePomFileForTakxRuntimeDevPublication 2>&1); then
  for pom in "${POMS[@]}"; do
    lic=$(sed -n '/<license>/,/<\/license>/p' "$ROOT/$pom")
    name=$(sed -n 's:.*<name>\(.*\)</name>.*:\1:p' <<<"$lic")
    url=$(sed -n 's:.*<url>\(.*\)</url>.*:\1:p' <<<"$lic")
    want=$VALUE; [ "$VALUE" = "$PENDING" ] && want=$PLACEHOLDER
    [ "$name" = "$want" ] || problem "$pom: <license><name> is '${name}', expected '${want}'"
    [ -n "$url" ] || problem "$pom: <license> has no <url>"
    note "$pom: license '${name}' ${url}"
  done
else
  problem "Gradle could not generate the POMs: $(grep -m3 -vE '^\s*$|^\* (Try|Get more)|^> Run with' <<<"$out" | tr '\n' ' ')"
fi

# --- LICENSE file, npm tarballs, jars (only once there is a real license) ------------------------------------------
if [ "$VALUE" = "$PENDING" ]; then
  note "license.txt is $PENDING: the LICENSE file, npm tarball and jar META-INF/LICENSE checks are skipped"
else
  if [ ! -s "$ROOT/LICENSE" ]; then
    problem "license.txt is $VALUE but there is no LICENSE file at the repo root"
  else
    for d in sdk cli; do
      # What prepack does, then the packed file list (scripts are skipped so the SDK isn't rebuilt here).
      if (cd "$ROOT/$d" && node ../scripts/license-pack.mjs prepack >/dev/null) &&
         files=$(cd "$ROOT/$d" && npm pack --dry-run --json --ignore-scripts 2>/dev/null |
           node -e 'let s="";process.stdin.on("data",c=>s+=c).on("end",()=>console.log(JSON.parse(s)[0].files.map(f=>f.path).join("\n")))'); then
        grep -qx LICENSE <<<"$files" && cmp -s "$ROOT/LICENSE" "$ROOT/$d/LICENSE" \
          && note "$d: npm pack includes LICENSE" || problem "$d: npm pack does not include the root LICENSE"
      else
        problem "$d: the LICENSE prepack copy or npm pack --dry-run failed"
      fi
    done
    V=$(tr -d '[:space:]' < "$ROOT/version.txt")
    shopt -s nullglob
    JARS=("$ROOT"/lib/build/libs/takx-bridge-"$V"*.jar "$ROOT"/runtime/build/libs/plugin.takx-reactive-runtime-"$V"*.jar)
    shopt -u nullglob
    if [ ${#JARS[@]} -eq 0 ]; then
      note "no built jars under lib/ or runtime/build/libs: META-INF/LICENSE not checked (run ./gradlew build first)"
    fi
    for jar in "${JARS[@]}"; do
      if unzip -p "$jar" META-INF/LICENSE 2>/dev/null | cmp -s - "$ROOT/LICENSE"; then
        note "${jar#"$ROOT"/}: META-INF/LICENSE matches"
      else
        problem "${jar#"$ROOT"/}: META-INF/LICENSE is missing or differs from LICENSE (rebuild with ./gradlew build)"
      fi
    done
  fi
fi

# --- verdict -------------------------------------------------------------------------------------------------------
if [ ${#PROBLEMS[@]} -eq 0 ]; then
  note "OK: $VALUE everywhere; the license allows publishing"
  exit 0
fi
for p in "${PROBLEMS[@]}"; do
  if [ $WARN -eq 1 ]; then
    [ -n "${GITHUB_ACTIONS:-}" ] && echo "::warning title=License gate::$p" || echo "check-license: WARN: $p"
  else
    [ -n "${GITHUB_ACTIONS:-}" ] && echo "::error title=License gate::$p" || echo "check-license: FAIL: $p" >&2
  fi
done
if [ $WARN -eq 1 ]; then
  note "${#PROBLEMS[@]} problem(s); --warn mode, so exiting 0. A publish runs this without --warn and stops here."
  exit 0
fi
echo "check-license: ${#PROBLEMS[@]} problem(s): publishing is refused" >&2
exit 1
