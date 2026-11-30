import type { IncomingMessage, ServerResponse } from 'node:http';
import type { Plugin, ViteDevServer } from 'vite';

/**
 * Vite's HMR channel over HTTP long-polling, for TAKX's WebView (spike FINDINGS gotcha 3):
 * OpenJFX 21's WebKit has no working WebSocket (its natives are missing), and it holds a
 * streamed response (SSE) back until the response ends. So:
 *
 * - server -> page: `GET /__hmr_poll/poll?since=<id>&boot=<token>` answers as soon as there
 *   are messages newer than `<id>`, or with none after {@link HOLD_MS}. Every payload Vite
 *   sends through `server.ws.send` is mirrored into a log of the last {@link LOG_CAP}.
 * - page -> server: `POST /__hmr_poll/send` (only logged: plain React HMR needs nothing from
 *   the page).
 * - `boot` is a fresh token per server start: a page polling with an older one gets 410 and
 *   reconnects (Vite's client then pings and reloads the page onto the new server).
 * - `GET /__hmr_poll/poll?ping=1` answers 204: Vite's `vite-ping` reconnect probe.
 * - An inline classic script, first in `<head>`, replaces `window.WebSocket` for Vite's own
 *   `vite-hmr`/`vite-ping` sockets only, so Vite's client runs unchanged.
 *
 * Added by `takx-reactive dev` through Vite's JS API, so the author's vite.config.ts needs no
 * change and fixes ride with the CLI. Dev server only (`apply: 'serve'`).
 */

export const POLL_PATH = '/__hmr_poll/poll';
export const SEND_PATH = '/__hmr_poll/send';
/** How long a poll is held open with nothing to send. */
export const HOLD_MS = 20_000;
/** Messages kept for pages that poll late. */
export const LOG_CAP = 200;

/**
 * The page side, run as a classic inline script before `/@vite/client`. It also keeps
 * `window.__takxHmrPoll` = `{ opened, connected, updates, messages }` (counts), which the
 * scaffold's self-check reads; nothing else depends on it.
 */
export const HMR_SHIM = `(() => {
  const Native = window.WebSocket;
  const stats = (window.__takxHmrPoll = { opened: 0, connected: 0, updates: 0, messages: 0 });
  class PollSocket extends EventTarget {
    constructor(url, protocol) {
      super();
      this.url = String(url); this.protocol = protocol || ''; this.readyState = 0;
      this.binaryType = 'blob'; this.bufferedAmount = 0; this.extensions = '';
      this.onopen = null; this.onmessage = null; this.onerror = null; this.onclose = null;
      if (this.protocol === 'vite-ping') {
        // Vite pings this way after a disconnect; it succeeds once the server answers again.
        fetch('${POLL_PATH}?ping=1', { cache: 'no-store' })
          .then((r) => r.ok, () => false)
          .then((ok) => (ok ? this._open() : this._fail()));
        return;
      }
      this._poll(-1, '');
    }
    async _poll(since, boot) {
      while (this.readyState < 2) {
        let batch;
        try {
          const r = await fetch('${POLL_PATH}?since=' + since + '&boot=' + encodeURIComponent(boot), { cache: 'no-store' });
          if (!r.ok) throw new Error('status ' + r.status); // 410: the server restarted
          batch = await r.json();
        } catch (e) {
          if (this.readyState === 1) this._close(); else this._fail();
          return;
        }
        if (this.readyState >= 2) return;
        boot = batch.boot;
        if (this.readyState === 0) this._open();
        for (const m of batch.messages) {
          since = m.id;
          stats.messages++;
          if (m.payload && m.payload.type === 'connected') stats.connected++;
          if (m.payload && m.payload.type === 'update') stats.updates++;
          this._emit('message', new MessageEvent('message', { data: JSON.stringify(m.payload) }));
        }
      }
    }
    _emit(type, ev) { const h = this['on' + type]; if (typeof h === 'function') h.call(this, ev); this.dispatchEvent(ev); }
    _open() { this.readyState = 1; stats.opened++; this._emit('open', new Event('open')); }
    _fail() { this.readyState = 3; this._emit('error', new Event('error')); this._emit('close', new CloseEvent('close', { code: 1006 })); }
    _close() { this.readyState = 3; this._emit('close', new CloseEvent('close', { code: 1006 })); }
    send(data) { fetch('${SEND_PATH}', { method: 'POST', body: data }).catch(() => {}); }
    close() { if (this.readyState < 2) this._close(); }
  }
  // Only Vite's own sockets go over polling; anything else keeps the native constructor.
  const Shim = function WebSocket(url, protocols) {
    const p = Array.isArray(protocols) ? protocols[0] : protocols;
    if (p === 'vite-hmr' || p === 'vite-ping') return new PollSocket(url, p);
    return protocols === undefined ? new Native(url) : new Native(url, protocols);
  };
  Object.assign(Shim, { CONNECTING: 0, OPEN: 1, CLOSING: 2, CLOSED: 3 });
  if (Native) Shim.prototype = Native.prototype;
  window.WebSocket = Shim;
})();`;

