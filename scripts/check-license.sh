#!/usr/bin/env bash
# The license publish gate (#100, per component since #109: #109). Exits non-zero while any
# component in license.txt is PENDING, or while the POMs, sdk/ and cli/ package.json, the licence texts (LICENSE,
# sdk/LICENSE, cli/LICENSE), the npm tarballs or the built jars disagree with it.
#
#   scripts/check-license.sh           strict: the gate a publish runs first
#   scripts/check-license.sh --warn    prints the same problems but exits 0
#
# Needs Java (it generates the five POMs with Gradle: bridge, runtime, runtime-dev, the Gradle plugin and its marker;
# no TAKX jars needed) and Node/npm (npm pack --dry-run). The jars (bridge, runtime, example, Gradle plugin) are
# checked when ./gradlew build has built them, and skipped with a notice otherwise. The Gradle plugin's POMs and jar
# carry the CLI's licence (cli=, cli/LICENSE; #262), the others java=.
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
PACK="$ROOT/scripts/license-pack.mjs"

# --- the values ---------------------------------------------------------------------------------------------------
[ -f "$ROOT/license.txt" ] || { echo "check-license: no license.txt at the repo root" >&2; exit 1; }
# The one validity rule (also used by set-license.sh and the npm hooks; Gradle reads the same scripts/license-ids.json).
if ! msg=$(node "$PACK" valid 2>&1); then problem "license.txt: ${msg#license: }"; fi
value() { sed -n "s/^$1=//p" "$ROOT/license.txt" | head -1 | tr -d '[:space:]'; }
declare -A VALUE TEXT
TEXT=([java]=LICENSE [sdk]=sdk/LICENSE [cli]=cli/LICENSE)
for c in java sdk cli; do
  VALUE[$c]=$(value "$c")
  note "license.txt: $c=${VALUE[$c]:-<none>}"
  [ "${VALUE[$c]}" = "$PENDING" ] && problem "license.txt says $c=$PENDING: that component's licence isn't chosen; nothing may be published"
done
JAVA=${VALUE[java]}

# --- the licence texts ----------------------------------------------------------------------------------------------
for c in java sdk cli; do
  v=${VALUE[$c]} f=${TEXT[$c]}
  { [ -z "$v" ] || [ "$v" = "$PENDING" ]; } && continue
  if msg=$(node "$PACK" text "$v" "$ROOT/$f" 2>&1); then note "$f: the $v text"
  else problem "$f is not the $v text that license.txt's $c=$v needs: ${msg#license: }"; fi
  # MIT names its copyright holders; the template's "<year> <copyright holders>" must not ship.
  if [ "$v" = MIT ] && ! grep -qE '^Copyright \(c\) [0-9]{4} takx-reactive contributors$' "$ROOT/$f" 2>/dev/null; then
    problem "$f has no \"Copyright (c) <year> takx-reactive contributors\" line"
  fi
done

# --- package.json and lockfiles ------------------------------------------------------------------------------------
for d in sdk cli; do
  want=${VALUE[$d]}
  got=$(node -p "require('$ROOT/$d/package.json').license ?? '<none>'")
  [ "$got" = "$want" ] || problem "$d/package.json says \"license\": \"$got\", license.txt says $d=$want (scripts/set-license.sh $d <id> sets both)"
  got=$(node -p "require('$ROOT/$d/package-lock.json').packages[''].license ?? '<none>'")
  [ "$got" = "$want" ] || problem "$d/package-lock.json's root says \"license\": \"$got\", license.txt says $d=$want"
  # "private": true exactly while PENDING: npm and pnpm refuse a private package whatever the flags (--ignore-scripts,
  # a packed tarball). A publish workflow must also see it absent before it publishes.
  got=$(node -p "require('$ROOT/$d/package.json').private === true")
  priv=false; [ "$want" = "$PENDING" ] && priv=true
  [ "$got" = "$priv" ] || problem "$d/package.json: \"private\": true must be set exactly while license.txt says $d=$PENDING (scripts/set-license.sh)"
  for hook in 'prepack:license-pack.mjs prepack' 'prepublishOnly:license-pack.mjs publish'; do
    script=$(node -p "require('$ROOT/$d/package.json').scripts?.['${hook%%:*}'] ?? ''")
    [[ "$script" == *"${hook#*:}"* ]] || problem "$d/package.json's ${hook%%:*} script doesn't run ${hook#*:}"
  done
done

# --- POMs ----------------------------------------------------------------------------------------------------------
# Each POM with the component whose licence it names.
declare -A POM_COMPONENT=([lib/build/publications/takxBridge/pom-default.xml]=java
  [runtime/build/publications/takxRuntime/pom-default.xml]=java
  [runtime/build/publications/takxRuntimeDev/pom-default.xml]=java
  [gradle-plugin/build/publications/pluginMaven/pom-default.xml]=cli
  [gradle-plugin/build/publications/takxReactivePluginMarkerMaven/pom-default.xml]=cli)
