import { chmodSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createServer, type Server } from 'node:net';
import { delimiter, join } from 'node:path';
import { deflateRawSync } from 'node:zlib';
import { afterAll, describe, expect, it } from 'vitest';
import { runPreflight, type CheckResult, type PreflightOptions, type PreflightResult } from '../src/preflight';
import { classFileStrings, classStringConstants, EntryTooLargeError, parseManifest, SMALL_ENTRY_MAX, withJar } from '../src/preflight/jar';
import { resolveViteBase, rootAbsoluteUrls } from '../src/preflight/project';
import {
  checkCompatibility,
  incompatiblePlugins,
  listMavenRuntimeJars,
  pluginsByBridgeLine,
  readPluginBridge,
  readRuntimeJar,
  takxRuntimeName,
} from '../src/preflight/runtime';
import { parseJavaVersion } from '../src/preflight/toolchain';
import { TEST_ROOT_ENV } from '../src/lib/takxHome';
import {
  classWithConstants,
  classWithStrings,
  deflateBomb,
  JAVAC_BRIDGE_BUILD_INFO_0_2_0,
  writeBridgePluginJar,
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

/** A healthy machine: fake TAKX 5.8.0 with a release runtime 0.1.0, JDK 17 via JAVA_HOME, Node 22 on PATH. */
function machine(o: { runtime?: boolean; jdk?: string; nodeBin?: string; env?: NodeJS.ProcessEnv } = {}): Machine {
  const takx = makeFakeTakx();
  if (o.runtime !== false) writeRuntimeJar(takx.pluginsDir);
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
/** Failed runtime and plugin checks (machine-independent, unlike `r.ok`). */
const runtimeFails = (r: PreflightResult) => r.checks.filter((c) => c.status === 'fail' && /^(?:runtime|plugins)\./.test(c.id)).map((c) => c.id);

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
      'runtime.present',
      'runtime.compatible',
      'runtime.build',
      'plugins.bridgeVersion',
      'plugins.javafx',
    ]);
    expect(r.ok).toBe(true);
    expect(r.runtime).toMatchObject({ version: '0.1.0', build: 'release', versionFrom: 'manifest' });
    expect(check(r, 'runtime.compatible').message).toContain('not in a project');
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
    expect(check(r, 'runtime.present').status).toBe('ok');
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

describe('runtime plugin', () => {
  it('none fails (none with --dev warns: dev installs one)', async () => {
    const m = machine({ runtime: false });
    const c = check(await pf(m), 'runtime.present');
    expect(c.status).toBe('fail');
    expect(c.fix).toContain('plugin.takx-reactive-runtime-');
    expect(check(await pf(m, { dev: true }), 'runtime.present').status).toBe('warn');
  });

  it('two runtime jars fail, release + dev names included (#71: one install name)', async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { name: 'plugin.takx-reactive-runtime-0.1.0-dev.jar', build: 'dev' });
    for (const dev of [false, true]) {
      const r = await pf(m, { dev });
      const c = check(r, 'runtime.present');
      expect(c.status).toBe('fail');
      expect(c.message).toContain('plugin.takx-reactive-runtime-0.1.0-dev.jar');
      expect(c.message).toContain('plugin.takx-reactive-runtime-0.1.0.jar');
      expect(has(r, 'runtime.compatible')).toBe(false);
      expect(has(r, 'plugins.bridgeVersion')).toBe(false);
    }
  });

  it('two runtime jars: the reason is the ambiguous @PluginDependency, and the fix is to replace, never add (#148)', async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.1.1' });
    const c = check(await pf(m), 'runtime.present');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('@PluginDependency("plugin.takx-reactive-runtime")');
    expect(c.message).toContain('ambiguous');
    expect(c.message).toContain('every plugin that depends on the runtime fails to deploy');
    expect(c.message).not.toContain('OpenJFX twice');
    expect(c.fix).toContain('Replace a runtime, never add one beside it');
  });

  it('a runtime file that is not a jar fails', async () => {
    const m = machine({ runtime: false });
    writeFileSync(join(m.takx.pluginsDir, 'plugin.takx-reactive-runtime-0.1.0.jar'), 'not a jar');
    expect(check(await pf(m), 'runtime.present')).toMatchObject({ status: 'fail', message: expect.stringContaining("isn't a readable jar") });
  });

  it('reads the version from RuntimeBuildInfo when the manifest has none', async () => {
    const dir = tempDir();
    const p = writeRuntimeJar(dir, { version: null, buildInfoVersion: '0.1.4', name: 'r.jar' });
    expect(readRuntimeJar(p)).toMatchObject({ version: '0.1.4', versionFrom: 'RuntimeBuildInfo', build: 'release' });
    const q = writeRuntimeJar(dir, { version: null, build: null, name: 'q.jar' });
    expect(readRuntimeJar(q)).toMatchObject({ version: 'unknown', versionFrom: 'none', build: 'unknown' });
  });
});

