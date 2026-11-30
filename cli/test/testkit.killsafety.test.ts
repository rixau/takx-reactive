// Regression test: the kit's kill paths must not trust findTakxJvms (code under test).
// A mutation that made the matcher always true once had cleanupAll SIGKILL every process
// the developer owned. Here discovery is stubbed to return ONE harmless `sleep` this
// test spawned itself (never a real /proc scan), and the kit must leave it alone.
import { spawn, type ChildProcess } from 'node:child_process';
import { appendFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, afterEach, describe, expect, it, vi } from 'vitest';

const discovered = vi.hoisted(() => ({ pids: [] as number[] }));

vi.mock(import('../src/lib/takxHome'), async (importOriginal) => ({
  ...(await importOriginal()),
  // Returns exactly the PIDs the test put here: no /proc scan, so nothing else can be proposed.
  findTakxJvms: () => [...discovered.pids],
}));

const { cleanupAll, isOwnFakeJvm, makeFakeTakx } = await import('./testkit');

const children: ChildProcess[] = [];

function spawnSleep(): ChildProcess {
  const child = spawn('sleep', ['60'], { stdio: 'ignore' });
  children.push(child);
  return child;
}

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

afterEach(() => {
  discovered.pids = [];
  // Only our own ChildProcess handles, killed via the handle that spawned them.
  for (const c of children.splice(0)) c.kill('SIGKILL');
});
afterAll(() => {
  discovered.pids = [];
  cleanupAll();
});

describe.runIf(process.platform === 'linux')('test kit kill safety (Linux)', () => {
  it("killAll doesn't kill a process discovery returns that isn't one of its fakes", async () => {
    const sleeper = spawnSleep();
    const pid = sleeper.pid!;
    expect(alive(pid)).toBe(true);
    const fake = makeFakeTakx();
    discovered.pids = [pid];
    expect(fake.jvmPids()).toEqual([pid]); // the stub is in effect

    expect(fake.killAll()).toEqual([]);
    await new Promise((r) => setTimeout(r, 200));
    expect(alive(pid)).toBe(true);
    expect(sleeper.exitCode).toBeNull();
    expect(sleeper.signalCode).toBeNull();
  });

  it("killAll and signal() refuse a recorded PID whose /proc cmdline isn't this fake's JVM (e.g. a reused PID)", async () => {
    const sleeper = spawnSleep();
    const pid = sleeper.pid!;
    const fake = makeFakeTakx();
    // Pretend this fake once logged that PID starting, and discovery returns it too.
    appendFileSync(join(fake.home, '.fake', 'events.log'), `start pid=${pid} -Dtakx.reactive.fake=1\n`);
    discovered.pids = [pid];
    expect(fake.startedPids()).toEqual([pid]);

    expect(fake.killAll()).toEqual([]);
    expect(() => fake.signal(pid, 'SIGKILL')).toThrow(/Refusing/);
    await new Promise((r) => setTimeout(r, 200));
    expect(alive(pid)).toBe(true);
    expect(sleeper.signalCode).toBeNull();
  });

  it('isOwnFakeJvm rejects pid 1, this process, its parent and a plain child', () => {
    const fake = makeFakeTakx();
    const sleeper = spawnSleep();
    for (const pid of [0, 1, -1, process.pid, process.ppid, sleeper.pid!]) expect(isOwnFakeJvm(pid, fake.home)).toBe(false);
  });

  it('still kills its own fake JVM, even when discovery misses it', async () => {
    const fake = makeFakeTakx();
    const pid = await fake.start();
    expect(isOwnFakeJvm(pid, fake.home)).toBe(true);
    expect(isOwnFakeJvm(pid, makeFakeTakx().home)).toBe(false); // another fake's home
    expect(isOwnFakeJvm(pid, '/opt/TAKX')).toBe(false);
    discovered.pids = []; // discovery returns nothing
    expect(fake.killAll()).toEqual([pid]);
    for (let i = 0; i < 200 && alive(pid) && isOwnFakeJvm(pid, fake.home); i++) await new Promise((r) => setTimeout(r, 25));
    expect(isOwnFakeJvm(pid, fake.home)).toBe(false);
  });
});
