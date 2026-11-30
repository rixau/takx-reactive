// The long-poll HMR channel (src/dev/hmrPoll.ts): the server side against a stand-in for Vite's dev server over real
// HTTP, and the page-side shim in jsdom.
import { createServer, request, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { JSDOM } from 'jsdom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  HMR_SHIM, hmrOverHttp, hmrShim, installHmrPoll, LOG_CAP, PING_TIMEOUT_MS, POLL_PATH, RECONNECT_BACKOFF_MS, RELOAD_GRACE_MS, SEND_PATH, type HmrPollOptions,
} from '../src/dev/hmrPoll';

type Handler = (req: IncomingMessage, res: ServerResponse, next: () => void) => void;

interface Harness {
  port: number;
  /** What reached the original `ws.send`. */
  wsSent: unknown[][];
  logged: string[];
  send: (...args: unknown[]) => void;
  state: ReturnType<typeof installHmrPoll>;
  close(): Promise<void>;
  /** Stop the server now, held polls included (a dev server going away). */
  kill(): Promise<void>;
}

const servers: Server[] = [];
afterEach(async () => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections();
    await new Promise((r) => s.close(r));
  }
});

/** A stand-in for Vite's dev server (connect-style `middlewares.use(path, fn)`, `ws.send`) behind a real HTTP server. */
async function harness(opts: HmrPollOptions = {}, viteServer: { allowedHosts?: string[] | true } = {}, onPort = 0): Promise<Harness> {
  const routes: Array<[string, Handler]> = [];
  const wsSent: unknown[][] = [];
  const logged: string[] = [];
  const vite = {
    ws: { send: (...a: unknown[]) => void wsSent.push(a) },
    middlewares: { use: (path: string, fn: Handler) => void routes.push([path, fn]) },
    config: { logger: { info: (m: string) => void logged.push(m) }, server: viteServer },
  };
  const state = installHmrPoll(vite, { boot: () => 'boot1', ...opts });
  const http = createServer((req, res) => {
    const r = routes.find(([p]) => req.url === p || req.url!.startsWith(`${p}?`) || req.url!.startsWith(`${p}/`));
    if (!r) return void res.writeHead(404).end();
    req.url = req.url!.slice(r[0].length) || '/'; // connect strips the mount path
    r[1](req, res, () => res.writeHead(404).end());
  });
  servers.push(http);
  const port = await new Promise<number>((res) => http.listen(onPort, '127.0.0.1', () => res((http.address() as { port: number }).port)));
  const kill = async () => {
    http.closeAllConnections();
    await new Promise<void>((r) => http.close(() => r()));
    servers.splice(servers.indexOf(http), 1);
  };
  return { port, wsSent, logged, send: vite.ws.send, state, close: () => new Promise((r) => http.close(() => r())), kill };
}

interface Reply {
  status: number;
  body: string;
  ms: number;
}

function get(port: number, path: string, headers: Record<string, string> = {}, method = 'GET', body?: string): Promise<Reply> {
  const t0 = Date.now();
  return new Promise((resolve, reject) => {
    const req = request({ host: '127.0.0.1', port, path, method, headers }, (res) => {
      let b = '';
      res.setEncoding('utf-8').on('data', (d: string) => (b += d));
      res.on('end', () => resolve({ status: res.statusCode!, body: b, ms: Date.now() - t0 }));
    });
    req.on('error', reject);
    req.end(body);
  });
}

const json = (r: Reply) => JSON.parse(r.body) as { boot: string; messages: Array<{ id: number; payload: any }> };

