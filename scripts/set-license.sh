#!/usr/bin/env bash
# Sets one component's licence (#109): rewrites its line in license.txt and, for sdk and
# cli, mirrors it into the "license" field of that package's package.json and lockfile, which its tests compare with
# license.txt. PENDING also sets "private": true in that package.json (npm and pnpm then refuse to publish it,
# whatever the flags); a real id removes it.
#
#   scripts/set-license.sh java GPL-3.0-only    # takx-bridge, takx-runtime, takx-runtime-dev, the example plugin
#   scripts/set-license.sh sdk MIT              # @takx-reactive/sdk
#   scripts/set-license.sh cli PENDING          # @takx-reactive/cli and the Gradle plugin
#                                               # (dev.atakreactive:takx-gradle-plugin, #262); back to the placeholder
#
# It does not write the licence text: java's is the root LICENSE, sdk's and cli's are sdk/LICENSE and cli/LICENSE
# (cli/LICENSE also goes into the Gradle plugin's jars, and its POM names the cli= licence: changing cli changes both).
# Put the text there yourself, then run scripts/check-license.sh.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
usage() { echo "usage: $0 java|sdk|cli <SPDX id>|PENDING" >&2; exit 2; }
[ $# -eq 2 ] || usage
COMPONENT=$1 ID=$2
case "$COMPONENT" in java|sdk|cli) ;; *) usage ;; esac
# The one validity rule (scripts/license-pack.mjs): PENDING or exactly a key of scripts/license-ids.json.
node "$ROOT/scripts/license-pack.mjs" valid-id "$ID" || exit 1
node "$ROOT/scripts/license-pack.mjs" valid || { echo "Fix license.txt first." >&2; exit 1; }
sed -i "s|^$COMPONENT=.*|$COMPONENT=$ID|" "$ROOT/license.txt"
if [ "$COMPONENT" != java ]; then
  node - "$ROOT/$COMPONENT" "$ID" <<'JS'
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
fi
text=LICENSE; [ "$COMPONENT" = java ] || text=$COMPONENT/LICENSE
echo "license.txt now says $COMPONENT=$ID$([ "$COMPONENT" = java ] || echo ", and so do $COMPONENT/package.json and its lockfile")"
if [ "$ID" != PENDING ] && ! node "$ROOT/scripts/license-pack.mjs" text "$ID" "$ROOT/$text" 2>/dev/null; then
  echo "Now put the $ID text in $text."
fi
