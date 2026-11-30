// The project's own Vite run in-process (src/dev/vite.ts) with the long-poll HMR plugin, and the dev port hold
// (src/dev/port.ts), against the real Vite in cli/node_modules (linked into a temp web/ as the project's own).
import { createServer, type Server } from 'node:net';
import { mkdirSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { request as httpRequest } from 'node:http';
import { POLL_PATH, SEND_PATH } from '../src/dev/hmrPoll';
import { holdPort, releasePort } from '../src/dev/port';
import { resolveProjectVite, startVite, type RunningVite } from '../src/dev/vite';
import { createLogger } from '../src/lib/log';
import { CLI_DIR, cleanupAll, ephemeralPort, tempDir, writeTree } from './testkit';

const running: RunningVite[] = [];
const held: Server[] = [];
afterEach(async () => {
  for (const v of running.splice(0)) await v.close();
  for (const s of held.splice(0)) await releasePort(s);
  cleanupAll();
});

const quiet = createLogger({ write: () => true }, { write: () => true }, { NO_COLOR: '1' });

/** A web/ app with the author's own vite.config (a plugin of theirs, a port of their own) and the CLI's Vite as its own. */
export function webApp(viteConfig?: string): string {
  const web = join(tempDir('takx-cli-web-'), 'web');
  writeTree(web, {
    'package.json': '{"name":"w","private":true,"type":"module"}',
    'index.html': '<!doctype html><html><head><title>t</title></head><body><h1 id="h">one</h1><script type="module" src="./src/main.js"></script></body></html>',
    'src/main.js': "document.getElementById('h').textContent = 'one';\nimport.meta.hot?.accept();\n",
    'vite.config.mjs':
      viteConfig ??
      `export default {
  base: './',
  plugins: [{ name: 'authors-own', transformIndexHtml: () => [{ tag: 'meta', attrs: { name: 'author-plugin' }, injectTo: 'head' }] }],
  server: { host: '127.0.0.1', port: 1, strictPort: true },
};
`,
  });
  mkdirSync(join(web, 'node_modules'));
  symlinkSync(join(CLI_DIR, 'node_modules', 'vite'), join(web, 'node_modules', 'vite'));
  return web;
}

async function get(url: string): Promise<{ status: number; body: string }> {
  const r = await fetch(url, { cache: 'no-store' });
  return { status: r.status, body: await r.text() };
}

describe('dev: the project\'s Vite with the HMR plugin', () => {
  it("loads web/'s own Vite and config, adds the shim, and binds the dev port (overriding the config's)", async () => {
    const web = webApp();
    expect(resolveProjectVite(web).version).toMatch(/^6\./);
    const port = await ephemeralPort();
    const hold = await holdPort(port);
    const vite = await startVite({ webDir: web, port, held: hold, log: quiet });
    running.push(vite);
    expect(vite.url).toBe(`http://127.0.0.1:${port}/`);
    expect(hold.listening).toBe(false); // released for Vite
    const page = await get(vite.url);
    expect(page.status).toBe(200);
    expect(page.body).toMatch(/<head>\s*<script>\(\(\) => \{\s*const Native = window\.WebSocket;/); // first in <head>
    expect(page.body).toContain('name="author-plugin"'); // the author's config applies
    expect(page.body).toContain('/@vite/client');
    const first = JSON.parse((await get(`${vite.url}${POLL_PATH.slice(1)}?since=-1`)).body);
    expect(first.messages).toEqual([{ id: 0, payload: { type: 'connected' } }]);
  });

  it('DNS rebinding: a foreign Host gets 403 from the HMR channel as from Vite itself; the error overlay payload stays unread', async () => {
    const web = webApp();
    const port = await ephemeralPort();
    const vite = await startVite({ webDir: web, port, held: await holdPort(port), log: quiet });
    running.push(vite);
    const raw = (path: string, host: string, method = 'GET') =>
      new Promise<{ status: number; body: string }>((resolve, reject) => {
        const req = httpRequest({ host: '127.0.0.1', port, path, method, headers: { Host: host } }, (res) => {
          let b = '';
          res.setEncoding('utf-8').on('data', (d: string) => (b += d));
          res.on('end', () => resolve({ status: res.statusCode!, body: b }));
        });
        req.on('error', reject);
        req.end(method === 'POST' ? '{"type":"x"}' : undefined);
      });
    const { boot } = JSON.parse((await raw(`${POLL_PATH}?since=-1`, `127.0.0.1:${port}`)).body);
    vite.server.ws.send({ type: 'error', err: { message: 'x', stack: 'SECRET-SOURCE-LINE', plugin: '', id: '', frame: '', loc: undefined } } as never);
    const evil = `evil.example:${port}`;
    expect((await raw('/', evil)).status).toBe(403); // Vite's own host check
    for (const [path, method] of [[`${POLL_PATH}?since=-1`], [`${POLL_PATH}?since=0&boot=${boot}`], [`${POLL_PATH}?ping=1`], [SEND_PATH, 'POST']] as const) {
      const r = await raw(path, evil, method);
      expect(r.status, path).toBe(403);
      expect(r.body).not.toContain('SECRET');
    }
    const ok = await raw(`${POLL_PATH}?since=0&boot=${boot}`, `localhost:${port}`);
    expect(ok.status).toBe(200);
    expect(ok.body).toContain('SECRET-SOURCE-LINE'); // the page itself still gets it
  });

  it('an edit reaches a held poll as an update', async () => {
    const web = webApp();
    const port = await ephemeralPort();
    const vite = await startVite({ webDir: web, port, held: await holdPort(port), log: quiet });
    running.push(vite);
    await get(vite.url); // the page
    await get(`${vite.url}src/main.js`); // in the module graph now
    const { boot } = JSON.parse((await get(`${vite.url}${POLL_PATH.slice(1)}?since=-1`)).body);
    const poll = get(`${vite.url}${POLL_PATH.slice(1)}?since=0&boot=${boot}`);
    await new Promise((r) => setTimeout(r, 200));
    writeFileSync(join(web, 'src/main.js'), "document.getElementById('h').textContent = 'two';\nimport.meta.hot?.accept();\n");
    const r = JSON.parse((await poll).body);
    expect(r.messages[0].payload).toMatchObject({ type: 'update', updates: [expect.objectContaining({ path: '/src/main.js', type: 'js-update' })] });
  }, 20_000);

  it('close() frees the port (nothing is killed by port)', async () => {
    const web = webApp();
    const port = await ephemeralPort();
    const vite = await startVite({ webDir: web, port, held: await holdPort(port), log: quiet });
    await vite.close();
    const again = await holdPort(port);
    held.push(again);
    expect(again.listening).toBe(true);
  });

  it('two plugins, two ports, at once', async () => {
    const [a, b] = [webApp(), webApp()];
    const [pa, pb] = [await ephemeralPort(), await ephemeralPort()];
    const va = await startVite({ webDir: a, port: pa, held: await holdPort(pa), log: quiet });
    running.push(va);
    const vb = await startVite({ webDir: b, port: pb, held: await holdPort(pb), log: quiet });
    running.push(vb);
    expect((await get(va.url)).status).toBe(200);
    expect((await get(vb.url)).status).toBe(200);
  });

  it('no Vite in web/: says to install the web dependencies', () => {
    const web = join(tempDir(), 'web');
    writeTree(web, { 'package.json': '{}' });
    expect(() => resolveProjectVite(web)).toThrow(/Vite isn't installed/);
  });
});

describe('dev: the port', () => {
  async function taken(): Promise<{ port: number; server: Server }> {
    const server = createServer();
    const port = await new Promise<number>((r) => server.listen(0, '127.0.0.1', () => r((server.address() as { port: number }).port)));
    held.push(server);
    return { port, server };
  }

  it('a taken port fails at once, naming the port and the setting to change', async () => {
    const { port } = await taken();
    const t0 = Date.now();
    await expect(holdPort(port)).rejects.toThrow(`Dev port ${port} on 127.0.0.1 is already in use (devPort in takx-reactive.json)`);
    await expect(holdPort(port, true)).rejects.toThrow('(from --port)');
    expect(Date.now() - t0).toBeLessThan(1000);
    try {
      await holdPort(port);
    } catch (e) {
      expect((e as { hint: string }).hint).toMatch(/change devPort in takx-reactive\.json, or pass --port <n>/);
    }
  });

  it('Vite with strictPort fails on a taken port rather than moving to another', async () => {
    const { port } = await taken();
    const web = webApp();
    await expect(startVite({ webDir: web, port, log: quiet })).rejects.toThrow(`Dev port ${port}`);
  });

  it('the hold keeps others off the port until Vite takes it', async () => {
    const port = await ephemeralPort();
    const hold = await holdPort(port);
    held.push(hold);
    await expect(holdPort(port)).rejects.toThrow(/already in use/);
    await releasePort(hold);
    await vi.waitFor(async () => {
      const again = await holdPort(port);
      held.push(again);
    });
  });

  it('a client connecting to the held port (a panel pinging after a restart, #77) is refused and never delays the release', async () => {
    const port = await ephemeralPort();
    const hold = await holdPort(port);
    held.push(hold);
    const { connect } = await import('node:net');
    const ended = await new Promise<string>((resolve) => {
      const c = connect(port, '127.0.0.1');
      c.on('error', () => resolve('error'));
      c.on('close', () => resolve('closed'));
    });
    expect(['error', 'closed']).toContain(ended);
    // A client that keeps its socket open as long as it can (no FIN from its side).
    const lingering = connect({ port, host: '127.0.0.1', allowHalfOpen: true });
    lingering.on('error', () => {});
    await new Promise((r) => setTimeout(r, 50));
    const t0 = Date.now();
    await releasePort(hold);
    expect(Date.now() - t0).toBeLessThan(500);
    lingering.destroy();
  });
});
