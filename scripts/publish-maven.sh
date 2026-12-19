#!/usr/bin/env bash
# publish-maven.sh: the Maven Central half of publish.yml (#104).
#
# The jars are staged into a directory with Gradle's publishToMavenLocal, signed and checksummed here with gpg
# (outside Gradle, so the signing key never meets the build), checked against Central's rules, then uploaded to the
# Central Portal as one bundle. A dry run runs every step but the upload, on the same files.
#
#   scripts/publish-maven.sh stage   [--dir DIR] [--commit SHA]
#       ./gradlew publishToMavenLocal into DIR (default build/staging-deploy), POMs carrying <scm><tag>SHA</tag>
#       (default: HEAD). Builds the jars if needed. Leaves only <group path>/<artifact>/<version>/ for the coordinates
#       scripts/publish-coords.sh lists, each at its own version: the bridge, the runtimes, the Gradle plugin and its
#       plugin marker at version.txt (#268), and the JavaFX host at javafx-host/version.txt (#311).
#   scripts/publish-maven.sh sign    [--dir DIR] (--throwaway | key from $SIGNING_KEY, $SIGNING_PASSWORD)
#       Writes <file>.asc, .md5, .sha1, .sha256 and .sha512 for every artifact file, and DIR.pubkey.asc (the public key,
#       for verify). Central requires .md5/.sha1 and serves .sha256/.sha512 when the bundle carries them (#148): a
#       consumer pins a jar (the CLI: the JavaFX host) by the .sha256 Central serves beside it.
#       --throwaway generates a one-day key in a temporary keyring first (dry runs, tests); never a real key.
#   scripts/publish-maven.sh verify  [--dir DIR] [--unsigned] [--strict] [--commit SHA]
#       What Central checks that can be checked offline: every coordinate scripts/publish-coords.sh lists (from
#       */build.gradle) and only those, each at its version (version.txt, or an own-jar's own version.txt); a POM, jar,
#       sources and javadoc jar each, except a Gradle plugin
#       marker, which is POM-only; a valid .asc from DIR.pubkey.asc and matching .md5/.sha1/.sha256/.sha512 for every
#       file (not with --unsigned); POM coordinates, name, description, url, license, developer, scm; no dependencies,
#       except a marker's exactly one, on its plugin's artifact at the same version, and the Gradle plugin's exactly two,
#       org.ow2.asm:asm and org.ow2.asm:asm-commons at one fixed version (its relocator, #303); every group under dev.atakreactive
#       (Central's verified namespace); in every jar, no nested TAKX compile jar (platform-*, takkernel-engine-*,
#       takkernel-shared-*, by name) and no TAKX jar list (an entry named takx-jars-*.txt, or any non-class entry with a
#       `takx-version <n>` line); the private list itself is not read. In the Gradle plugin, no nested jar at all and
#       no JavaFX classes. takx-runtime is a release build and takx-runtime-dev a dev build.
#       Without --strict, a PENDING license or a missing/other scm tag is a warning; with it, an error.
#   scripts/publish-maven.sh own-versions [--dir DIR] [--dry-run]
#       For each artifact on its own version line (kind own-jar in scripts/publish-coords.sh: the JavaFX host, #311),
#       asks Central whether that version is already there. Not there: the bundle carries it. There, and Central's
#       .sha1 (and .sha256, when served) of the jar equal the staged jar's: it is skipped, never uploaded twice (the
#       host build is reproducible, #301). There with other bytes: fails, since Central never replaces a version (bump
#       that project's version.txt), with --dry-run too, so a PR that changes the host without a bump goes red. With
#       --dry-run a Central that doesn't answer clearly (5xx, timeout, unreadable checksum) is only a warning and the
#       bundle carries it. Says which, per artifact ("... the bundle carries it" or "... skipped").
#       --require-on-central (scripts/check-host-on-central.sh, before an Arsenal C2 host upload, #360): a version not
#       on Central yet fails too, with exit 3, so nothing ships a host Central doesn't hold yet; with --dry-run it is
#       a warning.
#   scripts/publish-maven.sh upload  [--dir DIR] --commit SHA (--dry-run | --publish) [--manual]
#       Verifies (--strict when publishing), decides own-versions (as above; --dry-run passes its --dry-run on), zips
#       the bundle without the skipped artifacts and, with --publish, uploads it to the Central Portal
#       (needs $SONATYPE_USERNAME / $SONATYPE_PASSWORD, a Portal user token) and waits until it is PUBLISHED
#       (or VALIDATED with --manual: the owner then presses Publish in the Portal). --dry-run never touches the
#       credentials or the Portal; it only reads Central, anonymously, for own-versions.
#   scripts/publish-maven.sh wait-central [--timeout MINUTES]
#       Waits until every artifact's POM (the plugin marker's and the JavaFX host's included), each at its version, is
#       served by repo1.maven.org (what Gradle and npm users resolve). npm goes out only after this.
#   scripts/publish-maven.sh published-commit [--version V]
#       Prints the commit every artifact on Central at version.txt (the marker included) was built from (their
#       <scm><tag>), or fails if they aren't all there or disagree. Resuming npm builds that commit. Artifacts on their
#       own version line (the JavaFX host) don't count: a release may reuse one an earlier release published. Every
#       command reads version.txt; --version overrides it (a resume dispatched from a branch whose version.txt has
#       moved on).
#
# For tests: $CENTRAL_REPO_URL (default https://repo1.maven.org/maven2; file:// works), $CENTRAL_PORTAL_URL (default
# https://central.sonatype.com) and $CENTRAL_POLL_SECONDS (the polling interval).

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CENTRAL_REPO_URL="${CENTRAL_REPO_URL:-https://repo1.maven.org/maven2}"
CENTRAL_PORTAL_URL="${CENTRAL_PORTAL_URL:-https://central.sonatype.com}"
GROUP=dev.atakreactive
GROUP_PATH=dev/atakreactive

