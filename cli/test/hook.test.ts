import { chmodSync, existsSync, mkdirSync, readFileSync, symlinkSync, writeFileSync } from 'node:fs';
import { createServer, type Server, type Socket } from 'node:net';
import { dirname, join } from 'node:path';
import { afterAll, afterEach, describe, expect, it } from 'vitest';
import { parseTarget } from '../src/hook/client';
import { cleanupAll, runCliAsync, tempDir } from './testkit';

// The client side of the panel test hook (#150). A fake hook here speaks the runtime's protocol (one JSON line each
// way, the token in every request); the runtime's side is tested against real JavaFX in PanelTestHookFxTest.
afterAll(cleanupAll);

const TOKEN = 'T'.repeat(43);
const DIALOG = {
  id: 'dialog-1',
  title: 'Select an Option',
  text: 'New App Plugin(s) added - Do you want to start these plugin(s):\n\nMy App',
  buttons: [{ label: 'Yes', enabled: true }, { label: 'No', enabled: true }],
  optionPane: true,
};
const PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 1, 2, 3]);

interface Fake {
  dir: string;
  requests: Record<string, unknown>[];
  server: Server;
}
const servers: Server[] = [];
afterEach(() => {
  for (const s of servers.splice(0)) s.close();
});

/**
 * A hook directory (mode 700) with a fake hook in it; `writeState: false` leaves hook.json out until later. `socketDir`
 * puts the socket in another directory, as the runtime does when the hook's directory is too long (#172).
 */
function fakeHook(
  opts: {
    writeState?: boolean;
    socketDir?: string;
    answer?: (r: Record<string, unknown>) => unknown;
    /** #306: a plugin's hook, in `<base>/plugins/<plugin>/`, whose ping names it and lists `plugins` (default: it). */
    base?: string;
    plugin?: string;
    plugins?: string[];
  } = {},
): Fake {
  let dir: string;
  if (opts.plugin !== undefined) {
    const base = opts.base ?? join(tempDir('takx-hook-'), 'h');
    mkdirSync(join(base, 'plugins'), { recursive: true, mode: 0o700 });
    chmodSync(base, 0o700);
    dir = join(base, 'plugins', opts.plugin);
    mkdirSync(dir, { mode: 0o700 });
  } else {
    dir = join(tempDir('takx-hook-'), 'h');
    mkdirSync(dir, { mode: 0o700 });
  }
  const plugin = opts.plugin;
  const socket = join(opts.socketDir ?? dir, 'hook.sock');
  const requests: Record<string, unknown>[] = [];
  const answer =
    opts.answer ??
    ((r: Record<string, unknown>) => {
      switch (r.op) {
        case 'ping':
          return { ok: true, value: plugin === undefined ? { runtime: '0.2.0' } : { runtime: '0.3.0', plugin, plugins: opts.plugins ?? [plugin] } };
        case 'panels':
          if (plugin !== undefined) return { ok: true, value: (opts.plugins ?? [plugin]).map((p) => ({ plugin: p, panel: 'web' })) };
          return { ok: true, value: [{ plugin: 'my-plugin', panel: 'web', loaded: true, paused: true, pauses: 1, resumes: 1 }] };
        case 'hide':
        case 'show':
          return { ok: true, value: { plugin: r.plugin, panel: 'web', paused: r.op === 'hide', showing: r.op === 'show', changed: true, settled: true } };
        case 'text':
          return { ok: true, value: 'Settings' };
        case 'dialogs':
          return { ok: true, value: [DIALOG] };
        case 'answer':
          if (r.button === 'Maybe') return { ok: false, error: 'no-button', message: 'no button "Maybe" (buttons: [dialog-1: Yes, dialog-1: No])' };
          return { ok: true, value: { ...DIALOG, button: r.button, closed: true } };
        case 'screenshot':
          return { ok: true, value: { width: 2, height: 1, png: PNG.toString('base64') } };
        case 'eval':
          if (r.script === 'huge') return { ok: false, error: 'too-large', message: 'a request line is at most 4194304 bytes' };
          if (plugin !== undefined) return { ok: true, value: { hook: plugin } };
          return r.script === 'throw' ? { ok: false, error: 'js-error', message: 'Error: boom' } : { ok: true, value: { a: [1] } };
        default:
          return { ok: true };
      }
    });
  const server = createServer((c: Socket) => {
    let buf = '';
    c.setEncoding('utf-8');
    c.on('data', (d: string) => {
      buf += d;
      let nl;
      while ((nl = buf.indexOf('\n')) >= 0) {
        const r = JSON.parse(buf.slice(0, nl));
        buf = buf.slice(nl + 1);
        if (r.op !== 'ping') requests.push(r);
        if (r.token !== TOKEN) {
          c.end(`${JSON.stringify({ ok: false, error: 'unauthorized', message: 'wrong token' })}\n`);
          return;
        }
        c.write(`${JSON.stringify(answer(r))}\n`);
      }
    });
  });
  server.listen(socket);
  servers.push(server);
  if (opts.writeState !== false) writeState(dir, TOKEN, socket, plugin);
  return { dir, requests, server };
}

