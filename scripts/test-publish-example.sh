#!/usr/bin/env bash
set -euo pipefail

# Tests for publish-example.yml's scripts (#105), with no TAKX and no network:
#   - check-example-preview.sh on made-up jars (the example and the JavaFX host it runs on, #311): a clean set passes;
#     TAKX entries, TAKX jar names and hashes and the token are caught in the top-level jar, in a nested jar and in a
#     jar nested two levels down; a runtime jar, the example's dev jar, a dev-runtime example and a jar that isn't the
#     host (or is another host version) are refused;
#   - publish-example-release.sh against a stub `gh`: refuses while license.txt's java= is PENDING, never attaches to a tag
#     on another commit, replaces a preview, never replaces or re-uploads an existing example-v<version> release.
#   - publish-example-plan.sh in a made-up git history: an owner's push that bumps example/version.txt releases by
#     itself; anyone else's push or re-run, a PENDING licence, an unreadable base or no bump doesn't; dispatch, PRs.
#   - ac2-host-gate.sh (#364, #380) against scripts/test/fake-arsenal.py's read of the host package: every answer
#     (offered, another version, yanked, not CIV, 403, 404, 5xx, not JSON, unreachable), channel and plan mode.
# Runs in a copy of the scripts it needs, so takx/ can hold a made-up "TAKX jar" for the hash rule.

SRC="$(cd "$(dirname "$0")/.." && pwd)"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
R="$T/repo"
mkdir -p "$R/scripts" "$R/takx"
cp "$SRC/scripts/check-example-preview.sh" "$SRC/scripts/publish-example-release.sh" "$SRC/scripts/download-takx-jar.sh" "$R/scripts/"
# A synthetic TAKX jar list where download-takx-jar.sh puts the private one (#140).
unset TAKX_JAR_LIST
cat > "$R/takx/takx-jars-5.8.0.txt" <<'LIST'
takx-version 5.8.0
jar fake-takx-core-1.0.jar
 fake/takx/core/
 fake/takx/core/impl/
