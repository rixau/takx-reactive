import { request as httpRequest, type IncomingMessage, type ServerResponse } from 'node:http';
import type { Plugin, ViteDevServer } from 'vite';
import { refuseRequest } from './hmrPoll';

/**
 * Plugin routes (#227) for a page served by Vite (#230).
 *
 * A route is answered by the panel's asset server in TAKX, behind its session token: in a release build the page is on
 * that server, so `<img src="x/icon/42">` (relative) reaches it. Under `takx-reactive dev` the page comes from Vite, so
 * the same relative URL comes here. This plugin forwards it:
 *
 * - The dev runtime tells us where the routes are whenever the panel starts loading a page from this server:
 *   `POST /__takx-reactive/routes` with `{"plugin","base","prefixes"}`, `base` the asset server's
 *   `http://127.0.0.1:<port>/<token>/` (runtime `DevRoutes`). Only this project's plugin id, a loopback base of that
 *   exact shape and well-formed prefixes are taken; the last good announcement wins.
 * - A GET or HEAD under one of the prefixes (below Vite's `base`) is forwarded to `base` + the path, query as given,
 *   with no request headers but `Accept`, and the asset server's answer (status, its CSP, `nosniff`...) is passed
 *   back unchanged. `..`, `.`, empty segments, backslashes and encoded slashes are refused here (400); the asset server
 *   refuses them too.
 * - The token stays in this process's memory: it is never written to a file, never logged in full (logs show its
 *   first four characters) and never sent to the page, whose code is the same in dev and in a release build.
 * - Requests refused like the HMR channel's: a Host that isn't loopback (or in `server.allowedHosts`), a cross-site
 *   `Sec-Fetch-Site`, a foreign `Origin`.
 *
 * Under dev, a route is reachable by any local process through the dev server, as the dev page and its sources are;
 * in a release build only with the token.
 */

export const ANNOUNCE_PATH = '/__takx-reactive/routes';
/** Above the runtime's longest route timeout (2 min), so the asset server always answers first. */
export const PROXY_TIMEOUT_MS = 130_000;
const MAX_ANNOUNCE_BYTES = 8192;
const MAX_PREFIXES = 64;
const BASE = /^http:\/\/127\.0\.0\.1:(\d{1,5})\/([A-Za-z0-9_-]{43})\/$/;
const PREFIX = /^(?:\/[A-Za-z0-9._-]+)+\/$/;

export interface RouteTarget {
  port: number;
  /** `/<token>/`. Never log it: {@link redactedBase}. */
  basePath: string;
  /** Longest first. */
  prefixes: string[];
}

/** The announcement's target, or why it was refused. */
export function parseAnnouncement(body: string, pluginId: string): RouteTarget | { error: string } {
  let o: unknown;
  try {
    o = JSON.parse(body);
  } catch {
    return { error: 'not JSON' };
  }
  if (!o || typeof o !== 'object') return { error: 'not an object' };
  const a = o as Record<string, unknown>;
  if (a.plugin !== pluginId) return { error: `for plugin ${JSON.stringify(a.plugin)}, not ${pluginId}` };
  const m = typeof a.base === 'string' ? BASE.exec(a.base) : null;
  const port = m ? Number(m[1]) : 0;
  if (!m || port < 1 || port > 65535) return { error: 'base is not http://127.0.0.1:<port>/<token>/' };
  if (!Array.isArray(a.prefixes) || a.prefixes.length > MAX_PREFIXES) return { error: 'prefixes is not a list' };
  const prefixes: string[] = [];
  for (const p of a.prefixes) {
    if (typeof p !== 'string' || p.length > 128 || !PREFIX.test(p) || p.startsWith('/__takx') || p.split('/').some((s) => s === '.' || s === '..')) {
      return { error: `bad prefix ${JSON.stringify(p).slice(0, 140)}` };
    }
    prefixes.push(p);
  }
  prefixes.sort((x, y) => y.length - x.length);
  return { port, basePath: `/${m[2]}/`, prefixes };
}

/** `http://127.0.0.1:<port>/abcd…/`, for logs. */
export function redactedBase(t: RouteTarget): string {
  return `http://127.0.0.1:${t.port}/${t.basePath.slice(1, 5)}…/`;
}

/** The route path (`/x/icon/42`) of a request path below Vite's `base`, or null. */
export function routePath(rawPath: string, viteBase: string): string | null {
  const base = viteBase.startsWith('/') ? (viteBase.endsWith('/') ? viteBase : `${viteBase}/`) : '/';
  if (!rawPath.startsWith(base)) return null;
  return `/${rawPath.slice(base.length)}`;
}

/** True if a raw route path would be refused by the asset server's own rules: dot segments, `//`, `\`, `%2f`, controls. */
export function unsafePath(rawPath: string): boolean {
  let decoded: string;
  try {
    decoded = decodeURIComponent(rawPath);
  } catch {
    return true;
  }
  if (/%2f|%5c/i.test(rawPath) || decoded.includes('\\') || decoded.includes('//') || /[\u0000-\u001f\u007f]/.test(decoded)) return true;
  return decoded.split('/').some((s) => s === '.' || s === '..');
}

