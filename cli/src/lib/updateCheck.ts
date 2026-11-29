import { PACKAGE_NAME } from './version';

/**
 * The stale-`npx` warning (rixau/atak-reactive PR #1): `npx` reuses a cached copy of the
 * CLI, so without this an author can scaffold with an old template and never know.
 * Best-effort and bounded: see docs/decisions/70-cli-conventions.md.
 */

export const NO_UPDATE_CHECK_ENV = 'TAKX_REACTIVE_NO_UPDATE_CHECK';
export const UPDATE_CHECK_TIMEOUT_MS = 1500;
export const DEFAULT_REGISTRY = 'https://registry.npmjs.org/';

const VERSION = /^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;

/**
 * Compare two semver versions numerically (0.1.13 > 0.1.2). A release beats its own
 * prereleases (0.2.0 > 0.2.0-rc.1). Returns null when either isn't a version.
 */
export function compareVersions(a: string, b: string): number | null {
  const ma = VERSION.exec(a.trim());
  const mb = VERSION.exec(b.trim());
  if (!ma || !mb) return null;
  for (let i = 1; i <= 3; i++) {
    const d = Number(ma[i]) - Number(mb[i]);
    if (d !== 0) return Math.sign(d);
  }
  const pa = ma[4];
  const pb = mb[4];
  if (pa === pb) return 0;
  if (pa === undefined) return 1;
  if (pb === undefined) return -1;
  const ia = pa.split('.');
  const ib = pb.split('.');
  for (let i = 0; i < Math.max(ia.length, ib.length); i++) {
    const x = ia[i];
    const y = ib[i];
    if (x === undefined) return -1;
    if (y === undefined) return 1;
    const nx = /^\d+$/.test(x);
    const ny = /^\d+$/.test(y);
    if (nx && ny) {
      const d = Number(x) - Number(y);
      if (d !== 0) return Math.sign(d);
    } else if (nx !== ny) {
      return nx ? -1 : 1;
    } else if (x !== y) {
      return x < y ? -1 : 1;
    }
  }
  return 0;
}

/** True when `candidate` is a strictly newer version than `current`. */
export function isNewerVersion(candidate: string, current: string): boolean {
  return (compareVersions(candidate, current) ?? 0) > 0;
}

export type FetchLike = (url: string, init: { signal: AbortSignal; headers: Record<string, string> }) => Promise<{
  ok: boolean;
  json(): Promise<unknown>;
}>;

export interface UpdateCheckOptions {
  current: string;
  env?: NodeJS.ProcessEnv;
  timeoutMs?: number;
  fetch?: FetchLike;
}

/** The `latest` dist-tag URL, on the registry npm itself is configured with (as `npx` sets it). */
export function latestUrl(env: NodeJS.ProcessEnv): string {
  let registry = env.npm_config_registry || env.NPM_CONFIG_REGISTRY || DEFAULT_REGISTRY;
  if (!registry.endsWith('/')) registry += '/';
  return `${registry}${PACKAGE_NAME.replace('/', '%2f')}/latest`;
}

/**
 * The newest published version when it is newer than `current`, else null. Any
 * failure (offline, DNS, timeout, 404 before the first publish, bad JSON) is null.
 * Skipped entirely when `TAKX_REACTIVE_NO_UPDATE_CHECK` is set (non-empty, not "0").
 */
export async function checkForUpdate(opts: UpdateCheckOptions): Promise<string | null> {
  const env = opts.env ?? process.env;
  const off = env[NO_UPDATE_CHECK_ENV];
  if (off !== undefined && off !== '' && off !== '0') return null;
  const doFetch = opts.fetch ?? (globalThis.fetch as unknown as FetchLike | undefined);
  if (!doFetch) return null;

  const ctrl = new AbortController();
  let timer: NodeJS.Timeout | undefined;
  const timeout = new Promise<null>((resolve) => {
    timer = setTimeout(() => {
      ctrl.abort();
      resolve(null);
    }, opts.timeoutMs ?? UPDATE_CHECK_TIMEOUT_MS);
  });
  const lookup = (async () => {
    try {
      const res = await doFetch(latestUrl(env), { signal: ctrl.signal, headers: { accept: 'application/json' } });
      if (!res.ok) return null;
      const body = (await res.json()) as { version?: unknown } | null;
      const latest = typeof body?.version === 'string' ? body.version : null;
      return latest && isNewerVersion(latest, opts.current) ? latest : null;
    } catch {
      return null;
    }
  })();
  try {
    // The race bounds the whole lookup, body included, even if a fetch ignores the signal.
    return await Promise.race([lookup, timeout]);
  } finally {
    clearTimeout(timer);
  }
}

/** The two warning lines printed under the banner. */
export function updateWarning(latest: string, current: string, command: string | undefined): string[] {
  return [
    `Newer version available: ${latest} (running ${current})`,
    `  npx ${PACKAGE_NAME}@latest ${command ?? '<command>'}`,
  ];
}