LIST
GUARD="$R/scripts/check-example-preview.sh"
PASS=0; FAILS=0
ok() { echo "ok: $1"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $1"; FAILS=$((FAILS + 1)); }

# A jar from a folder: jar <out> <dir>
mkjar() { (cd "$2" && rm -f "$1" && zip -qrX "$1" .); }
# A folder with a manifest line and one class: tree <dir> <manifest line>
tree() { rm -rf "$1"; mkdir -p "$1/META-INF" "$1/dev/atakreactive/x"; printf 'Manifest-Version: 1.0\n%s\n' "$2" > "$1/META-INF/MANIFEST.MF"
         echo class > "$1/dev/atakreactive/x/A.class"; }

# The made-up TAKX jar (its hash is "known" because it is in takx/).
tree "$T/takxjar" 'X: 1'; mkjar "$T/takx-fake.jar" "$T/takxjar"; cp "$T/takx-fake.jar" "$R/takx/fake-takx.jar"

# build_set <out dir> [hook]: example jar + JavaFX host jar (lib/outer.jar!/inner/deep.jar) + SHA256SUMS.
# hook is a function run on the trees before packing: $T/ex, $T/host, $T/outer, $T/deep; it may set HOST_NAME.
HOST_JAR=plugin.takx-reactive-javafx-1.0.0.jar
build_set() {
    local out=$1 hook=${2:-}
    HOST_NAME=$HOST_JAR
    tree "$T/ex" "$(printf 'Implementation-Version: 0.1.0-pr7+abc1234\nTAKX-Reactive-Model: bundled\nTAKX-Reactive-Runtime-Build: release')"
    tree "$T/host" 'TAKX-Reactive-JavaFX-Host-Version: 1.0.0'
    tree "$T/outer" 'X: outer'; tree "$T/deep" 'X: deep'
    [ -z "$hook" ] || "$hook"
    mkdir -p "$T/outer/inner" "$T/host/lib"
    mkjar "$T/outer/inner/deep.jar" "$T/deep"
    mkjar "$T/host/lib/outer.jar" "$T/outer"
    rm -rf "$out"; mkdir -p "$out"
    mkjar "$out/plugin.takx-reactive-example-0.1.0.jar" "$T/ex"
    mkjar "$out/$HOST_NAME" "$T/host"
    (cd "$out" && sha256sum plugin.takx-reactive-example-0.1.0.jar "$HOST_NAME" > SHA256SUMS)
}
guard_passes() { local log=$T/guard.log; if env "${@:2}" "$GUARD" "$T/set" > "$log" 2>&1; then ok "$1"; else bad "$1: $(tail -1 "$log")"; fi; }
guard_fails() { # name expected-message hook [env...]
    local log=$T/guard.log; build_set "$T/set" "$3"
    if env "${@:4}" "$GUARD" "$T/set" > "$log" 2>&1; then bad "$1: passed"; elif grep -qF -- "$2" "$log"; then ok "$1"
    else bad "$1: wrong message: $(tail -1 "$log")"; fi
}

build_set "$T/set"
guard_passes "clean set passes" FORBIDDEN_VALUE=s3cr3t-token EXPECT_EXAMPLE_VERSION=0.1.0-pr7+abc1234 EXPECT_HOST_VERSION=1.0.0
grep -q "$HOST_JAR: .* 2 nested jar(s) checked at any depth, no token" "$T/guard.log" \
    && ok "the guard reaches the jar two levels down" || bad "nested count: $(cat "$T/guard.log")"

h_ex_class() { mkdir -p "$T/ex/fake/takx/core/impl"; echo x > "$T/ex/fake/takx/core/impl/X.class"; }
h_outer_class() { mkdir -p "$T/outer/fake/takx/core/impl"; echo x > "$T/outer/fake/takx/core/impl/X.class"; }
h_deep_class() { mkdir -p "$T/deep/fake/takx/core/impl"; echo x > "$T/deep/fake/takx/core/impl/X.class"; }
h_deep_name() { mkdir -p "$T/deep/lib"; echo x > "$T/deep/lib/x"; (cd "$T/deep/lib" && zip -qX fake-takx-core-1.0.jar x) && rm "$T/deep/lib/x"; }
h_deep_compile_name() { mkdir -p "$T/deep/lib"; echo x > "$T/deep/lib/x"; (cd "$T/deep/lib" && zip -qX platform-5.8.0.jar x) && rm "$T/deep/lib/x"; }
h_deep_hash() { mkdir -p "$T/deep/lib"; cp "$T/takx-fake.jar" "$T/deep/lib/innocent.jar"; }
h_outer_hash() { mkdir -p "$T/host/lib"; cp "$T/takx-fake.jar" "$T/host/lib/innocent.jar"; }
h_ex_token() { echo "const t = 's3cr3t-token'" > "$T/ex/leak.js"; }
h_outer_token() { echo "s3cr3t-token" > "$T/outer/leak.txt"; }
h_deep_token() { echo "s3cr3t-token" > "$T/deep/leak.txt"; }

guard_fails "TAKX class in the example jar" "has entries in 1 TAKX directories" h_ex_class
guard_fails "TAKX class in a nested jar" "outer.jar has entries in 1 TAKX directories" h_outer_class
guard_fails "TAKX class two levels down" "outer.jar!/inner/deep.jar has entries in 1 TAKX directories" h_deep_class
guard_fails "listed TAKX jar name two levels down" "bundles a jar named like one TAKX ships" h_deep_name
grep -qF 'fake-takx-core' "$T/guard.log" && bad "  ...printed the listed name" || ok "  ...without printing the listed name"
guard_fails "compile jar name two levels down" "bundles a TAKX jar" h_deep_compile_name
guard_fails "TAKX class two levels down, directory not printed" "has entries in 1 TAKX directories" h_deep_class
grep -qF 'fake/takx' "$T/guard.log" && bad "  ...printed the listed directory" || ok "  ...without printing the listed directory"
guard_fails "TAKX jar hash one level down" "lib/innocent.jar is a TAKX jar" h_outer_hash
guard_fails "TAKX jar hash two levels down" "deep.jar!/lib/innocent.jar is a TAKX jar" h_deep_hash
guard_fails "token in the example jar" "plugin.takx-reactive-example-0.1.0.jar contains the CI token" h_ex_token FORBIDDEN_VALUE=s3cr3t-token
guard_fails "token in a nested jar" "lib/outer.jar contains the CI token" h_outer_token FORBIDDEN_VALUE=s3cr3t-token
guard_fails "token two levels down" "inner/deep.jar contains the CI token" h_deep_token FORBIDDEN_VALUE=s3cr3t-token
guard_fails "wrong example version" "manifest says" "" EXPECT_EXAMPLE_VERSION=0.1.0
# The split model (#309, #311): the example and the JavaFX host, never a runtime jar or a test-hook build.
h_dev_runtime() { tree "$T/ex" "$(printf 'Implementation-Version: 0.1.0-pr7+abc1234\nTAKX-Reactive-Runtime-Build: dev')"; }
guard_fails "an example bundling the dev runtime" "doesn't bundle a release-build runtime" h_dev_runtime
h_not_host() { tree "$T/host" 'X: 1'; }
guard_fails "a host-named jar that isn't the host" "is not the JavaFX host" h_not_host
h_host_renamed() { HOST_NAME=plugin.takx-reactive-javafx-1.0.1.jar; }
guard_fails "a host whose name and manifest disagree" "says host version 1.0.0" h_host_renamed
guard_fails "another host version than expected" "is host 1.0.0, expected 1.0.1" "" EXPECT_HOST_VERSION=1.0.1
h_runtime_instead() { HOST_NAME=plugin.takx-reactive-runtime-0.1.0.jar; }
guard_fails "a runtime jar instead of the host" "is a runtime jar" h_runtime_instead
build_set "$T/set"; cp "$T/set/$HOST_JAR" "$T/set/plugin.takx-reactive-runtime-0.3.0.jar"
"$GUARD" "$T/set" > "$T/guard.log" 2>&1 && bad "a runtime jar beside the host passed" \
    || { grep -qF 'is a runtime jar' "$T/guard.log" && ok "a runtime jar beside the host refused" || bad "runtime beside host: $(tail -1 "$T/guard.log")"; }
build_set "$T/set"; mv "$T/set/plugin.takx-reactive-example-0.1.0.jar" "$T/set/plugin.takx-reactive-example-0.1.0-dev.jar"
(cd "$T/set" && sha256sum plugin.takx-reactive-example-0.1.0-dev.jar "$HOST_JAR" > SHA256SUMS)
"$GUARD" "$T/set" > "$T/guard.log" 2>&1 && bad "the example's dev jar passed" \
    || { grep -qF "example's dev build" "$T/guard.log" && ok "the example's dev jar refused" || bad "dev jar: $(tail -1 "$T/guard.log")"; }
build_set "$T/set"; rm "$T/set/$HOST_JAR"; (cd "$T/set" && sha256sum plugin.takx-reactive-example-0.1.0.jar > SHA256SUMS)
"$GUARD" "$T/set" > "$T/guard.log" 2>&1 && bad "a set without the host passed" \
    || { grep -qF 'expected one example jar, one JavaFX host jar' "$T/guard.log" && ok "a set without the host refused" || bad "no host: $(tail -1 "$T/guard.log")"; }
build_set "$T/set"; cp "$T/takx-fake.jar" "$T/set/platform-5.8.0.jar"
"$GUARD" "$T/set" > "$T/guard.log" 2>&1 && bad "extra file passed" || ok "extra file refused"

rm "$R/takx/takx-jars-5.8.0.txt"; build_set "$T/set"
"$GUARD" "$T/set" > "$T/guard.log" 2>&1 && bad "no TAKX jar list passed" || { grep -qF 'no TAKX jar list at' "$T/guard.log" && ok "no TAKX jar list: fails and says how to get it" || bad "no list: $(tail -1 "$T/guard.log")"; }
printf 'takx-version 5.8.0\njar fake-takx-core-1.0.jar\n fake/takx/core/impl/\n' > "$T/elsewhere.txt"
build_set "$T/set" h_ex_class
TAKX_JAR_LIST="$T/elsewhere.txt" "$GUARD" "$T/set" > "$T/guard.log" 2>&1 && bad "TAKX_JAR_LIST ignored" || ok "TAKX_JAR_LIST points at the list"

# --- check-host-on-central.sh (#311): the kit's host vs Maven Central (a file:// fixture) ---------------------------
mkdir -p "$R/javafx-host" "$R/lib" "$R/runtime" "$R/gradle-plugin"
cp "$SRC/scripts/check-host-on-central.sh" "$SRC/scripts/publish-maven.sh" "$SRC/scripts/publish-coords.sh" "$R/scripts/"
cp "$SRC/version.txt" "$R/"; echo 1.0.0 > "$R/javafx-host/version.txt"
for d in javafx-host lib runtime gradle-plugin; do cp "$SRC/$d/build.gradle" "$R/$d/"; done
HC="$R/central"; HJ="$T/host-check/plugin.takx-reactive-javafx-1.0.0.jar"
mkdir -p "$(dirname "$HJ")"; printf 'PK host bytes' > "$HJ"
hcheck() { # name expect(ok|fail:<msg>) [--dry-run] [jar]
    local log=$T/hc.log
    if CENTRAL_REPO_URL="file://$HC" "$R/scripts/check-host-on-central.sh" "${4:-$HJ}" ${3:+"$3"} > "$log" 2>&1; then
        [ "$2" = ok ] && ok "$1" || bad "$1: passed"
    else
        [ "$2" != ok ] && grep -qF -- "${2#fail:}" "$log" && ok "$1" || bad "$1: $(tail -2 "$log" | tr '\n' ' ')"
    fi
}
central_host() { # <content>: Central holds takx-javafx 1.0.0 with these bytes
    local d="$HC/dev/atakreactive/takx-javafx/1.0.0"; rm -rf "$HC"; mkdir -p "$d"
    printf '%s' "$1" > "$d/takx-javafx-1.0.0.jar"; echo '<project/>' > "$d/takx-javafx-1.0.0.pom"
    sha1sum "$d/takx-javafx-1.0.0.jar" | cut -d' ' -f1 > "$d/takx-javafx-1.0.0.jar.sha1"
    sha256sum "$d/takx-javafx-1.0.0.jar" | cut -d' ' -f1 > "$d/takx-javafx-1.0.0.jar.sha256"
}
rm -rf "$HC"; mkdir -p "$HC"
hcheck "host version not on Central: ok" ok --dry-run
central_host 'PK host bytes'; hcheck "host on Central byte-identical: ok" ok
central_host 'PK other bytes'; hcheck "host on Central with other bytes: refused" "fail:with other bytes" ""
hcheck "... in a preview (--dry-run) too" "fail:with other bytes" --dry-run
cp "$HJ" "$T/plugin.takx-reactive-javafx-1.0.1.jar"
hcheck "a host named for another version than javafx-host/version.txt: refused" "fail:is not plugin.takx-reactive-javafx-1.0.0.jar" "" "$T/plugin.takx-reactive-javafx-1.0.1.jar"
# --require-on-central (#360): only a host version Central already holds, byte-identical.
hcheck_rc() { # name expected-exit message|'' args...
    local name=$1 want=$2 msg=$3 log=$T/hc.log rc=0; shift 3
    CENTRAL_REPO_URL="file://$HC" "$R/scripts/check-host-on-central.sh" "$HJ" "$@" > "$log" 2>&1 || rc=$?
    if [ "$rc" = "$want" ] && { [ -z "$msg" ] || grep -qF -- "$msg" "$log"; }; then ok "$name"
    else bad "$name: exit $rc, $(tail -2 "$log" | tr '\n' ' ')"; fi
}
rm -rf "$HC"; mkdir -p "$HC"
hcheck_rc "--require-on-central: a host version not on Central is refused, exit 3" 3 "is not on Maven Central yet" --require-on-central
hcheck_rc "... a dry run only warns" 0 "A real upload would stop here" --dry-run --require-on-central
hcheck_rc "... options in either order" 0 "A real upload would stop here" --require-on-central --dry-run
central_host 'PK host bytes'
hcheck_rc "--require-on-central: the host on Central byte-identical passes" 0 "byte-identical" --require-on-central
central_host 'PK other bytes'
hcheck_rc "--require-on-central: other bytes on Central fail with exit 1, not 3" 1 "with other bytes" --require-on-central
hcheck_rc "an unknown option is refused" 2 "unknown argument --bogus" --bogus

# --- ac2-host-gate.sh (#364, #380): the ac2 job's mode, against a stand-in for AC2's version list -----------------
# Every answer x channel x plan mode. The read is anonymous, of the platform's host package.
G="$T/gate"; mkdir -p "$G/scripts" "$G/fake"
cp "$SRC/scripts/ac2-host-gate.sh" "$G/scripts/"
python3 "$SRC/scripts/test/fake-arsenal.py" "$G/fake" & FAKE_PID=$!
trap 'kill "$FAKE_PID" 2>/dev/null || true; rm -rf "$T"' EXIT
for _ in $(seq 1 50); do [ -f "$G/fake/port" ] && break; sleep 0.1; done
[ -f "$G/fake/port" ] || { echo "fake Arsenal C2 did not start"; exit 1; }
GURL="http://127.0.0.1:$(cat "$G/fake/port")/api"
# A version list as AC2 answers it (the shape of the platform's runtime package): host <version>, flavor, yanked flags.
host_list() { # <jar version> [flavor] [artifact yanked] [release yanked]
    printf '{"versions":[{"release":"1","versionCode":null,"head":true,"versionName":"%s","channel":"release","channels":["release"],"currentOn":["release"],"publishedAt":"2026-12-20T00:00:00.000Z","releaseNotes":"","artifacts":[{"id":"takx-jar-civ-3.0.0","versionCode":null,"versionName":"%s","platform":"takx","format":"jar","minTakx":"3.0.0","flavor":"%s","sizeBytes":1,"sha256":"00","loadability":"ok","signing":"unsigned","yanked":%s,"deploymentName":"plugin.takx-reactive-javafx-%s.jar","dependencies":[]}],"yanked":%s}],"total":1}' \
        "$1" "$1" "${2:-CIV}" "${3:-false}" "$1" "${4:-false}"
}
answer_get() { echo "$1" > "$G/fake/get-status"; printf '%s' "$2" > "$G/fake/get-response"; rm -f "$G/fake/get-request.json"; }
gate() { # mode channel [host version]: runs the gate (with $GATE, default the copy); sets G_RC, G_OUT, G_LOG.
    : > "$G/out"; G_RC=0
    ARSENAL_URL="${GATE_URL:-$GURL}" ARSENAL_TOKEN=must-not-be-sent AC2_GATE_RETRIES=0 GITHUB_OUTPUT="$G/out" \
        "${GATE:-$G/scripts/ac2-host-gate.sh}" --mode "$1" --channel "$2" --host-version "${3-1.0.0}" > "$G/log" 2>&1 || G_RC=$?
    G_OUT=$(cat "$G/out"); G_LOG=$(cat "$G/log")
}
gout() { sed -n "s/^$1=//p" "$G/out"; }
# scenario: <name> <offered|absent|unknown> <get status> <get body>
scenarios=(
  "the host at this version|offered|200|$(host_list 1.0.0)"
  "only another host version|absent|200|$(host_list 1.0.1)"
  "the host, its artifact yanked|absent|200|$(host_list 1.0.0 CIV true)"
  "the host, its release yanked|absent|200|$(host_list 1.0.0 CIV false true)"
  "the host, a GOV build only|absent|200|$(host_list 1.0.0 GOV)"
  "an empty version list|absent|200|{\"versions\":[],\"total\":0}"
  "403 not_a_member (no package yet, or no public channel)|absent|403|{\"error\":\"not_a_member\"}"
  "404|absent|404|{\"error\":\"not_found\"}"
  "a 503|unknown|503|{\"error\":\"unavailable\"}"
  "200 that isn't a version list|unknown|200|<html>portal</html>"
)
for sc in "${scenarios[@]}"; do
  IFS='|' read -r what found status body <<< "$sc"
  for mode in publish dry-run; do
    for ch in alpha rc release; do
      answer_get "$status" "$body"
      gate "$mode" "$ch"
      name="gate: $mode plan, $ch, AC2 answers $what"
      [ "$(jq -r '.path' "$G/fake/get-request.json" 2>/dev/null)" = /api/plugins/com.arsenalc2.takx.javafx/versions ] \
        && [ "$(jq -r '.authorization' "$G/fake/get-request.json")" = null ] \
        || bad "$name: read $(cat "$G/fake/get-request.json" 2>/dev/null), not an anonymous GET of the host's versions"
      if [ "$found" = offered ]; then want=$mode
      elif [ "$mode" = dry-run ]; then want=dry-run-warned
      elif [ "$ch" = release ]; then want=fail3
      else want=downgrade; fi
      case "$want" in
        fail3)
          if [ "$G_RC" = 3 ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"::error title=JavaFX host not on Arsenal C2::"* ]]; then
            ok "$name: fails with exit 3, no mode"
          else bad "$name: want exit 3 and no output: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
        downgrade)
          w=$([ "$found" = absent ] && echo "doesn't offer the JavaFX host 1.0.0" || echo "couldn't tell whether Arsenal C2 offers the JavaFX host 1.0.0")
          if [ "$G_RC" = 0 ] && [ "$(gout mode)" = dry-run ] && [[ "$(gout reason)" == *"$w"*"upload to $ch is a dry run"* ]] \
             && [[ "$G_LOG" == *"::notice title=Arsenal C2 dry run::"* ]]; then
            ok "$name: a dry run, with the reason"
          else bad "$name: want a dry run with a reason: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
        dry-run-warned)
          if [ "$G_RC" = 0 ] && [ "$(gout mode)" = dry-run ] && [ -z "$(gout reason)" ] \
             && [[ "$G_LOG" == *"::warning title=Arsenal C2 host::"* ]]; then
            ok "$name: stays a dry run, with a warning"
          else bad "$name: want a dry run and a warning: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
        *)
          if [ "$G_RC" = 0 ] && [ "$(gout mode)" = "$want" ] && [ -z "$(gout reason)" ] && [[ "$G_LOG" != *"::warning"* ]]; then
            ok "$name: $want"
          else bad "$name: want $want: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
      esac
    done
  done