describe('hmrPoll: server side', () => {
  it('a first poll (no since) answers at once: connected, with the boot token', async () => {
    const h = await harness();
    const r = await get(h.port, POLL_PATH);
    expect(r.status).toBe(200);
    expect(json(r)).toEqual({ boot: 'boot1', messages: [{ id: 0, payload: { type: 'connected' } }] });
    expect(h.logged).toContain('[hmr-poll] client connected');
    expect((await get(h.port, `${POLL_PATH}?since=-1`)).status).toBe(200);
  });

  it('holds a poll until Vite sends something, then answers with it; the original ws.send still runs', async () => {
    const h = await harness();
    const poll = get(h.port, `${POLL_PATH}?since=0&boot=boot1`);
    await vi.waitFor(() => expect(h.state.waiters()).toBe(1));
    const update = { type: 'update', updates: [{ type: 'js-update', path: '/src/App.tsx' }] };
    h.send(update);
    const r = await poll;
    expect(json(r)).toEqual({ boot: 'boot1', messages: [{ id: 1, payload: update }] });
    expect(h.wsSent).toEqual([[update]]);
    expect(h.state.waiters()).toBe(0);
  });

  it('answers a held poll with no messages after the hold time', async () => {
    const h = await harness({ holdMs: 300 });
    const r = await get(h.port, `${POLL_PATH}?since=0&boot=boot1`);
    expect(json(r).messages).toEqual([]);
    expect(r.ms).toBeGreaterThanOrEqual(280);
    expect(r.ms).toBeLessThan(2000);
    expect(h.state.waiters()).toBe(0);
  });

  it('since: only newer messages, at once when there are any', async () => {
    const h = await harness();
    for (let i = 1; i <= 3; i++) h.send({ type: 'update', n: i });
    const r = await get(h.port, `${POLL_PATH}?since=1&boot=boot1`);
    expect(r.ms).toBeLessThan(1000);
    expect(json(r).messages.map((m) => m.id)).toEqual([2, 3]);
    // Nothing newer than 3: held.
    const held = get(h.port, `${POLL_PATH}?since=3&boot=boot1`);
    await vi.waitFor(() => expect(h.state.waiters()).toBe(1));
    h.send({ type: 'full-reload' });
    expect(json(await held).messages).toEqual([{ id: 4, payload: { type: 'full-reload' } }]);
  });

  it('mirrors the custom-event form send(event, data)', async () => {
    const h = await harness();
    h.send('my:event', { a: 1 });
    expect(json(await get(h.port, `${POLL_PATH}?since=0&boot=boot1`)).messages).toEqual([
      { id: 1, payload: { type: 'custom', event: 'my:event', data: { a: 1 } } },
    ]);
  });

  it('a poll with another boot token (from before a server restart) gets 410', async () => {
    const h = await harness();
    h.send({ type: 'update' });
    expect((await get(h.port, `${POLL_PATH}?since=0&boot=old`)).status).toBe(410);
    expect((await get(h.port, `${POLL_PATH}?since=0`)).status).toBe(410);
    // Each server start gets its own token by default.
    const a = await harness({ boot: undefined });
    const b = await harness({ boot: undefined });
    expect(a.state.boot).not.toBe(b.state.boot);
    expect((await get(b.port, `${POLL_PATH}?since=0&boot=${a.state.boot}`)).status).toBe(410);
  });

  it(`keeps the last ${LOG_CAP} messages`, async () => {
    const h = await harness();
    for (let i = 1; i <= LOG_CAP + 50; i++) h.send({ type: 'update', n: i });
    expect(h.state.log).toHaveLength(LOG_CAP);
    const ids = json(await get(h.port, `${POLL_PATH}?since=0&boot=boot1`)).messages.map((m) => m.id);
    expect(ids[0]).toBe(51);
    expect(ids).toHaveLength(LOG_CAP);
    expect(ids[ids.length - 1]).toBe(LOG_CAP + 50);
  });

  it('ping answers 204 without a token (Vite\'s reconnect probe)', async () => {
    const h = await harness();
    const r = await get(h.port, `${POLL_PATH}?ping=1`);
    expect(r.status).toBe(204);
  });

  it('a client that goes away is dropped from the waiters', async () => {
    const h = await harness();
    const req = request({ host: '127.0.0.1', port: h.port, path: `${POLL_PATH}?since=0&boot=boot1` });
    req.on('error', () => {});
    req.end();
    await vi.waitFor(() => expect(h.state.waiters()).toBe(1));
    req.destroy();
    await vi.waitFor(() => expect(h.state.waiters()).toBe(0));
  });

  describe('refuses anything but the dev server\'s own page (DNS rebinding, other origins)', () => {
    /** Every route the channel serves: a first poll, a held poll, a ping, a send. */
    const routes = (boot: string): Array<[string, string, string?]> => [
      ['GET', POLL_PATH],
      ['GET', `${POLL_PATH}?since=-1`],
      ['GET', `${POLL_PATH}?since=0&boot=${boot}`],
      ['GET', `${POLL_PATH}?ping=1`],
      ['POST', SEND_PATH, '{"type":"custom","event":"x"}'],
    ];

    it.each([
      ['a foreign Host (DNS rebinding)', (p: number) => ({ Host: `evil.example:${p}` })],
      ['a foreign Host without a port', () => ({ Host: 'evil.example' })],
      ['a foreign Host whose name starts like a loopback one', (p: number) => ({ Host: `127.0.0.1.evil.example:${p}` })],
      ['a foreign Origin', () => ({ Origin: 'http://evil.example' })],
      ['a foreign Origin on a loopback name', () => ({ Origin: 'http://localhost:1' })],
      ['Origin: null', () => ({ Origin: 'null' })],
      ['a rebound page: foreign Host and its own Origin', (p: number) => ({ Host: `evil.example:${p}`, Origin: `http://evil.example:${p}`, 'Sec-Fetch-Site': 'same-origin' })],
      ['Sec-Fetch-Site: cross-site', () => ({ 'Sec-Fetch-Site': 'cross-site' })],
      ['Sec-Fetch-Site: same-site', () => ({ 'Sec-Fetch-Site': 'same-site' })],
    ])('%s: 403 on every poll and send route, and nothing logged or delivered', async (_, headers) => {
      const h = await harness();
      h.send({ type: 'error', err: { message: 'x', stack: 'SECRET-SOURCE-LINE' } });
      for (const [method, path, body] of routes('boot1')) {
        const r = await get(h.port, path, headers(h.port), method, body);
        expect(r.status, `${method} ${path}`).toBe(403);
        expect(r.body).not.toContain('SECRET');
      }
      expect(h.logged).toEqual([]);
    });

    it.each([
      ['127.0.0.1', (p: number) => ({ Host: `127.0.0.1:${p}` })],
      ['localhost, with its Origin', (p: number) => ({ Host: `localhost:${p}`, Origin: `http://localhost:${p}` })],
      ['[::1]', (p: number) => ({ Host: `[::1]:${p}` })],
      ['127.0.0.1 with its own Origin (a POST)', (p: number) => ({ Host: `127.0.0.1:${p}`, Origin: `http://127.0.0.1:${p}`, 'Sec-Fetch-Site': 'same-origin' })],
    ])('loopback %s: served', async (_, headers) => {
      const h = await harness();
      h.send({ type: 'update' });
      expect((await get(h.port, `${POLL_PATH}?since=0&boot=boot1`, headers(h.port))).status).toBe(200);
      expect((await get(h.port, `${POLL_PATH}?ping=1`, headers(h.port))).status).toBe(204);
      expect((await get(h.port, SEND_PATH, headers(h.port), 'POST', '{"type":"x"}')).status).toBe(204);
    });

    it("Vite's server.allowedHosts extends the loopback set (a leading dot allows subdomains; true allows any)", async () => {
      const h = await harness({}, { allowedHosts: ['dev.example', '.lan.example'] });
      expect((await get(h.port, POLL_PATH, { Host: 'dev.example:1' })).status).toBe(200);
      expect((await get(h.port, POLL_PATH, { Host: 'box.lan.example' })).status).toBe(200);
      expect((await get(h.port, POLL_PATH, { Host: 'lan.example' })).status).toBe(200);
      expect((await get(h.port, POLL_PATH, { Host: 'evil.example' })).status).toBe(403);
      expect((await get(h.port, POLL_PATH, { Host: 'notlan.example' })).status).toBe(403);
      const any = await harness({}, { allowedHosts: true });
      expect((await get(any.port, POLL_PATH, { Host: 'evil.example' })).status).toBe(200);
    });

    it('a bad since is 400', async () => {
      const h = await harness();
      expect((await get(h.port, `${POLL_PATH}?since=abc&boot=boot1`)).status).toBe(400);
    });
  });

  it('send: logs what the page posts (pings quietly), 204', async () => {
    const h = await harness();
    expect((await get(h.port, SEND_PATH, { 'Content-Type': 'text/plain' }, 'POST', '{"type":"custom","event":"x"}')).status).toBe(204);
    expect((await get(h.port, SEND_PATH, {}, 'POST', '{"type":"ping"}')).status).toBe(204);
    expect(h.logged.filter((l) => l.includes('client sent'))).toEqual(['[hmr-poll] client sent {"type":"custom","event":"x"}']);
    expect((await get(h.port, SEND_PATH)).status).toBe(405);
  });

  it('the Vite plugin: serve only, injects the shim first in <head>', () => {
    const p = hmrOverHttp();
    expect(p.apply).toBe('serve');
    const tags = (p.transformIndexHtml as () => Array<{ tag: string; children: string; injectTo: string }>)();
    expect(tags).toEqual([{ tag: 'script', children: HMR_SHIM, injectTo: 'head-prepend' }]);
  });
});

