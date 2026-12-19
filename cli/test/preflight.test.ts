import { chmodSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createServer, type Server } from 'node:net';
import { delimiter, join } from 'node:path';
import { deflateRawSync } from 'node:zlib';
import { afterAll, describe, expect, it } from 'vitest';
import { runPreflight, type CheckResult, type PreflightOptions, type PreflightResult } from '../src/preflight';
import { classFileStrings, classStringConstants, EntryTooLargeError, parseManifest, SMALL_ENTRY_MAX, withJar } from '../src/preflight/jar';
import { resolveViteBase, rootAbsoluteUrls } from '../src/preflight/project';
import { classifyPlugin, classifyPlugins } from '../src/preflight/host';
import { readPluginBridge } from '../src/preflight/runtime';
import { parseJavaVersion } from '../src/preflight/toolchain';
import { TEST_ROOT_ENV } from '../src/lib/takxHome';
import {
  classWithConstants,
  classWithStrings,
  deflateBomb,
  JAVAC_BRIDGE_BUILD_INFO_0_2_0,
  writeBridgePluginJar,
  writeBundledPluginJar,
  writeHostJar,
  writeLegacyPluginJar,
  writePluginJar,
  writeRuntimeJar,
  zipBytes,
} from './fixtures/runtimeJar';
import { emptyBin, makeFakeJdk, makeFakeNodeBin, makeJavaLinkBin, makeMixedLinkBin } from './fixtures/toolchain';
import { cleanupAll, ephemeralPort, makeFakeTakx, makeProject, runCli, TEMP_ROOT, tempDir, type FakeTakx } from './testkit';

// The fake JDKs and Nodes (fixtures/toolchain.ts) are POSIX shell scripts and symlinks, so the tests that run them are
// Linux-only. On Windows (cli-windows, #107) preflight runs against the real JDK and Node instead (windows-smoke-kit).
const POSIX_STUBS = process.platform === 'win32';

afterAll(cleanupAll);

const SCAFFOLD_VITE = `import { defineConfig } from 'vite';
export default defineConfig({
  // root-absolute URLs ("/assets/...") get 403
  base: './',
  server: { host: '127.0.0.1' },
});
`;

interface Machine {
  takx: FakeTakx;
  jdk: string;
  nodeBin: string;
  env: NodeJS.ProcessEnv;
}

/** A healthy machine: fake TAKX 5.8.0 with the JavaFX host 1.0.0 (API level 2), JDK 17 via JAVA_HOME, Node 22 on PATH. */
function machine(o: { host?: boolean; jdk?: string; nodeBin?: string; env?: NodeJS.ProcessEnv } = {}): Machine {
  const takx = makeFakeTakx();
  if (o.host !== false) writeHostJar(takx.pluginsDir);
  writePluginJar(takx.pluginsDir, 'plugin.other-1.0.0.jar');
  const jdk = o.jdk ?? makeFakeJdk();
  const nodeBin = o.nodeBin ?? makeFakeNodeBin();
  const env: NodeJS.ProcessEnv = { PATH: nodeBin, JAVA_HOME: jdk, TAKX_HOME: takx.home, [TEST_ROOT_ENV]: TEMP_ROOT, ...o.env };
  for (const k of Object.keys(env)) if (env[k] === undefined) delete env[k];
  return { takx, jdk, nodeBin, env };
}

/**
 * A scaffold-like project: marker, gradle.properties, web/ with base './' and node_modules. The dev port comes from
 * `ephemeralPort` (in process), not `freePort` (a Node child process: ~60 ms each on the Windows runner, more under load, #175).
 */
async function project(o: { version?: string; files?: Record<string, string>; devPort?: number; config?: string } = {}): Promise<string> {
  return makeProject({
    config: o.config ?? { devPort: o.devPort ?? (await ephemeralPort()) },
    files: {
      'gradle.properties': `takxReactive.version=${o.version ?? '0.1.0'}\ntakxReactive.buildWeb=true\n`,
      'web/package.json': '{"scripts":{"build":"vite build"}}',
      'web/node_modules/.keep': '',
      'web/vite.config.ts': SCAFFOLD_VITE,
      ...o.files,
    },
  });
}

async function pf(m: Machine, opts: PreflightOptions = {}): Promise<PreflightResult> {
  return runPreflight({ cwd: tempDir(), env: m.env, platform: 'linux', ...opts });
}

function check(r: PreflightResult, id: string): CheckResult {
  const c = r.checks.find((x) => x.id === id);
  if (!c) throw new Error(`no check ${id} in ${r.checks.map((x) => x.id).join(', ')}`);
  return c;
}

const has = (r: PreflightResult, id: string) => r.checks.some((c) => c.id === id);

describe('a healthy machine', () => {
  it.skipIf(POSIX_STUBS)('outside a project: machine checks only, all ok', async () => {
    const r = await pf(machine());
    expect(r.project).toBeNull();
    expect(r.checks.filter((c) => c.status !== 'ok')).toEqual([]);
    expect(r.checks.map((c) => c.id)).toEqual([
      'takx.install',
      'takx.version',
      'takx.plugins',
      'java',
      'node',
      'host.present',
      'plugins.javafx',
    ]);
    expect(r.ok).toBe(true);
    expect(r.host).toMatchObject({ version: '1.0.0', apiLevel: 2 });
    expect(r.legacyRuntimes).toEqual([]);
  });

  it.skipIf(POSIX_STUBS)('in a project (from a nested dir): project checks too, all ok', async () => {
    const m = machine();
    const root = await project();
    mkdirSync(join(root, 'web', 'src'), { recursive: true });
    const r = await pf(m, { cwd: join(root, 'web', 'src') });
    expect(r.project).toEqual({ root, pluginId: 'test.plugin', bridgeVersion: '0.1.0' });
    expect(r.checks.filter((c) => c.status !== 'ok')).toEqual([]);
    for (const id of ['project.marker', 'project.node-modules', 'project.vite-base', 'project.dev-port']) expect(has(r, id)).toBe(true);
    expect(has(r, 'project.dist')).toBe(false); // no web/dist yet
    expect(r.ok).toBe(true);
  });
});

