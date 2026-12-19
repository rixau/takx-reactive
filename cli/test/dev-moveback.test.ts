// `takx-reactive dev` after an install that couldn't move the plugin's previous jar back (#337): TAKX stays stopped,
// as `build --install` and `install-runtime` leave it (#201). Run in-process, so `install()` can be given file
// operations that fail on purpose; everything else (the stub ./gradlew, the fake TAKX) is the same kit as dev.test.ts.
import { spawnSync } from 'node:child_process';
import { renameSync } from 'node:fs';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { InstallOptions } from '../src/takx/install';

const failing = vi.hoisted(() => ({ pluginsDir: null as string | null }));

vi.mock(import('../src/takx/install'), async (importOriginal) => {
  const actual = await importOriginal();
  return {
    ...actual,
    // While failing.pluginsDir is set: moving a jar out works, the copy fails, and moving it back into plugins/ fails.
    install: (jar: string, opts: InstallOptions) => {
      const pd = failing.pluginsDir;
      if (!pd) return actual.install(jar, opts);
      const enospc = () => Object.assign(new Error('ENOSPC: no space left on device'), { code: 'ENOSPC' });
      return actual.install(jar, {
        ...opts,
        fs: {
          moveFile: (from, to) => {
            if (to.startsWith(`${pd}/`)) throw enospc();
            renameSync(from, to);
          },
          copyFile: () => {
            throw enospc();
          },
        },
      });
    },
  };
});

const { dev } = await import('../src/commands/dev');
const { CliError } = await import('../src/lib/errors');
const { createLogger } = await import('../src/lib/log');
const { makeFakeJdk } = await import('./fixtures/toolchain');
const { bundledManifest, cleanEnv, cleanupAll, freePort, makeBuildableProject, makeFakeTakx, writeTree } = await import('./testkit');

afterEach(() => {
  failing.pluginsDir = null;
  cleanupAll();
});

const ID = 'com.acme.map';
const JAR = `plugin.${ID}-0.1.0.jar`;
const HOST = 'plugin.takx-reactive-javafx-1.0.0.jar';

describe('dev: an install that fails and cannot move the previous jar back (#337)', () => {
  it('TAKX is not started again; the error gives the command that puts the jar back', async () => {
    const p = makeBuildableProject({ pluginId: ID, manifest: bundledManifest(ID, 'dev') });
    writeTree(p.root, {
      'takx-reactive.json': JSON.stringify({ schemaVersion: 1, pluginId: ID, devPort: freePort() }),
      'src/main/java/com/acme/map/MapPlugin.java': 'class MapPlugin {}',
      'web/package.json': '{"name":"w","private":true,"type":"module"}',
      'web/index.html': '<!doctype html><html><head></head><body><h1>one</h1></body></html>',
      'web/vite.config.mjs': "export default { base: './', server: { host: '127.0.0.1', strictPort: true } };\n",
    });
    const takx = makeFakeTakx();
    takx.addHost();
    const env = cleanEnv({ takx, env: { JAVA_HOME: makeFakeJdk() } });
    const lines: string[] = [];
    const sink = { write: (s: string) => (lines.push(s), true) };
    const log = createLogger(sink, sink, { NO_COLOR: '1' });
    const flags = { yes: true, force: false, rebuild: true, autostart: false, 'no-autostart': true } as Parameters<typeof dev.run>[0]['flags'];
    const runDev = () => dev.run({ flags, positionals: ['install'], cwd: p.root, env, log });

    // A first dev install, as usual: the dev jar goes in, TAKX runs with it.
    await takx.start();
    expect(await runDev()).toBe(0);
    expect(takx.plugins()).toEqual([JAR, HOST]);
    expect(takx.jvmPids()).toHaveLength(1);

    // The next one moves that jar out, fails on the copy, and can't move it back.
    failing.pluginsDir = takx.pluginsDir;
    lines.length = 0;
    let err: InstanceType<typeof CliError> | undefined;
    try {
      await runDev();
    } catch (e) {
      err = e as InstanceType<typeof CliError>;
    }
    expect(err).toBeInstanceOf(CliError);
    expect(err!.message).toMatch(/Can't copy .*ENOSPC.*moving a jar back into .* failed too/);
    expect(takx.plugins()).toEqual([HOST]);
    expect(takx.jvmPids()).toEqual([]); // stopped for the install, and not started again
    const out = lines.join('');
    expect(out).toMatch(/Stopped TAKX[^]*TAKX was not started again: the failed install moved 1 jar out of .+ and couldn't put it back \(plugin\.com\.acme\.map-0\.1\.0\.jar\), so TAKX would run without the plugin\./);
    expect(out).not.toMatch(/Starting TAKX/);
    const mv = err!.hint!.split('\n').slice(1).map((l) => l.trim());
    expect(mv).toHaveLength(1);
    expect(mv[0]).toMatch(new RegExp(`^mv \\S+/replaced/[^/]+/${JAR.replace(/\./g, '\\.')} '${takx.pluginsDir}/'$`));
    // The printed command puts the jar back.
    expect(spawnSync('sh', ['-c', mv[0]!]).status).toBe(0);
    expect(takx.plugins()).toEqual([JAR, HOST]);
  }, 60_000);
});