done
for mode in publish dry-run; do
  for ch in rc release; do
    GATE_URL="http://127.0.0.1:9/api" gate "$mode" "$ch"
    case "$mode:$ch" in
      publish:release) [ "$G_RC" = 3 ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"couldn't tell"* ]] \
        && ok "gate: AC2 unreachable, publish on release: fails with exit 3" || bad "gate: unreachable release: exit $G_RC, '$G_OUT', '$G_LOG'" ;;
      publish:rc) [ "$G_RC" = 0 ] && [ "$(gout mode)" = dry-run ] && [[ "$(gout reason)" == *"couldn't tell"*"request failed"* ]] \
        && ok "gate: AC2 unreachable, publish on rc: a dry run, saying it couldn't tell" || bad "gate: unreachable rc: exit $G_RC, '$G_OUT', '$G_LOG'" ;;
      *) [ "$G_RC" = 0 ] && [ "$(gout mode)" = dry-run ] && [ -z "$(gout reason)" ] \
        && ok "gate: AC2 unreachable, dry-run plan on $ch: stays a dry run" || bad "gate: unreachable dry run: exit $G_RC, '$G_OUT'" ;;
    esac
  done
done
answer_get 200 "$(host_list 1.0.0)"
ARSENAL_HOST_PACKAGE=com.example.host gate publish alpha
[ "$(jq -r '.path' "$G/fake/get-request.json")" = /api/plugins/com.example.host/versions ] && [ "$(gout mode)" = publish ] \
    && ok "gate: ARSENAL_HOST_PACKAGE names the package read" || bad "gate: package override: $(cat "$G/fake/get-request.json")"
