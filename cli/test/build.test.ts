// `takx-reactive build` and `build --install`, run as the built CLI against a project whose ./gradlew is a stub
// (makeBuildableProject) and the fake TAKX install. Real Gradle on a real scaffold: cli/test/scaffold-build.sh.
import { spawn, spawnSync } from 'node:child_process';
import { chmodSync, existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import {
  APP_PLUGIN_CLASS,
  bundledManifest,
  cleanupAll,
  makeBuildableProject,
  makeFakeTakx,
  makeProject,
  pluginJarEntries,
  runCli,
  type FakeTakx,
  waitFor,
} from './testkit';

afterEach(cleanupAll);

const JAR = 'plugin.com.acme.map-0.1.0.jar';

/**
 * Per-test limit for this file (#257). A case spawns the built CLI 1-6 times, and each CLI spawns the stub gradlew
 * and, with --install, flock and the fake TAKX: 0.25-1 s locally, several times that on a loaded CI runner, where
 * vitest's 5 s default failed a case once. A hang is not left to this limit: every CLI run has its own
 * (runCli's 30 s), as do the CLI's waits on TAKX (TAKX_REACTIVE_STOP_TIMEOUT / START_TIMEOUT). 20 s is what
 * cli-windows gives the in-process tests (#175).
 */
const SPAWN_TEST_TIMEOUT_MS = 20_000;

/** A fake TAKX with the JavaFX host installed (what `build --install` needs since 0.3, #307). */
function takxWithRuntime(plugins: Record<string, string> = {}): FakeTakx {
  const t = makeFakeTakx({ plugins });
  t.addHost();
  return t;
}
const HOST = 'plugin.takx-reactive-javafx-1.0.0.jar';

/** HOME/XDG_STATE_HOME of a run, from the backup message. */
function backupDirs(stderr: string): string[] {
  return [...stderr.matchAll(/-> (\S.*\/replaced\/[^/]+)\//g)].map((m) => m[1]!);
}

describe('build', { timeout: SPAWN_TEST_TIMEOUT_MS }, () => {
  it('outside a project: says how to make one', () => {
    const r = runCli(['build']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('Not in a takx-reactive project');
  });

  it('runs ./gradlew jar, checks the jar, prints its path (only) on stdout and its size on stderr', () => {
    const p = makeBuildableProject();
    const r = runCli(['build'], { cwd: join(p.root) });
    expect(r.status, r.stderr).toBe(0);
    expect(p.gradleCalls()).toEqual([expect.stringMatching(/^gradlew jar --init-script \S+\/report-jar\.gradle TAKX_HOME=/)]);
    expect(r.stdout).toBe(`${join(p.root, 'build', 'libs', JAR)}\n`);
    expect(r.stderr).toContain('fake gradle on stdout'); // Gradle's stdout goes to stderr
    expect(r.stderr).toMatch(new RegExp(`Built build/libs/${JAR.replace(/\./g, '\\.')} \\(\\d+ KB, 7 files, 2 under web/; plugin com\\.acme\\.map\\.MapPlugin\\)`));
  });

  it('works from a subdirectory of the project', () => {
    const p = makeBuildableProject({ pluginId: 'acme' });
    writeFileSync(join(p.root, 'x'), '');
    const r = runCli(['build'], { cwd: join(p.root, '.fake') });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stdout.trim()).toBe(join(p.root, 'build', 'libs', 'plugin.acme-0.1.0.jar'));
  });

  it('a Gradle failure fails the command', () => {
    const p = makeBuildableProject({ gradleExit: 3 });
    const r = runCli(['build'], { cwd: p.root });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('FAILURE: fake build failed');
    expect(r.stderr).toContain('The Gradle build failed (exit 3)');
    expect(r.stdout).toBe('');
  });

  it('no Gradle wrapper: says so', () => {
    const root = makeProject();
    const r = runCli(['build'], { cwd: root });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/No Gradle wrapper .*gradlew/);
  });

  it("reports the jar Gradle produced, not the newest one in build/libs", () => {
    const p = makeBuildableProject();
    p.setJar(pluginJarEntries(), 'plugin.com.acme.map-0.2.0.jar');
    expect(runCli(['build'], { cwd: p.root }).status).toBe(0);
    p.setJar(pluginJarEntries(), JAR); // back to 0.1.0: the 0.2.0 jar lingers, newer than nothing Gradle wrote
    writeFileSync(join(p.root, 'build', 'libs', 'plugin.com.acme.map-extra-9.9.9.jar'), 'other');
    const r = runCli(['build'], { cwd: p.root });
    expect(r.stdout.trim()).toBe(join(p.root, 'build', 'libs', JAR));
  });

  // Review round 1 on PR #93: free-form Gradle versions whose qualifier has digit-led parts.
  it.each(['1.0.0-beta-2', '0.1.0-1', '2.0.0-rc.1+build.5', '1.2-SNAPSHOT'])('builds and installs version %s', (v) => {
    const name = `plugin.com.acme.map-${v}.jar`;
    const t = takxWithRuntime({ 'plugin.com.acme.map-0.0.9.jar': 'old', 'plugin.com.acme.map-extra-0.1.0.jar': 'other' });
    const p = makeBuildableProject({ jarName: name });
    const r = runCli(['build', '--install'], { cwd: p.root, takx: t });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stdout.trim()).toBe(join(p.root, 'build', 'libs', name));
    expect(t.plugins()).toEqual([name, 'plugin.com.acme.map-extra-0.1.0.jar', HOST].sort());
  });

  it("a version that doesn't start with major.minor builds, but --install says why it can't install it", () => {
    const p = makeBuildableProject({ jarName: 'plugin.com.acme.map-dev.jar' });
    expect(runCli(['build'], { cwd: p.root }).status).toBe(0);
    const t = takxWithRuntime();
    const r = runCli(['build', '--install'], { cwd: p.root, takx: t });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('The version must start with major.minor');
    expect(t.plugins()).not.toContain('plugin.com.acme.map-dev.jar');
  });

  it("Gradle building another plugin's jar is an error", () => {
    const p = makeBuildableProject({ jarName: 'plugin.other-0.1.0.jar' });
    const r = runCli(['build'], { cwd: p.root });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('Gradle built plugin.other-0.1.0.jar, not plugin.com.acme.map-<version>.jar');
  });

  describe('the jar check', () => {
    const cases: Array<[string, Record<string, string | Buffer | undefined>, RegExp]> = [
      ['no web/index.html', { 'web/index.html': undefined }, /web\/index\.html is missing/],
      ['root-absolute asset URLs', { 'web/index.html': '<script src="/assets/a.js"></script><link href="/x.css">' }, /loads root-absolute URLs \(\/assets\/a\.js, \/x\.css\)/],
      ['no @AppPlugin class', { 'com/acme/map/MapPlugin.class': 'plain class' }, /no @AppPlugin class/],
      ['JavaFX classes', { 'javafx/scene/Node.class': 'x' }, /bundles JavaFX, the takx-reactive runtime or TAKX jars \(1 entries, e\.g\. javafx\/scene\/Node\.class\)/],
      ['a JavaFX jar', { 'lib/javafx-web-17.jar': 'x' }, /lib\/javafx-web-17\.jar/],
      ['the runtime', { 'dev/atakreactive/takx/runtime/ReactivePanel.class': 'x' }, /dev\/atakreactive\/takx\/runtime\/ReactivePanel\.class/],
      ['a TAKX jar', { 'lib/takkernel-engine-9.11.5.jar': 'x' }, /lib\/takkernel-engine-9\.11\.5\.jar/],
    ];
    it.each(cases)('fails on %s', (_what, over, msg) => {
      const p = makeBuildableProject({ entries: pluginJarEntries(over) });
      const r = runCli(['build'], { cwd: p.root });
      expect(r.status).toBe(1);
      expect(r.stderr).toMatch(/failed the jar check/);
      expect(r.stderr).toMatch(msg);
      expect(r.stdout).toBe('');
    });

    it("fails on a jar the TAKX install ships under modules/, by name", () => {
      const t = makeFakeTakx();
      writeFileSync(join(t.home, 'load', 'fake-takx-native-3.0.jar'), 'x');
      const p = makeBuildableProject({ entries: pluginJarEntries({ 'lib/fake-takx-native-3.0.jar': 'x' }) });
      expect(runCli(['build'], { cwd: p.root }).status).toBe(0); // no install: not known
      const r = runCli(['build'], { cwd: p.root, takx: t });
      expect(r.status).toBe(1);
      expect(r.stderr).toContain('lib/fake-takx-native-3.0.jar');
    });

    it('a plugin class in a nested package counts; the bridge does not', () => {
      const p = makeBuildableProject({
        entries: pluginJarEntries({ 'com/acme/map/MapPlugin.class': 'plain', 'com/acme/map/ui/Deep.class': APP_PLUGIN_CLASS }),
      });
      expect(runCli(['build'], { cwd: p.root }).status).toBe(0);
      const q = makeBuildableProject({
        entries: pluginJarEntries({ 'com/acme/map/MapPlugin.class': 'plain', 'dev/atakreactive/takx/bridge/X.class': APP_PLUGIN_CLASS }),
      });
      expect(runCli(['build'], { cwd: q.root }).stderr).toContain('no @AppPlugin class');
    });
  });

  it('--yes, --force and --start need --install', () => {
    const p = makeBuildableProject();
    for (const f of ['--yes', '--force', '--start']) {
      const r = runCli(['build', f], { cwd: p.root });
      expect(r.status).toBe(1);
      expect(r.stderr).toContain(`${f} only applies with --install.`);
    }
    expect(p.gradleCalls()).toEqual([]);
  });

  it('--takx is passed to Gradle as TAKX_HOME (takx-reactive.gradle finds the TAKX jars there)', () => {
    const t = makeFakeTakx();
    const p = makeBuildableProject();
    expect(runCli(['build', '--takx', t.home], { cwd: p.root }).status).toBe(0);
    expect(p.gradleCalls()[0]).toMatch(new RegExp(`^gradlew jar --init-script \\S+ TAKX_HOME=${t.home.replace(/[.]/g, '\\.')}$`));
  });
});

describe('build --install', { timeout: SPAWN_TEST_TIMEOUT_MS }, () => {
  it('into an empty plugins/ (TAKX not running): installs, moves nothing, does not start TAKX', () => {
    const t = takxWithRuntime();
    const p = makeBuildableProject();
    const r = runCli(['build', '--install'], { cwd: p.root, takx: t });
    expect(r.status, r.stderr).toBe(0);
    expect(t.plugins()).toEqual([JAR, HOST]);
    expect(readFileSync(join(t.pluginsDir, JAR))).toEqual(readFileSync(join(p.root, 'build', 'libs', JAR)));
    expect(r.stderr).toContain('JavaFX host 1.0.0 (API level 2) installed');
    expect(r.stderr).toContain('nothing was moved');
    expect(r.stderr).toContain('TAKX was not running');
    expect(t.events()).toEqual([]);
    expect(r.stdout.trim()).toBe(join(p.root, 'build', 'libs', JAR));
  });

  it("doesn't run java or node: preflight's toolchain checks are skipped, Gradle checks its own JDK (#257)", () => {
    const t = takxWithRuntime();
    const p = makeBuildableProject();
    const bin = join(t.home, '..', 'toolchain-bin');
    const ran = join(bin, 'ran');
    mkdirSync(bin);
    for (const tool of ['java', 'node']) {
      writeFileSync(join(bin, tool), `#!/bin/sh\necho ${tool} >> '${ran}'\nexit 1\n`);
      chmodSync(join(bin, tool), 0o755);
    }
    const r = runCli(['build', '--install'], { cwd: p.root, takx: t, env: { PATH: `${bin}:${process.env.PATH}`, JAVA_HOME: undefined } });
    expect(r.status, r.stderr).toBe(0);
    expect(t.plugins()).toContain(JAR);
    expect(existsSync(ran) ? readFileSync(ran, 'utf-8') : '').toBe('');
  });

  it('over an older version: the old jar is moved to the backup (not deleted), foreign jars are left alone', () => {
    const foreign = { 'plugin.cotinspector-0.3.0.jar': 'stock', 'plugin.com.acme.map-extra-0.1.0.jar': 'other plugin' };
    const t = takxWithRuntime({ ...foreign, 'plugin.com.acme.map-0.0.9.jar': 'old' });
    const p = makeBuildableProject();
    const r = runCli(['build', '--install'], { cwd: p.root, takx: t });
    expect(r.status, r.stderr).toBe(0);
    expect(t.plugins()).toEqual([JAR, 'plugin.com.acme.map-extra-0.1.0.jar', 'plugin.cotinspector-0.3.0.jar', HOST]);
    const [dir] = backupDirs(r.stderr);
    expect(dir).toMatch(/\/\.local\/state\/takx-reactive\/replaced\/\d{4}-\d\d-\d\dT\d\d-\d\d-\d\dZ$/);
    expect(readFileSync(join(dir!, 'plugin.com.acme.map-0.0.9.jar'), 'utf-8')).toBe('old');
    expect(JSON.parse(readFileSync(join(dir!, 'backup.json'), 'utf-8'))).toMatchObject({ pluginsDir: t.pluginsDir, jars: ['plugin.com.acme.map-0.0.9.jar'] });
    expect(r.stderr).toContain('Moved 1 older jar of this plugin out of plugins/ (kept, not deleted)');
    expect(r.stderr).toMatch(/To go back.*\n\s+mv .*plugin\.com\.acme\.map-0\.0\.9\.jar/);
    for (const [n, c] of Object.entries(foreign)) expect(readFileSync(join(t.pluginsDir, n), 'utf-8')).toBe(c);
  });

  it('plugins/ not writable: fails before building, changes nothing', () => {
    if (process.getuid?.() === 0) return;
    const t = takxWithRuntime();
    const p = makeBuildableProject();
    chmodSync(t.pluginsDir, 0o555);
    try {
      const r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t });
      expect(r.status).toBe(1);
      expect(r.stderr).toContain("isn't writable by this user, so plugins can't be installed");
      expect(r.stderr).toContain('Nothing was built or installed');
      expect(p.gradleCalls()).toEqual([]);
      expect(t.plugins()).toEqual([HOST]);
    } finally {
      chmodSync(t.pluginsDir, 0o755);
    }
  });

  it('no host, two hosts, or a 0.1/0.2 runtime beside the host: fails before building, nothing installed (#307)', () => {
    const p = makeBuildableProject();
    const none = makeFakeTakx();
    let r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: none });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('No plugin.takx-reactive-javafx-*.jar in');
    expect(r.stderr).toContain('(preflight: host.present)');
    expect(p.gradleCalls()).toEqual([]);
    expect(none.plugins()).toEqual([]);

    const two = takxWithRuntime();
    two.addHost({ version: '1.1.0' });
    r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: two });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('2 JavaFX host jars in');
    expect(two.plugins()).not.toContain(JAR);

    const legacy = takxWithRuntime();
    legacy.addRuntime('0.2.0');
    r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: legacy });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('(preflight: runtime.legacy)');
    expect(r.stderr).toContain('TAKX would load two JavaFX');
    expect(legacy.plugins()).not.toContain(JAR);
    expect(p.gradleCalls()).toEqual([]);
  });

  it('a jar that needs a newer host than installed is refused; a jar without the 0.3 stamps is installed with a warning', () => {
    const t = takxWithRuntime();
    const p = makeBuildableProject({ manifest: bundledManifest('com.acme.map', 'release', 3) });
    let r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`Not installed: build/libs/${JAR} needs JavaFX host API level 3, but the installed host 1.0.0 provides 2.`);
    expect(r.stderr).toContain('takx-reactive install-runtime');
    expect(t.plugins()).toEqual([HOST]);

    p.setJar(pluginJarEntries(), undefined, { 'Implementation-Title': 'com.acme.map', 'TAKX-Reactive-Version': '0.2.0' });
    r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain("isn't a takx-reactive 0.3 plugin (no TAKX-Reactive-Model: bundled)");
    expect(t.plugins()).toEqual([JAR, HOST]);
  });

  it('TAKX running, not confirmed (no terminal, no --yes): TAKX untouched, nothing installed', async () => {
    const t = takxWithRuntime({ 'plugin.com.acme.map-0.0.9.jar': 'old' });
    const pid = await t.start();
    const before = t.events().length;
    const p = makeBuildableProject();
    const r = runCli(['build', '--install'], { cwd: p.root, takx: t });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/TAKX \(.*pid \d+\) is running, and it wasn't stopped\. Nothing was changed\./);
    expect(r.stderr).toContain('pass --yes');
    expect(t.jvmPids()).toEqual([pid]);
    expect(t.events().slice(before)).toEqual([]);
    expect(t.plugins()).toContain('plugin.com.acme.map-0.0.9.jar');
    expect(t.plugins()).not.toContain(JAR);
  });

  it('TAKX running, --yes: SIGTERM, wait, install, start it again', async () => {
    const t = takxWithRuntime();
    t.setForkedChild(true); // a JVM's child between fork and exec is not a second TAKX (#215)
    const pid = await t.start(['-J-Downer=1']);
    const p = makeBuildableProject();
    const r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t });
    expect(r.status, r.stderr).toBe(0);
    expect(t.plugins()).toContain(JAR);
    const ev = t.events();
    const sig = ev.indexOf(`sigterm pid=${pid}`);
    expect(sig).toBeGreaterThan(-1);
    expect(ev.indexOf(`stop pid=${pid}`)).toBeGreaterThan(sig);
    const relaunch = ev.findIndex((l, i) => i > sig && l.startsWith('launch'));
    expect(relaunch).toBeGreaterThan(sig);
    expect(t.jvmPids()).toHaveLength(1);
    expect(t.jvmPids()[0]).not.toBe(pid);
    expect(r.stderr).toMatch(/Stopping TAKX[^]*Stopped TAKX[^]*Installed [^]*Starting TAKX[^]*TAKX is running/);
    expect(r.stderr).toContain(`Stopped TAKX (pid ${pid})`);
    expect(r.stderr).toMatch(/TAKX is running \(pid \d+\)/);
  });

  // Waits out two real 1 s stop timeouts on a fake TAKX process, and restarts it: ~3 s locally, so more room (#257).
  it('a TAKX that ignores SIGTERM: fails without --force (no SIGKILL, nothing installed); --force kills it', { timeout: 30_000 }, async () => {
    const t = takxWithRuntime();
    t.setIgnoreSigterm(true);
    const pid = await t.start();
    const p = makeBuildableProject();
    const env = { TAKX_REACTIVE_STOP_TIMEOUT: '1' };
    let r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t, env });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/TAKX \(pid \d+\) is still running 1 s after SIGTERM\. Nothing was changed\./);
    expect(r.stderr).toContain('--force');
    expect(t.jvmPids()).toEqual([pid]);
    expect(t.plugins()).not.toContain(JAR);

    t.setIgnoreSigterm(false); // the restarted TAKX behaves
    r = runCli(['build', '--install', '--yes', '--force'], { cwd: p.root, takx: t, env });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('killing it (--force)');
    expect(t.plugins()).toContain(JAR);
    expect(t.jvmPids()).toHaveLength(1);
    expect(t.jvmPids()[0]).not.toBe(pid);
  });

  it('starts TAKX only if it stopped it, or with --start', () => {
    const t = takxWithRuntime();
    const p = makeBuildableProject();
    expect(runCli(['build', '--install'], { cwd: p.root, takx: t }).status).toBe(0);
    expect(t.events()).toEqual([]);
    const r = runCli(['build', '--install', '--start'], { cwd: p.root, takx: t });
    expect(r.status, r.stderr).toBe(0);
    expect(t.events().filter((l) => l.startsWith('launch'))).toHaveLength(1);
    expect(t.jvmPids()).toHaveLength(1);
  });

  it('an isolated session\'s copy (#150): stops the running TAKX with its renamed argv[0], installs, and starts it again', async () => {
    const t = makeFakeTakx({ isolated: true });
    t.addHost();
    const pid = await t.start();
    const p = makeBuildableProject();
    const env = { TAKX_REACTIVE_START_TIMEOUT: '10000', TAKX_REACTIVE_STOP_TIMEOUT: '10000' };
    const r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t, env });
    expect(r.status, r.stderr).toBe(0);
    expect(t.events()).toContain(`sigterm pid=${pid}`);
    expect(t.plugins()).toContain(JAR);
    expect(t.jvmPids()).toHaveLength(1);
    expect(t.jvmPids()[0]).not.toBe(pid);
    const pid2 = t.jvmPids()[0]!;
    expect(readFileSync(`/proc/${pid2}/cmdline`, 'utf-8').split('\0')[0]).toBe(join(t.home, 'jre', 'bin', 'java-takx-isolated'));
  });

  it('an isolated session\'s copy (#150): --start finds the TAKX it started', () => {
    const t = makeFakeTakx({ isolated: true });
    t.addHost();
    const p = makeBuildableProject();
    const r = runCli(['build', '--install', '--start'], { cwd: p.root, takx: t, env: { TAKX_REACTIVE_START_TIMEOUT: '10000' } });
    expect(r.status, r.stderr).toBe(0);
    expect(t.jvmPids()).toHaveLength(1);
  });

  it('a restart that fails after a good install says the plugin is installed', async () => {
    const t = takxWithRuntime();
    await t.start();
    t.setLaunchFailure(2);
    const p = makeBuildableProject();
    const r = runCli(['build', '--install', '--yes'], { cwd: p.root, takx: t });
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/The plugin was installed, but TAKX didn't start again: .*exited \(code 2\)/);
    expect(t.plugins()).toContain(JAR);
  });

  it('the hand-over contract: TAKX_PROJECTDATA_DIR goes last on the restart, backups go to XDG_STATE_HOME', async () => {
    const t = takxWithRuntime({ 'plugin.com.acme.map-0.0.9.jar': 'old' });
    await t.start();
    const p = makeBuildableProject();
    const pd = join(t.home, '..', 'throwaway');
    const state = join(t.home, '..', 'session-state');
    const r = runCli(['build', '--install', '--yes'], {
      cwd: p.root,
      takx: t,
      env: { TAKX_PROJECTDATA_DIR: pd, XDG_STATE_HOME: state, TAKX_REACTIVE_HANDOVER: '1' },
      input: '',
    });
    expect(r.status, r.stderr).toBe(0);
    const [newPid] = t.jvmPids();
    const start = await t.waitForEvent(new RegExp(`^start pid=${newPid} `));
    expect(start).toMatch(new RegExp(`-Dprojectdata\\.dir=${pd.replace(/[.]/g, '\\.')} -classpath`));
    expect(readdirSync(join(state, 'takx-reactive', 'replaced'))).toHaveLength(1);
  });

  // Review round 1 on PR #93: a session's lock stops the install itself, not only the stop and start.
  it('a session holding the lock: nothing installed or moved, TAKX running or not', async () => {
    const t = takxWithRuntime({ 'plugin.com.acme.map-0.0.9.jar': 'old' });
    const p = makeBuildableProject();
    const lock = join(t.home, '..', 'session.lock');
    writeFileSync(lock, '');
    const holder = spawn('flock', ['-o', lock, 'sleep', '30'], { stdio: 'ignore' });
    try {
      await waitFor(() => spawnSync('flock', ['-n', '-E', '75', lock, 'true']).status === 75, 5000, 'the lock');
      for (const args of [['--yes'], ['--yes', '--start']]) {
        const r = runCli(['build', '--install', ...args], { cwd: p.root, takx: t, env: { TAKX_LOCK_FILE: lock } });
        expect(r.status).toBe(1);
        expect(r.stderr).toContain("session holds the TAKX lock");
        expect(r.stderr).toContain('Nothing was installed.');
        expect(r.stderr).not.toContain('was installed, but');
      }
      expect(t.plugins()).toEqual(['plugin.com.acme.map-0.0.9.jar', HOST]);
      expect(t.events()).toEqual([]);
    } finally {
      holder.kill('SIGKILL');
    }
  });

  it('a TAKX home outside the test root is refused (test guard), before anything runs', () => {
    const p = makeBuildableProject();
    const r = runCli(['build', '--install', '--takx', '/opt/TAKX'], { cwd: p.root });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('Test guard');
    expect(p.gradleCalls()).toEqual([]);
    expect(existsSync(join(p.root, 'build'))).toBe(false);
  });
});
