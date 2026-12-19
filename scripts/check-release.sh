#!/usr/bin/env bash
# check-release.sh: release-readiness check (#101).
#
# Fails on anything that would make a release inconsistent across the SDK, the CLI, the bridge and the runtime:
# versions that disagree, a built artifact stamped with another version (atak-reactive's bridge reported a hard-coded
# 0.0.0 through 0.2.0), a CLI whose scaffold points at coordinates that won't be published (rixau/atak-reactive#7),
# and npm tarballs missing what must ship or carrying what mustn't. Runs in CI on every PR (test.yml) and is meant to
# be the first step of publish.yml.
#
#   scripts/check-release.sh [--root DIR] [CHECK|GROUP ...]
#
# Checks (each reports one line per problem, and the script exits 1 if any failed):
#   versions         version.txt is plain semver (or a pre-release) and equals sdk/ and cli/ package.json and both
#                    package-lock.json root versions
#   example-version  example/version.txt is valid semver
#   sdk-dist         SDK_VERSION in sdk/dist (ESM and CJS) equals version.txt          needs: SDK built
#   cli-dist         the built CLI's --version and banner equal version.txt              needs: CLI built
#   scaffold         a non-local `init` scaffold references only published coordinates, and builds with the
#                    published takx-reactive Gradle plugin at takxReactive.version (#265)
#                    at version.txt, and the SDK at exactly version.txt                  needs: CLI built
#   readme-status    README.md's status line (`> **Status: ...**`, #148) names version.txt and doesn't call it
#                    "not released"/"unreleased"/"not published" (README.md's status is what npm and GitHub show)
#   pack             `npm pack --dry-run` of sdk/ and cli/ ships what must ship, and
#                    nothing that mustn't, TAKX's internals included: no TAKX jar list,
#                    and (with the private list at hand: $TAKX_JAR_LIST or
#                    takx/takx-jars-<TAKX>.txt) none of its jar names or directories; each
#                    package's "license" is its license.txt line and, once real, it ships
#                    its own LICENSE with that text                                      needs: SDK and CLI built
#   bridge-jar       the built bridge jar's BridgeInfo reports version.txt and TAKX      needs: ./gradlew :lib:build
#   runtime-jars     the runtime library's release and dev jars (#304): RuntimeBuildInfo.VERSION, the build stamp,
#                    no JavaFX or JavaFX host, the panel test hook in the dev jar only, and the
#                    host API level it needs (manifest = RuntimeBuildInfo.HOST_API, no higher
#                    than javafx-host/api/host-api.txt's)                                 needs: ./gradlew :runtime:build
#   host-jar         the JavaFX host jar, plugin.takx-reactive-javafx-<hv>.jar (#301): its version (HostBuildInfo and
#                    the manifest) is javafx-host/version.txt, its API level is host-api.txt's
#                    highest, OpenJFX for linux and win under lib/, the facade, no runtime or
#                    bridge                                                               needs: ./gradlew :javafx-host:build
#   example-jar      the bridge inside the example plugin jar (relocated into its        needs: ./gradlew :example:build
#                    TAKX-Reactive-Package, #309) reports version.txt
#                    (these jars all carry the root LICENSE as META-INF/LICENSE once license.txt's java= is real)
#   gradle-plugin-jar  the Gradle plugin jar's PluginBuildInfo.VERSION (the takx-reactive line it builds against, and
#                    its own version on Central, #268) is version.txt, and its META-INF/LICENSE is cli/LICENSE once
#                    license.txt's cli= is real                                          needs: ./gradlew :gradle-plugin:jar
# Release-build check (opt-in, never in a group: a dev build of the CLI has no pin):
#   cli-pin          the built CLI pins install-runtime's sha256 (#182; the JavaFX host since 0.3, #307) to
#                    plugin.takx-reactive-javafx-<hv>.jar's (hv: javafx-host/version.txt), the bytes Central serves
#                    (#311): $CLI_PIN_EXPECTED when set (publish.yml sets it from publish-release-assets.sh
#                    host-sha256, the same source as the pin), else the staged
#                    build/staging-deploy/dev/atakreactive/takx-javafx/<hv>/takx-javafx-<hv>.jar
#                                       needs: CLI built with TAKX_REACTIVE_JAVAFX_HOST_SHA256, the bundle staged
# Registry checks (network; opt-in, for publish.yml: a version can never be published twice, not even after an
# unpublish, rixau/atak-reactive#42). Per target, so a half-done publish can be finished (docs in scripts/README.md):
#   unpublished-maven  no published coordinate at version.txt (scripts/publish-coords.sh: the jars, the Gradle
#                      plugin and its marker) exists on Maven Central yet. An own-jar (the JavaFX host, at its own
#                      version) may already be there: publish-maven.sh skips it if Central's bytes are this build's
#                      and fails otherwise (#311), so here it is only reported
#   unpublished-npm    neither npm package has, or ever had (unpublished versions stay in `time`), version.txt
#   published-maven    every published coordinate IS on Maven Central at its version (version.txt; the JavaFX
#                      host at javafx-host/version.txt): resuming npm after the jars went out, npm must never
#                      advertise coordinates that aren't there (rixau/atak-reactive#7), nor a CLI pinning a host
#                      Central doesn't serve
#   unpublished      = unpublished-maven + unpublished-npm
#   publishable        every component in license.txt (java, sdk, cli) has a real license (not PENDING) and neither
#                      package.json has "private": true (#100's guard, per component since #109). Added to every run with a registry check, so a publish run fails while the
#                      licence is unpicked; other runs only print a notice (see `pack`). scripts/check-license.sh
#                      stays the full licence gate (POMs, LICENSE, jars).
#   readme-released    README.md's status line says version.txt is released: readme-status, and not "in development"
#                      or "in progress" (#183). Added to every run with a registry check, like publishable; other
#                      runs only print a notice (see readme-status). docs/releasing.md has the edit.
# Groups: source = versions example-version readme-status sdk-dist cli-dist scaffold pack (no TAKX jars needed);
#         jars = bridge-jar runtime-jars host-jar example-jar gradle-plugin-jar; all = source + jars (the default). Registry checks are never
#         in a group.
#
# --root DIR checks another tree (the tests use a fixture copy); the default is this checkout.
# --semver VALUE only checks VALUE against the version rule (publish.yml's `version` input) and exits.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECKS=()
SEMVER_ONLY=''
while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT="$(cd "$2" && pwd)" || exit 2; shift 2 ;;
    # --semver VALUE: only apply the version rule below to VALUE (exit 1 with the problem). publish.yml validates its
    # `version` input with it, so the input and version.txt follow one rule.
    --semver) [ $# -ge 2 ] || exit 2; SEMVER_ONLY=$2; shift 2; [ -n "$SEMVER_ONLY" ] || { echo "is empty" >&2; exit 1; } ;;
    -h|--help) sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    -*) echo "check-release: unknown option $1" >&2; exit 2 ;;
    *) CHECKS+=("$1"); shift ;;
  esac
done

