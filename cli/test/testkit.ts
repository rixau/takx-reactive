/**
 * Test kit for CLI tests. Later tickets build on it; extend it rather than copying it.
 *
 * - Temp dirs (`tempDir`) and takx-reactive projects (`makeProject`), removed by `cleanupAll`.
 * - A **fake TAKX install** (`makeFakeTakx`) laid out like /opt/TAKX: an executable `TAKX`
 *   launcher, `load/platform-5.8.0.jar`, `plugins/`, `common.vmoptions` pointing
 *   ProjectData into the fake dir. Its launcher runs a dummy "JVM" that records start,
 *   SIGTERM and stop in an event log. The JVM's argv[0] is `<home>/jre/bin/java` and it
 *   carries `FAKE_TAKX_MARKER`, so under the test guard `findTakxJvms(home)` finds it and
 *   outside tests nothing in the CLI treats it as TAKX. The home path also contains a
 *   space, which keeps the unscoped `TAKX_PATTERN` in scripts/takx-session.sh (whose
 *   first token must end in /java) from matching it until that script excludes the
 *   marker itself (#70 §7).
 * - Running the **built** CLI (`dist/index.cjs`, what npm publishes) with a clean
 *   environment: no update check, HOME in a temp dir, TAKX_HOME at the fake install (or
 *   at a missing temp path), and a guard that makes any TAKX home outside the temp
 *   directory an error. No test can reach the machine's real /opt/TAKX.
 *
 * Call `cleanupAll()` in `afterAll`/`afterEach`; it also kills fake TAKX processes.
 *
 * Kill safety: the kit never signals a PID just because `findTakxJvms` (code under test)
 * returned it. A PID is signalled only if this fake's event log recorded it starting AND
 * `/proc/<pid>/cmdline` independently shows it is this fake's JVM right now
 * (`isOwnFakeJvm`). A bug or mutation in the matcher once turned cleanup into "SIGKILL
 * every process I own" and logged the developer out; don't add a kill path that skips
 * these checks.
 */
import { spawn, spawnSync, type ChildProcess } from 'node:child_process';
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  realpathSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { createServer as createNetServer } from 'node:net';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { PROJECT_MARKER, type ProjectConfig } from '../src/lib/project';
import { FAKE_TAKX_MARKER, findTakxJvms, ISOLATED_JAVA, TEST_ROOT_ENV } from '../src/lib/takxHome';
import { NO_UPDATE_CHECK_ENV } from '../src/lib/updateCheck';
import { writeHostJar, writeRuntimeJar, zipBytes, type HostJarOptions } from './fixtures/runtimeJar';

const HERE = dirname(fileURLToPath(import.meta.url));
export const CLI_DIR = join(HERE, '..');
export const CLI_ENTRY = join(CLI_DIR, 'dist', 'index.cjs');
export const REPO_VERSION = readFileSync(join(CLI_DIR, '..', 'version.txt'), 'utf-8').trim();

/** Real path of the OS temp dir. Every kit dir lives under it, and the TAKX guard allows only it. */
export const TEMP_ROOT = realpathSync(tmpdir());

const created: string[] = [];
const fakes: FakeTakx[] = [];

/** A fresh temp dir, removed by `cleanupAll`. */
export function tempDir(prefix = 'takx-cli-test-'): string {
  const d = mkdtempSync(join(TEMP_ROOT, prefix));
  created.push(d);
  return d;
}

/** Kill every fake TAKX process and remove every temp dir the kit made. */
export function cleanupAll(): void {
  for (const f of fakes.splice(0)) f.killAll();
  for (const d of created.splice(0)) rmSync(d, { recursive: true, force: true });
}

/** Write `files` (relative path → content) under `root`, creating parent dirs. */
export function writeTree(root: string, files: Record<string, string>): void {
  for (const [rel, content] of Object.entries(files)) {
    const p = join(root, rel);
    mkdirSync(dirname(p), { recursive: true });
    writeFileSync(p, content);
  }
}