die() {
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error title=publish-maven::$*"; else echo "publish-maven: $*" >&2; fi
  exit 1
}
warn() {
  if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::warning title=publish-maven::$*"; else echo "publish-maven: warning: $*" >&2; fi
}
say() { echo "publish-maven: $*"; }

[ $# -ge 1 ] || { sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 2; }
CMD=$1; shift
DIR="$ROOT/build/staging-deploy"
COMMIT='' THROWAWAY=0 UNSIGNED=0 STRICT=0 MODE='' MANUAL=0 TIMEOUT=60 V='' REQUIRE_ON_CENTRAL=0
while [ $# -gt 0 ]; do
  case "$1" in
    --dir) DIR=$(realpath -m "$2"); shift 2 ;;
    --commit) COMMIT=$2; shift 2 ;;
    --throwaway) THROWAWAY=1; shift ;;
    --unsigned) UNSIGNED=1; shift ;;
    --strict) STRICT=1; shift ;;
    --dry-run) MODE=dry-run; shift ;;
    --publish) MODE=publish; shift ;;
    --manual) MANUAL=1; shift ;;
    --timeout) TIMEOUT=$2; shift 2 ;;
    --version) V=$2; shift 2 ;;
    --require-on-central) REQUIRE_ON_CENTRAL=1; shift ;;
    -h|--help) sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
done

[ "$REQUIRE_ON_CENTRAL" = 0 ] || [ "$CMD" = own-versions ] || die "--require-on-central is for own-versions only"
[ -n "$V" ] || V=$(tr -d '[:space:]' < "$ROOT/version.txt")
[ -n "$V" ] || die "version.txt is empty"
# What the Gradle build publishes (scripts/publish-coords.sh, the list check-release.sh uses too): one line per
# coordinate, `<kind> <groupId> <artifactId> [<plugin artifactId>]`, kind jar, gradle-plugin or marker.
# `<kind> <groupId> <artifactId> <version> [<plugin artifactId>]`; kind jar, own-jar, gradle-plugin or marker. Every
# coordinate but an own-jar is at version.txt, so --version (a resume) moves those and leaves an own-jar's alone.
COORDS=$("$ROOT/scripts/publish-coords.sh" --root "$ROOT") || die "couldn't read the published coordinates from */build.gradle"
COORDS=$(awk -v v="$V" '$1 != "own-jar" { $4 = v } { print }' <<< "$COORDS")
# <groupId>:<artifactId>:<version>, and each one's directory in a Maven repository (<group path>/<artifactId>), in the
# same order.
COORD_NAMES=$(awk '{ print $2 ":" $3 ":" $4 }' <<< "$COORDS")
COORD_DIRS=$(awk '{ g = $2; gsub(/\./, "/", g); print g "/" $3 }' <<< "$COORDS")
# The version each directory is staged at.
declare -A COORD_VER=()
while read -r _ g a cv _; do COORD_VER["${g//.//}/$a"]=$cv; done <<< "$COORDS"
PUBKEY="$DIR.pubkey.asc"

# The checksum files sign writes beside every artifact file, and verify checks (each <file>.<sum> is <sum>sum's hex).
CHECKSUMS='md5 sha1 sha256 sha512'

# Files Central needs signatures and checksums for: everything in a published coordinate's version directory that isn't
# one itself.
artifact_files() {
  local c
  for c in $COORD_DIRS; do
    [ -d "$DIR/$c" ] || continue
    find "$DIR/$c" -mindepth 2 -maxdepth 2 -type f \
      ! -name '*.asc' ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512'
  done | sort
}

# ---------------------------------------------------------------------------------------------------------- stage