describe('TAKX install', () => {
  it('missing install fails, naming where it looked, and skips the TAKX-dependent checks', async () => {
    const m = machine();
    const r = await pf(m, { env: { ...m.env, TAKX_HOME: join(tempDir(), 'nope') } });
    const c = check(r, 'takx.install');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('(from TAKX_HOME)');
    expect(c.fix).toContain('--takx');
    expect(has(r, 'runtime.present')).toBe(false);
    expect(r.ok).toBe(false);
    expect(r.takx).toBeNull();
  });

  it('--takx beats TAKX_HOME', async () => {
    const m = machine();
    const other = makeFakeTakx({ version: '5.7.1' });
    const r = await pf(m, { takx: other.home });
    expect(check(r, 'takx.install').message).toContain('(from --takx)');
    expect(check(r, 'takx.version').status).toBe('fail');
  });

  it('no launcher fails', async () => {
    const m = machine();
    rmSync(m.takx.launcher);
    expect(check(await pf(m), 'takx.install').status).toBe('fail');
  });

  it('a TAKX version other than 5.8.x fails; 5.8.x of any patch is ok', async () => {
    for (const [v, status] of [['5.7.0', 'fail'], ['5.9.0', 'fail'], ['6.0.0', 'fail'], ['5.8.3', 'ok'], ['5.8.0', 'ok']] as const) {
      const takx = makeFakeTakx({ version: v });
      const m = machine({ env: { TAKX_HOME: takx.home } });
      writeRuntimeJar(takx.pluginsDir);
      const c = check(await pf(m), 'takx.version');
      expect(c.status, v).toBe(status);
      if (status === 'fail') expect(c.message).toContain(`TAKX ${v}`);
    }
  });

  it('no platform jar fails the version check', async () => {
    const takx = makeFakeTakx({ platformJar: false });
    const m = machine({ env: { TAKX_HOME: takx.home } });
    expect(check(await pf(m), 'takx.version').status).toBe('fail');
  });

  // No chmod read-only folders on Windows.
  it.skipIf(process.getuid?.() === 0 || process.platform === 'win32')('a read-only plugins/ fails', async () => {
    const m = machine();
    chmodSync(m.takx.pluginsDir, 0o555);
    try {
      const c = check(await pf(m), 'takx.plugins');
      expect(c.status).toBe('fail');
      expect(c.message).toContain("isn't writable");
    } finally {
      chmodSync(m.takx.pluginsDir, 0o755);
    }
  });

  it('a missing plugins/ fails', async () => {
    const m = machine();
    rmSync(m.takx.pluginsDir, { recursive: true });
    expect(check(await pf(m), 'takx.plugins').status).toBe('fail');
  });
});

describe('Java', () => {
  it.skipIf(POSIX_STUBS)('JDK 17 and 21 are ok; a JRE (no javac) fails with a message', async () => {
    expect(check(await pf(machine()), 'java')).toMatchObject({ status: 'ok', message: expect.stringContaining('JDK 17') });
    expect(check(await pf(machine({ jdk: makeFakeJdk({ version: '21.0.13.1' }) })), 'java').status).toBe('ok');
    const jre = check(await pf(machine({ jdk: makeFakeJdk({ javac: false }) })), 'java');
    expect(jre.status).toBe('fail');
    expect(jre.message).toContain('is a JRE');
    expect(jre.fix).toContain('JDK');
  });

  it.skipIf(POSIX_STUBS)('Java older than 17 fails, including 1.8-style versions', async () => {
    for (const v of ['11.0.2', '1.8.0_292']) {
      const c = check(await pf(machine({ jdk: makeFakeJdk({ version: v }) })), 'java');
      expect(c.status, v).toBe('fail');
      expect(c.message).toMatch(/Java (11|8) /);
    }
  });

  it.skipIf(POSIX_STUBS)("a JRE on PATH fails even when PATH's javac links into another JDK (Debian alternatives)", async () => {
    const jre21 = makeFakeJdk({ version: '21.0.5', javac: false });
    const jdk17 = makeFakeJdk({ version: '17.0.2' });
    const m = machine({ env: { JAVA_HOME: undefined } });
    m.env.PATH = [makeMixedLinkBin(jre21, jdk17), m.nodeBin].join(delimiter);
    const c = check(await pf(m), 'java');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('Java 21');
    expect(c.message).toContain('is a JRE');
  });

  it.skipIf(POSIX_STUBS)('a JDK newer than Gradle 8.14 supports warns', async () => {
    expect(check(await pf(machine({ jdk: makeFakeJdk({ version: '25' }) })), 'java').status).toBe('warn');
  });

  it.skipIf(POSIX_STUBS)('JAVA_HOME without bin/java fails; with no JAVA_HOME, java on PATH is used (through a symlink, javac next to the target)', async () => {
    const bad = check(await pf(machine({ env: { JAVA_HOME: tempDir() } })), 'java');
    expect(bad.status).toBe('fail');
    expect(bad.message).toContain('JAVA_HOME');

    const jdk = makeFakeJdk();
    const m = machine({ env: { JAVA_HOME: undefined } });
    m.env.PATH = [makeJavaLinkBin(jdk), m.nodeBin].join(delimiter);
    expect(check(await pf(m), 'java').status).toBe('ok');

    m.env.PATH = m.nodeBin;
    expect(check(await pf(m), 'java')).toMatchObject({ status: 'fail', message: expect.stringContaining('No java on PATH') });
  });

  it.skipIf(POSIX_STUBS)('toolchain: false (build --install, #257) runs neither java nor node and reports no toolchain checks', async () => {
    const m = machine();
    const ran = join(tempDir(), 'ran');
    for (const tool of [join(m.jdk, 'bin', 'java'), join(m.nodeBin, 'node')]) writeFileSync(tool, `#!/bin/sh\necho "$0" >> '${ran}'\nexit 1\n`);
    const r = await pf(m, { toolchain: false });
    expect(has(r, 'java')).toBe(false);
    expect(has(r, 'node')).toBe(false);
    expect(check(r, 'host.present').status).toBe('ok');
    expect(existsSync(ran)).toBe(false);
    expect(has(await pf(m), 'java')).toBe(true); // the default still probes (the same stubs, which now run)
    expect(readFileSync(ran, 'utf-8')).toMatch(/java/);
  });

  it('parses java -version output', () => {
    expect(parseJavaVersion('openjdk version "21.0.13.1" 2026-11-17')).toBe(21);
    expect(parseJavaVersion('java version "1.8.0_292"')).toBe(8);
    expect(parseJavaVersion('openjdk version "17" 2021-09-14')).toBe(17);
    expect(parseJavaVersion('garbage')).toBeNull();
  });
});