// ---------------------------------------------------------------------------
// Projects

export interface ProjectOptions {
  /** Marker contents merged over the defaults; `null` writes no marker. Pass a string to write it verbatim. */
  config?: Partial<ProjectConfig> | string | null;
  /** Extra files, relative path → content. */
  files?: Record<string, string>;
}

/**
 * A port that was free a moment ago: bound on 127.0.0.1 as port 0 (the kernel picks an unused
 * ephemeral port), then closed. Unlike a random pick it can't collide with a dev server or
 * another test that holds its port, and ephemeral ports are reused last. Synchronous (a tiny
 * child process), so it fits the kit's sync helpers; see `ephemeralPort` for the async form.
 */
export function freePort(): number {
  const r = spawnSync(
    process.execPath,
    ['-e', "const s=require('net').createServer();s.listen(0,'127.0.0.1',()=>{process.stdout.write(String(s.address().port));s.close()})"],
    { encoding: 'utf-8' },
  );
  const port = Number(r.stdout);
  if (!Number.isInteger(port) || port < 1024) throw new Error(`no free port: ${r.stdout} ${r.stderr}`);
  return port;
}

/** `freePort`, without a child process. */
export function ephemeralPort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const s = createNetServer();
    s.once('error', reject);
    s.listen(0, '127.0.0.1', () => {
      const port = (s.address() as { port: number }).port;
      s.close(() => resolve(port));
    });
  });
}

/** A temp project dir with a `takx-reactive.json` marker (unless `config: null`). */
export function makeProject(opts: ProjectOptions = {}): string {
  const root = tempDir('takx-cli-project-');
  if (opts.config !== null) {
    const text =
      typeof opts.config === 'string'
        ? opts.config
        : // freePort only when the caller gave no port: it spawns a Node process, slow on Windows (#175).
          `${JSON.stringify({ schemaVersion: 1, pluginId: 'test.plugin', devPort: opts.config?.devPort ?? freePort(), ...opts.config }, null, 2)}\n`;
    writeFileSync(join(root, PROJECT_MARKER), text);
  }
  if (opts.files) writeTree(root, opts.files);
  return root;
}

// ---------------------------------------------------------------------------
// Fake TAKX install

export interface FakeTakxOptions {
  /** TAKX version in `load/platform-<v>.jar`. Default 5.8.0. */
  version?: string;
  /** Write the `TAKX` launcher (default true). */
  launcher?: boolean;
  /** Write `load/platform-<v>.jar` (default true). */
  platformJar?: boolean;
  /**
   * `-Dprojectdata.dir` written into `common.vmoptions`. Default: `<home>/data`, so
   * ProjectData is `<home>/data/ProjectData` (created). `null` points it at a temp path
   * that doesn't exist. Never TAKX's real default.
   */
  projectDataParent?: string | null;
  /** Jars (or any files) to put in `plugins/`, name → content. */
  plugins?: Record<string, string>;
  /**
   * Start the JVM as an isolated session's copy does (#150): argv[0] is
   * `<home>/jre/bin/java-takx-isolated` instead of `<home>/jre/bin/java`.
   */
  isolated?: boolean;
}

