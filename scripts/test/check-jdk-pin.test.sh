#!/usr/bin/env bash
# Tests for the JDK pin (#360): scripts/check-jdk-pin.sh against stand-in JDKs (no real JDK needed), and the
# workflows: every actions/setup-java step installs the pinned patch from javafx-host/jdk-version.txt, the jobs that
# build the JavaFX host for checking or publishing run check-jdk-pin.sh, publish.yml's dry run starts on a change under
# javafx-host/ (the pin and openjfx.properties included), and publish-example.yml's ac2 job never uploads the host
# (#380: Arsenal C2's platform publishes it) and decides its mode with scripts/ac2-host-gate.sh first (#364).
#
#   scripts/test/check-jdk-pin.test.sh

set -uo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
PASS=0 FAILS=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAILS=$((FAILS + 1)); echo "FAIL $1"; sed 's/^/     | /' "$WORK/log" 2>/dev/null | tail -8; }

SEMVER=$(sed -n 1p "$REPO/javafx-host/jdk-version.txt" | tr -d '[:space:]')
PIN=$(sed -n 2p "$REPO/javafx-host/jdk-version.txt" | tr -d '[:space:]')
if [[ $SEMVER =~ ^17\.[0-9]+\.[0-9]+\+[0-9]+$ ]] && [[ $PIN =~ ^17\.[0-9]+\.[0-9]+(\.[0-9]+)?\+[0-9]+$ ]]; then
  ok "javafx-host/jdk-version.txt pins an exact Temurin 17 build (setup-java $SEMVER, runtime $PIN)"
else bad "javafx-host/jdk-version.txt is '$SEMVER' / '$PIN', not an exact 17 build"; fi
# What setup-java reads from a version file that isn't .tool-versions or .sdkmanrc (src/util.ts,
# getVersionFromFileContent): the first token of digits and non-spaces at the start or after whitespace or '-'.
FIRST=$(python3 -c 'import re,sys; m = re.search(r"(?:^|(?<=\s)|(?<=-))(\d+\S*)(?:\s|$)", open(sys.argv[1]).read().strip()); print(m.group(1) if m else "")' \
  "$REPO/javafx-host/jdk-version.txt")
[ "$FIRST" = "$SEMVER" ] && ok "setup-java reads line 1 ($FIRST) as the exact version" || bad "setup-java would read '$FIRST', not '$SEMVER'"

# A stand-in JDK: java -XshowSettings:properties -version prints the properties to stderr, as a real JDK does.
fake_jdk() { # <dir> <java.runtime.version> <java.vendor>
  mkdir -p "$1/bin"
  cat > "$1/bin/java" <<EOF
#!/usr/bin/env bash
{ echo "Property settings:"; echo "    java.home = $1"; echo "    java.runtime.version = $2"
  echo "    java.vendor = $3"; echo "    java.version = ${2%%+*}"; echo; echo 'openjdk version "${2%%+*}"'; } >&2
EOF
  chmod +x "$1/bin/java"
}
fake_jdk "$WORK/pinned" "$PIN" "Eclipse Adoptium"
fake_jdk "$WORK/patch" "17.0.99+1" "Eclipse Adoptium"
fake_jdk "$WORK/vendor" "$PIN" "Ubuntu"
fake_jdk "$WORK/jdk21" "21.0.5+11" "Eclipse Adoptium"