describe('Node', () => {
  it.skipIf(POSIX_STUBS)('22+ ok, older or missing fails', async () => {
    expect(check(await pf(machine()), 'node').status).toBe('ok');
    expect(check(await pf(machine({ nodeBin: makeFakeNodeBin('24.1.0') })), 'node').status).toBe('ok');
    const old = check(await pf(machine({ nodeBin: makeFakeNodeBin('20.18.0') })), 'node');
    expect(old.status).toBe('fail');
    expect(old.message).toContain('v20.18.0');
    expect(check(await pf(machine({ nodeBin: emptyBin() })), 'node').status).toBe('fail');
  });

  it('missing node only warns in a project with takxReactive.buildWeb=false (not for --dev)', async () => {
    const m = machine({ nodeBin: emptyBin() });
    const root = await project({ files: { 'gradle.properties': 'takxReactive.version=0.1.0\ntakxReactive.buildWeb=false\n' } });
    expect(check(await pf(m, { cwd: root }), 'node').status).toBe('warn');
    expect(check(await pf(m, { cwd: root, dev: true }), 'node').status).toBe('fail');
  });

  it.skipIf(POSIX_STUBS)('missing web/node_modules warns', async () => {
    const root = await project();
    rmSync(join(root, 'web', 'node_modules'), { recursive: true });
    const r = await pf(machine(), { cwd: root });
    expect(check(r, 'project.node-modules')).toMatchObject({ status: 'warn', fix: expect.stringContaining('npm') });
    expect(r.ok).toBe(true);
  });
});

describe('JavaFX host (#307)', () => {
  it('none fails, with or without --dev (dev no longer installs anything shared); the fix is install-runtime', async () => {
    const m = machine({ host: false });
    for (const dev of [false, true]) {
      const c = check(await pf(m, { dev }), 'host.present');
      expect(c.status).toBe('fail');
      expect(c.message).toContain('No plugin.takx-reactive-javafx-*.jar');
      expect(c.fix).toContain('takx-reactive install-runtime');
    }
  });

  it('one host: ok, with its version, API level and OpenJFX version', async () => {
    const r = await pf(machine());
    expect(check(r, 'host.present')).toMatchObject({ status: 'ok', message: 'plugin.takx-reactive-javafx-1.0.0.jar (host 1.0.0, API level 2, OpenJFX 21.0.5)' });
    expect(r.host).toMatchObject({ version: '1.0.0', apiLevel: 2, openjfx: '21.0.5', hostClasses: true });
  });

  it('two hosts fail: TAKX treats the prefix match as ambiguous', async () => {
    const m = machine();
    writeHostJar(m.takx.pluginsDir, { version: '1.1.0' });
    const r = await pf(m);
    const c = check(r, 'host.present');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('2 JavaFX host jars');
    expect(c.message).toContain('plugin.takx-reactive-javafx-1.0.0.jar, plugin.takx-reactive-javafx-1.1.0.jar');
    expect(c.message).toContain('ambiguous');
    expect(r.host).toBeNull();
  });

  it('a host jar that is not a jar, has no host classes, or no API level fails', async () => {
    for (const [write, why] of [
      [(d: string) => writeFileSync(join(d, 'plugin.takx-reactive-javafx-1.0.0.jar'), 'nope'), "isn't a readable jar"],
      [(d: string) => writeHostJar(d, { classes: false }), 'no host classes'],
      [(d: string) => writeHostJar(d, { apiLevel: null }), 'no TAKX-Reactive-JavaFX-Api-Level'],
      [(d: string) => writeHostJar(d, { apiLevel: 'two' }), 'no TAKX-Reactive-JavaFX-Api-Level'],
    ] as const) {
      const m = machine({ host: false });
      write(m.takx.pluginsDir);
      expect(check(await pf(m), 'host.present')).toMatchObject({ status: 'fail', message: expect.stringContaining(why) });
    }
  });

  it('the host under its Maven name: fails as the only one (rename it), warns beside a TAKX-named one (remove it)', async () => {
    const m = machine({ host: false });
    writeHostJar(m.takx.pluginsDir, { name: 'takx-javafx-1.0.0.jar' });
    writeHostJar(m.takx.pluginsDir, { name: 'takx-javafx-1.0.0-sources.jar' }); // a classifier: not the host
    writeHostJar(m.takx.pluginsDir, { name: 'takx-javafx-0.9.0.jar', classes: false }); // no host classes: not the host
    let r = await pf(m);
    expect(check(r, 'host.present').message).toContain('takx-javafx-1.0.0.jar is there under its Maven Central name');
    expect(check(r, 'host.mavenName')).toMatchObject({ status: 'fail', fix: expect.stringContaining('Rename takx-javafx-1.0.0.jar to plugin.takx-reactive-javafx-1.0.0.jar') });
    expect(check(r, 'host.mavenName').message).not.toContain('sources');
    writeHostJar(m.takx.pluginsDir);
    r = await pf(m);
    expect(check(r, 'host.present').status).toBe('ok');
    expect(check(r, 'host.mavenName')).toMatchObject({ status: 'warn', fix: expect.stringContaining('Remove takx-javafx-1.0.0.jar') });
    expect(has(await pf(machine()), 'host.mavenName')).toBe(false);
  });
});