export interface FakeTakx {
  home: string;
  launcher: string;
  pluginsDir: string;
  platformJar: string;
  /** `<projectDataParent>/ProjectData`. */
  projectDataDir: string;
  /** The path the fake JVM's argv[0] carries, as a real install's JRE would. */
  javaPath: string;
  /** Lines from the event log, oldest first: `launch <args>`, `start pid=<n> <jvm args>`, `sigterm pid=<n>`, `stop pid=<n>`, `sigterm-ignored pid=<n>`. */
  events(): string[];
  /** Make the fake JVM ignore SIGTERM (like a hung TAKX); SIGKILL still works. Applies to JVMs started afterwards. */
  setIgnoreSigterm(on: boolean): void;
  /**
   * Make the fake JVM keep a forked copy of itself (same command line, the JVM as parent) for
   * as long as it runs, logged as `forked-child pid=<n> parent=<jvm>`. Applies to JVMs started afterwards.
   */
  setForkedChild(on: boolean): void;
  /** Exit code the launcher uses when it fails to start (simulates a broken install); null to start normally. */
  setLaunchFailure(code: number | null): void;
  /** Start TAKX the way a user would (the launcher, detached). Resolves once the JVM has logged `start`. */
  start(args?: string[]): Promise<number>;
  /** PIDs of running fake JVMs of this install, matched like `pgrep -f` with TAKX's pattern. */
  jvmPids(): number[];
  /** Wait until an event line matches, or reject after `timeoutMs`. */
  waitForEvent(match: RegExp, timeoutMs?: number): Promise<string>;
  /** Names in `plugins/`, sorted. */
  plugins(): string[];
  /**
   * Put a takx-reactive runtime jar into `plugins/` with the manifest the real one carries
   * (`Implementation-Version`, `TAKX-Reactive-Build`). Default name `plugin.takx-reactive-runtime-<v>.jar`.
   */
  addRuntime(version: string, opts?: { build?: 'release' | 'dev'; name?: string }): string;
  /** Put a JavaFX host jar into `plugins/` (default `plugin.takx-reactive-javafx-1.0.0.jar`, API level 2). */
  addHost(opts?: HostJarOptions & { name?: string }): string;
  /**
   * PIDs this install's JVMs logged at start (`start pid=<n>`), running or not. The only
   * PIDs the kit will ever signal, and only after `isOwnFakeJvm` confirms them.
   */
  startedPids(): number[];
  /**
   * Send `signal` to a JVM of this install. Throws (and sends nothing) unless `pid` is in
   * `startedPids()` and passes `isOwnFakeJvm`. Use this, not `process.kill`, in tests.
   */
  signal(pid: number, signal: NodeJS.Signals): void;
  /**
   * SIGKILL every fake JVM of this install. Candidates come from `jvmPids()` and
   * `startedPids()`, but a PID is only killed if it is in `startedPids()` and passes
   * `isOwnFakeJvm`, so a wrong `findTakxJvms` can't make it kill anything else.
   * Returns the PIDs it signalled.
   */
  killAll(): number[];
}

const LAUNCHER = `#!/usr/bin/env bash
# Fake TAKX launcher (cli/test/testkit.ts). Like install4j's launcher it turns -J<opt>
# into a JVM option and runs the JVM in the foreground.
D="$(cd "$(dirname "$0")" && pwd)"
LOG="$D/.fake/events.log"
echo "launch $*" >> "$LOG"
if [ -f "$D/.fake/launch-failure" ]; then exit "$(cat "$D/.fake/launch-failure")"; fi
jvm=()
app=()
for a in "$@"; do
  case "$a" in
    -J*) jvm+=("\${a#-J}") ;;
    *) app+=("$a") ;;
  esac
done
exec -a "$D/jre/bin/$(cat "$D/.fake/argv0")" bash "$D/.fake/jvm.sh" ${FAKE_TAKX_MARKER} "\${jvm[@]}" -classpath "$D/load" install4j.org.jboss.modules.Main_TAKX "\${app[@]}"
`;