POMS=("${!POM_COMPONENT[@]}")
rm -f "${POMS[@]/#/$ROOT/}"
if out=$(cd "$ROOT" && ./gradlew -q generatePomFileForTakxBridgePublication generatePomFileForTakxRuntimePublication \
    generatePomFileForTakxRuntimeDevPublication :gradle-plugin:generatePomFileForPluginMavenPublication \
    :gradle-plugin:generatePomFileForTakxReactivePluginMarkerMavenPublication 2>&1); then
  for pom in $(printf '%s\n' "${POMS[@]}" | sort); do
    c=${POM_COMPONENT[$pom]} v=${VALUE[${POM_COMPONENT[$pom]}]}
    want_url=''
    [ -n "$v" ] && [ "$v" != "$PENDING" ] && want_url=$(node -p "require('$ROOT/scripts/license-ids.json')['$v']?.url ?? ''")
    lic=$(sed -n '/<license>/,/<\/license>/p' "$ROOT/$pom")
    name=$(sed -n 's:.*<name>\(.*\)</name>.*:\1:p' <<<"$lic")
    url=$(sed -n 's:.*<url>\(.*\)</url>.*:\1:p' <<<"$lic")
    want=$v; [ "$v" = "$PENDING" ] && want=$PLACEHOLDER
    [ "$name" = "$want" ] || problem "$pom: <license><name> is '${name}', expected '${want}' (license.txt's $c=)"
    [ -n "$url" ] || problem "$pom: <license> has no <url>"
    [ -z "$want_url" ] || [ "$url" = "$want_url" ] || problem "$pom: <license><url> is '$url', expected '$want_url'"
    note "$pom: license '${name}' ${url}"
  done
else
  problem "Gradle could not generate the POMs: $(grep -m3 -vE '^\s*$|^\* (Try|Get more)|^> Run with' <<<"$out" | tr '\n' ' ')"
fi

# --- npm tarballs (each package with a real licence) ---------------------------------------------------------------
for d in sdk cli; do
  { [ "${VALUE[$d]}" = "$PENDING" ] || [ -z "${VALUE[$d]}" ]; } && { note "$d: license.txt says $d=${VALUE[$d]:-<none>}, npm pack not checked"; continue; }
  # The prepack licence check, then the packed file list (scripts are skipped so the SDK isn't rebuilt here).
  if msg=$(cd "$ROOT/$d" && node ../scripts/license-pack.mjs prepack 2>&1) &&
     files=$(cd "$ROOT/$d" && npm pack --dry-run --json --ignore-scripts 2>/dev/null |
       node -e 'let s="";process.stdin.on("data",c=>s+=c).on("end",()=>console.log(JSON.parse(s)[0].files.map(f=>f.path).join("\n")))'); then
    grep -qx LICENSE <<<"$files" && note "$d: npm pack includes $d/LICENSE (${VALUE[$d]})" || problem "$d: npm pack does not include $d/LICENSE"
  else
    problem "$d: the prepack licence check or npm pack --dry-run failed: ${msg#license: }"
  fi
done

# --- jars: META-INF/LICENSE is the root LICENSE (once java= is real) ------------------------------------------------
# (the Gradle plugin's jar: cli/LICENSE once cli= is real, below)
if [ "$JAVA" = "$PENDING" ] || [ -z "$JAVA" ]; then
  note "license.txt says java=${JAVA:-<none>}: the jars' META-INF/LICENSE isn't checked"
elif [ -s "$ROOT/LICENSE" ]; then
  V=$(tr -d '[:space:]' < "$ROOT/version.txt")
  shopt -s nullglob
  JARS=("$ROOT"/lib/build/libs/takx-bridge-"$V"*.jar "$ROOT"/runtime/build/libs/plugin.takx-reactive-runtime-"$V"*.jar
        "$ROOT"/example/build/libs/plugin.takx-reactive-example-*.jar)
  shopt -u nullglob
  if [ ${#JARS[@]} -eq 0 ]; then
    note "no built jars under lib/, runtime/ or example/build/libs: META-INF/LICENSE not checked (run ./gradlew build first)"
  fi
  for jar in "${JARS[@]}"; do
    if unzip -p "$jar" META-INF/LICENSE 2>/dev/null | cmp -s - "$ROOT/LICENSE"; then
      note "${jar#"$ROOT"/}: META-INF/LICENSE matches"
    else
      problem "${jar#"$ROOT"/}: META-INF/LICENSE is missing or differs from LICENSE (rebuild with ./gradlew build)"
    fi
  done
fi

# The Gradle plugin's jar carries the CLI's licence text (#262).
if [ "${VALUE[cli]}" = "$PENDING" ] || [ -z "${VALUE[cli]}" ]; then
  note "license.txt says cli=${VALUE[cli]:-<none>}: the Gradle plugin jar's META-INF/LICENSE isn't checked"
elif [ -s "$ROOT/cli/LICENSE" ]; then
  V=$(tr -d '[:space:]' < "$ROOT/version.txt")
  jar="$ROOT/gradle-plugin/build/libs/gradle-plugin-$V.jar"
  if [ ! -f "$jar" ]; then
    note "no gradle-plugin/build/libs/gradle-plugin-$V.jar: its META-INF/LICENSE not checked (run ./gradlew build first)"
  elif unzip -p "$jar" META-INF/LICENSE 2>/dev/null | cmp -s - "$ROOT/cli/LICENSE"; then
    note "${jar#"$ROOT"/}: META-INF/LICENSE matches cli/LICENSE"
  else
    problem "${jar#"$ROOT"/}: META-INF/LICENSE is missing or differs from cli/LICENSE (rebuild with ./gradlew build)"
  fi
fi

# --- verdict -------------------------------------------------------------------------------------------------------
if [ ${#PROBLEMS[@]} -eq 0 ]; then
  note "OK: java=$JAVA, sdk=${VALUE[sdk]}, cli=${VALUE[cli]} everywhere; the licences allow publishing"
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