cmd_stage() {
  [ -n "$COMMIT" ] || COMMIT=$(git -C "$ROOT" rev-parse HEAD)
  [[ "$COMMIT" =~ ^[0-9a-f]{40}$ ]] || die "--commit must be a full 40-character commit SHA, got \"$COMMIT\""
  if [ -n "$(git -C "$ROOT" status --porcelain --untracked-files=no 2>/dev/null)" ]; then
    warn "the checkout has uncommitted changes: the staged artifacts won't match commit $COMMIT"
  fi
  rm -rf "$DIR" "$PUBKEY"
  mkdir -p "$DIR"
  say "staging {$(echo "$COORD_NAMES" | paste -sd, -)} from $COMMIT into ${DIR#"$ROOT"/}"
  # publishToMavenLocal, not a Gradle file repository: #100's guard refuses every PublishToMavenRepository while the
  # license is PENDING, and a dry run must work then too. Strict verify (before any upload) does that job here.
  # It installs the Gradle plugin and its marker (#268) and the JavaFX host at its own version (#311) too.
  (cd "$ROOT" && ./gradlew --no-configuration-cache publishToMavenLocal \
    "-Dmaven.repo.local=$DIR" "-PtakxReactiveCommit=$COMMIT")
  # Gradle's local-repository bookkeeping isn't part of a Central bundle.
  find "$DIR" -name 'maven-metadata-local*.xml' -delete
  say "staged $(artifact_files | wc -l) files"
}

# ----------------------------------------------------------------------------------------------------------- sign

GNUPG_TMP=''
cleanup() { [ -n "$GNUPG_TMP" ] && rm -rf "$GNUPG_TMP"; return 0; }
trap cleanup EXIT

new_keyring() {
  GNUPG_TMP=$(mktemp -d)
  chmod 700 "$GNUPG_TMP"
  export GNUPGHOME="$GNUPG_TMP"
}

cmd_sign() {
  [ -d "$DIR/$GROUP_PATH" ] || die "nothing staged in ${DIR#"$ROOT"/} (run stage first)"
  local key pw
  new_keyring
  if [ $THROWAWAY = 1 ]; then
    [ -z "${SIGNING_KEY:-}" ] || die "--throwaway with \$SIGNING_KEY set: refusing to guess which key is meant"
    pw=$(head -c 18 /dev/urandom | base64)
    gpg --batch --quiet --pinentry-mode loopback --passphrase "$pw" \
      --quick-gen-key 'takx-reactive throwaway dry-run key <dry-run@invalid>' rsa3072 sign 1d 2>/dev/null
    say "generated a THROWAWAY signing key (valid one day, never uploaded anywhere)"
  else
    key=${SIGNING_KEY:-}
    pw=${SIGNING_PASSWORD:-}
    [ -n "$key" ] || die "no signing key: set \$SIGNING_KEY (ASCII-armoured private key) and \$SIGNING_PASSWORD, or pass --throwaway"
    printf '%s\n' "$key" | gpg --batch --quiet --pinentry-mode loopback --passphrase "$pw" --import 2>/dev/null \
      || die "\$SIGNING_KEY couldn't be imported (is it an ASCII-armoured private key?)"
  fi
  local fpr primary
  fpr=$(gpg --batch --with-colons --list-secret-keys 2>/dev/null | awk -F: '$1 == "fpr" { print $10; exit }')
  primary=$(gpg --batch --with-colons --list-secret-keys 2>/dev/null | awk -F: '$1 == "sec" { print $5; exit }')
  [ -n "$fpr" ] || die "no secret key in the keyring"
  [ "$(gpg --batch --with-colons --list-secret-keys 2>/dev/null | grep -c '^sec:')" = 1 ] || die "\$SIGNING_KEY holds more than one key"
  say "signing with key $primary (fingerprint $fpr)"
  gpg --batch --armor --export "$fpr" > "$PUBKEY"

  local f n=0
  while IFS= read -r f; do
    rm -f "$f.asc"
    printf '%s' "$pw" | gpg --batch --yes --quiet --pinentry-mode loopback --passphrase-fd 0 \
      --local-user "$fpr" --armor --detach-sign --output "$f.asc" "$f" \
      || die "signing ${f#"$DIR"/} failed (wrong \$SIGNING_PASSWORD?)"
    md5sum "$f" | cut -d' ' -f1 | tr -d '\n' > "$f.md5"
    sha1sum "$f" | cut -d' ' -f1 | tr -d '\n' > "$f.sha1"
    sha256sum "$f" | cut -d' ' -f1 | tr -d '\n' > "$f.sha256"
    sha512sum "$f" | cut -d' ' -f1 | tr -d '\n' > "$f.sha512"
    n=$((n + 1))
  done < <(artifact_files)
  say "signed and checksummed $n files; public key in ${PUBKEY#"$ROOT"/}"
}

# --------------------------------------------------------------------------------------------------------- verify

