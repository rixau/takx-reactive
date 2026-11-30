#!/usr/bin/env bash
# Sets the release's license (docs/decisions/100-license-source.md): writes license.txt and mirrors it into the
# "license" field of sdk/ and cli/ package.json and their lockfiles, which their tests compare with license.txt.
# PENDING also sets "private": true in both package.json files (npm and pnpm then refuse to publish them, whatever the
# flags); a real id removes it.
#
#   scripts/set-license.sh GPL-3.0-only     # an SPDX id from scripts/license-ids.json
#   scripts/set-license.sh PENDING          # back to the placeholder
#
# It does not write LICENSE: add the license text yourself, then run scripts/check-license.sh.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
ID=${1:-}
[ -n "$ID" ] && [ $# -eq 1 ] || { echo "usage: $0 <SPDX id>|PENDING" >&2; exit 2; }
# The one validity rule (scripts/license-pack.mjs valid): PENDING or exactly a key of scripts/license-ids.json.
node "$ROOT/scripts/license-pack.mjs" valid "$ID" || exit 1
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
// "private": true while PENDING is the npm guard no flag skips (npm and pnpm refuse to publish a private package).
edit('package.json', (j) => {
  j.license = id;
  if (id === 'PENDING') j.private = true; else delete j.private;
});
edit('package-lock.json', (j) => { j.packages[''].license = id; });
JS
done
echo "license.txt, sdk/ and cli/ package.json (and lockfiles) now say $ID"
[ "$ID" = PENDING ] || [ -s "$ROOT/LICENSE" ] || echo "Now add the $ID text as LICENSE at the repo root."