function writeState(dir: string, token = TOKEN, socket = join(dir, 'hook.sock'), plugin?: string): void {
  const state = { version: 1, pid: process.pid, runtime: plugin === undefined ? '0.2.0' : '0.3.0', ...(plugin === undefined ? {} : { plugin }), socket, token };
  writeFileSync(join(dir, 'hook.json'), JSON.stringify(state), { mode: 0o600 });
}

/** The session directory of a plugin's fake hook (`<base>/plugins/<id>` → `<base>`). */
const baseOf = (f: Fake) => dirname(dirname(f.dir));

/** A short directory for the socket, as the runtime makes one (mode 700). */
function shortDir(): string {
  const d = join(tempDir('takx-hook-s-'), 's');
  mkdirSync(d, { mode: 0o700 });
  return d;
}

const hook = (dir: string, ...args: string[]) => runCliAsync(['hook', ...args, '--hook', dir]);

describe('takx-reactive hook', () => {
  it('sends the token, the op and the panel, and prints the value as JSON', async () => {
    const f = fakeHook();
    const r = await hook(f.dir, 'eval', 'my-plugin/web', 'return 1', '--timeout', '5000');
    expect(r.status, r.stderr).toBe(0);
    expect(r.stdout).toBe('{"a":[1]}\n');
    expect(f.requests).toEqual([{ op: 'eval', plugin: 'my-plugin', panel: 'web', script: 'return 1', token: TOKEN, timeoutMs: expect.any(Number) }]);
    expect(f.requests[0]!.timeoutMs as number).toBeLessThanOrEqual(5000);
  });

  it('panels, text --raw, wait --selector, click and fill', async () => {
    const f = fakeHook();
    expect((await hook(f.dir, 'panels')).stdout).toBe('[{"plugin":"my-plugin","panel":"web","loaded":true,"paused":true,"pauses":1,"resumes":1}]\n');
    expect((await hook(f.dir, 'text', 'my-plugin', '#nav-settings', '--raw')).stdout).toBe('Settings\n');
    expect((await hook(f.dir, 'text', 'my-plugin', '#nav-settings')).stdout).toBe('"Settings"\n');
    const w = await hook(f.dir, 'wait', 'my-plugin', '--selector', '#x');
    expect(w.status).toBe(0);
    expect(w.stdout).toBe('');
    await hook(f.dir, 'click', 'my-plugin', '#nav-settings');
    await hook(f.dir, 'fill', 'my-plugin/web', '#name', 'HOOK-1');
    expect(f.requests.map((q) => [q.op, q.plugin, q.panel, q.selector, q.value])).toEqual([
      ['panels', undefined, undefined, undefined, undefined],
      ['text', 'my-plugin', undefined, '#nav-settings', undefined],
      ['text', 'my-plugin', undefined, '#nav-settings', undefined],
      ['wait', 'my-plugin', undefined, '#x', undefined],
      ['click', 'my-plugin', undefined, '#nav-settings', undefined],
      ['fill', 'my-plugin', 'web', '#name', 'HOOK-1'],
    ]);
  });

  it('#205: hide and show send the panel and print its state', async () => {
    const f = fakeHook();
    const h = await hook(f.dir, 'hide', 'my-plugin/web', '--timeout', '5000');
    expect(h.status, h.stderr).toBe(0);
    expect(JSON.parse(h.stdout)).toEqual({ plugin: 'my-plugin', panel: 'web', paused: true, showing: false, changed: true, settled: true });
    const s = await hook(f.dir, 'show', 'my-plugin');
    expect(s.status, s.stderr).toBe(0);
    expect(JSON.parse(s.stdout)).toMatchObject({ paused: false, showing: true });
    expect(f.requests).toEqual([
      { op: 'hide', plugin: 'my-plugin', panel: 'web', token: TOKEN, timeoutMs: expect.any(Number) },
      { op: 'show', plugin: 'my-plugin', token: TOKEN, timeoutMs: expect.any(Number) },
    ]);
    expect(f.requests[0]!.timeoutMs as number).toBeLessThanOrEqual(5000);
  });

  it('#213: an unsettled hide/show prints the panel but exits 1, unless --allow-unsettled', async () => {
    const value = { plugin: 'my-plugin', panel: 'web', paused: false, showing: true, changed: true, settled: false };
    const f = fakeHook({ answer: (r) => (r.op === 'show' || r.op === 'hide' ? { ok: true, value } : { ok: true }) });
    const r = await hook(f.dir, 'show', 'my-plugin', '--timeout', '400');
    expect(r.status).toBe(1);
    expect(JSON.parse(r.stdout)).toEqual(value);
    expect(r.stderr).toContain('hook show: unsettled');
    const j = await hook(f.dir, 'hide', 'my-plugin', '--json');
    expect(j.status).toBe(1);
    expect(JSON.parse(j.stdout)).toEqual({ ok: true, value });
    const a = await hook(f.dir, 'show', 'my-plugin', '--allow-unsettled');
    expect(a.status, a.stderr).toBe(0);
    expect(JSON.parse(a.stdout)).toEqual(value);
    expect((await hook(f.dir, 'show', 'my-plugin', '--json', '--allow-unsettled')).status).toBe(0);
  });

  it('#213: a hide/show answer without settled (an older dev runtime) is unsettled too', async () => {
    const value = { plugin: 'my-plugin', panel: 'web', paused: true, showing: false, changed: true };
    const f = fakeHook({ answer: (r) => (r.op === 'show' || r.op === 'hide' ? { ok: true, value } : { ok: true }) });
    const r = await hook(f.dir, 'hide', 'my-plugin');
    expect(r.status).toBe(1);
    expect(JSON.parse(r.stdout)).toEqual(value);
    expect(r.stderr).toContain('hook hide: unsettled');
    expect((await hook(f.dir, 'hide', 'my-plugin', '--json')).status).toBe(1);
    expect((await hook(f.dir, 'hide', 'my-plugin', '--allow-unsettled')).status).toBe(0);
  });

  it('#205: a hide the runtime refuses (not docked, timeout) exits 1 with its code', async () => {
    const f = fakeHook({ answer: (r) => (r.op === 'hide' ? { ok: false, error: 'not-docked', message: 'my-plugin was not docked with ReactiveDocking.dock' } : { ok: true }) });
    const r = await hook(f.dir, 'hide', 'my-plugin');
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('hook hide: not-docked: my-plugin was not docked');
  });

  it('an operation that fails exits 1 with its error code; --json prints the whole answer', async () => {
    const f = fakeHook();
    const r = await hook(f.dir, 'eval', 'my-plugin', 'throw');
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('hook eval: js-error: Error: boom');
    // A request the runtime refuses as too large is a failed operation (1), not a missing hook (2).
    const big = await hook(f.dir, 'eval', 'my-plugin', 'huge');
    expect(big.status).toBe(1);
    expect(big.stderr).toContain('too-large');
    const j = await hook(f.dir, 'eval', 'my-plugin', 'throw', '--json');
    expect(j.status).toBe(1);
    expect(JSON.parse(j.stdout)).toEqual({ ok: false, error: 'js-error', message: 'Error: boom' });
  });

  it('#228: dialogs lists the open dialogs; answer presses a button and prints the closed dialog', async () => {
    const f = fakeHook();
    const l = await hook(f.dir, 'dialogs', '--wait', '--text', 'start these plugin', '--timeout', '5000');
    expect(l.status, l.stderr).toBe(0);
    expect(JSON.parse(l.stdout)).toEqual([DIALOG]);
    const a = await hook(f.dir, 'answer', 'Yes', '--title', 'Select', '--dialog', 'dialog-1');
    expect(a.status, a.stderr).toBe(0);
    expect(JSON.parse(a.stdout)).toEqual({ ...DIALOG, button: 'Yes', closed: true });
    expect(await hook(f.dir, 'dialogs')).toMatchObject({ status: 0 });
    expect(f.requests).toEqual([
      { op: 'dialogs', wait: true, text: 'start these plugin', token: TOKEN, timeoutMs: expect.any(Number) },
      { op: 'answer', button: 'Yes', title: 'Select', dialog: 'dialog-1', token: TOKEN, timeoutMs: expect.any(Number) },
      { op: 'dialogs', token: TOKEN, timeoutMs: expect.any(Number) },
    ]);
    const n = await hook(f.dir, 'answer', 'Maybe');
    expect(n.status).toBe(1);
    expect(n.stderr).toContain('hook answer: no-button: no button "Maybe"');
  });

  it('#243: an answer whose dialog stayed open prints it but exits 1, unless --allow-open', async () => {
    const f = fakeHook({ answer: (r) => (r.op === 'answer' ? { ok: true, value: { ...DIALOG, button: r.button, closed: false } } : { ok: true }) });
    const a = await hook(f.dir, 'answer', 'Yes');
    expect(a.status).toBe(1);
    expect(JSON.parse(a.stdout)).toMatchObject({ closed: false });
    expect(a.stderr).toContain('still-open');
    expect((await hook(f.dir, 'answer', 'Yes', '--json')).status).toBe(1);
    expect((await hook(f.dir, 'answer', 'Yes', '--allow-open')).status).toBe(0);
    expect((await hook(f.dir, 'dialogs', '--allow-open')).status).toBe(1);
    // A runtime that doesn't say closed: not a pass either.
    const g = fakeHook({ answer: () => ({ ok: true, value: { id: 'dialog-1' } }) });
    expect((await hook(g.dir, 'answer', 'Yes')).status).toBe(1);
  });

  it('#228: dialog flags are for dialogs and answer only', async () => {
    const f = fakeHook();
    for (const args of [['hook', 'panels', '--title', 'x'], ['hook', 'eval', 'p', 'return 1', '--text', 'x'], ['hook', 'answer'],
      ['hook', 'answer', 'Yes', '--wait'], ['hook', 'answer', 'Yes', 'No'], ['hook', 'dialogs', 'extra'], ['hook', 'answer', ''], ['hook', 'show', 'p', '--dialog', 'dialog-1']]) {
      const r = await runCliAsync([...args, '--hook', f.dir]);
      expect(r.status, args.join(' ')).toBe(1);
    }
    expect(f.requests).toEqual([]);
  });

  it('screenshot writes the PNG', async () => {
    const f = fakeHook();
    const out = join(tempDir(), 'shot.png');
    const r = await hook(f.dir, 'screenshot', 'my-plugin', out);
    expect(r.status, r.stderr).toBe(0);
    expect(readFileSync(out)).toEqual(PNG);
    expect(JSON.parse(r.stdout)).toEqual({ file: out, width: 2, height: 1 });
  });

  it('waits for a hook that appears later (TAKX still starting)', async () => {
    const f = fakeHook({ writeState: false });
    setTimeout(() => writeState(f.dir), 700);
    const r = await hook(f.dir, 'panels', '--timeout', '10000');
    expect(r.status, r.stderr).toBe(0);
  });

  it('no hook: exit 2 at the timeout, naming the dev runtime', async () => {
    const dir = join(tempDir('takx-hook-'), 'none');
    const t0 = Date.now();
    const r = await hook(dir, 'panels', '--timeout', '800');
    expect(r.status).toBe(2);
    expect(Date.now() - t0).toBeLessThan(10_000);
    expect(r.stderr).toContain('takx-runtime-dev');
  });

  it('a hook.json of a TAKX that exited is not used', async () => {
    const f = fakeHook({ writeState: false });
    writeFileSync(join(f.dir, 'hook.json'), JSON.stringify({ pid: 2 ** 22 + 12345, socket: join(f.dir, 'hook.sock'), token: TOKEN }), { mode: 0o600 });
    const r = await hook(f.dir, 'panels', '--timeout', '600');
    expect(r.status).toBe(2);
    expect(f.requests).toEqual([]);
  });

  it('refuses a hook directory others can reach, and sends it nothing', async () => {
    const f = fakeHook();
    chmodSync(f.dir, 0o755);
    const r = await hook(f.dir, 'panels', '--timeout', '600');
    expect(r.status).toBe(2);
    expect(r.stderr).toContain('open to others');
    expect(f.requests).toEqual([]);
  });

  it('#172: follows hook.json to a socket in another private directory', async () => {
    const sd = shortDir();
    const f = fakeHook({ socketDir: sd });
    expect(existsSync(join(f.dir, 'hook.sock'))).toBe(false);
    const r = await hook(f.dir, 'panels', '--timeout', '5000');
    expect(r.status, r.stderr).toBe(0);
    expect(f.requests.map((q) => [q.op, q.token])).toEqual([['panels', TOKEN]]);
  });

  it("#172: refuses a socket whose directory others can reach or that is a symlink, and sends it nothing", async () => {
    const sd = shortDir();
    const f = fakeHook({ socketDir: sd });
    chmodSync(sd, 0o755);
    const r = await hook(f.dir, 'panels', '--timeout', '600');
    expect(r.status).toBe(2);
    expect(r.stderr).toContain('open to others');
    chmodSync(sd, 0o700);
    const link = join(tempDir('takx-hook-l-'), 'l');
    symlinkSync(sd, link);
    writeState(f.dir, TOKEN, join(link, 'hook.sock'));
    const l = await hook(f.dir, 'panels', '--timeout', '600');
    expect(l.status).toBe(2);
    expect(l.stderr).toContain('symlinks are refused');
    expect(f.requests).toEqual([]);
  });

  it('#172: a hook that could not open is reported at once, with its reason', async () => {
    const f = fakeHook({ writeState: false });
    writeFileSync(join(f.dir, 'hook.json'), JSON.stringify({ version: 1, pid: process.pid, runtime: '0.2.0', build: 'dev', error: 'hook.sock is 177 bytes, over a Unix socket\'s 107 (#172)' }), { mode: 0o600 });
    const t0 = Date.now();
    const r = await hook(f.dir, 'panels', '--timeout', '20000');
    expect(r.status).toBe(2);
    expect(Date.now() - t0).toBeLessThan(10_000);
    expect(r.stderr).toContain('did not open: hook.sock is 177 bytes');
    expect(f.requests).toEqual([]);
  });

  it('a wrong token is refused by the hook', async () => {
    const f = fakeHook({ writeState: false });
    writeState(f.dir, 'W'.repeat(43));
    const r = await hook(f.dir, 'panels', '--timeout', '800');
    expect(r.status).toBe(2);
    expect(r.stderr).toContain('unauthorized');
  });

  it('takes the directory from TAKX_REACTIVE_TEST_HOOK', async () => {
    const f = fakeHook();
    const r = await runCliAsync(['hook', 'panels'], { env: { TAKX_REACTIVE_TEST_HOOK: f.dir } });
    expect(r.status, r.stderr).toBe(0);
  });

  it('usage errors', async () => {
    const f = fakeHook();
    for (const args of [['hook'], ['hook', 'nope'], ['hook', 'eval', 'my-plugin'], ['hook', 'click', 'BAD/x', '#a'],
      ['hook', 'panels', '--selector', '#a'], ['hook', 'hide'], ['hook', 'show', 'p', 'extra'], ['hook', 'hide', 'p', '--until', 'x'], ['hook', 'wait', 'p', '--selector', 'a', '--until', 'b'], ['hook', 'panels', '--timeout', 'x'], ['hook', 'eval', 'p', 'return 1', '--allow-unsettled']]) {
      const r = await runCliAsync([...args, '--hook', f.dir]);
      expect(r.status, args.join(' ')).toBe(1);
    }
    const none = await runCliAsync(['hook', 'panels']);
    expect(none.status).toBe(1);
    expect(none.stderr).toContain('TAKX_REACTIVE_TEST_HOOK');
    expect(f.requests).toEqual([]);
    expect(existsSync(f.dir)).toBe(true);
  });

  describe('#306: one hook per runtime copy, in <dir>/plugins/<id>/', () => {
    it('routes a panel request to its plugin\'s hook; panels and ping cover every hook', async () => {
      const a = fakeHook({ plugin: 'alpha' });
      const base = baseOf(a);
      const b = fakeHook({ base, plugin: 'beta' });
      const ea = await hook(base, 'eval', 'alpha/web', 'return 1', '--timeout', '5000');
      expect(ea.status, ea.stderr).toBe(0);
      expect(JSON.parse(ea.stdout)).toEqual({ hook: 'alpha' });
      const eb = await hook(base, 'eval', 'beta', 'return 1', '--timeout', '5000');
      expect(JSON.parse(eb.stdout)).toEqual({ hook: 'beta' });
      expect(a.requests.map((q) => [q.op, q.plugin, q.panel])).toEqual([['eval', 'alpha', 'web']]);
      expect(b.requests.map((q) => [q.op, q.plugin, q.panel])).toEqual([['eval', 'beta', undefined]]);

      const p = await hook(base, 'panels', '--timeout', '5000');
      expect(p.status, p.stderr).toBe(0);
      expect(JSON.parse(p.stdout)).toEqual([{ plugin: 'alpha', panel: 'web' }, { plugin: 'beta', panel: 'web' }]);
      const pj = await hook(base, 'panels', '--json');
      expect(JSON.parse(pj.stdout)).toEqual({ ok: true, value: [{ plugin: 'alpha', panel: 'web' }, { plugin: 'beta', panel: 'web' }] });
      const ping = await hook(base, 'ping');
      expect(JSON.parse(ping.stdout).map((x: { plugin: string }) => x.plugin)).toEqual(['alpha', 'beta']);
      const pingB = await hook(base, 'ping', 'beta');
      expect(pingB.status, pingB.stderr).toBe(0);
      expect(JSON.parse(pingB.stdout)).toMatchObject({ plugin: 'beta' });
      expect((await hook(base, 'ping', 'beta/web')).status).toBe(1);
    });

    it('waits for a plugin whose hook opens later (with its first panel)', async () => {
      const a = fakeHook({ plugin: 'alpha' });
      const base = baseOf(a);
      const b = fakeHook({ base, plugin: 'beta', writeState: false });
      setTimeout(() => writeState(b.dir, TOKEN, join(b.dir, 'hook.sock'), 'beta'), 700);
      const r = await hook(base, 'wait', 'beta', '--timeout', '10000');
      expect(r.status, r.stderr).toBe(0);
      expect(b.requests.map((q) => q.op)).toEqual(['wait']);
      expect(a.requests).toEqual([]);
    });

    it('a plugin no hook has is no-panel (exit 1) at the deadline, and nothing is sent', async () => {
      const a = fakeHook({ plugin: 'alpha' });
      const t0 = Date.now();
      const r = await hook(baseOf(a), 'eval', 'nobody', 'return 1', '--timeout', '800');
      expect(r.status).toBe(1);
      expect(Date.now() - t0).toBeLessThan(10_000);
      expect(r.stderr).toContain('hook eval: no-panel');
      expect(r.stderr).toContain('nobody');
      expect(a.requests).toEqual([]);
      const j = await hook(baseOf(a), 'eval', 'nobody', 'return 1', '--timeout', '300', '--json');
      expect(j.status).toBe(1);
      expect(JSON.parse(j.stdout)).toMatchObject({ ok: false, error: 'no-panel' });
    });

    it('a plugin whose panels belong to another copy goes to that copy\'s hook; two such hooks are ambiguous', async () => {
      const a = fakeHook({ plugin: 'alpha', plugins: ['alpha', 'delta'] });
      const base = baseOf(a);
      const b = fakeHook({ base, plugin: 'beta' });
      const r = await hook(base, 'eval', 'delta', 'return 1', '--timeout', '5000');
      expect(r.status, r.stderr).toBe(0);
      expect(a.requests.map((q) => [q.op, q.plugin])).toEqual([['eval', 'delta']]);

      const c = fakeHook({ base, plugin: 'gamma', plugins: ['gamma', 'delta'] });
      const amb = await hook(base, 'eval', 'delta', 'return 1', '--timeout', '5000');
      expect(amb.status).toBe(1);
      expect(amb.stderr).toContain('hook eval: ambiguous-hook');
      expect(amb.stderr).toContain('--hook');
      expect(a.requests.length + b.requests.length + c.requests.length).toBe(1);
      // --hook naming one plugin's directory picks it.
      const one = await hook(c.dir, 'eval', 'delta', 'return 1', '--timeout', '5000');
      expect(one.status, one.stderr).toBe(0);
      expect(JSON.parse(one.stdout)).toEqual({ hook: 'gamma' });
    });

    it('dialogs and answer go through exactly one hook', async () => {
      const a = fakeHook({ plugin: 'alpha' });
      const base = baseOf(a);
      const b = fakeHook({ base, plugin: 'beta' });
      const l = await hook(base, 'dialogs', '--timeout', '5000');
      expect(l.status, l.stderr).toBe(0);
      expect(JSON.parse(l.stdout)).toEqual([DIALOG]);
      const x = await hook(base, 'answer', 'Yes', '--timeout', '5000');
      expect(x.status, x.stderr).toBe(0);
      expect([...a.requests, ...b.requests].map((q) => q.op)).toEqual(['dialogs', 'answer']);
      // Any hook will do: with only beta's left, it answers.
      a.server.close();
      writeFileSync(join(a.dir, 'hook.json'), JSON.stringify({ pid: 2 ** 22 + 12345, socket: join(a.dir, 'hook.sock'), token: TOKEN, plugin: 'alpha' }), { mode: 0o600 });
      expect((await hook(base, 'dialogs', '--timeout', '5000')).status).toBe(0);
      expect(b.requests.at(-1)!.op).toBe('dialogs');
    });

    it('a plugin\'s hook that could not open is reported at once; the other plugins\' still work', async () => {
      const a = fakeHook({ plugin: 'alpha' });
      const base = baseOf(a);
      const b = fakeHook({ base, plugin: 'beta', writeState: false });
      writeFileSync(join(b.dir, 'hook.json'), JSON.stringify({ version: 1, pid: process.pid, plugin: 'beta', error: 'boom (#172)' }), { mode: 0o600 });
      const t0 = Date.now();
      const r = await hook(base, 'wait', 'beta', '--timeout', '20000');
      expect(r.status).toBe(2);
      expect(Date.now() - t0).toBeLessThan(10_000);
      expect(r.stderr).toContain('did not open: boom (#172)');
      expect((await hook(base, 'wait', 'alpha', '--timeout', '5000')).status).toBe(0);
      expect((await hook(base, 'panels', '--timeout', '5000')).status).toBe(0);
      expect(b.requests).toEqual([]);
    });

    it('refuses a plugins/ directory others can reach, and sends nothing', async () => {
      const a = fakeHook({ plugin: 'alpha' });
      const base = baseOf(a);
      chmodSync(join(base, 'plugins'), 0o755);
      const r = await hook(base, 'panels', '--timeout', '600');
      expect(r.status).toBe(2);
      expect(r.stderr).toContain('open to others');
      chmodSync(join(base, 'plugins'), 0o700);
      chmodSync(a.dir, 0o750);
      const e = await hook(base, 'eval', 'alpha', 'return 1', '--timeout', '600');
      expect(e.status).toBe(2);
      expect(e.stderr).toContain('open to others');
      expect(a.requests).toEqual([]);
    });

    it('--help says what exit 2 means with several hooks', async () => {
      const r = await runCliAsync(['hook', '--help']);
      expect(r.status).toBe(0);
      const text = r.stdout.replace(/\s+/g, ' ');
      expect(text).toContain('2 when no hook answers, or the plugin\'s own hook (or a shared one) could not open, even while other plugins\' hooks answer');
      expect(text).toContain('no-panel and ambiguous-hook included');
    });

    it('a shared hook of a runtime before #306 still serves every plugin', async () => {
      const f = fakeHook();
      const r = await hook(f.dir, 'eval', 'any-plugin', 'return 1', '--timeout', '5000');
      expect(r.status, r.stderr).toBe(0);
      expect(f.requests.map((q) => q.plugin)).toEqual(['any-plugin']);
    });
  });

  it('parseTarget', () => {
    expect(parseTarget('my-plugin')).toEqual({ plugin: 'my-plugin' });
    expect(parseTarget('my-plugin/web-2')).toEqual({ plugin: 'my-plugin', panel: 'web-2' });
    expect(() => parseTarget('My/x')).toThrow();
    expect(() => parseTarget('a/b/c')).toThrow();
  });
});