const JVM = `# Fake TAKX JVM (cli/test/testkit.ts). argv[0] is <home>/jre/bin/java, so its command
# line matches TAKX's process pattern. Logs start and SIGTERM; exits 0 on SIGTERM (a
# clean TAKX shutdown) unless .fake/ignore-sigterm exists. With .fake/forked-child it keeps a
# forked copy of itself (a subshell that never execs, so its command line is the JVM's, like
# a JVM's posix_spawn child before exec) until the JVM is gone (#215).
D="$(cd "$(dirname "$0")/.." && pwd)"
LOG="$D/.fake/events.log"
echo "start pid=$$ $*" >> "$LOG"
FC=
if [ -f "$D/.fake/forked-child" ]; then
  # Gone with the JVM: reaped on SIGTERM below, or ends itself within 0.1 s of a SIGKILL.
  ( while kill -0 $$ 2>/dev/null; do sleep 0.1; done ) &
  FC=$!
  echo "forked-child pid=$FC parent=$$" >> "$LOG"
fi
if [ -f "$D/.fake/ignore-sigterm" ]; then
  trap 'echo "sigterm-ignored pid=$$" >> "$LOG"' TERM
else
  trap 'echo "sigterm pid=$$" >> "$LOG"; if [ -n "$FC" ]; then kill "$FC" 2>/dev/null; wait "$FC"; fi; echo "stop pid=$$" >> "$LOG"; exit 0' TERM
fi
while :; do sleep 0.1 & wait $!; done
`;

/** Every process's command line (NULs joined with spaces), from /proc. Empty off Linux. */
export function procCmdlines(): Array<{ pid: number; cmdline: string }> {
  const out: Array<{ pid: number; cmdline: string }> = [];
  let entries: string[];
  try {
    entries = readdirSync('/proc');
  } catch {
    return out;
  }
  for (const e of entries) {
    if (!/^\d+$/.test(e)) continue;
    try {
      const raw = readFileSync(`/proc/${e}/cmdline`, 'utf-8');
      if (raw) out.push({ pid: Number(e), cmdline: raw.replace(/\0+$/, '').split('\0').join(' ') });
    } catch {
      /* gone */
    }
  }
  return out;
}

function readArgv(pid: number): string[] | null {
  try {
    const raw = readFileSync(`/proc/${pid}/cmdline`, 'utf-8');
    return raw ? raw.replace(/\0+$/, '').split('\0') : null;
  } catch {
    return null;
  }
}

function realUid(pid: number): number | null {
  try {
    const m = /^Uid:\s+(\d+)/m.exec(readFileSync(`/proc/${pid}/status`, 'utf-8'));
    return m ? Number(m[1]) : null;
  } catch {
    return null;
  }
}

/**
 * Whether `pid` is, right now, a fake JVM of the fake install at `home`. Deliberately
 * independent of `takxJvmCmdlineMatcher`/`findTakxJvms` (the code under test): it reads
 * `/proc/<pid>/cmdline` itself and requires
 * - `home` to be inside TEMP_ROOT (a kit temp dir, never /opt/TAKX),
 * - argv[0] to be exactly `<home>/jre/bin/java` (or `<home>/jre/bin/java-takx-isolated`, `isolated`),
 * - argv[1] to be `<home>/.fake/jvm.sh` and argv[2] FAKE_TAKX_MARKER (where the fake
 *   launcher's `exec -a <java> bash jvm.sh <marker> ...` puts them),
 * - the process to belong to the current user,
 * and never accepts pid <= 1, this process, or its parent.
 */
export function isOwnFakeJvm(pid: number, home: string): boolean {
  if (!Number.isSafeInteger(pid) || pid <= 1 || pid === process.pid || pid === process.ppid) return false;
  if (!home.startsWith(`${TEMP_ROOT}/`) || home.split('/').includes('..')) return false;
  const argv = readArgv(pid);
  if (!argv || ![join(home, 'jre', 'bin', 'java'), join(home, 'jre', 'bin', ISOLATED_JAVA)].includes(argv[0]!)) return false;
  if (argv[1] !== join(home, '.fake', 'jvm.sh') || argv[2] !== FAKE_TAKX_MARKER) return false;
  if (typeof process.getuid === 'function' && realUid(pid) !== process.getuid()) return false;
  return true;
}

