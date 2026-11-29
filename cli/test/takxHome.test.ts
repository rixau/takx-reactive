import { chmodSync, rmSync, writeFileSync } from 'node:fs';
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

describe('resolveTakxHome order', () => {
  it('--takx beats TAKX_HOME beats /opt/TAKX', () => {
    const a = tempDir();
    const b = tempDir();
    expect(resolveTakxHome({ flag: a, env: { TAKX_HOME: b, ...guard } })).toEqual({ home: a, source: 'flag' });
    expect(resolveTakxHome({ env: { TAKX_HOME: b, ...guard } })).toEqual({ home: b, source: 'env' });
    expect(resolveTakxHome({ env: {} })).toEqual({ home: DEFAULT_TAKX_HOME, source: 'default' });
    expect(resolveTakxHome({ env: { TAKX_HOME: '' } })).toEqual({ home: DEFAULT_TAKX_HOME, source: 'default' });
  });

  it('the test guard refuses a home outside the temp root (so tests never reach /opt/TAKX)', () => {
    expect(() => resolveTakxHome({ env: guard })).toThrow(/Test guard: TAKX home \/opt\/TAKX \(from the default\)/);
    expect(() => resolveTakxHome({ flag: '/opt/TAKX', env: guard })).toThrow('Test guard');
    expect(() => resolveTakxHome({ env: { TAKX_HOME: `${TEMP_ROOT}/../etc`, ...guard } })).toThrow('Test guard');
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
  it('the fake install can leave the setting out', () => {
    const fake = makeFakeTakx({ projectDataParent: null });
    expect(fake.projectDataDir).toBeNull();
    expect(readProjectDataDir(fake.home).dir).toBe('/usr/local/TAKX/ProjectData');
  });
});
