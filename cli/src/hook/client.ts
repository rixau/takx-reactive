import { readFileSync, statSync } from 'node:fs';
import { connect } from 'node:net';
import { join } from 'node:path';

/**
 * Client of the runtime's panel test hook (#150; `PanelTestHook` in the dev runtime). The hook is a Unix socket in a
 * private directory (mode 700) with `hook.json` next to it: `{version, pid, runtime, build, socket, token,
 * startedAt}`. One JSON request per line, one JSON answer per line; every request carries the token.
 * `scripts/takx-session.sh` sets `TAKX_REACTIVE_TEST_HOOK` to the directory for its TAKX, `--cmd` and `--hand-over`.
 */
export const HOOK_ENV = 'TAKX_REACTIVE_TEST_HOOK';
export const STATE_FILE = 'hook.json';
/** The runtime caps a request's timeout at this (`PanelTestHook.MAX_TIMEOUT_MS`). */
export const MAX_REQUEST_TIMEOUT_MS = 120_000;
/** How long the client waits for an answer beyond the request's own timeout before giving up on the socket. */
const ANSWER_GRACE_MS = 5_000;

export interface HookEndpoint {
  dir: string;
  socket: string;
  token: string;
  pid: number;
  runtime: string;
}

export interface HookAnswer {
  id?: string | number;
  ok: boolean;
  value?: unknown;
  error?: string;
  message?: string;
}

/** A failure on the client's side: no hook, an unsafe directory, a socket that doesn't answer. */
export class HookUnreachable extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'HookUnreachable';
  }
}

/** The directory must be the current user's and closed to others, as the runtime requires (POSIX only). */
export function checkPrivateDir(dir: string): void {
  if (process.platform === 'win32') throw new HookUnreachable('the panel test hook is POSIX-only (Linux)');
  const st = statSync(dir);
  if (!st.isDirectory()) throw new HookUnreachable(`${dir} is not a directory`);
  if (typeof process.getuid === 'function' && st.uid !== process.getuid()) {
    throw new HookUnreachable(`${dir} is not yours (uid ${st.uid})`);
  }
  if ((st.mode & 0o077) !== 0) throw new HookUnreachable(`${dir} is open to others (mode ${(st.mode & 0o777).toString(8)}); expected 700`);
}

/** The endpoint in `dir`, or null if there is none yet (no `hook.json`, or its TAKX has exited). */
export function readEndpoint(dir: string): HookEndpoint | null {
  let text: string;
  try {
    checkPrivateDir(dir);
    text = readFileSync(join(dir, STATE_FILE), 'utf-8');
  } catch (e) {
    if (e instanceof HookUnreachable) throw e;
    return null;
  }
  let s: Record<string, unknown>;
  try {
    s = JSON.parse(text);
  } catch {
    return null;
  }
  if (typeof s.socket !== 'string' || typeof s.token !== 'string' || typeof s.pid !== 'number') return null;
  if (!alive(s.pid)) return null;
  return { dir, socket: s.socket, token: s.token, pid: s.pid, runtime: String(s.runtime ?? '') };
}

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return (e as NodeJS.ErrnoException).code === 'EPERM';
  }
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

/**
 * Waits until the hook in `dir` exists and answers `ping` (TAKX may still be starting), at most until `deadline`
 * (epoch ms).
 */
export async function findHook(dir: string, deadline: number): Promise<HookEndpoint> {
  let last = `no ${STATE_FILE} in ${dir} yet (is TAKX running the dev runtime, takx-runtime-dev?)`;
  for (;;) {
    const ep = readEndpoint(dir);
    if (ep) {
      try {
        const a = await request(ep, { op: 'ping' }, Math.max(1000, Math.min(5000, deadline - Date.now())));
        if (a.ok) return ep;
        last = `${a.error}: ${a.message}`;
      } catch (e) {
        last = (e as Error).message;
      }
    }
    if (Date.now() >= deadline) throw new HookUnreachable(`no panel test hook answered in ${dir}: ${last}`);
    await sleep(Math.min(250, Math.max(1, deadline - Date.now())));
  }
}

/** Sends one request (the token is added) and resolves with the answer. Rejects with HookUnreachable on a socket error. */
export function request(ep: HookEndpoint, req: Record<string, unknown>, timeoutMs: number): Promise<HookAnswer> {
  const t = Math.max(1, Math.min(Math.floor(timeoutMs), MAX_REQUEST_TIMEOUT_MS));
  return new Promise((resolve, reject) => {
    const sock = connect(ep.socket);
    let buf = '';
    let done = false;
    const finish = (err: Error | null, a?: HookAnswer) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      sock.destroy();
      if (err) reject(err);
      else resolve(a!);
    };
    const timer = setTimeout(
      () => finish(new HookUnreachable(`the hook did not answer within ${t + ANSWER_GRACE_MS} ms`)),
      t + ANSWER_GRACE_MS,
    );
    sock.setEncoding('utf-8');
    sock.on('connect', () => sock.write(`${JSON.stringify({ ...req, token: ep.token, timeoutMs: t })}\n`));
    sock.on('data', (d: string) => {
      buf += d;
      const nl = buf.indexOf('\n');
      if (nl < 0) return;
      try {
        finish(null, JSON.parse(buf.slice(0, nl)) as HookAnswer);
      } catch (e) {
        finish(new HookUnreachable(`the hook's answer is not JSON: ${(e as Error).message}`));
      }
    });
    sock.on('error', (e) => finish(new HookUnreachable(`cannot reach the hook at ${ep.socket}: ${e.message}`)));
    sock.on('close', () => finish(new HookUnreachable('the hook closed the connection without an answer')));
  });
}

/** `plugin` or `plugin/panel`. */
export function parseTarget(target: string): { plugin: string; panel?: string } {
  const i = target.indexOf('/');
  const plugin = i < 0 ? target : target.slice(0, i);
  const panel = i < 0 ? undefined : target.slice(i + 1);
  if (!/^[a-z0-9._-]{1,64}$/.test(plugin) || (panel !== undefined && !/^[a-z0-9._-]{1,64}$/.test(panel))) {
    throw new Error(`"${target}" is not <plugin>[/<panel>] (each [a-z0-9._-]{1,64})`);
  }
  return panel === undefined ? { plugin } : { plugin, panel };
}