export function makeFakeTakx(opts: FakeTakxOptions = {}): FakeTakx {
  const version = opts.version ?? '5.8.0';
  // The space is deliberate: see the header comment.
  const home = join(tempDir('takx-cli-faketakx-'), 'TAKX install');
  mkdirSync(home);
  const fakeDir = join(home, '.fake');
  const eventLog = join(fakeDir, 'events.log');
  mkdirSync(fakeDir);
  mkdirSync(join(home, 'plugins'));
  mkdirSync(join(home, 'load'));
  mkdirSync(join(home, 'jre', 'bin'), { recursive: true });
  writeFileSync(eventLog, '');
  writeFileSync(join(fakeDir, 'jvm.sh'), JVM);
  writeFileSync(join(fakeDir, 'argv0'), opts.isolated ? ISOLATED_JAVA : 'java');

  const launcher = join(home, 'TAKX');
  if (opts.launcher !== false) {
    writeFileSync(launcher, LAUNCHER);
    chmodSync(launcher, 0o755);
  }
  const platformJar = join(home, 'load', `platform-${version}.jar`);
  if (opts.platformJar !== false) writeFileSync(platformJar, 'not a real jar');
  for (const other of ['fake-takx-a', 'fake-takx-b']) writeFileSync(join(home, 'load', `${other}-${version}.jar`), 'stub');

  const pdParent =
    opts.projectDataParent === undefined ? join(home, 'data') : opts.projectDataParent ?? join(home, 'missing-data');
  const vm = ['-ea', '-Dawt.useSystemAAFontSettings=lcd', `-Dprojectdata.dir=${pdParent}`];
  writeFileSync(join(home, 'common.vmoptions'), `${vm.join('\n')}\n`);
  writeFileSync(join(home, 'TAKX.vmoptions'), '-Xmx4g\n');
  const projectDataDir = join(pdParent, 'ProjectData');
  if (opts.projectDataParent === undefined) mkdirSync(projectDataDir, { recursive: true });

  if (opts.plugins) writeTree(join(home, 'plugins'), opts.plugins);

  const javaPath = join(home, 'jre', 'bin', 'java');
  const events = () => readFileSync(eventLog, 'utf-8').split('\n').filter(Boolean);
  const jvmPids = () => findTakxJvms(home, { [TEST_ROOT_ENV]: TEMP_ROOT });
  const startedPids = () => [
    ...new Set(
      (existsSync(eventLog) ? events() : [])
        .map((l) => /^start pid=(\d+)(?: |$)/.exec(l)?.[1])
        .filter((p): p is string => p !== undefined)
        .map(Number),
    ),
  ];
  /** The kit's only path to signalling a process. */
  const safeSignal = (pid: number, sig: NodeJS.Signals): boolean => {
    if (!startedPids().includes(pid) || !isOwnFakeJvm(pid, home)) return false;
    try {
      process.kill(pid, sig);
      return true;
    } catch {
      return false; // gone
    }
  };

  const fake: FakeTakx = {
    home,
    launcher,
    pluginsDir: join(home, 'plugins'),
    platformJar,
    projectDataDir,
    javaPath,
    events,
    setIgnoreSigterm(on) {
      const f = join(fakeDir, 'ignore-sigterm');
      if (on) writeFileSync(f, '');
      else rmSync(f, { force: true });
    },
    setForkedChild(on) {
      const f = join(fakeDir, 'forked-child');
      if (on) writeFileSync(f, '');
      else rmSync(f, { force: true });
    },
    setLaunchFailure(code) {
      const f = join(fakeDir, 'launch-failure');
      if (code === null) rmSync(f, { force: true });
      else writeFileSync(f, String(code));
    },
    async start(args = []) {
      const before = events().length;
      const child: ChildProcess = spawn(launcher, args, { detached: true, stdio: 'ignore', cwd: home });
      child.unref();
      const line = await waitFor(
        () => events().slice(before).find((l) => l.startsWith('start pid=')),
        5000,
        'the fake TAKX JVM to start',
      );
      return Number(/pid=(\d+)/.exec(line)![1]);
    },
    jvmPids,
    startedPids,
    signal(pid, sig) {
      if (!safeSignal(pid, sig)) {
        throw new Error(`Refusing to send ${sig} to pid ${pid}: not a running fake JVM started by ${home}`);
      }
    },
    waitForEvent(match, timeoutMs = 5000) {
      return waitFor(() => events().find((l) => match.test(l)), timeoutMs, `an event matching ${match}`);
    },
    plugins: () => readdirSync(join(home, 'plugins')).sort(),
    addRuntime(v, o = {}) {
      return writeRuntimeJar(join(home, 'plugins'), { version: v, build: o.build ?? 'release', name: o.name });
    },
    addHost(o = {}) {
      return writeHostJar(join(home, 'plugins'), o);
    },
    killAll() {
      // Discovery (code under test) only proposes candidates; safeSignal decides.
      const candidates = new Set([...jvmPids(), ...startedPids()]);
      return [...candidates].filter((pid) => safeSignal(pid, 'SIGKILL'));
    },
  };
  fakes.push(fake);
  return fake;
}

