import { createServer, type Server } from 'node:http';
import { connect, type AddressInfo } from 'node:net';
import { afterAll, afterEach, describe, expect, it } from 'vitest';
import {
  checkForUpdate,
  compareVersions,
  type FetchLike,
  FORCE_UPDATE_CHECK_ENV,
  isNewerVersion,
  latestUrl,
  NO_UPDATE_CHECK_ENV,
  skipReason,
} from '../src/lib/updateCheck';
import { cleanupAll, REPO_VERSION, runCliAsync } from './testkit';

afterAll(cleanupAll);

const respond =
  (status: number, body: unknown): FetchLike =>
  async () => ({ ok: status >= 200 && status < 300, json: async () => body });

describe('compareVersions', () => {
  it.each([
    ['0.1.13', '0.1.2', 1],
    ['0.1.2', '0.1.13', -1],
    ['0.10.0', '0.9.9', 1],
    ['1.0.0', '0.99.99', 1],
    ['0.1.0', '0.1.0', 0],
    ['v0.1.1', '0.1.0', 1],
    ['0.2.0', '0.2.0-rc.1', 1],
    ['0.2.0-rc.1', '0.2.0', -1],
    ['0.2.0-rc.10', '0.2.0-rc.2', 1],
    ['0.2.0-rc.1', '0.1.9', 1],
    ['0.2.0+build.5', '0.2.0', 0],
  ])('%s vs %s → %d', (a, b, want) => {
    expect(compareVersions(a, b)).toBe(want);
  });

  it('is null for things that are not versions, and never "newer"', () => {
    expect(compareVersions('latest', '0.1.0')).toBeNull();
    expect(compareVersions('0.1', '0.1.0')).toBeNull();
    expect(isNewerVersion('garbage', '0.1.0')).toBe(false);
  });
});