SOURCE_CHECKS=(versions example-version readme-status sdk-dist cli-dist scaffold pack)
JAR_CHECKS=(bridge-jar runtime-jars host-jar example-jar gradle-plugin-jar)
[ ${#CHECKS[@]} -eq 0 ] && CHECKS=(all)
EXPANDED=()
for c in "${CHECKS[@]}"; do
  case "$c" in
    source) EXPANDED+=("${SOURCE_CHECKS[@]}") ;;
    jars) EXPANDED+=("${JAR_CHECKS[@]}") ;;
    all) EXPANDED+=("${SOURCE_CHECKS[@]}" "${JAR_CHECKS[@]}") ;;
    unpublished) EXPANDED+=(publishable readme-released unpublished-maven unpublished-npm) ;;
    unpublished-maven|unpublished-npm|published-maven) EXPANDED+=(publishable readme-released "$c") ;;
    readme-status|readme-released) EXPANDED+=("$c") ;;
    versions|example-version|sdk-dist|cli-dist|scaffold|pack|bridge-jar|runtime-jars|host-jar|example-jar|gradle-plugin-jar|publishable|cli-pin)
      EXPANDED+=("$c") ;;
    *) echo "check-release: unknown check \"$c\" (see --help)" >&2; exit 2 ;;
  esac
done

CURRENT=''
FAILED=0
fail() {
  FAILED=$((FAILED + 1))
  if [ -n "${GITHUB_ACTIONS:-}" ]; then
    echo "::error title=check-release ${CURRENT}::$*"
  else
    echo "check-release: FAIL [${CURRENT}] $*" >&2
  fi
}
note() { echo "check-release: [${CURRENT}] $*"; }

# Semver as npm and Maven Central both accept it: major.minor.patch, no leading zeros, an optional dot-separated
# pre-release (e.g. 0.2.0-rc.1). No build metadata (npm drops it, so two versions would collide) and no SNAPSHOT
# (Central's release repository refuses it). Canonical only: a numeric pre-release identifier has no leading zero
# (npm would publish 0.2.0-rc.01 as 0.2.0-rc.1, while Maven, the stamps and the scaffold's pin keep rc.01).
SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'
semver_problem() { # <value> -> prints the problem, or nothing
  if ! [[ "$1" =~ $SEMVER ]]; then echo "is \"$1\", not major.minor.patch[-pre.release]"; return; fi
  if [[ "${1,,}" == *snapshot* ]]; then echo "is \"$1\": a SNAPSHOT can't be published to Maven Central"; return; fi
  local id
  if [[ "$1" == *-* ]]; then
    IFS=. read -ra ids <<< "${1#*-}"
    for id in "${ids[@]}"; do
      if [[ "$id" =~ ^0[0-9]+$ ]]; then
        echo "is \"$1\": pre-release identifier \"$id\" has a leading zero (npm would publish it as another version)"; return
      fi
    done
  fi
}

if [ -n "$SEMVER_ONLY" ]; then
  p=$(semver_problem "$SEMVER_ONLY"); [ -z "$p" ] || { echo "$p" >&2; exit 1; }; exit 0
fi

json() { # <file> <js expression on `j`> -> prints the value ('' when undefined)
  node -e 'const j = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"));
    const v = (0, eval)("(j) => " + process.argv[2])(j); process.stdout.write(v === undefined || v === null ? "" : String(v));' \
    "$1" "$2"
}

# license.txt's id for one component (java, sdk or cli; #109). PENDING when the file or the
# line is missing.
license_of() { # <component>
  local v=''; [ -f "$ROOT/license.txt" ] && v=$(sed -n "s/^$1=//p" "$ROOT/license.txt" | head -1 | tr -d '[:space:]')
  echo "${v:-PENDING}"
}
# A jar's entry names, one per line, and one entry's bytes on stdout. unzip where there is one; the JDK's `jar` where
# there isn't (Git Bash on the Windows runners, runtime-windows). CHECK_RELEASE_UNZIP=0 forces `jar` (the tests).
have_unzip() { [ "${CHECK_RELEASE_UNZIP:-1}" != 0 ] && command -v unzip >/dev/null 2>&1; }
jar_entries() { # <jar>
  if have_unzip; then unzip -Z1 "$1" 2>/dev/null; else jar tf "$1" 2>/dev/null | tr -d '\r'; fi
}
jar_entry() { # <jar> <entry>
  if have_unzip; then unzip -p "$1" "$2" 2>/dev/null; return; fi
  local t abs; t=$(mktemp -d) || return 1
  abs="$(cd "$(dirname "$1")" 2>/dev/null && pwd)/$(basename "$1")"
  (cd "$t" && jar xf "$abs" "$2" 2>/dev/null) && [ -f "$t/$2" ] && cat "$t/$2"
  rm -rf "$t"
}
# The jars carry the root LICENSE once java= is real (build.gradle); nothing to check while it is PENDING.
jar_license() { # <jar> <what>
  [ "$(license_of java)" = PENDING ] && return
  jar_entry "$1" META-INF/LICENSE | cmp -s - "$ROOT/LICENSE" \
    || fail "$2 has no META-INF/LICENSE equal to the root LICENSE (license.txt says java=$(license_of java))"
}

V=''
if [ -f "$ROOT/version.txt" ]; then V=$(tr -d '[:space:]' < "$ROOT/version.txt"); fi
TAKX=$(sed -n "s/^def takxVersion = '\(.*\)'.*/\1/p" "$ROOT/build.gradle" 2>/dev/null)

# ---------------------------------------------------------------------------------------------------------- checks

check_versions() {
  if [ ! -f "$ROOT/version.txt" ]; then fail "version.txt is missing"; return; fi
  local p; p=$(semver_problem "$V"); [ -n "$p" ] && fail "version.txt $p"
  local pkg f got
  for pkg in sdk cli; do
    f="$ROOT/$pkg/package.json"
    if [ ! -f "$f" ]; then fail "$pkg/package.json is missing"; continue; fi
    got=$(json "$f" 'j.version'); [ "$got" = "$V" ] || fail "$pkg/package.json version is \"$got\", version.txt is \"$V\""
    f="$ROOT/$pkg/package-lock.json"
    if [ ! -f "$f" ]; then fail "$pkg/package-lock.json is missing"; continue; fi
    got=$(json "$f" 'j.version')
    [ "$got" = "$V" ] || fail "$pkg/package-lock.json version is \"$got\", version.txt is \"$V\" (run npm install in $pkg/)"
    got=$(json "$f" 'j.packages && j.packages[""] && j.packages[""].version')
    [ "$got" = "$V" ] || fail "$pkg/package-lock.json packages[\"\"].version is \"$got\", version.txt is \"$V\" (run npm install in $pkg/)"
  done
}

check_example_version() {
  local f="$ROOT/example/version.txt"
  if [ ! -f "$f" ]; then fail "example/version.txt is missing"; return; fi
  local p; p=$(semver_problem "$(tr -d '[:space:]' < "$f")"); [ -n "$p" ] && fail "example/version.txt $p"
}

