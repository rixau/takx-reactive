#!/usr/bin/env bash
set -euo pipefail

# Tests for publish-example.yml's scripts (#105), with no TAKX and no network:
#   - check-example-preview.sh on made-up jars (the example and the JavaFX host it runs on, #311): a clean set passes;
#     TAKX entries, TAKX jar names and hashes and the token are caught in the top-level jar, in a nested jar and in a
#     jar nested two levels down; a runtime jar, the example's dev jar, a dev-runtime example and a jar that isn't the
#     host (or is another host version) are refused;
#   - publish-example-release.sh against a stub `gh`: refuses while license.txt's java= is PENDING, never attaches to a tag
#     on another commit, replaces a preview, re-uploads a release only at its own commit.
#   - ac2-host-gate.sh (#364) against a stub check-host-on-central.sh: every exit, channel, plan mode and
#     vars.AC2_PUBLISH_HOST setting.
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
# --require-on-central (#360, the Arsenal C2 host upload): only a host version Central already holds, byte-identical.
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

# --- ac2-host-gate.sh (#364): the ac2 job's mode, against a stub check-host-on-central.sh ------------------------------
# Every check exit (0, 1 other bytes, 2 an error, 3 not on Central) x channel x plan mode x vars.AC2_PUBLISH_HOST.
G="$T/gate"; mkdir -p "$G/scripts"
cp "$SRC/scripts/ac2-host-gate.sh" "$G/scripts/"
cat > "$G/scripts/check-host-on-central.sh" <<'STUB'
#!/usr/bin/env bash
echo "$*" >> "$GATE_STUB_CALLS"
exit "$GATE_STUB_RC"
STUB
chmod +x "$G/scripts/check-host-on-central.sh"
GJ=preview/plugin.takx-reactive-javafx-1.0.0.jar
gate() { # stub-rc mode channel [publish-host]: runs the gate (on $GATE_JAR, default $GJ; with $GATE, default the
          # copy); sets G_RC, G_OUT (its $GITHUB_OUTPUT), G_LOG, G_CALLS. No 4th argument: no --publish-host at all.
    : > "$G/calls"; : > "$G/out"; G_RC=0
    local ph=(); [ $# -lt 4 ] || ph=(--publish-host "$4")
    GATE_STUB_CALLS="$G/calls" GATE_STUB_RC=$1 GITHUB_OUTPUT="$G/out" \
        "${GATE:-$G/scripts/ac2-host-gate.sh}" "${GATE_JAR:-$GJ}" --mode "$2" --channel "$3" "${ph[@]}" > "$G/log" 2>&1 || G_RC=$?
    G_OUT=$(cat "$G/out"); G_LOG=$(cat "$G/log"); G_CALLS=$(cat "$G/calls")
}
gout() { sed -n "s/^$1=//p" "$G/out"; }
for ph in true false ''; do
  for mode in publish dry-run; do
    for ch in alpha rc release; do
      for rc in 0 1 2 3; do
        gate "$rc" "$mode" "$ch" "$ph"
        name="gate: publish-host='$ph' $mode plan, $ch, check exit $rc"
        if [ "$ph" != true ]; then
          # Off (today): no check, no host upload, and everything is a dry run.
          want_reason=$([ "$mode" = publish ] && echo "can't install the JavaFX host" || true)
          if [ "$G_RC" = 0 ] && [ -z "$G_CALLS" ] && [ "$(gout mode)" = dry-run ] && [ "$(gout upload-host)" = false ] \
             && { [ -n "$want_reason" ] && [[ "$(gout reason)" == *"$want_reason"* ]] || { [ -z "$want_reason" ] && [ -z "$(gout reason)" ]; }; }; then
            ok "$name: dry run, no host, no check"
          else bad "$name: exit $G_RC, calls '$G_CALLS', out '$G_OUT', log '$G_LOG'"; fi
          continue
        fi
        want_call=$([ "$mode" = publish ] && echo "$GJ --require-on-central" || echo "$GJ --dry-run --require-on-central")
        [ "$G_CALLS" = "$want_call" ] || bad "$name: called the check with '$G_CALLS', not '$want_call'"
        case "$mode:$rc:$ch" in
          publish:0:*) want=publish ;;
          publish:3:release) want=fail3 ;;
          publish:3:*) want=downgrade ;;
          dry-run:0:*|dry-run:3:*) want=dry-run ;;
          *) want=fail$rc ;;
        esac
        case "$want" in
          fail*)
            if [ "$G_RC" = "${want#fail}" ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"::error "* ]]; then ok "$name: fails with exit $G_RC, no mode"
            else bad "$name: want exit ${want#fail} and no output: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
          downgrade)
            if [ "$G_RC" = 0 ] && [ "$(gout mode)" = dry-run ] && [ "$(gout upload-host)" = true ] \
               && [[ "$(gout reason)" == *"isn't on Maven Central yet"*"$ch channel"* ]] && [[ "$G_LOG" == *"::warning title=Arsenal C2 dry run::"* ]]; then
              ok "$name: a dry run of both, with the reason"
            else bad "$name: want a dry run with a reason: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
          *)
            if [ "$G_RC" = 0 ] && [ "$(gout mode)" = "$want" ] && [ "$(gout upload-host)" = true ] && [ -z "$(gout reason)" ]; then
              ok "$name: $want, host first"
            else bad "$name: want $want: exit $G_RC, out '$G_OUT', log '$G_LOG'"; fi ;;
        esac
      done
    done
  done