describe('checkForUpdate', () => {
  const env = {};
  it('newer → the newer version', async () => {
    expect(await checkForUpdate({ isTTY: true, current: '0.1.2', env, fetch: respond(200, { version: '0.1.13' }) })).toBe('0.1.13');
  });
  it('same → null', async () => {
    expect(await checkForUpdate({ isTTY: true, current: '0.1.2', env, fetch: respond(200, { version: '0.1.2' }) })).toBeNull();
  });
  it('older → null', async () => {
    expect(await checkForUpdate({ isTTY: true, current: '0.2.0', env, fetch: respond(200, { version: '0.1.13' }) })).toBeNull();
  });
  it('404 (not published yet) → null', async () => {
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env, fetch: respond(404, { error: 'Not found' }) })).toBeNull();
  });
  it('bad body or network error → null', async () => {
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env, fetch: respond(200, null) })).toBeNull();
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env, fetch: respond(200, { version: 5 }) })).toBeNull();
    const failing: FetchLike = async () => {
      throw new Error('getaddrinfo ENOTFOUND');
    };
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env, fetch: failing })).toBeNull();
    const badJson: FetchLike = async () => ({ ok: true, json: async () => JSON.parse('{') });
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env, fetch: badJson })).toBeNull();
  });
  it('timeout → null, within the timeout, even if fetch ignores the abort', async () => {
    let aborted = false;
    const hang: FetchLike = (_url, init) =>
      new Promise(() => {
        init.signal.addEventListener('abort', () => (aborted = true));
      });
    const t0 = Date.now();
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env, fetch: hang, timeoutMs: 100 })).toBeNull();
    expect(Date.now() - t0).toBeLessThan(1000);
    expect(aborted).toBe(true);
  });
  it(`${NO_UPDATE_CHECK_ENV}=1 skips the request`, async () => {
    let called = false;
    const spy: FetchLike = async () => {
      called = true;
      return { ok: true, json: async () => ({ version: '9.9.9' }) };
    };
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env: { [NO_UPDATE_CHECK_ENV]: '1' }, fetch: spy })).toBeNull();
    expect(called).toBe(false);
    // "0" and "" don't opt out.
    expect(await checkForUpdate({ isTTY: true, current: '0.1.0', env: { [NO_UPDATE_CHECK_ENV]: '0' }, fetch: spy })).toBe('9.9.9');
  });
  it('is skipped offline, in CI and when stdout is not a terminal, unless forced; the opt-out and offline always win', () => {
    expect(skipReason({}, true)).toBeNull();
    expect(skipReason({}, false)).toBe('stdout is not a terminal');
    expect(skipReason({ CI: 'true' }, true)).toBe('CI');
    expect(skipReason({ npm_config_offline: 'true' }, true)).toBe('npm offline mode');
    expect(skipReason({ NPM_CONFIG_OFFLINE: '1' }, true)).toBe('npm offline mode');
    expect(skipReason({ npm_config_offline: 'false' }, true)).toBeNull();
    expect(skipReason({ [FORCE_UPDATE_CHECK_ENV]: '1', CI: '1' }, false)).toBeNull();
    expect(skipReason({ [FORCE_UPDATE_CHECK_ENV]: '1', npm_config_offline: 'true' }, true)).toBe('npm offline mode');
    expect(skipReason({ [FORCE_UPDATE_CHECK_ENV]: '1', [NO_UPDATE_CHECK_ENV]: '1' }, true)).toBe(NO_UPDATE_CHECK_ENV);
  });

  it('makes no request when skipped (non-TTY, CI, offline)', async () => {
    let calls = 0;
    const spy: FetchLike = async () => {
      calls++;
      return { ok: true, json: async () => ({ version: '9.9.9' }) };
    };
    expect(await checkForUpdate({ current: '0.1.0', env: {}, fetch: spy })).toBeNull();
    expect(await checkForUpdate({ current: '0.1.0', env: { CI: '1' }, isTTY: true, fetch: spy })).toBeNull();
    expect(await checkForUpdate({ current: '0.1.0', env: { npm_config_offline: 'true' }, isTTY: true, fetch: spy })).toBeNull();
    expect(calls).toBe(0);
  });

  it('asks the registry npm is configured with, for the scoped package', () => {
    expect(latestUrl({})).toBe('https://registry.npmjs.org/@takx-reactive%2fcli/latest');
    expect(latestUrl({ npm_config_registry: 'http://127.0.0.1:4873' })).toBe('http://127.0.0.1:4873/@takx-reactive%2fcli/latest');
  });
});

