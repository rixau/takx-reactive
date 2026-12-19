// `takx-reactive install-runtime` (#182; the JavaFX host since 0.3, #307), run as the built CLI against the fake TAKX
// install and a fake Maven Central (a file:// tree, or a loopback HTTP server where a test counts requests). Nothing here
// reaches repo1.maven.org. The pin tests use a second build of the CLI made with TAKX_REACTIVE_JAVAFX_HOST_SHA256 set,
// as the release pipeline builds it.
import { spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { type AddressInfo } from 'node:net';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';
import { pinLine, runInstallRuntime } from '../src/commands/install-runtime';
import { CliError } from '../src/lib/errors';
import { createLogger } from '../src/lib/log';
import { centralRepo, parseSha256File } from '../src/takx/download';
import { hostJarBytes, writeBridgePluginJar, writeBundledPluginJar, writeHostJar, writeLegacyPluginJar, writePluginJar, writeRuntimeJar } from './fixtures/runtimeJar';
import { CLI_DIR, cleanupAll, makeFakeTakx, runCli, runCliAsync, TEMP_ROOT, tempDir, type FakeTakx, waitFor } from './testkit';

/** The host version this CLI pins: javafx-host/version.txt. */
const V = readFileSync(join(CLI_DIR, '..', 'javafx-host', 'version.txt'), 'utf-8').trim();
const OTHER = '1.0.9';
const TARGET = `plugin.takx-reactive-javafx-${V}.jar`;
const sha = (b: Buffer) => createHash('sha256').update(b).digest('hex');

/** The host Central serves for V (bytes are deterministic: no timestamps in the fixture zips). API level 2. */
const GOOD = hostJarBytes({ version: V });
const GOOD_SHA = sha(GOOD);

let pinnedEntry: string;
let pinnedDir: string;

beforeAll(() => {
  // A release-style build: the pin is GOOD's sha256. Built into its own folder; dist/ is left alone.
  // Not tempDir(): cleanupAll runs after every test, and this build is shared by the file.
  pinnedDir = mkdtempSync(join(TEMP_ROOT, 'takx-cli-pinned-'));
  const r = spawnSync(process.execPath, [join(CLI_DIR, 'node_modules', 'tsup', 'dist', 'cli-default.js'), '--out-dir', pinnedDir, '--no-sourcemap'], {
    cwd: CLI_DIR,
    env: { ...process.env, TAKX_REACTIVE_RUNTIME_SHA256: '', TAKX_REACTIVE_JAVAFX_HOST_SHA256: GOOD_SHA.toUpperCase() },
    encoding: 'utf-8',
    timeout: 60_000,
  });
  if (r.status !== 0) throw new Error(`pinned build failed: ${r.stderr}${r.stdout}`);
  pinnedEntry = join(pinnedDir, 'index.cjs');
}, 90_000);

afterEach(cleanupAll);

/** A fake Maven Central tree: `<root>/dev/atakreactive/takx-javafx/<v>/takx-javafx-<v>.jar[.sha256]`. */
function fakeCentral(files: Record<string, { jar: Buffer; sha256?: string }>): string {
  const root = tempDir('takx-central-');
  for (const [v, f] of Object.entries(files)) {
    const d = join(root, 'dev', 'atakreactive', 'takx-javafx', v);
    mkdirSync(d, { recursive: true });
    writeFileSync(join(d, `takx-javafx-${v}.jar`), f.jar);
    if (f.sha256 !== undefined) writeFileSync(join(d, `takx-javafx-${v}.jar.sha256`), f.sha256);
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
  it('pin match: installs the host as plugin.takx-reactive-javafx-<v>.jar, the only host; older hosts and Maven-named jars go to one backup', () => {
    const t = makeFakeTakx();
    t.addHost({ version: '0.9.0' });
    writeHostJar(t.pluginsDir, { name: 'takx-javafx-0.9.0.jar', version: '0.9.0' }); // dropped in under its Maven name
    writeHostJar(t.pluginsDir, { name: 'takx-javafx-0.9.0-sources.jar' }); // not the host: stays
    writeRuntimeJar(t.pluginsDir, { version: '0.3.0', name: 'takx-runtime-0.3.0.jar', bundleJavafx: false }); // the library
    writeFileSync(join(t.pluginsDir, 'plugin.acme-1.0.0.jar'), 'other plugin');
    const repo = fakeCentral({ [V]: { jar: GOOD } });

    const r = runCli(['install-runtime', '--json'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status, r.stderr).toBe(0);
    expect(t.plugins()).toEqual(['plugin.acme-1.0.0.jar', TARGET, 'takx-javafx-0.9.0-sources.jar']);
    expect(readFileSync(join(t.pluginsDir, TARGET)).equals(GOOD)).toBe(true);
    expect(r.stderr).toContain(`sha256 ${GOOD_SHA} matches the pin in this CLI`);
    expect(r.stderr).toContain(`(JavaFX host ${V}, API level 2, OpenJFX 21.0.5)`);

    const json = JSON.parse(r.stdout);
    expect(json).toMatchObject({ version: V, apiLevel: 2, openjfx: '21.0.5', sha256: GOOD_SHA, verifiedAgainst: 'pin', installed: join(t.pluginsDir, TARGET), alreadyInstalled: false, legacyRuntimes: [], legacyPlugins: [], needNewerHost: [] });
    expect(json.url).toBe(`${pathToFileURL(repo).href}/dev/atakreactive/takx-javafx/${V}/takx-javafx-${V}.jar`);
    expect(json.moved.map((m: { name: string }) => m.name).sort()).toEqual(['plugin.takx-reactive-javafx-0.9.0.jar', 'takx-javafx-0.9.0.jar', 'takx-runtime-0.3.0.jar']);
    // Moved, not deleted, all into the one backup folder the output names, with the lines that put them back.
    expect(backupRoot(r.stderr)).toBe(json.backupDir);
    for (const m of json.moved) {
      expect(m.to).toBe(join(json.backupDir, m.name));
      expect(existsSync(m.to)).toBe(true);
    }
    expect(r.stderr).toContain('To go back, move the new host out of plugins/ and run:');
    expect(json.restore).toHaveLength(3);
    expect(json.restore[0]).toMatch(/^mv .+\/replaced\/.+ '?.+\/plugins\/'?$/);
    expect(r.stderr).toContain('TAKX was not running');
  });

  it('look-alike Maven-named jars without our classes (takx-javafx-<v>.jar, takx-runtime-<v>.jar) stay in plugins/ (#337)', () => {
    const t = makeFakeTakx();
    // Named like the host and the runtime on Maven Central, but neither holds their classes.
    writePluginJar(t.pluginsDir, 'takx-javafx-0.9.0.jar', ['com/acme/javafx/Thing.class']);
    writePluginJar(t.pluginsDir, 'takx-runtime-0.3.0.jar', ['com/acme/runtime/Thing.class']);
    writePluginJar(t.pluginsDir, 'takx-runtime-dev-0.3.0.jar', ['com/acme/runtime/Dev.class']);
    writeFileSync(join(t.pluginsDir, 'takx-javafx-1.0.0.jar'), 'not even a jar');
    const lookAlikes = snapshot(t);

    const r = runCli(['install-runtime', '--json'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status, r.stderr).toBe(0);
    const json = JSON.parse(r.stdout);
    expect(json.moved).toEqual([]);
    expect(json.backupDir).toBeNull();
    expect(r.stderr).toContain('nothing was moved');
    // Each stays put, byte for byte, beside the new host.
    const after = snapshot(t);
    expect(Object.keys(after).sort()).toEqual([...Object.keys(lookAlikes), TARGET].sort());
    for (const [n, h] of Object.entries(lookAlikes)) expect(after[n], n).toBe(h);
  });

  it('pin mismatch: refuses, and nothing in plugins/ changes (no partial file, no backup)', () => {
    const t = makeFakeTakx();
    t.addHost({ version: '0.9.0' });
    writeRuntimeJar(t.pluginsDir, { version: '0.2.0' });
    const before = snapshot(t);
    const evil = hostJarBytes({ version: V, openjfx: '21.0.6' }); // a host, but not the pinned bytes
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
      expect(hits).toEqual([`/dev/atakreactive/takx-javafx/${V}/takx-javafx-${V}.jar`]);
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
    expect(r.stderr).toContain(`isn't the sha256 this CLI pins for ${TARGET} (${GOOD_SHA})`);
    expect(t.plugins()).toEqual([]);
  });

  it("another --version: verified against Central's .sha256, and says so; without one it refuses", () => {
    const old = hostJarBytes({ version: OTHER });
    const t = makeFakeTakx();
    t.addHost({ version: V });
    let repo = fakeCentral({ [OTHER]: { jar: old, sha256: `${sha(old)}  takx-javafx-${OTHER}.jar\n` } });
    let r = runCli(['install-runtime', '--version', OTHER, '--json'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`pins only the JavaFX host ${V}: verifying takx-javafx-${OTHER}.jar against`);
    expect(r.stderr).toContain(`own takx-javafx-${OTHER}.jar.sha256`);
    expect(JSON.parse(r.stdout)).toMatchObject({ version: OTHER, verifiedAgainst: 'central', sha256: sha(old) });
    expect(t.plugins()).toEqual([`plugin.takx-reactive-javafx-${OTHER}.jar`]);

    // Central's .sha256 that doesn't match the jar: refused, nothing changed.
    repo = fakeCentral({ '1.0.8': { jar: old, sha256: 'b'.repeat(64) } });
    const before = snapshot(t);
    r = runCli(['install-runtime', '--version', '1.0.8', '--yes'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`takx-javafx-1.0.8.jar.sha256 is ${'b'.repeat(64)}`);
    expect(snapshot(t)).toEqual(before);

    // No .sha256: refused, unless --sha256.
    repo = fakeCentral({ '1.0.7': { jar: old } });
    r = runCli(['install-runtime', '--version', '1.0.7'], { takx: t, entry: pinnedEntry, env: central(repo) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('serves no takx-javafx-1.0.7.jar.sha256');
    expect(r.stderr).toContain('Pass --sha256 <hex>');
    expect(snapshot(t)).toEqual(before);
  });

  it('a version that is not on the server: says so, nothing changed', () => {
    const t = makeFakeTakx();
    const r = runCli(['install-runtime', '--sha256', GOOD_SHA], { takx: t, env: central(fakeCentral({})) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`takx-javafx-${V}.jar is not on`);
    expect(t.plugins()).toEqual([]);
  });

  it('a matching download that is not the host, or another version of it, is refused; nothing changed', () => {
    for (const [jar, why] of [
      [hostJarBytes({ version: '9.9.9' }), `is JavaFX host 9.9.9, not ${V}`],
      [hostJarBytes({ version: V, classes: false }), "isn't the takx-reactive JavaFX host (no host classes)"],
      [hostJarBytes({ version: V, apiLevel: null }), 'no TAKX-Reactive-JavaFX-Api-Level'],
      [Buffer.from('not a jar'), "isn't a readable jar"],
    ] as const) {
      const t = makeFakeTakx();
      const r = runCli(['install-runtime', '--sha256', sha(jar)], { takx: t, env: central(fakeCentral({ [V]: { jar } })) });
      expect(r.status).toBe(1);
      expect(r.stderr).toContain(why);
      expect(t.plugins()).toEqual([]);
    }
  });

  it('already the only host, same bytes, nothing to move aside: changes nothing', () => {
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

describe('install-runtime: a 0.1/0.2 runtime (no compatibility, #307)', () => {
  function takxWithLegacy(): FakeTakx {
    const t = makeFakeTakx();
    t.addRuntime('0.2.0');
    writeLegacyPluginJar(t.pluginsDir, 'plugin.old-1.0.0.jar', { bridge: '0.2.0' });
    writeBridgePluginJar(t.pluginsDir, 'plugin.older-1.0.0.jar', { buildInfo: '0.1.0' });
    writeBundledPluginJar(t.pluginsDir, 'plugin.new-1.0.0.jar');
    return t;
  }

  it('lists the plugins built for it ("rebuild these on 0.3") and asks; no terminal means no: nothing changed', () => {
    const t = takxWithLegacy();
    const before = snapshot(t);
    const r = runCli(['install-runtime'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('plugin.takx-reactive-runtime-0.2.0.jar is the takx-reactive 0.1/0.2 shared runtime');
    expect(r.stderr).toContain('TAKX would load two JavaFX');
    expect(r.stderr).toContain('Rebuild these plugins on takx-reactive 0.3');
    expect(r.stderr).toContain('plugin.old-1.0.0.jar (takx-reactive 0.2.0)');
    expect(r.stderr).toContain('plugin.older-1.0.0.jar (takx-reactive 0.1.0)');
    expect(r.stderr).not.toMatch(/^\s*plugin\.new-1\.0\.0\.jar/m);
    expect(r.stderr).toContain('Nothing was changed.');
    expect(r.stderr).toContain('pass --yes');
    expect(snapshot(t)).toEqual(before);
  });

  it('--yes moves it aside with the host install (restore commands printed) and reports the plugins', () => {
    const t = takxWithLegacy();
    writeRuntimeJar(t.pluginsDir, { name: 'plugin.takx-reactive-runtime-0.2.0-dev.jar', build: 'dev' });
    const r = runCli(['install-runtime', '--yes', '--json'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status, r.stderr).toBe(0);
    const json = JSON.parse(r.stdout);
    expect(json.legacyRuntimes).toEqual(['plugin.takx-reactive-runtime-0.2.0-dev.jar', 'plugin.takx-reactive-runtime-0.2.0.jar']);
    expect(json.legacyPlugins).toEqual([
      { file: join(t.pluginsDir, 'plugin.old-1.0.0.jar'), takxReactiveVersion: '0.2.0' },
      { file: join(t.pluginsDir, 'plugin.older-1.0.0.jar'), takxReactiveVersion: '0.1.0' },
    ]);
    expect(json.moved.map((m: { name: string }) => m.name).sort()).toEqual(json.legacyRuntimes);
    for (const m of json.moved) expect(existsSync(m.to)).toBe(true);
    expect(json.restore).toHaveLength(2);
    expect(r.stderr).toContain('To go back, move the new host out of plugins/ and run:');
    for (const l of json.restore) expect(r.stderr).toContain(l);
    expect(t.plugins()).toEqual(['plugin.new-1.0.0.jar', 'plugin.old-1.0.0.jar', 'plugin.older-1.0.0.jar', TARGET]);
  });

  it('the question names the plugins that stop loading; a yes goes on, a no stops', async () => {
    const t = takxWithLegacy();
    const questions: string[] = [];
    const log = { step() {}, done() {}, warn() {}, error() {}, detail() {}, info() {}, out() {} };
    const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
    const before = snapshot(t);
    await expect(runInstallRuntime({ env, log, pin: GOOD_SHA, pinnedVersion: V, confirm: async (q) => (questions.push(q), false) })).rejects.toThrow(/Not installed: plugin\.takx-reactive-runtime-0\.2\.0\.jar would have to move aside, and 2 plugins built for it would stop loading/);
    expect(questions[0]).toBe(`Those plugins stop loading until rebuilt on 0.3. Move plugin.takx-reactive-runtime-0.2.0.jar aside and install the JavaFX host ${V}?`);
    expect(snapshot(t)).toEqual(before);
    const r = await runInstallRuntime({ env, log, pin: GOOD_SHA, pinnedVersion: V, confirm: async () => true });
    expect(r.legacyPlugins).toHaveLength(2);
    expect(t.plugins()).not.toContain('plugin.takx-reactive-runtime-0.2.0.jar');
    expect(t.plugins()).toContain(TARGET);
  });

  it('a legacy runtime with no plugin built for it: still asked, and moved with --yes', () => {
    const t = makeFakeTakx();
    t.addRuntime('0.1.0');
    const env = central(fakeCentral({ [V]: { jar: GOOD } }));
    expect(runCli(['install-runtime'], { takx: t, entry: pinnedEntry, env }).status).toBe(1);
    const r = runCli(['install-runtime', '--yes'], { takx: t, entry: pinnedEntry, env });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('No installed plugin was built for it.');
    expect(t.plugins()).toEqual([TARGET]);
  });

  it('0.1/0.2 plugins and no old runtime: says they need rebuilding, asks nothing', () => {
    const t = makeFakeTakx();
    writeLegacyPluginJar(t.pluginsDir, 'plugin.old-1.0.0.jar');
    const r = runCli(['install-runtime'], { takx: t, entry: pinnedEntry, env: central(fakeCentral({ [V]: { jar: GOOD } })) });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain("This plugin was built on takx-reactive 0.1/0.2 and won't load on the JavaFX host; rebuild it on 0.3:");
    expect(t.plugins()).toEqual(['plugin.old-1.0.0.jar', TARGET]);
  });
});

describe('install-runtime: plugins that need a newer host', () => {
  it('an older host than an installed 0.3 plugin needs: lists it and asks; --yes installs and reports it', () => {
    const old = hostJarBytes({ version: OTHER, apiLevel: 1 });
    const t = makeFakeTakx();
    t.addHost({ version: V });
    writeBundledPluginJar(t.pluginsDir, 'plugin.needs2-1.0.0.jar', { javafxApi: 2 });
    writeBundledPluginJar(t.pluginsDir, 'plugin.needs1-1.0.0.jar', { javafxApi: 1 });
    const env = central(fakeCentral({ [OTHER]: { jar: old } }));
    const before = snapshot(t);
    let r = runCli(['install-runtime', '--version', OTHER, '--sha256', sha(old)], { takx: t, entry: pinnedEntry, env });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`JavaFX host ${OTHER} provides API level 1; this plugin needs more:`);
    expect(r.stderr).toContain('plugin.needs2-1.0.0.jar (needs API level 2)');
    expect(r.stderr).not.toContain('plugin.needs1-1.0.0.jar (needs');
    expect(r.stderr).toContain(`Not installed: host ${OTHER} (API level 1) is too old for 1 installed plugin`);
    expect(snapshot(t)).toEqual(before);
    r = runCli(['install-runtime', '--version', OTHER, '--sha256', sha(old), '--yes', '--json'], { takx: t, entry: pinnedEntry, env });
    expect(r.status, r.stderr).toBe(0);
    expect(JSON.parse(r.stdout).needNewerHost).toEqual([{ file: join(t.pluginsDir, 'plugin.needs2-1.0.0.jar'), needs: 2 }]);
  });
});

describe('install-runtime: TAKX running, sessions, Windows', () => {
  it('TAKX running: without --yes (no terminal) it is left alone; with --yes it is stopped, the host installed, TAKX started again', async () => {
    const t = makeFakeTakx();
    t.addHost({ version: '0.9.0' });
    const pid = await t.start();
    const env = central(fakeCentral({ [V]: { jar: GOOD } }));
    let r = runCli(['install-runtime'], { takx: t, entry: pinnedEntry, env });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/is running, and it wasn't stopped\. Nothing was changed\./);
    expect(t.jvmPids()).toEqual([pid]);
    expect(t.plugins()).toEqual(['plugin.takx-reactive-javafx-0.9.0.jar']);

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
      t.addHost({ version: '0.9.0' });
      t.addHost({ version: '0.9.1' });
      const lines: string[] = [];
      const sink = { write: (s: string) => (lines.push(s), true) };
      const log = createLogger(sink, sink, { NO_COLOR: '1' });
      const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
      return { t, log, env, lines };
    }

    it('the copy fails and moving the old hosts back fails too: TAKX is not started again, and the restore commands are printed', async () => {
      const { t, log, env, lines } = running();
      const pid = await t.start();
      // Moving out works; the copy fails; moving back into plugins/ fails.
      const moveFile = (from: string, to: string) => {
        if (to.startsWith(`${t.pluginsDir}/`)) throw enospc();
        renameSync(from, to);
      };
      let err: CliError | undefined;
      try {
        await runInstallRuntime({ env, log, pin: GOOD_SHA, pinnedVersion: V, yes: true, installFs: { moveFile, copyFile: () => { throw enospc(); } } });
      } catch (e) {
        err = e as CliError;
      }
      expect(err).toBeInstanceOf(CliError);
      expect(t.plugins()).toEqual([]); // no host, and no partial file
      expect(t.jvmPids()).toEqual([]); // stopped, and not started again
      expect(lines.join('')).toMatch(/Stopped TAKX[^]*TAKX was not started again: the failed install moved 2 jars out of .+ and couldn't put them back \(plugin\.takx-reactive-javafx-0\.9\.0\.jar, plugin\.takx-reactive-javafx-0\.9\.1\.jar\), so TAKX would run without the JavaFX host\./);
      expect(lines.join('')).not.toMatch(/Starting TAKX/);
      expect(err!.message).toMatch(/Can't copy .*ENOSPC.*moving 2 jars back into .* failed too/);
      const mv = err!.hint!.split('\n').slice(1).map((l) => l.trim());
      expect(mv).toHaveLength(2);
      for (const l of mv) expect(l).toMatch(new RegExp(`^mv \\S+/replaced/[^/]+/plugin\\.takx-reactive-javafx-\\S+\\.jar '${t.pluginsDir}/'$`));
      expect(pid).toBeGreaterThan(0);
    });

    it('a failed first install on a TAKX with no host: TAKX is started again, as it was running before', async () => {
      const t = makeFakeTakx();
      const lines: string[] = [];
      const sink = { write: (s: string) => (lines.push(s), true) };
      const log = createLogger(sink, sink, { NO_COLOR: '1' });
      const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
      const pid = await t.start();
      await expect(runInstallRuntime({ env, log, pin: GOOD_SHA, pinnedVersion: V, yes: true, installFs: { copyFile: () => { throw enospc(); } } })).rejects.toThrow(/Can't copy .*ENOSPC/);
      expect(t.plugins()).toEqual([]);
      await waitFor(() => t.jvmPids().length === 1, 5000, 'TAKX');
      expect(t.jvmPids()).not.toEqual([pid]);
      expect(lines.join('')).not.toContain('not started again');
    });

    it('a move that fails on the 2nd host: the 1st is moved back and TAKX is started again with it', async () => {
      const { t, log, env, lines } = running();
      const before = snapshot(t);
      await t.start();
      let n = 0;
      const moveFile = (from: string, to: string) => {
        if (!to.startsWith(`${t.pluginsDir}/`) && n++ === 1) throw enospc();
        renameSync(from, to);
      };
      await expect(runInstallRuntime({ env, log, pin: GOOD_SHA, pinnedVersion: V, yes: true, installFs: { moveFile } })).rejects.toThrow(/Can't move .*ENOSPC.*Nothing was installed: the 1 jar moved out of .* was moved back\./);
      expect(snapshot(t)).toEqual(before);
      await waitFor(() => t.jvmPids().length === 1, 5000, 'TAKX');
      expect(lines.join('')).toMatch(/Starting TAKX/);
    });

    it('only the 0.1/0.2 runtime fails to move back (the host did): TAKX is not started again, and the restore command is printed (#337)', async () => {
      const t = makeFakeTakx();
      t.addHost({ version: '0.9.0' });
      t.addRuntime('0.2.0');
      const lines: string[] = [];
      const sink = { write: (s: string) => (lines.push(s), true) };
      const log = createLogger(sink, sink, { NO_COLOR: '1' });
      const env = { ...process.env, ...central(fakeCentral({ [V]: { jar: GOOD } })), TAKX_HOME: t.home, XDG_STATE_HOME: tempDir('takx-state-'), TAKX_LOCK_FILE: join(t.home, '..', 'none.lock') };
      await t.start();
      // Moving out works; the copy fails; the host moves back, the runtime doesn't.
      const moveFile = (from: string, to: string) => {
        if (to.startsWith(`${t.pluginsDir}/`) && from.endsWith('/plugin.takx-reactive-runtime-0.2.0.jar')) throw enospc();
        renameSync(from, to);
      };
      let err: CliError | undefined;
      try {
        await runInstallRuntime({ env, log, pin: GOOD_SHA, pinnedVersion: V, yes: true, installFs: { moveFile, copyFile: () => { throw enospc(); } } });
      } catch (e) {
        err = e as CliError;
      }
      expect(err).toBeInstanceOf(CliError);
      // As many hosts as before, but the runtime is still out: TAKX would run without it.
      expect(t.plugins()).toEqual(['plugin.takx-reactive-javafx-0.9.0.jar']);
      expect(t.jvmPids()).toEqual([]); // stopped, and not started again
      const out = lines.join('');
      expect(out).toMatch(/Stopped TAKX[^]*TAKX was not started again: the failed install moved 1 jar out of .+ and couldn't put it back \(plugin\.takx-reactive-runtime-0\.2\.0\.jar\), so TAKX would run without it\./);
      expect(out).not.toMatch(/Starting TAKX/);
      expect(err!.message).toMatch(/Can't copy .*ENOSPC.*moving a jar back into .* failed too/);
      const mv = err!.hint!.split('\n').slice(1).map((l) => l.trim());
      expect(mv).toHaveLength(1);
      expect(mv[0]).toMatch(new RegExp(`^mv \\S+/replaced/[^/]+/plugin\\.takx-reactive-runtime-0\\.2\\.0\\.jar '${t.pluginsDir}/'$`));
      // The printed command puts the runtime back.
      expect(spawnSync('sh', ['-c', mv[0]!]).status).toBe(0);
      expect(t.plugins()).toEqual(['plugin.takx-reactive-javafx-0.9.0.jar', 'plugin.takx-reactive-runtime-0.2.0.jar']);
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
    t.addHost({ version: '0.9.0' });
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
      expect(t.plugins()).toEqual(['plugin.takx-reactive-javafx-0.9.0.jar']);
    } finally {
      holder.kill('SIGKILL');
    }
  });

  it('Windows: refuses with the manual steps, before anything', async () => {
    const log = { step() {}, done() {}, warn() {}, error() {}, detail() {}, info() {}, out() {} };
    const err = await runInstallRuntime({ log, platform: 'win32', pin: GOOD_SHA }).catch((e) => e);
    expect(err).toBeInstanceOf(CliError);
    expect(err.message).toContain("install-runtime isn't supported on Windows");
    expect(err.hint).toContain('plugin.takx-reactive-javafx-<v>.jar');
    expect(err.hint).toContain('move every other');
    expect(err.hint).toContain('plugin.takx-reactive-runtime-*.jar (takx-reactive 0.1/0.2)');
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
    expect(parseSha256File(`${'b'.repeat(64)}  takx-javafx-1.0.0.jar\n`)).toBe('b'.repeat(64));
    expect(parseSha256File('<html>404</html>')).toBeNull();
    expect(parseSha256File('c'.repeat(65))).toBeNull();
  });

  it('the pinned build prints its pin in the help (what check-release.sh cli-pin reads); a dev build says it has none', () => {
    expect(runCli(['install-runtime', '--help'], { entry: pinnedEntry }).stdout).toContain(`This CLI pins plugin.takx-reactive-javafx-${V}.jar to sha256 ${GOOD_SHA}.`);
    expect(runCli(['install-runtime', '--help']).stdout).toContain(`This CLI pins no sha256 (a development build): pass --sha256 for the JavaFX host ${V}.`);
    expect(pinLine('2.0.0', 'c'.repeat(64))).toBe(`This CLI pins plugin.takx-reactive-javafx-2.0.0.jar to sha256 ${'c'.repeat(64)}.`);
  });

  it('a malformed TAKX_REACTIVE_JAVAFX_HOST_SHA256, or the 0.2 TAKX_REACTIVE_RUNTIME_SHA256, fails the build', () => {
    for (const [env, want] of [
      [{ TAKX_REACTIVE_JAVAFX_HOST_SHA256: 'not-a-sha' }, 'TAKX_REACTIVE_JAVAFX_HOST_SHA256 must be 64 hex digits'],
      [{ TAKX_REACTIVE_RUNTIME_SHA256: GOOD_SHA }, 'TAKX_REACTIVE_RUNTIME_SHA256 is set, but since 0.3 install-runtime installs the JavaFX host'],
    ] as const) {
      const out = tempDir('takx-cli-badpin-');
      const r = spawnSync(process.execPath, [join(CLI_DIR, 'node_modules', 'tsup', 'dist', 'cli-default.js'), '--out-dir', out, '--no-sourcemap'], {
        cwd: CLI_DIR,
        env: Object.assign({}, process.env, { TAKX_REACTIVE_JAVAFX_HOST_SHA256: '', TAKX_REACTIVE_RUNTIME_SHA256: '' }, env),
        encoding: 'utf-8',
        timeout: 60_000,
      });
      expect(r.status).not.toBe(0);
      expect(`${r.stderr}${r.stdout}`).toContain(want);
      expect(existsSync(join(out, 'index.cjs'))).toBe(false);
    }
  }, 150_000);
});

/** A loopback fake Central that records the paths it was asked for. */
async function serve(files: Record<string, { jar: Buffer; sha256?: string }>, hits: string[]): Promise<{ url: string; close(): void }> {
  const server: Server = createServer((req, res) => {
    hits.push(req.url ?? '');
    for (const [v, f] of Object.entries(files)) {
      const base = `/dev/atakreactive/takx-javafx/${v}/takx-javafx-${v}.jar`;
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