# README.md's status line (#148, #183): the first line starting `> **Status:`. While a version is being built it reads
# `> **Status: <V> in development; <previous> is released.**`; the release edit makes it `> **Status: <V>, released.**`.
readme_status_line() { [ -f "$ROOT/README.md" ] && grep -m1 -E '^> \*\*Status:' "$ROOT/README.md"; }
readme_in_development() { grep -qiE 'in development|in progress' <<< "$1"; }

# Both checks fail on a missing or stale line; readme-status only notes "in development", readme-released fails on it.
readme_status_problems() { # <released: true|false>
  local line v_re
  if ! line=$(readme_status_line); then fail "README.md has no status line (\`> **Status: $V ...**\`)"; return; fi
  v_re=$(printf '%s' "$V" | sed 's/[.]/\\./g')
  # The version as a whole token: 0.2.0 isn't 10.2.0, 0.2.0.1 or 0.2.0-rc.1.
  grep -qE "(^|[^0-9A-Za-z.-])$v_re([^0-9A-Za-z.-]|[.]([^0-9A-Za-z]|\$)|\$)" <<< "$line" \
    || fail "README.md's status line doesn't name version.txt's $V: $line"
  grep -qiE 'not released|unreleased|not published' <<< "$line" \
    && fail "README.md's status line says a version isn't released: $line"
  if readme_in_development "$line"; then
    if [ "$1" = true ]; then
      fail "README.md's status line still says $V is in development: make it \`> **Status: $V, released.**\` (docs/releasing.md)"
    else
      note "README.md's status line says $V is in development; a publish run fails (readme-released)"
    fi
  fi
  return 0
}
check_readme_status() { readme_status_problems false; }
check_readme_released() { readme_status_problems true; }

check_sdk_dist() {
  local f stamps
  for f in index.js index.cjs; do
    if [ ! -f "$ROOT/sdk/dist/$f" ]; then fail "sdk/dist/$f is missing: build the SDK first (cd sdk && npm ci && npm run build)"; continue; fi
    # tsup inlines the define as `SDK_VERSION = true ? "<v>" : "unknown"` (sdk/src/version.ts).
    stamps=$(grep -oE 'SDK_VERSION = (true \? )?"[^"]*"' "$ROOT/sdk/dist/$f" | sed -E 's/.*"([^"]*)"$/\1/' | sort -u)
    if [ -z "$stamps" ]; then fail "sdk/dist/$f has no SDK_VERSION stamp"
    elif [ "$stamps" != "$V" ]; then fail "sdk/dist/$f stamps SDK_VERSION $(echo "$stamps" | paste -sd, -), version.txt is \"$V\" (rebuild the SDK)"
    fi
  done
}

cli_bin() { echo "$ROOT/cli/dist/index.cjs"; }
need_cli() {
  if [ ! -f "$(cli_bin)" ]; then fail "cli/dist/index.cjs is missing: build the CLI first (cd cli && npm ci && npm run build)"; return 1; fi
}

