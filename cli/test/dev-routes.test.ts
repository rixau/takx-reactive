// Plugin routes under `takx-reactive dev` (#230): the route proxy (src/dev/routeProxy.ts) in the project's real Vite,
// forwarding route prefixes to a stand-in for the panel's asset server (token path, route CSP).
import { createServer as createHttpServer, request as httpRequest, type Server as HttpServer } from 'node:http';
import { type Server } from 'node:net';
import { mkdirSync, symlinkSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ANNOUNCE_PATH, parseAnnouncement, routePath, unsafePath } from '../src/dev/routeProxy';
import { holdPort, releasePort } from '../src/dev/port';
import { startVite, type RunningVite } from '../src/dev/vite';
import { createLogger } from '../src/lib/log';
import { CLI_DIR, cleanupAll, ephemeralPort, tempDir, writeTree } from './testkit';

const quiet = createLogger({ write: () => true }, { write: () => true }, { NO_COLOR: '1' });

/** A minimal web/ app with the CLI's Vite as its own. */
function webApp(): string {
  const web = join(tempDir('takx-cli-routes-'), 'web');
  writeTree(web, {
    'package.json': '{"name":"w","private":true,"type":"module"}',
    'index.html': '<!doctype html><html><head><title>t</title></head><body><img id="icon" src="x/icon/42"></body></html>',
    'vite.config.mjs': "export default { base: './' };\n",
  });
  mkdirSync(join(web, 'node_modules'));
  symlinkSync(join(CLI_DIR, 'node_modules', 'vite'), join(web, 'node_modules', 'vite'));
  return web;
}

const TOKEN = 'AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_abcde';
const ROUTE_CSP = "sandbox; default-src 'none'";
const PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 1, 2, 3]);

const running: RunningVite[] = [];
const servers: HttpServer[] = [];
const held: Server[] = [];
afterEach(async () => {
  for (const v of running.splice(0)) await v.close();
  for (const s of servers.splice(0)) await new Promise((r) => s.close(r));
  for (const s of held.splice(0)) await releasePort(s);
  cleanupAll();
});

/** The asset server: 403 without the token, a route under /x/icon/ (and its headers), 404 otherwise. */
async function assetServer(): Promise<{ port: number; seen: { url: string; headers: Record<string, unknown> }[] }> {
  const seen: { url: string; headers: Record<string, unknown> }[] = [];
  const s = createHttpServer((req, res) => {
    seen.push({ url: req.url ?? '', headers: { ...req.headers } });
    const path = (req.url ?? '').split('?')[0];
    if (!path.startsWith(`/${TOKEN}/`)) return void res.writeHead(403, { 'Content-Type': 'text/plain' }).end('forbidden');
    if (path.startsWith(`/${TOKEN}/x/icon/`)) {
      res.writeHead(200, { 'Content-Type': 'image/png', 'Content-Security-Policy': ROUTE_CSP, 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-cache' });
      return void res.end(req.method === 'HEAD' ? undefined : PNG);
    }
    res.writeHead(404).end();
  });
  await new Promise<void>((r) => s.listen(0, '127.0.0.1', r));
  servers.push(s);
  return { port: (s.address() as { port: number }).port, seen };
}

function raw(port: number, method: string, path: string, headers: Record<string, string> = {}, body?: string): Promise<{ status: number; headers: Record<string, unknown>; body: Buffer }> {
  return new Promise((resolve, reject) => {
    const r = httpRequest({ host: '127.0.0.1', port, method, path, headers }, (res) => {
      const chunks: Buffer[] = [];
      res.on('data', (c: Buffer) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body: Buffer.concat(chunks) }));
    });
    r.on('error', reject);
    r.setTimeout(10_000, () => r.destroy(new Error('timeout')));
    r.end(body);
  });
}

const announce = (port: number, o: unknown) => raw(port, 'POST', ANNOUNCE_PATH, { 'Content-Type': 'application/json' }, JSON.stringify(o));