/** Poll `probe` every 25 ms until it returns a value, or reject after `timeoutMs`. */
export async function waitFor<T>(probe: () => T | undefined | null | false, timeoutMs: number, what: string): Promise<T> {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const v = probe();
    if (v) return v;
    if (Date.now() > end) throw new Error(`Timed out after ${timeoutMs} ms waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 25));
  }
}

// ---------------------------------------------------------------------------
// Running the CLI

export interface RunOptions {
  /** Working directory (default: a fresh empty temp dir). */
  cwd?: string;
  /** The fake TAKX that TAKX_HOME points at. Without one, TAKX_HOME is a missing temp path. */
  takx?: FakeTakx;
  /** Extra environment; `undefined` removes a variable from the clean env. */
  env?: Record<string, string | undefined>;
  /** Text for the CLI's stdin. */
  input?: string;
  timeoutMs?: number;
  /** Another build of the CLI to run (default {@link CLI_ENTRY}), e.g. one built with a runtime sha256 pin. */
  entry?: string;
}

export interface RunResult {
  status: number;
  stdout: string;
  stderr: string;
  /** Lines of stderr, then stdout. Handy for "the banner comes first" checks. */
  stderrLines: string[];
}

/**
 * The environment the CLI runs with: nothing from the developer's shell except PATH,
 * so a developer's own TAKX_HOME, npm registry or HOME can't change what tests see.
 */
export function cleanEnv(opts: Pick<RunOptions, 'takx' | 'env'> = {}): NodeJS.ProcessEnv {
  const home = tempDir('takx-cli-home-');
  const env: Record<string, string | undefined> = {
    PATH: process.env.PATH,
    HOME: home,
    XDG_STATE_HOME: join(home, '.local', 'state'),
    XDG_CONFIG_HOME: join(home, '.config'),
    XDG_CACHE_HOME: join(home, '.cache'),
    LANG: 'C.UTF-8',
    NO_COLOR: '1',
    [NO_UPDATE_CHECK_ENV]: '1',
    TAKX_HOME: opts.takx?.home ?? join(home, 'no-takx-here'),
    [TEST_ROOT_ENV]: TEMP_ROOT,
    // Never the loop's real session lock (/tmp/takx-reactive.lock): a test holds its own when it needs one.
    TAKX_LOCK_FILE: join(home, 'takx-reactive.lock'),
    ...opts.env,
  };
  for (const k of Object.keys(env)) if (env[k] === undefined) delete env[k];
  return env as NodeJS.ProcessEnv;
}

function ensureBuilt(): void {
  if (!existsSync(CLI_ENTRY)) throw new Error(`CLI not built at ${CLI_ENTRY}: run "npm run build" (npm test does).`);
}

function result(status: number | null, signal: string | null, stdout: string, stderr: string): RunResult {
  return {
    status: status ?? (signal ? 128 : -1),
    stdout,
    stderr,
    stderrLines: stderr.split('\n').filter((l) => l !== ''),
  };
}

/** Run the built CLI synchronously. Don't use it while the test process must serve something (use `runCliAsync`). */
export function runCli(args: string[], opts: RunOptions = {}): RunResult {
  ensureBuilt();
  const r = spawnSync(process.execPath, [opts.entry ?? CLI_ENTRY, ...args], {
    cwd: opts.cwd ?? tempDir('takx-cli-cwd-'),
    env: cleanEnv(opts),
    input: opts.input,
    encoding: 'utf-8',
    timeout: opts.timeoutMs ?? 30_000,
  });
  return result(r.status, r.signal, r.stdout ?? '', r.stderr ?? '');
}

/** Run the built CLI without blocking the test's event loop (e.g. while a local HTTP server answers it). */
export function runCliAsync(args: string[], opts: RunOptions = {}): Promise<RunResult> {
  ensureBuilt();
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [opts.entry ?? CLI_ENTRY, ...args], {
      cwd: opts.cwd ?? tempDir('takx-cli-cwd-'),
      env: cleanEnv(opts),
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    let stdout = '';
    let stderr = '';
    child.stdout.setEncoding('utf-8').on('data', (d: string) => (stdout += d));
    child.stderr.setEncoding('utf-8').on('data', (d: string) => (stderr += d));
    const timer = setTimeout(() => child.kill('SIGKILL'), opts.timeoutMs ?? 30_000);
    child.on('error', reject);
    child.on('close', (code, signal) => {
      clearTimeout(timer);
      resolve(result(code, signal, stdout, stderr));
    });
    child.stdin.end(opts.input ?? '');
  });
}

// ---------------------------------------------------------------------------
// Jars and buildable projects

/** Write a jar with `entries`, plus a `META-INF/MANIFEST.MF` from `manifest` when given. */
export function writeJar(path: string, entries: Record<string, string | Buffer>, manifest?: Record<string, string>): void {
  const all: Record<string, string | Buffer> = {};
  if (manifest) all['META-INF/MANIFEST.MF'] = ['Manifest-Version: 1.0', ...Object.entries(manifest).map(([k, v]) => `${k}: ${v}`), '', ''].join('\r\n');
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, zipBytes({ ...all, ...entries }));
}

/** A class file stand-in carrying the `@AppPlugin` descriptor in its "constant pool". */
export const APP_PLUGIN_CLASS = Buffer.from('\xca\xfe\xba\xbe Lgov/takx/api/plugin/annotations/AppPlugin; ', 'latin1');

/** The entries of a plugin jar that passes `build`'s jar check. Override or remove (`undefined`) entries to break it. */
export function pluginJarEntries(over: Record<string, string | Buffer | undefined> = {}): Record<string, string | Buffer> {
  const base: Record<string, string | Buffer | undefined> = {
    'com/acme/map/MapPlugin.class': APP_PLUGIN_CLASS,
    'com/acme/map/TakxReactiveBuildInfo.class': 'info',
    'dev/atakreactive/takx/bridge/TakxBridge.class': 'bridge',
    'icons/plugin.png': 'png',
    'web/index.html': '<!doctype html><script type="module" src="./assets/index-abc.js"></script>',
    'web/assets/index-abc.js': 'console.log(1)',
    ...over,
  };
  const out: Record<string, string | Buffer> = {};
  for (const [k, v] of Object.entries(base)) if (v !== undefined) out[k] = v;
  return out;
}

export interface BuildableProjectOptions {
  pluginId?: string;
  /** The jar name the fake Gradle writes (default `plugin.<id>-0.1.0.jar`). */
  jarName?: string;
  /** Jar entries (default: `pluginJarEntries()`). */
  entries?: Record<string, string | Buffer>;
  /**
   * Manifest (default: what the takx-reactive Gradle plugin 0.3 stamps: TAKX-Reactive-Version = the repo version,
   * Model bundled, the runtime build matching -PtakxReactiveDevJar, JavaFX-Api 1).
   */
  manifest?: Record<string, string>;
  /** `takxReactive.version` in gradle.properties (default the repo version). */
  bridgeVersion?: string;
  /** Exit code of the fake `./gradlew` (default 0). */
  gradleExit?: number;
}

export interface BuildableProject {
  root: string;
  /** Lines the fake gradlew logged: `gradlew <args> TAKX_HOME=<v>`. */
  gradleCalls(): string[];
  /** Change what the next fake build writes. */
  setJar(entries: Record<string, string | Buffer>, jarName?: string, manifest?: Record<string, string>): void;
}

/** The manifest the takx-reactive Gradle plugin 0.3 stamps on a plugin jar (#303). */
export function bundledManifest(id: string, runtimeBuild: 'release' | 'dev', javafxApi = 1): Record<string, string> {
  return {
    'Implementation-Title': id,
    'Implementation-Version': '0.1.0',
    'TAKX-Reactive-Version': REPO_VERSION,
    'TAKX-Reactive-Model': 'bundled',
    'TAKX-Reactive-Runtime-Build': runtimeBuild,
    'TAKX-Reactive-Package': `takxr.${id.replace(/[.-]/g, '_')}`,
    'TAKX-Reactive-JavaFX-Api': String(javafxApi),
  };
}

/**
 * A takx-reactive project whose `./gradlew` is a stub: it logs its arguments, prints to
 * stdout (which the CLI must keep off its own stdout), and copies `.fake/plugin.jar` to
 * `build/libs/<jar name>`.
 */
export function makeBuildableProject(opts: BuildableProjectOptions = {}): BuildableProject {
  const id = opts.pluginId ?? 'com.acme.map';
  const root = makeProject({ config: { pluginId: id }, files: { 'gradle.properties': `takxReactive.version=${opts.bridgeVersion ?? REPO_VERSION}\n` } });
  const fake = join(root, '.fake');
  mkdirSync(fake);
  const gradlew = join(root, 'gradlew');
  writeFileSync(
    gradlew,
    `#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
echo "gradlew $* TAKX_HOME=\${TAKX_HOME:-}" >> "$D/.fake/gradle.log"
echo "> Task :jar (fake gradle on stdout)"
code=$(cat "$D/.fake/exit")
[ "$code" = 0 ] || { echo "FAILURE: fake build failed" >&2; exit "$code"; }
for a in "$@"; do
  case "$a" in
    jar)
      mkdir -p "$D/build/libs"
      cp "$D/.fake/plugin.jar" "$D/build/libs/$(cat "$D/.fake/jar-name")"
      # What build's init script does with real Gradle: report the jar task's output.
      [ -z "\${TAKX_REACTIVE_JAR_REPORT:-}" ] || echo "$D/build/libs/$(cat "$D/.fake/jar-name")" > "$TAKX_REACTIVE_JAR_REPORT"
      ;;
  esac
done
`,
  );
  chmodSync(gradlew, 0o755);
  writeFileSync(join(fake, 'exit'), String(opts.gradleExit ?? 0));
  const setJar: BuildableProject['setJar'] = (entries, jarName, manifest) => {
    writeJar(join(fake, 'plugin.jar'), entries, manifest ?? opts.manifest ?? bundledManifest(id, 'release'));
    writeFileSync(join(fake, 'jar-name'), jarName ?? opts.jarName ?? `plugin.${id}-0.1.0.jar`);
  };
  setJar(opts.entries ?? pluginJarEntries());
  return {
    root,
    gradleCalls: () => (existsSync(join(fake, 'gradle.log')) ? readFileSync(join(fake, 'gradle.log'), 'utf-8').split('\n').filter(Boolean) : []),
    setJar,
  };
}