// ---------------------------------------------------------------------------------------------------------------

const doms: JSDOM[] = [];
afterEach(() => {
  for (const d of doms.splice(0)) d.window.close();
});

interface Page {
  window: any;
  nativeCalls: unknown[][];
  fetches: string[];
  /** Resolve the next pending fetch. */
  respond(status: number, body?: unknown): Promise<void>;
  pending(): number;
}

/** A jsdom page with the shim run first, a recording stand-in for the native WebSocket, and a hand-driven fetch. */
function page(shim = HMR_SHIM): Page {
  const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { runScripts: 'outside-only', url: 'http://127.0.0.1:5180/' });
  doms.push(dom);
  const w = dom.window as any;
  const nativeCalls: unknown[][] = [];
  w.WebSocket = class NativeWebSocket {
    constructor(...args: unknown[]) {
      nativeCalls.push(args);
    }
  };
  const fetches: string[] = [];
  const queue: Array<(r: unknown) => void> = [];
  w.fetch = (url: string) => {
    fetches.push(url);
    return new Promise((resolve) => queue.push(resolve));
  };
  w.eval(shim);
  return {
    window: w,
    nativeCalls,
    fetches,
    pending: () => queue.length,
    async respond(status, body) {
      await vi.waitFor(() => expect(queue.length).toBeGreaterThan(0));
      queue.shift()!({ ok: status >= 200 && status < 300, status, json: async () => body });
      await new Promise((r) => setTimeout(r, 0));
    },
  };
}

