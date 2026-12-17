// `takx-reactive install-runtime` (#182), run as the built CLI against the fake TAKX install and a fake Maven Central
// (a file:// tree, or a loopback HTTP server where a test counts requests). Nothing here reaches repo1.maven.org.
// The pin tests use a second build of the CLI made with TAKX_REACTIVE_RUNTIME_SHA256 set, as publish.yml builds it.
import { spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { type AddressInfo } from 'node:net';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';
import { runInstallRuntime } from '../src/commands/install-runtime';
import { CliError } from '../src/lib/errors';
import { createLogger } from '../src/lib/log';
import { centralRepo, parseSha256File } from '../src/takx/download';
import { runtimeJarBytes, writeBridgePluginJar, writeRuntimeJar } from './fixtures/runtimeJar';
import { CLI_DIR, cleanupAll, makeFakeTakx, REPO_VERSION, runCli, runCliAsync, TEMP_ROOT, tempDir, type FakeTakx, waitFor } from './testkit';

const V = REPO_VERSION;
const OTHER = '0.1.1';
const TARGET = `plugin.takx-reactive-runtime-${V}.jar`;
const sha = (b: Buffer) => createHash('sha256').update(b).digest('hex');

/** The runtime Central serves for V (bytes are deterministic: no timestamps in the fixture zips). */
const GOOD = runtimeJarBytes({ version: V });
const GOOD_SHA = sha(GOOD);

let pinnedEntry: string;
let pinnedDir: string;

beforeAll(() => {
  // A release-style build: the pin is GOOD's sha256. Built into its own folder; dist/ is left alone.
  // Not tempDir(): cleanupAll runs after every test, and this build is shared by the file.
  pinnedDir = mkdtempSync(join(TEMP_ROOT, 'takx-cli-pinned-'));
  const r = spawnSync(process.execPath, [join(CLI_DIR, 'node_modules', 'tsup', 'dist', 'cli-default.js'), '--out-dir', pinnedDir, '--no-sourcemap'], {
    cwd: CLI_DIR,
    env: { ...process.env, TAKX_REACTIVE_RUNTIME_SHA256: GOOD_SHA.toUpperCase() },
    encoding: 'utf-8',
    timeout: 60_000,
  });
  if (r.status !== 0) throw new Error(`pinned build failed: ${r.stderr}${r.stdout}`);
  pinnedEntry = join(pinnedDir, 'index.cjs');
}, 90_000);

afterEach(cleanupAll);

/** A fake Maven Central tree: `<root>/dev/atakreactive/takx-runtime/<v>/takx-runtime-<v>.jar[.sha256]`. */
function fakeCentral(files: Record<string, { jar: Buffer; sha256?: string }>): string {
  const root = tempDir('takx-central-');
  for (const [v, f] of Object.entries(files)) {
    const d = join(root, 'dev', 'atakreactive', 'takx-runtime', v);
    mkdirSync(d, { recursive: true });
    writeFileSync(join(d, `takx-runtime-${v}.jar`), f.jar);
    if (f.sha256 !== undefined) writeFileSync(join(d, `takx-runtime-${v}.jar.sha256`), f.sha256);
  }
  return root;
}

const central = (root: string) => ({ TAKX_REACTIVE_CENTRAL_URL: pathToFileURL(root).href });

/** Every file in plugins/ with its sha256, to prove nothing changed. */
function snapshot(t: FakeTakx): Record<string, string> {
  return Object.fromEntries(readdirSync(t.pluginsDir).map((n) => [n, sha(readFileSync(join(t.pluginsDir, n)))]));
}

function backupRoot(stderr: string): string | null {
  return /to (\S+\/replaced\/[^/:\s]+):/.exec(stderr)?.[1] ?? null;
}

describe('install-runtime: verifying the download', () => {
  it('pin match: installs the runtime as plugin.takx-reactive-runtime-<v>.jar, the only runtime; old and Maven-named runtimes go to one backup', () => {
    const t = makeFakeTakx();
    t.addRuntime('0.1.0');
    writeRuntimeJar(t.pluginsDir, { version: '0.1.0', name: 'takx-runtime-0.1.0.jar' }); // dropped in under its Maven name
    writeRuntimeJar(t.pluginsDir, { version: '0.1.0', name: 'takx-runtime-dev-0.1.0.jar', build: 'dev' });
    writeRuntimeJar(t.pluginsDir, { version: '0.1.0', name: 'takx-runtime-0.1.0-sources.jar' }); // not a runtime: stays
    writeFileSync(join(t.pluginsDir, 'plugin.acme-1.0.0.jar'), 'other plugin');
    const repo = fakeCentral({ [V]: { jar: GOOD } });

    const r = runCli(['install-runtime', '--json'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status, r.stderr).toBe(0);
    expect(t.plugins()).toEqual(['plugin.acme-1.0.0.jar', TARGET, 'takx-runtime-0.1.0-sources.jar']);
    expect(readFileSync(join(t.pluginsDir, TARGET)).equals(GOOD)).toBe(true);
    expect(r.stderr).toContain(`sha256 ${GOOD_SHA} matches the pin in this CLI`);

    const json = JSON.parse(r.stdout);
    expect(json).toMatchObject({ version: V, sha256: GOOD_SHA, verifiedAgainst: 'pin', installed: join(t.pluginsDir, TARGET), alreadyInstalled: false, incompatiblePlugins: [] });
    expect(json.url).toBe(`${pathToFileURL(repo).href}/dev/atakreactive/takx-runtime/${V}/takx-runtime-${V}.jar`);
    expect(json.moved.map((m: { name: string }) => m.name).sort()).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar', 'takx-runtime-0.1.0.jar', 'takx-runtime-dev-0.1.0.jar']);
    // Moved, not deleted, all into the one backup folder the output names, with the lines that put them back.
    expect(backupRoot(r.stderr)).toBe(json.backupDir);
    for (const m of json.moved) {
      expect(m.to).toBe(join(json.backupDir, m.name));
      expect(existsSync(m.to)).toBe(true);
    }
    expect(r.stderr).toContain('To go back, move the new runtime out of plugins/ and run:');
    expect(json.restore).toHaveLength(3);
    expect(json.restore[0]).toMatch(/^mv .+\/replaced\/.+ '?.+\/plugins\/'?$/);
    expect(r.stderr).toContain('TAKX was not running');
  });

  it('pin mismatch: refuses, and nothing in plugins/ changes (no partial file, no backup)', () => {
    const t = makeFakeTakx();
    t.addRuntime('0.1.0');
    writeRuntimeJar(t.pluginsDir, { version: '0.1.0', name: 'takx-runtime-0.1.0.jar' });
    const before = snapshot(t);
    const evil = runtimeJarBytes({ version: V, buildInfoVersion: 'x' }); // a runtime, but not the pinned bytes
    const repo = fakeCentral({ [V]: { jar: evil, sha256: sha(evil) } }); // even a matching .sha256 beside it doesn't count

    const r = runCli(['install-runtime', '--yes'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`The download's sha256 is ${sha(evil)}, but the sha256 pinned in this CLI is ${GOOD_SHA}`);
    expect(r.stderr).toContain('nothing in');
    expect(snapshot(t)).toEqual(before);
    expect(r.stderr).not.toContain('replaced/');
  });

  it('no pin (a dev build): refuses before downloading anything; --sha256 makes it install', async () => {
    const t = makeFakeTakx();
    const hits: string[] = [];
    const server = await serve({ [V]: { jar: GOOD } }, hits);
    try {
      const env = { TAKX_REACTIVE_CENTRAL_URL: server.url };
      let r = await runCliAsync(['install-runtime', '--yes'], { takx: t, env });
      expect(r.status).toBe(1);
      expect(r.stderr).toContain('was built without a pinned sha256');
      expect(r.stderr).toContain('--sha256 <hex>');
      expect(hits).toEqual([]);
      expect(t.plugins()).toEqual([]);

      r = await runCliAsync(['install-runtime', '--sha256', GOOD_SHA, '--json'], { takx: t, env });
      expect(r.status, r.stderr).toBe(0);
      expect(JSON.parse(r.stdout)).toMatchObject({ verifiedAgainst: 'flag', sha256: GOOD_SHA, moved: [], backupDir: null });
      expect(hits).toEqual([`/dev/atakreactive/takx-runtime/${V}/takx-runtime-${V}.jar`]);
      expect(t.plugins()).toEqual([TARGET]);
    } finally {
      server.close();
    }
  });

  it('--sha256 that disagrees with the pin: refused, nothing downloaded', () => {
    const t = makeFakeTakx();
    const repo = fakeCentral({ [V]: { jar: GOOD } });
    const r = runCli(['install-runtime', '--sha256', 'a'.repeat(64)], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`isn't the sha256 this CLI pins for takx-runtime-${V}.jar (${GOOD_SHA})`);
    expect(t.plugins()).toEqual([]);
  });

  it("another --version: verified against Central's .sha256, and says so; without one it refuses", () => {
    const old = runtimeJarBytes({ version: OTHER });
    const t = makeFakeTakx();
    t.addRuntime(V);
    let repo = fakeCentral({ [OTHER]: { jar: old, sha256: `${sha(old)}  takx-runtime-${OTHER}.jar\n` } });
    let r = runCli(['install-runtime', '--version', OTHER, '--json'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`pins only runtime ${V}: verifying takx-runtime-${OTHER}.jar against`);
    expect(r.stderr).toContain(`own takx-runtime-${OTHER}.jar.sha256`);
    expect(JSON.parse(r.stdout)).toMatchObject({ version: OTHER, verifiedAgainst: 'central', sha256: sha(old) });
    expect(t.plugins()).toEqual([`plugin.takx-reactive-runtime-${OTHER}.jar`]);

    // Central's .sha256 that doesn't match the jar: refused, nothing changed.
    repo = fakeCentral({ '0.1.2': { jar: old, sha256: 'b'.repeat(64) } });
    const before = snapshot(t);
    r = runCli(['install-runtime', '--version', '0.1.2', '--yes'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`takx-runtime-0.1.2.jar.sha256 is ${'b'.repeat(64)}`);
    expect(snapshot(t)).toEqual(before);

    // No .sha256 (every version before 0.2.0): refused, unless --sha256.
    repo = fakeCentral({ '0.1.0': { jar: old } });
    r = runCli(['install-runtime', '--version', '0.1.0'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('serves no takx-runtime-0.1.0.jar.sha256');
    expect(r.stderr).toContain('Pass --sha256 <hex>');
    expect(snapshot(t)).toEqual(before);
  });

  it('a version that is not on the server: says so, nothing changed', () => {
    const t = makeFakeTakx();
    const r = runCli(['install-runtime', '--sha256', GOOD_SHA], { takx: t, env: central(fakeCentral({})) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`takx-runtime-${V}.jar is not on`);
    expect(t.plugins()).toEqual([]);
  });

  it('a matching download that is not the runtime (or another version of it) is refused', () => {
    const t = makeFakeTakx();
    const wrongVersion = runtimeJarBytes({ version: '9.9.9' });
    const r = runCli(['install-runtime', '--sha256', sha(wrongVersion)], { takx: t, env: central(fakeCentral({ [V]: { jar: wrongVersion } })) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`is runtime 9.9.9, not ${V}`);
    expect(t.plugins()).toEqual([]);
  });

  it('already the only runtime, same bytes: changes nothing', () => {
    const t = makeFakeTakx({ plugins: { [TARGET]: GOOD.toString('latin1') } });
    writeFileSync(join(t.pluginsDir, TARGET), GOOD);
    const r = runCli(['install-runtime', '--json'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('is already installed (same sha256)');
    expect(JSON.parse(r.stdout)).toMatchObject({ alreadyInstalled: true, moved: [] });
    expect(t.plugins()).toEqual([TARGET]);
  });

  it('bad --version and --sha256 values are usage errors', () => {
    for (const args of [['--version', '../../x'], ['--version', '0.2'], ['--sha256', 'abc']]) {
      const r = runCli(['install-runtime', ...args]);
      expect(r.status, args.join(' ')).toBe(1);
      expect(r.stderr).toMatch(/Invalid --(version|sha256)/);
    }
  });
});

describe('install-runtime: plugins the new runtime refuses', () => {
  function takxWithOldPlugins(): FakeTakx {
    const t = makeFakeTakx();
    t.addRuntime('0.1.0');
    writeBridgePluginJar(t.pluginsDir, 'plugin.old-1.0.0.jar', { manifestVersion: '0.1.3' });
    writeBridgePluginJar(t.pluginsDir, 'plugin.fine-1.0.0.jar', { manifestVersion: V });
    return t;
  }

  it('lists them and asks; no terminal means no: nothing changed', () => {
    const t = takxWithOldPlugins();
    const before = snapshot(t);
    const r = runCli(['install-runtime'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/1 installed plugin bundles a bridge that runtime \S+ refuses/);
    expect(r.stderr).toContain('plugin.old-1.0.0.jar (bridge 0.1.3)');
    expect(r.stderr).not.toContain('plugin.fine-1.0.0.jar');
    expect(r.stderr).toContain('Nothing was changed.');
    expect(r.stderr).toContain('pass --yes');
    expect(snapshot(t)).toEqual(before);
  });

  it('--yes installs and reports them', () => {
    const t = takxWithOldPlugins();
    const r = runCli(['install-runtime', '--yes', '--json'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status, r.stderr).toBe(0);
    expect(JSON.parse(r.stdout).incompatiblePlugins).toEqual([
      { file: join(t.pluginsDir, 'plugin.old-1.0.0.jar'), bridge: '0.1.3', problem: expect.stringContaining('0.1.3') },
    ]);
    expect(t.plugins()).toEqual(['plugin.fine-1.0.0.jar', 'plugin.old-1.0.0.jar', TARGET]);
  });

  it('the question says the plugins show the version error page until rebuilt; a yes goes on, a no stops', async () => {
    const t = takxWithOldPlugins();
    const questions: string[] = [];
    const log = { step() {}, done() {}, warn() {}, error() {}, detail() {}, info() {}, out() {} };
    const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
    const before = snapshot(t);
    await expect(runInstallRuntime({ env, log, pin: GOOD_SHA, confirm: async (q) => (questions.push(q), false) })).rejects.toThrow(/Not installed: 1 plugin would stop working/);
    expect(questions[0]).toMatch(/will show the takx-reactive version error page instead of its panel until rebuilt against takx-reactive \d+\.\d+\.x/);
    expect(snapshot(t)).toEqual(before);
    const r = await runInstallRuntime({ env, log, pin: GOOD_SHA, confirm: async () => true });
    expect(r.incompatiblePlugins).toHaveLength(1);
    expect(t.plugins()).toContain(TARGET);
  });
});

describe('install-runtime: TAKX running, sessions, Windows', () => {
  it('TAKX running: without --yes (no terminal) it is left alone; with --yes it is stopped, the runtime installed, TAKX started again', async () => {
    const t = makeFakeTakx();
    t.addRuntime('0.1.0');
    const pid = await t.start();
    const env = central(fakeCentral({ [V]: { jar: GOOD } }));
    let r = runCli(['install-runtime'], { takx: t, entry: pinnedEntry, env });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/is running, and it wasn't stopped\. Nothing was changed\./);
    expect(t.jvmPids()).toEqual([pid]);
    expect(t.plugins()).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar']);

    r = runCli(['install-runtime', '--yes', '--json'], { takx: t, entry: pinnedEntry, env });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toMatch(/Stopping TAKX[^]*Stopped TAKX[^]*Installed [^]*Starting TAKX[^]*TAKX is running/);
    const json = JSON.parse(r.stdout);
    expect(json.takx.stopped).toEqual([pid]);
    expect(t.jvmPids()).toEqual([json.takx.started]);
    expect(t.plugins()).toEqual([TARGET]);
  });

  describe('a move or the copy that fails part-way (#201)', () => {
    const enospc = () => Object.assign(new Error('ENOSPC: no space left on device'), { code: 'ENOSPC' });
    function running() {
      const t = makeFakeTakx();
      t.addRuntime('0.1.0');
      t.addRuntime('0.1.1', { build: 'dev' });
      const lines: string[] = [];
      const sink = { write: (s: string) => (lines.push(s), true) };
      const log = createLogger(sink, sink, { NO_COLOR: '1' });
      const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
      return { t, log, env, lines };
    }

    it('the copy fails and moving the old runtimes back fails too: TAKX is not started again, and the restore commands are printed', async () => {
      const { t, log, env, lines } = running();
      const pid = await t.start();
      // Moving out works; the copy fails; moving back into plugins/ fails.
      const moveFile = (from: string, to: string) => {
        if (to.startsWith(`${t.pluginsDir}/`)) throw enospc();
        renameSync(from, to);
      };
      let err: CliError | undefined;
      try {
        await runInstallRuntime({ env, log, pin: GOOD_SHA, yes: true, installFs: { moveFile, copyFile: () => { throw enospc(); } } });
      } catch (e) {
        err = e as CliError;
      }
      expect(err).toBeInstanceOf(CliError);
      expect(t.plugins()).toEqual([]); // no runtime, and no partial file
      expect(t.jvmPids()).toEqual([]); // stopped, and not started again
      expect(lines.join('')).toMatch(/Stopped TAKX[^]*TAKX was not started again: the failed install moved 2 runtime jars out of .+ and couldn't put them back, so TAKX would run without the runtime\./);
      expect(lines.join('')).not.toMatch(/Starting TAKX/);
      expect(err!.message).toMatch(/Can't copy .*ENOSPC.*moving 2 jars back into .* failed too/);
      const mv = err!.hint!.split('\n').slice(1).map((l) => l.trim());
      expect(mv).toHaveLength(2);
      for (const l of mv) expect(l).toMatch(new RegExp(`^mv \\S+/replaced/[^/]+/plugin\\.takx-reactive-runtime-\\S+\\.jar '${t.pluginsDir}/'$`));
      expect(pid).toBeGreaterThan(0);
    });

    it('a failed first install on a TAKX with no runtime: TAKX is started again, as it was running before', async () => {
      const t = makeFakeTakx();
      const lines: string[] = [];
      const sink = { write: (s: string) => (lines.push(s), true) };
      const log = createLogger(sink, sink, { NO_COLOR: '1' });
      const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
      const pid = await t.start();
      await expect(runInstallRuntime({ env, log, pin: GOOD_SHA, yes: true, installFs: { copyFile: () => { throw enospc(); } } })).rejects.toThrow(/Can't copy .*ENOSPC/);
      expect(t.plugins()).toEqual([]);
      await waitFor(() => t.jvmPids().length === 1, 5000, 'TAKX');
      expect(t.jvmPids()).not.toEqual([pid]);
      expect(lines.join('')).not.toContain('not started again');
    });

    it('a move that fails on the 2nd runtime: the 1st is moved back and TAKX is started again with it', async () => {
      const { t, log, env, lines } = running();
      const before = snapshot(t);
      await t.start();
      let n = 0;
      const moveFile = (from: string, to: string) => {
        if (!to.startsWith(`${t.pluginsDir}/`) && n++ === 1) throw enospc();
        renameSync(from, to);
      };
      await expect(runInstallRuntime({ env, log, pin: GOOD_SHA, yes: true, installFs: { moveFile } })).rejects.toThrow(/Can't move .*ENOSPC.*Nothing was installed: the 1 jar moved out of .* was moved back\./);
      expect(snapshot(t)).toEqual(before);
      await waitFor(() => t.jvmPids().length === 1, 5000, 'TAKX');
      expect(lines.join('')).toMatch(/Starting TAKX/);
    });
  });

  it('--start starts a TAKX that was not running', async () => {
    const t = makeFakeTakx();
    const r = runCli(['install-runtime', '--start'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status, r.stderr).toBe(0);
    await waitFor(() => t.jvmPids().length === 1, 5000, 'TAKX');
  });

  it('a takx-session.sh session holding the lock: refused before downloading, nothing changed', async () => {
    const t = makeFakeTakx();
    t.addRuntime('0.1.0');
    const lock = join(t.home, '..', 'session.lock');
    writeFileSync(lock, '');
    const holder = spawn('flock', ['-o', lock, 'sleep', '30'], { stdio: 'ignore' });
    try {
      await waitFor(() => spawnSync('flock', ['-n', '-E', '75', lock, 'true']).status === 75, 5000, 'the lock');
      const r = runCli(['install-runtime', '--yes'], { takx: t, entry: pinnedEntry, env: { ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_LOCK_FILE: lock } });
      expect(r.status).toBe(1);
      expect(r.stderr).toContain('session holds the TAKX lock');
      expect(r.stderr).toContain('Nothing was downloaded or installed.');
      expect(r.stderr).not.toContain('Downloading');
      expect(t.plugins()).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar']);
    } finally {
      holder.kill('SIGKILL');
    }
  });

  it('Windows: refuses with the manual steps, before anything', async () => {
    const log = { step() {}, done() {}, warn() {}, error() {}, detail() {}, info() {}, out() {} };
    const err = await runInstallRuntime({ log, platform: 'win32', pin: GOOD_SHA }).catch((e) => e);
    expect(err).toBeInstanceOf(CliError);
    expect(err.message).toContain("install-runtime isn't supported on Windows");
    expect(err.hint).toContain('plugin.takx-reactive-runtime-<v>.jar');
    expect(err.hint).toContain('move every other');
  });
});

describe('install-runtime: the repository URL and checksum files', () => {
  it('Maven Central by default; https, file and loopback http only', () => {
    expect(centralRepo({})).toEqual({ url: 'https://repo1.maven.org/maven2', overridden: false });
    expect(centralRepo({ TAKX_REACTIVE_CENTRAL_URL: 'http://127.0.0.1:9/m2/' }).url).toBe('http://127.0.0.1:9/m2');
    expect(centralRepo({ TAKX_REACTIVE_CENTRAL_URL: 'file:///tmp/x' }).overridden).toBe(true);
    for (const bad of ['http://example.com/m2', 'ftp://x/y', 'not a url']) {
      expect(() => centralRepo({ TAKX_REACTIVE_CENTRAL_URL: bad }), bad).toThrow(CliError);
    }
  });

  it('reads a .sha256 with or without a file name', () => {
    expect(parseSha256File(`${'A'.repeat(64)}\n`)).toBe('a'.repeat(64));
    expect(parseSha256File(`${'b'.repeat(64)}  takx-runtime-0.2.0.jar\n`)).toBe('b'.repeat(64));
    expect(parseSha256File('<html>404</html>')).toBeNull();
    expect(parseSha256File('c'.repeat(65))).toBeNull();
  });

  it('the pinned build prints its pin in the help (what check-release.sh cli-pin reads); a dev build says it has none', () => {
    expect(runCli(['install-runtime', '--help'], { entry: pinnedEntry }).stdout).toContain(`This CLI pins takx-runtime-${V}.jar to sha256 ${GOOD_SHA}.`);
    expect(runCli(['install-runtime', '--help']).stdout).toContain('This CLI pins no sha256 (a development build)');
  });

  it('a malformed TAKX_REACTIVE_RUNTIME_SHA256 fails the build', () => {
    const out = tempDir('takx-cli-badpin-');
    const r = spawnSync(process.execPath, [join(CLI_DIR, 'node_modules', 'tsup', 'dist', 'cli-default.js'), '--out-dir', out, '--no-sourcemap'], {
      cwd: CLI_DIR,
      env: { ...process.env, TAKX_REACTIVE_RUNTIME_SHA256: 'not-a-sha' },
      encoding: 'utf-8',
      timeout: 60_000,
    });
    expect(r.status).not.toBe(0);
    expect(`${r.stderr}${r.stdout}`).toContain('TAKX_REACTIVE_RUNTIME_SHA256 must be 64 hex digits');
    expect(existsSync(join(out, 'index.cjs'))).toBe(false);
  }, 90_000);
});

/** A loopback fake Central that records the paths it was asked for. */
async function serve(files: Record<string, { jar: Buffer; sha256?: string }>, hits: string[]): Promise<{ url: string; close(): void }> {
  const server: Server = createServer((req, res) => {
    hits.push(req.url ?? '');
    for (const [v, f] of Object.entries(files)) {
      const base = `/dev/atakreactive/takx-runtime/${v}/takx-runtime-${v}.jar`;
      if (req.url === base) return void res.end(f.jar);
      if (req.url === `${base}.sha256` && f.sha256 !== undefined) return void res.end(f.sha256);
    }
    res.statusCode = 404;
    res.end('not found');
  });
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r));
  return { url: `http://127.0.0.1:${(server.address() as AddressInfo).port}`, close: () => server.close() };
}

afterAll(() => {
  cleanupAll();
  rmSync(pinnedDir, { recursive: true, force: true });
});