describe('runtime under its Maven Central name (#148)', () => {
  it('the only runtime: fails, says why, and the fix renames it to the TAKX name; --dev warns (dev installs one)', async () => {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.1.0.jar' });
    const r = await pf(m);
    const c = check(r, 'runtime.mavenName');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('takx-runtime-0.1.0.jar');
    expect(c.message).toContain(`can't resolve @PluginDependency("plugin.takx-reactive-runtime")`);
    expect(c.message).toContain('every plugin that depends on the runtime fails to deploy');
    expect(c.fix).toBe("Rename takx-runtime-0.1.0.jar to plugin.takx-reactive-runtime-0.1.0.jar (move it, don't copy it), or run `takx-reactive install-runtime`, which installs the runtime under that name and moves takx-runtime-0.1.0.jar out.");
    // runtime.present still fails, and points at the Maven-named file.
    expect(check(r, 'runtime.present')).toMatchObject({ status: 'fail', message: expect.stringContaining('takx-runtime-0.1.0.jar is there under its Maven Central name') });
    expect(r.ok).toBe(false);
    expect(check(await pf(m, { dev: true }), 'runtime.mavenName').status).toBe('warn');
  });

  it('the dev runtime under its Maven name (takx-runtime-dev-<v>.jar) is caught too, and renamed to the same TAKX name', async () => {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-dev-0.2.0.jar', version: '0.2.0', build: 'dev' });
    const c = check(await pf(m), 'runtime.mavenName');
    expect(c.status).toBe('fail');
    expect(c.fix).toContain('Rename takx-runtime-dev-0.2.0.jar to plugin.takx-reactive-runtime-0.2.0.jar');
  });

  it('beside a correctly named runtime: warns (an unused module, ~86 MB unpacked on every start); the fix removes it, not renames it', async () => {
    const m = machine();
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.1.0.jar' });
    const r = await pf(m);
    const c = check(r, 'runtime.mavenName');
    expect(c.status).toBe('warn');
    expect(c.message).toContain('separate module nothing depends on');
    expect(c.message).toContain('86 MB');
    expect(c.fix).toContain('Remove takx-runtime-0.1.0.jar');
    expect(c.fix).toContain("don't rename it");
    expect(check(r, 'runtime.present').status).toBe('ok');
    // It bundles OpenJFX like any runtime: not reported as another plugin bundling JavaFX.
    expect(check(r, 'plugins.javafx').status).toBe('ok');
    expect(runtimeFails(r)).toEqual([]); // not r.ok: on Windows the JDK and Node checks are the real ones
  });

  it('several Maven-named runtimes and no TAKX-named one: rename one, remove the others', async () => {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.1.0.jar' });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.1.1.jar' });
    const c = check(await pf(m), 'runtime.mavenName');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('takx-runtime-0.1.0.jar, takx-runtime-0.1.1.jar');
    expect(c.fix).toContain('remove the others');
  });

  it('Maven classifier artifacts (-sources, -javadoc) and Maven-named files without the runtime classes are not the runtime (review #193)', async () => {
    const m = machine({ runtime: false });
    writePluginJar(m.takx.pluginsDir, 'takx-runtime-0.2.0-sources.jar', ['dev/atakreactive/takx/runtime/ReactiveRuntime.java']);
    // Even holding the classes, a classifier name is never advised as a rename target.
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.2.0-javadoc.jar' });
    writePluginJar(m.takx.pluginsDir, 'takx-runtime-0.3.0.jar'); // the runtime's name, not its classes
    writeFileSync(join(m.takx.pluginsDir, 'takx-runtime-dev-0.3.0.jar'), 'not a jar');
    const r = await pf(m);
    expect(has(r, 'runtime.mavenName')).toBe(false);
    expect(check(r, 'runtime.present').message).not.toContain('Maven Central name');
    expect(listMavenRuntimeJars(m.takx.pluginsDir)).toEqual([]);
    expect(takxRuntimeName('takx-runtime-0.2.0-sources.jar')).toBeNull();
    expect(takxRuntimeName('takx-runtime-0.2.0-javadoc.jar')).toBeNull();
    expect(takxRuntimeName('takx-runtime-dev-0.2.0-SNAPSHOT.jar')).toBe('plugin.takx-reactive-runtime-0.2.0-SNAPSHOT.jar');
    // Beside them, the real one is still found alone.
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.2.0.jar' });
    expect(listMavenRuntimeJars(m.takx.pluginsDir)).toEqual(['takx-runtime-0.2.0.jar']);
    expect(check(await pf(m), 'runtime.mavenName').fix).toMatch(/^Rename takx-runtime-0\.2\.0\.jar to plugin\.takx-reactive-runtime-0\.2\.0\.jar \(move it, don't copy it\), or run `takx-reactive install-runtime`/);
  });

  it('not reported when there is none, nor for look-alikes', async () => {
    const m = machine();
    writePluginJar(m.takx.pluginsDir, 'takx-runtime-helper.jar');
    writePluginJar(m.takx.pluginsDir, 'plugin.takx-runtime-0.1.0.jar');
    expect(has(await pf(m), 'runtime.mavenName')).toBe(false);
  });
});