check_cli_dist() {
  need_cli || return
  local out err name
  out=$(TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$(cli_bin)" --version 2>/dev/null)
  [ "$out" = "$V" ] || fail "the built CLI's --version prints \"$out\", version.txt is \"$V\" (rebuild the CLI)"
  # The banner every command prints first (to stderr), so a stale npx copy is visible (rixau/atak-reactive PR #1).
  err=$(TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$(cli_bin)" --help 2>&1 >/dev/null | head -1)
  [ "$err" = "takx-reactive v$V" ] || fail "the built CLI's banner is \"$err\", expected \"takx-reactive v$V\""
  # The `npx <package>@latest` hint must name the package npm will serve.
  name=$(json "$ROOT/cli/package.json" 'j.name')
  TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$(cli_bin)" --help 2>/dev/null | grep -qF "npx $name@latest" \
    || fail "the built CLI's help doesn't name its own package (\"npx $name@latest\")"
}

# install-runtime's pin: the line `install-runtime --help` prints (cli/src/commands/install-runtime.ts, pinLine): the
# sha256 of the JavaFX host jar at javafx-host/version.txt (#307).
check_cli_pin() {
  need_cli || return
  local help pin want src hv name
  hv=$(tr -d '[:space:]' < "$ROOT/javafx-host/version.txt" 2>/dev/null)
  [ -n "$hv" ] || { fail "javafx-host/version.txt is missing or empty"; return; }
  name="plugin.takx-reactive-javafx-$hv.jar"
  help=$(TAKX_REACTIVE_NO_UPDATE_CHECK=1 node "$(cli_bin)" install-runtime --help 2>/dev/null)
  pin=$(echo "$help" | sed -nE "s/^.*This CLI pins $(printf '%s' "$name" | sed 's/[.]/\\./g') to sha256 ([0-9a-f]{64})\..*$/\1/p" | head -1)
  if [ -z "$pin" ]; then
    fail "the built CLI pins no sha256 for $name (build it with TAKX_REACTIVE_JAVAFX_HOST_SHA256 set: publish.yml's build job does)"
    return
  fi
  # The bytes Central serves (#311): what publish.yml computed from the staged bundle (fresh) or Central's own jar
  # (resume-npm), or else the staged jar itself. Never a jar a build left in javafx-host/build/libs.
  if [ -n "${CLI_PIN_EXPECTED:-}" ]; then
    want=$(echo "$CLI_PIN_EXPECTED" | tr 'A-F' 'a-f'); src='$CLI_PIN_EXPECTED'
  else
    src="build/staging-deploy/dev/atakreactive/takx-javafx/$hv/takx-javafx-$hv.jar"
    [ -f "$ROOT/$src" ] || { fail "$src is missing: stage the bundle first (scripts/publish-maven.sh stage), or set CLI_PIN_EXPECTED"; return; }
    want=$(sha256sum "$ROOT/$src" | cut -d' ' -f1)
  fi
  [ "$pin" = "$want" ] || { fail "the built CLI pins $name to $pin, but $src is $want"; return; }
  note "install-runtime pins $name to $pin ($src)"
}

# What the Gradle build publishes (what publish.yml publishes, scripts/publish-coords.sh): `<kind> <groupId>
# <artifactId> <version> [<plugin artifactId>]` per coordinate, the Gradle plugin and its marker (#268) and the JavaFX
# host (kind own-jar, at its own version, #311) included.
published_coords() { "$(dirname "${BASH_SOURCE[0]}")/publish-coords.sh" --root "$ROOT" 2>/dev/null; }
# The artifactIds of group dev.atakreactive (the coordinates a scaffold can depend on).
published_artifacts() { published_coords | awk '$2 == "dev.atakreactive" { print $3 }' | sort -u; }

# The Gradle plugin ids the build publishes: each plugin marker's group in publish-coords.sh (an `id = '<id>'` in the
# gradlePlugin { } block of gradle-plugin/, #262, #268).
published_plugin_ids() { published_coords | awk '$1 == "marker" { print $2 }' | sort -u; }

check_scaffold() {
  need_cli || return
  local group; group=$(sed -nE "s/^\s*group = '([^']+)'.*/\1/p" "$ROOT/build.gradle" | head -1)
  [ "$group" = "dev.atakreactive" ] || fail "build.gradle publishes group \"$group\", the CLI scaffolds dev.atakreactive"
  local published; published=$(published_artifacts)
  if [ -z "$published" ]; then fail "found no published artifactIds in */build.gradle"; return; fi

  local tmp; tmp=$(mktemp -d); local p="$tmp/release-check"
  # Published mode: no --local, and no TAKX_REACTIVE_LOCAL from the environment.
  if ! (cd "$tmp" && env -u TAKX_REACTIVE_LOCAL TAKX_REACTIVE_NO_UPDATE_CHECK=1 \
      node "$(cli_bin)" init "$p" --yes --name 'Release Check' --package dev.releasecheck.app </dev/null >"$tmp/init.log" 2>&1); then
    fail "takx-reactive init failed: $(tail -3 "$tmp/init.log" | paste -sd' ' -)"; rm -rf "$tmp"; return
  fi

  # gradle.properties: the line the scaffold builds against (the Gradle plugin, and through it the bridge and the
  # runtime), and no mavenLocal.
  local prop; prop=$(sed -nE 's/^\s*takxReactive\.version\s*=\s*(\S*).*/\1/p' "$p/gradle.properties")
  [ "$prop" = "$V" ] || fail "the scaffold's gradle.properties has takxReactive.version=\"$prop\", expected \"$V\""
  grep -qE '^\s*takxReactive\.mavenLocal\s*=\s*true' "$p/gradle.properties" \
    && fail "a non-local scaffold sets takxReactive.mavenLocal=true"
  # settings.gradle resolves the Gradle plugin: a published scaffold takes it from Maven Central, never ~/.m2 (#265).
  grep -vE '^[[:space:]]*//' "$p/settings.gradle" | grep -qE 'mavenLocal' \
    && fail "a non-local scaffold's settings.gradle resolves from mavenLocal()"

  # Every dev.atakreactive coordinate the scaffold or the CLI references: published, and
  # at takxReactive.version or version.txt.
  local refs coord artifact ver
  # group:artifact[:version], the version a literal or a Groovy/JS ${...} expression.
  local COORD='dev\.atakreactive:[A-Za-z0-9._-]+(:(\\?\$\{[^}]*\}|[0-9A-Za-z.+-]+))?'
  refs=$( { grep -rhoE "$COORD" "$p" --exclude-dir=node_modules; grep -hoE "$COORD" "$(cli_bin)"; } | sort -u)
  for coord in $refs; do
    artifact=$(echo "$coord" | cut -d: -f2); ver=$(echo "$coord" | cut -s -d: -f3-)
    echo "$published" | grep -qx "$artifact" \
      || fail "the scaffold or CLI references dev.atakreactive:$artifact, which the build doesn't publish (publishes: $(echo "$published" | paste -sd' ' -))"
    case "$ver" in
      # dev's init script, reading the plugin's takxReactive.version (build.ts).
      ''|'${takxReactiveVersion}'|'\${v.toString().trim()}'|"$V") ;;
      *) fail "the scaffold or CLI references $coord, not version $V" ;;
    esac
  done
  # Gradle map notation (group: 'dev.atakreactive', name: ..., version: ...) and any other quoted use of the group in
  # the scaffold's Gradle files: parsed, or refused as unrecognised, so no coordinate gets past the string regex.
  local gf line name mver
  while IFS= read -r gf; do
    while IFS= read -r line; do
      line=${line%%//*}
      # A resolution override can repoint any coordinate (the group's included) at another version or module.
      if [[ "$line" =~ (useVersion|useTarget|dependencySubstitution|substitute[[:space:]]|resolutionStrategy\.force|[[:space:]]force[[:space:]]*(=|\()|strictly|require[[:space:]]*\(|prefer[[:space:]]*\() ]]; then
        fail "the scaffold's ${gf#"$p"/} overrides dependency resolution, which can repoint dev.atakreactive: $(echo "$line" | sed -E 's/^[[:space:]]+//')"
        continue
      fi
      [[ "$line" =~ [\'\"]dev\.atakreactive[\'\"] ]] || continue
      if [[ "$line" =~ (include|exclude)Group[[:space:]]*\(?[[:space:]]*[\'\"]dev\.atakreactive[\'\"] || "$line" =~ \.group[[:space:]]*==[[:space:]]*[\'\"]dev\.atakreactive[\'\"] ]]; then
        continue
      elif [[ "$line" =~ group[[:space:]]*:[[:space:]]*[\'\"]dev\.atakreactive[\'\"] ]]; then
        name=$(sed -nE "s/.*name[[:space:]]*:[[:space:]]*['\"]([^'\"]+)['\"].*/\1/p" <<< "$line")
        mver=$(sed -nE "s/.*version[[:space:]]*:[[:space:]]*(['\"][^'\"]*['\"]|[A-Za-z_][A-Za-z0-9_.]*).*/\1/p" <<< "$line" | tr -d "'\"")
        if [ -z "$name" ]; then fail "the scaffold's ${gf#"$p"/} has a dev.atakreactive dependency without a name: $(echo "$line" | sed -E 's/^[[:space:]]+//')"; continue; fi
        echo "$published" | grep -qx "$name" \
          || fail "the scaffold references dev.atakreactive:$name (map notation), which the build doesn't publish (publishes: $(echo "$published" | paste -sd' ' -))"
        case "$mver" in
          takxReactiveVersion|'${takxReactiveVersion}'|"$V") ;;
          *) fail "the scaffold references dev.atakreactive:$name at version \"$mver\" (map notation), not version $V" ;;
        esac
      else
        fail "the scaffold's ${gf#"$p"/} uses dev.atakreactive in a way this check can't read: $(echo "$line" | sed -E 's/^[[:space:]]+//')"
      fi
    done < "$gf"
  done < <(find "$p" -path "$p/web/node_modules" -prune -o -type f \( -name '*.gradle' -o -name '*.gradle.kts' -o -name 'gradle.properties' \) -print)

  # The build logic is the takx-reactive Gradle plugin (#265), not a script in the project: build.gradle applies it by
  # id, settings.gradle resolves it at takxReactive.version (checked above), and the build publishes a plugin with
  # that id. Any other dev.atakreactive plugin the scaffold names must be published too, at this version.
  [ -e "$p/takx-reactive.gradle" ] && fail "the scaffold has takx-reactive.gradle: the takx-reactive Gradle plugin replaces it (#265)"
  local plugin_ids main_id='dev.atakreactive.takx-reactive' pline pid pver
  plugin_ids=$(published_plugin_ids)
  echo "$plugin_ids" | grep -qx "$main_id" \
    || fail "the build publishes no Gradle plugin $main_id (publishes: $(echo "$plugin_ids" | paste -sd' ' -))"
  while IFS= read -r pline; do
    pid=$(sed -nE "s/.*id[[:space:]]*\(?[[:space:]]*['\"](dev\.atakreactive[^'\"]*)['\"].*/\1/p" <<< "$pline")
    pver=$(sed -nE "s/.*['\"][[:space:]]*\)?[[:space:]]+version[[:space:]]*\(?[[:space:]]*(['\"][^'\"]*['\"]|[A-Za-z_][A-Za-z0-9_.]*).*/\1/p" <<< "$pline" | tr -d "'\"")
    echo "$plugin_ids" | grep -qx "$pid" \
      || fail "the scaffold applies the Gradle plugin $pid, which the build doesn't publish (publishes: $(echo "$plugin_ids" | paste -sd' ' -))"
    case "$pver" in
      ''|takxReactiveVersion|"$V") ;;
      *) fail "the scaffold resolves the Gradle plugin $pid at version \"$pver\", not $V" ;;
    esac
  done < <(find "$p" -path "$p/web/node_modules" -prune -o -type f \( -name '*.gradle' -o -name '*.gradle.kts' \) -print0 \
             | xargs -0 cat | sed -E 's|//.*||' | grep -E "(^|[^A-Za-z0-9_])id[[:space:]]*\(?[[:space:]]*['\"]dev\.atakreactive")
  grep -qE "^[[:space:]]*id[[:space:]]+'$main_id'[[:space:]]*$" "$p/build.gradle" \
    || fail "the scaffold's build.gradle doesn't apply the Gradle plugin $main_id by id (plugins { id '$main_id' })"
  grep -qE "^[[:space:]]*id[[:space:]]+'$main_id'[[:space:]]+version[[:space:]]+takxReactiveVersion[[:space:]]*$" "$p/settings.gradle" \
    && grep -qF "def takxReactiveVersion = settings.providers.gradleProperty('takxReactive.version')" "$p/settings.gradle" \
    || fail "the scaffold's settings.gradle doesn't resolve $main_id at takxReactive.version"

  # What the plugin adds to the build: every dev.atakreactive coordinate in its source is published, the bridge and the
  # runtime among them, at the plugin's own version (version.txt) unless takxReactive.version says otherwise.
  local psrc="$ROOT/gradle-plugin/src/main/java" pcoords need
  if [ ! -d "$psrc" ]; then fail "gradle-plugin/src/main/java is missing"; else
    pcoords=$(grep -rhoE '"dev\.atakreactive:[A-Za-z0-9._-]+:' "$psrc" | cut -d: -f2 | sort -u)
    for artifact in $pcoords; do
      echo "$published" | grep -qx "$artifact" \
        || fail "the Gradle plugin references dev.atakreactive:$artifact, which the build doesn't publish (publishes: $(echo "$published" | paste -sd' ' -))"
    done
    for need in takx-bridge takx-runtime; do
      echo "$pcoords" | grep -qx "$need" || fail "the Gradle plugin doesn't depend on dev.atakreactive:$need"
    done
  fi
  grep -qE "^version = rootProject\.repoVersion$" "$ROOT/gradle-plugin/build.gradle" 2>/dev/null \
    || fail "gradle-plugin/build.gradle doesn't take its version from version.txt (version = rootProject.repoVersion)"

  # web/package.json: the published SDK at exactly this version, not a local tarball.
  local sdkname dep
  sdkname=$(json "$ROOT/sdk/package.json" 'j.name')
  dep=$(json "$p/web/package.json" "(j.dependencies || {})[$(printf '%s' "$sdkname" | node -e 'process.stdout.write(JSON.stringify(require("fs").readFileSync(0,"utf8")))')]")
  [ "$dep" = "$V" ] || fail "the scaffold's web/package.json depends on $sdkname \"$dep\", expected exactly \"$V\""
  [ -e "$p/web/vendor" ] && fail "a non-local scaffold has web/vendor/ (a local SDK tarball)"
  rm -rf "$tmp"
}

# npm pack's file list. Lifecycle scripts run as they will at publish (prepack builds the SDK), and their output
# shares stdout with the JSON, so the JSON starts at the line that is just "[".
packed_files() { # <dir> <outfile> -> files, one per line; name and version on the first two lines
  local json; json=$(cd "$1" && npm pack --dry-run --json 2>"$2.err") || { cat "$2.err" >&2; return 1; }
  printf '%s\n' "$json" | sed -n '/^\[$/,$p' | node -e '
    const j = JSON.parse(require("fs").readFileSync(0, "utf8"))[0];
    console.log(j.name); console.log(j.version); for (const f of j.files) console.log(f.path);' > "$2"
}

check_pack() {
  local tmp; tmp=$(mktemp -d)
  local license
  for pkg in sdk cli; do
    [ "$(json "$ROOT/$pkg/package.json" 'j.private')" = true ] \
      && note "$pkg/package.json is \"private\": true (#100, while its licence is PENDING); a publish run fails (publishable)"
  done

  local pkg list name must f rel msg
  for pkg in sdk cli; do
    # Each package's licence (#109): package.json says its license.txt line, and once that is
    # real, the package ships its own LICENSE (sdk/LICENSE, cli/LICENSE) with that licence's text.
    license=$(license_of "$pkg")
    [ "$(json "$ROOT/$pkg/package.json" 'j.license')" = "$license" ] \
      || fail "$pkg/package.json says \"license\": \"$(json "$ROOT/$pkg/package.json" 'j.license')\", license.txt says $pkg=$license"
    if [ "$license" = PENDING ]; then
      note "license.txt says $pkg=PENDING (or has no $pkg= line): not requiring LICENSE in its tarball; a publish run fails (publishable)"
    elif ! msg=$(node "$ROOT/scripts/license-pack.mjs" text "$license" "$ROOT/$pkg/LICENSE" 2>&1); then
      fail "$pkg/LICENSE is not the $license text: ${msg#license: }"
    fi
    list="$tmp/$pkg.files"
    if [ ! -d "$ROOT/$pkg/dist" ]; then fail "$pkg/dist is missing: build $pkg first (cd $pkg && npm ci && npm run build)"; continue; fi
    if ! packed_files "$ROOT/$pkg" "$list"; then fail "npm pack --dry-run failed in $pkg/"; continue; fi
    name=$(json "$ROOT/$pkg/package.json" 'j.name')
    [ "$(sed -n 1p "$list")" = "$name" ] || fail "$pkg packs as \"$(sed -n 1p "$list")\", expected \"$name\""
    [ "$(sed -n 2p "$list")" = "$V" ] || fail "$pkg packs version \"$(sed -n 2p "$list")\", version.txt is \"$V\""
    sed -i 1,2d "$list"

    must=(package.json)
    case "$pkg" in
      sdk) must+=(dist/index.js dist/index.cjs dist/index.d.ts dist/index.d.cts) ;;
      cli)
        # THIRD-PARTY-NOTICES: the Gradle wrapper's Apache-2.0 licence (#109).
        must+=(THIRD-PARTY-NOTICES dist/index.cjs
          dist/templates/wrapper/gradlew dist/templates/wrapper/gradlew.bat
          dist/templates/wrapper/gradle/wrapper/gradle-wrapper.jar dist/templates/wrapper/gradle/wrapper/gradle-wrapper.properties)
        # Every template file init writes from (src/templates -> dist/templates, tsup's onSuccess).
        if [ -d "$ROOT/cli/src/templates" ]; then
          while IFS= read -r rel; do must+=("dist/templates/${rel#./}"); done < <(cd "$ROOT/cli/src/templates" && find . -type f | sort)
        fi ;;
    esac
    [ "$license" != PENDING ] && must+=(LICENSE)
    for f in "${must[@]}"; do grep -qxF "$f" "$list" || fail "$pkg's npm package is missing $f"; done

    # Never: tests, sources, env files, the TAKX folder, dependencies, tarballs, and any jar but the Gradle wrapper's
    # (TAKX jars are proprietary, #1).
    while IFS= read -r f; do
      case "$f" in
        dist/templates/wrapper/gradle/wrapper/gradle-wrapper.jar) continue ;;
      esac
      if [[ "$f" =~ (^|/)(__tests__|__snapshots__|tests?|fixtures)/ || "$f" =~ \.(test|spec)\.[cm]?[jt]sx?(\.map)?$ ]]; then
        fail "$pkg's npm package ships a test file: $f"
      elif is_secret "$f"; then fail "$pkg's npm package ships a key or credentials file: $f"
      elif [[ "$f" =~ (^|/)takx/ ]]; then fail "$pkg's npm package ships the TAKX folder: $f"
      elif [[ "$f" =~ (^|/)node_modules/ ]]; then fail "$pkg's npm package ships node_modules: $f"
      elif [[ "$f" =~ ^src/ ]]; then fail "$pkg's npm package ships sources: $f"
      elif [[ "${f,,}" =~ \.(tgz|tar|gz|bz2|xz|zip|7z|rar|jar|aar|war|ear)$ ]]; then fail "$pkg's npm package ships an archive: $f"
      fi
    done < "$list"
    check_takx_internals "$pkg" "$list" "$tmp"
  done
  rm -rf "$tmp"
}

# The TAKX jar list describes TAKX's internals and is private (#140, #112):
# no package may ship it, or any of what it names. Without the list (fork PRs), only the first part can be checked.
# Messages name the file, never the match: this output may be a public CI log.
check_takx_internals() { # <pkg> <file list> <tmp dir>
  local pkg=$1 list=$2 tmp=$3 f p hits
  local takx_list=${TAKX_JAR_LIST:-$ROOT/takx/takx-jars-${TAKX}.txt}
  while IFS= read -r f; do
    p="$ROOT/$pkg/$f"
    if [[ "$f" =~ (^|/)takx-jars-[^/]*\.txt$ || "$f" =~ (^|/)gradle/takx-reactive/ ]]; then
      fail "$pkg's npm package ships a TAKX jar list: $f"
    elif [ -f "$p" ] && grep -qE '^takx-version [0-9]' "$p"; then
      fail "$pkg's npm package ships a TAKX jar list: $f has a takx-version line"
    fi
  done < "$list"
  if [ ! -f "$takx_list" ]; then
    [ "$pkg" = cli ] && note "no TAKX jar list (\$TAKX_JAR_LIST, takx/takx-jars-${TAKX}.txt; scripts/download-takx-jar.sh --list-only): checked that no package ships a list, but not for the names in it"
    return
  fi
  # What the list names, in every form code or docs would carry it (scripts/takx-list-tokens.sh).
  "$(dirname "${BASH_SOURCE[0]}")/takx-list-tokens.sh" "$takx_list" "$ROOT/build.gradle" > "$tmp/takx.tokens"
  if [ ! -s "$tmp/takx.tokens" ]; then fail "the TAKX jar list $takx_list names no jars"; return; fi
  while IFS= read -r f; do
    p="$ROOT/$pkg/$f"
    [ -f "$p" ] || continue
    hits=$(grep -c -F -f "$tmp/takx.tokens" "$p" || true)
    [ "${hits:-0}" = 0 ] || fail "$pkg's npm package names TAKX jars or package directories from the TAKX jar list: $f ($hits line(s); compare locally)"
  done < "$list"
  [ "$pkg" = cli ] && note "checked both packages against the TAKX jar list ($(grep -c '^jar ' "$takx_list") jars)"
  return 0
}

# Keys and credentials, wherever they are in the package (dist/ included: the CLI has no clean prepack).
is_secret() { # <path>
  local b; b=$(basename "${1,,}")
  [[ "${1,,}" =~ (^|/)\.(ssh|aws|gnupg|docker|kube|azure|gcloud)/ ]] && return 0
  case "$b" in
    .env|.env.*|*.env|.npmrc|.yarnrc|.yarnrc.yml|.netrc|.pypirc|.git-credentials|.htpasswd|.pgpass) return 0 ;;
    id_rsa*|id_dsa*|id_ecdsa*|id_ed25519*|*.pem|*.key|*.p12|*.pfx|*.jks|*.keystore|*.p8|*.der|*.crt|*.gpg|*.pgp|*.kdbx|*.ovpn) return 0 ;;
    *credential*|*secret*|*.token|token.json|*passwd*|*password*|gradle.properties.local|*service-account*.json) return 0 ;;
  esac
  return 1
}

bridge_reports() { # <jar> <what> [<package the bridge is in>] -> checks BridgeInfo's output
  local out
  out=$(java -cp "$1" "${3:-dev.atakreactive.takx}.bridge.BridgeInfo" 2>&1) || { fail "$2: BridgeInfo didn't run: $out"; return; }
  note "$1: $(echo "$out" | paste -sd' ' -)"
  echo "$out" | grep -qx "bridge=$V" || fail "$2 reports $(echo "$out" | grep '^bridge=' || echo 'no bridge='), version.txt is \"$V\""
  echo "$out" | grep -qx "takx=$TAKX" || fail "$2 reports $(echo "$out" | grep '^takx=' || echo 'no takx='), build.gradle's takxVersion is \"$TAKX\""
}

check_bridge_jar() {
  # The plain jar: not -sources/-javadoc (#71).
  local jar="$ROOT/lib/build/libs/takx-bridge-$V.jar"
  [ -f "$jar" ] || { fail "lib/build/libs/takx-bridge-$V.jar is missing: build it first (./gradlew :lib:build)"; return; }
  bridge_reports "$jar" "the bridge jar"
  jar_license "$jar" "the bridge jar"
}

# The highest `level N` in javafx-host/api/host-api.txt: the JavaFX host API this checkout provides (#301).
host_api_level() {
  local f="$ROOT/javafx-host/api/host-api.txt"
  [ -f "$f" ] || return 0
  sed -n 's/^level \([0-9][0-9]*\) .*/\1/p' "$f" | sort -n | tail -1
}
manifest_attr() { # <jar> <attribute> -> its value ('' when absent)
  jar_entry "$1" META-INF/MANIFEST.MF | tr -d '\r' | sed -n "s/^$2: //p" | head -1
}
class_constant() { # <jar> <class> <constant> -> its javap line, trimmed
  javap -cp "$1" -constants "$2" 2>&1 | grep -E "\b$3\b" | head -1 | sed 's/^ *//'
}

# The runtime is a library each plugin bundles and relocates (#298, #304), never installed in TAKX on its own. Its
# jars keep their 0.2 file names under runtime/build/libs (Maven: takx-runtime, takx-runtime-dev). Per jar: the version
# (the runtime half of the build-time bridge/runtime check, #9, #303), the build stamp, no JavaFX or JavaFX host (the
# host's, #301), the panel test hook in the dev jar only (#150), and the host API level it needs, stamped where the
# Gradle plugin reads it and no higher than the host in this checkout provides.
check_runtime_jars() {
  local jar what out names api hook host_level
  host_level=$(host_api_level)
  [ -n "$host_level" ] || fail "javafx-host/api/host-api.txt is missing or has no level: can't check the runtime's host API"
  for what in release dev; do
    jar="$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V$([ $what = dev ] && echo -dev).jar"
    [ -f "$jar" ] || { fail "${jar#"$ROOT"/} is missing: build it first (./gradlew :runtime:build)"; continue; }
    out=$(class_constant "$jar" dev.atakreactive.takx.runtime.RuntimeBuildInfo VERSION)
    note "${jar#"$ROOT"/}: $out"
    echo "$out" | grep -qF "VERSION = \"$V\";" || fail "the $what runtime jar's RuntimeBuildInfo has \"$out\", version.txt is \"$V\""
    [ "$(manifest_attr "$jar" TAKX-Reactive-Build)" = "$what" ] \
      || fail "the $what runtime jar says TAKX-Reactive-Build: $(manifest_attr "$jar" TAKX-Reactive-Build), expected $what"
    names=$(jar_entries "$jar")
    out=$(echo "$names" | grep -E '^(lib/|javafx/|com/sun/(javafx|webkit|glass|prism)/|dev/atakreactive/takx/javafx/|META-INF/legal/)|\.(so|dll|dylib)$' | head -3 | paste -sd' ' -)
    [ -z "$out" ] || fail "the $what runtime jar carries JavaFX or JavaFX host files, which are the host's (#304): $out"
    hook=$(echo "$names" | grep -c '^dev/atakreactive/takx/runtime/PanelTestHook')
    if [ "$what" = release ] && [ "$hook" -gt 0 ]; then fail "the release runtime jar contains the panel test hook (#150)"; fi
    if [ "$what" = dev ] && ! echo "$names" | grep -qx 'dev/atakreactive/takx/runtime/PanelTestHook.class'; then
      fail "the dev runtime jar lacks the panel test hook (PanelTestHook.class, #150)"
    fi
    api=$(manifest_attr "$jar" TAKX-Reactive-JavaFX-Api)
    if ! [[ "$api" =~ ^[1-9][0-9]*$ ]]; then
      fail "the $what runtime jar has no TAKX-Reactive-JavaFX-Api (the JavaFX host API level it needs, #304)"
    else
      out=$(class_constant "$jar" dev.atakreactive.takx.runtime.RuntimeBuildInfo HOST_API)
      echo "$out" | grep -qF "HOST_API = $api;" \
        || fail "the $what runtime jar's RuntimeBuildInfo has \"$out\", its manifest says TAKX-Reactive-JavaFX-Api: $api"
      if [ -n "$host_level" ] && [ "$api" -gt "$host_level" ]; then
        fail "the $what runtime jar needs JavaFX host API $api, javafx-host/api/host-api.txt only goes up to $host_level"
      fi
    fi
    note "${jar#"$ROOT"/}: TAKX-Reactive-Build: $(manifest_attr "$jar" TAKX-Reactive-Build), JavaFX host API >= ${api:-?}, panel test hook: $([ "$hook" -gt 0 ] && echo yes || echo no)"
    jar_license "$jar" "the $what runtime jar"
  done
}

# The JavaFX host (#301): plugin.takx-reactive-javafx-<hv>.jar, the one jar a TAKX gets besides the plugins, with its own
# version (javafx-host/version.txt). Its version as built (HostBuildInfo, the manifest), the API level it declares (the
# highest sealed level in javafx-host/api/host-api.txt), OpenJFX for Linux and Windows under lib/, the facade, no
# takx-reactive runtime or bridge (each plugin bundles its own), and the LICENSE. checkHostJar checks lib/ in depth.
check_host_jar() {
  local hv p jar out names level got m
  hv=$(tr -d '[:space:]' < "$ROOT/javafx-host/version.txt" 2>/dev/null)
  [ -n "$hv" ] || { fail "javafx-host/version.txt is missing or empty"; return; }
  p=$(semver_problem "$hv"); [ -z "$p" ] || fail "javafx-host/version.txt $p"
  jar="$ROOT/javafx-host/build/libs/plugin.takx-reactive-javafx-$hv.jar"
  [ -f "$jar" ] || { fail "${jar#"$ROOT"/} is missing: build it first (./gradlew :javafx-host:build)"; return; }
  out=$(class_constant "$jar" dev.atakreactive.takx.javafx.HostBuildInfo VERSION)
  note "${jar#"$ROOT"/}: $out"
  echo "$out" | grep -qF "VERSION = \"$hv\";" || fail "the JavaFX host jar's HostBuildInfo has \"$out\", javafx-host/version.txt is \"$hv\""
  for m in Implementation-Version TAKX-Reactive-JavaFX-Host-Version; do
    got=$(manifest_attr "$jar" "$m")
    [ "$got" = "$hv" ] || fail "the JavaFX host jar says $m: $got, javafx-host/version.txt is \"$hv\""
  done
  level=$(host_api_level)
  got=$(manifest_attr "$jar" TAKX-Reactive-JavaFX-Api-Level)
  if [ -z "$level" ]; then fail "javafx-host/api/host-api.txt is missing or has no level"
  elif [ "$got" != "$level" ]; then
    fail "the JavaFX host jar says TAKX-Reactive-JavaFX-Api-Level: $got, javafx-host/api/host-api.txt's highest level is $level"
  fi
  names=$(jar_entries "$jar")
  echo "$names" | grep -qx 'dev/atakreactive/takx/javafx/TakxJavaFx.class' || fail "the JavaFX host jar has no TakxJavaFx (its API facade)"
  for m in graphics media web; do
    echo "$names" | grep -qE "^lib/javafx-$m-[0-9.]+-linux\.jar$" || fail "the JavaFX host jar has no lib/javafx-$m-*-linux.jar"
    echo "$names" | grep -qE "^lib/javafx-$m-[0-9.]+-win-overlay\.jar$" || fail "the JavaFX host jar has no lib/javafx-$m-*-win-overlay.jar (Windows, #102)"
  done
  out=$(echo "$names" | grep -E '^dev/atakreactive/takx/(runtime|bridge)/' | head -3 | paste -sd' ' -)
  [ -z "$out" ] || fail "the JavaFX host jar carries the takx-reactive runtime or bridge, which each plugin bundles (#298): $out"
  note "${jar#"$ROOT"/}: API level ${got:-?}, OpenJFX $(manifest_attr "$jar" TAKX-Reactive-OpenJFX-Version)"
  jar_license "$jar" "the JavaFX host jar"
}

check_gradle_plugin_jar() {
  local jar="$ROOT/gradle-plugin/build/libs/gradle-plugin-$V.jar" out
  [ -f "$jar" ] || { fail "gradle-plugin/build/libs/gradle-plugin-$V.jar is missing: build it first (./gradlew :gradle-plugin:jar)"; return; }
  # The version the plugin applies by default (takxReactive.version) and publishes under (#262, #268).
  out=$(javap -cp "$jar" -constants dev.atakreactive.takx.gradle.PluginBuildInfo 2>&1 | grep -E '\bVERSION\b')
  note "${jar#"$ROOT"/}: ${out## }"
  echo "$out" | grep -qF "VERSION = \"$V\";" || fail "the Gradle plugin jar's PluginBuildInfo has \"${out## }\", version.txt is \"$V\""
  # The plugin carries the CLI's licence (license.txt's cli=, cli/LICENSE), not java= (#262).
  if [ "$(license_of cli)" != PENDING ]; then
    jar_entry "$jar" META-INF/LICENSE | cmp -s - "$ROOT/cli/LICENSE" \
      || fail "the Gradle plugin jar has no META-INF/LICENSE equal to cli/LICENSE (license.txt says cli=$(license_of cli))"
  fi
}

check_example_jar() {
  # The release jar: not -sources/-javadoc, nor the dev jar (#309: :example:devJar, the dev runtime bundled).
  local jars pkg; jars=$(ls "$ROOT"/example/build/libs/plugin.takx-reactive-example-*.jar 2>/dev/null | grep -vE -- '-(sources|javadoc|dev)\.jar$')
  if [ -z "$jars" ]; then fail "no example/build/libs/plugin.takx-reactive-example-*.jar: build it first (./gradlew :example:build)"; return; fi
  if [ "$(echo "$jars" | wc -l)" -ne 1 ]; then fail "more than one example jar: $(echo "$jars" | paste -sd' ' -)"; return; fi
  # The bridge a plugin ships is the copy bundled into its jar, relocated into the package its manifest names (#309).
  pkg=$(jar_entry "$jars" META-INF/MANIFEST.MF | tr -d '\r' | sed -n 's/^TAKX-Reactive-Package: //p')
  if [ -z "$pkg" ]; then fail "the example jar has no TAKX-Reactive-Package: it doesn't bundle the runtime and the bridge (#309)"; return; fi
  bridge_reports "$jars" "the bridge inside the example jar" "$pkg"
  jar_license "$jars" "the example jar"
}

check_publishable() {
  local c pkg
  if [ ! -s "$ROOT/license.txt" ]; then fail "license.txt is missing or empty: nothing may be published (#100)"
  else
    for c in java sdk cli; do
      [ "$(license_of "$c")" = PENDING ] && fail "license.txt says $c=PENDING (or has no $c= line): nothing may be published (#109)"
    done
  fi
  for pkg in sdk cli; do
    [ "$(json "$ROOT/$pkg/package.json" 'j.private')" = true ] \
      && fail "$pkg/package.json has \"private\": true: npm refuses to publish it (scripts/set-license.sh removes it with a real license)"
  done
}

# npm: is <name>@<V> used? Prints "published", "unpublished" (gone from `versions`, still in `time`: npm never lets
# it be reused), "free" (also when the package doesn't exist yet), or "error: ...".
npm_state() { # <name>
  local out code
  out=$(npm view "$1" time --json 2>&1); code=$?
  if [ $code -ne 0 ]; then
    if echo "$out" | grep -q E404; then echo free; else echo "error: $(echo "$out" | grep -v '^\s*$' | head -2 | paste -sd' ' -)"; fi
    return
  fi
  printf '%s' "$out" | V="$V" node -e '
    let t; try { t = JSON.parse(require("fs").readFileSync(0, "utf8")); } catch (e) { console.log("error: npm view printed no JSON"); process.exit(); }
    if (!t || typeof t !== "object" || Array.isArray(t)) { console.log("error: npm view printed no time map"); process.exit(); }
    console.log(Object.prototype.hasOwnProperty.call(t, process.env.V) ? "used" : "free");'
}

check_unpublished_npm() {
  local pkg name state vers
  for pkg in sdk cli; do
    name=$(json "$ROOT/$pkg/package.json" 'j.name')
    state=$(npm_state "$name")
    case "$state" in
      free) ;;
      used)
        vers=$(npm view "$name@$V" version 2>/dev/null)
        if [ -n "$vers" ]; then fail "$name@$V is already on npm: a version can never be published twice (bump version.txt)"
        else fail "$name@$V was published to npm and unpublished: npm never lets a version be reused (bump version.txt)"
        fi ;;
      *) fail "couldn't ask npm about $name@$V: ${state#error: }" ;;
    esac
  done
}

central_code() { # <groupId> <artifactId> <version> -> HTTP status of its POM on Maven Central
  curl -s -o /dev/null -w '%{http_code}' "https://repo1.maven.org/maven2/${1//.//}/$2/$3/$2-$3.pom"
}

# Every coordinate at version.txt, the Gradle plugin's marker included: a marker already on Central would block the
# release as surely as a jar. An own-jar (the JavaFX host) at its own version may be there from an earlier release.
check_unpublished_maven() {
  local coords kind g a cv code
  coords=$(published_coords) || { fail "couldn't read the published coordinates from */build.gradle"; return; }
  while read -r kind g a cv _; do
    [ "$kind" = own-jar ] || cv=$V
    code=$(central_code "$g" "$a" "$cv")
    case "$kind:$code" in
      *:404) ;;
      own-jar:200) note "$g:$a:$cv is already on Maven Central: publish-maven.sh skips it if this build's jar is byte-identical, and fails if not (#311)" ;;
      *:200) fail "$g:$a:$cv is already on Maven Central: a version can never be published twice (bump version.txt, or resume the npm half only: scripts/README.md)" ;;
      *) fail "couldn't ask Maven Central about $g:$a:$cv (HTTP $code)" ;;
    esac
  done <<< "$coords"
}

check_published_maven() {
  local coords kind g a cv code
  coords=$(published_coords) || { fail "couldn't read the published coordinates from */build.gradle"; return; }
  while read -r kind g a cv _; do
    [ "$kind" = own-jar ] || cv=$V
    code=$(central_code "$g" "$a" "$cv")
    case "$code" in
      200) ;;
      404) fail "$g:$a:$cv is not on Maven Central: publish the jars before npm, which would advertise them" ;;
      *) fail "couldn't ask Maven Central about $g:$a:$cv (HTTP $code)" ;;
    esac
  done <<< "$coords"
}

# -------------------------------------------------------------------------------------------------------------- run

declare -A DONE=()
for c in "${EXPANDED[@]}"; do
  [ -n "${DONE[$c]:-}" ] && continue
  DONE[$c]=1
  CURRENT=$c
  before=$FAILED
  "check_${c//-/_}"
  if [ $FAILED -eq "$before" ]; then echo "check-release: ok   [$c]"; fi
done

if [ $FAILED -gt 0 ]; then
  echo "check-release: $FAILED problem(s) for version ${V:-<none>}" >&2
  exit 1
fi
echo "check-release: release-ready for version $V"
