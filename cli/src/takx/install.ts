import { accessSync, constants, copyFileSync, readdirSync, realpathSync, renameSync, rmSync, statSync } from 'node:fs';
import { basename, dirname, join } from 'node:path';
import { CliError } from '../lib/errors';
import { inspectTakxInstall, type ResolvedTakxHome } from '../lib/takxHome';
import type { Logger } from '../lib/log';
import { moveFile, openBackup, restoreHint, type Backup, type BackupRecord, type MoveFile } from './backup';
import { checkSessionLock, start as startTakx } from './process';
import { HOST_ID, HOST_JAR } from '../preflight/host';
import { RUNTIME_JAR } from '../preflight/runtime';

/**
 * Putting jars into `<TAKX>/plugins` (#74):
 * - jars are named `plugin.<id>-<version>.jar`; installing one first moves every other
 *   jar of the same id (any version, the same name included) to a backup folder outside
 *   TAKX, never deleting one, and never touching a jar of another id;
 * - the new jar is copied in under a temporary name and renamed, so TAKX never sees half
 *   a jar;
 * - `plugins/` must be writable: the CLI never uses sudo.
 * Every function takes the TAKX home explicitly.
 */

/** The 0.1/0.2 shared runtime's plugin id: `plugin.takx-reactive-runtime-<v>.jar`, release and dev builds alike (#71). */
export const RUNTIME_ID = 'takx-reactive-runtime';
/** The JavaFX host's plugin id (0.3, #298): `plugin.takx-reactive-javafx-<host version>.jar`. */
export { HOST_ID };

/**
 * A version as it ends a plugin jar's name, by Gradle/semver rules: at least major.minor,
 * then any qualifier parts (`-dev`, `-SNAPSHOT`, `-rc.1`, `-beta-2`, `-1`, `+build.5`).
 * Requiring major.minor first keeps ids apart that share a prefix: `plugin.acme-map-0.1.0.jar`
 * is never a version of `acme`, and `plugin.a-1-0.1.0.jar` never a version of `a`. (An id
 * that itself ends in `-<n>.<n>`, like `a-1.2`, would still be ambiguous with `a`.)
 */
const VERSION_SUFFIX = String.raw`\d+\.\d+(?:\.\d+)*(?:[-+._~][0-9A-Za-z]+)*`;

/**
 * Every jar TAKX would take for the runtime or the host: it resolves `@PluginDependency("plugin.takx-reactive-runtime")`
 * and `@PluginDependency("plugin.takx-reactive-javafx")` by these prefixes (#6), and preflight counts them the same
 * way. The prefixes are ours alone, so installing the host moves every host jar: there must only ever be one.
 */
export { HOST_JAR, RUNTIME_JAR };
const BY_PREFIX: Record<string, RegExp> = { [RUNTIME_ID]: RUNTIME_JAR, [HOST_ID]: HOST_JAR };

function escapeRe(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** Matches `plugin.<id>-<version>.jar` for exactly this id. */
export function jarPattern(id: string): RegExp {
  return new RegExp(`^plugin\\.${escapeRe(id)}-(${VERSION_SUFFIX})\\.jar$`);
}

/** The id and version in a plugin jar's name, given the id it should have. Null if it isn't one. */
export function parseJarName(name: string, id: string): { id: string; version: string } | null {
  const m = jarPattern(id).exec(name);
  return m ? { id, version: m[1]! } : null;
}

/**
 * Whether a file in `plugins/` belongs to `id`: the one rule for what installing `id` moves out and what
 * restoring a backup of `id` may put back. For the runtime, every `plugin.takx-reactive-runtime-*.jar`; for the host,
 * every `plugin.takx-reactive-javafx-*.jar`.
 */
export function ownsJar(name: string, id: string): boolean {
  return (BY_PREFIX[id] ?? jarPattern(id)).test(name);
}

/** Jars of `id` in `pluginsDir` (any version), sorted. */
export function jarsOf(pluginsDir: string, id: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => ownsJar(n, id))
    .sort();
}

/** Throws unless `pluginsDir` is a directory this user can create and rename files in. */
export function checkPluginsWritable(pluginsDir: string): void {
  let st;
  try {
    st = statSync(pluginsDir);
  } catch {
    throw new CliError(`${pluginsDir} doesn't exist.`, 1, 'Is this a TAKX install? Point the CLI at it with --takx <path> or TAKX_HOME.');
  }
  if (!st.isDirectory()) throw new CliError(`${pluginsDir} is not a directory.`);
  try {
    accessSync(pluginsDir, constants.W_OK | constants.X_OK);
  } catch {
    throw new CliError(
      `${pluginsDir} is not writable by this user, so the plugin can't be installed. Nothing was changed.`,
      1,
      `The CLI never uses sudo. Give your user write access (e.g. sudo chown -R "$USER" '${pluginsDir}'), or install TAKX somewhere you own and point the CLI at it with --takx or TAKX_HOME.`,
    );
  }
}