refused() { # name: the last gate run was refused before any read, writing nothing
  [ "$G_RC" = 2 ] && [ -z "$G_OUT" ] && [ ! -f "$G/fake/get-request.json" ] && ok "gate: $1 is refused before the read" \
    || bad "gate: $1: exit $G_RC, out '$G_OUT', read $(cat "$G/fake/get-request.json" 2>/dev/null)"
}
answer_get 200 "$(host_list 1.0.0)"; gate publish beta; refused "a channel the plan never sets"
answer_get 200 "$(host_list 1.0.0)"; gate Publish alpha; refused "an unknown mode"
answer_get 200 "$(host_list 1.0.0)"; gate none alpha; refused "mode none"
answer_get 200 "$(host_list 1.0.0)"; gate '' alpha; refused "an empty --mode"
answer_get 200 "$(host_list 1.0.0)"; ARSENAL_HOST_PACKAGE='com.x/../y' gate publish alpha; refused "a host package that isn't a package name"
answer_get 200 "$(host_list 1.0.0)"; GATE_URL='http://127.0.0.1:1/api?x=1' gate publish alpha; refused "an ARSENAL_URL with a query"
answer_get 200 "$(host_list 1.0.0)"; : > "$G/out"; G_RC=0
"$G/scripts/ac2-host-gate.sh" --mode publish --channel alpha --host-version 1.0.0 --publish-host true > "$G/log" 2>&1 || G_RC=$?
G_OUT=$(cat "$G/out"); refused "the removed --publish-host"
for v in 1.0 1.0.0-rc 01.0.0 1.0.0.1 x.y.z '' $'1.0.0\nmode=publish'; do
  answer_get 200 "$(host_list 1.0.0)"; gate publish alpha "$v"; refused "host version '$(printf '%s' "$v" | tr '\n' ' ')' (not x.y.z)"
