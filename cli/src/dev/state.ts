import { createHash } from 'node:crypto';
import { mkdirSync, readdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { stateDir } from '../takx/backup';

/**
 * What `dev` remembers between runs, under `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/dev/`
 * (the #78 contract: a hand-over session points XDG_STATE_HOME into its output):
 *
 * - `<key>.json`, one per (project, TAKX install): what `dev` last installed and started, so
 *   a run that finds TAKX already running with the same dev runtime, plugin jar and dev URL
 *   doesn't restart it, and a run whose Java side didn't change doesn't rebuild.
 * - `consent/<project key>.json`: the author's answer to the auto-start question, per
 *   project (docs/decisions/76-autostart.md).
 *
 * Machine-local by design: never in the project (which is committed) or in TAKX's folders.
 */

export const DEV_STATE_VERSION = 1;

export interface JarRecord {
  /** File name in `plugins/`. */
  name: string;
  sha256: string;
}

export interface DevState {
  version: typeof DEV_STATE_VERSION;
  projectRoot: string;
  takxHome: string;
  pluginId: string;
  /** The fingerprint the installed plugin jar was built from (`fingerprint.ts`). */
  fingerprint: string | null;
  /** The plugin's dev jar as installed. */
  pluginJar: JarRecord | null;
  /** The dev runtime as installed. */
  runtimeJar: JarRecord | null;
  /** Where the runtime it replaced went (#74's backup folder), for `--restore-runtime`. */
  runtimeBackup: string | null;
  /** The TAKX JVM `dev` started, with the dev URL it was given. */
  takx: { pid: number; devUrl: string } | null;
  /** The dev URL the installed dev jar needs (its page comes from there), kept across every TAKX restart. */
  devUrl: string | null;
  updatedAt: string;
}

function hash(s: string): string {
  return createHash('sha256').update(s).digest('hex').slice(0, 16);
}

export function devStateDir(env: NodeJS.ProcessEnv = process.env): string {
  return join(stateDir(env), 'dev');
}

export function statePath(projectRoot: string, takxHome: string, env: NodeJS.ProcessEnv = process.env): string {
  return join(devStateDir(env), `${hash(`${resolve(projectRoot)}\0${resolve(takxHome)}`)}.json`);
}

function writeJson(path: string, value: unknown): void {
  mkdirSync(join(path, '..'), { recursive: true, mode: 0o700 });
  const tmp = `${path}.${process.pid}.tmp`;
  writeFileSync(tmp, `${JSON.stringify(value, null, 2)}\n`, { mode: 0o600 });
  renameSync(tmp, path);
}

function readJson(path: string): unknown {
  try {
    return JSON.parse(readFileSync(path, 'utf-8'));
  } catch {
    return null;
  }
}

/** The recorded state, or null (none, unreadable, another version, or for another project/install). */
export function readDevState(projectRoot: string, takxHome: string, env: NodeJS.ProcessEnv = process.env): DevState | null {
  const s = readJson(statePath(projectRoot, takxHome, env)) as DevState | null;
  if (!s || s.version !== DEV_STATE_VERSION) return null;
  if (resolve(s.projectRoot) !== resolve(projectRoot) || resolve(s.takxHome) !== resolve(takxHome)) return null;
  return s;
}

/** Every recorded state for this TAKX install (all projects), for the dev URLs other plugins in `dev` need. */
export function listDevStates(takxHome: string, env: NodeJS.ProcessEnv = process.env): DevState[] {
  let names: string[];
  try {
    names = readdirSync(devStateDir(env));
  } catch {
    return [];
  }
  const out: DevState[] = [];
  for (const n of names.filter((x) => x.endsWith('.json')).sort()) {
    const s = readJson(join(devStateDir(env), n)) as DevState | null;
    if (s && s.version === DEV_STATE_VERSION && typeof s.takxHome === 'string' && resolve(s.takxHome) === resolve(takxHome)) out.push(s);
  }
  return out;
}

export function writeDevState(s: Omit<DevState, 'version' | 'updatedAt'>, env: NodeJS.ProcessEnv = process.env): DevState {
  const full: DevState = { version: DEV_STATE_VERSION, ...s, updatedAt: new Date().toISOString() };
  writeJson(statePath(s.projectRoot, s.takxHome, env), full);
  return full;
}

// ---------------------------------------------------------------------------------------------------------------
// Auto-start consent, per project

export type Consent = 'yes' | 'no';

export interface ConsentRecord {
  projectRoot: string;
  autostart: Consent;
  /** The app key it was given for (`<family>/<type>`). A different key asks again. */
  app: string;
  at: string;
}

export function consentPath(projectRoot: string, env: NodeJS.ProcessEnv = process.env): string {
  return join(devStateDir(env), 'consent', `${hash(resolve(projectRoot))}.json`);
}

export function readConsent(projectRoot: string, app: string, env: NodeJS.ProcessEnv = process.env): Consent | null {
  const r = readJson(consentPath(projectRoot, env)) as ConsentRecord | null;
  if (!r || resolve(r.projectRoot) !== resolve(projectRoot) || r.app !== app) return null;
  return r.autostart === 'yes' || r.autostart === 'no' ? r.autostart : null;
}

export function writeConsent(projectRoot: string, app: string, autostart: Consent, env: NodeJS.ProcessEnv = process.env): void {
  writeJson(consentPath(projectRoot, env), { projectRoot: resolve(projectRoot), autostart, app, at: new Date().toISOString() } satisfies ConsentRecord);
}