export interface InstallOptions {
  /** The TAKX install (from `resolveTakxHome`). */
  takx: ResolvedTakxHome;
  /** The id the jar's name must carry (the project's plugin id, or {@link HOST_ID}). */
  id: string;
  /** Install under this file name instead of the jar's own (e.g. the host downloaded under its Maven name). */
  as?: string;
  /**
   * Other files in `plugins/`, by name, to move into the same backup folder before the jar goes in (`install-runtime`:
   * a 0.1/0.2 runtime, and the host or runtime under its Maven Central name, #182, #307). Each must be a plain file name in `plugins/`.
   */
  alsoMove?: string[];
  env?: NodeJS.ProcessEnv;
  /** Stand-ins for the file operations, for tests that make a move or the copy fail (#201). */
  fs?: InstallFs;
  now?: Date;
  platform?: NodeJS.Platform;
}

export interface InstallFs {
  /** Moves a jar out of `plugins/` into the backup folder, and back after a failure. */
  moveFile?: MoveFile;
  /** Copies the new jar into `plugins/` (under a temporary name). */
  copyFile?: (from: string, to: string) => void;
}

export interface InstallResult {
  takxHome: string;
  pluginsDir: string;
  /** The installed file. */
  installed: string;
  /** Jars moved out of `plugins/`, by name, and where they went. */
  moved: Array<{ name: string; to: string }>;
  /** The backup folder, if anything was moved. */
  backupDir: string | null;
}

/**
 * Install `jar` into `<TAKX>/plugins`, after moving every other jar of the same id to a
 * backup folder. Doesn't stop or start TAKX: the caller does that (see `process.ts`).
 */
export function install(jar: string, opts: InstallOptions): InstallResult {
  const env = opts.env ?? process.env;
  const takx = inspectTakxInstall(opts.takx, opts.platform, env);
  const name = opts.as ?? basename(jar);
  if (!parseJarName(name, opts.id)) {
    throw new CliError(
      `${name} is not named plugin.${opts.id}-<version>.jar, so it can't be installed as ${opts.id}.`,
      1,
      'The version must start with major.minor (e.g. 0.1.0 or 1.2-SNAPSHOT).',
    );
  }
  try {
    if (!statSync(jar).isFile()) throw new Error('not a file');
  } catch (e) {
    throw new CliError(`Can't install ${jar}: ${(e as Error).message}.`);
  }
  checkPluginsWritable(takx.pluginsDir);
  // A takx-session.sh session resets plugins/ to its baseline: never change it under one.
  checkSessionLock(env, 'Nothing was installed.');
  if (realpathSync(dirname(jar)) === realpathSync(takx.pluginsDir)) {
    throw new CliError(`${jar} is already in ${takx.pluginsDir}; install a jar from outside it.`);
  }

  const fs = { moveFile, copyFile: copyFileSync, ...opts.fs };
  const pd = takx.pluginsDir;
  const backup = openBackup({ takxHome: takx.home, pluginsDir: pd, reason: `installing ${name}`, env, now: opts.now, moveFile: fs.moveFile });
  const moved: InstallResult['moved'] = [];
  // Copy under a hidden temporary name (TAKX only loads plugin.*.jar), then rename into place.
  const dest = join(pd, name);
  const partial = join(pd, `.${name}.takx-reactive-partial`);
  let copying = false;
  try {
    for (const old of jarsOf(pd, opts.id)) moved.push({ name: old, to: backup.move(old) });
    for (const extra of opts.alsoMove ?? []) {
      if (basename(extra) !== extra || extra === name || moved.some((m) => m.name === extra)) continue;
      moved.push({ name: extra, to: backup.move(extra) });
    }
    copying = true;
    fs.copyFile(jar, partial);
    renameSync(partial, dest);
  } catch (e) {
    if (copying) rmSync(partial, { force: true });
    const why = copying ? `Can't copy ${jar} to ${dest}: ${(e as Error).message}` : (e as Error).message;
    if (backup.moved.length === 0) {
      if (!copying && e instanceof CliError) throw e;
      throw new CliError(why);
    }
    throw undoMoves(backup, pd, fs.moveFile, why);
  }
  return { takxHome: takx.home, pluginsDir: pd, installed: dest, moved, backupDir: backup.dir };
}

