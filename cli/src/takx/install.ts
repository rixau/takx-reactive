import { accessSync, constants, copyFileSync, existsSync, readdirSync, realpathSync, renameSync, rmSync, statSync } from 'node:fs';
import { basename, dirname, join } from 'node:path';
import { CliError } from '../lib/errors';
import { inspectTakxInstall, type ResolvedTakxHome } from '../lib/takxHome';
import { openBackup, type BackupRecord } from './backup';
import { checkSessionLock } from './process';
import { RUNTIME_JAR } from '../preflight/runtime';

/**
 * Putting jars into `<TAKX>/plugins` (docs/decisions/74-install-model.md):
 * - jars are named `plugin.<id>-<version>.jar`; installing one first moves every other
 *   jar of the same id (any version, the same name included) to a backup folder outside
 *   TAKX, never deleting one, and never touching a jar of another id;
 * - the new jar is copied in under a temporary name and renamed, so TAKX never sees half
 *   a jar;
 * - `plugins/` must be writable: the CLI never uses sudo.
 * Every function takes the TAKX home explicitly.
 */

/** The runtime's plugin id: `plugin.takx-reactive-runtime-<v>.jar`, release and dev builds alike (71-local-publishing.md). */
export const RUNTIME_ID = 'takx-reactive-runtime';

/**
 * A version as it ends a plugin jar's name, by Gradle/semver rules: at least major.minor,
 * then any qualifier parts (`-dev`, `-SNAPSHOT`, `-rc.1`, `-beta-2`, `-1`, `+build.5`).
 * Requiring major.minor first keeps ids apart that share a prefix: `plugin.acme-map-0.1.0.jar`
 * is never a version of `acme`, and `plugin.a-1-0.1.0.jar` never a version of `a`. (An id
 * that itself ends in `-<n>.<n>`, like `a-1.2`, would still be ambiguous with `a`.)
 */
const VERSION_SUFFIX = String.raw`\d+\.\d+(?:\.\d+)*(?:[-+._~][0-9A-Za-z]+)*`;

/**
 * Every jar TAKX would take for the runtime: it resolves `@PluginDependency("plugin.takx-reactive-runtime")` by
 * this prefix (6-runtime-library-plugin.md), and preflight counts runtimes the same way. The prefix is ours alone,
 * so installing a runtime moves all of them: there must only ever be one.
 */
export { RUNTIME_JAR };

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

/** Jars of `id` in `pluginsDir` (any version), sorted. For the runtime, every `plugin.takx-reactive-runtime-*.jar`. */
export function jarsOf(pluginsDir: string, id: string): string[] {
  const re = id === RUNTIME_ID ? RUNTIME_JAR : jarPattern(id);
  return readdirSync(pluginsDir)
    .filter((n) => re.test(n))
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
  /** The id the jar's name must carry (the project's plugin id, or {@link RUNTIME_ID}). */
  id: string;
  /** Install under this file name instead of the jar's own (e.g. the runtime from ~/.m2). */
  as?: string;
  env?: NodeJS.ProcessEnv;
  now?: Date;
  platform?: NodeJS.Platform;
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

  const backup = openBackup({ takxHome: takx.home, pluginsDir: takx.pluginsDir, reason: `installing ${name}`, env, now: opts.now });
  const moved: InstallResult['moved'] = [];
  for (const old of jarsOf(takx.pluginsDir, opts.id)) moved.push({ name: old, to: backup.move(old) });

  // Copy under a hidden temporary name (TAKX only loads plugin.*.jar), then rename into place.
  const dest = join(takx.pluginsDir, name);
  const partial = join(takx.pluginsDir, `.${name}.takx-reactive-partial`);
  try {
    copyFileSync(jar, partial);
    renameSync(partial, dest);
  } catch (e) {
    rmSync(partial, { force: true });
    const hint = moved.length ? `The jars moved out are in ${backup.dir}; move them back to ${takx.pluginsDir} to undo.` : undefined;
    throw new CliError(`Can't copy ${jar} to ${dest}: ${(e as Error).message}`, 1, hint);
  }
  return { takxHome: takx.home, pluginsDir: takx.pluginsDir, installed: dest, moved, backupDir: backup.dir };
}

/**
 * Put a backup's jars back into its `plugins/` folder: each is installed like a new jar,
 * so the jars of the same id that replaced it are moved to a new backup first.
 * Jars whose name isn't `plugin.<id>-<version>.jar` are refused.
 */
export function restoreBackup(
  record: Pick<BackupRecord, 'dir' | 'jars'>,
  opts: Omit<InstallOptions, 'id' | 'as'> & { ids: string[] },
): InstallResult[] {
  const results: InstallResult[] = [];
  for (const jar of record.jars) {
    const id = opts.ids.find((i) => parseJarName(jar, i));
    if (!id) throw new CliError(`${jar} in ${record.dir} isn't a jar of ${opts.ids.join(' or ')}; not restored.`);
    const src = join(record.dir, jar);
    if (!existsSync(src)) throw new CliError(`${src} is gone; not restored.`);
    results.push(install(src, { ...opts, id }));
  }
  return results;
}
