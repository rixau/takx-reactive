import { accessSync, constants, readdirSync, readFileSync, realpathSync, statSync } from 'node:fs';
import { isAbsolute, join, relative, resolve } from 'node:path';
import { CliError } from './errors';

/**
 * Finding and reading the author's TAKX install. Read-only: nothing here writes to the
 * install or to ProjectData.
 */

export const DEFAULT_TAKX_HOME = '/opt/TAKX';

/** ProjectData parent used when no vmoptions file sets `-Dprojectdata.dir` (TAKX's own default). */
export const DEFAULT_PROJECTDATA_PARENT = '/usr/local/TAKX';

/** vmoptions files read for `-Dprojectdata.dir`, in order; a later match wins. */
export const VMOPTIONS_FILES = ['common.vmoptions', 'TAKX.vmoptions'] as const;

/** TAKX's main class on the JVM command line (as in `TAKX_PATTERN` in scripts/takx-session.sh). */
const TAKX_MAIN_CLASS = / install4j\.org\.jboss\.modules\.Main_TAKX(?: |$)/;

/**
 * The JVM option the test kit's fake TAKX carries. Outside tests a process with it is
 * never TAKX; under the test guard only processes with it are. So code under test can
 * never see the real TAKX, and a real run never sees a test's fake.
 */
export const FAKE_TAKX_MARKER = '-Dtakx.reactive.fake=1';

/**
 * When set (by the test kit for spawned CLIs, and by test/setup.ts in the test process),
 * every resolved TAKX home and its ProjectData must be inside this directory, the real
 * install locations are refused outright, and only fake TAKX JVMs are recognised.
 * Read from `process.env` as well as any `env` a caller passes, so a test that injects
 * its own env object is still guarded.
 */
export const TEST_ROOT_ENV = 'TAKX_REACTIVE_TEST_TAKX_ROOT';

function testRoot(env: NodeJS.ProcessEnv): string | undefined {
  return process.env[TEST_ROOT_ENV] || env[TEST_ROOT_ENV] || undefined;
}

/** Locations a test may never resolve, whatever the test root is. */
const REAL_TAKX_LOCATIONS = [DEFAULT_TAKX_HOME, DEFAULT_PROJECTDATA_PARENT];

function checkTestGuard(path: string, what: string, env: NodeJS.ProcessEnv): void {
  const root = testRoot(env);
  if (!root) return;
  const hit = REAL_TAKX_LOCATIONS.find((l) => isInside(path, l));
  if (hit || !isInside(path, root)) {
    throw new CliError(`Test guard: ${what} ${path} is ${hit ? `the real install location ${hit}` : `outside ${TEST_ROOT_ENV}=${root}`}.`);
  }
}

/**
 * The argv[0] file name of a TAKX JVM that `scripts/takx-session.sh --isolated` runs from its
 * own copy of the install (#150): `<copy>/jre/bin/java-takx-isolated`, renamed so that classic
 * sessions never count it as the owner's TAKX.
 */
export const ISOLATED_JAVA = 'java-takx-isolated';

/**
 * Internal: whether a command line (`/proc/<pid>/cmdline`, NULs joined with spaces) is a
 * TAKX JVM started from `home` (argv[0] is `<home>/jre/bin/java`, or `<home>/jre/bin/`
 * {@link ISOLATED_JAVA} for an isolated session's copy, running TAKX's main class),
 * honouring {@link FAKE_TAKX_MARKER}. Both names are tied to `home`: pointed at a copy, the
 * CLI never matches the install's TAKX, and pointed at the install, never a copy's.
 * Exported for tests; use {@link findTakxJvms}.
 */
export function takxJvmCmdlineMatcher(home: string, env: NodeJS.ProcessEnv = process.env): (cmdline: string) => boolean {
  const prefixes = [...new Set([resolve(home), real(home)])].flatMap((h) =>
    ['java', ISOLATED_JAVA].map((j) => `${join(h, 'jre', 'bin', j)} `),
  );
  const wantFake = testRoot(env) !== undefined;
  return (cmdline) =>
    prefixes.some((p) => cmdline.startsWith(p)) &&
    TAKX_MAIN_CLASS.test(cmdline) &&
    cmdline.split(' ').includes(FAKE_TAKX_MARKER) === wantFake;
}

/** `Uid:` (real uid) and `PPid:` from /proc/<pid>/status; null when the process is gone. */
function procStatus(pid: string): { uid: number | null; ppid: number | null } | null {
  try {
    const s = readFileSync(`/proc/${pid}/status`, 'utf-8');
    const uid = /^Uid:\s+(\d+)/m.exec(s);
    const ppid = /^PPid:\s+(\d+)/m.exec(s);
    return { uid: uid ? Number(uid[1]) : null, ppid: ppid ? Number(ppid[1]) : null };
  } catch {
    return null;
  }
}