done
# The output guard on its own: a copy without the version check, so a newline reaches the reason.
sed '/^\[\[ "\$HV" =~ \$SEMVER \]\]/d' "$G/scripts/ac2-host-gate.sh" > "$G/scripts/ac2-host-gate-nover.sh"
chmod +x "$G/scripts/ac2-host-gate-nover.sh"
if cmp -s "$G/scripts/ac2-host-gate.sh" "$G/scripts/ac2-host-gate-nover.sh"; then bad "gate: the version check line wasn't found to remove"
else
  answer_get 403 '{"error":"not_a_member"}'
  GATE="$G/scripts/ac2-host-gate-nover.sh" gate publish rc $'1.0.0\nmode=publish'
  [ "$G_RC" = 2 ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"line break"* ]] \
      && ok "gate: without the version check, an output value with a line break still writes nothing" \
      || bad "gate: output guard: exit $G_RC, out '$G_OUT', log '$G_LOG'"
fi

# --- publish-example-release.sh against a stub gh -------------------------------------------------------------------
# State: $S/tags/<tag> holds its commit; $S/rel/<tag>/ holds the assets. Every call is logged to $S/calls.
S="$T/gh"; mkdir -p "$T/bin"
cat > "$T/bin/gh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
S=$GH_STUB; echo "gh $*" >> "$S/calls"
case "$1 $2" in
  "api repos/"*)
    path=${2#repos/*/*/}
    case "$path" in
      git/matching-refs/tags/*) t=${path#git/matching-refs/tags/}; [ -f "$S/tags/$t" ] && echo "commit $(cat "$S/tags/$t")"; exit 0 ;;
      *) echo "stub: unexpected api $2" >&2; exit 9 ;;
    esac ;;
  "release view") [ -d "$S/rel/$3" ] || exit 1
    if [[ "$*" == *assets* ]]; then ls "$S/rel/$3"; fi ;;
  "release delete") rm -rf "${S:?}/rel/$3"; [[ "$*" == *--cleanup-tag* ]] && rm -f "$S/tags/$3"; true ;;
  "release create") t=$3; shift 3; target=""; files=()
    while [ $# -gt 0 ]; do case "$1" in --target) target=$2; shift 2 ;; --title|--notes-file) shift 2 ;; --*) shift ;; *) files+=("$1"); shift ;; esac; done
    # Like GitHub: an existing tag keeps its commit, whatever --target says.
    [ -f "$S/tags/$t" ] || echo "$target" > "$S/tags/$t"
    mkdir -p "$S/rel/$t"; for f in "${files[@]}"; do cp "$f" "$S/rel/$t/"; done ;;
  "release upload") t=$3; shift 3; for f in "$@"; do [ "$f" = --clobber ] || cp "$f" "$S/rel/$t/"; done ;;
  "release edit") ;;
  *) echo "stub: unexpected gh $*" >&2; exit 9 ;;
esac
STUB
chmod +x "$T/bin/gh"
A=$(printf 'a%.0s' {1..40}); B=$(printf 'b%.0s' {1..40})
echo "x" > "$T/notes.md"; printf 'java=GPL-3.0-only\nsdk=MIT\ncli=MIT\n' > "$T/license-ok"
printf 'java=PENDING\nsdk=MIT\ncli=MIT\n' > "$T/license-pending"
echo PENDING > "$T/license-old"   # #100's single-value format: no java= line, so no release
build_set "$T/set"
publish() { # name expect(ok|fail:<msg>) license mode tag sha
    local log=$T/pub.log
    if PATH="$T/bin:$PATH" GH_STUB=$S GH_REPO=o/r LICENSE_FILE="$T/$3" MODE=$4 TAG=$5 SHA=$6 DIR="$T/set" TITLE=t \
        NOTES="$T/notes.md" "$R/scripts/publish-example-release.sh" > "$log" 2>&1; then
        [ "$2" = ok ] && ok "$1" || bad "$1: published"
    else
        [ "$2" != ok ] && grep -qF -- "${2#fail:}" "$log" && ok "$1" || bad "$1: $(tail -2 "$log" | tr '\n' ' ')"
    fi
}
reset_gh() { rm -rf "$S"; mkdir -p "$S/tags" "$S/rel"; : > "$S/calls"; }

reset_gh; publish "PENDING licence: no pre-release" "fail:license.txt's java= is 'PENDING'" license-pending preview example-preview-pr7 "$A"
[ ! -s "$S/calls" ] && ok "PENDING licence: gh never called" || bad "PENDING licence called gh: $(cat "$S/calls")"
reset_gh; publish "PENDING licence: no release" "fail:license.txt's java= is 'PENDING'" license-pending release example-v0.1.0 "$A"
reset_gh; publish "no java= line: no release" "fail:license.txt's java= is 'missing'" license-old release example-v0.1.0 "$A"
reset_gh; publish "preview created" ok license-ok preview example-preview-pr7 "$A"
[ "$(cat "$S/tags/example-preview-pr7")" = "$A" ] && [ "$(ls "$S/rel/example-preview-pr7" | wc -l)" = 3 ] && ok "preview tag at head, 3 assets" || bad "preview state"
publish "preview replaced on the next push" ok license-ok preview example-preview-pr7 "$B"
[ "$(cat "$S/tags/example-preview-pr7")" = "$B" ] && ok "replaced preview's tag moved to the new head" || bad "replaced preview tag"
reset_gh; echo "$A" > "$S/tags/example-preview-pr7"
publish "preview: stray tag on another commit, no release" "fail:without a release; not attaching" license-ok preview example-preview-pr7 "$B"
[ ! -d "$S/rel/example-preview-pr7" ] && ok "  ...and nothing was created" || bad "created a release on a stray tag"
reset_gh; echo "$A" > "$S/tags/example-v0.1.0"
publish "release: tag on another commit, no release" "fail:bump example/version.txt" license-ok release example-v0.1.0 "$B"
[ ! -d "$S/rel/example-v0.1.0" ] && ok "  ...and nothing was created" || bad "created a release on another commit's tag"
reset_gh; publish "release created" ok license-ok release example-v0.1.0 "$A"
[ "$(cat "$S/tags/example-v0.1.0")" = "$A" ] && [ "$(ls "$S/rel/example-v0.1.0" | wc -l)" = 3 ] && ok "  ...tag at the commit, 3 assets" || bad "release state"
: > "$S/calls"
publish "release run again at its own commit: refused" "fail:release example-v0.1.0 already exists" license-ok release example-v0.1.0 "$A"
grep -qE "release (upload|edit|create|delete)" "$S/calls" && bad "  ...but it changed the release: $(cat "$S/calls")" || ok "  ...and the release was left alone"
publish "release run again from another commit: refused" "fail:bump example/version.txt" license-ok release example-v0.1.0 "$B"
grep -qE "release (upload|edit|create|delete)" "$S/calls" && bad "  ...but it changed the release: $(cat "$S/calls")" || ok "  ...and the release was left alone"
reset_gh; echo "$A" > "$S/tags/example-v0.1.0"
publish "release: tag at its own commit, no release yet (a half-done create): created" ok license-ok release example-v0.1.0 "$A"
reset_gh; publish "mode/tag mismatch" "fail:can't publish tag" license-ok release example-preview-pr7 "$A"

# --- publish-example-plan.sh in a made-up history ---------------------------------------------------------------------
# P: main at 0.2.0 (C0), the bump to 0.3.0 (C1), a follow-up commit (C2). L: the same with java=PENDING.
PLAN="$SRC/scripts/publish-example-plan.sh"
gitc() { git -C "$1" -c user.name=t -c user.email=t@example.invalid -c commit.gpgsign=false "${@:2}"; }
history() { # <dir> <java licence>
    rm -rf "$1"; mkdir -p "$1/example" "$1/javafx-host"; git init -q -b main "$1"
    printf 'java=%s\nsdk=MIT\ncli=MIT\n' "$2" > "$1/license.txt"; echo 1.0.0 > "$1/javafx-host/version.txt"
    echo 0.2.0 > "$1/example/version.txt"; gitc "$1" add -A; gitc "$1" commit -qm c0
    echo 0.3.0 > "$1/example/version.txt"; gitc "$1" commit -qam c1
    echo x > "$1/other"; gitc "$1" add -A; gitc "$1" commit -qm c2
}
P="$T/plan-ok"; L="$T/plan-pending"; history "$P" GPL-3.0-only; history "$L" PENDING
C0=$(git -C "$P" rev-parse HEAD~2); C1=$(git -C "$P" rev-parse HEAD~1); L0=$(git -C "$L" rev-parse HEAD~2)
ZERO=$(printf '0%.0s' {1..40})
# plan <dir> <commit to check out> VAR=value...: runs the plan there; PO holds its outputs, PLOG its log, PRC the exit.
plan() {
    local dir=$1 at=$2; shift 2
    git -C "$dir" checkout -q "$at"; PO="$T/plan.out"; PLOG="$T/plan.log"; : > "$PO"
    (cd "$dir" && env -i PATH="$PATH" HOME="$T" GITHUB_OUTPUT="$PO" HAS_TOKEN=true OWNER=rixau ACTOR=rixau \
        PUSHER=rixau REF=refs/heads/main "$@" "$PLAN") > "$PLOG" 2>&1 && PRC=0 || PRC=$?
}
o() { sed -n "s/^$1=//p" "$PO" | tail -1; }
expect() { # <name> <want: k=v,k=v...> [log substring]
    local name=$1 kv k v miss=""
    IFS=, read -ra kv <<< "$2"
    [ "$PRC" = 0 ] || miss="exit $PRC"
    for k in "${kv[@]}"; do v=${k#*=}; k=${k%%=*}; [ "$(o "$k")" = "$v" ] || miss="$miss $k=$(o "$k") (want $v)"; done
    [ -z "${3:-}" ] || grep -qF -- "$3" "$PLOG" || miss="$miss no '$3' in the log"
    [ -z "$miss" ] && ok "plan: $name" || bad "plan: $name:$miss; $(tr '\n' ' ' < "$PLOG" | head -c 600)"
}
PUSH=(EVENT=push)
plan "$P" main "${PUSH[@]}" BEFORE="$C0"
expect "owner's push that bumps the version: release" mode=release,release=true,tag=example-v0.3.0,ac2=publish,ac2-channel=release,license=GPL-3.0-only "release example-v0.3.0"
plan "$P" "$C1" "${PUSH[@]}" BEFORE="$C0"
expect "owner's push of the bump alone: release" mode=release,release=true,tag=example-v0.3.0
plan "$P" main "${PUSH[@]}" BEFORE="$C0" ACTOR=someone PUSHER=someone
expect "someone else's push that bumps the version: build only" mode=release,release=false,tag=example-v0.3.0 "Only a push by rixau releases by itself"
grep -qF "rixau can run Publish example on main with dry-run off to release example-v0.3.0" "$PLOG" && ok "  ...and the notice says how to release it" || bad "  ...no by-hand notice: $(cat "$PLOG")"
plan "$P" main "${PUSH[@]}" BEFORE="$C0" ACTOR=someone
expect "the owner's push re-run by someone else: build only" mode=release,release=false "Only a push by rixau"
plan "$P" main "${PUSH[@]}" BEFORE="$C0" PUSHER=someone
expect "someone else's push re-run by the owner: build only" mode=release,release=false "Only a push by rixau"
plan "$L" main "${PUSH[@]}" BEFORE="$L0"
expect "owner's push with java=PENDING: no release, AC2 dry run" mode=release,release=false,ac2=dry-run,license=PENDING "java= is PENDING"
plan "$P" main "${PUSH[@]}" BEFORE="$C1"
expect "owner's push that doesn't change the version: nothing" mode=none,release=false,ac2=none "still 0.3.0"
plan "$P" main "${PUSH[@]}" BEFORE="$ZERO"
expect "owner's push whose base can't be read: build only" mode=release,release=false "base can't be read"
plan "$P" main "${PUSH[@]}" BEFORE="$C0" REF=refs/heads/other
expect "owner's push to another branch: build only" mode=release,release=false "from main only"
plan "$P" main "${PUSH[@]}" BEFORE="$C0" HAS_TOKEN=false
expect "no CI_SDK_TOKEN: nothing" mode=none,release=false,ac2=none
DISPATCH=(EVENT=workflow_dispatch BEFORE=)
plan "$P" main "${DISPATCH[@]}" DRY_RUN=true
expect "owner's dispatch dry run: build only" mode=release,release=false,ac2=dry-run,tag=example-v0.3.0
plan "$P" main "${DISPATCH[@]}" DRY_RUN=true ACTOR=someone PUSHER=someone
expect "someone else's dispatch dry run: build only" mode=release,release=false,ac2=dry-run
plan "$P" main "${DISPATCH[@]}" DRY_RUN=false
expect "owner's dispatch with dry-run off on main: release" mode=release,release=true,ac2=publish,tag=example-v0.3.0
plan "$P" main "${DISPATCH[@]}" DRY_RUN=false ACTOR=someone PUSHER=someone
[ "$PRC" != 0 ] && grep -qF "Only rixau may publish" "$PLOG" && ! grep -q '^release=true' "$PO" && ok "plan: someone else's dispatch with dry-run off: refused" || bad "plan: someone else's real dispatch: exit $PRC, $(cat "$PO")"
plan "$P" main "${DISPATCH[@]}" DRY_RUN=false REF=refs/heads/release/x
[ "$PRC" != 0 ] && grep -qF "from main only" "$PLOG" && ! grep -q '^release=true' "$PO" && ok "plan: owner's dispatch with dry-run off off main: refused" || bad "plan: real dispatch off main: exit $PRC, $(cat "$PO")"
PRS=(EVENT=pull_request ACTION=synchronize PR=7)
plan "$P" main "${PRS[@]}" BEFORE="$C0"
expect "PR that bumps the version: rc pre-release" mode=rc,release=true,ac2=publish,ac2-channel=rc,tag=example-preview-pr7
plan "$P" main "${PRS[@]}" BEFORE="$C1"
expect "PR that doesn't: preview pre-release" mode=preview,release=true,ac2-channel=alpha
plan "$L" main "${PRS[@]}" BEFORE="$L0"
expect "PR with java=PENDING: artifact only" mode=rc,release=false,ac2=dry-run
plan "$P" main EVENT=pull_request ACTION=closed PR=7 BEFORE="$C0"
expect "PR closed: cleanup" mode=cleanup,release=false,tag=example-preview-pr7

echo "test-publish-example: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
