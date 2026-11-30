#!/usr/bin/env bash
# check-release.sh: release-readiness check (#101, docs/decisions/101-release-check.md).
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
#   scaffold         a non-local `init` scaffold references only published coordinates
#                    at version.txt, and the SDK at exactly version.txt                  needs: CLI built
#   pack             `npm pack --dry-run` of sdk/ and cli/ ships what must ship, and
#                    nothing that mustn't                                                needs: SDK and CLI built
#   bridge-jar       the built bridge jar's BridgeInfo reports version.txt and TAKX      needs: ./gradlew :lib:build
#   runtime-jars     the runtime release and dev jars' RuntimeBuildInfo.VERSION          needs: ./gradlew :runtime:build
#   example-jar      the bridge inside the example plugin jar reports version.txt        needs: ./gradlew :example:build
#   unpublished      version.txt is not on npm or Maven Central yet (network; opt-in, for publish.yml: a version
#                    can never be published twice, rixau/atak-reactive#42)
# Groups: source = versions example-version sdk-dist cli-dist scaffold pack (no TAKX jars needed);
#         jars = bridge-jar runtime-jars example-jar; all = source + jars (the default). `unpublished` is never
#         in a group.
#
# --root DIR checks another tree (the tests use a fixture copy); the default is this checkout.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECKS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT="$(cd "$2" && pwd)" || exit 2; shift 2 ;;
    -h|--help) sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    -*) echo "check-release: unknown option $1" >&2; exit 2 ;;
    *) CHECKS+=("$1"); shift ;;
  esac
done

SOURCE_CHECKS=(versions example-version sdk-dist cli-dist scaffold pack)
JAR_CHECKS=(bridge-jar runtime-jars example-jar)
[ ${#CHECKS[@]} -eq 0 ] && CHECKS=(all)
EXPANDED=()
for c in "${CHECKS[@]}"; do
  case "$c" in
    source) EXPANDED+=("${SOURCE_CHECKS[@]}") ;;
    jars) EXPANDED+=("${JAR_CHECKS[@]}") ;;
    all) EXPANDED+=("${SOURCE_CHECKS[@]}" "${JAR_CHECKS[@]}") ;;
    versions|example-version|sdk-dist|cli-dist|scaffold|pack|bridge-jar|runtime-jars|example-jar|unpublished)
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
# (Central's release repository refuses it).
SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'
semver_problem() { # <value> -> prints the problem, or nothing
  if ! [[ "$1" =~ $SEMVER ]]; then echo "is \"$1\", not major.minor.patch[-pre.release]"
  elif [[ "${1,,}" == *snapshot* ]]; then echo "is \"$1\": a SNAPSHOT can't be published to Maven Central"
  fi
}

json() { # <file> <js expression on `j`> -> prints the value ('' when undefined)
  node -e 'const j = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"));
    const v = (0, eval)("(j) => " + process.argv[2])(j); process.stdout.write(v === undefined || v === null ? "" : String(v));' \
    "$1" "$2"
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

# The artifactIds the Gradle build publishes (what publish.yml publishes): every MavenPublication's artifactId.
published_artifacts() {
  grep -hoE "^\s*artifactId\s*=\s*'[^']+'" "$ROOT"/*/build.gradle 2>/dev/null | sed -E "s/.*'([^']+)'/\1/" | sort -u
}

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

  # gradle.properties: the line the CLI-owned takx-reactive.gradle builds against, and no mavenLocal.
  local prop; prop=$(sed -nE 's/^\s*takxReactive\.version\s*=\s*(\S*).*/\1/p' "$p/gradle.properties")
  [ "$prop" = "$V" ] || fail "the scaffold's gradle.properties has takxReactive.version=\"$prop\", expected \"$V\""
  grep -qE '^\s*takxReactive\.mavenLocal\s*=\s*true' "$p/gradle.properties" \
    && fail "a non-local scaffold sets takxReactive.mavenLocal=true"

  # Every dev.atakreactive coordinate the scaffold or the CLI (dev's takx-runtime-dev) references: published, and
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
      # takx-reactive.gradle's takxReactive.version, and dev's init script reading the same setting (build.ts).
      ''|'${takxReactiveVersion}'|'\${v.toString().trim()}'|"$V") ;;
      *) fail "the scaffold or CLI references $coord, not version $V" ;;
    esac
  done
  local need
  for need in takx-bridge takx-runtime; do
    grep -rqE "dev\.atakreactive:$need:" "$p" --exclude-dir=node_modules \
      || fail "the scaffold doesn't depend on dev.atakreactive:$need"
  done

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
  local license=PENDING
  [ -f "$ROOT/license.txt" ] && license=$(tr -d '[:space:]' < "$ROOT/license.txt")
  # License hook (#100 owns license.txt and the package.json fields): once a real license is set, LICENSE must ship.
  [ "$license" = PENDING ] && note "license.txt is PENDING (or absent): not requiring LICENSE in the tarballs yet (#100, #109)"

  local pkg list name must f rel
  for pkg in sdk cli; do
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
        must+=(dist/index.cjs "dist/templates/plugin/gradle/takx-reactive/takx-jars-${TAKX}.txt"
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
    # (TAKX jars are proprietary, docs/decisions/0000-ci-takx-jar.md).
    while IFS= read -r f; do
      case "$f" in
        dist/templates/wrapper/gradle/wrapper/gradle-wrapper.jar) continue ;;
      esac
      if [[ "$f" =~ (^|/)(__tests__|__snapshots__|tests?|fixtures)/ || "$f" =~ \.(test|spec)\.[cm]?[jt]sx?(\.map)?$ ]]; then
        fail "$pkg's npm package ships a test file: $f"
      elif [[ "$f" =~ (^|/)\.env($|\.) || "$f" =~ (^|/)\.npmrc$ ]]; then fail "$pkg's npm package ships $f"
      elif [[ "$f" =~ (^|/)takx/ ]]; then fail "$pkg's npm package ships the TAKX folder: $f"
      elif [[ "$f" =~ (^|/)node_modules/ ]]; then fail "$pkg's npm package ships node_modules: $f"
      elif [[ "$f" =~ ^src/ ]]; then fail "$pkg's npm package ships sources: $f"
      elif [[ "$f" =~ \.(tgz|jar|aar|war)$ ]]; then fail "$pkg's npm package ships an archive: $f"
      fi
    done < "$list"
  done
  rm -rf "$tmp"
}