describe('a 0.1/0.2 runtime (#307: no compatibility)', () => {
  it('beside the host: fails (two JavaFX), names the plugins built for it, and the fix is install-runtime', async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.2.0' });
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.old-1.0.0.jar', { bridge: '0.2.0' });
    const c = check(await pf(m), 'runtime.legacy');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('plugin.takx-reactive-runtime-0.2.0.jar');
    expect(c.message).toContain('two JavaFX');
    expect(c.message).toContain('Plugins built for it: plugin.old-1.0.0.jar.');
    expect(c.fix).toContain('takx-reactive install-runtime');
  });

  it('without a host: warns (host.present fails on its own)', async () => {
    const m = machine({ host: false });
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.1.0' });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'plugin.takx-reactive-runtime-0.2.0-dev.jar', build: 'dev' });
    const r = await pf(m);
    expect(check(r, 'runtime.legacy')).toMatchObject({ status: 'warn', message: expect.stringContaining('plugin.takx-reactive-runtime-0.1.0.jar, plugin.takx-reactive-runtime-0.2.0-dev.jar') });
    expect(check(r, 'host.present').status).toBe('fail');
    expect(r.legacyRuntimes).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar', 'plugin.takx-reactive-runtime-0.2.0-dev.jar']);
  });

  it('the runtime as a library (takx-runtime-*.jar) in plugins/ warns: not a TAKX plugin; look-alikes are not reported', async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.3.0.jar', version: '0.3.0', bundleJavafx: false });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.3.0-sources.jar' });
    writePluginJar(m.takx.pluginsDir, 'takx-runtime-0.2.0.jar'); // no runtime classes
    const r = await pf(m);
    const c = check(r, 'runtime.library');
    expect(c.status).toBe('warn');
    expect(c.message).toMatch(/^takx-runtime-0\.3\.0\.jar in .* a library, not a TAKX plugin/);
    expect(has(await pf(machine()), 'runtime.library')).toBe(false);
    expect(has(r, 'runtime.legacy')).toBe(false);
  });
});

