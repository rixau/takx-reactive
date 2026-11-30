#!/usr/bin/env node
// npm lifecycle hook for sdk/ and cli/ (docs/decisions/100-license-source.md). Run from the package directory.
//
//   node ../scripts/license-pack.mjs prepack   copies the root LICENSE into the package so npm packs it; while
//                                              license.txt is PENDING there is none, and it says so and goes on.
//   node ../scripts/license-pack.mjs publish   (prepublishOnly) refuses to publish while license.txt is PENDING.
//
// Both fail when package.json's "license" differs from license.txt.
import { copyFileSync, existsSync, readFileSync, rmSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const PENDING = 'PENDING';
const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const pkgDir = process.cwd();
const mode = process.argv[2];

function fail(msg) {
  console.error(`license: ${msg}`);
  process.exit(1);
}

if (mode !== 'prepack' && mode !== 'publish') fail('usage: license-pack.mjs prepack|publish');

const license = readFileSync(join(root, 'license.txt'), 'utf-8').trim();
const pkg = JSON.parse(readFileSync(join(pkgDir, 'package.json'), 'utf-8'));
if (pkg.license !== license) {
  fail(`${pkg.name}'s package.json says "license": ${JSON.stringify(pkg.license)}, license.txt says ${license}. ` +
    'Run scripts/set-license.sh to set both.');
}

const copy = join(pkgDir, 'LICENSE');
if (mode === 'publish') {
  if (license === PENDING) {
    fail(`refusing to publish ${pkg.name}: license.txt is ${PENDING}, the owner hasn't picked a license (#109).`);
  }
  // prepublishOnly runs before prepack, which copies it into the package.
  const src = join(root, 'LICENSE');
  if (!existsSync(src) || statSync(src).size === 0) fail(`refusing to publish ${pkg.name}: no LICENSE at the repo root.`);
} else if (license === PENDING) {
  // Never pack a stale copy from an earlier license.
  rmSync(copy, { force: true });
  console.error(`license: license.txt is ${PENDING}; ${pkg.name} is packed without a LICENSE (#109).`);
} else {
  const src = join(root, 'LICENSE');
  if (!existsSync(src) || statSync(src).size === 0) fail(`license.txt is ${license} but there is no LICENSE at the repo root.`);
  copyFileSync(src, copy);
}