describe('hmrPoll: the page shim (jsdom)', () => {
  it("replaces only Vite's sockets: vite-hmr and vite-ping; anything else is the native WebSocket", () => {
    const p = page();
    const other = new p.window.WebSocket('ws://example/x');
    const chat = new p.window.WebSocket('ws://example/y', 'chat');
    const list = new p.window.WebSocket('ws://example/z', ['chat', 'v2']);
    expect(p.nativeCalls).toEqual([['ws://example/x'], ['ws://example/y', 'chat'], ['ws://example/z', ['chat', 'v2']]]);
    expect(other.constructor.name).toBe('NativeWebSocket');
    expect(chat.constructor.name).toBe('NativeWebSocket');
    expect(list.constructor.name).toBe('NativeWebSocket');
    const hmr = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    expect(hmr.constructor.name).toBe('PollSocket');
    expect(p.nativeCalls).toHaveLength(3);
    expect(p.window.WebSocket.OPEN).toBe(1);
  });

  it('vite-hmr: opens on the first poll, delivers messages as JSON, polls on with since and boot', async () => {
    const p = page();
    const ws = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    const events: string[] = [];
    ws.addEventListener('open', () => events.push('open'));
    ws.addEventListener('message', (e: any) => events.push(`message ${e.data}`));
    ws.onmessage = () => events.push('onmessage');
    expect(ws.readyState).toBe(0);
    expect(p.fetches).toEqual([`${POLL_PATH}?since=-1&boot=`]);
    await p.respond(200, { boot: 'b1', messages: [{ id: 0, payload: { type: 'connected' } }] });
    expect(ws.readyState).toBe(1);
    expect(events).toEqual(['open', 'onmessage', 'message {"type":"connected"}']);
    await vi.waitFor(() => expect(p.fetches).toHaveLength(2));
    expect(p.fetches[1]).toBe(`${POLL_PATH}?since=0&boot=b1`);
    await p.respond(200, { boot: 'b1', messages: [{ id: 1, payload: { type: 'update', updates: [] } }] });
    await vi.waitFor(() => expect(p.fetches).toHaveLength(3));
    expect(p.fetches[2]).toBe(`${POLL_PATH}?since=1&boot=b1`);
    expect(p.window.__takxHmrPoll).toEqual({ opened: 1, connected: 1, updates: 1, messages: 2, reconnects: 0, pings: 0, reloads: 0 });
  });

  it('vite-hmr: a 410 (the server restarted) closes the open socket, so Vite pings and reloads', async () => {
    const p = page();
    const ws = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    const events: string[] = [];
    for (const t of ['open', 'close', 'error']) ws.addEventListener(t, () => events.push(t));
    await p.respond(200, { boot: 'b1', messages: [] });
    await p.respond(410);
    expect(ws.readyState).toBe(3);
    expect(events).toEqual(['open', 'close']);
  });

  it('vite-hmr: a server that never answers the first poll is an error, then close', async () => {
    const p = page();
    const ws = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    const events: string[] = [];
    for (const t of ['open', 'close', 'error']) ws.addEventListener(t, () => events.push(t));
    await p.respond(502);
    expect(events).toEqual(['error', 'close']);
  });

  it('vite-ping: opens when the ping answers, errors when it does not; close() stops polling', async () => {
    const p = page();
    const ok = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-ping');
    expect(p.fetches).toEqual([`${POLL_PATH}?ping=1`]);
    const okEvents: string[] = [];
    ok.addEventListener('open', () => okEvents.push('open'));
    await p.respond(204);
    expect(okEvents).toEqual(['open']);
    const down = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-ping');
    const downEvents: string[] = [];
    for (const t of ['open', 'close', 'error']) down.addEventListener(t, () => downEvents.push(t));
    await p.respond(503);
    expect(downEvents).toEqual(['error', 'close']);

    const hmr = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    await p.respond(200, { boot: 'b1', messages: [] });
    const before = p.fetches.length;
    hmr.close();
    expect(hmr.readyState).toBe(3);
    await p.respond(200, { boot: 'b1', messages: [{ id: 1, payload: { type: 'update' } }] });
    await new Promise((r) => setTimeout(r, 10));
    expect(p.fetches.length).toBe(before); // no new poll after close
  });
});

