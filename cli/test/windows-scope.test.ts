import { readdirSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { CliError } from '../src/lib/errors';
import { refuseOnWindows } from '../src/lib/platform';
import { cleanupAll, makeFakeTakx, makeProject, runCli } from './testkit';

// What 0.1.0 supports on Windows (docs/decisions/107-windows-cli-scope.md): init, preflight and build without
// --install. dev and build --install refuse there before touching anything.
afterAll(cleanupAll);

describe('Windows scope', () => {
  it('refuses on win32 only, saying nothing was changed and how to install by hand', () => {
    expect(() => refuseOnWindows('takx-reactive dev', 'linux')).not.toThrow();
    let err: unknown;
    try {
      refuseOnWindows('takx-reactive dev', 'win32');
    } catch (e) {
      err = e;
    }
    expect(err).toBeInstanceOf(CliError);
    expect((err as CliError).exitCode).toBe(1);
    expect((err as CliError).message).toMatch(/^takx-reactive dev isn't supported on Windows in takx-reactive 0\.1\.0: .*Nothing was changed\.$/);
    expect((err as CliError).hint).toMatch(/plugins/);
  });

  // On Windows CI this is the real refusal; on Linux the commands get past it (and fail later for their own reasons).
  const win = process.platform === 'win32';
  it.runIf(win)('on Windows, dev and build --install exit 1 before touching the project or TAKX', () => {
    const takx = makeFakeTakx();
    const dir = makeProject();
    const before = readdirSync(join(takx.home, 'plugins'));
    for (const args of [['dev'], ['dev', 'serve'], ['dev', '--restore-runtime'], ['build', '--install', '--yes']]) {
      const r = runCli(args, { cwd: dir, takx });
      expect(r.status, `${args.join(' ')}: ${r.stderr}`).toBe(1);
      expect(r.stderr).toMatch(/isn't supported on Windows in takx-reactive 0\.1\.0/);
    }
    expect(readdirSync(join(takx.home, 'plugins'))).toEqual(before);
  });
});
