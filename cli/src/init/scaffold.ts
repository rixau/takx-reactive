import { chmodSync, existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, sep } from 'node:path';
import { CliError } from '../lib/errors';
import { type PluginNames } from './names';

/**
 * Renders `templates/plugin/**` (plus `templates/self-check/**` with the self-check overlay, and the Gradle wrapper
 * copied from the repo by tsup) into a file list. Rules (docs/decisions/72-init-scaffold.md):
 *
 * - A `.tmpl` file is text: `{{key}}` is replaced from the variables (an unknown key is an error) and the suffix is
 *   dropped. Every other file is copied byte for byte.
 * - A line of a `.tmpl` file ending in a comment `@if:<flag>` (`// @if:x`, `# @if:x`) is kept, without that comment,
 *   only when the flag is on.
 * - Path segments `__packagePath__` and `__className__` are replaced; a leading `_gitignore` becomes `.gitignore`
 *   (npm drops `.gitignore` files from packages).
 */
export interface TemplateVars {
  names: PluginNames;
  takxReactiveVersion: string;
  devPort: number;
  /** The `@takx-reactive/sdk` dependency spec in web/package.json. */
  sdkDependency: string;
  /** `init --local`: dev.atakreactive from ~/.m2. */
  local: boolean;
  /** `init --self-check`: the headless self-check overlay. */
  selfCheck: boolean;
}

/**
 * Who owns a generated file (docs/decisions/73-init-upgrade.md). `cli`: the CLI replaces it on a re-run of `init`
 * while the author hasn't edited it. `author`: written once, never rewritten.
 */
export type FileOwner = 'cli' | 'author';

/** The CLI-owned files: the build logic (identical in every project) and the Gradle wrapper. */
export const CLI_OWNED_PATHS: ReadonlySet<string> = new Set([
  'takx-reactive.gradle',
  'gradlew',
  'gradlew.bat',
  'gradle/wrapper/gradle-wrapper.jar',
  'gradle/wrapper/gradle-wrapper.properties',
]);

/** Folders whose files are all CLI-owned: the build logic's data (the TAKX jar manifest, docs/decisions/88-takx-jar-manifest.md). */
export const CLI_OWNED_DIRS: readonly string[] = ['gradle/takx-reactive/'];

export const isCliOwned = (path: string): boolean => CLI_OWNED_PATHS.has(path) || CLI_OWNED_DIRS.some((d) => path.startsWith(d));

export interface PlannedFile {
  /** Relative path with `/` separators. */
  path: string;
  content: Buffer;
  executable: boolean;
  /** The template it came from, `<layer>/<path in the layer>` (e.g. `plugin/takx-reactive.gradle`). */
  template: string;
  owner: FileOwner;
}

/** Where tsup put the templates: `dist/templates` next to the bundle (or `src/templates` when run from source). */
export function templatesRoot(): string {
  const candidates = [join(__dirname, 'templates'), join(__dirname, '..', 'templates')];
  const found = candidates.find((c) => existsSync(join(c, 'plugin')));
  if (!found) throw new CliError(`The CLI's templates are missing (looked in ${candidates.join(', ')}). Reinstall the CLI.`);
  return found;
}

function walk(root: string, dir = root): string[] {
  const out: string[] = [];
  for (const e of readdirSync(dir).sort()) {
    const p = join(dir, e);
    if (statSync(p).isDirectory()) out.push(...walk(root, p));
    else out.push(relative(root, p).split(sep).join('/'));
  }
  return out;
}

const IF_LINE = /\s*(?:\/\/|#|\{\/\*)\s*@if:(\w+)\s*(?:\*\/\})?\s*$/;

/** Substitute `{{key}}` and apply `@if:` lines. Exported for tests. */
export function renderText(text: string, values: Record<string, string>, flags: Record<string, boolean>, file = ''): string {
  const lines: string[] = [];
  for (const line of text.split('\n')) {
    const m = IF_LINE.exec(line);
    if (m) {
      if (!(m[1]! in flags)) throw new Error(`${file}: unknown @if flag "${m[1]}"`);
      if (flags[m[1]!]) lines.push(line.slice(0, m.index));
      continue;
    }
    lines.push(line);
  }
  return lines.join('\n').replace(/\{\{(\w+)\}\}/g, (_, key: string) => {
    if (!(key in values)) throw new Error(`${file}: unknown template variable {{${key}}}`);
    return values[key]!;
  });
}

export function templateValues(v: TemplateVars): Record<string, string> {
  return {
    name: v.names.name,
    package: v.names.package,
    id: v.names.id,
    className: v.names.className,
    takxReactiveVersion: v.takxReactiveVersion,
    devPort: String(v.devPort),
    sdkDependency: v.sdkDependency,
    webPackageName: `${v.names.id}-web`,
  };
}

function targetPath(rel: string, v: TemplateVars): string {
  return rel
    .split('/')
    .map((seg, i, all) => {
      if (seg === '__packagePath__') return v.names.package.split('.').join('/');
      let s = seg.replace('__className__', v.names.className);
      if (i === all.length - 1) {
        if (s === '_gitignore') s = '.gitignore';
        if (s.endsWith('.tmpl')) s = s.slice(0, -'.tmpl'.length);
      }
      return s;
    })
    .join('/');
}

/** Every file of the scaffold, in a stable order. Nothing is written. */
export function planScaffold(v: TemplateVars, root = templatesRoot()): PlannedFile[] {
  const values = templateValues(v);
  const flags = { local: v.local, selfCheck: v.selfCheck };
  const layers = ['plugin', ...(v.selfCheck ? ['self-check'] : []), 'wrapper'];
  const files = new Map<string, PlannedFile>();
  for (const layer of layers) {
    const dir = join(root, layer);
    if (!existsSync(dir)) {
      throw new CliError(`The CLI's ${layer} templates are missing (${dir}). Reinstall the CLI.`);
    }
    for (const rel of walk(dir)) {
      const src = join(dir, rel);
      const raw = readFileSync(src);
      const content = rel.endsWith('.tmpl') ? Buffer.from(renderText(raw.toString('utf-8'), values, flags, rel)) : raw;
      const path = targetPath(rel, v);
      files.set(path, {
        path,
        content,
        executable: layer === 'wrapper' && (path === 'gradlew' || (statSync(src).mode & 0o111) !== 0),
        template: `${layer}/${rel}`,
        owner: isCliOwned(path) ? 'cli' : 'author',
      });
    }
  }
  return [...files.values()].sort((a, b) => a.path.localeCompare(b.path));
}

export interface WriteResult {
  written: string[];
  /** Files that already existed and were left as they were. */
  kept: string[];
}

/** Write the planned files under `dir`, never replacing an existing file. */
export function writeScaffold(dir: string, files: readonly PlannedFile[]): WriteResult {
  const result: WriteResult = { written: [], kept: [] };
  for (const f of files) {
    const p = join(dir, ...f.path.split('/'));
    if (existsSync(p)) {
      result.kept.push(f.path);
      continue;
    }
    mkdirSync(dirname(p), { recursive: true });
    // 'wx': fail rather than replace, should the file appear between the check and the write.
    writeFileSync(p, f.content, { flag: 'wx' });
    if (f.executable) chmodSync(p, 0o755);
    result.written.push(f.path);
  }
  return result;
}
