import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { FAKE_TAKX_MARKER, findTakxInstall, findTakxJvms, takxJvmCmdlineMatcher, TEST_ROOT_ENV } from '../src/lib/takxHome';
import { spawnSync } from 'node:child_process';
import { cleanEnv, cleanupAll, CLI_DIR, makeFakeTakx, procCmdlines, runCli, TEMP_ROOT, waitFor } from './testkit';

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
      expect(cmdline.split(' ')).toContain(FAKE_TAKX_MARKER);
      expect(findTakxJvms(fake.home)).toEqual([pid]);
      expect(cmdline.startsWith(`${fake.javaPath} `)).toBe(true);
      expect(fake.events()[0]).toBe('launch -J-Dtakx.reactive.devUrl.test=http://127.0.0.1:5180/ project.takx');
      expect(fake.events()[1]).toMatch(
        new RegExp(`^start pid=${pid} -Dtakx\\.reactive\\.fake=1 -Dtakx\\.reactive\\.devUrl\\.test=http://127\\.0\\.0\\.1:5180/ .*Main_TAKX project\\.takx$`),
      );

      fake.signal(pid, 'SIGTERM');
      await fake.waitForEvent(new RegExp(`^stop pid=${pid}$`));
      expect(fake.events()).toContain(`sigterm pid=${pid}`);
      await waitGone(fake);
    });

    it('can ignore SIGTERM like a hung TAKX; SIGKILL still stops it', async () => {
      const fake = makeFakeTakx();
      fake.setIgnoreSigterm(true);
      const pid = await fake.start();
      fake.signal(pid, 'SIGTERM');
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

    it('is only TAKX under the test guard (the marker), and the real install never is', async () => {
      const fake = makeFakeTakx();
      const pid = await fake.start();
      const cmdline = readFileSync(`/proc/${pid}/cmdline`, 'utf-8').replace(/\0+$/, '').split('\0').join(' ');
      const guarded = { [TEST_ROOT_ENV]: TEMP_ROOT };
      const unguarded = {};
      const realJvm = '/opt/TAKX/jre/bin/java -splash:x -ea -classpath /opt/TAKX/load install4j.org.jboss.modules.Main_TAKX';

      // Under the guard: the fake is TAKX, a real JVM never is.
      expect(takxJvmCmdlineMatcher(fake.home, guarded)(cmdline)).toBe(true);
      expect(takxJvmCmdlineMatcher('/opt/TAKX', guarded)(realJvm)).toBe(false);
      expect(findTakxJvms('/opt/TAKX')).toEqual([]); // even with the owner's TAKX running on this machine
      // Outside tests: the fake is never TAKX (the marker excludes it); a real JVM of the install is.
      const saved = process.env[TEST_ROOT_ENV];
      delete process.env[TEST_ROOT_ENV];
      try {
        expect(takxJvmCmdlineMatcher(fake.home, unguarded)(cmdline)).toBe(false);
        expect(findTakxJvms(fake.home, unguarded)).toEqual([]);
        expect(takxJvmCmdlineMatcher('/opt/TAKX', unguarded)(realJvm)).toBe(true);
        expect(takxJvmCmdlineMatcher(fake.home, unguarded)(realJvm)).toBe(false);
        expect(takxJvmCmdlineMatcher('/opt/TAKX', unguarded)(`${realJvm.replace(' install4j', ' x install4j')}Other`)).toBe(false);
      } finally {
        process.env[TEST_ROOT_ENV] = saved;
      }
      fake.killAll();
    });

    it('an isolated copy\'s TAKX (renamed argv[0], #150) is TAKX only for that copy, never for /opt/TAKX, and the reverse', async () => {
      const copy = makeFakeTakx({ isolated: true });
      const pid = await copy.start();
      const cmdline = readFileSync(`/proc/${pid}/cmdline`, 'utf-8').replace(/\0+$/, '').split('\0').join(' ');
      expect(cmdline.startsWith(`${copy.home}/jre/bin/java-takx-isolated `)).toBe(true);
      const guarded = { [TEST_ROOT_ENV]: TEMP_ROOT };
      expect(findTakxJvms(copy.home, guarded)).toEqual([pid]);
      expect(takxJvmCmdlineMatcher(copy.home, guarded)(cmdline)).toBe(true);
      const other = makeFakeTakx();
      expect(takxJvmCmdlineMatcher(other.home, guarded)(cmdline)).toBe(false);
      expect(findTakxJvms(other.home, guarded)).toEqual([]);
      const ownerJvm = '/opt/TAKX/jre/bin/java -splash:x -ea -classpath /opt/TAKX/load install4j.org.jboss.modules.Main_TAKX';
      const copyJvm = '/tmp/takx-reactive.slots/1/work/takx/jre/bin/java-takx-isolated -Dtakx.reactive.isolated=/tmp/takx-reactive.slots/1 -classpath x install4j.org.jboss.modules.Main_TAKX';
      const saved = process.env[TEST_ROOT_ENV];
      delete process.env[TEST_ROOT_ENV];
      try {
        // Pointed at the copy: its own renamed TAKX, never the owner's; pointed at /opt/TAKX: never a copy's.
        expect(takxJvmCmdlineMatcher('/tmp/takx-reactive.slots/1/work/takx', {})(copyJvm)).toBe(true);
        expect(takxJvmCmdlineMatcher('/tmp/takx-reactive.slots/1/work/takx', {})(ownerJvm)).toBe(false);
        expect(takxJvmCmdlineMatcher('/tmp/takx-reactive.slots/2/work/takx', {})(copyJvm)).toBe(false);
        expect(takxJvmCmdlineMatcher('/opt/TAKX', {})(copyJvm)).toBe(false);
        expect(takxJvmCmdlineMatcher('/opt/TAKX', {})('/opt/TAKX/jre/bin/java-takx-isolated -cp x install4j.org.jboss.modules.Main_TAKX')).toBe(true);
        expect(takxJvmCmdlineMatcher('/opt/TAKX', {})('/opt/TAKX/jre/bin/java-takx-isolatedX -cp x install4j.org.jboss.modules.Main_TAKX')).toBe(false);
      } finally {
        process.env[TEST_ROOT_ENV] = saved;
      }
      copy.killAll();
    });

    it("a JVM's forked child that hasn't exec'd (same command line) is not a second TAKX (#215)", async () => {
      const fake = makeFakeTakx();
      fake.setForkedChild(true);
      const pid = await fake.start();
      const line = await fake.waitForEvent(new RegExp(`^forked-child pid=\\d+ parent=${pid}$`));
      const child = Number(/pid=(\d+)/.exec(line)![1]);
      // Independently of the code under test: the child is there, with the JVM's command line.
      const cmd = (p: number) => procCmdlines().find((e) => e.pid === p)?.cmdline;
      expect(cmd(child)).toBe(cmd(pid));
      expect(findTakxJvms(fake.home)).toEqual([pid]);
      expect(fake.jvmPids()).toEqual([pid]);
      fake.killAll();
      await waitFor(() => cmd(child) === undefined, 5000, 'the forked child to exit with its JVM');
    });

    it("another user's TAKX is never returned (uid filter)", async () => {
      const fake = makeFakeTakx();
      const pid = await fake.start();
      const me = process.getuid!();
      expect(findTakxJvms(fake.home, process.env, me)).toEqual([pid]);
      expect(findTakxJvms(fake.home, process.env, me + 1)).toEqual([]);
      fake.killAll();
    });

    it("isn't listed by scripts/takx-session.sh's pgrep (and pgrep really runs)", async () => {
      const fake = makeFakeTakx();
      const pid = await fake.start();
      const pgrep = (pattern: string) => {
        const r = spawnSync('pgrep', ['-f', '--', pattern], { encoding: 'utf-8' });
        expect(r.error, 'pgrep must be installed').toBeUndefined();
        expect([0, 1], `pgrep rejected ${pattern}: ${r.stderr}`).toContain(r.status);
        return r.stdout.split('\n').filter(Boolean).map(Number);
      };
      // Positive control: pgrep sees the live fake by its marker and home.
      expect(pgrep(`takx\\.reactive\\.fake=1 .*${fake.home.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`)).toContain(pid);
      // The session's own pattern doesn't list it, so a session can't refuse to start, stop it, or adopt its PID.
      expect(pgrep(SESSION_PATTERN)).not.toContain(pid);
      expect(new RegExp(SESSION_PATTERN).test(readFileSync(`/proc/${pid}/cmdline`, 'utf-8').split('\0').join(' '))).toBe(false);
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
