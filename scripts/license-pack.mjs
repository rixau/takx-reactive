#!/usr/bin/env node
// The licence rules and npm hooks (docs/decisions/109-licenses.md, which amends 100-license-source.md).
//
// license.txt holds one licence per component, as `component=ID` lines (`#` comments and blank lines are ignored):
//   java  takx-bridge, takx-runtime, takx-runtime-dev and the example plugin; its text is the root LICENSE
//   sdk   @takx-reactive/sdk; its text is sdk/LICENSE
//   cli   @takx-reactive/cli; its text is cli/LICENSE
// Each ID is PENDING or exactly a key of scripts/license-ids.json (no SPDX expressions), the list Gradle reads too.
//
//   node scripts/license-pack.mjs valid [FILE]       exits 0 when FILE (default: license.txt) follows that rule:
//                                                    every component exactly once, nothing else, each id known.
//   node scripts/license-pack.mjs valid-id ID        exits 0 when ID is PENDING or a known id.
//   node scripts/license-pack.mjs get COMPONENT      prints COMPONENT's id (after checking the whole file).
//   node scripts/license-pack.mjs text ID FILE       exits 0 when FILE looks like ID's licence text: its first
//                                                    non-blank line and the phrases in license-ids.json. A sanity
//                                                    check that the right text sits in the right place, not a
//                                                    full comparison.
//   node ../scripts/license-pack.mjs prepack         (from sdk/ or cli/) checks that the package's own LICENSE is
//                                                    its licence's text, so npm packs the right one.
//   node ../scripts/license-pack.mjs publish         (prepublishOnly) refuses to publish unless the package's
//                                                    licence is a real id with its LICENSE.
//
// prepack and publish also fail when package.json disagrees with license.txt: "license" must equal the package's
// id, and "private": true must be there exactly while it is PENDING. That field is the hard npm guard: npm and pnpm
// refuse to publish a private package whatever the flags (--ignore-scripts, a packed tarball), which this hook can't.
import { existsSync, readFileSync } from 'node:fs';
import { basename, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const PENDING = 'PENDING';
const COMPONENTS = ['java', 'sdk', 'cli'];
const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const ids = JSON.parse(readFileSync(join(root, 'scripts', 'license-ids.json'), 'utf-8'));
const [mode, ...args] = process.argv.slice(2);

function fail(msg) {
  console.error(`license: ${msg}`);
  process.exit(1);
}

/** PENDING, or exactly one of the known SPDX ids (no expressions). */
const isValidId = (value) => value === PENDING || Object.prototype.hasOwnProperty.call(ids, value);

/** Parses license.txt; returns { values, problems }. */
function parse(file) {
  if (!existsSync(file)) return { values: {}, problems: [`there is no ${file}`] };
  const values = {};
  const problems = [];
  readFileSync(file, 'utf-8').split('\n').forEach((raw, i) => {
    const line = raw.trim();
    if (line === '' || line.startsWith('#')) return;
    const m = /^([a-z]+)=(\S+)$/.exec(line);
    if (!m) return problems.push(`line ${i + 1} ("${line}") is not component=ID`);
    const [, component, id] = m;
    if (!COMPONENTS.includes(component)) return problems.push(`line ${i + 1}: unknown component "${component}" (${COMPONENTS.join(', ')})`);
    if (component in values) return problems.push(`line ${i + 1}: ${component} is set twice`);
    values[component] = id;
    if (!isValidId(id)) {
      problems.push(`${component}=${id}: '${id}' is neither ${PENDING} nor a known SPDX id ` +
        `(${Object.keys(ids).join(', ')}); add it to scripts/license-ids.json`);
    }
  });
  for (const c of COMPONENTS) if (!(c in values)) problems.push(`no ${c}= line`);
  return { values, problems };
}

function load(file = join(root, 'license.txt')) {
  const { values, problems } = parse(file);
  if (problems.length) fail(`${file}: ${problems.join('; ')}`);
  return values;
}

/** Problems with FILE as ID's licence text ([] when it looks right). */
function textProblems(id, file) {
  if (!existsSync(file) || readFileSync(file).length === 0) return [`there is no ${file}`];
  const text = readFileSync(file, 'utf-8');
  const want = ids[id].text;
  const first = text.split('\n').map((l) => l.trim()).find((l) => l !== '');
  const problems = [];
  if (first !== want[0]) problems.push(`${file} starts with "${first}", not "${want[0]}" (the ${id} text)`);
  for (const phrase of want.slice(1)) if (!text.includes(phrase)) problems.push(`${file} lacks "${phrase}" (the ${id} text)`);
  return problems;
}

switch (mode) {
  case 'valid': {
    const { problems } = parse(args[0] ?? join(root, 'license.txt'));
    if (problems.length) fail(problems.join('; '));
    process.exit(0);
  }
  case 'valid-id':
    if (!isValidId(args[0] ?? '')) {
      fail(`'${args[0] ?? ''}' is neither ${PENDING} nor a known SPDX id (${Object.keys(ids).join(', ')}); ` +
        'add it to scripts/license-ids.json');
    }
    process.exit(0);
  case 'get': {
    if (!COMPONENTS.includes(args[0])) fail(`usage: license-pack.mjs get ${COMPONENTS.join('|')}`);
    console.log(load()[args[0]]);
    process.exit(0);
  }
  case 'text': {
    const [id, file] = args;
    if (!id || !file || !Object.prototype.hasOwnProperty.call(ids, id)) fail('usage: license-pack.mjs text <known SPDX id> <file>');
    const problems = textProblems(id, file);
    if (problems.length) fail(problems.join('; '));
    process.exit(0);
  }
  case 'prepack':
  case 'publish':
    break;
  default:
    fail('usage: license-pack.mjs valid [FILE] | valid-id ID | get COMPONENT | text ID FILE | prepack | publish');
}

// prepack / publish, from sdk/ or cli/.
const pkgDir = process.cwd();
const component = basename(pkgDir);
if (component !== 'sdk' && component !== 'cli') fail(`run ${mode} from sdk/ or cli/, not ${pkgDir}`);
const license = load()[component];
const pkg = JSON.parse(readFileSync(join(pkgDir, 'package.json'), 'utf-8'));
if (pkg.license !== license) {
  fail(`${pkg.name}'s package.json says "license": ${JSON.stringify(pkg.license)}, license.txt says ${component}=${license}. ` +
    `Run scripts/set-license.sh ${component} ${license}.`);
}
if ((pkg.private === true) !== (license === PENDING)) {
  fail(`${pkg.name}'s package.json must have "private": true exactly while license.txt says ${component}=${PENDING} ` +
    `(it has ${JSON.stringify(pkg.private)}). Run scripts/set-license.sh ${component} ${license}.`);
}
if (license === PENDING) {
  if (mode === 'publish') fail(`refusing to publish ${pkg.name}: license.txt says ${component}=${PENDING}.`);
  console.error(`license: license.txt says ${component}=${PENDING}; ${pkg.name}'s LICENSE isn't checked.`);
  process.exit(0);
}
// npm always packs a LICENSE at the package root, so the package's own file is what ships.
const problems = textProblems(license, join(pkgDir, 'LICENSE'));
if (problems.length) fail(`${mode === 'publish' ? `refusing to publish ${pkg.name}: ` : ''}${problems.join('; ')}`);