cmd_verify() {
  [ -d "$DIR/$GROUP_PATH" ] || die "nothing staged in ${DIR#"$ROOT"/}"
  local problems=() warnings=() f a d g kind target rel cdir msg
  # Nothing outside <group path>/<artifact>/<version>/ of a published coordinate.
  while IFS= read -r f; do
    rel=${f#"$DIR"/}; cdir=${rel%/*}; cdir=${cdir%/*}
    { [ "$cdir" != "$rel" ] && grep -qxF -- "$cdir" <<< "$COORD_DIRS"; } || problems+=("unexpected file in the bundle: $rel")
  done < <(find "$DIR" -type f | sort)
  # Every published coordinate and only those: an artifact counts as staged when its version directory holds a POM.
  local staged want_dirs
  staged=$(find "$DIR" -mindepth 3 -type f -name '*.pom' -printf '%h\n' | sed -E "s|^$DIR/||; s|/[^/]+\$||" | sort -u)
  want_dirs=$(sort <<< "$COORD_DIRS")
  [ "$staged" = "$want_dirs" ] \
    || problems+=("staged artifacts are {$(echo "$staged" | paste -sd, -)}, the build publishes {$(echo "$want_dirs" | paste -sd, -)}")

  if [ $UNSIGNED = 0 ]; then
    [ -s "$PUBKEY" ] || problems+=("no public key at ${PUBKEY#"$ROOT"/} (sign writes it)")
    new_keyring
    gpg --batch --quiet --import "$PUBKEY" 2>/dev/null || problems+=("couldn't import ${PUBKEY#"$ROOT"/}")
  fi

  local cv
  while read -r kind g a cv target <&3; do
    [ "$g" = "$GROUP" ] || [[ "$g" == "$GROUP".* ]] \
      || problems+=("$g:$a: the group is outside $GROUP, the namespace verified on Central")
    d="$DIR/${g//.//}/$a/$cv"
    [ -d "$d" ] || { problems+=("$a: no ${g//.//}/$a/$cv/ (its version is $cv)"); continue; }
    [ "$(find "${d%/*}" -mindepth 1 -maxdepth 1 | wc -l)" = 1 ] \
      || problems+=("$a: more than one version staged: $(ls "${d%/*}" | paste -sd' ' -)")
    if [ "$kind" = marker ]; then
      # A Gradle plugin marker is a POM and nothing else (its signature and checksums aside).
      [ -s "$d/$a-$cv.pom" ] || problems+=("$a: $a-$cv.pom is missing or empty (a plugin marker is a POM)")
      for f in "$d"/*; do
        [ -e "$f" ] || continue
        case "$f" in *.asc|*.md5|*.sha1|*.sha256|*.sha512|"$d/$a-$cv.pom") continue ;; esac
        problems+=("$a: a plugin marker is POM-only, but the bundle has ${f##*/}")
      done
      continue
    fi
    for f in "$a-$cv.pom" "$a-$cv.jar" "$a-$cv-sources.jar" "$a-$cv-javadoc.jar"; do
      [ -s "$d/$f" ] || problems+=("$a: $f is missing or empty (Central requires a POM, the jar, sources and javadoc)")
    done
    # Every jar of the artifact: no TAKX jar (never redistributed), no TAKX jar list (its names are private, #112), and
    # in the Gradle plugin, which runs inside Gradle, no nested jar and no JavaFX at all.
    for f in "$d"/*.jar; do
      [ -f "$f" ] || continue
      while IFS= read -r msg; do
        [ -n "$msg" ] && problems+=("$a: ${f##*/} $msg")
      done < <(python3 - "$f" "$kind" <<'PY'
import re, sys, zipfile
jar, kind = sys.argv[1], sys.argv[2]
try:
    z = zipfile.ZipFile(jar)
except (zipfile.BadZipFile, OSError) as e:
    print(f"isn't a readable jar: {e}"); sys.exit()
found = set()
for i in z.infolist():
    n = i.filename
    if re.search(r'(^|/)(platform|takkernel-(engine|shared))-[0-9.]+\.jar$', n):
        found.add(f"bundles a TAKX jar ({n})")
    if re.search(r'(^|/)takx-jars-[^/]*\.txt$', n):
        found.add(f"carries the TAKX jar list ({n})")
    elif not n.endswith(('/', '.class')) and i.file_size < (4 << 20) and re.search(rb'(?m)^takx-version [0-9]', z.read(n)):
        found.add(f"carries a TAKX jar list ({n} has a takx-version line)")
    if kind == 'gradle-plugin':
        if n.endswith('.jar'):
            found.add(f"bundles a jar ({n}): the Gradle plugin carries none")
        if re.match(r'(javafx|com/sun/javafx)/', n):
            found.add(f"bundles JavaFX classes ({n.split('/')[0]}/)")
for m in sorted(found):
    print(m)
PY
)
    done
    local want='' stamp
    case "$a" in takx-runtime) want=release ;; takx-runtime-dev) want=dev ;; esac
    if [ -n "$want" ] && [ -f "$d/$a-$cv.jar" ]; then
      stamp=$(unzip -p "$d/$a-$cv.jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' | sed -n 's/^TAKX-Reactive-Build: //p')
      [ "$stamp" = "$want" ] || problems+=("$a: the jar is stamped \"$stamp\", must be a $want build (#71)")
    fi
  done 3<<< "$COORDS"

  # POM rules (https://central.sonatype.org/publish/requirements/), parsed properly.
  local out
  out=$(python3 - "$DIR" "$GROUP" "$COMMIT" "$COORDS" <<'PY'
import re, sys, xml.etree.ElementTree as ET
root, group, commit, coords = sys.argv[1:5]
ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
def t(e, path):
    x = e.find(path, ns)
    return (x.text or '').strip() if x is not None else ''
for line in coords.splitlines():
    kind, g, a, v, *rest = line.split()
    p = f"{root}/{g.replace('.', '/')}/{a}/{v}/{a}-{v}.pom"
    try:
        pom = ET.parse(p).getroot()
    except FileNotFoundError:
        continue  # reported as missing already
    except ET.ParseError as e:
        print(f"P\t{a}: the POM isn't valid XML: {e}"); continue
    for tag, want in (('m:groupId', g), ('m:artifactId', a), ('m:version', v)):
        if t(pom, tag) != want:
            print(f"P\t{a}: POM <{tag[2:]}> is \"{t(pom, tag)}\", expected \"{want}\"")
    if 'SNAPSHOT' in v.upper():
        print(f"P\t{a}: SNAPSHOT versions can't go to Central")
    for tag in ('m:name', 'm:description', 'm:url', 'm:licenses/m:license/m:name', 'm:licenses/m:license/m:url',
                'm:scm/m:url', 'm:scm/m:connection'):
        if not t(pom, tag):
            print(f"P\t{a}: POM has no <{tag.replace('m:', '')}> (Central requires it)")
    if not (t(pom, 'm:developers/m:developer/m:id') or t(pom, 'm:developers/m:developer/m:name')):
        print(f"P\t{a}: POM has no <developers><developer> with an id or name (Central requires it)")
    deps = pom.findall('.//m:dependency', ns)
    names = ', '.join(f"{t(d, 'm:groupId')}:{t(d, 'm:artifactId')}:{t(d, 'm:version')}" for d in deps)
    if kind == 'marker':
        # A plugin marker resolves the plugin: exactly one dependency, on its plugin's artifact at this version.
        want = f"{group}:{rest[0]}:{v}"
        if names != want:
            print(f"P\t{a}: a plugin marker must declare exactly one dependency, {want}, but declares {names or 'none'}")
        elif t(deps[0], 'm:scope') not in ('', 'compile', 'runtime') or t(deps[0], 'm:optional') == 'true' \
                or t(deps[0], 'm:type') not in ('', 'jar') or t(deps[0], 'm:classifier'):
            print(f"P\t{a}: the plugin marker's dependency on {want} must be a plain jar dependency "
                  "(no scope other than compile or runtime, not optional, no type or classifier)")
        if t(pom, 'm:packaging') != 'pom':
            print(f"P\t{a}: a plugin marker's <packaging> must be pom, not \"{t(pom, 'm:packaging')}\"")
    elif kind == 'gradle-plugin':
        # The relocator's ASM (#303): exactly asm and asm-commons, one fixed version, plain runtime dependencies.
        want = ['org.ow2.asm:asm', 'org.ow2.asm:asm-commons']
        got = sorted(f"{t(d, 'm:groupId')}:{t(d, 'm:artifactId')}" for d in deps)
        versions = {t(d, 'm:version') for d in deps}
        if got != want:
            print(f"P\t{a}: the Gradle plugin's POM must declare exactly {', '.join(want)}, but declares {names or 'none'}")
        elif len(versions) != 1 or not re.fullmatch(r'[0-9]+(\.[0-9]+)*', next(iter(versions))):
            print(f"P\t{a}: the Gradle plugin's ASM dependencies must share one fixed version (no range, no property), not {names}")
        elif any(t(d, 'm:scope') not in ('', 'compile', 'runtime') or t(d, 'm:optional') == 'true'
                 or t(d, 'm:type') not in ('', 'jar') or t(d, 'm:classifier') for d in deps):
            print(f"P\t{a}: the Gradle plugin's ASM dependencies must be plain jar dependencies "
                  "(no scope other than compile or runtime, not optional, no type or classifier)")
    elif deps:
        print(f"P\t{a}: POM declares dependencies ({', '.join(t(d, 'm:groupId') + ':' + t(d, 'm:artifactId') for d in deps)}); "
              "the TAKX jars are compileOnly and OpenJFX is bundled, so there must be none")
    if pom.findall('.//m:repositories', ns):
        print(f"P\t{a}: POM declares <repositories>")
    lic = t(pom, 'm:licenses/m:license/m:name')
    if lic.startswith('PENDING'):
        print(f"S\t{a}: the POM's license is \"{lic}\" (license.txt is PENDING, #109): Central would publish it as is")
    tag = t(pom, 'm:scm/m:tag')
    if not commit:
        print(f"S\t{a}: no --commit given, so the POM's <scm><tag> ({tag or 'none'}) isn't checked")
    elif tag != commit:
        print(f"S\t{a}: POM <scm><tag> is \"{tag}\", expected the commit {commit} (resuming npm reads it)")
PY
  ) || problems+=("the POM check didn't run")
  local kind msg
  while IFS=$'\t' read -r kind msg; do
    [ -n "$kind" ] || continue
    if [ "$kind" = P ] || [ $STRICT = 1 ]; then problems+=("$msg"); else warnings+=("$msg"); fi
  done <<< "$out"

  # Signatures and checksums.
  if [ $UNSIGNED = 0 ]; then
    local n=0 status sum
    while IFS= read -r f; do
      n=$((n + 1))
      local rel=${f#"$DIR"/}
      if [ ! -f "$f.asc" ]; then problems+=("$rel has no .asc signature"); else
        status=$(gpg --batch --status-fd 1 --verify "$f.asc" "$f" 2>/dev/null || true)
        echo "$status" | grep -q '^\[GNUPG:\] VALIDSIG ' || problems+=("$rel.asc is not a valid signature of $rel by ${PUBKEY##*/}")
      fi
      for sum in $CHECKSUMS; do
        if [ ! -f "$f.$sum" ]; then problems+=("$rel has no .$sum"); continue; fi
        [ "$(tr -d '[:space:]' < "$f.$sum")" = "$(${sum}sum "$f" | cut -d' ' -f1)" ] || problems+=("$rel.$sum doesn't match the file")
      done
    done < <(artifact_files)
    say "checked $n files for a signature and an md5, sha1, sha256 and sha512"
  fi

  for msg in "${warnings[@]}"; do warn "$msg"; done
  if [ ${#problems[@]} -gt 0 ]; then
    for msg in "${problems[@]}"; do
      if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error title=publish-maven verify::$msg"; else echo "publish-maven: FAIL $msg" >&2; fi
    done
    die "${#problems[@]} problem(s) in the staged bundle for $V"
  fi
  say "staged bundle for $GROUP:$V is ok$([ $STRICT = 1 ] && echo ' (strict)')$([ $UNSIGNED = 1 ] && echo ' (unsigned: signatures not checked)')"
}

# --------------------------------------------------------------------------------------------------- own-versions

# central_get <url> <out file>: prints present, absent or "error <what>". A file:// Central (the tests) has no HTTP
# status: a readable file is present, a missing one absent.
central_get() {
  local code rc=0
  code=$(curl -sS --max-time 120 --retry 3 -o "$2" -w '%{http_code}' "$1" 2>/dev/null) || rc=$?
  case "$1" in
    file://*)
      if [ $rc = 0 ]; then echo present; elif [ $rc = 37 ]; then echo absent; else echo "error curl exit $rc"; fi ;;
    *)
      if [ $rc = 0 ] && [ "$code" = 200 ]; then echo present; elif [ "$code" = 404 ]; then echo absent
      else echo "error HTTP $code, curl exit $rc"; fi ;;
  esac
}

# decide_own_versions <dry-run 0|1>: sets SKIP_DIRS to the own-jar coordinates (<group path>/<artifactId>) whose
# version Central already serves with the staged jar's bytes, saying for each own-jar whether the bundle carries it or
# skips it. A version on Central with other bytes always fails, dry runs included: a change to the host (or to
# anything in its source hash) without a version bump goes red in the PR, not at the first real run (#311). A Central
# that doesn't answer clearly fails too, but with dry-run 1 it is a warning and the bundle carries the jar.
SKIP_DIRS=()
decide_own_versions() {
  local dry=$1 kind g a cv dir jar base tmp st sum got want problem differs
  SKIP_DIRS=()
  tmp=$(mktemp -d)
  while read -r kind g a cv _; do
    [ "$kind" = own-jar ] || continue
    dir="${g//.//}/$a"; jar="$DIR/$dir/$cv/$a-$cv.jar"; base="$CENTRAL_REPO_URL/$dir/$cv/$a-$cv"
    [ -s "$jar" ] || { rm -rf "$tmp"; die "$g:$a:$cv: nothing staged at ${jar#"$ROOT"/} (run stage first)"; }
    problem='' differs=0
    st=$(central_get "$base.pom" "$tmp/pom")
    case "$st" in
      absent)
        if [ "$REQUIRE_ON_CENTRAL" = 0 ]; then say "$g:$a:$cv is not on Central yet: the bundle carries it"; continue; fi
        # --require-on-central (#360): only a version Central already holds may go out elsewhere.
        problem="$g:$a:$cv is not on Maven Central yet, and only a version Central holds may go out here"
        if [ "$dry" = 1 ]; then warn "$problem. A real upload would stop here."; continue; fi
        rm -rf "$tmp"
        if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error title=publish-maven::$problem"; else echo "publish-maven: $problem" >&2; fi
        exit 3 ;;
      present) ;;
      *) problem="couldn't ask $CENTRAL_REPO_URL whether $g:$a:$cv is there ($st)" ;;
    esac
    if [ -z "$problem" ]; then
      # Central's own checksums of the jar it serves: .sha1 always, .sha256 when the bundle carried one (#148).
      for sum in sha1 sha256; do
        st=$(central_get "$base.jar.$sum" "$tmp/$sum")
        if [ "$st" = absent ] && [ $sum = sha256 ]; then continue; fi
        if [ "$st" != present ]; then problem="$g:$a:$cv is on Central, but its $a-$cv.jar.$sum couldn't be read ($st)"; break; fi
        want=$(awk 'NR == 1 { print tolower($1) }' "$tmp/$sum")
        got=$(${sum}sum "$jar" | cut -d' ' -f1)
        if [ "$got" != "$want" ]; then
          problem="$g:$a:$cv is already on Maven Central with other bytes ($sum $want; this build's jar is $got)."
          problem+=" Central never replaces a version: bump the version.txt of the project that publishes $a"
          problem+=" (javafx-host/version.txt for the JavaFX host)"
          differs=1
          break
        fi
      done
    fi
    if [ -z "$problem" ]; then
      say "$g:$a:$cv is on Central with this build's bytes (byte-identical jar): skipped, not uploaded again"
      SKIP_DIRS+=("$dir")
    elif [ "$dry" = 1 ] && [ $differs = 0 ]; then
      warn "$problem. A real run would stop here; this dry run carries it."
    else
      rm -rf "$tmp"; die "$problem"
    fi
  done <<< "$COORDS"
  rm -rf "$tmp"
}