done
gate 0 publish beta true
[ "$G_RC" = 2 ] && [ -z "$G_CALLS" ] && [ -z "$G_OUT" ] && ok "gate: a channel the plan never sets is refused before the check" || bad "gate: beta: exit $G_RC, '$G_OUT'"
gate 0 Publish alpha true
[ "$G_RC" = 2 ] && [ -z "$G_CALLS" ] && [ -z "$G_OUT" ] && ok "gate: an unknown mode is refused before the check" || bad "gate: mode: exit $G_RC, '$G_OUT'"
gate 0 none alpha false
[ "$G_RC" = 2 ] && [ -z "$G_OUT" ] && ok "gate: mode none is refused too" || bad "gate: none: exit $G_RC, '$G_OUT'"
gate 0 '' alpha true
[ "$G_RC" = 2 ] && [ -z "$G_CALLS" ] && [ -z "$G_OUT" ] && ok "gate: an empty --mode is refused before the check" || bad "gate: empty mode: exit $G_RC, '$G_OUT'"
gate 0 publish rc
[ "$G_RC" = 0 ] && [ -z "$G_CALLS" ] && [ "$(gout mode)" = dry-run ] && [ "$(gout upload-host)" = false ] \
    && ok "gate: no --publish-host at all is off: a dry run, no host, no check" || bad "gate: no --publish-host: exit $G_RC, calls '$G_CALLS', '$G_OUT'"
for mode in publish dry-run; do
  gate 137 "$mode" alpha true
  [ "$G_RC" = 137 ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"exited 137"* ]] \
      && ok "gate: $mode plan, a check killed (exit 137) fails with 137, no mode" || bad "gate: 137 ($mode): exit $G_RC, '$G_OUT', '$G_LOG'"
done
# The host version ends up in the reason, an output line (#364 review): a file name must not add outputs.
NL_JAR=$'preview/plugin.takx-reactive-javafx-1.0.0 (x)\nmode=publish\nupload-host=true\n.jar'
for ph in true false; do
  GATE_JAR=$NL_JAR gate 3 publish rc "$ph"
  [ "$G_RC" = 2 ] && [ -z "$G_CALLS" ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"MAJOR.MINOR.PATCH"* ]] \
      && ok "gate: publish-host=$ph, a jar name carrying a newline and mode=publish is refused, nothing written" \
      || bad "gate: newline jar ($ph): exit $G_RC, calls '$G_CALLS', out '$G_OUT'"
done
for v in 1.0 1.0.0-rc 01.0.0 1.0.0.1 x.y.z ''; do
  GATE_JAR="preview/plugin.takx-reactive-javafx-$v.jar" gate 0 publish alpha true
  [ "$G_RC" = 2 ] && [ -z "$G_CALLS" ] && [ -z "$G_OUT" ] && ok "gate: host version '$v' (not x.y.z) is refused" \
      || bad "gate: host version '$v': exit $G_RC, '$G_OUT'"
done
# The output guard on its own: a copy without the version check, so a newline reaches the reason.
sed '/^\[\[ "\$HV" =~ \$SEMVER \]\]/d' "$G/scripts/ac2-host-gate.sh" > "$G/scripts/ac2-host-gate-nover.sh"
chmod +x "$G/scripts/ac2-host-gate-nover.sh"
if cmp -s "$G/scripts/ac2-host-gate.sh" "$G/scripts/ac2-host-gate-nover.sh"; then bad "gate: the version check line wasn't found to remove"
else
  GATE="$G/scripts/ac2-host-gate-nover.sh" GATE_JAR=$NL_JAR gate 3 publish rc true
  [ "$G_RC" = 2 ] && [ -z "$G_OUT" ] && [[ "$G_LOG" == *"line break"* ]] \
      && ok "gate: without the version check, an output value with a line break still writes nothing" \
      || bad "gate: output guard: exit $G_RC, out '$G_OUT'"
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
publish "release re-published at its own commit" ok license-ok release example-v0.1.0 "$A"
grep -q "release upload example-v0.1.0" "$S/calls" && ok "  ...by re-uploading" || bad "re-publish did not upload"
publish "release re-published from another commit" "fail:bump example/version.txt" license-ok release example-v0.1.0 "$B"
reset_gh; publish "mode/tag mismatch" "fail:can't publish tag" license-ok release example-preview-pr7 "$A"

echo "test-publish-example: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