describe('plugins on the host (#307)', () => {
  it('classifies by manifest, then class strings: bundled, legacy (dependency or merged bridge), none', () => {
    const dir = tempDir();
    expect(classifyPlugin(writeBundledPluginJar(dir, 'a.jar', { javafxApi: 2 }))).toMatchObject({ model: 'bundled', runtimeBuild: 'release', devBuild: false, javafxApi: 2, package: 'takxr.com_acme_map', takxReactiveVersion: '0.3.0' });
    expect(classifyPlugin(writeBundledPluginJar(dir, 'b.jar', { runtimeBuild: 'dev', javafxApi: null }))).toMatchObject({ model: 'bundled', runtimeBuild: 'dev', devBuild: true, javafxApi: 1 });
    // The test hook without the dev stamp still marks a dev build.
    expect(classifyPlugin(writeBundledPluginJar(dir, 'c.jar', { testHook: true }))).toMatchObject({ runtimeBuild: 'release', devBuild: true });
    expect(classifyPlugin(writeLegacyPluginJar(dir, 'd.jar'))).toMatchObject({ model: 'legacy', takxReactiveVersion: null });
    expect(classifyPlugin(writeLegacyPluginJar(dir, 'e.jar', { bridge: '0.1.0', dependency: false }))).toMatchObject({ model: 'legacy', takxReactiveVersion: '0.1.0' });
    expect(classifyPlugin(writeBridgePluginJar(dir, 'f.jar', { buildInfo: '0.2.0' }))).toMatchObject({ model: 'legacy', takxReactiveVersion: '0.2.0' });
    expect(classifyPlugin(writePluginJar(dir, 'g.jar'))).toMatchObject({ model: 'none', devBuild: false, javafxApi: null });
    // A plugin class that names the runtime in a string, not in @PluginDependency, isn't a dependency.
    writeFileSync(join(dir, 'h.jar'), zipBytes({ 'com/acme/P.class': classWithStrings(['plugin.takx-reactive-runtime']) }));
    expect(classifyPlugin(join(dir, 'h.jar')).model).toBe('none');
    // A 0.3 version stamp without the bundled model (built outside the Gradle plugin): not legacy.
    expect(classifyPlugin(writeBundledPluginJar(dir, 'i.jar', { unstamped: true })).model).toBe('none');
    // A 0.1/0.2 stamp alone (the 0.1 scaffold's takx-reactive.gradle): legacy.
    expect(classifyPlugin(writeBridgePluginJar(dir, 'j.jar', { manifestVersion: '0.2.0', bridgeClasses: false })).model).toBe('legacy');
    expect(() => classifyPlugin(join(dir, 'missing.jar'))).toThrow();
  });

  it('classifyPlugins leaves out the host, 0.1/0.2 runtimes and the Maven-named jars; lists non-jars apart', () => {
    const dir = tempDir();
    writeHostJar(dir);
    writeHostJar(dir, { name: 'takx-javafx-1.0.0.jar' });
    writeRuntimeJar(dir);
    writeRuntimeJar(dir, { name: 'takx-runtime-0.3.0.jar' });
    writeBundledPluginJar(dir, 'plugin.a-1.jar');
    writeFileSync(join(dir, 'plugin.broken-1.jar'), 'nope');
    const { plugins, unreadable } = classifyPlugins(dir);
    expect(plugins.map((p) => p.file.slice(dir.length + 1))).toEqual(['plugin.a-1.jar']);
    expect(unreadable).toEqual(['plugin.broken-1.jar']);
  });

  it("host.api: ok when the host's level covers every 0.3 plugin; fails, listing each plugin that needs more", async () => {
    const m = machine();
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.one-1.0.0.jar', { javafxApi: 1 });
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.two-1.0.0.jar', { javafxApi: 2 });
    expect(check(await pf(m), 'host.api')).toMatchObject({ status: 'ok', message: expect.stringContaining('API level 2 covers every takx-reactive 0.3 plugin installed (2)') });
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.three-1.0.0.jar', { javafxApi: 3 });
    const c = check(await pf(m), 'host.api');
    expect(c.status).toBe('fail');
    expect(c.message).toBe('The JavaFX host 1.0.0 provides API level 2, below what this plugin needs: plugin.three-1.0.0.jar (needs 3). Its panel shows the "host too old" page.');
    expect(c.fix).toContain('takx-reactive install-runtime');
    // No 0.3 plugin, or no readable host: no check.
    expect(has(await pf(machine()), 'host.api')).toBe(false);
  });

  it('plugins.legacy warns on 0.1/0.2 plugins (rebuild on 0.3), with the version when known', async () => {
    const m = machine();
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.arsenal-like-1.0.0.jar', { bridge: '0.1.0' });
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.nobridge-1.0.0.jar');
    const c = check(await pf(m), 'plugins.legacy');
    expect(c.status).toBe('warn');
    expect(c.message).toContain('2 installed plugins were built on takx-reactive 0.1/0.2');
    expect(c.message).toContain('plugin.arsenal-like-1.0.0.jar (takx-reactive 0.1.0), plugin.nobridge-1.0.0.jar');
    expect(c.fix).toContain('Rebuild them on takx-reactive 0.3');
    expect(has(await pf(machine()), 'plugins.legacy')).toBe(false);
  });

  it("plugins.devBuild warns on a dev-built plugin; under --dev the project's own dev jar is expected", async () => {
    const m = machine();
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.test.plugin-0.1.0.jar', { runtimeBuild: 'dev' }); // the project's own (pluginId test.plugin)
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.release-1.0.0.jar');
    const root = await project({ version: '0.3.0' });
    expect(check(await pf(m, { cwd: root }), 'plugins.devBuild')).toMatchObject({ status: 'warn', message: expect.stringMatching(/^plugin\.test\.plugin-0\.1\.0\.jar is a dev build/) });
    expect(has(await pf(m, { cwd: root, dev: true }), 'plugins.devBuild')).toBe(false);
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.other.dev-1.0.0.jar', { runtimeBuild: 'dev' });
    expect(check(await pf(m, { cwd: root, dev: true }), 'plugins.devBuild').message).toMatch(/^plugin\.other\.dev-1\.0\.0\.jar is a dev build/);
  });

  it('the result lists the plugins, classified', async () => {
    const m = machine();
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.new-1.0.0.jar');
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.old-1.0.0.jar');
    const r = await pf(m);
    expect(r.plugins.map((p) => [p.file.slice(m.takx.pluginsDir.length + 1), p.model])).toEqual([
      ['plugin.new-1.0.0.jar', 'bundled'],
      ['plugin.old-1.0.0.jar', 'legacy'],
      ['plugin.other-1.0.0.jar', 'none'],
    ]);
  });
});

describe('the 0.1/0.2 bridge a legacy plugin merges', () => {
  it('reads the bridge version: manifest (scaffold), else BridgeBuildInfo.VERSION (outside the scaffold), else unknown; no bridge is null', () => {
    const dir = tempDir();
    const scaffold = writeBridgePluginJar(dir, 'a.jar', { manifestVersion: '0.1.3' });
    expect(readPluginBridge(scaffold)).toEqual({ file: scaffold, version: '0.1.3', versionFrom: 'manifest', line: '0.1' });
    expect(readPluginBridge(writeBridgePluginJar(dir, 'b.jar', { manifestVersion: '0.2.1', buildInfo: '0.1.0' }))).toMatchObject({ version: '0.2.1', versionFrom: 'manifest' });
    expect(readPluginBridge(writeBridgePluginJar(dir, 'c.jar', { buildInfo: '0.1.0' }))).toMatchObject({ version: '0.1.0', versionFrom: 'BridgeBuildInfo', line: '0.1' });
    expect(readPluginBridge(writeBridgePluginJar(dir, 'd.jar', { buildInfo: JAVAC_BRIDGE_BUILD_INFO_0_2_0 }))).toMatchObject({ version: '0.2.0', versionFrom: 'BridgeBuildInfo' });
    expect(readPluginBridge(writeBridgePluginJar(dir, 'e.jar'))).toMatchObject({ version: 'unknown', versionFrom: 'none', line: null });
    expect(readPluginBridge(writeBridgePluginJar(dir, 'f.jar', { buildInfo: Buffer.from('nope') }))).toMatchObject({ version: 'unknown' });
    expect(readPluginBridge(writeBridgePluginJar(dir, 'g.jar', { manifestVersion: '0.1.0', bridgeClasses: false }))).toMatchObject({ version: '0.1.0' });
    expect(readPluginBridge(writePluginJar(dir, 'h.jar'))).toBeNull();
    expect(() => readPluginBridge(join(dir, 'missing.jar'))).toThrow();
  });

  it('class constants are read by field, from synthetic and javac-built classes', () => {
    expect(classStringConstants(JAVAC_BRIDGE_BUILD_INFO_0_2_0)).toEqual({ VERSION: '0.2.0', TAKX_VERSION: '5.8.0' });
    expect(classStringConstants(classWithConstants({ VERSION: '1.2.3', TAKX_VERSION: '5.8.0' }, { poolOrder: ['TAKX_VERSION', 'VERSION'] }))).toEqual({ VERSION: '1.2.3', TAKX_VERSION: '5.8.0' });
    expect(() => classStringConstants(Buffer.from('nope'))).toThrow('not a class file');
  });
});

