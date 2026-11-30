#!/usr/bin/env bash
# Sets the release's license (docs/decisions/100-license-source.md): writes license.txt and mirrors it into the
# "license" field of sdk/ and cli/ package.json and their lockfiles, which their tests compare with license.txt.
#
#   scripts/set-license.sh GPL-3.0-only     # an SPDX id from takxLicenses in build.gradle
#   scripts/set-license.sh PENDING          # back to the placeholder
#
# It does not write LICENSE: add the license text yourself, then run scripts/check-license.sh.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
ID=${1:-}
[ -n "$ID" ] && [ $# -eq 1 ] || { echo "usage: $0 <SPDX id>|PENDING" >&2; exit 2; }
if [ "$ID" != PENDING ] && ! grep -qE "^ +'${ID//./\\.}' *: *'https?://" "$ROOT/build.gradle"; then
  echo "set-license: $ID is not in takxLicenses in build.gradle; add it there first" >&2; exit 1
fi
printf '%s\n' "$ID" > "$ROOT/license.txt"
for d in sdk cli; do
  node - "$ROOT/$d" "$ID" <<'JS'
const fs = require('node:fs');
const [dir, id] = process.argv.slice(2);
const edit = (file, f) => {
  const p = `${dir}/${file}`;
  const j = JSON.parse(fs.readFileSync(p, 'utf-8'));
  f(j);
  fs.writeFileSync(p, JSON.stringify(j, null, 2) + '\n');
};
edit('package.json', (j) => { j.license = id; });
edit('package-lock.json', (j) => { j.packages[''].license = id; });
JS
done
echo "license.txt, sdk/ and cli/ package.json (and lockfiles) now say $ID"
[ "$ID" = PENDING ] || [ -s "$ROOT/LICENSE" ] || echo "Now add the $ID text as LICENSE at the repo root."
