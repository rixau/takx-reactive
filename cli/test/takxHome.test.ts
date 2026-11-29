import { chmodSync, existsSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import {
  DEFAULT_TAKX_HOME,
  findTakxInstall,
  inspectTakxInstall,
  readProjectDataDir,
  readTakxVersion,
  resolveTakxHome,
  TEST_ROOT_ENV,
} from '../src/lib/takxHome';
import { cleanupAll, makeFakeTakx, TEMP_ROOT, tempDir } from './testkit';

afterAll(cleanupAll);

const guard = { [TEST_ROOT_ENV]: TEMP_ROOT };

/** Lift the process-level guard for a pure check that touches nothing on disk outside temp. */
function withoutGuard(fn: () => void): void {
  const saved = process.env[TEST_ROOT_ENV];
  delete process.env[TEST_ROOT_ENV];
  try {
    fn();
  } finally {
    process.env[TEST_ROOT_ENV] = saved;
  }
}

describe('resolveTakxHome order', () => {
  it('--takx beats TAKX_HOME beats /opt/TAKX', () => {
    const a = tempDir();
    const b = tempDir();
    expect(resolveTakxHome({ flag: a, env: { TAKX_HOME: b, ...guard } })).toEqual({ home: a, source: 'flag' });
    expect(resolveTakxHome({ env: { TAKX_HOME: b, ...guard } })).toEqual({ home: b, source: 'env' });
    // The default is only reachable outside tests, so check it with the guard lifted.
    withoutGuard(() => {
      expect(resolveTakxHome({ env: {} })).toEqual({ home: DEFAULT_TAKX_HOME, source: 'default' });
      expect(resolveTakxHome({ env: { TAKX_HOME: '' } })).toEqual({ home: DEFAULT_TAKX_HOME, source: 'default' });
    });
  });

  it('a test that injects its own env object (without the guard key) is still guarded', () => {
    expect(() => resolveTakxHome({ env: {} })).toThrow('Test guard: TAKX home (from the default) /opt/TAKX');
    expect(() => resolveTakxHome({ env: { TAKX_HOME: '/opt/TAKX' } })).toThrow('the real install location /opt/TAKX');
    expect(() => findTakxInstall({ env: { FOO: '1' } })).toThrow('Test guard');
    expect(() => inspectTakxInstall({ home: '/opt/TAKX', source: 'flag' }, 'linux', {})).toThrow('Test guard');
  });

  it('the test guard refuses the real install and anything outside the temp root', () => {
    expect(() => resolveTakxHome({ env: guard })).toThrow(
      'Test guard: TAKX home (from the default) /opt/TAKX is the real install location /opt/TAKX.',
    );
    expect(() => resolveTakxHome({ flag: '/opt/TAKX/plugins', env: guard })).toThrow('the real install location /opt/TAKX');
    expect(() => resolveTakxHome({ flag: '/usr/local/TAKX', env: guard })).toThrow('the real install location /usr/local/TAKX');
    expect(() => resolveTakxHome({ env: { TAKX_HOME: `${TEMP_ROOT}/../etc`, ...guard } })).toThrow(`outside ${TEST_ROOT_ENV}`);
    expect(() => inspectTakxInstall({ home: '/opt/TAKX', source: 'flag' }, 'linux', guard)).toThrow('Test guard');
  });

  it('in-process code that falls back to process.env is guarded too (test/setup.ts)', () => {
    expect(process.env[TEST_ROOT_ENV]).toBe(TEMP_ROOT);
    const r = resolveTakxHome();
    expect(r.source).toBe('env');
    expect(r.home.startsWith(TEMP_ROOT)).toBe(true);
    expect(() => findTakxInstall()).toThrow("No usable TAKX install"); // the missing temp path, not /opt/TAKX
    expect(() => findTakxInstall({ flag: '/opt/TAKX' })).toThrow('Test guard');
    const saved = process.env.TAKX_HOME;
    delete process.env.TAKX_HOME;
    try {
      expect(() => resolveTakxHome()).toThrow('Test guard: TAKX home (from the default) /opt/TAKX');
      expect(() => findTakxInstall()).toThrow('Test guard');
    } finally {
      process.env.TAKX_HOME = saved;
    }
  });

  it('the guard covers ProjectData: a test install never resolves to /usr/local/TAKX/ProjectData or outside the temp root', () => {
    const fake = makeFakeTakx();
    writeFileSync(join(fake.home, 'common.vmoptions'), '-ea\n'); // TAKX's default, /usr/local/TAKX
    expect(() => findTakxInstall({ flag: fake.home })).toThrow(
      'Test guard: ProjectData (from default) /usr/local/TAKX/ProjectData is the real install location /usr/local/TAKX.',
    );
    writeFileSync(join(fake.home, 'TAKX.vmoptions'), '-Dprojectdata.dir=/home/someone/takx\n');
    expect(() => findTakxInstall({ flag: fake.home })).toThrow(`ProjectData (from ${join(fake.home, 'TAKX.vmoptions')}) /home/someone/takx/ProjectData is outside`);
    // Without the guard (a real run) the same install is fine.
    withoutGuard(() => {
      expect(findTakxInstall({ flag: fake.home, env: {} }).projectDataDir).toBe('/home/someone/takx/ProjectData');
    });
  });
});

describe('inspectTakxInstall', () => {
  it('reads a fake install: launcher, plugins, version, ProjectData', () => {
    const fake = makeFakeTakx();
    const t = findTakxInstall({ env: { TAKX_HOME: fake.home, ...guard } });
    expect(t).toEqual({
      home: fake.home,
      source: 'env',
      launcher: fake.launcher,
      pluginsDir: fake.pluginsDir,
      platformJar: fake.platformJar,
      version: '5.8.0',
      projectDataDir: join(fake.home, 'data', 'ProjectData'),
      projectDataFrom: join(fake.home, 'common.vmoptions'),
    });
  });

  it.each([
    ['missing dir', (h: string) => rmSync(h, { recursive: true }), "the directory doesn't exist"],
    ['no launcher', (h: string) => rmSync(join(h, 'TAKX')), 'no executable TAKX launcher'],
    ['launcher not executable', (h: string) => chmodSync(join(h, 'TAKX'), 0o644), 'no executable TAKX launcher'],
    ['no platform jar', (h: string) => rmSync(join(h, 'load', 'platform-5.8.0.jar')), 'no load/platform-<version>.jar'],
  ])('fails with a reason: %s', (_what, breakIt, why) => {
    const fake = makeFakeTakx();
    breakIt(fake.home);
    const run = () => inspectTakxInstall({ home: fake.home, source: 'flag' }, 'linux');
    expect(run).toThrow(`No usable TAKX install at ${fake.home} (from --takx): ${why}.`);
    try {
      run();
    } catch (e) {
      expect((e as { hint?: string }).hint).toContain('--takx <path> or TAKX_HOME');
    }
  });

  it('a file is not an install', () => {
    const f = join(tempDir(), 'file');
    writeFileSync(f, '');
    expect(() => inspectTakxInstall({ home: f, source: 'env' })).toThrow('(from TAKX_HOME): not a directory');
  });
});

describe('TAKX version', () => {
  it('comes from the platform jar name, compared numerically when there are several', () => {
    const fake = makeFakeTakx({ version: '5.8.9' });
    writeFileSync(join(fake.home, 'load', 'platform-5.8.10.jar'), '');
    writeFileSync(join(fake.home, 'load', 'platform-old.jar'), '');
    expect(readTakxVersion(fake.home)?.version).toBe('5.8.10');
    expect(readTakxVersion(tempDir())).toBeNull();
  });
});

describe('ProjectData', () => {
  const home = () => {
    const h = tempDir();
    return h;
  };
  it('defaults to /usr/local/TAKX/ProjectData with no vmoptions or no setting', () => {
    const h = home();
    expect(readProjectDataDir(h)).toEqual({ dir: '/usr/local/TAKX/ProjectData', from: 'default' });
    writeFileSync(join(h, 'common.vmoptions'), '-ea\n');
    expect(readProjectDataDir(h).dir).toBe('/usr/local/TAKX/ProjectData');
  });
  it('TAKX.vmoptions overrides common.vmoptions; the last line wins', () => {
    const h = home();
    writeFileSync(join(h, 'common.vmoptions'), '-Dprojectdata.dir=/a\n-Dprojectdata.dir=/b\n');
    expect(readProjectDataDir(h)).toEqual({ dir: '/b/ProjectData', from: join(h, 'common.vmoptions') });
    writeFileSync(join(h, 'TAKX.vmoptions'), '-Xmx4g\r\n-Dprojectdata.dir=/home/me/takx  \r\n');
    expect(readProjectDataDir(h)).toEqual({ dir: '/home/me/takx/ProjectData', from: join(h, 'TAKX.vmoptions') });
  });
  it('ignores commented-out lines and strips quotes', () => {
    const h = home();
    writeFileSync(join(h, 'common.vmoptions'), '-Dprojectdata.dir="/q"\n# -Dprojectdata.dir=/commented\n');
    expect(readProjectDataDir(h).dir).toBe('/q/ProjectData');
  });
  it('the fake install with projectDataParent: null points at a missing temp path, never the real default', () => {
    const fake = makeFakeTakx({ projectDataParent: null });
    expect(fake.projectDataDir.startsWith(TEMP_ROOT)).toBe(true);
    expect(existsSync(fake.projectDataDir)).toBe(false);
    expect(findTakxInstall({ flag: fake.home }).projectDataDir).toBe(fake.projectDataDir);
  });
});
