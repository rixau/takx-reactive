import { describe, expect, it } from 'vitest';
import { exec, ExecError, formatCommand, run } from '../src/lib/exec';

const node = process.execPath;

describe('exec', () => {
  it('captures output and passes input', async () => {
    const r = await exec(node, ['-e', 'process.stdin.pipe(process.stdout); console.error("err")'], { input: 'hi' });
    expect(r).toMatchObject({ code: 0, stdout: 'hi', stderr: 'err\n' });
  });

  it('a non-zero exit names the command, the exit code and the output tail', async () => {
    const p = exec(node, ['-e', 'console.error("boom"); process.exit(3)']);
    await expect(p).rejects.toBeInstanceOf(ExecError);
    await expect(p).rejects.toThrow(/Command failed \(exit 3\): .*node -e 'console.error\("boom"\); process.exit\(3\)'\n {4}boom/);
  });

  it('check: false resolves with the code', async () => {
    expect((await exec(node, ['-e', 'process.exit(2)'], { check: false })).code).toBe(2);
  });

  it('a missing binary says so and names it', async () => {
    await expect(exec('takx-reactive-no-such-binary', ['x'])).rejects.toThrow(
      'Command not found (takx-reactive-no-such-binary is not on PATH or doesn\'t exist): takx-reactive-no-such-binary x',
    );
    await expect(run('takx-reactive-no-such-binary')).rejects.toThrow('Command not found');
  });

  it('times out', async () => {
    await expect(exec(node, ['-e', 'setTimeout(()=>{}, 10000)'], { timeoutMs: 100 })).rejects.toThrow('Command timed out');
  });

  it('run reports a failing command', async () => {
    await expect(run(node, ['-e', 'process.exit(4)'])).rejects.toThrow('Command failed (exit 4)');
    expect(await run(node, ['-e', ''])).toEqual({ code: 0, signal: null });
  });

  it('formatCommand quotes what a shell would split', () => {
    expect(formatCommand('./gradlew', ['jar', '-Pa=b c', "it's"])).toBe(`./gradlew jar '-Pa=b c' 'it'\\''s'`);
  });
});