# check <name> <expected exit> <message|''> [env...] -- [args...]
check() {
  local name=$1 want=$2 msg=$3 rc=0; shift 3
  local envs=() ; while [ $# -gt 0 ] && [ "$1" != -- ]; do envs+=("$1"); shift; done; [ $# -gt 0 ] && shift
  env -u JAVA_HOME "${envs[@]}" "${SCRIPT:-$REPO/scripts/check-jdk-pin.sh}" "$@" > "$WORK/log" 2>&1 || rc=$?
  if [ "$rc" = "$want" ] && { [ -z "$msg" ] || grep -qF -- "$msg" "$WORK/log"; }; then ok "$name"
  else echo "     (exit $rc, wanted $want)"; bad "$name"; fi
}
check "the pinned Temurin patch passes" 0 "the pinned JDK" -- "$WORK/pinned/bin/java"
check "another Temurin 17 patch fails" 1 "JDK 17.0.99+1, but the JavaFX host is built with Eclipse Adoptium (Temurin) $PIN" -- "$WORK/patch/bin/java"
check "the pinned version from another vendor fails" 1 "Ubuntu's JDK $PIN" -- "$WORK/vendor/bin/java"
check "JDK 21 fails" 1 "JDK 21.0.5+11" -- "$WORK/jdk21/bin/java"
check "the failure says a pin change may need a host bump" 1 "may need a host version bump" -- "$WORK/patch/bin/java"
# Without an argument: the java ./gradlew uses, JAVA_HOME's before PATH's.
check "JAVA_HOME is checked first (pinned there, another patch on PATH)" 0 "$WORK/pinned/bin/java is Temurin" \
  JAVA_HOME="$WORK/pinned" PATH="$WORK/patch/bin:$PATH" --
check "JAVA_HOME on another patch fails even with the pin on PATH" 1 "JDK 17.0.99+1" \
  JAVA_HOME="$WORK/patch" PATH="$WORK/pinned/bin:$PATH" --
check "without JAVA_HOME, java on PATH is checked" 0 "the pinned JDK" PATH="$WORK/pinned/bin:$PATH" --
check "without JAVA_HOME, another patch on PATH fails" 1 "JDK 17.0.99+1" PATH="$WORK/patch/bin:$PATH" --
check "a java that can't run is a usage error" 2 "couldn't run" -- "$WORK/missing/bin/java"

# A malformed pin: a copy of the script beside its own javafx-host/jdk-version.txt.
mkdir -p "$WORK/root/scripts" "$WORK/root/javafx-host"; cp "$REPO/scripts/check-jdk-pin.sh" "$WORK/root/scripts/"
for p in 17 17.0 17.0.21 21.0.5+11 'latest' '17.0.21.1+2' "$SEMVER|17|" "$SEMVER|$PIN|17.0.22+1"; do
  printf '%s\n' "$p" | tr '|' '\n' > "$WORK/root/javafx-host/jdk-version.txt"
  [[ $p == *'|'* ]] || printf '%s\n' "$PIN" >> "$WORK/root/javafx-host/jdk-version.txt"
  SCRIPT="$WORK/root/scripts/check-jdk-pin.sh" check "a pin of '$p' (not exact, or not two lines) is refused" 2 "must be two lines" -- "$WORK/pinned/bin/java"
done
printf '17.0.20+101\n%s\n' "$PIN" > "$WORK/root/javafx-host/jdk-version.txt"
SCRIPT="$WORK/root/scripts/check-jdk-pin.sh" check "two lines naming different releases are refused" 2 "different releases" -- "$WORK/pinned/bin/java"
printf '%s\n%s\n' "$SEMVER" "$PIN" > "$WORK/root/javafx-host/jdk-version.txt"
SCRIPT="$WORK/root/scripts/check-jdk-pin.sh" check "the copy with the real pin passes" 0 "the pinned JDK" -- "$WORK/pinned/bin/java"
rm "$WORK/root/javafx-host/jdk-version.txt"
SCRIPT="$WORK/root/scripts/check-jdk-pin.sh" check "no pin file is refused" 2 "no pin" -- "$WORK/pinned/bin/java"

# The workflows. Plain text parsing (no YAML library on every runner): a step is the lines after its `- ` up to the
# next line indented as little; a job is the lines after `  <job>:` up to the next job.
python3 - "$REPO/.github/workflows" "$REPO/scripts/ac2-publish-example.sh" > "$WORK/log" 2>&1 <<'EOF'
import os, re, sys
d = sys.argv[1]
fails = []
def ok(c, msg):
    print(("ok   " if c else "FAIL ") + msg)
    if not c: fails.append(msg)
def block(lines, i):
    """Lines of the item starting at lines[i], up to the next line indented at most as much."""
    ind = len(lines[i]) - len(lines[i].lstrip())
    out = [lines[i]]
    for l in lines[i + 1:]:
        if l.strip() and len(l) - len(l.lstrip()) <= ind: break
        out.append(l)
    return out
def job(text, name):
    m = re.search(r'^  %s:\n((?:(?!  [A-Za-z0-9_-]+:\n).*\n|\n)*)' % re.escape(name), text, re.M)
    return m.group(1) if m else None
files = sorted(f for f in os.listdir(d) if f.endswith(('.yml', '.yaml')))
steps = 0
for f in files:
    lines = open(os.path.join(d, f)).read().split('\n')
    for i, l in enumerate(lines):
        if re.match(r'^\s*(- )?uses:\s*actions/setup-java@', l):
            # The step starts at its `- ` line (uses: may be its first key or a later one).
            j = i
            while not lines[j].lstrip().startswith('- '): j -= 1
            b = '\n'.join(block(lines, j))
            steps += 1
            ok(re.search(r'^\s*java-version-file:\s*javafx-host/jdk-version\.txt\s*$', b, re.M) is not None
               and re.search(r'^\s*java-version:', b, re.M) is None
               and re.search(r"^\s*distribution:\s*'?temurin'?\s*$", b, re.M) is not None,
               f"{f}:{i + 1}: setup-java installs Temurin from javafx-host/jdk-version.txt, no java-version")
ok(steps >= 10, f"found {steps} setup-java steps across {len(files)} workflows")
wf = {f: open(os.path.join(d, f)).read() for f in files}
for f, j in [('test.yml', 'javafx-host'), ('test.yml', 'runtime-compile'), ('publish.yml', 'build'),
             ('publish-example.yml', 'build')]:
    body = job(wf[f], j)
    ok(body is not None and 'run: scripts/check-jdk-pin.sh' in body
       and body.index('run: scripts/check-jdk-pin.sh') < body.index('./gradlew' if './gradlew' in body else 'build-example.sh'),
       f"{f} {j}: checks the JDK pin before building")
on = re.search(r'^on:\n((?:  .*\n|\n)*)', wf['publish.yml'], re.M).group(1)
for ev in ('pull_request', 'push'):
    m = re.search(r'^  %s:\n((?:    .*\n)*)' % ev, on, re.M)
    ok(m is not None and re.search(r'^\s*- javafx-host/\*\*\s*$', m.group(1), re.M) is not None,
       f"publish.yml {ev} paths include javafx-host/** (the JDK pin and openjfx.properties start the dry run)")
# Arsenal C2 (#380): the platform publishes the JavaFX host, so the ac2 job never uploads it. It runs the host gate
# (#364), then scripts/ac2-publish-example.sh in the gate's mode, and reports the mode that script wrote.
ac2 = '\n'.join(l for l in (job(wf['publish-example.yml'], 'ac2') or '').split('\n') if not l.lstrip().startswith('#'))
gate_at = ac2.find('./scripts/ac2-host-gate.sh')
step_at = ac2.find('./scripts/ac2-publish-example.sh')
ok(gate_at >= 0 and re.search(r'^\s*id:\s*gate\s*$', ac2, re.M) is not None
   and step_at > gate_at and re.search(r'^\s*id:\s*publish\s*$', ac2, re.M) is not None
   and 'publish-example-ac2.sh' not in ac2
   and re.search(r'^\s*AC2:\s*\$\{\{\s*steps\.gate\.outputs\.mode\s*\}\}\s*$', ac2, re.M) is not None
   and re.search(r'^\s*REASON:\s*\$\{\{\s*steps\.gate\.outputs\.reason\s*\}\}\s*$', ac2, re.M) is not None,
   "publish-example.yml ac2: runs scripts/ac2-host-gate.sh, then scripts/ac2-publish-example.sh in the gate's mode")
ok(re.search(r'^\s*mode:\s*\$\{\{\s*steps\.publish\.outputs\.mode\s*\}\}\s*$', ac2, re.M) is not None
   and re.search(r'^\s*reason:\s*\$\{\{\s*steps\.publish\.outputs\.reason\s*\}\}\s*$', ac2, re.M) is not None
   and re.search(r'^\s*summary:\s*\$\{\{\s*steps\.publish\.outputs\.summary\s*\}\}\s*$', ac2, re.M) is not None,
   "publish-example.yml ac2: reports the mode, reason and summary the upload step wrote (#364)")
step = '\n'.join(l for l in open(sys.argv[2]).read().split('\n') if not l.lstrip().startswith('#'))
calls = re.findall(r'^\s*"\$PUB"([^\n]*)', step, re.M)
ok(len(calls) >= 2 and all(c.split()[:1] == ['"$EX"'] for c in calls)
   and re.search(r'^EX="\$\{PREVIEW_DIR:-preview\}/plugin\.takx-reactive-example-\$EXAMPLE_VERSION\.jar"$', step, re.M) is not None
   and 'AC2_PUBLISH_HOST' not in wf['publish-example.yml'] and 'upload-host' not in ac2,
   "ac2-publish-example.sh: uploads only the example jar, never the JavaFX host; no AC2_PUBLISH_HOST switch (#380)")
sys.exit(1 if fails else 0)
EOF
rc=$?
sed 's/^/     /' "$WORK/log"
if [ $rc = 0 ]; then ok "workflows: every setup-java on the pin, the pin checked before host builds, triggers, AC2 gate, no AC2 host upload"
else bad "workflows (see above)"; fi

echo "check-jdk-pin.test: $PASS passed, $FAILS failed"
[ "$FAILS" = 0 ]
