#!/usr/bin/env bash
# publish-maven.sh: the Maven Central half of publish.yml (#104).
#
# The jars are staged into a directory with Gradle's publishToMavenLocal, signed and checksummed here with gpg
# (outside Gradle, so the signing key never meets the build), checked against Central's rules, then uploaded to the
# Central Portal as one bundle. A dry run runs every step but the upload, on the same files.
#
#   scripts/publish-maven.sh stage   [--dir DIR] [--commit SHA]
#       ./gradlew publishToMavenLocal into DIR (default build/staging-deploy), POMs carrying <scm><tag>SHA</tag>
#       (default: HEAD). Builds the jars if needed. Leaves only dev/atakreactive/<artifact>/<version>/.
#   scripts/publish-maven.sh sign    [--dir DIR] (--throwaway | key from $SIGNING_KEY, $SIGNING_PASSWORD)
#       Writes <file>.asc, .md5, .sha1, .sha256 and .sha512 for every artifact file, and DIR.pubkey.asc (the public key,
#       for verify). Central requires .md5/.sha1 and serves .sha256/.sha512 when the bundle carries them (#148): a
#       consumer pins the runtime by the .sha256 Central serves beside it.
#       --throwaway generates a one-day key in a temporary keyring first (dry runs, tests); never a real key.
#   scripts/publish-maven.sh verify  [--dir DIR] [--unsigned] [--strict] [--commit SHA]
#       What Central checks that can be checked offline: every published artifactId (from */build.gradle) and only
#       those, at version.txt; a POM, jar, sources and javadoc jar each; a valid .asc from DIR.pubkey.asc and matching
#       .md5/.sha1/.sha256/.sha512 for every file (not with --unsigned); POM coordinates, name, description, url,
#       license, developer, scm; no dependencies; no TAKX or JavaFX jars; takx-runtime is a release build and
#       takx-runtime-dev a dev build.
#       Without --strict, a PENDING license or a missing/other scm tag is a warning; with it, an error.
#   scripts/publish-maven.sh upload  [--dir DIR] --commit SHA (--dry-run | --publish) [--manual]
#       Verifies (--strict when publishing), zips the bundle and, with --publish, uploads it to the Central Portal
#       (needs $SONATYPE_USERNAME / $SONATYPE_PASSWORD, a Portal user token) and waits until it is PUBLISHED
#       (or VALIDATED with --manual: the owner then presses Publish in the Portal). --dry-run never touches the network
#       or the credentials.
#   scripts/publish-maven.sh wait-central [--timeout MINUTES]
#       Waits until every artifact's POM at version.txt is served by repo1.maven.org (what Gradle and npm users
#       resolve). npm goes out only after this.
#   scripts/publish-maven.sh published-commit [--version V]
#       Prints the commit every artifact on Central at version.txt was built from (their <scm><tag>), or fails if they
#       aren't all there or disagree. Resuming npm builds that commit. Every command reads version.txt; --version
#       overrides it (a resume dispatched from a branch whose version.txt has moved on).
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
COMMIT='' THROWAWAY=0 UNSIGNED=0 STRICT=0 MODE='' MANUAL=0 TIMEOUT=60 V=''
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
    -h|--help) sed -n '2,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    *) die "unknown argument $1 (see --help)" ;;
  esac
done

