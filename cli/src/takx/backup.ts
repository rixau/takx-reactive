import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, rmSync, statSync, unlinkSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { isAbsolute, join } from 'node:path';
import { CliError } from '../lib/errors';

/**
 * Where jars the CLI replaces in `<TAKX>/plugins` go: moved, never deleted, to
 * `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/`, outside the
 * TAKX install. Each backup folder has a `backup.json` saying where its jars came from.
 * See #74.
 */

export const BACKUP_MANIFEST = 'backup.json';

export interface BackupRecord {
  /** The backup folder. */
  dir: string;
  /** Its name, the UTC time it was made (plus `-<n>` if two were made in one second). */
  id: string;
  time: string;
  takxHome: string;
  pluginsDir: string;
  /** Why the jars were moved, e.g. "installing plugin.acme-0.2.0.jar". */
  reason: string;
  /** File names in the folder, as they were in `pluginsDir`. */
  jars: string[];
}

/** The CLI's state folder: `${XDG_STATE_HOME:-$HOME/.local/state}/takx-reactive` (the hand-over contract, #78). */
export function stateDir(env: NodeJS.ProcessEnv = process.env): string {
  const xdg = env.XDG_STATE_HOME;
  const base = xdg && isAbsolute(xdg) ? xdg : join(env.HOME || homedir(), '.local', 'state');
  return join(base, 'takx-reactive');
}

export function backupRoot(env: NodeJS.ProcessEnv = process.env): string {
  return join(stateDir(env), 'replaced');
}

/** `2026-11-30T02-37-09Z`: UTC, sortable, no colons (valid on Windows too). */
export function backupId(now: Date): string {
  return now.toISOString().replace(/\.\d+Z$/, 'Z').replace(/:/g, '-');
}

/**
 * Move a file, across file systems too (copy, then remove the original only once the copy is complete).
 * A cross-file-system copy that fails (e.g. a full disk) removes its partial copy; the original stays.
 */
export function moveFile(from: string, to: string): void {
  try {
    renameSync(from, to);
    return;
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== 'EXDEV') throw e;
  }
  const existed = existsSync(to);
  try {
    copyFileSync(from, to);
    if (statSync(to).size !== statSync(from).size) throw new Error(`copy of ${from} to ${to} is incomplete`);
  } catch (e) {
    if (!existed) rmSync(to, { force: true });
    throw e;
  }
  unlinkSync(from);
}

/** How a backup moves a file: {@link moveFile}, or a stand-in that fails on purpose in tests (#201). */
export type MoveFile = (from: string, to: string) => void;

/** An open backup: created on the first `move`, so an install that replaces nothing leaves no empty folder. */
export interface Backup {
  /** The folder, once something was moved; null before. */
  readonly dir: string | null;
  readonly moved: string[];
  /** Move `pluginsDir/<name>` into the backup folder. */
  move(name: string): string;
}

export interface BackupOptions {
  takxHome: string;
  pluginsDir: string;
  reason: string;
  env?: NodeJS.ProcessEnv;
  now?: Date;
  /** Defaults to {@link moveFile}. */
  moveFile?: MoveFile;
}

export function openBackup(opts: BackupOptions): Backup {
  const env = opts.env ?? process.env;
  const now = opts.now ?? new Date();
  let dir: string | null = null;
  const moved: string[] = [];
  const writeRecord = () => {
    const rec = { time: now.toISOString(), takxHome: opts.takxHome, pluginsDir: opts.pluginsDir, reason: opts.reason, jars: moved };
    writeFileSync(join(dir!, BACKUP_MANIFEST), `${JSON.stringify(rec, null, 2)}\n`);
  };
  const create = (): string => {
    const root = backupRoot(env);
    try {
      mkdirSync(root, { recursive: true, mode: 0o700 });
    } catch (e) {
      throw new CliError(`Can't create the backup folder ${root}: ${(e as Error).message}`, 1, 'Nothing was replaced.');
    }
    const base = backupId(now);
    for (let n = 0; ; n++) {
      const d = join(root, n === 0 ? base : `${base}-${n}`);
      try {
        mkdirSync(d, { mode: 0o700 });
        return d;
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code !== 'EEXIST') {
          throw new CliError(`Can't create the backup folder ${d}: ${(e as Error).message}`, 1, 'Nothing was replaced.');
        }
      }
    }
  };
  return {
    get dir() {
      return dir;
    },
    moved,
    move(name) {
      if (!dir) {
        dir = create();
        writeRecord(); // before the first move: a crash mid-move still leaves the record
      }
      const to = join(dir, name);
      try {
        (opts.moveFile ?? moveFile)(join(opts.pluginsDir, name), to);
      } catch (e) {
        throw new CliError(`Can't move ${join(opts.pluginsDir, name)} to ${to}: ${(e as Error).message}`);
      }
      moved.push(name);
      writeRecord();
      return to;
    },
  };
}

/** Every backup folder, newest first. Folders without a readable `backup.json` are listed with what's in them. */
export function listBackups(env: NodeJS.ProcessEnv = process.env): BackupRecord[] {
  const root = backupRoot(env);
  if (!existsSync(root)) return [];
  const out: BackupRecord[] = [];
  for (const id of readdirSync(root).sort().reverse()) {
    const dir = join(root, id);
    try {
      if (!statSync(dir).isDirectory()) continue;
    } catch {
      continue;
    }
    const jars = readdirSync(dir).filter((n) => n !== BACKUP_MANIFEST).sort();
    let rec: Partial<BackupRecord> = {};
    try {
      rec = JSON.parse(readFileSync(join(dir, BACKUP_MANIFEST), 'utf-8')) as Partial<BackupRecord>;
    } catch {
      /* listed from the folder alone */
    }
    out.push({
      dir,
      id,
      time: rec.time ?? id,
      takxHome: rec.takxHome ?? '?',
      pluginsDir: rec.pluginsDir ?? '?',
      reason: rec.reason ?? '?',
      jars,
    });
  }
  return out;
}

/** Shell command lines that put a backup's jars back (after the jars that replaced them are moved out). */
export function restoreHint(b: Pick<BackupRecord, 'dir' | 'pluginsDir' | 'jars'>): string[] {
  const q = (s: string) => (/^[\w@%+=:,./-]+$/.test(s) ? s : `'${s.replace(/'/g, `'\\''`)}'`);
  return b.jars.map((j) => `mv ${q(join(b.dir, j))} ${q(`${b.pluginsDir}/`)}`);
}
