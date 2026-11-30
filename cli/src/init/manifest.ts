import { createHash } from 'node:crypto';
import { CliError } from '../lib/errors';
import { type FileOwner, type PlannedFile } from './scaffold';
import { classNameFor, type PluginNames, validateId, validateName, validatePackage } from './names';

/**
 * The upgrade manifest: what `init` wrote, so a re-run can tell an untouched generated file from one the author
 * edited. Committed with the project. Format and rules: docs/decisions/73-init-upgrade.md.
 */
export const MANIFEST_PATH = '.takx-reactive/manifest.json';

/** The manifest format this CLI reads and writes. */
export const MANIFEST_SCHEMA_VERSION = 1;

export interface ManifestEntry {
  /** The template it was rendered from, `<layer>/<path>`. */
  template: string;
  owner: FileOwner;
  /** {@link contentHash} of the bytes `init` wrote. */
  sha256: string;
}

/** The scaffold options a re-run needs to render the templates the same way (only for files new in a template). */
export interface ManifestOptions {
  name: string;
  package: string;
  id: string;
  local: boolean;
  selfCheck: boolean;
}

export interface Manifest {
  schemaVersion: typeof MANIFEST_SCHEMA_VERSION;
  /** The CLI (and so template) version that last ran `init` here. */
  cliVersion: string;
  options: ManifestOptions;
  /** Keyed by the file's path in the project, `/`-separated. */
  files: Record<string, ManifestEntry>;
}

/**
 * sha256 of a file's content, with CRLF read as LF for text (anything without a NUL byte), so a Windows checkout
 * with `core.autocrlf` doesn't make every generated file look edited.
 */
export function contentHash(content: Buffer): string {
  const text = !content.includes(0);
  const normalised = text ? Buffer.from(content.toString('latin1').replaceAll('\r\n', '\n'), 'latin1') : content;
  return createHash('sha256').update(normalised).digest('hex');
}

export function entryFor(f: PlannedFile, content: Buffer = f.content): ManifestEntry {
  return { template: f.template, owner: f.owner, sha256: contentHash(content) };
}

export function namesOf(o: ManifestOptions): PluginNames {
  return { name: o.name, package: o.package, id: o.id, className: classNameFor(o.name) };
}

/** Deterministic JSON (sorted file keys, trailing newline), so an unchanged manifest serialises to the same bytes. */
export function serializeManifest(m: Manifest): string {
  const files: Record<string, ManifestEntry> = {};
  for (const k of Object.keys(m.files).sort()) {
    const e = m.files[k]!;
    files[k] = { template: e.template, owner: e.owner, sha256: e.sha256 };
  }
  const { name, package: pkg, id, local, selfCheck } = m.options;
  const out = {
    schemaVersion: m.schemaVersion,
    cliVersion: m.cliVersion,
    options: { name, package: pkg, id, local, selfCheck },
    files,
  };
  return `${JSON.stringify(out, null, 2)}\n`;
}

/** Compare dotted numeric versions (`0.1.0`, `1.2.3-rc.1` compares on `1.2.3`). */
export function compareVersions(a: string, b: string): number {
  const parts = (v: string) => v.split(/[-+]/)[0]!.split('.').map((n) => Number.parseInt(n, 10) || 0);
  const pa = parts(a);
  const pb = parts(b);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] ?? 0) - (pb[i] ?? 0);
    if (d !== 0) return Math.sign(d);
  }
  return 0;
}

/** Parse and validate a manifest. Throws a {@link CliError} naming the problem. */
export function parseManifest(text: string, path = MANIFEST_PATH): Manifest {
  const bad = (why: string) =>
    new CliError(
      `${path} is invalid: ${why}.`,
      1,
      `It is written by "takx-reactive init". Delete it to have init treat every existing file as customised.`,
    );
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch (e) {
    throw bad(`not JSON (${(e as Error).message})`);
  }
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) throw bad('expected a JSON object');
  const o = raw as Record<string, unknown>;
  if (o.schemaVersion !== MANIFEST_SCHEMA_VERSION) {
    if (typeof o.schemaVersion === 'number' && o.schemaVersion > MANIFEST_SCHEMA_VERSION) {
      throw new CliError(
        `${path} has schemaVersion ${o.schemaVersion}, newer than this CLI understands (${MANIFEST_SCHEMA_VERSION}).`,
        1,
        'Run the newest CLI: npx @takx-reactive/cli@latest init',
      );
    }
    throw bad(`"schemaVersion" must be ${MANIFEST_SCHEMA_VERSION}`);
  }
  if (typeof o.cliVersion !== 'string' || !/^\d+(\.\d+)*([-+][\w.]+)?$/.test(o.cliVersion)) {
    throw bad('"cliVersion" must be a version');
  }
  const opts = o.options as Record<string, unknown> | undefined;
  if (typeof opts !== 'object' || opts === null) throw bad('"options" must be an object');
  // The names become paths and Java source on a re-run, so they get init's own validation.
  for (const [key, validate] of [
    ['name', validateName],
    ['package', validatePackage],
    ['id', validateId],
  ] as const) {
    const v = opts[key];
    if (typeof v !== 'string' || validate(v) !== null) throw bad(`"options.${key}" is not a valid ${key}`);
  }
  if (typeof opts.local !== 'boolean' || typeof opts.selfCheck !== 'boolean') {
    throw bad('"options.local" and "options.selfCheck" must be booleans');
  }
  const files = o.files as Record<string, unknown> | undefined;
  if (typeof files !== 'object' || files === null || Array.isArray(files)) throw bad('"files" must be an object');
  for (const [p, e] of Object.entries(files)) {
    const entry = e as Record<string, unknown> | null;
    if (
      typeof entry !== 'object' ||
      entry === null ||
      typeof entry.template !== 'string' ||
      (entry.owner !== 'cli' && entry.owner !== 'author') ||
      typeof entry.sha256 !== 'string' ||
      !/^[0-9a-f]{64}$/.test(entry.sha256)
    ) {
      throw bad(`the entry for "${p}" needs "template", "owner" (cli|author) and a hex "sha256"`);
    }
  }
  return o as unknown as Manifest;
}
