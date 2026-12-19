import { lstatSync, readdirSync, readFileSync } from 'node:fs';
import { connect } from 'node:net';
import { dirname, isAbsolute, join, resolve } from 'node:path';

/**
 * Client of the runtime's panel test hook (#150; `PanelTestHook` in the dev runtime). The hook is a Unix socket in a
 * private directory (mode 700) with `hook.json` next to it: `{version, pid, runtime, build, socket, token,
 * startedAt}`. One JSON request per line, one JSON answer per line; every request carries the token.
 * When `<dir>/hook.sock` would be over a Unix socket's path limit, the runtime puts the socket in a short private
 * directory of its own and `socket` names it (#172); that directory is checked as `<dir>` is before the token is sent.
 * A hook that could not open writes `{version, pid, runtime, build, error, startedAt}` instead, and the client reports
 * the error at once.
 * `scripts/takx-session.sh` sets `TAKX_REACTIVE_TEST_HOOK` to the directory for its TAKX, `--cmd` and `--hand-over`.
 *
 * Several hooks (#306): each plugin bundles its own runtime copy (#304), and each dev copy opens its own hook in
 * `<dir>/plugins/<pluginId>/` (`hook.json` then also has `plugin`). The client finds every hook under `<dir>` (and one
 * in `<dir>` itself, from a runtime before #306) and routes a request for a plugin to the hook that has it:
 * {@link findHookFor}.
 */
export const HOOK_ENV = 'TAKX_REACTIVE_TEST_HOOK';
export const STATE_FILE = 'hook.json';
/** The subdirectory with one directory per plugin's hook (#306; `PanelTestHook.PLUGINS`). */
export const PLUGINS_DIR = 'plugins';
const PLUGIN_ID = /^[a-z0-9._-]{1,64}$/;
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
  /**
   * The plugin the hook is named for (#306): from `hook.json`, or the name of its directory under `plugins/`.
   * Undefined for a hook in the session directory itself (a runtime before #306, which serves every plugin).
   */
  plugin?: string;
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

/** A hook that could not open: its `hook.json` says why (#172). */
export class HookFailed extends HookUnreachable {
  constructor(message: string) {
    super(message);
    this.name = 'HookFailed';
  }
}

/** The hooks answered, but none can take the request: `no-panel` (no hook has the plugin) or `ambiguous-hook` (#306). */
export class HookRouting extends Error {
  constructor(
    readonly code: 'no-panel' | 'ambiguous-hook',
    message: string,
  ) {
    super(message);
    this.name = 'HookRouting';
  }
}

/**
 * The directory must be the current user's and closed to others, and not a symlink, as the runtime requires (POSIX
 * only).
 */
export function checkPrivateDir(dir: string): void {
  if (process.platform === 'win32') throw new HookUnreachable('the panel test hook is POSIX-only (Linux)');
  const st = lstatSync(dir);
  if (!st.isDirectory()) throw new HookUnreachable(`${dir} is not a directory (symlinks are refused)`);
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
  if (typeof s.pid !== 'number' || !alive(s.pid)) return null;
  if (typeof s.error === 'string') throw new HookFailed(`the panel test hook in ${dir} did not open: ${s.error}`);
  if (typeof s.socket !== 'string' || typeof s.token !== 'string') return null;
  if (!isAbsolute(s.socket)) throw new HookUnreachable(`${join(dir, STATE_FILE)} names a socket that is not an absolute path: ${s.socket}`);
  // A socket outside the hook's directory (#172): its directory must be as private, or another user could put their
  // own socket there and be sent the token.
  const sockDir = dirname(s.socket);
  if (resolve(sockDir) !== resolve(dir)) {
    try {
      checkPrivateDir(sockDir);
    } catch (e) {
      if (e instanceof HookUnreachable) throw e;
      return null; // gone: its TAKX is exiting
    }
  }
  const ep: HookEndpoint = { dir, socket: s.socket, token: s.token, pid: s.pid, runtime: String(s.runtime ?? '') };
  if (typeof s.plugin === 'string') ep.plugin = s.plugin;
  return ep;
}

/** What {@link scanHooks} found: live hooks, and hooks whose `hook.json` says they could not open. */
export interface HookScan {
  live: HookEndpoint[];
  failed: { dir: string; plugin?: string; error: string }[];
}

/**
 * Every hook under the session directory `base` (#306): one in `base` itself (a runtime before #306, or `--hook`
 * naming one plugin's directory), then `base/plugins/<id>/` for each plugin, by name. `base` and `base/plugins` must be
 * private as a hook's directory must; either missing is no hook yet. Throws HookUnreachable for a directory that isn't
 * private.
 */
export function scanHooks(base: string): HookScan {
  const scan: HookScan = { live: [], failed: [] };
  const one = (dir: string, plugin?: string) => {
    try {
      const ep = readEndpoint(dir);
      if (ep) scan.live.push(ep.plugin === undefined && plugin !== undefined ? { ...ep, plugin } : ep);
    } catch (e) {
      if (!(e instanceof HookFailed)) throw e;
      scan.failed.push(plugin === undefined ? { dir, error: e.message } : { dir, plugin, error: e.message });
    }
  };
  if (!exists(base)) return scan;
  one(base);
  const pd = join(base, PLUGINS_DIR);
  if (!exists(pd)) return scan;
  checkPrivateDir(pd);
  let names: string[];
  try {
    names = readdirSync(pd).sort();
  } catch {
    return scan;
  }
  for (const n of names) if (PLUGIN_ID.test(n) && n !== '.' && n !== '..') one(join(pd, n), n);
  return scan;
}

