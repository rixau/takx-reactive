// The install model (cli/src/takx): install/backup against the fake TAKX install, and stop/start against the fake
// TAKX JVM. In process; test/setup.ts keeps every TAKX home inside the temp dir.
import { spawn, spawnSync, type ChildProcess } from 'node:child_process';
import { chmodSync, existsSync, readdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { CliError } from '../src/lib/errors';
import { createLogger, type Logger } from '../src/lib/log';
import { resolveTakxHome, TEST_ROOT_ENV } from '../src/lib/takxHome';
import { backupId, backupRoot, listBackups, moveFile, moveFile as moveFileReal, restoreHint, stateDir } from '../src/takx/backup';
import { countJarsOf, HOST_ID, install, jarPattern, parseJarName, restartAfterInstall, restoreBackup, RUNTIME_ID } from '../src/takx/install';
import { checkSessionLock, findRunning, launcherArgs, start, stop, systemdRun, SYSTEMD_RUN_ENV, unitEnvNames } from '../src/takx/process';
import { cleanupAll, makeFakeTakx, tempDir, waitFor } from './testkit';

afterEach(cleanupAll);

/** A CliError's message and hint, for matching. */
async function failure(p: Promise<unknown>): Promise<string> {
  try {
    await p;
  } catch (e) {
    expect(e).toBeInstanceOf(CliError);
    return `${(e as CliError).message}\n${(e as CliError).hint ?? ''}`;
  }
  throw new Error('expected a failure');
}

const sink = { write: () => true };
const quiet: Logger = createLogger(sink, sink, { NO_COLOR: '1' });

function setup(plugins: Record<string, string> = {}) {
  const fake = makeFakeTakx({ plugins });
  const state = tempDir('takx-cli-state-');
  const env: NodeJS.ProcessEnv = { TAKX_HOME: fake.home, XDG_STATE_HOME: state, TAKX_LOCK_FILE: join(state, 'lock') };
  const takx = resolveTakxHome({ env });
  return { fake, env, takx, state };
}

function newJar(name: string, content = name): string {
  const p = join(tempDir('takx-cli-jar-'), name);
  writeFileSync(p, content);
  return p;
}

describe('jar names', () => {
  it('matches only the given id, at any version', () => {
    const re = jarPattern('com.acme.map');
    for (const ok of ['plugin.com.acme.map-0.1.0.jar', 'plugin.com.acme.map-1.2.jar', 'plugin.com.acme.map-0.1.0-SNAPSHOT.jar', 'plugin.com.acme.map-2.0.0-rc.1.jar']) {
      expect(re.test(ok), ok).toBe(true);
    }
    for (const no of [
      'plugin.com.acme.map-extra-0.1.0.jar', // another plugin whose id starts with this one
      'plugin.com.acme.mapx-0.1.0.jar',
      'plugin.com.acme.map.jar',
      'plugin.com.acme.map-0.1.0.jar.bak',
      'plugin.comXacme.map-0.1.0.jar', // the dots are literal
      'xplugin.com.acme.map-0.1.0.jar',
    ]) {
      expect(re.test(no), no).toBe(false);
    }
    expect(parseJarName('plugin.a-1-0.1.0.jar', 'a')).toBeNull(); // id "a-1", not a version of "a"
    // Known ambiguity (documented): an id ending in -<n>.<n> reads as a version of the shorter id.
    expect(parseJarName('plugin.a-1.2-0.1.0.jar', 'a')).toEqual({ id: 'a', version: '1.2-0.1.0' });
    expect(parseJarName('plugin.a-1-0.1.0.jar', 'a-1')).toEqual({ id: 'a-1', version: '0.1.0' });
  });

  it('release and dev runtime names are the same family', () => {
    expect(parseJarName('plugin.takx-reactive-runtime-0.1.0.jar', RUNTIME_ID)?.version).toBe('0.1.0');
    expect(parseJarName('plugin.takx-reactive-runtime-0.1.0-dev.jar', RUNTIME_ID)?.version).toBe('0.1.0-dev');
    expect(parseJarName('plugin.takx-reactive-example-0.1.0.jar', RUNTIME_ID)).toBeNull();
  });
});

describe('install', () => {
  it('installs into an empty plugins/ and moves nothing', () => {
    const { fake, env, takx, state } = setup();
    const r = install(newJar('plugin.com.acme.map-0.1.0.jar'), { takx, id: 'com.acme.map', env });
    expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.1.0.jar']);
    expect(r.moved).toEqual([]);
    expect(r.backupDir).toBeNull();
    expect(existsSync(join(state, 'takx-reactive', 'replaced'))).toBe(false);
  });

  it('moves older versions (and a jar of the same name) to a backup outside TAKX, never deleting them', () => {
    const { fake, env, takx, state } = setup({
      'plugin.com.acme.map-0.0.9.jar': 'old 0.0.9',
      'plugin.com.acme.map-0.1.0.jar': 'old 0.1.0',
      'plugin.com.acme.map-0.1.0-SNAPSHOT.jar': 'snapshot',
    });
    const now = new Date('2026-11-30T02:37:09.123Z');
    const r = install(newJar('plugin.com.acme.map-0.1.0.jar', 'new 0.1.0'), { takx, id: 'com.acme.map', env, now });
    expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.1.0.jar']);
    expect(readFileSync(join(fake.pluginsDir, 'plugin.com.acme.map-0.1.0.jar'), 'utf-8')).toBe('new 0.1.0');
    const dir = join(state, 'takx-reactive', 'replaced', '2026-11-30T02-37-09Z');
    expect(r.backupDir).toBe(dir);
    expect(readdirSync(dir).sort()).toEqual(['backup.json', 'plugin.com.acme.map-0.0.9.jar', 'plugin.com.acme.map-0.1.0-SNAPSHOT.jar', 'plugin.com.acme.map-0.1.0.jar']);
    expect(readFileSync(join(dir, 'plugin.com.acme.map-0.1.0.jar'), 'utf-8')).toBe('old 0.1.0');
    expect(r.moved.map((m) => m.name)).toHaveLength(3);
    expect(dir.startsWith(fake.home)).toBe(false);

    const [rec] = listBackups(env);
    expect(rec).toMatchObject({ id: '2026-11-30T02-37-09Z', takxHome: fake.home, pluginsDir: fake.pluginsDir, reason: 'installing plugin.com.acme.map-0.1.0.jar' });
    expect(rec!.jars).toHaveLength(3);
    expect(restoreHint(rec!)[0]).toMatch(/^mv .*plugin\.com\.acme\.map-0\.0\.9\.jar '.*\/TAKX install\/plugins\/'$/);
  });

  it('leaves foreign jars alone: other plugins, ids sharing a prefix, the runtime, non-jars', () => {
    const foreign = {
      'plugin.cotinspector-0.3.0.jar': 'stock',
      'plugin.com.acme.map-extra-0.1.0.jar': 'another plugin',
      'plugin.com.acme.mapper-0.1.0.jar': 'another plugin',
      'plugin.takx-reactive-runtime-0.1.0.jar': 'runtime',
      'notes.txt': 'x',
      'plugin.com.acme.map-0.1.0.jar.disabled': 'disabled by the author',
    };
    const { fake, env, takx } = setup({ ...foreign, 'plugin.com.acme.map-0.0.1.jar': 'old' });
    install(newJar('plugin.com.acme.map-0.2.0.jar'), { takx, id: 'com.acme.map', env });
    expect(fake.plugins()).toEqual([...Object.keys(foreign), 'plugin.com.acme.map-0.2.0.jar'].sort());
    for (const [n, c] of Object.entries(foreign)) expect(readFileSync(join(fake.pluginsDir, n), 'utf-8')).toBe(c);
  });

  it('installing the runtime replaces the other build (release <-> dev), so there is only ever one', () => {
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.1.0.jar': 'release' });
    install(newJar('takx-runtime-dev-0.1.0.jar', 'dev'), { takx, id: RUNTIME_ID, as: 'plugin.takx-reactive-runtime-0.1.0.jar', env });
    expect(fake.plugins()).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar']);
    expect(readFileSync(join(fake.pluginsDir, 'plugin.takx-reactive-runtime-0.1.0.jar'), 'utf-8')).toBe('dev');
    const { fake: f2, env: e2, takx: t2 } = setup({ 'plugin.takx-reactive-runtime-0.1.0-dev.jar': 'dev' });
    install(newJar('plugin.takx-reactive-runtime-0.1.0.jar'), { takx: t2, id: RUNTIME_ID, env: e2 });
    expect(f2.plugins()).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar']);
  });

  // Review round 1 on PR #93: TAKX and preflight take any plugin.takx-reactive-runtime-*.jar for the runtime.
  it('installing the runtime moves every plugin.takx-reactive-runtime-*.jar, whatever follows the prefix', () => {
    const odd = [
      'plugin.takx-reactive-runtime-0.1.0-1.jar',
      'plugin.takx-reactive-runtime-0.1.0 (1).jar',
      'plugin.takx-reactive-runtime-0.1.0-dev-1.jar',
      'plugin.takx-reactive-runtime-dev-0.1.0.jar',
      'plugin.takx-reactive-runtime-0.1.0-20261129.123456-1.jar',
    ];
    const { fake, env, takx } = setup({ ...Object.fromEntries(odd.map((n) => [n, n])), 'plugin.takx-reactive-example-0.1.0.jar': 'not a runtime' });
    const r = install(newJar('takx-runtime-0.1.0.jar'), { takx, id: RUNTIME_ID, as: 'plugin.takx-reactive-runtime-0.1.0.jar', env });
    expect(fake.plugins()).toEqual(['plugin.takx-reactive-example-0.1.0.jar', 'plugin.takx-reactive-runtime-0.1.0.jar']);
    expect(r.moved.map((m) => m.name).sort()).toEqual([...odd].sort());
  });

  // #307: TAKX resolves @PluginDependency("plugin.takx-reactive-javafx") by prefix too, so the host is one jar the same way.
  it('installing the JavaFX host moves every plugin.takx-reactive-javafx-*.jar, and leaves runtimes and plugins alone', () => {
    const odd = ['plugin.takx-reactive-javafx-0.9.0.jar', 'plugin.takx-reactive-javafx-1.0.0 (1).jar', 'plugin.takx-reactive-javafx-dev.jar'];
    const keep = { 'plugin.takx-reactive-runtime-0.2.0.jar': 'runtime', 'plugin.takx-reactive-example-0.3.0.jar': 'plugin' };
    const { fake, env, takx } = setup({ ...Object.fromEntries(odd.map((n) => [n, n])), ...keep });
    const r = install(newJar('takx-javafx-1.0.0.jar'), { takx, id: HOST_ID, as: 'plugin.takx-reactive-javafx-1.0.0.jar', env });
    expect(fake.plugins()).toEqual(['plugin.takx-reactive-example-0.3.0.jar', 'plugin.takx-reactive-javafx-1.0.0.jar', 'plugin.takx-reactive-runtime-0.2.0.jar']);
    expect(r.moved.map((m) => m.name).sort()).toEqual([...odd].sort());
    expect(countJarsOf(fake.pluginsDir, HOST_ID)).toBe(1);
  });

  it('versions with digit-led qualifier parts are versions of the plugin', () => {
    for (const v of ['1.0.0-beta-2', '0.1.0-1', '2.0.0-rc.1+build.5']) {
      expect(parseJarName(`plugin.com.acme.map-${v}.jar`, 'com.acme.map'), v).toEqual({ id: 'com.acme.map', version: v });
    }
  });

  it('refuses to touch plugins/ while a session holds the lock', async () => {
    const { fake, env, takx, state } = setup({ 'plugin.com.acme.map-0.1.0.jar': 'old' });
    const lock = join(state, 'lock');
    writeFileSync(lock, '');
    const holder = spawn('flock', ['-o', lock, 'sleep', '30'], { stdio: 'ignore' });
    try {
      await waitFor(() => spawnSync('flock', ['-n', '-E', '75', lock, 'true']).status === 75, 5000, 'the lock');
      expect(() => install(newJar('plugin.com.acme.map-0.2.0.jar'), { takx, id: 'com.acme.map', env })).toThrow(/session holds the TAKX lock.*Nothing was installed/);
      expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.1.0.jar']);
      expect(listBackups(env)).toEqual([]);
    } finally {
      holder.kill('SIGKILL');
    }
  });

  it('refuses a jar whose name is not plugin.<id>-<version>.jar', () => {
    const { fake, env, takx } = setup({ 'plugin.com.acme.map-0.1.0.jar': 'old' });
    for (const name of ['plugin.com.acme.other-0.1.0.jar', 'plugin.com.acme.map-dev.jar', 'map.jar']) {
      expect(() => install(newJar(name), { takx, id: 'com.acme.map', env })).toThrow(/is not named plugin\.com\.acme\.map-<version>\.jar/);
    }
    expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.1.0.jar']);
  });

  it('plugins/ not writable: fails without sudo and changes nothing', () => {
    if (process.getuid?.() === 0) return; // root can write anyway
    const { fake, env, takx, state } = setup({ 'plugin.com.acme.map-0.1.0.jar': 'old' });
    chmodSync(fake.pluginsDir, 0o555);
    try {
      expect(() => install(newJar('plugin.com.acme.map-0.2.0.jar'), { takx, id: 'com.acme.map', env })).toThrow(/is not writable by this user.*Nothing was changed/);
      expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.1.0.jar']);
      expect(existsSync(join(state, 'takx-reactive'))).toBe(false);
    } finally {
      chmodSync(fake.pluginsDir, 0o755);
    }
  });

  it('keeps backups in XDG_STATE_HOME, else ~/.local/state', () => {
    expect(stateDir({ XDG_STATE_HOME: '/x/state', HOME: '/h' })).toBe('/x/state/takx-reactive');
    expect(stateDir({ HOME: '/h' })).toBe('/h/.local/state/takx-reactive');
    expect(stateDir({ XDG_STATE_HOME: 'relative', HOME: '/h' })).toBe('/h/.local/state/takx-reactive');
    expect(backupRoot({ HOME: '/h' })).toBe('/h/.local/state/takx-reactive/replaced');
    expect(backupId(new Date('2026-01-02T03:04:05.678Z'))).toBe('2026-01-02T03-04-05Z');
  });

  it('two installs in the same second get separate backup folders', () => {
    const { env, takx } = setup({ 'plugin.com.acme.map-0.1.0.jar': 'a' });
    const now = new Date('2026-11-30T02:37:09Z');
    const r1 = install(newJar('plugin.com.acme.map-0.2.0.jar'), { takx, id: 'com.acme.map', env, now });
    const r2 = install(newJar('plugin.com.acme.map-0.3.0.jar'), { takx, id: 'com.acme.map', env, now });
    expect(r2.backupDir).toBe(`${r1.backupDir}-1`);
    expect(listBackups(env).map((b) => b.jars)).toEqual([['plugin.com.acme.map-0.2.0.jar'], ['plugin.com.acme.map-0.1.0.jar']]);
  });

  it('restores a backup the same way: the jars that replaced it are backed up in turn', () => {
    const { fake, env, takx } = setup({ 'plugin.com.acme.map-0.1.0.jar': 'old' });
    install(newJar('plugin.com.acme.map-0.2.0.jar', 'new'), { takx, id: 'com.acme.map', env, now: new Date('2026-11-30T00:00:00Z') });
    const [first] = listBackups(env);
    restoreBackup(first!, { takx, env, ids: ['com.acme.map'], now: new Date('2026-11-30T00:00:01Z') });
    expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.1.0.jar']);
    expect(readFileSync(join(fake.pluginsDir, 'plugin.com.acme.map-0.1.0.jar'), 'utf-8')).toBe('old');
    expect(listBackups(env).map((b) => b.jars)).toEqual([['plugin.com.acme.map-0.2.0.jar'], ['plugin.com.acme.map-0.1.0.jar']]);
  });

  // Review round 2 on PR #93: restore takes back exactly what install moves, all or nothing.
  it('restores a mixed runtime backup (odd names included) that install made', () => {
    const odd = { 'plugin.takx-reactive-runtime-0.1.0.jar': 'release', 'plugin.takx-reactive-runtime-dev-0.1.0.jar': 'dev', 'plugin.takx-reactive-runtime-0.1.0 (1).jar': 'copy' };
    const { fake, env, takx } = setup({ ...odd, 'plugin.cotinspector-0.3.0.jar': 'stock' });
    install(newJar('takx-runtime-0.2.0.jar', 'new'), { takx, id: RUNTIME_ID, as: 'plugin.takx-reactive-runtime-0.2.0.jar', env, now: new Date('2026-11-30T00:00:00Z') });
    const [rec] = listBackups(env);
    expect(rec!.jars).toEqual(Object.keys(odd).sort());
    const r = restoreBackup(rec!, { takx, env, ids: [RUNTIME_ID], now: new Date('2026-11-30T00:00:01Z') });
    expect(r.restored.sort()).toEqual(Object.keys(odd).sort());
    expect(r.moved).toEqual(['plugin.takx-reactive-runtime-0.2.0.jar']);
    expect(fake.plugins()).toEqual(['plugin.cotinspector-0.3.0.jar', ...Object.keys(odd)].sort());
    for (const [n, c] of Object.entries(odd)) expect(readFileSync(join(fake.pluginsDir, n), 'utf-8')).toBe(c);
    expect(readdirSync(rec!.dir).sort()).toEqual(['backup.json', ...Object.keys(odd)].sort()); // the backup is kept
  });

  it('refuses a backup holding a jar of another id before changing anything', () => {
    const { fake, env, takx } = setup({ 'plugin.com.acme.map-0.2.0.jar': 'current' });
    const dir = tempDir('takx-cli-backup-');
    writeFileSync(join(dir, 'plugin.com.acme.map-0.1.0.jar'), 'old');
    writeFileSync(join(dir, 'plugin.other-0.1.0.jar'), 'foreign');
    expect(() => restoreBackup({ dir, jars: ['plugin.com.acme.map-0.1.0.jar', 'plugin.other-0.1.0.jar'] }, { takx, env, ids: ['com.acme.map'] })).toThrow(
      /plugin\.other-0\.1\.0\.jar isn't a jar of com\.acme\.map\. Nothing was changed/,
    );
    expect(fake.plugins()).toEqual(['plugin.com.acme.map-0.2.0.jar']);
    expect(listBackups(env)).toEqual([]);
  });

  it('a restore that fails part-way leaves plugins/ as it was', () => {
    if (process.getuid?.() === 0) return; // root reads the unreadable jar anyway
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.2.0.jar': 'current', 'plugin.cotinspector-0.3.0.jar': 'stock' });
    const dir = tempDir('takx-cli-backup-');
    writeFileSync(join(dir, 'plugin.takx-reactive-runtime-0.1.0.jar'), 'a');
    writeFileSync(join(dir, 'plugin.takx-reactive-runtime-dev-0.1.0.jar'), 'b');
    chmodSync(join(dir, 'plugin.takx-reactive-runtime-dev-0.1.0.jar'), 0o000); // the second copy fails
    try {
      expect(() =>
        restoreBackup({ dir, jars: ['plugin.takx-reactive-runtime-0.1.0.jar', 'plugin.takx-reactive-runtime-dev-0.1.0.jar'] }, { takx, env, ids: [RUNTIME_ID] }),
      ).toThrow(/failed \(.*EACCES.*\)\. .* was put back as it was/);
    } finally {
      chmodSync(join(dir, 'plugin.takx-reactive-runtime-dev-0.1.0.jar'), 0o644);
    }
    expect(readdirSync(fake.pluginsDir).sort()).toEqual(['plugin.cotinspector-0.3.0.jar', 'plugin.takx-reactive-runtime-0.2.0.jar']); // no partial files either
    expect(readFileSync(join(fake.pluginsDir, 'plugin.takx-reactive-runtime-0.2.0.jar'), 'utf-8')).toBe('current');
    expect(listBackups(env)).toEqual([]);
  });

  describe('a move or the copy that fails part-way (#201)', () => {
    const RUNTIMES = {
      'plugin.takx-reactive-runtime-0.1.0.jar': 'release 0.1.0',
      'plugin.takx-reactive-runtime-dev-0.1.1.jar': 'dev 0.1.1',
      'takx-runtime-0.1.2.jar': 'maven-named',
      'plugin.cotinspector-0.3.0.jar': 'stock',
    };
    const enospc = (what: string) => Object.assign(new Error(`ENOSPC: no space left on device, ${what}`), { code: 'ENOSPC' });
    /** moveFile, except the n-th move out of plugins/ (0-based) fails, and so does every move back if `backFails`. */
    function failingMove(pluginsDir: string, failAt: number, backFails = false) {
      let out = 0;
      return (from: string, to: string) => {
        const back = to.startsWith(`${pluginsDir}/`);
        if (back ? backFails : out++ === failAt) throw enospc(`copyfile '${from}'`);
        moveFile(from, to);
      };
    }
    function before(fake: { pluginsDir: string }) {
      return Object.fromEntries(readdirSync(fake.pluginsDir).map((n) => [n, readFileSync(join(fake.pluginsDir, n), 'utf-8')]));
    }

    it('a move that fails on the 2nd jar: the 1st is moved back, plugins/ is as it was, no backup is left', () => {
      const { fake, env, takx } = setup(RUNTIMES);
      const was = before(fake);
      let err: unknown;
      try {
        install(newJar('plugin.takx-reactive-runtime-0.2.0.jar'), { takx, id: RUNTIME_ID, alsoMove: ['takx-runtime-0.1.2.jar'], env, fs: { moveFile: failingMove(fake.pluginsDir, 1) } });
      } catch (e) {
        err = e;
      }
      expect(err).toBeInstanceOf(CliError);
      expect((err as CliError).message).toMatch(/Can't move .*plugin\.takx-reactive-runtime-dev-0\.1\.1\.jar .*ENOSPC.*Nothing was installed: the 1 jar moved out of .* was moved back\./);
      expect(before(fake)).toEqual(was);
      expect(listBackups(env)).toEqual([]);
    });

    it('a copy that fails after all moves: every jar is moved back', () => {
      const { fake, env, takx } = setup(RUNTIMES);
      const was = before(fake);
      const copyFile = () => {
        throw enospc('copyfile');
      };
      expect(() =>
        install(newJar('plugin.takx-reactive-runtime-0.2.0.jar'), { takx, id: RUNTIME_ID, alsoMove: ['takx-runtime-0.1.2.jar'], env, fs: { copyFile } }),
      ).toThrow(/Can't copy .* ENOSPC.*Nothing was installed: the 3 jars moved out of .* were moved back\./);
      expect(before(fake)).toEqual(was); // no partial file either
      expect(listBackups(env)).toEqual([]);
    });

    it('when moving back fails too: the error gives the exact commands that put the jars back, and they work', () => {
      const { fake, env, takx } = setup(RUNTIMES);
      const was = before(fake);
      let err: CliError | undefined;
      try {
        install(newJar('plugin.takx-reactive-runtime-0.2.0.jar'), {
          takx,
          id: RUNTIME_ID,
          alsoMove: ['takx-runtime-0.1.2.jar'],
          env,
          fs: { moveFile: failingMove(fake.pluginsDir, 2, true) },
        });
      } catch (e) {
        err = e as CliError;
      }
      expect(err).toBeInstanceOf(CliError);
      expect(err!.message).toMatch(/Nothing was installed, and moving 2 jars back into .* failed too \(ENOSPC/);
      expect(fake.plugins()).toEqual(['plugin.cotinspector-0.3.0.jar', 'takx-runtime-0.1.2.jar']); // no runtime left
      const [rec] = listBackups(env);
      expect(rec!.jars).toEqual(['plugin.takx-reactive-runtime-0.1.0.jar', 'plugin.takx-reactive-runtime-dev-0.1.1.jar']);
      const cmds = restoreHint({ dir: rec!.dir, pluginsDir: fake.pluginsDir, jars: rec!.jars });
      expect(err!.hint).toBe([`They are kept in ${rec!.dir}. To put them back, run:`, ...cmds].join('\n  '));
      // Run them (as a shell would: `mv '<from>' '<to>/'`).
      for (const c of cmds) {
        const [from, to] = [...c.matchAll(/'([^']*)'|(\S+)/g)].slice(1).map((m) => m[1] ?? m[2]!);
        renameSync(from!, join(to!, from!.split('/').pop()!));
      }
      expect(before(fake)).toEqual(was);
    });

    it('a plugin install (build --install) gets the same: a failed copy moves the older jars back', () => {
      const { fake, env, takx } = setup({ 'plugin.com.acme.map-0.0.9.jar': 'old', 'plugin.com.acme.map-0.1.0-SNAPSHOT.jar': 'snap' });
      const was = before(fake);
      expect(() =>
        install(newJar('plugin.com.acme.map-0.1.0.jar'), { takx, id: 'com.acme.map', env, fs: { copyFile: () => { throw enospc('copyfile'); } } }),
      ).toThrow(/were moved back/);
      expect(before(fake)).toEqual(was);
    });
  });

  it('the test guard refuses a TAKX home outside the temp dir', () => {
    expect(process.env[TEST_ROOT_ENV]).toBeTruthy();
    expect(() => install(newJar('plugin.a-0.1.0.jar'), { takx: { home: '/opt/TAKX', source: 'flag' }, id: 'a' })).toThrow(/Test guard/);
    expect(() => findRunning({ home: '/opt/TAKX', source: 'flag' })).not.toThrow(); // read-only, and sees only fakes
    expect(findRunning({ home: '/opt/TAKX', source: 'flag' })).toEqual([]);
  });
});

describe('stop and start', () => {
  it('nothing running: stop does nothing, start launches the install launcher detached', async () => {
    const { fake, env, takx } = setup();
    expect(await stop({ takx, log: quiet, purpose: 'to test', env })).toEqual({ stopped: [], killed: false });
    const pid = await start({ takx, log: quiet, env, jvmArgs: ['-J-Dtakx.reactive.devUrl=http://127.0.0.1:5180/'] });
    expect(fake.jvmPids()).toEqual([pid]);
    const startLine = await fake.waitForEvent(new RegExp(`^start pid=${pid} `));
    expect(startLine).toContain('-Dtakx.reactive.devUrl=http://127.0.0.1:5180/');
    expect(fake.events()[0]).toMatch(/^launch /);
  });

  /** A logger that keeps what it prints. */
  function capture(): { log: Logger; text: () => string } {
    const lines: string[] = [];
    const sink = { write: (s: string) => (lines.push(s), true) };
    return { log: createLogger(sink, sink, { NO_COLOR: '1' }), text: () => lines.join('') };
  }

  it('a failed first install (no jar of the id before): TAKX is started again, plugin and runtime alike (#201)', async () => {
    for (const [id, what] of [['com.acme.map', 'plugin'], [RUNTIME_ID, 'runtime']] as const) {
      const { fake, env, takx } = setup({ 'plugin.cotinspector-0.3.0.jar': 'stock' });
      // The install itself fails on its copy, with nothing to move out.
      const jar = newJar(id === RUNTIME_ID ? 'plugin.takx-reactive-runtime-0.2.0.jar' : 'plugin.com.acme.map-0.1.0.jar');
      const before = countJarsOf(fake.pluginsDir, id);
      let failure: unknown;
      try {
        install(jar, { takx, id, env, fs: { copyFile: () => { throw new Error('ENOSPC: no space left on device'); } } });
      } catch (e) {
        failure = e;
      }
      expect(failure).toBeInstanceOf(CliError);
      const { log, text } = capture();
      await expect(restartAfterInstall({ failure, stopped: true, start: false, takx, id, before, what, log, env })).rejects.toBe(failure);
      expect(fake.jvmPids()).toHaveLength(1);
      expect(text()).not.toContain('not started again');
      expect(fake.plugins()).toEqual(['plugin.cotinspector-0.3.0.jar']);
    }
  });

  it('a failed install that removed the only runtime and could not put it back: TAKX is not started again, and says why (#201)', async () => {
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.1.0.jar': 'old', 'plugin.cotinspector-0.3.0.jar': 'stock' });
    const before = countJarsOf(fake.pluginsDir, RUNTIME_ID);
    const moveFile = (from: string, to: string) => {
      if (to.startsWith(`${fake.pluginsDir}/`)) throw new Error('ENOSPC: no space left on device');
      moveFileReal(from, to);
    };
    let failure: CliError | undefined;
    try {
      install(newJar('plugin.takx-reactive-runtime-0.2.0.jar'), { takx, id: RUNTIME_ID, env, fs: { moveFile, copyFile: () => { throw new Error('ENOSPC: no space left on device'); } } });
    } catch (e) {
      failure = e as CliError;
    }
    expect(fake.plugins()).toEqual(['plugin.cotinspector-0.3.0.jar']);
    const { log, text } = capture();
    await expect(restartAfterInstall({ failure, stopped: true, start: false, takx, id: RUNTIME_ID, before, what: 'runtime', log, env })).rejects.toBe(failure);
    expect(fake.jvmPids()).toEqual([]);
    expect(fake.events()).toEqual([]);
    expect(text()).toContain(`TAKX was not started again: the failed install moved 1 jar out of ${fake.pluginsDir} and couldn't put it back (plugin.takx-reactive-runtime-0.1.0.jar), so TAKX would run without the runtime.`);
    expect(failure!.hint).toMatch(/To put it back, run:\n {2}mv .*plugin\.takx-reactive-runtime-0\.1\.0\.jar /);
  });

  it('a failed install whose jars were all moved back: TAKX is started again', async () => {
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.1.0.jar': 'old' });
    const failure = new CliError('the install failed');
    await expect(restartAfterInstall({ failure, stopped: true, start: false, takx, id: RUNTIME_ID, before: 1, what: 'runtime', log: quiet, env })).rejects.toBe(failure);
    expect(fake.jvmPids()).toHaveLength(1);
  });

  it('passes TAKX_PROJECTDATA_DIR as the last -J option (the hand-over contract)', async () => {
    expect(launcherArgs(['-J-Da=1'], { TAKX_PROJECTDATA_DIR: '/x/data' })).toEqual(['-J-Da=1', '-J-Dprojectdata.dir=/x/data']);
    expect(launcherArgs([], {})).toEqual([]);
    const { fake, env, takx } = setup();
    const pdDir = tempDir('takx-cli-pd-');
    const pid = await start({ takx, log: quiet, env: { ...env, TAKX_PROJECTDATA_DIR: pdDir }, jvmArgs: ['-J-Dx=1'] });
    const startLine = await fake.waitForEvent(new RegExp(`^start pid=${pid} `));
    expect(startLine).toMatch(new RegExp(`-Dx=1 -Dprojectdata\\.dir=${pdDir} `));
  });

  it('declined: TAKX keeps running and the caller gets a clear error', async () => {
    const { fake, env, takx } = setup();
    const pid = await fake.start();
    const asked: string[] = [];
    await expect(
      stop({ takx, log: quiet, purpose: 'to install x', env, confirm: async (q) => (asked.push(q), false) }),
    ).rejects.toThrow(/is running, and it wasn't stopped\. Nothing was changed/);
    expect(asked[0]).toMatch(/is running\. Stop it to install x\?/);
    expect(fake.jvmPids()).toEqual([pid]);
    expect(fake.events().some((l) => l.startsWith('sigterm'))).toBe(false);
  });

  it('no terminal and no --yes counts as declined', async () => {
    const { fake, env, takx } = setup();
    await fake.start();
    expect(await failure(stop({ takx, log: quiet, purpose: 'to x', env }))).toMatch(/wasn't stopped[^]*pass --yes/);
    expect(fake.jvmPids()).toHaveLength(1);
  });

  it('yes: SIGTERM, waits for a clean exit', async () => {
    const { fake, env, takx } = setup();
    const pid = await fake.start();
    expect(await stop({ takx, log: quiet, purpose: 'to x', env, yes: true })).toEqual({ stopped: [pid], killed: false });
    expect(fake.events()).toContain(`sigterm pid=${pid}`);
    expect(fake.jvmPids()).toEqual([]);
  });

  it('a TAKX that ignores SIGTERM: fails without force (no SIGKILL), killed with force', async () => {
    const { fake, env, takx } = setup();
    fake.setIgnoreSigterm(true);
    const pid = await fake.start();
    expect(await failure(stop({ takx, log: quiet, purpose: 'to x', env, yes: true, timeoutMs: 600 }))).toMatch(/still running 1 s after SIGTERM[^]*--force/);
    expect(fake.events()).toContain(`sigterm-ignored pid=${pid}`);
    expect(fake.jvmPids()).toEqual([pid]);
    expect(await stop({ takx, log: quiet, purpose: 'to x', env, yes: true, force: true, timeoutMs: 600 })).toEqual({ stopped: [pid], killed: true });
    expect(fake.jvmPids()).toEqual([]);
  });

  it('a launcher that fails is reported', async () => {
    const { fake, env, takx } = setup();
    fake.setLaunchFailure(3);
    await expect(start({ takx, log: quiet, env })).rejects.toThrow(/exited \(code 3\) before TAKX started/);
  });

  it('start leaves an already running TAKX alone', async () => {
    const { fake, env, takx } = setup();
    const pid = await fake.start();
    expect(await start({ takx, log: quiet, env })).toBe(pid);
    expect(fake.events().filter((l) => l.startsWith('launch'))).toHaveLength(1);
  });

  it("refuses to stop or start while a session holds the loop's lock, unless it handed TAKX over", async () => {
    const { fake, env, takx, state } = setup();
    const lock = join(state, 'lock');
    writeFileSync(lock, '');
    let holder: ChildProcess | undefined;
    try {
      holder = spawn('flock', ['-o', lock, 'sleep', '30'], { stdio: 'ignore' });
      await waitFor(() => {
        try {
          checkSessionLock(env);
          return false;
        } catch {
          return true;
        }
      }, 5000, 'the lock to be held');
      await fake.start();
      await expect(stop({ takx, log: quiet, purpose: 'to x', env, yes: true })).rejects.toThrow(/session holds the TAKX lock/);
      expect(fake.jvmPids()).toHaveLength(1);
      expect(await stop({ takx, log: quiet, purpose: 'to x', env: { ...env, TAKX_REACTIVE_HANDOVER: '1' }, yes: true })).toMatchObject({ killed: false });
      await expect(start({ takx, log: quiet, env })).rejects.toThrow(/session holds the TAKX lock/);
    } finally {
      holder?.kill('SIGKILL');
    }
    // Under the guard the real lock (/tmp/takx-reactive.lock, often inside the test root) is never consulted,
    // explicitly named or not, and neither is one outside the test root.
    expect(() => checkSessionLock({})).not.toThrow();
    expect(() => checkSessionLock({ TAKX_LOCK_FILE: '/tmp/takx-reactive.lock' })).not.toThrow();
    expect(() => checkSessionLock({ TAKX_LOCK_FILE: '/var/lock/x' })).not.toThrow();
  });

  // Review round 1 on PR #93: an interactive prompt can stay open for any length of time.
  it('checks the lock again after the prompt, right before SIGTERM', async () => {
    const { fake, env, takx, state } = setup();
    const lock = join(state, 'lock');
    writeFileSync(lock, '');
    await fake.start();
    const pid = fake.jvmPids()[0]!;
    let grabber: ChildProcess | undefined;
    try {
      await expect(
        stop({
          takx,
          log: quiet,
          purpose: 'to x',
          env,
          confirm: async () => {
            grabber = spawn('flock', ['-o', lock, 'sleep', '30'], { stdio: 'ignore' });
            await waitFor(() => spawnSync('flock', ['-n', '-E', '75', lock, 'true']).status === 75, 5000, 'the lock');
            return true;
          },
        }),
      ).rejects.toThrow(/session holds the TAKX lock/);
      expect(fake.events()).not.toContain(`sigterm pid=${pid}`);
    } finally {
      grabber?.kill('SIGKILL');
    }
  });

  it('only stops TAKX of this install', async () => {
    const a = setup();
    const b = setup();
    const pidB = await b.fake.start();
    expect(await stop({ takx: a.takx, log: quiet, purpose: 'to x', env: a.env, yes: true })).toEqual({ stopped: [], killed: false });
    expect(b.fake.jvmPids()).toEqual([pidB]);
  });
});


// #233: a TAKX the CLI starts (restartAfterInstall for build --install and install-runtime, dev) runs in a systemd
// user unit of its own, outside the caller's process tree and cgroup, with a warned fallback. A stub systemd-run
// stands in for the real one: it records its arguments and then runs the command as a unit would, detached, with
// only the variables named by -E (a unit starts from the user manager's environment, not the caller's).
// Modes (files in its dir): fail (no bus: exit 1 at once, nothing runs), hang (the start reaches the manager, which runs
// it 3 s later, while this client hangs past the timeout), fail-late (exit 1 at once, but the unit runs 2 s later).
const SYSTEMD_RUN_STUB = `#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
printf '%s\\n' "$@" >"$D/argv"
if [ -f "$D/fail" ]; then echo "Failed to connect to bus: No medium found" >&2; exit 1; fi
envs=(PATH=/usr/bin:/bin) wd=/
while [ $# -gt 0 ]; do
  case $1 in
    --) shift; break ;;
    -E) envs+=("$2=$(printenv "$2")"); shift 2 ;;
    -p) shift 2 ;;
    --working-directory=*) wd=\${1#*=}; shift ;;
    *) shift ;;
  esac
done
delay=0; [ -f "$D/hang" ] && delay=3; [ -f "$D/fail-late" ] && delay=2
setsid bash -c 'sleep "$1"; cd "$2" && shift 2 && exec env -i "$@"' unit "$delay" "$wd" "\${envs[@]}" "$@" </dev/null >/dev/null 2>&1 &
[ -f "$D/hang" ] && exec sleep 30
if [ -f "$D/fail-late" ]; then echo "Job failed: connection reset" >&2; exit 1; fi
exit 0
`;
// The stub systemctl, next to it (its dir goes first on the env's PATH): prints <dir>/state (a LoadState), or fails like
// a missing user bus with <dir>/ctl-rc. Records its calls.
const SYSTEMCTL_STUB = `#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
echo "$*" >>"$D/ctl-calls"
[ -f "$D/state" ] && cat "$D/state"
[ -f "$D/ctl-rc" ] && { echo "Failed to connect to bus: No medium found" >&2; exit "$(cat "$D/ctl-rc")"; }
exit 0
`;

describe('TAKX starts in a systemd user unit of its own (#233)', () => {
  function stub(...modes: string[]): { path: string; dir: string; argv: () => string[]; ctlCalls: () => string } {
    const dir = tempDir('takx-cli-systemd-run-');
    const path = join(dir, 'systemd-run');
    writeFileSync(path, SYSTEMD_RUN_STUB);
    chmodSync(path, 0o755);
    writeFileSync(join(dir, 'systemctl'), SYSTEMCTL_STUB);
    chmodSync(join(dir, 'systemctl'), 0o755);
    for (const m of modes) {
      const [f, v = ''] = m.split('=');
      writeFileSync(join(dir, f!), v);
    }
    const read = (f: string) => (existsSync(join(dir, f)) ? readFileSync(join(dir, f), 'utf-8') : '');
    return { path, dir, argv: () => read('argv').split('\n').slice(0, -1), ctlCalls: () => read('ctl-calls') };
  }
  function capture(): { log: Logger; text: () => string } {
    const lines: string[] = [];
    const sink = { write: (s: string) => (lines.push(s), true) };
    return { log: createLogger(sink, sink, { NO_COLOR: '1' }), text: () => lines.join('') };
  }
  const environOf = (pid: number) => readFileSync(`/proc/${pid}/environ`, 'utf-8').split('\0').filter(Boolean);

  it.runIf(process.platform === 'linux')('restartAfterInstall starts TAKX through systemd-run --user, with only the display and TAKX variables', async () => {
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.1.0.jar': 'old' });
    const sr = stub();
    const pd = tempDir('takx-cli-pd-');
    const e = { ...env, [SYSTEMD_RUN_ENV]: sr.path, DISPLAY: ':77', XAUTHORITY: '/x/auth', TAKX_PROJECTDATA_DIR: pd, NOT_FOR_TAKX: 'secret' };
    const { log, text } = capture();
    const pid = await restartAfterInstall({ failure: undefined, stopped: true, start: false, takx, id: RUNTIME_ID, before: 1, what: 'runtime', log, env: e });
    expect(pid).not.toBeNull();
    expect(fake.jvmPids()).toEqual([pid]);
    const argv = sr.argv();
    expect(argv.slice(0, 3)).toEqual(['--user', '--collect', '--quiet']);
    const unit = argv.find((a) => a.startsWith('--unit='))!.slice('--unit='.length);
    expect(unit).toMatch(/^takx-\d{8}T\d{6}Z-\d+\.service$/);
    expect(argv).toContain(`--working-directory=${fake.home}`);
    const names = argv.flatMap((a, i) => (argv[i - 1] === '-E' ? [a] : []));
    expect(names).toEqual(expect.arrayContaining(['DISPLAY', 'XAUTHORITY', 'TAKX_PROJECTDATA_DIR', 'TAKX_HOME']));
    expect(names).not.toContain('NOT_FOR_TAKX');
    // Names only: no value is on systemd-run's command line.
    expect(argv.join(' ')).not.toContain('/x/auth');
    expect(argv.slice(argv.indexOf('--') + 1)).toEqual([fake.launcher, `-J-Dprojectdata.dir=${pd}`]);
    // The JVM got the named variables (the stub, like a unit, passes nothing else) and the hand-over's ProjectData.
    const environ = environOf(pid!);
    expect(environ).toEqual(expect.arrayContaining(['DISPLAY=:77', 'XAUTHORITY=/x/auth', `TAKX_PROJECTDATA_DIR=${pd}`]));
    expect(environ.some((v) => v.startsWith('NOT_FOR_TAKX='))).toBe(false);
    expect(await fake.waitForEvent(new RegExp(`^start pid=${pid} `))).toContain(`-Dprojectdata.dir=${pd}`);
    expect(text()).toContain(`TAKX runs in its own systemd user unit ${unit}`);
    expect(text()).not.toContain("Couldn't start TAKX in a systemd user unit");
  });

  it.runIf(process.platform === 'linux')('systemd-run failing (no user bus): a warning, then TAKX is started from the command, as before', async () => {
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.1.0.jar': 'old' });
    const sr = stub('fail', 'ctl-rc=1');
    const { log, text } = capture();
    const e = { ...env, [SYSTEMD_RUN_ENV]: sr.path, PATH: `${sr.dir}:${process.env.PATH}`, NOT_FOR_TAKX: 'kept' };
    const pid = await restartAfterInstall({ failure: undefined, stopped: true, start: false, takx, id: RUNTIME_ID, before: 1, what: 'runtime', log, env: e });
    expect(sr.argv()).toContain('--user');
    expect(fake.jvmPids()).toEqual([pid]);
    expect(text()).toMatch(/Couldn't start TAKX in a systemd user unit of its own \(.*systemd-run exit 1: Failed to connect to bus: No medium found\); starting it from this command instead/);
    // The fallback is the old detached child, with the caller's whole environment.
    expect(environOf(pid!)).toContain('NOT_FOR_TAKX=kept');
    expect(fake.events().filter((l) => l.startsWith('start pid='))).toHaveLength(1);
    // The manager was asked about the unit first (no bus: nothing to wait for).
    expect(sr.ctlCalls()).toMatch(/^--user show -p LoadState --value takx-\d{8}T\d{6}Z-\d+\.service$/m);
  });

  it.runIf(process.platform === 'linux')('systemd-run hangs past its timeout while the unit starts late: exactly one TAKX, no fallback (#233 review)', async () => {
    const { fake, env, takx } = setup({ 'plugin.takx-reactive-runtime-0.1.0.jar': 'old' });
    const sr = stub('hang');
    const { log, text } = capture();
    const e = { ...env, [SYSTEMD_RUN_ENV]: sr.path, PATH: `${sr.dir}:${process.env.PATH}`, TAKX_REACTIVE_SYSTEMD_RUN_TIMEOUT: '1' };
    const pid = await restartAfterInstall({ failure: undefined, stopped: true, start: false, takx, id: RUNTIME_ID, before: 1, what: 'runtime', log, env: e });
    await new Promise((r) => setTimeout(r, 1500)); // a fallback's second TAKX would be up by now
    expect(fake.jvmPids()).toEqual([pid]);
    expect(fake.events().filter((l) => l.startsWith('start pid='))).toHaveLength(1);
    expect(text()).toMatch(/did not answer within 1 s\. The unit takx-\S+\.service may still start, so TAKX isn't started another way/);
    expect(text()).not.toContain("Couldn't start TAKX in a systemd user unit");
    // Started by the "unit": only the named variables.
    expect(environOf(pid!).some((v) => v.startsWith('TAKX_HOME='))).toBe(true);
  });

  it.runIf(process.platform === 'linux')('systemd-run fails at once, but the manager has the unit and runs it: no fallback, one TAKX', async () => {
    const { fake, env, takx } = setup();
    const sr = stub('fail-late', 'state=loaded');
    const { log, text } = capture();
    const pid = await start({ takx, log, env: { ...env, [SYSTEMD_RUN_ENV]: sr.path, PATH: `${sr.dir}:${process.env.PATH}` } });
    await new Promise((r) => setTimeout(r, 1500));
    expect(fake.jvmPids()).toEqual([pid]);
    expect(fake.events().filter((l) => l.startsWith('start pid='))).toHaveLength(1);
    expect(text()).toMatch(/failed \(exit 1: Job failed: connection reset\), but the unit takx-\S+\.service is loaded; TAKX isn't started another way/);
    expect(text()).not.toContain("Couldn't start TAKX in a systemd user unit");
  });

  it.runIf(process.platform === 'linux')('a missing systemd-run: a warning and the fallback', async () => {
    const { fake, env, takx } = setup();
    const { log, text } = capture();
    const pid = await start({ takx, log, env: { ...env, [SYSTEMD_RUN_ENV]: join(tempDir('takx-cli-none-'), 'systemd-run') } });
    expect(fake.jvmPids()).toEqual([pid]);
    expect(text()).toMatch(/Couldn't start TAKX in a systemd user unit of its own \(.*ENOENT/);
  });

  it('which systemd-run: Linux only, can be turned off, and only an explicit one under the test guard', () => {
    expect(systemdRun({ [SYSTEMD_RUN_ENV]: '/x/systemd-run' }, 'linux')).toBe('/x/systemd-run');
    expect(systemdRun({ [SYSTEMD_RUN_ENV]: '/x/systemd-run' }, 'win32')).toBeNull();
    expect(systemdRun({ [SYSTEMD_RUN_ENV]: 'off' }, 'linux')).toBeNull();
    expect(systemdRun({ [SYSTEMD_RUN_ENV]: '0' }, 'linux')).toBeNull();
    // test/setup.ts sets the guard for every test: no test ever starts a real unit.
    expect(systemdRun({}, 'linux')).toBeNull();
    expect(unitEnvNames({ JAVA_TOOL_OPTIONS: '-agentlib:jdwp', _JAVA_OPTIONS: 'x', JDK_JAVA_OPTIONS: 'y', LD_LIBRARY_PATH: '/l', LANG: 'de_DE.UTF-8', LANGUAGE: 'de', LC_ALL: 'C', LC_TIME: 'C', TZ: 'UTC', LCX: 'n', GDK_SCALE: '2', GDK_BACKEND: 'x11', DISPLAY: ':0', XAUTHORITY: 'a', WAYLAND_DISPLAY: 'w', TAKX_SESSION_DIR: 's', INSTALL4J_NO_DB: 'true', HOME: '/h', PATH: '/p', TAKXY: 'n', GH_TOKEN: 't', TAKX_X: undefined })).toEqual([
      'DISPLAY', 'GDK_SCALE', 'INSTALL4J_NO_DB', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', 'LANG', 'LANGUAGE', 'LC_ALL', 'LC_TIME', 'LD_LIBRARY_PATH', 'TAKX_SESSION_DIR', 'TZ', 'WAYLAND_DISPLAY', 'XAUTHORITY', '_JAVA_OPTIONS',
    ]);
  });
});