describe('other plugins bundling JavaFX', () => {
  it("warns for a plugin with javafx classes or a nested javafx jar, not for the host's or a 0.2 runtime's own copy", async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.2.0.jar', version: '0.2.0' });
    expect(check(await pf(m), 'plugins.javafx').status).toBe('ok'); // the host and runtime fixtures bundle lib/javafx-*.jar
    writePluginJar(m.takx.pluginsDir, 'plugin.fxy-1.0.0.jar', ['javafx/scene/Node.class', 'com/sun/javafx/Foo.class']);
    writePluginJar(m.takx.pluginsDir, 'plugin.nested-1.0.0.jar', ['lib/javafx-base-21.jar']);
    const c = check(await pf(m), 'plugins.javafx');
    expect(c.status).toBe('warn');
    expect(c.message).toContain('plugin.fxy-1.0.0.jar (javafx/scene/Node.class, +1 more)');
    expect(c.message).toContain('plugin.nested-1.0.0.jar');
    expect(c.message).not.toContain('takx-reactive-javafx');
    expect(c.message).not.toContain('takx-runtime');
  });

  it('a .jar that is not a zip warns', async () => {
    const m = machine();
    writeFileSync(join(m.takx.pluginsDir, 'plugin.broken-1.jar'), 'nope');
    expect(check(await pf(m), 'plugins.javafx')).toMatchObject({ status: 'warn', message: expect.stringContaining('plugin.broken-1.jar') });
  });
});

describe('project', () => {
  it('an invalid marker fails', async () => {
    const root = await project({ config: '{"schemaVersion":1,"pluginId":"Bad Id","devPort":5180}' });
    const r = await pf(machine(), { cwd: root });
    expect(check(r, 'project.marker')).toMatchObject({ status: 'fail', message: expect.stringContaining('pluginId') });
    expect(r.ok).toBe(false);
  });

  it("vite base: './' ok; '/' fails; no base fails; a non-literal warns; --base ./ in the build script ok", async () => {
    const m = machine();
    const base = async (vite: string, pkg?: string) => {
      const files: Record<string, string> = { 'web/vite.config.ts': vite };
      if (pkg) files['web/package.json'] = pkg;
      return check(await pf(m, { cwd: await project({ files }) }), 'project.vite-base');
    };
    expect((await base(SCAFFOLD_VITE)).status).toBe('ok');
    const slash = await base(`export default { base: '/', plugins: [] };`);
    expect(slash).toMatchObject({ status: 'fail', fix: expect.stringContaining("base: './'") });
    expect(slash.message).toContain("'/'");
    expect((await base(`export default { base: "/app/" };`)).status).toBe('fail');
    expect((await base(`export default {\n  // base: './',\n  plugins: [],\n};`)).status).toBe('fail');
    expect((await base(`export default { base: process.env.BASE };`)).status).toBe('warn');
    expect((await base(`export default {};`, '{"scripts":{"build":"tsc && vite build --base ./"}}')).status).toBe('ok');
    expect((await base(`export default {};`, '{"scripts":{"build":"vite build --base=/x/"}}')).status).toBe('fail');
  });

  it('no vite config fails', async () => {
    const root = await project();
    rmSync(join(root, 'web', 'vite.config.ts'));
    expect(check(await pf(machine(), { cwd: root }), 'project.vite-base').status).toBe('fail');
    expect(resolveViteBase(join(root, 'web'))).toEqual({ kind: 'no-config' });
  });

  it('web/dist/index.html with root-absolute URLs fails; relative ones pass', async () => {
    const m = machine();
    const bad = await project({ files: { 'web/dist/index.html': '<script type="module" src="/assets/index-abc.js"></script><link href="./a.css">' } });
    const c = check(await pf(m, { cwd: bad }), 'project.dist');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('/assets/index-abc.js');
    const good = await project({ files: { 'web/dist/index.html': '<script type="module" src="./assets/index-abc.js"></script><a href="https://x/">x</a>' } });
    expect(check(await pf(m, { cwd: good }), 'project.dist').status).toBe('ok');
    expect(rootAbsoluteUrls(`<img src=/x.png><a href='//cdn/x'>`)).toEqual(['/x.png', '//cdn/x']);
  });

  it('a taken dev port warns (fails with --dev); --port overrides the marker', async () => {
    const m = machine();
    const server: Server = createServer();
    const port = await new Promise<number>((res) => server.listen(0, '127.0.0.1', () => res((server.address() as { port: number }).port)));
    try {
      if (port < 1024) return;
      const root = await project({ devPort: port });
      const c = check(await pf(m, { cwd: root }), 'project.dev-port');
      expect(c).toMatchObject({ status: 'warn', message: expect.stringContaining(`Port ${port} is in use`) });
      expect(check(await pf(m, { cwd: root, dev: true }), 'project.dev-port').status).toBe('fail');
      const free = await ephemeralPort();
      expect(check(await pf(m, { cwd: root, dev: true, port: free }), 'project.dev-port')).toMatchObject({ status: 'ok', message: expect.stringContaining(String(free)) });
    } finally {
      await new Promise((r) => server.close(r));
    }
  });
});