/**
 * PIDs of TAKX JVMs started from `home` and owned by the current user (real uid), from
 * /proc (Linux; empty elsewhere). Another account's TAKX from a shared install is never
 * returned, so callers never try to stop it. This is the only way to find a running TAKX.
 * It doesn't know about scripts/takx-session.sh's lock: a TAKX a session runs for
 * another agent is the same user and install, so callers that stop or start TAKX must
 * check the lock (/tmp/takx-reactive.lock) first.
 *
 * A process whose parent also matches is left out: it is the JVM's own child between
 * fork and exec (a JVM starting a subprocess through posix_spawn, or the test kit's
 * fake forking `sleep`), which shows its parent's command line until it execs. Counting
 * it made `build --install` see two TAKX JVMs (#215).
 */
export function findTakxJvms(
  home: string,
  env: NodeJS.ProcessEnv = process.env,
  /** The owner to match; defaults to the current user. For tests. */
  uid: number | null = typeof process.getuid === 'function' ? process.getuid() : null,
): number[] {
  const matches = takxJvmCmdlineMatcher(home, env);
  let entries: string[];
  try {
    entries = readdirSync('/proc');
  } catch {
    return [];
  }
  const found = new Map<number, number | null>(); // pid -> parent pid
  for (const e of entries) {
    if (!/^\d+$/.test(e)) continue;
    let cmdline: string;
    try {
      cmdline = readFileSync(`/proc/${e}/cmdline`, 'utf-8').replace(/\0+$/, '').split('\0').join(' ');
    } catch {
      continue;
    }
    if (!cmdline || !matches(cmdline)) continue;
    const st = procStatus(e);
    if (!st || (uid !== null && st.uid !== uid)) continue;
    found.set(Number(e), st.ppid);
  }
  return [...found]
    .filter(([, ppid]) => ppid === null || !found.has(ppid))
    .map(([pid]) => pid)
    .sort((a, b) => a - b);
}

export type TakxHomeSource = 'flag' | 'env' | 'default';

export interface ResolvedTakxHome {
  home: string;
  source: TakxHomeSource;
}

export interface TakxInstall {
  home: string;
  source: TakxHomeSource;
  /** The install's own launcher script (`TAKX`, or `TAKX.exe` on Windows). */
  launcher: string;
  pluginsDir: string;
  /** `load/platform-<version>.jar` (the newest, if there are several). */
  platformJar: string;
  /** TAKX's version from the platform jar's name, e.g. `5.8.0`. */
  version: string;
  /** The author's ProjectData directory (`<projectdata.dir>/ProjectData`). */
  projectDataDir: string;
  /** Where the ProjectData parent came from: a vmoptions file, or the default. */
  projectDataFrom: string;
}

export interface ResolveOptions {
  /** `--takx <path>` (already resolved against the working directory). */
  flag?: string;
  env?: NodeJS.ProcessEnv;
}

function sourceLabel(r: ResolvedTakxHome): string {
  return r.source === 'flag' ? '--takx' : r.source === 'env' ? 'TAKX_HOME' : 'the default';
}

/** `--takx`, then `TAKX_HOME`, then `/opt/TAKX`. Doesn't check the directory. */
export function resolveTakxHome(opts: ResolveOptions = {}): ResolvedTakxHome {
  const env = opts.env ?? process.env;
  let r: ResolvedTakxHome;
  if (opts.flag) r = { home: resolve(opts.flag), source: 'flag' };
  else if (env.TAKX_HOME) r = { home: resolve(env.TAKX_HOME), source: 'env' };
  else r = { home: DEFAULT_TAKX_HOME, source: 'default' };

  checkTestGuard(r.home, `TAKX home (from ${sourceLabel(r)})`, env);
  return r;
}

function real(p: string): string {
  try {
    return realpathSync(p);
  } catch {
    return resolve(p);
  }
}

function isInside(child: string, parent: string): boolean {
  const rel = relative(real(parent), real(child));
  return rel === '' || (!rel.startsWith('..') && !isAbsolute(rel));
}

/** Numeric compare of dotted versions (5.8.10 > 5.8.9). */
function compareDotted(a: string, b: string): number {
  const pa = a.split('.').map(Number);
  const pb = b.split('.').map(Number);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] ?? 0) - (pb[i] ?? 0);
    if (d !== 0) return d;
  }
  return 0;
}

const PLATFORM_JAR = /^platform-(\d+(?:\.\d+)*)\.jar$/;

/** The TAKX version from `load/platform-<v>.jar`, or null when there's none. */
export function readTakxVersion(home: string): { version: string; jar: string } | null {
  let names: string[];
  try {
    names = readdirSync(join(home, 'load'));
  } catch {
    return null;
  }
  const found = names
    .map((n) => ({ n, m: PLATFORM_JAR.exec(n) }))
    .filter((x): x is { n: string; m: RegExpExecArray } => x.m !== null)
    .sort((a, b) => compareDotted(b.m[1]!, a.m[1]!));
  if (found.length === 0) return null;
  return { version: found[0]!.m[1]!, jar: join(home, 'load', found[0]!.n) };
}