interface Message {
  id: number;
  payload: unknown;
}

interface Waiter {
  since: number;
  res: ServerResponse;
  timer: NodeJS.Timeout;
}

export interface HmrPollOptions {
  /** Poll hold time (default {@link HOLD_MS}); tests shorten it. */
  holdMs?: number;
  /** Messages kept (default {@link LOG_CAP}). */
  cap?: number;
  /** The boot token (default: a fresh one per server start). Tests pin it. */
  boot?: () => string;
}

/** The part of a Vite dev server the plugin uses (also what tests fake). */
export interface HmrPollServer {
  ws: { send: (...args: any[]) => void };
  middlewares: { use(path: string, fn: (req: IncomingMessage, res: ServerResponse, next: () => void) => void): unknown };
  config: { logger: { info(msg: string, opts?: { timestamp?: boolean }): void } };
}

/** Refuse what a page from another origin sends (a browser on this machine can reach 127.0.0.1 too). */
function crossSite(req: IncomingMessage): boolean {
  const site = req.headers['sec-fetch-site'];
  if (site === 'cross-site' || site === 'same-site') return true;
  const origin = req.headers.origin;
  if (!origin || origin === 'null') return false;
  try {
    return new URL(origin).host !== req.headers.host;
  } catch {
    return true;
  }
}

/** Wire the long-poll channel into a (Vite) dev server. Returned for tests: the message log and the boot token. */
export function installHmrPoll(server: HmrPollServer, opts: HmrPollOptions = {}): { boot: string; log: Message[]; waiters: () => number } {
  const holdMs = opts.holdMs ?? HOLD_MS;
  const cap = opts.cap ?? LOG_CAP;
  // A fresh token per server start, so pages from before a restart get 410 and reconnect.
  const boot = opts.boot ? opts.boot() : `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
  const log: Message[] = [];
  const waiters = new Set<Waiter>();
  let seq = 0;

  const reply = (res: ServerResponse, messages: Message[]) => {
    if (res.writableEnded || res.destroyed) return;
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify({ boot, messages }));
  };

  const wsSend = server.ws.send.bind(server.ws) as (...args: unknown[]) => void;
  server.ws.send = (...args: unknown[]) => {
    wsSend(...args);
    // send(event, data) is the custom-event form; send(payload) everything else.
    const payload = typeof args[0] === 'string' ? { type: 'custom', event: args[0], data: args[1] } : args[0];
    log.push({ id: ++seq, payload });
    if (log.length > cap) log.splice(0, log.length - cap);
    for (const w of [...waiters]) {
      clearTimeout(w.timer);
      waiters.delete(w);
      reply(w.res, log.filter((m) => m.id > w.since));
    }
  };

  server.middlewares.use(POLL_PATH, (req, res) => {
    if (crossSite(req)) return void res.writeHead(403).end();
    const q = new URL(req.url ?? '', 'http://x').searchParams;
    if (q.has('ping')) return void res.writeHead(204, { 'Cache-Control': 'no-store' }).end();
    const raw = q.get('since');
    const since = raw === null || raw === '' ? -1 : Number(raw);
    if (!Number.isInteger(since) || since < -1) return void res.writeHead(400).end();
    if (since < 0) {
      server.config.logger.info('[hmr-poll] client connected', { timestamp: true });
      return reply(res, [{ id: seq, payload: { type: 'connected' } }]);
    }
    if (q.get('boot') !== boot) return void res.writeHead(410, { 'Cache-Control': 'no-store' }).end();
    const pending = log.filter((m) => m.id > since);
    if (pending.length) return reply(res, pending);
    const w: Waiter = {
      since,
      res,
      timer: setTimeout(() => {
        waiters.delete(w);
        reply(res, []);
      }, holdMs),
    };
    waiters.add(w);
    res.on('close', () => {
      clearTimeout(w.timer);
      waiters.delete(w);
    });
  });

  server.middlewares.use(SEND_PATH, (req, res) => {
    if (crossSite(req) || req.method !== 'POST') return void res.writeHead(req.method !== 'POST' ? 405 : 403).end();
    let body = '';
    req.setEncoding('utf-8');
    req.on('data', (c: string) => {
      if (body.length < 4096) body += c;
    });
    req.on('end', () => {
      if (!body.includes('"ping"')) server.config.logger.info(`[hmr-poll] client sent ${body.slice(0, 200)}`, { timestamp: true });
      res.writeHead(204).end();
    });
  });

  return { boot, log, waiters: () => waiters.size };
}

/** The Vite plugin `takx-reactive dev` adds (`createServer({ plugins: [hmrOverHttp()] })`). */
export function hmrOverHttp(opts: HmrPollOptions = {}): Plugin {
  return {
    name: 'takx-reactive:hmr-over-http',
    apply: 'serve',
    transformIndexHtml() {
      return [{ tag: 'script', children: HMR_SHIM, injectTo: 'head-prepend' }];
    },
    configureServer(server: ViteDevServer) {
      installHmrPoll(server as unknown as HmrPollServer, opts);
    },
  };
}
