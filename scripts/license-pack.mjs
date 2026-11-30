#!/usr/bin/env node
// The license rule and npm hooks (docs/decisions/100-license-source.md).
//
//   node scripts/license-pack.mjs valid [ID]   exits 0 when ID (default: license.txt) is PENDING or exactly a key of
//                                              scripts/license-ids.json, the list Gradle reads too. This is the one
//                                              validity rule; set-license.sh and check-license.sh call it.
//   node ../scripts/license-pack.mjs prepack   (from sdk/ or cli/) copies the root LICENSE into the package so npm
//                                              packs it; while license.txt is PENDING there is none, and it says so.
//   node ../scripts/license-pack.mjs publish   (prepublishOnly) refuses to publish unless license.txt is a valid
//                                              real id with a LICENSE.
//
// prepack and publish also fail when package.json disagrees with license.txt: "license" must equal it, and
// "private": true must be there exactly while it is PENDING. That field is the hard npm guard: npm and pnpm refuse to
// publish a private package whatever the flags (--ignore-scripts, a packed tarball), which this hook can't cover.
import { copyFileSync, existsSync, readFileSync, rmSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const PENDING = 'PENDING';
const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const ids = JSON.parse(readFileSync(join(root, 'scripts', 'license-ids.json'), 'utf-8'));
const [mode, arg] = process.argv.slice(2);

function fail(msg) {
  console.error(`license: ${msg}`);
  process.exit(1);
}

/** The rule: PENDING, or exactly one of the known SPDX ids (no expressions). */
function isValid(value) {
  return value === PENDING || Object.prototype.hasOwnProperty.call(ids, value);
}

const readValue = () => readFileSync(join(root, 'license.txt'), 'utf-8').trim();

if (mode === 'valid') {
  const value = arg ?? readValue();
  if (!isValid(value)) {
    fail(`'${value}' is neither ${PENDING} nor a known SPDX id (${Object.keys(ids).join(', ')}); ` +
      'add it to scripts/license-ids.json');
  }
  process.exit(0);
}
if (mode !== 'prepack' && mode !== 'publish') fail('usage: license-pack.mjs valid [ID] | prepack | publish');

const pkgDir = process.cwd();
const license = readValue();
const pkg = JSON.parse(readFileSync(join(pkgDir, 'package.json'), 'utf-8'));
if (!isValid(license)) fail(`license.txt says '${license}', which is neither ${PENDING} nor a known SPDX id.`);
if (pkg.license !== license) {
  fail(`${pkg.name}'s package.json says "license": ${JSON.stringify(pkg.license)}, license.txt says ${license}. ` +
    'Run scripts/set-license.sh to set both.');
}
if ((pkg.private === true) !== (license === PENDING)) {
  fail(`${pkg.name}'s package.json must have "private": true exactly while license.txt is ${PENDING} ` +
    `(it has ${JSON.stringify(pkg.private)}). Run scripts/set-license.sh.`);
}

const copy = join(pkgDir, 'LICENSE');
const src = join(root, 'LICENSE');
const hasLicenseText = existsSync(src) && statSync(src).size > 0;
if (mode === 'publish') {
  if (license === PENDING) {
    fail(`refusing to publish ${pkg.name}: license.txt is ${PENDING}, the owner hasn't picked a license (#109).`);
  }
  // prepublishOnly runs before prepack, which copies it into the package.
  if (!hasLicenseText) fail(`refusing to publish ${pkg.name}: no LICENSE at the repo root.`);
} else if (license === PENDING) {
  // Never pack a stale copy from an earlier license.
  rmSync(copy, { force: true });
  console.error(`license: license.txt is ${PENDING}; ${pkg.name} is packed without a LICENSE (#109).`);
} else {
  if (!hasLicenseText) fail(`license.txt is ${license} but there is no LICENSE at the repo root.`);
  copyFileSync(src, copy);
}