describe('read-only', () => {
  /** Every path under `dir` with its size and mtime. */
  function snapshot(dir: string): string[] {
    const out: string[] = [];
    const walk = (d: string) => {
      for (const e of readdirSync(d, { withFileTypes: true })) {
        const p = join(d, e.name);
        const s = statSync(p);
        out.push(`${p} ${s.size} ${s.mtimeMs} ${s.mode}`);
        if (e.isDirectory()) walk(p);
      }
    };
    walk(dir);
    return out.sort();
  }

  it('changes nothing in TAKX or the project, even with failures', async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { name: 'plugin.takx-reactive-runtime-0.1.0-dev.jar', build: 'dev' });
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.old-1.0.0.jar', { bridge: '0.1.0' });
    const root = await project({ files: { 'web/dist/index.html': '<script src="/a.js"></script>' } });
    const before = [snapshot(m.takx.home), snapshot(root)];
    const r = await pf(m, { cwd: root, dev: true });
    expect(r.ok).toBe(false);
    expect([snapshot(m.takx.home), snapshot(root)]).toEqual(before);
  });
});

describe('jar reader: bounded reads of other plugins (review #193)', () => {
  it('a zip-bomb manifest (half a megabyte inflating to 512 MiB) stops at the cap: unknown, fast, bounded memory', { timeout: 30_000 }, () => {
    const dir = tempDir();
    const bomb = deflateBomb(512);
    // The declared size lies small, so only the inflate cap stops it.
    const p = join(dir, 'plugin.bomb-1.jar');
    writeFileSync(p, zipBytes({ 'META-INF/MANIFEST.MF': { deflated: bomb, size: 100 }, 'dev/atakreactive/takx/bridge/TakxBridge.class': 'x' }));
    const rss = process.memoryUsage().rss;
    const t0 = Date.now();
    expect(readPluginBridge(p)).toMatchObject({ version: 'unknown', versionFrom: 'none' });
    expect(Date.now() - t0).toBeLessThan(5_000);
    expect(process.memoryUsage().rss - rss).toBeLessThan(128 * 1024 * 1024);
    withJar(p, (jar) => expect(() => jar.read('META-INF/MANIFEST.MF', { maxBytes: SMALL_ENTRY_MAX })).toThrow(EntryTooLargeError));
    // A bomb BridgeBuildInfo is unknown too; a bomb class beside a readable stamp leaves the stamp's version.
    const q = join(dir, 'plugin.bomb-2.jar');
    writeFileSync(q, zipBytes({ 'META-INF/MANIFEST.MF': 'Manifest-Version: 1.0\r\n\r\n', 'dev/atakreactive/takx/bridge/BridgeBuildInfo.class': { deflated: bomb, size: 300 } }));
    expect(readPluginBridge(q)).toMatchObject({ version: 'unknown' });
    const s = join(dir, 'plugin.bomb-3.jar');
    writeFileSync(s, zipBytes({ 'META-INF/MANIFEST.MF': 'TAKX-Reactive-Version: 0.2.0\r\n\r\n', 'dev/atakreactive/takx/bridge/BridgeBuildInfo.class': { deflated: bomb, size: 300 } }));
    expect(readPluginBridge(s)).toMatchObject({ version: '0.2.0', versionFrom: 'manifest' });
    // And through preflight's classification: legacy plugins of unknown version, nothing thrown. A bomb class in the
    // class-string scan is skipped too.
    writeFileSync(join(dir, 'plugin.bomb-4.jar'), zipBytes({ 'com/acme/Plugin.class': { deflated: bomb, size: 300 } }));
    const t1 = Date.now();
    const { plugins } = classifyPlugins(dir);
    expect(Date.now() - t1).toBeLessThan(10_000);
    expect(plugins.map((x) => [x.file.slice(dir.length + 1), x.model, x.takxReactiveVersion])).toEqual([
      ['plugin.bomb-1.jar', 'legacy', null],
      ['plugin.bomb-2.jar', 'legacy', null],
      ['plugin.bomb-3.jar', 'legacy', '0.2.0'],
      ['plugin.bomb-4.jar', 'none', null],
    ]);
  });

  it('declared sizes over the cap, or data past the end of the file, are refused before anything is allocated', () => {
    const dir = tempDir();
    const big = join(dir, 'big.jar');
    writeFileSync(big, zipBytes({ 'META-INF/MANIFEST.MF': { deflated: deflateRawSync(Buffer.from('A: b\r\n')), size: 0xfffffff0 } }));
    withJar(big, (jar) => {
      expect(() => jar.read('META-INF/MANIFEST.MF', { maxBytes: SMALL_ENTRY_MAX })).toThrow(EntryTooLargeError);
      expect(jar.read('META-INF/MANIFEST.MF')?.toString()).toBe('A: b\r\n'); // uncapped reads (our own jars) unchanged
    });
    const cut = join(dir, 'cut.jar');
    const z = zipBytes({ 'a.txt': 'hello world' }, { store: true });
    z.writeUInt32LE(0xfffffff0, 18); // local header compressed size
    // Central directory compressed size (first entry, offset after the local header + name + data).
    const cen = z.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]));
    z.writeUInt32LE(0xfffffff0, cen + 20);
    writeFileSync(cut, z);
    withJar(cut, (jar) => expect(() => jar.read('a.txt')).toThrow('runs past the end of the file'));
  });
});

