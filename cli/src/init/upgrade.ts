import { chmodSync, existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, renameSync, rmdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { CliError, UsageError } from '../lib/errors';
import { parseProjectConfig, PROJECT_MARKER, PROJECT_SCHEMA_VERSION } from '../lib/project';
import {
  compareVersions,
  contentHash,
  entryFor,
  type Manifest,
  MANIFEST_PATH,
  MANIFEST_SCHEMA_VERSION,
  type ManifestOptions,
  parseManifest,
  serializeManifest,
} from './manifest';
import { type PlannedFile } from './scaffold';

/**
 * Re-running `init` in a takx-reactive project: upgrade CLI-owned files the author hasn't edited, keep everything
 * else. Rules: docs/decisions/73-init-upgrade.md.
 *
 * {@link planUpgrade} reads the project and decides everything; {@link applyUpgrade} only performs the planned writes.
 * `--dry-run` prints the same report and skips the second step, so the two can't disagree.
 */

/** Suffix of the current template written next to a CLI-owned file the author edited. */
export const NEW_SUFFIX = '.takx-reactive-new';

export type ReportLine = { level: 'detail' | 'warn'; text: string };

export type Op =
  | { kind: 'write'; path: string; content: Buffer; executable: boolean; create: boolean }
  | { kind: 'append'; path: string; text: string }
  | { kind: 'remove'; path: string; pruneDir?: boolean };

export interface UpgradePlan {
  /** What happens to each file, in order. Printed by both a real run and `--dry-run`. */
  report: ReportLine[];
  /** Settings the author should add by hand, with the exact line. */
  advice: string[];
  ops: Op[];
  /** CLI-owned files the author edited (kept; the template is next to them). */
  customised: string[];
  /** The manifest had none: every existing file was treated as customised unless identical to the template. */
  noManifest: boolean;
}

export interface UpgradeInput {
  root: string;
  /** The current templates rendered with {@link UpgradeInput.options}. */
  files: PlannedFile[];
  options: ManifestOptions;
  manifest: Manifest | null;
  cliVersion: string;
  /** CLI-owned paths the author named with `--replace`: replaced even when edited. */
  replace: ReadonlySet<string>;
  /** The marker's text after migration, when it needs rewriting. */
  migratedMarker?: { text: string; from: number };
  /** Files earlier templates wrote that this one doesn't (default {@link RETIRED_FILES}). */
  retired?: readonly RetiredFile[];
}

/**
 * A file an earlier template wrote that the CLI no longer ships. A re-run removes it while it is unedited: its hash is
 * one of `sha256` (what each earlier CLI wrote, for projects without a manifest) or its manifest entry's. An edited
 * copy is kept with a warning. Never recreated, since it is no longer a template.
 */
export interface RetiredFile {
  path: string;
  /** {@link contentHash} of every version a released or loop-era template wrote. */
  sha256: readonly string[];
  /** Why it went, for the report. */
  why: string;
  /** What to do with an edited copy, for the warning. */
  ifEdited: string;
}

export const RETIRED_FILES: readonly RetiredFile[] = [
  {
    // #88 shipped it; #112's owner answer moved it out of the public repo and npm (docs/decisions/112-takx-jar-list-private.md).
    path: 'gradle/takx-reactive/takx-jars-5.8.0.txt',
    sha256: ['4c1e3fcf65f4634904060d9caefca93a46c4fe152e09171cbd957dfde974e84a'],
    why: 'the TAKX jar list is no longer part of the template',
    ifEdited:
      'takx-reactive.gradle no longer reads it. Delete it, or keep it out of the repo and point takxReactive.takxJarList ' +
      '(or TAKX_JAR_LIST) at it to use it as the jar guard\'s TAKX jar list',
  },
];

/** Read the manifest, or null if the project has none. Refuses one written by a newer CLI. */
export function readManifest(root: string, cliVersion: string): Manifest | null {
  const p = join(root, ...MANIFEST_PATH.split('/'));
  if (!existsSync(p)) return null;
  const m = parseManifest(readFileSync(p, 'utf-8'), MANIFEST_PATH);
  if (compareVersions(m.cliVersion, cliVersion) > 0) {
    throw new CliError(
      `This project was last set up by takx-reactive ${m.cliVersion}, newer than this CLI (${cliVersion}); nothing was changed.`,
      1,
      'Run the newest CLI: npx @takx-reactive/cli@latest init',
    );
  }
  return m;
}

/** Marker migrations: `MARKER_MIGRATIONS[n]` turns a schemaVersion-n marker into n+1. None yet (1 is the first). */
export const MARKER_MIGRATIONS: Readonly<Record<number, (o: Record<string, unknown>) => Record<string, unknown>>> = {};

/**
 * Bring an older marker up to {@link PROJECT_SCHEMA_VERSION}. Null when it is current already. A newer or invalid
 * marker throws {@link parseProjectConfig}'s error.
 */
export function migrateMarker(
  text: string,
  migrations: Readonly<Record<number, (o: Record<string, unknown>) => Record<string, unknown>>> = MARKER_MIGRATIONS,
): { text: string; from: number } | null {
  let raw: Record<string, unknown>;
  try {
    raw = JSON.parse(text) as Record<string, unknown>;
  } catch {
    parseProjectConfig(text);
    return null;
  }
  const from = raw?.schemaVersion;
  if (typeof from !== 'number' || !Number.isInteger(from) || from >= PROJECT_SCHEMA_VERSION) {
    parseProjectConfig(text);
    return null;
  }
  let v = from;
  while (v < PROJECT_SCHEMA_VERSION) {
    const step = migrations[v];
    if (!step) {
      throw new CliError(
        `${PROJECT_MARKER} has schemaVersion ${v}, which this CLI can't migrate to ${PROJECT_SCHEMA_VERSION}.`,
        1,
        'Fix it by hand (docs/decisions/70-project-marker.md has the format).',
      );
    }
    raw = step(raw);
    if (raw.schemaVersion !== v + 1) throw new Error(`marker migration from ${v} must set schemaVersion ${v + 1}`);
    v++;
  }
  const out = `${JSON.stringify(raw, null, 2)}\n`;
  parseProjectConfig(out);
  return { text: out, from };
}

/**
 * Why a path can't be written safely, or null. Every existing component under the root must be a real directory
 * (the file itself a regular file), so a symlink can't lead a write outside the project.
 */
function unsafeReason(root: string, rel: string): string | null {
  const segs = rel.split('/');
  if (segs.some((s) => s === '' || s === '.' || s === '..')) return 'not a plain relative path';
  let p = root;
  for (let i = 0; i < segs.length; i++) {
    p = join(p, segs[i]!);
    let st;
    try {
      st = lstatSync(p);
    } catch {
      return null;
    }
    if (st.isSymbolicLink()) return `${segs.slice(0, i + 1).join('/')} is a symlink`;
    if (i < segs.length - 1 && !st.isDirectory()) return `${segs.slice(0, i + 1).join('/')} is not a directory`;
    if (i === segs.length - 1 && !st.isFile()) return 'not a regular file';
  }
  return null;
}

const abs = (root: string, rel: string) => join(root, ...rel.split('/'));

/** Decide what a re-run does. Reads the project; writes nothing. */
export function planUpgrade(input: UpgradeInput): UpgradePlan {
  const { root, files, manifest, cliVersion } = input;
  const plan: UpgradePlan = { report: [], advice: [], ops: [], customised: [], noManifest: manifest === null };
  const detail = (text: string) => plan.report.push({ level: 'detail', text });
  const warn = (text: string) => plan.report.push({ level: 'warn', text });
  const tmpl = `the ${cliVersion} template`;

  const cliOwned = new Set(files.filter((f) => f.owner === 'cli').map((f) => f.path));
  for (const r of input.replace) {
    if (!cliOwned.has(r)) {
      throw new UsageError(
        `--replace ${r}: only CLI-owned files can be replaced (${[...cliOwned].join(', ')}); init never rewrites your own files.`,
      );
    }
  }

  if (input.migratedMarker) {
    detail(`migrate  ${PROJECT_MARKER} (schemaVersion ${input.migratedMarker.from} -> ${PROJECT_SCHEMA_VERSION})`);
    plan.ops.push({ kind: 'write', path: PROJECT_MARKER, content: Buffer.from(input.migratedMarker.text), executable: false, create: false });
  }

  for (const f of files) {
    const unsafe = unsafeReason(root, f.path);
    if (unsafe) {
      warn(`skip     ${f.path}: ${unsafe}; not followed or written`);
      continue;
    }
    const p = abs(root, f.path);
    const exists = existsSync(p);
    const entry = manifest?.files[f.path];
    const want = contentHash(f.content);

    if (f.owner === 'author') {
      // Never rewritten. Created only when it is new in this template: the manifest knows the file list init wrote
      // before, so a file it lists and that is gone was deleted by the author, and stays deleted.
      if (!exists && manifest && !entry) {
        detail(`create   ${f.path} (new in ${tmpl})`);
        plan.ops.push({ kind: 'write', path: f.path, content: f.content, executable: f.executable, create: true });
      }
      continue;
    }

    const newPath = f.path + NEW_SUFFIX;
    if (!exists) {
      detail(`create   ${f.path} (missing)`);
      plan.ops.push({ kind: 'write', path: f.path, content: f.content, executable: f.executable, create: true });
      continue;
    }
    // Once the file is (or is about to be) the current template, a side file holding exactly that template is ours
    // and redundant.
    const dropSideFile = () => {
      if (existsSync(abs(root, newPath)) && !unsafeReason(root, newPath) && contentHash(readFileSync(abs(root, newPath))) === want) {
        detail(`remove   ${newPath} (${f.path} matches ${tmpl} now)`);
        plan.ops.push({ kind: 'remove', path: newPath });
      }
    };
    const have = contentHash(readFileSync(p));
    if (have === want) {
      dropSideFile();
      continue;
    }
    if (entry && entry.sha256 === have) {
      detail(`upgrade  ${f.path} (unchanged since init wrote the ${manifest!.cliVersion} template)`);
      plan.ops.push({ kind: 'write', path: f.path, content: f.content, executable: f.executable, create: false });
      dropSideFile();
      continue;
    }
    if (input.replace.has(f.path)) {
      warn(`replace  ${f.path} (named with --replace: your edits are overwritten)`);
      plan.ops.push({ kind: 'write', path: f.path, content: f.content, executable: f.executable, create: false });
      dropSideFile();
      continue;
    }
    plan.customised.push(f.path);
    const why = entry ? 'edited since init wrote it' : 'no record of init writing it';
    warn(`keep     ${f.path}: ${why}; ${tmpl} is in ${newPath}`);
    const newUnsafe = unsafeReason(root, newPath);
    if (newUnsafe) {
      warn(`skip     ${newPath}: ${newUnsafe}; not followed or written`);
    } else if (!existsSync(abs(root, newPath)) || contentHash(readFileSync(abs(root, newPath))) !== want) {
      plan.ops.push({ kind: 'write', path: newPath, content: f.content, executable: false, create: false });
    }
  }

  planRetired(input, plan);
  checkAuthorSettings(input, plan);

  // Every template file is recorded with the hash of its current template content: what init wrote, or would have
  // written had the file not been there or been edited. A file matching its entry is the CLI's, unedited.
  const next: Manifest = {
    schemaVersion: MANIFEST_SCHEMA_VERSION,
    cliVersion,
    options: input.options,
    files: Object.fromEntries(files.map((f) => [f.path, entryFor(f)])),
  };
  const text = serializeManifest(next);
  const mp = abs(root, MANIFEST_PATH);
  const manifestUnsafe = unsafeReason(root, MANIFEST_PATH);
  if (manifestUnsafe) {
    warn(`skip     ${MANIFEST_PATH}: ${manifestUnsafe}; not followed or written`);
  } else if (!existsSync(mp) || contentHash(readFileSync(mp)) !== contentHash(Buffer.from(text))) {
    // Compared with CRLF read as LF, like every other file: a core.autocrlf checkout of an unchanged manifest is unchanged.
    detail(`${manifest ? 'update' : 'create'}   ${MANIFEST_PATH}`);
    plan.ops.push({ kind: 'write', path: MANIFEST_PATH, content: Buffer.from(text), executable: false, create: false });
  }
  return plan;
}

/** Remove each retired file init wrote and nobody edited; keep an edited one, with a warning. */
function planRetired(input: UpgradeInput, plan: UpgradePlan): void {
  const { root, files, manifest } = input;
  const current = new Set(files.map((f) => f.path));
  for (const r of input.retired ?? RETIRED_FILES) {
    if (current.has(r.path)) continue;
    const ours = new Set([...r.sha256, ...(manifest?.files[r.path] ? [manifest.files[r.path]!.sha256] : [])]);
    // The file, and a side file an earlier run may have left next to an edited copy (it holds the template as was).
    for (const path of [r.path, r.path + NEW_SUFFIX]) {
      if (!existsSync(abs(root, path))) continue;
      const unsafe = unsafeReason(root, path);
      if (unsafe) {
        plan.report.push({ level: 'warn', text: `skip     ${path}: ${unsafe}; not followed or written` });
        continue;
      }
      if (ours.has(contentHash(readFileSync(abs(root, path))))) {
        plan.report.push({ level: 'detail', text: `remove   ${path} (unedited; ${r.why})` });
        plan.ops.push({ kind: 'remove', path, pruneDir: true });
      } else if (path === r.path) {
        plan.report.push({ level: 'warn', text: `keep     ${path}: edited, so not removed, though ${r.why}. ${r.ifEdited}.` });
      }
    }
  }
}

/** Simple `key=value` / `key: value` properties (no continuations), enough to see which keys are set. */
function propertyKeys(text: string): Map<string, string> {
  const out = new Map<string, string>();
  for (const line of text.split(/\r?\n/)) {
    const m = /^\s*([^#!\s=:][^=:\s]*)\s*[=:\s]\s*(.*?)\s*$/.exec(line);
    if (m) out.set(m[1]!, m[2]!);
  }
  return out;
}

/**
 * User-owned files are never rewritten; a missing required setting gets the exact line to add. The only edit is an
 * append to gradle.properties of the web-build switch at its default, which changes no behaviour.
 */
function checkAuthorSettings(input: UpgradeInput, plan: UpgradePlan): void {
  const { root, cliVersion, options } = input;
  const read = (rel: string) => (existsSync(abs(root, rel)) && !unsafeReason(root, rel) ? readFileSync(abs(root, rel), 'utf-8') : null);

  const build = read('build.gradle');
  if (build !== null && !/^\s*apply\s*\(?\s*from\s*:\s*['"]takx-reactive\.gradle['"]/m.test(build)) {
    plan.advice.push(
      "build.gradle doesn't apply the CLI's build logic. Add this line after the plugins { } block:\n    apply from: 'takx-reactive.gradle'",
    );
  }

  const propsText = read('gradle.properties');
  if (propsText !== null) {
    const props = propertyKeys(propsText);
    const version = props.get('takxReactive.version');
    if (version === undefined) {
      plan.advice.push(`gradle.properties has no takxReactive.version (the build fails without it). Add:\n    takxReactive.version=${cliVersion}`);
    } else if (version !== cliVersion) {
      plan.advice.push(
        `gradle.properties builds against takx-reactive ${version}; this CLI's template is ${cliVersion}. To move to it, set\n` +
          `    takxReactive.version=${cliVersion}\n  and web/package.json's "@takx-reactive/sdk" to ${cliVersion} (they must match).`,
      );
    }
    if (!props.has('takxReactive.javaPackage')) {
      plan.advice.push(
        `gradle.properties has no takxReactive.javaPackage (the build fails without it). Add:\n    takxReactive.javaPackage=${options.package}`,
      );
    }
    if (!props.has('takxReactive.buildWeb')) {
      const line = 'takxReactive.buildWeb=true';
      plan.report.push({ level: 'detail', text: `append   gradle.properties: ${line} (the web-build switch, at its default)` });
      const lead = propsText === '' || propsText.endsWith('\n') ? '' : '\n';
      plan.ops.push({
        kind: 'append',
        path: 'gradle.properties',
        text: `${lead}\n# The web-build switch (added by takx-reactive init). false: build without Node from the committed web/dist.\n${line}\n`,
      });
    }
  }

  const vite = read('web/vite.config.ts');
  if (vite !== null) {
    if (!/\bbase\s*:\s*['"]\.\/['"]/.test(vite)) {
      plan.advice.push(
        "web/vite.config.ts doesn't set a relative base: TAKX serves the bundle under a token path where \"/assets/...\" gets 403. Add to defineConfig({ ... }):\n    base: './',",
      );
    }
    if (!/\bstrictPort\s*:\s*true\b/.test(vite)) {
      plan.advice.push(
        "web/vite.config.ts doesn't set strictPort: Vite moves to another port when the dev port is taken, and TAKX keeps loading the old one. Add to server: { ... }:\n    strictPort: true,",
      );
    }
  }
}

/** Perform the planned writes: new files with `wx`, replacements through a temp file and a rename. */
export function applyUpgrade(root: string, plan: UpgradePlan): void {
  for (const op of plan.ops) {
    const p = abs(root, op.path);
    const unsafe = unsafeReason(root, op.path);
    if (unsafe) throw new CliError(`${op.path} changed while init was running (${unsafe}); stopped.`);
    if (op.kind === 'remove') {
      rmSync(p, { force: true });
      // A folder only that file was in goes too (never the project root).
      const parent = dirname(p);
      if (op.pruneDir && op.path.includes('/') && existsSync(parent) && readdirSync(parent).length === 0) rmdirSync(parent);
      continue;
    }
    mkdirSync(dirname(p), { recursive: true });
    if (op.kind === 'append') {
      writeFileSync(p, op.text, { flag: 'a' });
      continue;
    }
    if (op.create) {
      writeFileSync(p, op.content, { flag: 'wx' });
    } else {
      const tmp = `${p}.takx-reactive-tmp-${process.pid}`;
      writeFileSync(tmp, op.content, { flag: 'wx' });
      renameSync(tmp, p);
    }
    if (op.executable) chmodSync(p, 0o755);
  }
}