cmd_own_versions() {
  [ -d "$DIR/$GROUP_PATH" ] || die "nothing staged in ${DIR#"$ROOT"/} (run stage first)"
  decide_own_versions "$([ "$MODE" = dry-run ] && echo 1 || echo 0)"
}

# --------------------------------------------------------------------------------------------------------- upload

cmd_upload() {
  [ -n "$MODE" ] || die "upload needs --dry-run or --publish"
  [ -n "$COMMIT" ] || die "upload needs --commit SHA (the commit the artifacts were staged from)"
  local verify_args=(--dir "$DIR" --commit "$COMMIT")
  [ "$MODE" = publish ] && verify_args+=(--strict)
  "$0" verify "${verify_args[@]}"

  # The JavaFX host (an own-jar) only when its version isn't on Central yet (#311).
  decide_own_versions "$([ "$MODE" = dry-run ] && echo 1 || echo 0)"
  local bundle="$DIR.bundle.zip" excludes=() s
  for s in "${SKIP_DIRS[@]}"; do excludes+=(-x "$s/*"); done
  rm -f "$bundle"
  (cd "$DIR" && zip -q -r -X "$bundle" "$GROUP_PATH" "${excludes[@]}")
  local type=AUTOMATIC; [ $MANUAL = 1 ] && type=USER_MANAGED
  say "bundle ${bundle#"$ROOT"/}: $(unzip -Z1 "$bundle" | grep -vc '/$') files, $(( $(stat -c %s "$bundle") / 1048576 )) MB"

  if [ "$MODE" = dry-run ]; then
    unzip -Z1 "$bundle" | grep -v '/$' | sort | sed 's/^/  /'
    say "DRY RUN: would POST it to $CENTRAL_PORTAL_URL/api/v1/publisher/upload with publishingType=$type and wait for" \
      "$([ $MANUAL = 1 ] && echo VALIDATED || echo PUBLISHED). Nothing was uploaded."
    return
  fi

  [ -n "${SONATYPE_USERNAME:-}" ] && [ -n "${SONATYPE_PASSWORD:-}" ] \
    || die "no Central Portal token: set \$SONATYPE_USERNAME and \$SONATYPE_PASSWORD (the release environment's secrets, #110)"
  local hdr; hdr=$(mktemp); chmod 600 "$hdr"
  printf 'Authorization: Bearer %s\n' "$(printf '%s:%s' "$SONATYPE_USERNAME" "$SONATYPE_PASSWORD" | base64 -w0)" > "$hdr"
  local id code resp
  resp=$(mktemp)
  code=$(curl -sS -o "$resp" -w '%{http_code}' -X POST -H @"$hdr" -F "bundle=@$bundle" \
    "$CENTRAL_PORTAL_URL/api/v1/publisher/upload?name=takx-reactive-$V&publishingType=$type") || code=000
  id=$(tr -d '[:space:]' < "$resp")
  if [ "$code" != 201 ] && [ "$code" != 200 ]; then rm -f "$hdr"; die "upload refused (HTTP $code): $(head -c 500 "$resp")"; fi
  say "uploaded: deployment $id ($type)"

  local want=PUBLISHED; [ $MANUAL = 1 ] && want=VALIDATED
  local deadline=$(( $(date +%s) + TIMEOUT * 60 )) state=''
  while :; do
    code=$(curl -sS -o "$resp" -w '%{http_code}' -X POST -H @"$hdr" "$CENTRAL_PORTAL_URL/api/v1/publisher/status?id=$id") || code=000
    if [ "$code" = 200 ]; then
      state=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("deploymentState",""))' "$resp" 2>/dev/null || true)
      say "deployment $id: ${state:-unknown}"
      case "$state" in
        "$want") break ;;
        PUBLISHED) break ;;
        FAILED) rm -f "$hdr"; die "Central refused deployment $id: $(python3 -c 'import json,sys; print(json.dumps(json.load(open(sys.argv[1])).get("errors")))' "$resp" 2>/dev/null)" ;;
      esac
    else
      say "status check returned HTTP $code, retrying"
    fi
    [ "$(date +%s)" -lt $deadline ] || { rm -f "$hdr"; die "deployment $id still ${state:-unknown} after $TIMEOUT minutes: check $CENTRAL_PORTAL_URL/publishing/deployments"; }
    sleep "${CENTRAL_POLL_SECONDS:-20}"
  done
  rm -f "$hdr" "$resp"
  if [ $MANUAL = 1 ] && [ "$state" = VALIDATED ]; then
    say "deployment $id is VALIDATED and waits for you: press Publish at $CENTRAL_PORTAL_URL/publishing/deployments," \
      "then finish npm with publish.yml mode resume-npm (scripts/README.md)."
  fi
}

