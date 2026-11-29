import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { findTakxInstall, takxJvmMatcher, TEST_ROOT_ENV } from '../src/lib/takxHome';
import { spawnSync } from 'node:child_process';
import { cleanEnv, cleanupAll, CLI_DIR, makeFakeTakx, runCli, TEMP_ROOT } from './testkit';

// scripts/takx-session.sh's TAKX_PATTERN, read from the script so a change there is seen here.
const SESSION_PATTERN = /^readonly TAKX_PATTERN='(.*)'$/m.exec(
  readFileSync(join(CLI_DIR, '..', 'scripts', 'takx-session.sh'), 'utf-8'),
)![1]!;

afterAll(cleanupAll);

// The kit itself: later tickets rely on these behaviours.
describe('fake TAKX install', () => {
  it('has the /opt/TAKX layout and validates as an install', () => {
    const fake = makeFakeTakx({ plugins: { 'plugin.other-1.0.jar': 'x' } });
    expect(fake.plugins()).toEqual(['plugin.other-1.0.jar']);
    const t = findTakxInstall({ flag: fake.home, env: { [TEST_ROOT_ENV]: TEMP_ROOT } });
    expect(t.version).toBe('5.8.0');
    expect(readFileSync(join(fake.home, 'common.vmoptions'), 'utf-8')).toContain(`-Dprojectdata.dir=${fake.home}/data`);
  });

  describe.runIf(process.platform === 'linux')('launcher (Linux)', () => {
    it('starts a JVM that matches its own scoped matcher, passes -J options, and records SIGTERM', async () => {
      const fake = makeFakeTakx();
      const pid = await fake.start(['-J-Dtakx.reactive.devUrl.test=http://127.0.0.1:5180/', 'project.takx']);
      expect(fake.jvmPids()).toEqual([pid]);
      const cmdline = readFileSync(`/proc/${pid}/cmdline`, 'utf-8').split('\0').join(' ');
      expect(takxJvmMatcher(fake.home)(cmdline)).toBe(true);
      expect(cmdline.startsWith(`${fake.javaPath} `)).toBe(true);
      expect(fake.events()[0]).toBe('launch -J-Dtakx.reactive.devUrl.test=http://127.0.0.1:5180/ project.takx');
      expect(fake.events()[1]).toMatch(
        new RegExp(`^start pid=${pid} -Dtakx\\.reactive\\.devUrl\\.test=http://127\\.0\\.0\\.1:5180/ .*Main_TAKX project\\.takx$`),
      );

      process.kill(pid, 'SIGTERM');
      await fake.waitForEvent(new RegExp(`^stop pid=${pid}$`));
      expect(fake.events()).toContain(`sigterm pid=${pid}`);
      await waitGone(fake);
    });

    it('can ignore SIGTERM like a hung TAKX; SIGKILL still stops it', async () => {
      const fake = makeFakeTakx();
      fake.setIgnoreSigterm(true);
      const pid = await fake.start();
      process.kill(pid, 'SIGTERM');
      await fake.waitForEvent(/^sigterm-ignored /);
      expect(fake.jvmPids()).toEqual([pid]);
      fake.killAll();
      await waitGone(fake);
      expect(fake.events().some((l) => l.startsWith('stop '))).toBe(false);
    });

    it('can simulate a launcher that fails', async () => {
      const fake = makeFakeTakx();
      fake.setLaunchFailure(7);
      await expect(fake.start()).rejects.toThrow('Timed out');
      expect(fake.events()).toEqual(['launch ']);
    }, 10_000);

    it("is never TAKX to the lock script or to a matcher for the real install", async () => {
      const fake = makeFakeTakx();
      const pid = await fake.start();
      const cmdline = readFileSync(`/proc/${pid}/cmdline`, 'utf-8').split('\0').join(' ');
      expect(fake.home).toContain(' ');
      expect(new RegExp(SESSION_PATTERN).test(cmdline)).toBe(false);
      // The script's own pgrep -f (ERE) doesn't list it either.
      const pg = spawnSync('pgrep', ['-f', '--', SESSION_PATTERN], { encoding: 'utf-8' });
      expect(pg.stdout.split('\n')).not.toContain(String(pid));
      expect(takxJvmMatcher('/opt/TAKX')(cmdline)).toBe(false);
      // And the fake's matcher doesn't match a real install's JVM.
      const realJvm = '/opt/TAKX/jre/bin/java -splash:x -ea -classpath /opt/TAKX/load install4j.org.jboss.modules.Main_TAKX';
      expect(new RegExp(SESSION_PATTERN).test(realJvm)).toBe(true);
      expect(takxJvmMatcher(fake.home)(realJvm)).toBe(false);
      expect(takxJvmMatcher('/opt/TAKX')(realJvm)).toBe(true);
      expect(takxJvmMatcher('/opt/TAKX')('/opt/TAKX/jre/bin/java -cp x install4j.org.jboss.modules.Main_TAKXOther')).toBe(false);
      fake.killAll();
    });

    it('two fake installs are told apart', async () => {
      const a = makeFakeTakx();
      const b = makeFakeTakx();
      const pa = await a.start();
      expect(a.jvmPids()).toEqual([pa]);
      expect(b.jvmPids()).toEqual([]);
      a.killAll();
    });
  });
});

async function waitGone(fake: { jvmPids(): number[] }): Promise<void> {
  for (let i = 0; i < 200 && fake.jvmPids().length > 0; i++) await new Promise((r) => setTimeout(r, 25));
  expect(fake.jvmPids()).toEqual([]);
}

describe('clean environment', () => {
  it('drops the developer\'s environment, opts out of the update check and points TAKX_HOME at a temp path', () => {
    process.env.TAKX_REACTIVE_TESTKIT_LEAK = 'leak';
    try {
      const env = cleanEnv();
      expect(env.TAKX_REACTIVE_TESTKIT_LEAK).toBeUndefined();
      expect(env.TAKX_REACTIVE_NO_UPDATE_CHECK).toBe('1');
      expect(env.TAKX_HOME!.startsWith(TEMP_ROOT)).toBe(true);
      expect(env.HOME!.startsWith(TEMP_ROOT)).toBe(true);
      expect(env[TEST_ROOT_ENV]).toBe(TEMP_ROOT);
      expect(cleanEnv({ env: { NO_COLOR: undefined } }).NO_COLOR).toBeUndefined();
    } finally {
      delete process.env.TAKX_REACTIVE_TESTKIT_LEAK;
    }
  });

  it('runs the built CLI', () => {
    expect(runCli(['-v']).status).toBe(0);
  });
});