/**
 * A failed install that couldn't move back every jar it had moved out of `plugins/` (#201, #337): `plugins/` is not as it
 * was, so TAKX must not be started again until the user has put them back with the commands in the hint.
 */
export class MoveBackError extends CliError {
  constructor(
    message: string,
    hint: string,
    /** The jars still in the backup folder, by name. */
    readonly left: string[],
  ) {
    super(message, 1, hint);
    this.name = 'MoveBackError';
  }
}

/**
 * A failed install moves back the jars it already moved out (best effort, #201). Returns the error to throw: it says
 * whether `plugins/` is as it was, and otherwise gives the exact commands that put back what is still in the backup.
 */
function undoMoves(backup: Backup, pd: string, move: MoveFile, why: string): CliError {
  const dir = backup.dir!;
  const left: string[] = [];
  let reason = '';
  for (const m of [...backup.moved].reverse()) {
    try {
      move(join(dir, m), join(pd, m));
    } catch (e) {
      left.unshift(m);
      reason ||= (e as Error).message;
    }
  }
  if (left.length === 0) {
    rmSync(dir, { recursive: true, force: true });
    const n = backup.moved.length;
    return new CliError(`${why}. Nothing was installed: the ${n} jar${n > 1 ? 's' : ''} moved out of ${pd} ${n > 1 ? 'were' : 'was'} moved back.`);
  }
  const cmds = restoreHint({ dir, pluginsDir: pd, jars: left });
  return new MoveBackError(
    `${why}. Nothing was installed, and moving ${left.length > 1 ? `${left.length} jars` : 'a jar'} back into ${pd} failed too (${reason}).`,
    [`They are kept in ${dir}. To put ${left.length > 1 ? 'them' : 'it'} back, run:`, ...cmds].join('\n  '),
    left,
  );
}

/** How many jars of `id` `plugins/` holds (for the runtime or the host, any jar with its prefix); 0 if it can't be read. */
export function countJarsOf(pluginsDir: string, id: string): number {
  try {
    return jarsOf(pluginsDir, id).length;
  } catch {
    return 0;
  }
}

/**
 * Whether TAKX must stay stopped after a failed install: the install couldn't move back a jar it had moved out
 * ({@link MoveBackError}), so TAKX would run without it (#201, #337). If so, logs why, naming the jars; the caller then
 * rethrows the failure, whose hint gives the commands that put them back. Every caller that stopped TAKX for an
 * install (`restartAfterInstall`, `dev`) asks this before starting it again.
 */
export function keepTakxStopped(failure: unknown, o: { pluginsDir: string; id: string; before: number; what: string; log: Logger }): boolean {
  const left = failure instanceof MoveBackError ? failure.left : [];
  if (!left.length) return false;
  const them = left.length > 1 ? 'them' : 'it';
  const lost = o.before > 0 && countJarsOf(o.pluginsDir, o.id) === 0;
  o.log.error(
    `TAKX was not started again: the failed install moved ${left.length} jar${left.length > 1 ? 's' : ''} out of ${o.pluginsDir} and couldn't put ${them} back` +
      ` (${left.join(', ')}), so TAKX would run without ${lost ? `the ${o.what}` : them}. Put ${them} back first (the error below gives the commands), then start TAKX.`,
  );
  return true;
}

/**
 * After `install()` (`build --install` and `install-runtime` alike): start TAKX again if it was stopped for the
 * install or `--start` asked for it, then rethrow the install's failure, if any. A failed install that couldn't move
 * back a jar it had moved out ({@link MoveBackError}: an older jar of `id`, or one of `alsoMove`, such as a 0.1/0.2
 * runtime) doesn't start TAKX, which would run without it; it says so, and the error it rethrows gives the commands
 * that put the jars back (#201, #337). A failed install that moved nothing, or moved everything back, starts TAKX as
 * before. Returns the started TAKX's pid, or null.
 */
