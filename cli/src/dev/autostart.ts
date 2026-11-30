import { chmodSync, copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { CliError } from '../lib/errors';
import { backupId, stateDir } from '../takx/backup';

/**
 * Making the plugin start with TAKX (spike FINDINGS gotcha 10: app plugins don't auto-start),
 * option (a) of docs/decisions/76-autostart.md: one entry, for this plugin only, in the
 * author's `ProjectData/ProgramProperties.xml`:
 *
 *   rx/program_user_changes/apps/configuration: <family>/<type> = start
 *
 * the format `scripts/takx-session.sh` `seed_data` writes and TAKX 5.8's `CoreAppManager`
 * reads at startup. Rules:
 * - only after the author agreed (asked once per project, remembered; `dev.ts`);
 * - only while TAKX is stopped (TAKX rewrites its preferences on exit, and reads them at start);
 * - the file is backed up first, outside TAKX and ProjectData;
 * - nothing else in the file changes: the entry (and any missing node on its path) is spliced
 *   into the text, every other byte stays as it was.
 */

export const AUTOSTART_PATH = ['rx', 'program_user_changes', 'apps', 'configuration'] as const;
export const PREFS_FILE = 'ProgramProperties.xml';
/** TAKX creates this from conf/DefaultProgramProperties.xml and deletes every ProgramProperties* file when it does. */
export const LOCAL_PREFS_FILE = 'LocalProgramProperties.xml';
/** Values that already make TAKX start the app. */
const STARTS = new Set(['start', 'background']);

// ---------------------------------------------------------------------------------------------------------------
// A small XML reader for Java's preferences export format: enough to find elements and their
// byte ranges, so edits are splices that leave everything else alone.

interface El {
  name: string;
  attrs: Record<string, string>;
  /** Index of `<` of the start tag. */
  start: number;
  /** Index just after the start tag's `>`. */
  openEnd: number;
  /** Index of `<` of the end tag (`openEnd` for a self-closing element). */
  closeStart: number;
  /** Index just after the element. */
  end: number;
  selfClosing: boolean;
  children: El[];
}

const ENTITIES: Record<string, string> = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" };

function decode(s: string): string {
  return s.replace(/&(#x[0-9a-f]+|#\d+|\w+);/gi, (m, e: string) => {
    if (e[0] === '#') return String.fromCodePoint(e[1] === 'x' || e[1] === 'X' ? parseInt(e.slice(2), 16) : Number(e.slice(1)));
    return ENTITIES[e] ?? m;
  });
}

export function xmlEscape(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function parseAttrs(src: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const m of src.matchAll(/([A-Za-z_][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)) out[m[1]!] = decode(m[2] ?? m[3] ?? '');
  return out;
}

/** The document's top-level element. Throws on anything it can't follow. */
export function parseXml(xml: string): El {
  const roots: El[] = [];
  const stack: El[] = [];
  let i = 0;
  const bad = (why: string) => new Error(`${why} at offset ${i}`);
  while (i < xml.length) {
    const lt = xml.indexOf('<', i);
    if (lt < 0) break;
    i = lt;
    if (xml.startsWith('<!--', i)) {
      const e = xml.indexOf('-->', i + 4);
      if (e < 0) throw bad('unterminated comment');
      i = e + 3;
    } else if (xml.startsWith('<?', i)) {
      const e = xml.indexOf('?>', i + 2);
      if (e < 0) throw bad('unterminated processing instruction');
      i = e + 2;
    } else if (xml.startsWith('<![CDATA[', i)) {
      const e = xml.indexOf(']]>', i);
      if (e < 0) throw bad('unterminated CDATA');
      i = e + 3;
    } else if (xml.startsWith('<!', i)) {
      const e = xml.indexOf('>', i);
      if (e < 0) throw bad('unterminated declaration');
      i = e + 1;
    } else if (xml.startsWith('</', i)) {
      const m = /^<\/([A-Za-z_][\w:.-]*)\s*>/.exec(xml.slice(i));
      if (!m) throw bad('bad end tag');
      const el = stack.pop();
      if (!el || el.name !== m[1]) throw bad(`unexpected </${m[1]}>`);
      el.closeStart = i;
      el.end = i + m[0].length;
      i = el.end;
    } else {
      const m = /^<([A-Za-z_][\w:.-]*)((?:\s+[A-Za-z_][\w:.-]*\s*=\s*(?:"[^"]*"|'[^']*'))*)\s*(\/?)>/.exec(xml.slice(i));
      if (!m) throw bad('bad start tag');
      const el: El = {
        name: m[1]!,
        attrs: parseAttrs(m[2]!),
        start: i,
        openEnd: i + m[0].length,
        closeStart: i + m[0].length,
        end: i + m[0].length,
        selfClosing: m[3] === '/',
        children: [],
      };
      (stack.length ? stack[stack.length - 1]!.children : roots).push(el);
      if (!el.selfClosing) stack.push(el);
      i = el.openEnd;
    }
  }
  if (stack.length) throw bad(`unclosed <${stack[stack.length - 1]!.name}>`);
  if (roots.length !== 1) throw new Error(`expected one root element, found ${roots.length}`);
  return roots[0]!;
}

function indentOf(xml: string, pos: number): string {
  const nl = xml.lastIndexOf('\n', pos - 1);
  const ws = xml.slice(nl + 1, pos);
  return /^[ \t]*$/.test(ws) ? ws : '';
}

/** The indent step the file uses (from a parent and its first child), default two spaces. */
function indentUnit(xml: string, el: El): string {
  const c = el.children[0];
  if (c) {
    const a = indentOf(xml, el.start);
    const b = indentOf(xml, c.start);
    if (b.length > a.length && b.startsWith(a)) return b.slice(a.length);
  }
  return '  ';
}

/** The lines of a `<node>` chain ending in the entry, each prefixed with `indent` and steps of `unit`. */
function chain(segs: readonly string[], entry: string, indent: string, unit: string): string[] {
  if (segs.length === 0) return [`${indent}${entry}`];
  const [first, ...rest] = segs;
  const inner = indent + unit;
  if (rest.length === 0) {
    return [`${indent}<node name="${xmlEscape(first!)}">`, `${inner}<map>`, `${inner}${unit}${entry}`, `${inner}</map>`, `${indent}</node>`];
  }
  return [`${indent}<node name="${xmlEscape(first!)}">`, `${inner}<map/>`, ...chain(rest, entry, inner, unit), `${indent}</node>`];
}

interface Splice {
  at: number;
  remove: number;
  text: string;
}

/** Insert whole lines as the last children of `el` (expanding `<x/>` if need be). */
function appendLines(xml: string, el: El, lines: string[]): Splice {
  const indent = indentOf(xml, el.start);
  if (el.selfClosing) {
    const open = xml.slice(el.start, el.end).replace(/\s*\/>$/, '>');
    return { at: el.start, remove: el.end - el.start, text: `${open}\n${lines.join('\n')}\n${indent}</${el.name}>` };
  }
  const lineStart = xml.lastIndexOf('\n', el.closeStart - 1) + 1;
  if (/^[ \t]*$/.test(xml.slice(lineStart, el.closeStart)) && lineStart > el.openEnd) {
    return { at: lineStart, remove: 0, text: `${lines.join('\n')}\n` };
  }
  return { at: el.closeStart, remove: 0, text: `\n${lines.join('\n')}\n${indent}` };
}

export type AutostartEdit =
  | { changed: false; reason: 'present'; value: string }
  | { changed: true; xml: string; action: 'added' | 'replaced'; previous?: string };

/**
 * Make `<family>/<type>` = `start` under rx/program_user_changes/apps/configuration in a
 * preferences file's text. An entry already set to `start` or `background` is left alone; any
 * other value (`install`) is replaced. Only the entry and the nodes missing on its path are
 * added; every other byte of the file stays as it was. Throws if the text isn't a
 * preferences file it can follow.
 */
export function addAutostartEntry(xml: string, app: string, value = 'start'): AutostartEdit {
  let root: El;
  try {
    root = parseXml(xml);
  } catch (e) {
    throw new Error(`not a preferences file this CLI can edit (${(e as Error).message})`);
  }
  if (root.name !== 'preferences') throw new Error(`not a preferences file (root element <${root.name}>)`);
  const user = root.children.find((c) => c.name === 'root' && c.attrs.type === 'user');
  if (!user) throw new Error('no <root type="user"> in the preferences file');
  const entry = `<entry key="${xmlEscape(app)}" value="${xmlEscape(value)}"/>`;

  let cur = user;
  for (let k = 0; k < AUTOSTART_PATH.length; k++) {
    const seg = AUTOSTART_PATH[k]!;
    const next = cur.children.find((c) => c.name === 'node' && c.attrs.name === seg);
    if (!next) {
      const unit = indentUnit(xml, cur);
      const lines = chain(AUTOSTART_PATH.slice(k), entry, indentOf(xml, cur.start) + unit, unit);
      return { changed: true, xml: apply(xml, appendLines(xml, cur, lines)), action: 'added' };
    }
    cur = next;
  }

  const unit = indentUnit(xml, cur);
  const map = cur.children.find((c) => c.name === 'map');
  if (!map) {
    // A node always starts with its <map>; add one in front of any child nodes.
    const indent = indentOf(xml, cur.start) + unit;
    const first = cur.children[0];
    const text = [`${indent}<map>`, `${indent}${unit}${entry}`, `${indent}</map>`];
    if (first) {
      const ls = xml.lastIndexOf('\n', first.start - 1) + 1;
      return { changed: true, xml: apply(xml, { at: ls, remove: 0, text: `${text.join('\n')}\n` }), action: 'added' };
    }
    return { changed: true, xml: apply(xml, appendLines(xml, cur, text)), action: 'added' };
  }
  const existing = map.children.find((c) => c.name === 'entry' && c.attrs.key === app);
  if (existing) {
    const v = existing.attrs.value ?? '';
    if (STARTS.has(v)) return { changed: false, reason: 'present', value: v };
    // Replace only the value attribute's text.
    const tag = xml.slice(existing.start, existing.openEnd);
    const m = /(\svalue\s*=\s*)(?:"[^"]*"|'[^']*')/.exec(tag);
    const replaced = m
      ? tag.slice(0, m.index) + `${m[1]}"${xmlEscape(value)}"` + tag.slice(m.index + m[0].length)
      : tag.replace(/\s*\/?>$/, (end) => ` value="${xmlEscape(value)}"${end.trim()}`);
    return { changed: true, xml: apply(xml, { at: existing.start, remove: tag.length, text: replaced }), action: 'replaced', previous: v };
  }
  const entryIndent = indentOf(xml, map.start) + (map.children[0] ? indentUnit(xml, map) : unit);
  return { changed: true, xml: apply(xml, appendLines(xml, map, [`${entryIndent}${entry}`])), action: 'added' };
}

function apply(xml: string, s: Splice): string {
  return xml.slice(0, s.at) + s.text + xml.slice(s.at + s.remove);
}

/** A whole preferences file holding just the entry (as `seed_data` writes it), for a ProjectData without one. */
export function freshPrefsFile(app: string, value = 'start'): string {
  const entry = `<entry key="${xmlEscape(app)}" value="${xmlEscape(value)}"/>`;
  return [
    '<?xml version="1.0" encoding="UTF-8" standalone="no"?>',
    '<!DOCTYPE preferences SYSTEM "http://java.sun.com/dtd/preferences.dtd">',
    '<preferences EXTERNAL_XML_VERSION="1.0">',
    '  <root type="user">',
    '    <map/>',
    ...chain(AUTOSTART_PATH, entry, '    ', '  '),
    '  </root>',
    '</preferences>',
    '',
  ].join('\n');
}

// ---------------------------------------------------------------------------------------------------------------
// The file

/** Where backups of ProgramProperties.xml go: `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/prefs-backup/<UTC time>/`. */
export function prefsBackupRoot(env: NodeJS.ProcessEnv = process.env): string {
  return join(stateDir(env), 'prefs-backup');
}

/** Whether the app is already set to start in this ProjectData (read-only). */
export function autostartStatus(projectDataDir: string, app: string): 'present' | 'missing' | 'no-projectdata' | 'unreadable' {
  if (!existsSync(projectDataDir)) return 'no-projectdata';
  const file = join(projectDataDir, PREFS_FILE);
  if (!existsSync(file)) return 'missing';
  try {
    const r = addAutostartEntry(readFileSync(file, 'utf-8'), app);
    return r.changed ? 'missing' : 'present';
  } catch {
    return 'unreadable';
  }
}

export type AutostartResult =
  | { status: 'present'; file: string }
  | { status: 'added' | 'replaced' | 'created'; file: string; backup: string | null; previous?: string }
  | { status: 'no-projectdata' | 'no-local-prefs'; file: string };

export interface EnsureAutostartOptions {
  projectDataDir: string;
  app: string;
  /** Must say whether TAKX runs right now; the file is written only when it doesn't. */
  takxRunning: () => boolean;
  env?: NodeJS.ProcessEnv;
  now?: Date;
}

/**
 * Add the plugin's auto-start entry to `<ProjectData>/ProgramProperties.xml`, after backing
 * the file up. Call it only after the author agreed. Refuses while TAKX runs.
 */
export function ensureAutostart(o: EnsureAutostartOptions): AutostartResult {
  const env = o.env ?? process.env;
  const file = join(o.projectDataDir, PREFS_FILE);
  if (!existsSync(o.projectDataDir)) return { status: 'no-projectdata', file };

  let original: string | null = null;
  let next: string;
  let status: 'added' | 'replaced' | 'created';
  let previous: string | undefined;
  if (existsSync(file)) {
    original = readFileSync(file, 'utf-8');
    let r: AutostartEdit;
    try {
      r = addAutostartEntry(original, o.app);
    } catch (e) {
      throw new CliError(`Can't add the auto-start entry to ${file}: ${(e as Error).message}. It was left as it was.`, 1, 'Start the plugin from TAKX\'s Plugins panel instead.');
    }
    if (!r.changed) return { status: 'present', file };
    next = r.xml;
    status = r.action;
    previous = r.action === 'replaced' ? r.previous : undefined;
  } else {
    // TAKX deletes every ProgramProperties* file when it has to create LocalProgramProperties.xml,
    // so a file written now would be lost (and TAKX hasn't set this ProjectData up yet).
    if (!existsSync(join(o.projectDataDir, LOCAL_PREFS_FILE))) return { status: 'no-local-prefs', file };
    next = freshPrefsFile(o.app);
    status = 'created';
  }

  if (o.takxRunning()) {
    throw new CliError(`TAKX is running, so ${file} was not changed (TAKX rewrites it when it exits).`, 1, 'Stop TAKX and run the command again.');
  }

  let backup: string | null = null;
  if (original !== null) {
    const root = prefsBackupRoot(env);
    mkdirSync(root, { recursive: true, mode: 0o700 });
    const base = backupId(o.now ?? new Date());
    for (let n = 0; ; n++) {
      const d = join(root, n === 0 ? base : `${base}-${n}`);
      try {
        mkdirSync(d, { mode: 0o700 });
        backup = d;
        break;
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code !== 'EEXIST') throw new CliError(`Can't back up ${file} to ${d}: ${(e as Error).message}. It was left as it was.`);
      }
    }
    copyFileSync(file, join(backup, PREFS_FILE));
    writeFileSync(
      join(backup, 'backup.json'),
      `${JSON.stringify({ time: (o.now ?? new Date()).toISOString(), file, reason: `auto-start entry for ${o.app}` }, null, 2)}\n`,
    );
  }

  const tmp = join(o.projectDataDir, `.${PREFS_FILE}.takx-reactive-partial`);
  try {
    writeFileSync(tmp, next);
    if (original !== null) chmodSync(tmp, statSync(file).mode & 0o7777);
    renameSync(tmp, file);
  } catch (e) {
    rmSync(tmp, { force: true });
    throw new CliError(`Can't write ${file}: ${(e as Error).message}. It was left as it was.`);
  }
  return { status, file, backup, ...(previous !== undefined ? { previous } : {}) };
}