const HOP_BY_HOP = new Set(['connection', 'keep-alive', 'transfer-encoding', 'te', 'trailer', 'upgrade', 'proxy-authenticate', 'proxy-authorization', 'set-cookie']);

export interface RouteProxyServer {
  middlewares: { use(fn: (req: IncomingMessage, res: ServerResponse, next: () => void) => void): unknown };
  config: {
    base?: string;
    logger: { info(msg: string, opts?: { timestamp?: boolean }): void; warn(msg: string, opts?: { timestamp?: boolean }): void };
    server?: { allowedHosts?: string[] | true };
  };
}

export interface RouteProxyOptions {
  pluginId: string;
  /** Default {@link PROXY_TIMEOUT_MS}; tests shorten it. */
  timeoutMs?: number;
}

/** Installs the announcement endpoint and the proxy. Returned for tests: the current target. */
export function installRouteProxy(server: RouteProxyServer, o: RouteProxyOptions): { target: () => RouteTarget | null } {
  let target: RouteTarget | null = null;
  const timeoutMs = o.timeoutMs ?? PROXY_TIMEOUT_MS;
  const allowedHosts = () => server.config.server?.allowedHosts;
  const log = server.config.logger;

  server.middlewares.use((req, res, next) => {
    const url = req.url ?? '/';
    const q = url.indexOf('?');
    const rawPath = q < 0 ? url : url.slice(0, q);
    const rawQuery = q < 0 ? '' : url.slice(q);

    if (rawPath === ANNOUNCE_PATH) {
      if (refuseRequest(req, allowedHosts())) return void res.writeHead(403).end();
      if (req.method !== 'POST') return void res.writeHead(405, { Allow: 'POST' }).end();
      let body = '';
      let tooBig = false;
      req.setEncoding('utf-8');
      req.on('data', (c: string) => {
        if (body.length + c.length > MAX_ANNOUNCE_BYTES) tooBig = true;
        else body += c;
      });
      req.on('end', () => {
        const t = tooBig ? { error: 'too big' } : parseAnnouncement(body, o.pluginId);
        if ('error' in t) {
          log.warn(`[takx-reactive] refused a routes announcement: ${t.error}`, { timestamp: true });
          return void res.writeHead(400).end();
        }
        const changed = !target || target.port !== t.port || target.basePath !== t.basePath || target.prefixes.join() !== t.prefixes.join();
        target = t;
        if (changed) log.info(`[takx-reactive] plugin routes ${t.prefixes.join(' ')} -> ${o.pluginId}'s asset server ${redactedBase(t)}`, { timestamp: true });
        res.writeHead(204).end();
      });
      return;
    }

    const t = target;
    const path = t ? routePath(rawPath, server.config.base ?? '/') : null;
    let decoded: string | null = null;
    try {
      decoded = path === null ? null : decodeURIComponent(path);
    } catch {
      decoded = null;
    }
    if (!t || path === null || decoded === null || !t.prefixes.some((p) => decoded!.startsWith(p))) return next();

    if (refuseRequest(req, allowedHosts())) return void res.writeHead(403).end();
    if (req.method !== 'GET' && req.method !== 'HEAD') return void res.writeHead(405, { Allow: 'GET, HEAD' }).end();
    if (unsafePath(path)) return void res.writeHead(400, { 'Content-Type': 'text/plain' }).end('bad route path');

    const headers: Record<string, string> = {};
    if (typeof req.headers.accept === 'string') headers.accept = req.headers.accept;
    const up = httpRequest({ host: '127.0.0.1', port: t.port, method: req.method, path: t.basePath + path.slice(1) + rawQuery, headers, timeout: timeoutMs }, (r) => {
      const out: Record<string, string | string[]> = {};
      for (const [k, v] of Object.entries(r.headers)) if (v !== undefined && !HOP_BY_HOP.has(k)) out[k] = v;
      res.writeHead(r.statusCode ?? 502, out);
      r.pipe(res);
    });
    const fail = (why: string) => {
      log.warn(`[takx-reactive] route ${path.split('?')[0]} via ${redactedBase(t)}: ${why}`, { timestamp: true });
      if (!res.headersSent) res.writeHead(502, { 'Content-Type': 'text/plain' }).end('route proxy failed');
      else res.destroy();
    };
    up.on('timeout', () => up.destroy(new Error(`no answer in ${timeoutMs} ms`)));
    up.on('error', (e) => fail(e.message));
    res.on('close', () => up.destroy());
    up.end();
  });

  return { target: () => target };
}

/** The Vite plugin `takx-reactive dev` adds next to the HMR channel. */
export function takxRoutes(o: RouteProxyOptions): Plugin {
  return {
    name: 'takx-reactive:routes',
    apply: 'serve',
    configureServer(server: ViteDevServer) {
      installRouteProxy(server as unknown as RouteProxyServer, o);
    },
  };
}