// End to end through the built CLI, with a local registry standing in for npm.
describe('update warning in the CLI', () => {
  let server: Server | undefined;
  afterEach(() => new Promise<void>((r) => (server ? server.close(() => r()) : r())));

  function registry(handler: (path: string) => { status: number; body?: unknown } | 'hang'): Promise<string> {
    return new Promise((resolve) => {
      server = createServer((req, res) => {
        const out = handler(req.url ?? '');
        if (out === 'hang') return; // never answers
        res.writeHead(out.status, { 'content-type': 'application/json' });
        res.end(JSON.stringify(out.body ?? {}));
      });
      server.listen(0, '127.0.0.1', () => resolve(`http://127.0.0.1:${(server!.address() as AddressInfo).port}/`));
    });
  }
  // The CLI's stdout is a pipe here, so the check must be forced on.
  const withRegistry = (url: string) => ({
    env: { [NO_UPDATE_CHECK_ENV]: undefined, [FORCE_UPDATE_CHECK_ENV]: '1', npm_config_registry: url },
  });

  it('prints the newer version and the npx @latest hint, after the banner', async () => {
    const seen: string[] = [];
    const url = await registry((p) => {
      seen.push(p);
      return { status: 200, body: { version: '99.0.0' } };
    });
    const r = await runCliAsync(['build'], withRegistry(url));
    expect(seen).toEqual(['/@takx-reactive%2fcli/latest']);
    expect(r.stderrLines[0]).toBe(`takx-reactive v${REPO_VERSION}`);
    expect(r.stderrLines[1]).toContain(`Newer version available: 99.0.0 (running ${REPO_VERSION})`);
    expect(r.stderrLines[2]).toBe('  npx @takx-reactive/cli@latest build');
  });

  it('is silent on the same version and on 404 (before the first publish)', async () => {
    for (const reply of [{ status: 200, body: { version: REPO_VERSION } }, { status: 404, body: { error: 'Not found' } }]) {
      const url = await registry(() => reply);
      const r = await runCliAsync(['build'], withRegistry(url));
      expect(r.stderr).not.toContain('Newer version');
      expect(r.stderr).toContain('Not in a takx-reactive project'); // build, outside a project: fails at once
      await new Promise<void>((res) => server!.close(() => res()));
      server = undefined;
    }
  });

  // The process must exit right after the command, never wait on the registry. Both
  // cases assert the 1.5 s cap actually fired (lower bound) and that exit followed it.
  it('exits right after the command when the registry accepts the connection and never answers', async () => {
    const url = await registry(() => 'hang');
    for (const _ of [1, 2]) {
      const t0 = Date.now();
      const r = await runCliAsync(['build'], withRegistry(url));
      const took = Date.now() - t0;
      expect(r.stderr).toContain('Not in a takx-reactive project'); // build, outside a project: fails at once
      expect(took).toBeGreaterThanOrEqual(1400);
      expect(took, `exited after ${took} ms`).toBeLessThan(2600);
    }
    server!.closeAllConnections();
  }, 15_000);

  // A connect that never completes (packets dropped: air-gapped or firewalled TAK
  // networks). This is the case global fetch got wrong (exit at ~10.5 s). 10.255.255.1 is
  // non-routable; a runner whose network rejects it at once can't produce a pending
  // connect, so the test first probes and then asserts the cap fired only when it can.
  it('exits right after the command when the connect never completes (dropped packets)', async () => {
    const pending = await connectStaysPending('10.255.255.1', 80, 500);
    for (const scheme of ['http', 'https']) {
      const t0 = Date.now();
      const r = await runCliAsync(['build'], withRegistry(`${scheme}://10.255.255.1/`));
      const took = Date.now() - t0;
      expect(r.stderr).toContain('Not in a takx-reactive project'); // build, outside a project: fails at once
      expect(r.stderr).not.toContain('Newer version');
      if (pending) expect(took, `${scheme}: the cap didn't fire`).toBeGreaterThanOrEqual(1400);
      expect(took, `${scheme}: exited after ${took} ms`).toBeLessThan(2600);
    }
  }, 15_000);

  it('is not run for --help, --version or a usage error', async () => {
    let hits = 0;
    const url = await registry(() => {
      hits++;
      return { status: 200, body: { version: '99.0.0' } };
    });
    for (const args of [['--help'], ['--version'], ['build', '--help'], ['build', '--nope'], ['nope']]) {
      const r = await runCliAsync(args, withRegistry(url));
      expect(r.stderr).not.toContain('Newer version');
    }
    expect(hits).toBe(0);
  });

  it(`${NO_UPDATE_CHECK_ENV}=1 makes no request`, async () => {
    let hits = 0;
    const url = await registry(() => {
      hits++;
      return { status: 200, body: { version: '99.0.0' } };
    });
    const r = await runCliAsync(['build'], { env: { [FORCE_UPDATE_CHECK_ENV]: '1', npm_config_registry: url } }); // the kit sets the opt-out
    expect(r.stderr).not.toContain('Newer version');
    expect(hits).toBe(0);
  });
});

/** Whether a TCP connect to host:port is still pending after `ms` (dropped, not rejected). */
function connectStaysPending(host: string, port: number, ms: number): Promise<boolean> {
  return new Promise((resolve) => {
    const s = connect(port, host);
    const done = (v: boolean) => {
      clearTimeout(t);
      s.destroy();
      resolve(v);
    };
    const t = setTimeout(() => done(true), ms);
    s.on('connect', () => done(false));
    s.on('error', () => done(false));
  });
}