// ---------------------------------------------------------------------------------------------------------------

describe('hmrPoll: the shim reconnects after a restart (#77)', () => {
  /** Fast timings: the defaults' shape (1 s, 2 s, 4 s, 5 s), divided by 50. */
  const FAST = { backoffMs: [20, 40, 80, 100], reloadGraceMs: 150 };

  it('defaults: 1 s, 2 s, 4 s, then 5 s; 10 s grace after a reload', () => {
    expect(RECONNECT_BACKOFF_MS).toEqual([1000, 2000, 4000, 5000]);
    expect(RELOAD_GRACE_MS).toBe(10_000);
    expect(PING_TIMEOUT_MS).toBe(3000);
    expect(HMR_SHIM).toBe(hmrShim());
    expect(() => hmrShim({ backoffMs: [] })).toThrow();
  });

  it('a 410 (new server) closes the socket, pings, and reloads once the ping answers', async () => {
    const p = page(hmrShim(FAST));
    new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    await p.respond(200, { boot: 'b1', messages: [] });
    await p.respond(410);
    await vi.waitFor(() => expect(p.fetches.at(-1)).toBe(`${POLL_PATH}?ping=1`));
    await p.respond(503); // not yet
    await vi.waitFor(() => expect(p.window.__takxHmrPoll.pings).toBe(2));
    await p.respond(204);
    await vi.waitFor(() => expect(p.window.__takxHmrPoll.reloads).toBe(1));
    expect(p.window.__takxHmrPoll.reconnects).toBe(1);
  });

  it('a server that is down when the page first polls is pinged too (Vite\'s own client gives up there)', async () => {
    const p = page(hmrShim(FAST));
    new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    await p.respond(502);
    await vi.waitFor(() => expect(p.fetches.at(-1)).toBe(`${POLL_PATH}?ping=1`));
    await p.respond(204);
    await vi.waitFor(() => expect(p.window.__takxHmrPoll.reloads).toBe(1));
  });

  it('close() on purpose never reconnects', async () => {
    const p = page(hmrShim(FAST));
    const ws = new p.window.WebSocket('ws://127.0.0.1:5180/', 'vite-hmr');
    await p.respond(200, { boot: 'b1', messages: [] });
    ws.close();
    await p.respond(410);
    await new Promise((r) => setTimeout(r, 100));
    expect(p.window.__takxHmrPoll.reconnects).toBe(0);
    expect(p.fetches.filter((f) => f.includes('ping'))).toEqual([]);
  });

  /**
   * Review round 1 on PR #116: a server that accepts the ping and never answers (a wedged Vite, a stale port hold)
   * must not stop the loop. Each ping times out as "down", the backoff goes on, and once a real server answers on
   * that port the page reloads.
   */
  it('a ping that is accepted but never answered times out; reconnects once a real server answers', async () => {
    const { createServer: createNetServer } = await import('node:net');
    const first = await harness({ holdMs: 60_000 }, {}, 0);
    const port = first.port;
    const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { runScripts: 'outside-only', url: `http://127.0.0.1:${port}/` });
    doms.push(dom);
    const w = dom.window as any;
    w.fetch = (url: string, init?: RequestInit) => fetch(new URL(url, `http://127.0.0.1:${port}`), init);
    w.AbortController = AbortController;
    w.eval(hmrShim({ ...FAST, pingTimeoutMs: 200 }));
    const stats = () => w.__takxHmrPoll as { pings: number; reloads: number };
    const ws = new w.WebSocket(`ws://127.0.0.1:${port}/`, 'vite-hmr');
    const sockets = new Set<import('node:net').Socket>();
    const black = createNetServer((sock) => {
      sockets.add(sock); // accept, never answer, never close
      sock.on('error', () => {});
    });
    try {
      await vi.waitFor(() => expect(ws.readyState).toBe(1));
      await first.kill();
      await new Promise<void>((r) => black.listen(port, '127.0.0.1', () => r()));
      // Several pings reach the black hole, each times out, none reloads.
      await vi.waitFor(() => expect(sockets.size).toBeGreaterThanOrEqual(3), { timeout: 5000 });
      expect(stats().reloads).toBe(0);
      const pings = stats().pings;
      // Replace it with a real server: the loop is still going and reloads.
      for (const sock of sockets) sock.destroy();
      await new Promise<void>((r) => black.close(() => r()));
      await harness({ boot: () => 'boot2' }, {}, port);
      await vi.waitFor(() => expect(stats().reloads).toBe(1), { timeout: 5000 });
      expect(stats().pings).toBeGreaterThan(pings);
    } finally {
      ws.close();
      for (const sock of sockets) sock.destroy();
      if (black.listening) black.close();
    }
  });

  /**
   * Over real HTTP, one port: down -> up -> down -> up. jsdom doesn't navigate, so every reload "fails" and the page
   * stays: the shim must start over after the grace and reload again on the next start (rixau/atak-reactive#6: the
   * reconnect poller there never re-armed).
   */
  it('down -> up -> down -> up: pings with capped backoff while down, reloads on each up, never stops', async () => {
    const first = await harness({ holdMs: 60_000 }, {}, 0);
    const port = first.port;
    const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { runScripts: 'outside-only', url: `http://127.0.0.1:${port}/` });
    doms.push(dom);
    const w = dom.window as any;
    const pingTimes: number[] = [];
    w.fetch = (url: string, init?: RequestInit) => {
      if (url.includes('ping=1')) pingTimes.push(Date.now());
      return fetch(new URL(url, `http://127.0.0.1:${port}`), init);
    };
    w.eval(hmrShim(FAST));
    const stats = () => w.__takxHmrPoll as { opened: number; reconnects: number; pings: number; reloads: number };
    const ws = new w.WebSocket(`ws://127.0.0.1:${port}/`, 'vite-hmr');
    try {
      await vi.waitFor(() => expect(ws.readyState).toBe(1));
      await vi.waitFor(() => expect(first.state.waiters()).toBe(1));

      // down: the held poll fails, the shim pings with backoff, capped, and doesn't reload.
      await first.kill();
      await vi.waitFor(() => expect(stats().pings).toBeGreaterThanOrEqual(6), { timeout: 5000 });
      expect(stats().reloads).toBe(0);
      expect(ws.readyState).toBe(3);
      const gaps = pingTimes.slice(1).map((t, i) => t - pingTimes[i]);
      expect(gaps.slice(0, 3).every((g, i) => g >= FAST.backoffMs[i + 1] - 5)).toBe(true);
      expect(Math.max(...gaps)).toBeLessThan(FAST.backoffMs[3] + 400); // capped

      // up: the next ping answers and the page reloads.
      const second = await harness({ boot: () => 'boot2' }, {}, port);
      await vi.waitFor(() => expect(stats().reloads).toBe(1), { timeout: 5000 });

      // down again: still here after the grace (the reload didn't happen), so it pings again...
      await second.kill();
      const pingsBefore = stats().pings;
      await vi.waitFor(() => expect(stats().pings).toBeGreaterThan(pingsBefore + 2), { timeout: 5000 });
      expect(stats().reloads).toBe(1);

      // ... and up again: a second reload.
      await harness({ boot: () => 'boot3' }, {}, port);
      await vi.waitFor(() => expect(stats().reloads).toBe(2), { timeout: 5000 });
      expect(stats().reconnects).toBe(1); // one loop, re-armed after each reload, never a second loop
    } finally {
      ws.close();
    }
  });
});