function exists(p: string): boolean {
  try {
    lstatSync(p);
    return true;
  } catch {
    return false;
  }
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

/** A hook that answered `ping`, with the answer's value. */
export interface LiveHook {
  ep: HookEndpoint;
  ping: Record<string, unknown>;
}

const NO_HOOK_YET = (base: string) => `no ${STATE_FILE} in ${base} or its ${PLUGINS_DIR}/ yet (is TAKX running a dev runtime, takx-runtime-dev?)`;

/** Pings every live hook under `base` once; `why` gets the last reason one didn't answer. */
async function answering(base: string, deadline: number, why: { last: string }): Promise<{ live: LiveHook[]; scan: HookScan }> {
  const scan = scanHooks(base);
  const live: LiveHook[] = [];
  for (const ep of scan.live) {
    try {
      const a = await request(ep, { op: 'ping' }, Math.max(1000, Math.min(5000, deadline - Date.now())));
      if (a.ok) live.push({ ep, ping: (a.value ?? {}) as Record<string, unknown> });
      else why.last = `${a.error}: ${a.message}`;
    } catch (e) {
      why.last = (e as Error).message;
    }
  }
  return { live, scan };
}

/**
 * Waits until at least one hook under `base` answers `ping` (TAKX may still be starting), at most until `deadline`
 * (epoch ms), and returns every hook that answers then. Throws HookUnreachable at the deadline, or at once when the
 * only hooks there could not open (their reason).
 */
export async function findHooks(base: string, deadline: number): Promise<LiveHook[]> {
  const why = { last: NO_HOOK_YET(base) };
  for (;;) {
    const { live, scan } = await answering(base, deadline, why);
    if (live.length > 0) return live;
    if (scan.failed.length > 0 && scan.live.length === 0) throw new HookFailed(scan.failed.map((f) => f.error).join('; '));
    if (Date.now() >= deadline) throw new HookUnreachable(`no panel test hook answered in ${base}: ${why.last}`);
    await sleep(Math.min(250, Math.max(1, deadline - Date.now())));
  }
}

/** One hook under `base` (the first that answers): for requests any hook can serve, such as `dialogs` and `answer`. */
export async function findHook(base: string, deadline: number): Promise<HookEndpoint> {
  return (await findHooks(base, deadline))[0]!.ep;
}

/**
 * The hook that has `plugin`'s panels (#306), waiting for it until `deadline` (its runtime copy opens its hook with
 * the plugin's first panel). In order: the hook named for the plugin (`plugins/<plugin>/`); else the one hook whose
 * copy has a panel of the plugin (`ping`'s `plugins`; two is `ambiguous-hook`); else, when every hook is a runtime
 * before #306 (no plugin of its own) and there is one, that hook. At the deadline: HookUnreachable if no hook
 * answered, else `no-panel`. A plugin's hook that could not open is reported at once.
 */
export async function findHookFor(base: string, plugin: string, deadline: number): Promise<HookEndpoint> {
  const why = { last: NO_HOOK_YET(base) };
  for (;;) {
    const { live, scan } = await answering(base, deadline, why);
    // The plugin's own hook, or a shared one from a runtime before #306 (it serves every plugin), could not open.
    const failed = scan.failed.find((f) => f.plugin === plugin) ?? (live.length === 0 ? scan.failed.find((f) => f.plugin === undefined) : undefined);
    if (failed) throw new HookFailed(failed.error);
    const named = live.filter((h) => h.ep.plugin === plugin);
    if (named.length === 1) return named[0]!.ep;
    const having = named.length > 1 ? named : live.filter((h) => Array.isArray(h.ping.plugins) && (h.ping.plugins as unknown[]).includes(plugin));
    if (having.length === 1) return having[0]!.ep;
    if (having.length > 1) {
      throw new HookRouting(
        'ambiguous-hook',
        `${having.length} hooks have panels of ${plugin} (${having.map((h) => h.ep.dir).join(', ')}); pass --hook with the one to use`,
      );
    }
    const shared = live.filter((h) => h.ep.plugin === undefined);
    if (shared.length === 1 && shared.length === live.length) return shared[0]!.ep;
    if (Date.now() >= deadline) {
      if (live.length === 0) {
        if (scan.failed.length > 0 && scan.live.length === 0) throw new HookFailed(scan.failed.map((f) => f.error).join('; '));
        throw new HookUnreachable(`no panel test hook answered in ${base}: ${why.last}`);
      }
      throw new HookRouting(
        'no-panel',
        `no panel test hook in ${base} has a panel of ${plugin} (hooks of: ${live.map((h) => h.ep.plugin ?? '(shared runtime)').join(', ')})`,
      );
    }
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
