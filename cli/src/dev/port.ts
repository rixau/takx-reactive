import { createServer, type Server } from 'node:net';
import { CliError } from '../lib/errors';

/**
 * The plugin's dev port (rixau/atak-reactive PR #4): taken from `devPort` in
 * takx-reactive.json, `--port` for one run. `dev` binds it on 127.0.0.1 before anything
 * slow (a build, a TAKX restart) and holds it until Vite binds it, so a taken port fails
 * in about a second and nothing else can take it in between. Vite then runs with
 * `strictPort`. Nothing is ever killed to free a port.
 */

export const DEV_HOST = '127.0.0.1';

/** The URL TAKX's panel loads in dev (the runtime accepts only loopback http with a port). */
export function devUrl(port: number): string {
  return `http://${DEV_HOST}:${port}/`;
}

/** Why a port is taken, with what to do. Names the port and the setting. */
export function portTakenError(port: number, code: string, fromFlag: boolean): CliError {
  const what = code === 'EADDRINUSE' ? 'already in use' : `not available (${code})`;
  return new CliError(
    `Dev port ${port} on ${DEV_HOST} is ${what}${fromFlag ? ' (from --port)' : ' (devPort in takx-reactive.json)'}. Nothing was built or changed.`,
    1,
    `Another dev server may be running there (another plugin in dev, or a Vite left behind): find it with "ss -ltnp | grep :${port}". ` +
      `Or give this plugin another port: change devPort in takx-reactive.json, or pass --port <n> for one run.`,
  );
}

/** Bind `port` on 127.0.0.1 and keep it bound. Throws {@link portTakenError} at once if it can't. */
export function holdPort(port: number, fromFlag = false): Promise<Server> {
  return new Promise((resolve, reject) => {
    // Nothing is served while the port is held: refuse every connection at once. A client that stayed connected
    // (a TAKX panel pinging its dev server after a restart, #77) would otherwise keep the hold's close() waiting
    // forever, and Vite would never start.
    const server = createServer((socket) => socket.destroy());
    server.once('error', (e: NodeJS.ErrnoException) => reject(portTakenError(port, e.code ?? 'error', fromFlag)));
    // exclusive: a cluster worker must not share it; the hold is ours alone.
    server.listen({ port, host: DEV_HOST, exclusive: true }, () => {
      server.unref();
      resolve(server);
    });
  });
}

/** Let go of a held port (right before Vite binds it). Safe to call twice. */
export function releasePort(held: Server | null | undefined): Promise<void> {
  return new Promise((resolve) => {
    if (!held || !held.listening) return resolve();
    held.close(() => resolve());
  });
}