describe("other plugins' bridge against the installed runtime (#148)", () => {
  it('reads the bridge version: manifest (scaffold), else BridgeBuildInfo.VERSION (outside the scaffold), else unknown; no bridge is null', () => {
    const dir = tempDir();
    const scaffold = writeBridgePluginJar(dir, 'a.jar', { manifestVersion: '0.1.3' });
    expect(readPluginBridge(scaffold)).toEqual({ file: scaffold, version: '0.1.3', versionFrom: 'manifest', line: '0.1' });
    // The manifest wins over the class.
    expect(readPluginBridge(writeBridgePluginJar(dir, 'b.jar', { manifestVersion: '0.2.1', buildInfo: '0.1.0' }))).toMatchObject({ version: '0.2.1', versionFrom: 'manifest' });
    // TAKX_VERSION (5.8.0) comes first in the pool; VERSION is the field read.
    expect(readPluginBridge(writeBridgePluginJar(dir, 'c.jar', { buildInfo: '0.1.0' }))).toMatchObject({ version: '0.1.0', versionFrom: 'BridgeBuildInfo', line: '0.1' });
    // Real javac output.
    expect(readPluginBridge(writeBridgePluginJar(dir, 'd.jar', { buildInfo: JAVAC_BRIDGE_BUILD_INFO_0_2_0 }))).toMatchObject({ version: '0.2.0', versionFrom: 'BridgeBuildInfo' });
    // Bridge classes, no stamp anywhere (a source build): unknown.
    expect(readPluginBridge(writeBridgePluginJar(dir, 'e.jar'))).toMatchObject({ version: 'unknown', versionFrom: 'none', line: null });
    // A malformed BridgeBuildInfo: unknown, not a throw.
    expect(readPluginBridge(writeBridgePluginJar(dir, 'f.jar', { buildInfo: Buffer.from('nope') }))).toMatchObject({ version: 'unknown' });
    // A stamp alone counts as the bridge (the scaffold merges it).
    expect(readPluginBridge(writeBridgePluginJar(dir, 'g.jar', { manifestVersion: '0.1.0', bridgeClasses: false }))).toMatchObject({ version: '0.1.0' });
    expect(readPluginBridge(writePluginJar(dir, 'h.jar'))).toBeNull();
    expect(() => readPluginBridge(join(dir, 'missing.jar'))).toThrow();
  });

  it('class constants are read by field, from synthetic and javac-built classes', () => {
    expect(classStringConstants(JAVAC_BRIDGE_BUILD_INFO_0_2_0)).toEqual({ VERSION: '0.2.0', TAKX_VERSION: '5.8.0' });
    expect(classStringConstants(classWithConstants({ VERSION: '1.2.3', TAKX_VERSION: '5.8.0' }, { poolOrder: ['TAKX_VERSION', 'VERSION'] }))).toEqual({ VERSION: '1.2.3', TAKX_VERSION: '5.8.0' });
    expect(() => classStringConstants(Buffer.from('nope'))).toThrow('not a class file');
  });

  it('pluginsByBridgeLine groups bridge plugins by major.minor, skipping runtimes, plugins without the bridge and non-jars', () => {
    const dir = tempDir();
    writeRuntimeJar(dir);
    writeRuntimeJar(dir, { name: 'takx-runtime-0.1.0.jar' });
    writePluginJar(dir, 'plugin.plain-1.0.0.jar');
    writeFileSync(join(dir, 'plugin.broken-1.jar'), 'nope');
    writeBridgePluginJar(dir, 'plugin.a-1.jar', { manifestVersion: '0.1.3' });
    writeBridgePluginJar(dir, 'plugin.b-1.jar', { buildInfo: '0.1.0' });
    writeBridgePluginJar(dir, 'plugin.c-1.jar', { manifestVersion: '0.2.0' });
    writeBridgePluginJar(dir, 'plugin.d-1.jar');
    const g = pluginsByBridgeLine(dir);
    const names = (k: string) => g.get(k)?.map((p) => p.file.slice(dir.length + 1));
    expect([...g.keys()].sort()).toEqual(['0.1', '0.2', 'unknown']);
    expect(names('0.1')).toEqual(['plugin.a-1.jar', 'plugin.b-1.jar']);
    expect(names('0.2')).toEqual(['plugin.c-1.jar']);
    expect(names('unknown')).toEqual(['plugin.d-1.jar']);
    const inc = incompatiblePlugins(dir, '0.2.4');
    expect(inc.mismatched.map((x) => x.plugin.version)).toEqual(['0.1.3', '0.1.0']);
    expect(inc.compatible.map((x) => x.version)).toEqual(['0.2.0']);
    expect(inc.skipped.map((x) => x.version)).toEqual(['unknown']);
  });

  it('warns, listing each installed plugin whose bridge major.minor differs from the runtime, scaffold-built or not', async () => {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.2.0' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.scaffold-1.0.0.jar', { manifestVersion: '0.1.3' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.outside-1.0.0.jar', { buildInfo: '0.1.0' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.fine-1.0.0.jar', { manifestVersion: '0.2.5' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.source-1.0.0.jar');
    const r = await pf(m);
    const c = check(r, 'plugins.bridgeVersion');
    expect(c.status).toBe('warn');
    expect(c.message).toContain('plugin.outside-1.0.0.jar (bridge 0.1.0), plugin.scaffold-1.0.0.jar (bridge 0.1.3)');
    expect(c.message).toContain('the installed runtime 0.2.0 (0.2.x)');
    expect(c.message).not.toContain('plugin.fine-1.0.0.jar');
    expect(c.message).not.toContain('plugin.other-1.0.0.jar'); // no bridge
    expect(c.message).toContain('1 with an unknown bridge version skipped (plugin.source-1.0.0.jar)');
    expect(c.fix).toContain('Rebuild those plugins against takx-reactive 0.2.x');
    expect(runtimeFails(r)).toEqual([]); // a warning: other plugins don't stop this project's dev or install
  });

  it('ok when every bridge plugin matches, when none bundles it, or when the runtime version is unknown', async () => {
    const m = machine();
    expect(check(await pf(m), 'plugins.bridgeVersion')).toMatchObject({ status: 'ok', message: 'no other plugin bundles the bridge' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.a-1.jar', { manifestVersion: '0.1.9' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.b-1.jar', { buildInfo: '0.1.0' });
    expect(check(await pf(m), 'plugins.bridgeVersion')).toMatchObject({ status: 'ok', message: expect.stringContaining('2 plugins bundle the bridge, all 0.1.x') });

    const u = machine({ runtime: false });
    writeRuntimeJar(u.takx.pluginsDir, { version: null, build: 'release' });
    writeBridgePluginJar(u.takx.pluginsDir, 'plugin.a-1.jar', { manifestVersion: '0.9.0' });
    expect(check(await pf(u), 'plugins.bridgeVersion')).toMatchObject({ status: 'ok', message: expect.stringContaining('runtime version unknown') });
  });

  it('under --dev in a project, compares against the runtime dev installs (the project version), not the one it replaces (review #193)', async () => {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.1.0' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.new-1.jar', { manifestVersion: '0.2.1' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.old-1.jar', { manifestVersion: '0.1.0' });
    const root = await project({ version: '0.2.0' });

    const plain = check(await pf(m, { cwd: root }), 'plugins.bridgeVersion');
    expect(plain.message).toContain('the installed runtime 0.1.0 (0.1.x)');
    expect(plain.message).toContain('plugin.new-1.jar');
    expect(plain.message).not.toContain('plugin.old-1.jar');

    const dev = check(await pf(m, { cwd: root, dev: true }), 'plugins.bridgeVersion');
    expect(dev.status).toBe('warn');
    expect(dev.message).toContain("the dev runtime `dev` installs, 0.2.0 from the project's takxReactive.version (0.2.x)");
    expect(dev.message).toContain('plugin.old-1.jar (bridge 0.1.0)');
    expect(dev.message).not.toContain('plugin.new-1.jar');

    // dev installs a runtime even when none (or two) is installed, so the check still runs.
    const none = machine({ runtime: false });
    writeBridgePluginJar(none.takx.pluginsDir, 'plugin.old-1.jar', { manifestVersion: '0.1.0' });
    writeRuntimeJar(none.takx.pluginsDir, { name: 'plugin.takx-reactive-runtime-0.1.0.jar' });
    writeRuntimeJar(none.takx.pluginsDir, { name: 'plugin.takx-reactive-runtime-0.1.1.jar', version: '0.1.1' });
    expect(check(await pf(none, { cwd: root, dev: true }), 'plugins.bridgeVersion').message).toContain('plugin.old-1.jar');
    // Without a project version, --dev falls back to the installed runtime.
    expect(check(await pf(m, { dev: true }), 'plugins.bridgeVersion').message).toContain('the installed runtime 0.1.0');
  });

  it('not run without exactly one readable runtime', async () => {
    const m = machine({ runtime: false });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.a-1.jar', { manifestVersion: '0.1.0' });
    expect(has(await pf(m), 'plugins.bridgeVersion')).toBe(false);
  });
});

describe('runtime compatibility with the project bridge', () => {
  async function compat(runtime: Parameters<typeof writeRuntimeJar>[1], bridge: string, dev = false) {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'plugin.takx-reactive-runtime-x.jar', ...runtime });
    return check(await pf(m, { cwd: await project({ version: bridge }), dev }), 'runtime.compatible');
  }

  it('same major.minor is ok, whatever the patch', async () => {
    expect((await compat({ version: '0.1.0' }, '0.1.0')).status).toBe('ok');
    expect((await compat({ version: '0.1.7' }, '0.1.0')).status).toBe('ok');
    expect((await compat({ version: '0.1.0' }, '0.1.3')).status).toBe('ok');
  });

  it('a minor mismatch fails, naming both versions and the fix; with --dev it warns (dev installs a matching one)', async () => {
    const c = await compat({ version: '0.1.4' }, '0.2.0');
    expect(c.status).toBe('fail');
    expect(c.message).toContain('0.2.0');
    expect(c.message).toContain('0.1.4');
    expect(c.fix).toContain('plugin.takx-reactive-runtime 0.2.x');
    expect((await compat({ version: '0.1.4' }, '0.2.0', true)).status).toBe('warn');
  });

  it('unknown on either side warns', async () => {
    expect((await compat({ version: null, build: 'release' }, '0.1.0')).status).toBe('warn');
    expect((await compat({ version: 'unknown' }, '0.1.0')).status).toBe('warn');
    const m = machine();
    const root = await project();
    writeFileSync(join(root, 'gradle.properties'), 'takxReactive.buildWeb=true\n');
    const c = check(await pf(m, { cwd: root }), 'runtime.compatible');
    expect(c).toMatchObject({ status: 'warn', fix: expect.stringContaining('takxReactive.version') });
  });

  it('mirrors RuntimeCompatibility.check', () => {
    expect(checkCompatibility('0.1.0-rc.1', '0.1.0').status).toBe('compatible');
    expect(checkCompatibility('1.2', '1.2.9').status).toBe('compatible');
    expect(checkCompatibility('0.10.0', '0.1.0').status).toBe('incompatible');
    expect(checkCompatibility('1.1.0', '0.1.0').status).toBe('incompatible');
    expect(checkCompatibility('mock', '0.1.0').status).toBe('incompatible');
    expect(checkCompatibility('1', '0.1.0').status).toBe('incompatible');
    expect(checkCompatibility(null, '0.1.0').status).toBe('skipped');
    expect(checkCompatibility('0.1.0', 'unknown').status).toBe('skipped');
  });
});

describe('runtime build (release or dev)', () => {
  async function build(stamp: string | null, dev: boolean) {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { build: stamp });
    return check(await pf(m, { dev }), 'runtime.build');
  }

  it('release: ok, but --dev warns that dev will install the dev runtime', async () => {
    expect((await build('release', false)).status).toBe('ok');
    expect(await build('release', true)).toMatchObject({ status: 'warn', fix: expect.stringContaining('takx-reactive dev') });
  });

  it('dev: warns (never field it), ok with --dev', async () => {
    expect(await build('dev', false)).toMatchObject({ status: 'warn', fix: expect.stringContaining('takx-reactive dev --restore-runtime') });
    expect((await build('dev', true)).status).toBe('ok');
  });

  it('no stamp warns', async () => {
    expect((await build(null, false)).status).toBe('warn');
  });
});

describe('other plugins bundling JavaFX', () => {
  it("warns for a plugin with javafx classes or a nested javafx jar, not for the runtime's own copy", async () => {
    const m = machine();
    expect(check(await pf(m), 'plugins.javafx').status).toBe('ok'); // the runtime fixture bundles lib/javafx-*.jar
    writePluginJar(m.takx.pluginsDir, 'plugin.fxy-1.0.0.jar', ['javafx/scene/Node.class', 'com/sun/javafx/Foo.class']);
    writePluginJar(m.takx.pluginsDir, 'plugin.nested-1.0.0.jar', ['lib/javafx-base-21.jar']);
    const c = check(await pf(m), 'plugins.javafx');
    expect(c.status).toBe('warn');
    expect(c.message).toContain('plugin.fxy-1.0.0.jar (javafx/scene/Node.class, +1 more)');
    expect(c.message).toContain('plugin.nested-1.0.0.jar');
    expect(c.message).not.toContain('takx-reactive-runtime');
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
    // And through preflight: reported as skipped, nothing thrown.
    const r = pluginsByBridgeLine(dir);
    expect(r.get('unknown')?.length).toBe(2);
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
    expect(json.checks.find((c) => c.id === 'runtime.present')?.status).toBe('ok');
    expect(r.stderr).toContain('Not in a takx-reactive project: machine checks only.');
    expect(r.stderr).toContain('Preflight passed (0 failed, 0 warnings).');
  });

  it.skipIf(POSIX_STUBS)('exit 1 on a failure, with the fix printed; warnings alone exit 0', () => {
    const m = machine({ runtime: false });
    const r = runCli(['preflight'], { takx: m.takx, env: cliEnv(m) });
    expect(r.status).toBe(1);
    expect(r.stdout).toBe('');
    expect(r.stderr).toContain('✗ Runtime plugin: No plugin.takx-reactive-runtime-*.jar');
    expect(r.stderr).toContain('  Fix: Install plugin.takx-reactive-runtime-');
    expect(r.stderr).toContain('Preflight failed (1 failed');

    const w = runCli(['preflight', '--dev'], { takx: m.takx, env: cliEnv(m) });
    expect(w.status, w.stderr).toBe(0);
    expect(w.stderr).toContain('⚠ Runtime plugin');
  });

  // The built CLI is two process spawns: an explicit timeout, not the default (#175).
  it.skipIf(POSIX_STUBS)('--json includes the new runtime checks; --help describes them (#148)', { timeout: 60_000 }, () => {
    const m = machine({ runtime: false });
    writeRuntimeJar(m.takx.pluginsDir, { version: '0.2.0' });
    writeRuntimeJar(m.takx.pluginsDir, { name: 'takx-runtime-0.2.0.jar', version: '0.2.0' });
    writeBridgePluginJar(m.takx.pluginsDir, 'plugin.old-1.0.0.jar', { manifestVersion: '0.1.0' });
    const r = runCli(['preflight', '--json'], { takx: m.takx, env: cliEnv(m) });
    expect(r.status, r.stderr).toBe(0);
    const json = JSON.parse(r.stdout) as PreflightResult;
    expect(json.checks.find((c) => c.id === 'runtime.mavenName')).toMatchObject({ status: 'warn' });
    expect(json.checks.find((c) => c.id === 'plugins.bridgeVersion')).toMatchObject({ status: 'warn', message: expect.stringContaining('plugin.old-1.0.0.jar (bridge 0.1.0)') });

    const h = runCli(['preflight', '--help']);
    expect(h.status).toBe(0);
    for (const s of ['runtime.mavenName', 'plugins.bridgeVersion', 'never add one beside it', 'takx-runtime-<v>.jar']) expect(h.stdout).toContain(s);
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