export async function restartAfterInstall(opts: {
  failure: unknown;
  /** TAKX was stopped for the install. */
  stopped: boolean;
  /** --start. */
  start: boolean;
  takx: ResolvedTakxHome;
  id: string;
  /** Jars of `id` in `plugins/` before the install ({@link countJarsOf}). */
  before: number;
  /** What `id` is, for the messages: "JavaFX host", "plugin". */
  what: string;
  log: Logger;
  env: NodeJS.ProcessEnv;
}): Promise<number | null> {
  const { failure, takx, log, env } = opts;
  let started: number | null = null;
  if (opts.stopped || opts.start) {
    const pd = inspectTakxInstall(takx, undefined, env).pluginsDir;
    if (!keepTakxStopped(failure, { pluginsDir: pd, id: opts.id, before: opts.before, what: opts.what, log })) {
      try {
        started = await startTakx({ takx, log, env });
      } catch (e) {
        if (failure) log.error(`Couldn't restart TAKX either: ${(e as Error).message}`);
        else throw new CliError(`The ${opts.what} was installed, but TAKX didn't start again: ${(e as Error).message}`, 1, (e as CliError).hint);
      }
    }
  } else {
    log.detail(`TAKX was not running; start it to load the ${opts.what} (or pass --start).`);
  }
  if (failure) throw failure;
  return started;
}

export interface RestoreResult {
  pluginsDir: string;
  /** The backup's jars, now back in `plugins/` under their own names. */
  restored: string[];
  /** Jars of the same ids that were in `plugins/` and were moved to a new backup. */
  moved: string[];
  backupDir: string | null;
}

/**
 * Put a backup's jars back into `plugins/`, as they were: the jars of the same ids now in
 * `plugins/` move to a new backup, and the backup's jars are copied back under their own
 * names (the backup is kept). A jar belongs to an id by {@link ownsJar}, the rule `install`
 * moves jars by, so whatever `install` moved can be restored.
 *
 * All or nothing: every jar is checked before anything changes, and a failure part-way
 * removes what was copied and moves back what was moved, leaving `plugins/` as it was.
 */
export function restoreBackup(
  record: Pick<BackupRecord, 'dir' | 'jars'>,
  opts: { takx: ResolvedTakxHome; ids: string[]; env?: NodeJS.ProcessEnv; now?: Date; platform?: NodeJS.Platform },
): RestoreResult {
  const env = opts.env ?? process.env;
  const takx = inspectTakxInstall(opts.takx, opts.platform, env);
  const pd = takx.pluginsDir;

  // Check everything first.
  if (record.jars.length === 0) throw new CliError(`${record.dir} holds no jars; nothing to restore.`);
  const foreign = record.jars.filter((j) => !opts.ids.some((i) => ownsJar(j, i)));
  if (foreign.length) {
    throw new CliError(`Not restoring ${record.dir}: ${foreign.join(', ')} ${foreign.length > 1 ? "aren't jars" : "isn't a jar"} of ${opts.ids.join(' or ')}. Nothing was changed.`);
  }
  const missing = record.jars.filter((j) => {
    try {
      return !statSync(join(record.dir, j)).isFile();
    } catch {
      return true;
    }
  });
  if (missing.length) throw new CliError(`Not restoring ${record.dir}: ${missing.join(', ')} ${missing.length > 1 ? 'are' : 'is'} gone. Nothing was changed.`);
  checkPluginsWritable(pd);
  checkSessionLock(env, 'Nothing was restored.');
  const ids = opts.ids.filter((i) => record.jars.some((j) => ownsJar(j, i)));

  const backup = openBackup({ takxHome: takx.home, pluginsDir: pd, reason: `restoring ${basename(record.dir)}`, env, now: opts.now });
  const added: string[] = [];
  try {
    for (const id of ids) for (const old of jarsOf(pd, id)) backup.move(old);
    for (const j of record.jars) {
      const partial = join(pd, `.${j}.takx-reactive-partial`);
      try {
        copyFileSync(join(record.dir, j), partial);
        renameSync(partial, join(pd, j));
      } finally {
        rmSync(partial, { force: true });
      }
      added.push(j);
    }
  } catch (e) {
    const left: string[] = [];
    for (const a of added) {
      try {
        rmSync(join(pd, a), { force: true });
      } catch {
        left.push(`remove ${join(pd, a)}`);
      }
    }
    for (const m of backup.moved) {
      try {
        moveFile(join(backup.dir!, m), join(pd, m));
      } catch {
        left.push(`move ${join(backup.dir!, m)} back to ${pd}`);
      }
    }
    if (backup.dir && left.length === 0) rmSync(backup.dir, { recursive: true, force: true });
    const why = e instanceof Error ? e.message : String(e);
    if (left.length) throw new CliError(`Restoring ${record.dir} failed (${why}), and putting plugins/ back failed too. Still to do by hand: ${left.join('; ')}.`);
    throw new CliError(`Restoring ${record.dir} failed (${why}). ${pd} was put back as it was.`);
  }
  return { pluginsDir: pd, restored: [...record.jars], moved: [...backup.moved], backupDir: backup.dir };
}