bridge_reports() { # <jar> <what> -> checks BridgeInfo's output
  local out
  out=$(java -cp "$1" dev.atakreactive.takx.bridge.BridgeInfo 2>&1) || { fail "$2: BridgeInfo didn't run: $out"; return; }
  note "$1: $(echo "$out" | paste -sd' ' -)"
  echo "$out" | grep -qx "bridge=$V" || fail "$2 reports $(echo "$out" | grep '^bridge=' || echo 'no bridge='), version.txt is \"$V\""
  echo "$out" | grep -qx "takx=$TAKX" || fail "$2 reports $(echo "$out" | grep '^takx=' || echo 'no takx='), build.gradle's takxVersion is \"$TAKX\""
}

check_bridge_jar() {
  # The plain jar: not -sources/-javadoc (#71).
  local jar="$ROOT/lib/build/libs/takx-bridge-$V.jar"
  [ -f "$jar" ] || { fail "lib/build/libs/takx-bridge-$V.jar is missing: build it first (./gradlew :lib:build)"; return; }
  bridge_reports "$jar" "the bridge jar"
}

check_runtime_jars() {
  local jar what out
  for what in release dev; do
    jar="$ROOT/runtime/build/libs/plugin.takx-reactive-runtime-$V$([ $what = dev ] && echo -dev).jar"
    [ -f "$jar" ] || { fail "${jar#"$ROOT"/} is missing: build it first (./gradlew :runtime:build)"; continue; }
    # The runtime half of the bridge/runtime compatibility check (docs/decisions/9-runtime-compatibility-rule.md).
    out=$(javap -cp "$jar" -constants dev.atakreactive.takx.runtime.RuntimeBuildInfo 2>&1 | grep -E '\bVERSION\b')
    note "${jar#"$ROOT"/}: ${out## }"
    echo "$out" | grep -qF "VERSION = \"$V\";" || fail "the $what runtime jar's RuntimeBuildInfo has \"${out## }\", version.txt is \"$V\""
  done
}

check_example_jar() {
  local jars; jars=$(ls "$ROOT"/example/build/libs/plugin.takx-reactive-example-*.jar 2>/dev/null | grep -vE -- '-(sources|javadoc)\.jar$')
  if [ -z "$jars" ]; then fail "no example/build/libs/plugin.takx-reactive-example-*.jar: build it first (./gradlew :example:build)"; return; fi
  if [ "$(echo "$jars" | wc -l)" -ne 1 ]; then fail "more than one example jar: $(echo "$jars" | paste -sd' ' -)"; return; fi
  # The bridge a plugin ships is the copy merged into its jar.
  bridge_reports "$jars" "the bridge inside the example jar"
}

check_unpublished() {
  local name out a code
  for pkg in sdk cli; do
    name=$(json "$ROOT/$pkg/package.json" 'j.name')
    out=$(npm view "$name@$V" version 2>&1); code=$?
    if [ $code -eq 0 ] && [ -n "$out" ]; then fail "$name@$V is already on npm: a version can never be published twice (bump version.txt)"
    elif [ $code -ne 0 ] && ! echo "$out" | grep -q E404; then fail "couldn't ask npm about $name@$V: $(echo "$out" | head -2 | paste -sd' ' -)"
    fi
  done
  for a in $(published_artifacts); do
    code=$(curl -s -o /dev/null -w '%{http_code}' "https://repo1.maven.org/maven2/dev/atakreactive/$a/$V/$a-$V.pom")
    case "$code" in
      404) ;;
      200) fail "dev.atakreactive:$a:$V is already on Maven Central: a version can never be published twice (bump version.txt)" ;;
      *) fail "couldn't ask Maven Central about dev.atakreactive:$a:$V (HTTP $code)" ;;
    esac
  done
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
