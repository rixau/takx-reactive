import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import type { Server } from 'node:net';
import type { InlineConfig, ViteDevServer } from 'vite';
import { CliError } from '../lib/errors';
import { type Logger } from '../lib/log';
import { VITE_CONFIGS } from '../preflight/project';
import { hmrOverHttp, type HmrPollOptions } from './hmrPoll';
import { takxRoutes } from './routeProxy';
import { DEV_HOST, devUrl, portTakenError, releasePort } from './port';

/**
 * Running the project's own Vite (#76): `dev` loads
 * `vite` from `web/node_modules` and starts it in-process through Vite's JS API,
 * `createServer({ configFile: web/vite.config.ts, plugins: [hmrOverHttp()] })`. So the
 * author's config (React plugin, aliases) applies unchanged, the CLI adds the long-poll HMR
 * plugin itself, and the CLI ships no Vite. Ctrl-C closes the server object: nothing is ever
 * killed by port.
 */

/** Oldest Vite whose dev server API (`server.ws.send`, `transformIndexHtml` tags) the HMR plugin was checked against. */
export const MIN_VITE_MAJOR = 5;

export interface ProjectVite {
  version: string;
  /** Vite's ESM entry. */
  entry: string;
}

/** Find `vite` as `web/` resolves it. Throws with what to run when it isn't installed. */
export function resolveProjectVite(webDir: string): ProjectVite {
  const pkgJson = join(webDir, 'package.json');
  if (!existsSync(pkgJson)) {
    throw new CliError(`No ${pkgJson}: this project has no web/ app.`, 1, 'Restore web/ from a fresh "takx-reactive init".');
  }
  let vitePkgPath: string;
  try {
    vitePkgPath = createRequire(pkgJson).resolve('vite/package.json');
  } catch {
    throw new CliError(`Vite isn't installed in ${webDir}.`, 1, 'Install the web dependencies: cd web && npm install');
  }
  const pkg = JSON.parse(readFileSync(vitePkgPath, 'utf-8')) as { version?: string; exports?: unknown };
  const version = pkg.version ?? '0.0.0';
  const major = Number(version.split('.')[0]);
  if (!(major >= MIN_VITE_MAJOR)) {
    throw new CliError(`web/ has Vite ${version}; takx-reactive dev needs Vite ${MIN_VITE_MAJOR} or newer.`, 1, 'Upgrade it: cd web && npm install -D vite@6');
  }
  const dot = (pkg.exports as Record<string, unknown> | undefined)?.['.'];
  const pick = (v: unknown): string | undefined => {
    if (typeof v === 'string') return v;
    if (v && typeof v === 'object') {
      const o = v as Record<string, unknown>;
      return pick(o.import) ?? pick(o['module-sync']) ?? pick(o.default);
    }
    return undefined;
  };
  const rel = pick(dot) ?? 'dist/node/index.js';
  return { version, entry: join(dirname(vitePkgPath), rel) };
}

/** Vite's ESM entry, as a real dynamic import (the CJS bundle keeps a non-literal `import()` as is). */
const importEsm = (url: string): Promise<unknown> => import(/* @vite-ignore */ url);

export interface StartViteOptions {
  webDir: string;
  port: number;
  /** The hold on the port (`holdPort`), released right before Vite binds it. */
  held?: Server | null;
  fromFlag?: boolean;
  log: Logger;
  hmr?: HmrPollOptions;
  /** The plugin id: forwards the plugin's routes (#227) to its asset server in TAKX (#230). */
  pluginId?: string;
}

export interface RunningVite {
  server: ViteDevServer;
  url: string;
  version: string;
  close(): Promise<void>;
}

/** Start the project's Vite on 127.0.0.1:<port> with strictPort and the long-poll HMR plugin. */
export async function startVite(o: StartViteOptions): Promise<RunningVite> {
  const v = resolveProjectVite(o.webDir);
  const vite = (await importEsm(pathToFileURL(v.entry).href)) as typeof import('vite');
  const configFile = VITE_CONFIGS.map((n) => join(o.webDir, n)).find((p) => existsSync(p));
  const config: InlineConfig = {
    root: o.webDir,
    configFile: configFile ?? false,
    mode: 'development',
    plugins: [hmrOverHttp(o.hmr), ...(o.pluginId ? [takxRoutes({ pluginId: o.pluginId })] : [])],
    server: {
      host: DEV_HOST,
      port: o.port,
      // Fail on a taken port rather than move to one TAKX doesn't know about.
      strictPort: true,
    },
    clearScreen: false,
  };
  let server: ViteDevServer;
  // Vite exits the process itself on SIGTERM and at the end of stdin (its CLI's behaviour). dev owns the process:
  // it closes Vite on Ctrl-C/SIGTERM/SIGHUP, leaves TAKX running and says how to restore the runtime, and a
  // hand-over session runs it with stdin at /dev/null. So the listeners Vite adds are taken off again.
  const sigterm = new Set(process.listeners('SIGTERM'));
  const stdinEnd = new Set(process.stdin.listeners('end'));
  try {
    server = await vite.createServer(config);
  } catch (e) {
    await releasePort(o.held);
    throw new CliError(`Vite couldn't load ${configFile ?? 'its config'}: ${(e as Error).message}`);
  } finally {
    for (const l of process.listeners('SIGTERM')) if (!sigterm.has(l)) process.off('SIGTERM', l);
    for (const l of process.stdin.listeners('end')) if (!stdinEnd.has(l)) process.stdin.off('end', l as () => void);
  }
  // Held until here, so nothing else could take it during the build and the TAKX restart.
  await releasePort(o.held);
  try {
    await server.listen(o.port, true);
  } catch (e) {
    await server.close().catch(() => {});
    const code = (e as NodeJS.ErrnoException).code;
    if (code === 'EADDRINUSE' || /port \d+ is (?:already )?in use/i.test((e as Error).message)) throw portTakenError(o.port, 'EADDRINUSE', o.fromFlag ?? false);
    throw new CliError(`Vite failed to start: ${(e as Error).message}`);
  }
  o.log.done(`Vite ${v.version} serving ${o.webDir} at ${devUrl(o.port)} (hot reload over long-polling)`);
  let closed: Promise<void> | null = null;
  return {
    server,
    url: devUrl(o.port),
    version: v.version,
    close: () => (closed ??= server.close()),
  };
}