# --------------------------------------------------------------------------------------------- wait / published-commit

pom_url() { local v=${COORD_VER[$1]}; echo "$CENTRAL_REPO_URL/$1/$v/${1##*/}-$v.pom"; } # <group path>/<artifactId>

cmd_wait_central() {
  local deadline=$(( $(date +%s) + TIMEOUT * 60 )) a missing code
  while :; do
    missing=()
    for a in $COORD_DIRS; do
      code=$(curl -s -o /dev/null -w '%{http_code}' "$(pom_url "$a")") || code=000
      [ "$code" = 200 ] || missing+=("${a##*/} ($code)")
    done
    [ ${#missing[@]} -eq 0 ] && { say "every artifact is on $CENTRAL_REPO_URL ($(echo "$COORD_NAMES" | paste -sd' ' -))"; return; }
    [ "$(date +%s)" -lt $deadline ] || die "not on $CENTRAL_REPO_URL after $TIMEOUT minutes: ${missing[*]}. npm was not published; once they show up, finish with publish.yml mode resume-npm."
    say "waiting for $CENTRAL_REPO_URL: ${missing[*]}"
    sleep "${CENTRAL_POLL_SECONDS:-30}"
  done
}

cmd_published_commit() {
  local a pom tag commits=()
  pom=$(mktemp)
  local g kind
  while read -r kind g a _; do
    # An own-jar (the JavaFX host) may be one an earlier release published, from an earlier commit.
    [ "$kind" = own-jar ] && continue
    curl -sfS -o "$pom" "$(pom_url "${g//.//}/$a")" 2>/dev/null \
      || { rm -f "$pom"; die "$g:$a:$V is not on $CENTRAL_REPO_URL: there is nothing to resume (publish fresh)"; }
    tag=$(python3 -c 'import sys, xml.etree.ElementTree as ET
e = ET.parse(sys.argv[1]).getroot().find("{http://maven.apache.org/POM/4.0.0}scm/{http://maven.apache.org/POM/4.0.0}tag")
print((e.text or "").strip() if e is not None else "")' "$pom")
    [[ "$tag" =~ ^[0-9a-f]{40}$ ]] || { rm -f "$pom"; die "$g:$a:$V on Central has no commit in <scm><tag> (\"$tag\")"; }
    commits+=("$tag")
  done <<< "$COORDS"
  rm -f "$pom"
  [ "$(printf '%s\n' "${commits[@]}" | sort -u | wc -l)" = 1 ] \
    || die "the artifacts on Central were built from different commits: $(printf '%s\n' "${commits[@]}" | sort -u | paste -sd' ' -)"
  echo "${commits[0]}"
}

case "$CMD" in
  stage) cmd_stage ;;
  sign) cmd_sign ;;
  verify) cmd_verify ;;
  upload) cmd_upload ;;
  wait-central) cmd_wait_central ;;
  published-commit) cmd_published_commit ;;
  own-versions) cmd_own_versions ;;
  *) die "unknown command $CMD (stage, sign, verify, own-versions, upload, wait-central, published-commit)" ;;
esac