/**
 * ProjectData from `-Dprojectdata.dir=<parent>` in `common.vmoptions`/`TAKX.vmoptions`
 * (the last one found wins, so `TAKX.vmoptions` overrides `common.vmoptions`), plus
 * `/ProjectData`. Defaults to `/usr/local/TAKX/ProjectData`. Mirrors
 * `owner_data_dir` in scripts/takx-session.sh, except that commented-out lines (`#`)
 * are ignored.
 */
export function readProjectDataDir(home: string): { dir: string; from: string } {
  let parent: string | undefined;
  let from = 'default';
  for (const f of VMOPTIONS_FILES) {
    let text: string;
    try {
      text = readFileSync(join(home, f), 'utf-8');
    } catch {
      continue;
    }
    for (const line of text.split(/\r?\n/)) {
      const t = line.trim();
      if (t.startsWith('#')) continue;
      const m = /-Dprojectdata\.dir=(.*)$/.exec(t);
      if (!m) continue;
      const v = m[1]!.trim().replace(/^(["'])(.*)\1$/, '$2');
      if (v) {
        parent = v;
        from = join(home, f);
      }
    }
  }
  return { dir: join(parent ?? DEFAULT_PROJECTDATA_PARENT, 'ProjectData'), from };
}

function launcherName(platform: NodeJS.Platform): string {
  return platform === 'win32' ? 'TAKX.exe' : 'TAKX';
}

/**
 * Check that `resolved.home` is a TAKX install (a directory with the `TAKX` launcher
 * and `load/platform-*.jar`) and read its version and ProjectData location. Throws a
 * {@link CliError} that says what's missing and how to point the CLI elsewhere.
 */
export function inspectTakxInstall(
  resolved: ResolvedTakxHome,
  platform: NodeJS.Platform = process.platform,
  env: NodeJS.ProcessEnv = process.env,
): TakxInstall {
  const { home } = resolved;
  checkTestGuard(home, `TAKX home (from ${sourceLabel(resolved)})`, env);
  const hint = 'Point the CLI at your TAKX install with --takx <path> or TAKX_HOME.';
  const fail = (why: string) => new CliError(`No usable TAKX install at ${home} (from ${sourceLabel(resolved)}): ${why}.`, 1, hint);

  let st;
  try {
    st = statSync(home);
  } catch {
    throw fail("the directory doesn't exist");
  }
  if (!st.isDirectory()) throw fail('not a directory');

  const launcher = join(home, launcherName(platform));
  try {
    if (!statSync(launcher).isFile()) throw new Error();
    if (platform !== 'win32') accessSync(launcher, constants.X_OK);
  } catch {
    throw fail(`no executable ${launcherName(platform)} launcher`);
  }

  const v = readTakxVersion(home);
  if (!v) throw fail('no load/platform-<version>.jar');

  const pd = readProjectDataDir(home);
  checkTestGuard(pd.dir, `ProjectData (from ${pd.from})`, env);
  return {
    home,
    source: resolved.source,
    launcher,
    pluginsDir: join(home, 'plugins'),
    platformJar: v.jar,
    version: v.version,
    projectDataDir: pd.dir,
    projectDataFrom: pd.from,
  };
}

/** Resolve (`--takx`, `TAKX_HOME`, `/opt/TAKX`) and validate in one call. */
export function findTakxInstall(opts: ResolveOptions = {}): TakxInstall {
  return inspectTakxInstall(resolveTakxHome(opts), process.platform, opts.env ?? process.env);
}

/** The hand-over contract's override (#78): a ProjectData parent the CLI must use instead of the vmoptions'. */
export const PROJECTDATA_ENV = 'TAKX_PROJECTDATA_DIR';

/**
 * The ProjectData TAKX runs on when the CLI starts it: `$TAKX_PROJECTDATA_DIR/ProjectData`
 * when that is set (a takx-session.sh hand-over, #78; `start` passes it as the last
 * `-J-Dprojectdata.dir`), else the install's own (`-Dprojectdata.dir` in its vmoptions).
 * Under the test guard the same rules as `inspectTakxInstall` apply.
 */
export function effectiveProjectDataDir(install: TakxInstall, env: NodeJS.ProcessEnv = process.env): { dir: string; from: string } {
  const pd = env[PROJECTDATA_ENV];
  if (pd) {
    const dir = join(resolve(pd), 'ProjectData');
    checkTestGuard(dir, `ProjectData (from ${PROJECTDATA_ENV})`, env);
    return { dir, from: PROJECTDATA_ENV };
  }
  return { dir: install.projectDataDir, from: install.projectDataFrom };
}
