import { spawn, spawnSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { createInterface } from 'node:readline/promises';
import { CliError } from '../lib/errors';
import { formatCommand } from '../lib/exec';
import { type Logger } from '../lib/log';
import { findTakxJvms, inspectTakxInstall, TEST_ROOT_ENV, type ResolvedTakxHome } from '../lib/takxHome';
import { isAbsolute, relative } from 'node:path';

/**
 * Stopping and starting the author's TAKX (#74):
 * - only JVMs of this install owned by this user count (`findTakxJvms`);
 * - stop: ask first unless `yes`, SIGTERM (TAKX saves its project, Docking.xml and
 *   preferences on a clean exit), wait up to 30 s; SIGKILL only with `force`;
 * - start: the install's own `TAKX` launcher, detached in its own session, with the
 *   caller's `-J…` options and, when `TAKX_PROJECTDATA_DIR` is set (a takx-session.sh
 *   hand-over, #78), `-J-Dprojectdata.dir=<it>` last.
 * Every function takes the TAKX home explicitly.
 */

export const DEFAULT_STOP_TIMEOUT_MS = 30_000;
export const DEFAULT_START_TIMEOUT_MS = 60_000;
/** Overrides, in seconds, for tests and slow machines. */
export const STOP_TIMEOUT_ENV = 'TAKX_REACTIVE_STOP_TIMEOUT';
export const START_TIMEOUT_ENV = 'TAKX_REACTIVE_START_TIMEOUT';

/** The loop's TAKX session lock (scripts/takx-session.sh). */
export const DEFAULT_LOCK_FILE = '/tmp/takx-reactive.lock';

function timeoutFrom(env: NodeJS.ProcessEnv, key: string, fallback: number): number {
  const v = Number(env[key]);
  return env[key] && Number.isFinite(v) && v > 0 ? v * 1000 : fallback;
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

/** PIDs of this user's TAKX JVMs running from `takx.home`. */
export function findRunning(takx: ResolvedTakxHome, env: NodeJS.ProcessEnv = process.env): number[] {
  return findTakxJvms(takx.home, env);
}

function inside(child: string, parent: string): boolean {
  const r = relative(parent, child);
  return r === '' || (!r.startsWith('..') && !isAbsolute(r));
}

/**
 * Refuse to stop or start TAKX while a `scripts/takx-session.sh` session holds its lock
 * (#70 §7): that TAKX belongs to the session. Skipped when the session
 * handed TAKX to this command (`TAKX_REACTIVE_HANDOVER=1`, #78), when the lock file
 * doesn't exist, and where `flock` isn't available. Under the test guard only an explicit
 * `TAKX_LOCK_FILE` inside the test root counts, so tests never depend on a real session.
 */
export function checkSessionLock(env: NodeJS.ProcessEnv = process.env, outcome = 'Nothing was changed.'): void {
  if (env.TAKX_REACTIVE_HANDOVER === '1') return;
  const lock = env.TAKX_LOCK_FILE || DEFAULT_LOCK_FILE;
  const testRoot = process.env[TEST_ROOT_ENV] || env[TEST_ROOT_ENV];
  // The real lock is in /tmp, which is usually the test root too: under the guard only an explicit
  // TAKX_LOCK_FILE counts, so a test never sees a real session.
  if (testRoot && (!env.TAKX_LOCK_FILE || lock === DEFAULT_LOCK_FILE || !inside(lock, testRoot))) return;
  if (!existsSync(lock)) return;
  const r = spawnSync('flock', ['-n', '-E', '75', lock, 'true'], { stdio: 'ignore' });
  if (r.status === 75) {
    throw new CliError(
      `A takx-session.sh session holds the TAKX lock (${lock}), so the CLI won't touch TAKX or its plugins now. ${outcome}`,
      1,
      'Wait for the session to finish and run the command again.',
    );
  }
}

/** Ask a yes/no question on the terminal. No terminal (or end of input) means no. */
export async function askYesNo(question: string): Promise<boolean> {
  if (!process.stdin.isTTY) return false;
  const rl = createInterface({ input: process.stdin, output: process.stderr });
  try {
    const a = (await rl.question(`${question} [y/N] `)).trim().toLowerCase();
    return a === 'y' || a === 'yes';
  } catch {
    return false;
  } finally {
    rl.close();
  }
}

export interface StopOptions {
  takx: ResolvedTakxHome;
  log: Logger;
  /** Don't ask. */
  yes?: boolean;
  /** SIGKILL a TAKX that is still running after the timeout (it won't save). */
  force?: boolean;
  /** What the stop is for, for the question and the messages: "to install plugin.x-0.1.0.jar". */
  purpose: string;
  env?: NodeJS.ProcessEnv;
  /** The question; defaults to a terminal prompt (no terminal means no). */
  confirm?: (question: string) => Promise<boolean>;
  timeoutMs?: number;
}

export interface StopResult {
  /** The TAKX JVMs that were running and are now stopped (empty: none was running). */
  stopped: number[];
  /** Whether SIGKILL was needed (`force`). */
  killed: boolean;
}

async function waitGone(takx: ResolvedTakxHome, env: NodeJS.ProcessEnv, pids: number[], ms: number): Promise<number[]> {
  const end = Date.now() + ms;
  for (;;) {
    const left = findRunning(takx, env).filter((p) => pids.includes(p));
    if (left.length === 0 || Date.now() >= end) return left;
    await sleep(100);
  }
}

/** Stop this install's running TAKX, cleanly. Resolves with nothing stopped if none was running. */
export async function stop(opts: StopOptions): Promise<StopResult> {
  const env = opts.env ?? process.env;
  const { takx, log } = opts;
  const pids = findRunning(takx, env);
  if (pids.length === 0) return { stopped: [], killed: false };
  const which = `TAKX (${takx.home}, pid ${pids.join(', ')})`;
  checkSessionLock(env);
  if (!opts.yes) {
    const ok = await (opts.confirm ?? askYesNo)(`${which} is running. Stop it ${opts.purpose}? TAKX saves its project and layout and is started again afterwards.`);
    if (!ok) {
      throw new CliError(
        `${which} is running, and it wasn't stopped. Nothing was changed.`,
        1,
        'Close TAKX and run the command again, or pass --yes to let the CLI stop and restart it.',
      );
    }
  }
  // Again after the prompt, which can stay open for any length of time.
  checkSessionLock(env);
  log.step(`Stopping ${which}`);
  // Signal only PIDs that are still this install's TAKX right now (a PID can be reused).
  const current = findRunning(takx, env);
  for (const pid of pids.filter((p) => current.includes(p))) {
    try {
      process.kill(pid, 'SIGTERM');
    } catch {
      /* already gone */
    }
  }
  const timeoutMs = opts.timeoutMs ?? timeoutFrom(env, STOP_TIMEOUT_ENV, DEFAULT_STOP_TIMEOUT_MS);
  let left = await waitGone(takx, env, pids, timeoutMs);
  if (left.length === 0) {
    log.done(`Stopped TAKX (pid ${pids.join(', ')})`);
    return { stopped: pids, killed: false };
  }
  const secs = Math.round(timeoutMs / 1000);
  if (!opts.force) {
    throw new CliError(
      `TAKX (pid ${left.join(', ')}) is still running ${secs} s after SIGTERM. Nothing was changed.`,
      1,
      'Close TAKX yourself and run the command again, or pass --force to kill it (SIGKILL: TAKX does not save its project or layout).',
    );
  }
  log.warn(`TAKX (pid ${left.join(', ')}) is still running ${secs} s after SIGTERM; killing it (--force). It won't save its project or layout.`);
  const now = findRunning(takx, env);
  for (const pid of left.filter((p) => now.includes(p))) {
    try {
      process.kill(pid, 'SIGKILL');
    } catch {
      /* gone */
    }
  }
  left = await waitGone(takx, env, left, 5000);
  if (left.length) throw new CliError(`TAKX (pid ${left.join(', ')}) survived SIGKILL. Nothing was changed.`);
  log.done(`Killed TAKX (pid ${pids.join(', ')})`);
  return { stopped: pids, killed: true };
}

export interface StartOptions {
  takx: ResolvedTakxHome;
  log: Logger;
  /** Extra launcher options, e.g. `-J-Dtakx.reactive.devUrl=…`. */
  jvmArgs?: string[];
  env?: NodeJS.ProcessEnv;
  platform?: NodeJS.Platform;
  timeoutMs?: number;
}

/** The launcher arguments: the caller's, then `-J-Dprojectdata.dir=$TAKX_PROJECTDATA_DIR` last when set (#78). */
export function launcherArgs(jvmArgs: string[] = [], env: NodeJS.ProcessEnv = process.env): string[] {
  const pd = env.TAKX_PROJECTDATA_DIR;
  return [...jvmArgs, ...(pd ? [`-J-Dprojectdata.dir=${pd}`] : [])];
}

/**
 * Start TAKX with the install's own launcher, detached (its own session, no terminal), and
 * wait until its JVM is running. Resolves with the JVM's PID. A TAKX already running from
 * this install is left alone (its PID is returned).
 */
export async function start(opts: StartOptions): Promise<number> {
  const env = opts.env ?? process.env;
  const { log } = opts;
  const install = inspectTakxInstall(opts.takx, opts.platform, env);
  const running = findRunning(opts.takx, env);
  if (running.length) {
    log.warn(`TAKX is already running (pid ${running.join(', ')}); not starting another.`);
    return running[0]!;
  }
  checkSessionLock(env, 'TAKX was not started.');
  const args = launcherArgs(opts.jvmArgs, env);
  log.step(`Starting TAKX: ${formatCommand(install.launcher, args)}`);
  let exited: { code: number | null; signal: NodeJS.Signals | null } | undefined;
  let startError: Error | undefined;
  const unit = startInUnit({ launcher: install.launcher, home: install.home, args, env, platform: opts.platform ?? process.platform, log });
  if (unit === null) {
    const child = spawn(install.launcher, args, { cwd: install.home, env, detached: true, stdio: 'ignore' });
    child.on('error', (e) => (startError = e));
    child.on('exit', (code, signal) => (exited = { code, signal }));
    child.unref();
  }

  const timeoutMs = opts.timeoutMs ?? timeoutFrom(env, START_TIMEOUT_ENV, DEFAULT_START_TIMEOUT_MS);
  const end = Date.now() + timeoutMs;
  for (;;) {
    const pids = findRunning(opts.takx, env);
    if (pids.length) {
      log.done(`TAKX is running (pid ${pids.join(', ')})`);
      return pids[0]!;
    }
    if (startError) throw new CliError(`Couldn't run ${install.launcher}: ${startError.message}`);
    if (exited && (exited.code !== 0 || exited.signal)) {
      throw new CliError(
        `${install.launcher} exited (${exited.signal ?? `code ${exited.code}`}) before TAKX started.`,
        1,
        `Start TAKX yourself to see why: ${formatCommand(install.launcher)}`,
      );
    }
    if (Date.now() >= end) {
      throw new CliError(
        `No TAKX JVM appeared within ${Math.round(timeoutMs / 1000)} s of running ${install.launcher}${unit ? ` in ${unit}` : ''}.`,
        1,
        unit ? `See its output with: journalctl --user -u ${unit}` : 'Start TAKX yourself to see why.',
      );
    }
    await sleep(100);
  }
}

/**
 * Where TAKX is started in a unit of its own (#233): the `systemd-run` to use, or null for a plain detached child.
 * `TAKX_REACTIVE_SYSTEMD_RUN` names one (a path or a command on PATH), or turns it off (`0`, `off`). Linux only. Under
 * the CLI tests' guard (`TAKX_REACTIVE_TEST_TAKX_ROOT`) only an explicit one is used, so no test ever starts a real unit.
 */
export const SYSTEMD_RUN_ENV = 'TAKX_REACTIVE_SYSTEMD_RUN';
export function systemdRun(env: NodeJS.ProcessEnv, platform: NodeJS.Platform): string | null {
  if (platform !== 'linux') return null;
  const v = env[SYSTEMD_RUN_ENV];
  if (v === '0' || v === 'off') return null;
  if (v) return v;
  if (process.env[TEST_ROOT_ENV] || env[TEST_ROOT_ENV]) return null;
  return 'systemd-run';
}

/**
 * The caller's variables a TAKX started in a unit gets (a unit starts from the user manager's environment, not the
 * caller's): the display and its scale (GDK_SCALE, GDK_DPI_SCALE, #155), the JVM options a developer may set
 * (JAVA_TOOL_OPTIONS, _JAVA_OPTIONS, JDK_JAVA_OPTIONS; an isolated copy's JVM wrapper removes them again),
 * LD_LIBRARY_PATH, the locale and time zone (LANG, LANGUAGE, LC_*, TZ), and the TAKX_* and INSTALL4J_* variables
 * (a takx-session.sh hand-over's session, results,
 * hook and isolation variables, #78, #150). Passed by name (`-E NAME`), so no value is on a command line.
 */
export function unitEnvNames(env: NodeJS.ProcessEnv): string[] {
  return Object.keys(env)
    .filter((k) => env[k] !== undefined && /^(DISPLAY|XAUTHORITY|WAYLAND_DISPLAY|GDK_SCALE|GDK_DPI_SCALE|JAVA_TOOL_OPTIONS|_JAVA_OPTIONS|JDK_JAVA_OPTIONS|LD_LIBRARY_PATH|LANG|LANGUAGE|LC_[A-Z_]+|TZ|TAKX_[A-Za-z0-9_]*|INSTALL4J_[A-Za-z0-9_]*)$/.test(k))
    .sort();
}

/** This process's OOM score adjustment, if it can be read: a TAKX in its own unit keeps it (an isolated session's 1000). */
function ownOomScoreAdj(): number | null {
  try {
    const v = Number(readFileSync('/proc/self/oom_score_adj', 'utf-8').trim());
    return Number.isInteger(v) ? v : null;
  } catch {
    return null;
  }
}

/** Seconds systemd-run may take before the CLI stops waiting for it (default 20); for tests. */
export const SYSTEMD_RUN_TIMEOUT_ENV = 'TAKX_REACTIVE_SYSTEMD_RUN_TIMEOUT';

/**
 * Start TAKX's launcher in a transient systemd user unit of its own (`takx-<UTC time>-<pid>.service`), outside the
 * caller's process tree and cgroup (#233): a TAKX started as a child of a terminal, tmux or an agent's session lives in
 * that scope's cgroup, and systemd stops every process in it when the scope is stopped or OOM-killed. Returns the unit's
 * name, or null where a unit can't be used: the caller then starts TAKX as a detached child, as before.
 *
 * Only a quick, clear failure returns null (systemd-run missing, or failing at once while the manager has no such unit,
 * e.g. no user bus), with a warning. A systemd-run that times out or is killed has usually reached the manager already,
 * whose job may still run, late; so does a failure the manager can't be asked about. Those return the unit, and the
 * caller's wait for the JVM decides: starting TAKX again would run two (#233 review).
 */
export function startInUnit(opts: {
  launcher: string;
  home: string;
  args: string[];
  env: NodeJS.ProcessEnv;
  platform: NodeJS.Platform;
  log: Logger;
}): string | null {
  const cmd = systemdRun(opts.env, opts.platform);
  if (!cmd) return null;
  const stamp = new Date().toISOString().replace(/[-:]/g, '').replace(/\.\d+Z$/, 'Z');
  const unit = `takx-${stamp}-${process.pid}.service`;
  const adj = ownOomScoreAdj();
  const argv = [
    '--user',
    '--collect',
    '--quiet',
    `--unit=${unit}`,
    '--description=TAKX (started by takx-reactive)',
    `--working-directory=${opts.home}`,
    '-p',
    'StandardInput=null',
    ...(adj !== null && adj > 0 ? ['-p', `OOMScoreAdjust=${adj}`] : []),
    ...unitEnvNames(opts.env).flatMap((k) => ['-E', k]),
    '--',
    opts.launcher,
    ...opts.args,
  ];
  const timeout = timeoutFrom(opts.env, SYSTEMD_RUN_TIMEOUT_ENV, 20_000);
  const r = spawnSync(cmd, argv, { env: opts.env, stdio: ['ignore', 'ignore', 'pipe'], encoding: 'utf-8', timeout });
  if (r.status === 0 && !r.error) {
    opts.log.detail(`TAKX runs in its own systemd user unit ${unit}, outside this command's session`);
    return unit;
  }
  const code = (r.error as NodeJS.ErrnoException | undefined)?.code;
  const why = r.error ? r.error.message : `exit ${r.status ?? r.signal}${r.stderr?.trim() ? `: ${r.stderr.trim().split('\n')[0]}` : ''}`;
  const fallback = (what: string) => {
    opts.log.warn(
      `Couldn't start TAKX in a systemd user unit of its own (${cmd} ${what}); starting it from this command instead. ` +
        `It then stops with this command's terminal or session scope (set ${SYSTEMD_RUN_ENV}=off to skip the unit).`,
    );
    return null;
  };
  // systemd-run itself couldn't be run: nothing reached the manager.
  if (code === 'ENOENT' || code === 'EACCES') return fallback(why);
  if (code === 'ETIMEDOUT' || r.signal) {
    opts.log.warn(`${cmd} did not answer within ${Math.round(timeout / 1000)} s. The unit ${unit} may still start, so TAKX isn't started another way; waiting for it.`);
    return unit;
  }
  // A quick failure: fall back only if the manager has no such unit (or there is no user bus to ask).
  const q = spawnSync('systemctl', ['--user', 'show', '-p', 'LoadState', '--value', unit], { env: opts.env, stdio: ['ignore', 'pipe', 'pipe'], encoding: 'utf-8', timeout: 5000 });
  const qCode = (q.error as NodeJS.ErrnoException | undefined)?.code;
  if (qCode === 'ETIMEDOUT' || q.signal) {
    opts.log.warn(`${cmd} failed (${why}) and the unit ${unit} couldn't be looked up in time; TAKX isn't started another way, waiting for it.`);
    return unit;
  }
  const state = q.status === 0 && !q.error ? q.stdout.trim() : '';
  if (state && state !== 'not-found') {
    opts.log.warn(`${cmd} failed (${why}), but the unit ${unit} is ${state}; TAKX isn't started another way, waiting for it.`);
    return unit;
  }
  return fallback(why);
}