describe('jar reader', () => {
  it('reads stored and deflated entries and a manifest with continuation lines', () => {
    const dir = tempDir();
    for (const store of [false, true]) {
      const p = join(dir, `t-${store}.jar`);
      writeFileSync(p, zipBytes({ 'META-INF/MANIFEST.MF': 'Manifest-Version: 1.0\r\nImplementation-Vers\r\n ion-Long: 0.1.0\r\n\r\nName: x\r\nA: b\r\n', 'a/b.txt': 'hello' }, { store }));
      withJar(p, (jar) => {
        expect(jar.entries.map((e) => e.name)).toEqual(['META-INF/MANIFEST.MF', 'a/b.txt']);
        expect(jar.read('a/b.txt')?.toString()).toBe('hello');
        expect(jar.read('missing')).toBeNull();
      });
    }
    expect(parseManifest('A: 1\r\nB: lo\r\n ng\r\n\r\nC: 3')).toEqual({ A: '1', B: 'long' });
    expect(classFileStrings(classWithStrings(['0.1.0']))).toContain('0.1.0');
  });
});

describe('takx-reactive preflight (the built CLI)', () => {
  function cliEnv(m: Machine) {
    return { PATH: [m.nodeBin, process.env.PATH].join(delimiter), JAVA_HOME: m.jdk };
  }

  it.skipIf(POSIX_STUBS)('exit 0 when nothing fails; --json prints the results on stdout only', () => {
    const m = machine();
    const r = runCli(['preflight', '--json'], { takx: m.takx, env: cliEnv(m) });
    expect(r.stderr).toMatch(/^takx-reactive v/);
    expect(r.status, r.stderr).toBe(0);
    const json = JSON.parse(r.stdout) as PreflightResult;
    expect(json.ok).toBe(true);
    expect(json.takx?.version).toBe('5.8.0');
    expect(json.checks.find((c) => c.id === 'host.present')?.status).toBe('ok');
    expect(r.stderr).toContain('Not in a takx-reactive project: machine checks only.');
    expect(r.stderr).toContain('Preflight passed (0 failed, 0 warnings).');
  });

  it.skipIf(POSIX_STUBS)('exit 1 on a failure, with the fix printed; warnings alone exit 0', () => {
    const m = machine({ host: false });
    const r = runCli(['preflight'], { takx: m.takx, env: cliEnv(m) });
    expect(r.status).toBe(1);
    expect(r.stdout).toBe('');
    expect(r.stderr).toContain('✗ JavaFX host: No plugin.takx-reactive-javafx-*.jar');
    expect(r.stderr).toContain('  Fix: `takx-reactive install-runtime` downloads, checks and installs it (plugin.takx-reactive-javafx-');
    expect(r.stderr).toContain('Preflight failed (1 failed');

    writeHostJar(m.takx.pluginsDir);
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.old-1.0.0.jar', { bridge: '0.2.0' });
    const w = runCli(['preflight'], { takx: m.takx, env: cliEnv(m) });
    expect(w.status, w.stderr).toBe(0);
    expect(w.stderr).toContain('⚠ takx-reactive 0.1/0.2 plugins');
    expect(w.stderr).toContain('Preflight passed (0 failed, 1 warning).');
  });

  // The built CLI is two process spawns: an explicit timeout, not the default (#175).
  it.skipIf(POSIX_STUBS)('--json carries the split-model checks and the classified plugins; --help describes them (#307)', { timeout: 60_000 }, () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.2.0' });
    writeLegacyPluginJar(m.takx.pluginsDir, 'plugin.old-1.0.0.jar', { bridge: '0.2.0' });
    writeBundledPluginJar(m.takx.pluginsDir, 'plugin.devjar-1.0.0.jar', { runtimeBuild: 'dev' });
    const r = runCli(['preflight', '--json'], { takx: m.takx, env: cliEnv(m) });
    expect(r.status, r.stderr).toBe(1);
    const json = JSON.parse(r.stdout) as PreflightResult;
    expect(json.checks.find((c) => c.id === 'runtime.legacy')).toMatchObject({ status: 'fail' });
    expect(json.checks.find((c) => c.id === 'plugins.legacy')).toMatchObject({ status: 'warn', message: expect.stringContaining('plugin.old-1.0.0.jar (takx-reactive 0.2.0)') });
    expect(json.checks.find((c) => c.id === 'plugins.devBuild')).toMatchObject({ status: 'warn' });
    expect(json.legacyRuntimes).toEqual(['plugin.takx-reactive-runtime-0.2.0.jar']);
    expect(json.plugins.map((p) => p.model).sort()).toEqual(['bundled', 'legacy', 'none']);

    const h = runCli(['preflight', '--help']);
    expect(h.status).toBe(0);
    for (const s of ['JavaFX host', 'TAKX-Reactive-Model: bundled', 'plugin.takx-reactive-runtime-*.jar', 'takx-runtime-*.jar', 'rebuild them on 0.3']) expect(h.stdout).toContain(s);
  });

  // A built-CLI spawn (these two also run on Windows): an explicit timeout, like the one above (#175).
  it('a missing TAKX fails (the kit points TAKX_HOME at a missing temp path)', { timeout: 60_000 }, () => {
    const m = machine();
    const r = runCli(['preflight', '--json'], { env: cliEnv(m) });
    expect(r.status).toBe(1);
    expect(JSON.parse(r.stdout).checks[0]).toMatchObject({ id: 'takx.install', status: 'fail' });
  });

  it('the test guard still refuses /opt/TAKX', { timeout: 60_000 }, () => {
    const r = runCli(['preflight', '--takx', '/opt/TAKX']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('Test guard');
  });

  it.skipIf(POSIX_STUBS)('runs project checks from inside a project', async () => {
    const m = machine();
    const root = await project();
    const r = runCli(['preflight', '--json'], { takx: m.takx, cwd: join(root, 'web'), env: cliEnv(m) });
    expect(r.status, r.stderr).toBe(0);
    expect(JSON.parse(r.stdout).project.root).toBe(root);
  });
});