describe('dev: plugin routes through the dev server (#230)', () => {
  it('parses only a well-formed announcement for its own plugin', () => {
    const base = `http://127.0.0.1:4242/${TOKEN}/`;
    expect(parseAnnouncement(JSON.stringify({ plugin: 'p', base, prefixes: ['/x/', '/x/icon/'] }), 'p')).toEqual({ port: 4242, basePath: `/${TOKEN}/`, prefixes: ['/x/icon/', '/x/'] });
    for (const bad of [
      'nope',
      '[]',
      { plugin: 'other', base, prefixes: [] },
      { plugin: 'p', base: `http://localhost:4242/${TOKEN}/`, prefixes: [] },
      { plugin: 'p', base: `http://127.0.0.1:4242/${TOKEN}/x/`, prefixes: [] },
      { plugin: 'p', base: `http://127.0.0.1:4242/short/`, prefixes: [] },
      { plugin: 'p', base: `http://10.0.0.1:4242/${TOKEN}/`, prefixes: [] },
      { plugin: 'p', base: `http://127.0.0.1:99999/${TOKEN}/`, prefixes: [] },
      { plugin: 'p', base, prefixes: ['/'] },
      { plugin: 'p', base, prefixes: ['/x'] },
      { plugin: 'p', base, prefixes: ['/../'] },
      { plugin: 'p', base, prefixes: ['/__takx-reactive/'] },
      { plugin: 'p', base, prefixes: ['/x y/'] },
      { plugin: 'p', base, prefixes: 'x' },
    ]) {
      expect(parseAnnouncement(typeof bad === 'string' ? bad : JSON.stringify(bad), 'p'), JSON.stringify(bad)).toHaveProperty('error');
    }
  });

  it('maps request paths below Vite\'s base and refuses unsafe ones', () => {
    expect(routePath('/x/icon/1', '/')).toBe('/x/icon/1');
    expect(routePath('/app/x/icon/1', '/app/')).toBe('/x/icon/1');
    expect(routePath('/x/icon/1', '/app/')).toBeNull();
    for (const p of ['/x/icon/../a', '/x/icon/%2e%2e/a', '/x/icon/./a', '/x/icon//a', '/x/icon/a%2fb', '/x/icon/a%5cb', '/x/icon/a\\b', '/x/icon/%0a', '/x/icon/%zz']) {
      expect(unsafePath(p), p).toBe(true);
    }
    expect(unsafePath('/x/icon/42')).toBe(false);
    expect(unsafePath('/x/icon/a%20b.png')).toBe(false);
  });

  it('forwards route prefixes to the announced asset server with the token, and nothing else', async () => {
    const asset = await assetServer();
    // Vite's logger writes to the console.
    const lines: string[] = [];
    const capture = (...a: unknown[]) => void lines.push(a.map(String).join(' '));
    const spies = [vi.spyOn(console, 'log').mockImplementation(capture), vi.spyOn(console, 'warn').mockImplementation(capture), vi.spyOn(console, 'info').mockImplementation(capture), vi.spyOn(console, 'error').mockImplementation(capture)];
    const log = quiet;
    const port = await ephemeralPort();
    const hold = await holdPort(port);
    held.push(hold);
    const vite = await startVite({ webDir: webApp(), port, held: hold, log, pluginId: 'my-plugin' });
    running.push(vite);

    // Before any announcement nothing is forwarded.
    const before = await raw(port, 'GET', '/x/icon/1');
    expect(before.body.equals(PNG)).toBe(false);
    expect(asset.seen).toHaveLength(0);

    const base = `http://127.0.0.1:${asset.port}/${TOKEN}/`;
    expect((await announce(port, { plugin: 'other-plugin', base, prefixes: ['/x/icon/'] })).status).toBe(400);
    expect((await announce(port, { plugin: 'my-plugin', base: `http://192.168.0.2:${asset.port}/${TOKEN}/`, prefixes: ['/x/icon/'] })).status).toBe(400);
    expect((await raw(port, 'GET', ANNOUNCE_PATH)).status).toBe(405);
    // A well-formed announcement from a browser page on another site, an opaque origin, a sibling localhost port or a
    // rebinding Host is refused before its body is read, and changes nothing.
    const good = JSON.stringify({ plugin: 'my-plugin', base, prefixes: ['/x/icon/'] });
    const json = { 'Content-Type': 'application/json' };
    for (const [what, h] of [
      ['cross-site', { 'Sec-Fetch-Site': 'cross-site' }],
      ['same-site', { 'Sec-Fetch-Site': 'same-site' }],
      ['Origin: null', { Origin: 'null' }],
      ['sibling localhost port', { Origin: `http://127.0.0.1:${port + 1}` }],
      ['sibling localhost name', { Origin: `http://localhost:${port}` }],
      ['foreign Origin', { Origin: 'http://evil.example' }],
      ['foreign Host', { Host: 'evil.example' }],
      ['foreign Host with port', { Host: `evil.example:${port}` }],
    ] as [string, Record<string, string>][]) {
      expect((await raw(port, 'POST', ANNOUNCE_PATH, { ...json, ...h }, good)).status, what).toBe(403);
    }
    expect((await raw(port, 'GET', '/x/icon/1')).body.equals(PNG), 'a refused announcement took effect').toBe(false);
    expect(asset.seen).toHaveLength(0);
    expect((await announce(port, { plugin: 'my-plugin', base, prefixes: ['/x/icon/'] })).status).toBe(204);

    const got = await raw(port, 'GET', '/x/icon/42?size=4', { Cookie: 'c=1', Referer: 'http://127.0.0.1/', Accept: 'image/*' });
    expect(got.status).toBe(200);
    expect(got.body.equals(PNG)).toBe(true);
    expect(got.headers['content-type']).toBe('image/png');
    expect(got.headers['content-security-policy']).toBe(ROUTE_CSP);
    expect(got.headers['x-content-type-options']).toBe('nosniff');
    expect(asset.seen.at(-1)!.url).toBe(`/${TOKEN}/x/icon/42?size=4`);
    expect(asset.seen.at(-1)!.headers.cookie).toBeUndefined();
    expect(asset.seen.at(-1)!.headers.referer).toBeUndefined();
    expect(asset.seen.at(-1)!.headers.accept).toBe('image/*');

    const head = await raw(port, 'HEAD', '/x/icon/42');
    expect(head.status).toBe(200);
    expect(head.body.length).toBe(0);

    // Not a route prefix: Vite's, never the asset server's (its bundle stays unreachable this way).
    const n = asset.seen.length;
    const page = await raw(port, 'GET', '/');
    expect(page.status).toBe(200);
    expect(page.body.toString()).not.toContain(TOKEN);
    expect((await raw(port, 'GET', '/x/other')).body.equals(PNG)).toBe(false);
    expect((await raw(port, 'GET', '/index.html')).body.toString()).not.toContain(TOKEN);
    expect(asset.seen.length).toBe(n);

    // Refused before reaching the asset server.
    expect((await raw(port, 'POST', '/x/icon/42')).status).toBe(405);
    expect((await raw(port, 'GET', '/x/icon/%2e%2e/%2e%2e/index.html')).status).toBe(400);
    expect((await raw(port, 'GET', '/x/icon/a%2f..%2fb')).status).toBe(400);
    expect((await raw(port, 'GET', '/x/icon/42', { 'Sec-Fetch-Site': 'cross-site' })).status).toBe(403);
    expect((await raw(port, 'GET', '/x/icon/42', { Origin: 'http://evil.example' })).status).toBe(403);
    expect((await raw(port, 'GET', '/x/icon/42', { Host: 'evil.example' })).status).toBe(403);
    expect(asset.seen.length).toBe(n);

    // The asset server going away is a 502, not a hang.
    for (const s of servers.splice(0)) await new Promise((r) => s.close(r));
    expect((await raw(port, 'GET', '/x/icon/42')).status).toBe(502);

    for (const s of spies) s.mockRestore();
    const out = lines.join('\n');
    expect(out).toContain('plugin routes /x/icon/');
    expect(out).toContain(`/${TOKEN.slice(0, 4)}…/`);
    expect(out).not.toContain(TOKEN);
  }, 60_000);
});
