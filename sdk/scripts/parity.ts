// `npm run parity`: compares the built dist/index.d.ts with the pinned @atak-reactive/sdk's and fails on any
// difference sdk/parity-allowlist.json doesn't explain, and on any allowlist entry that no longer applies.
// Run `npm run build` first. `--list` prints every difference, explained or not.
// docs/decisions/31-sdk-parity-check.md.

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { check, compare, describeDts, keysOf, render, report } from './parity-lib.ts';

const sdkDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const repoRoot = path.resolve(sdkDir, '..');
const ownDts = path.join(sdkDir, 'dist', 'index.d.ts');
const refDir = path.join(sdkDir, 'node_modules', '@atak-reactive', 'sdk');
const refDts = path.join(refDir, 'dist', 'index.d.ts');
const allowlistFile = path.join(sdkDir, 'parity-allowlist.json');
const allowlistRel = path.relative(repoRoot, allowlistFile);

function fail(msg: string): never {
  console.error(`parity: ${msg}`);
  process.exit(2);
}

const pkg = JSON.parse(fs.readFileSync(path.join(sdkDir, 'package.json'), 'utf8'));
const pinned: string | undefined = pkg.devDependencies?.['@atak-reactive/sdk'];
if (!pinned || !/^\d+\.\d+\.\d+$/.test(pinned)) {
  fail(`@atak-reactive/sdk must be an exact devDependency version in sdk/package.json (found ${pinned})`);
}
if (!fs.existsSync(refDts)) fail(`${refDts} not found: run npm ci in sdk/`);
const installed = JSON.parse(fs.readFileSync(path.join(refDir, 'package.json'), 'utf8')).version;
if (installed !== pinned) fail(`installed @atak-reactive/sdk is ${installed}, package.json pins ${pinned}: run npm ci`);
if (!fs.existsSync(ownDts)) fail(`${ownDts} not found: run npm run build first`);

const ref = `@atak-reactive/sdk@${pinned}`;
const atak = describeDts(refDts);
const takx = describeDts(ownDts);
const diffs = compare(atak, takx);

if (process.argv.includes('--list')) {
  for (const d of diffs) {
    const text = d.type === 'missing' ? d.atak : d.type === 'extra' ? d.takx : `${d.atak}  ->  ${d.takx}`;
    console.log(`${d.type.padEnd(8)} ${d.key}: ${text}`);
  }
}
if (process.argv.includes('--dump')) {
  for (const [name, d] of takx) console.log(`${name}: ${render(d)}`);
}

const allowlist = JSON.parse(fs.readFileSync(allowlistFile, 'utf8'));
const result = check(diffs, allowlist, {
  repoRoot,
  takxExports: keysOf(takx),
  atakExports: new Set(atak.keys()),
});

const counts = [...result.explained.entries()].map(([c, n]) => `${n} ${c}`).join(', ');
console.log(
  `parity: ${atak.size} exports in ${ref}, ${takx.size} in @takx-reactive/sdk; ${diffs.length} differences ` +
    `(${counts || 'none'} allowlisted; ${result.behaviour} behaviour notes).`,
);

const lines = report(result, ref, allowlistRel);
if (lines.length) {
  console.error('');
  for (const l of lines) console.error(l);
  console.error('');
  console.error(
    `parity: FAILED: ${result.unexplained.length} unexplained, ${result.stale.length} stale, ` +
      `${result.invalid.length} invalid. See docs/decisions/31-sdk-parity-check.md.`,
  );
  process.exit(1);
}
console.log('parity: OK');