[ -n "$V" ] || V=$(tr -d '[:space:]' < "$ROOT/version.txt")
[ -n "$V" ] || die "version.txt is empty"
# The same list check-release.sh uses: the artifactIds the Gradle build publishes.
ARTIFACTS=$(grep -hoE "^\s*artifactId\s*=\s*'[^']+'" "$ROOT"/*/build.gradle | sed -E "s/.*'([^']+)'/\1/" | sort -u)
[ -n "$ARTIFACTS" ] || die "found no artifactIds in */build.gradle"
PUBKEY="$DIR.pubkey.asc"

# The checksum files sign writes beside every artifact file, and verify checks (each <file>.<sum> is <sum>sum's hex).
CHECKSUMS='md5 sha1 sha256 sha512'

# Files Central needs signatures and checksums for: everything in a version directory that isn't one itself.
artifact_files() {
  find "$DIR/$GROUP_PATH" -mindepth 3 -maxdepth 3 -type f \
    ! -name '*.asc' ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512' | sort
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
  say "staging $GROUP:{$(echo "$ARTIFACTS" | paste -sd, -)}:$V from $COMMIT into ${DIR#"$ROOT"/}"
  # publishToMavenLocal, not a Gradle file repository: #100's guard refuses every PublishToMavenRepository while the
  # license is PENDING, and a dry run must work then too. Strict verify (before any upload) does that job here.
  # -PtakxReactiveCentralBundle=true keeps the Gradle plugin and its marker out of the bundle until #268
  # (gradle-plugin/build.gradle).
  (cd "$ROOT" && ./gradlew --no-configuration-cache publishToMavenLocal \
    "-Dmaven.repo.local=$DIR" "-PtakxReactiveCommit=$COMMIT" -PtakxReactiveCentralBundle=true)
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
  local problems=() warnings=() f a d
  # Nothing outside dev/atakreactive/<artifact>/<version>/.
  while IFS= read -r f; do
    problems+=("unexpected file in the bundle: ${f#"$DIR"/}")
  done < <(find "$DIR" -type f | grep -vE "^$DIR/$GROUP_PATH/[^/]+/[^/]+/[^/]+$")
  local staged; staged=$(find "$DIR/$GROUP_PATH" -mindepth 1 -maxdepth 1 -type d -printf '%f\n' | sort)
  [ "$staged" = "$ARTIFACTS" ] \
    || problems+=("staged artifacts are {$(echo "$staged" | paste -sd, -)}, the build publishes {$(echo "$ARTIFACTS" | paste -sd, -)}")

  if [ $UNSIGNED = 0 ]; then
    [ -s "$PUBKEY" ] || problems+=("no public key at ${PUBKEY#"$ROOT"/} (sign writes it)")
    new_keyring
    gpg --batch --quiet --import "$PUBKEY" 2>/dev/null || problems+=("couldn't import ${PUBKEY#"$ROOT"/}")
  fi

  for a in $ARTIFACTS; do
    d="$DIR/$GROUP_PATH/$a/$V"
    [ -d "$d" ] || { problems+=("$a: no $GROUP_PATH/$a/$V/ (version.txt is $V)"); continue; }
    [ "$(find "$DIR/$GROUP_PATH/$a" -mindepth 1 -maxdepth 1 | wc -l)" = 1 ] \
      || problems+=("$a: more than one version staged: $(ls "$DIR/$GROUP_PATH/$a" | paste -sd' ' -)")
    for f in "$a-$V.pom" "$a-$V.jar" "$a-$V-sources.jar" "$a-$V-javadoc.jar"; do
      [ -s "$d/$f" ] || problems+=("$a: $f is missing or empty (Central requires a POM, the jar, sources and javadoc)")
    done
    # Nested jars that are TAKX's (never redistributed) anywhere in the artifact's jars.
    for f in "$d"/*.jar; do
      [ -f "$f" ] || continue
      if unzip -Z1 "$f" 2>/dev/null | grep -qE '(^|/)(platform|takkernel-(engine|shared))-[0-9.]+\.jar$'; then
        problems+=("$a: ${f##*/} bundles a TAKX jar")
      fi
    done
    local want='' stamp
    case "$a" in takx-runtime) want=release ;; takx-runtime-dev) want=dev ;; esac
    if [ -n "$want" ] && [ -f "$d/$a-$V.jar" ]; then
      stamp=$(unzip -p "$d/$a-$V.jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' | sed -n 's/^TAKX-Reactive-Build: //p')
      [ "$stamp" = "$want" ] || problems+=("$a: the jar is stamped \"$stamp\", must be a $want build (#71)")
    fi
  done

  # POM rules (https://central.sonatype.org/publish/requirements/), parsed properly.
  local out
  out=$(python3 - "$DIR" "$V" "$GROUP" "$GROUP_PATH" "$COMMIT" $ARTIFACTS <<'PY'
import sys, xml.etree.ElementTree as ET
root, v, group, gpath, commit, arts = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5], sys.argv[6:]
ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
def t(e, path):
    x = e.find(path, ns)
    return (x.text or '').strip() if x is not None else ''
for a in arts:
    p = f"{root}/{gpath}/{a}/{v}/{a}-{v}.pom"
    try:
        pom = ET.parse(p).getroot()
    except FileNotFoundError:
        continue  # reported as missing already
    except ET.ParseError as e:
        print(f"P\t{a}: the POM isn't valid XML: {e}"); continue
    for tag, want in (('m:groupId', group), ('m:artifactId', a), ('m:version', v)):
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
    if deps:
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

# --------------------------------------------------------------------------------------------------------- upload

cmd_upload() {
  [ -n "$MODE" ] || die "upload needs --dry-run or --publish"
  [ -n "$COMMIT" ] || die "upload needs --commit SHA (the commit the artifacts were staged from)"
  local verify_args=(--dir "$DIR" --commit "$COMMIT")
  [ "$MODE" = publish ] && verify_args+=(--strict)
  "$0" verify "${verify_args[@]}"

  local bundle="$DIR.bundle.zip"
  rm -f "$bundle"
  (cd "$DIR" && zip -q -r -X "$bundle" "$GROUP_PATH")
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

pom_url() { echo "$CENTRAL_REPO_URL/$GROUP_PATH/$1/$V/$1-$V.pom"; }

cmd_wait_central() {
  local deadline=$(( $(date +%s) + TIMEOUT * 60 )) a missing code
  while :; do
    missing=()
    for a in $ARTIFACTS; do
      code=$(curl -s -o /dev/null -w '%{http_code}' "$(pom_url "$a")") || code=000
      [ "$code" = 200 ] || missing+=("$a ($code)")
    done
    [ ${#missing[@]} -eq 0 ] && { say "every artifact is on $CENTRAL_REPO_URL at $V"; return; }
    [ "$(date +%s)" -lt $deadline ] || die "not on $CENTRAL_REPO_URL after $TIMEOUT minutes: ${missing[*]}. npm was not published; once they show up, finish with publish.yml mode resume-npm."
    say "waiting for $CENTRAL_REPO_URL: ${missing[*]}"
    sleep "${CENTRAL_POLL_SECONDS:-30}"
  done
}

cmd_published_commit() {
  local a pom tag commits=()
  pom=$(mktemp)
  for a in $ARTIFACTS; do
    curl -sfS -o "$pom" "$(pom_url "$a")" 2>/dev/null \
      || { rm -f "$pom"; die "$GROUP:$a:$V is not on $CENTRAL_REPO_URL: there is nothing to resume (publish fresh)"; }
    tag=$(python3 -c 'import sys, xml.etree.ElementTree as ET
e = ET.parse(sys.argv[1]).getroot().find("{http://maven.apache.org/POM/4.0.0}scm/{http://maven.apache.org/POM/4.0.0}tag")
print((e.text or "").strip() if e is not None else "")' "$pom")
    [[ "$tag" =~ ^[0-9a-f]{40}$ ]] || { rm -f "$pom"; die "$GROUP:$a:$V on Central has no commit in <scm><tag> (\"$tag\")"; }
    commits+=("$tag")
  done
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
  *) die "unknown command $CMD (stage, sign, verify, upload, wait-central, published-commit)" ;;
esac
