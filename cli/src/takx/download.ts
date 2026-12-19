import { createHash } from 'node:crypto';
import { createReadStream, createWriteStream, rmSync } from 'node:fs';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { Transform } from 'node:stream';
import { fileURLToPath } from 'node:url';
import { CliError } from '../lib/errors';

/**
 * Fetching the JavaFX host from Maven Central for `install-runtime` (#182, #307). The repository is
 * `https://repo1.maven.org/maven2` unless `TAKX_REACTIVE_CENTRAL_URL` names another one (tests serve a fake one, as
 * `CENTRAL_REPO_URL` does for scripts/publish-maven.sh). Allowed: `https:`, `file:`, and `http:` on a loopback host
 * only, so a `.sha256` is never fetched in the clear from another machine.
 */

export const DEFAULT_CENTRAL_URL = 'https://repo1.maven.org/maven2';
export const CENTRAL_URL_ENV = 'TAKX_REACTIVE_CENTRAL_URL';
/** Seconds the jar download may take (default 600). */
export const DOWNLOAD_TIMEOUT_ENV = 'TAKX_REACTIVE_DOWNLOAD_TIMEOUT';
const DEFAULT_DOWNLOAD_TIMEOUT_MS = 600_000;
const SMALL_TIMEOUT_MS = 60_000;
/** Far above the host's size (OpenJFX for Linux and Windows is ~80 MB); a guard against an endless body. */
export const MAX_JAR_BYTES = 512 * 1024 * 1024;
const MAX_SUM_BYTES = 4096;

/** `dev.atakreactive:takx-javafx`, the JavaFX host (#301). */
export const HOST_ARTIFACT_PATH = 'dev/atakreactive/takx-javafx';

export interface CentralRepo {
  url: string;
  /** True when TAKX_REACTIVE_CENTRAL_URL replaced the default. */
  overridden: boolean;
}

export function centralRepo(env: NodeJS.ProcessEnv = process.env): CentralRepo {
  const raw = env[CENTRAL_URL_ENV]?.trim();
  const url = (raw || DEFAULT_CENTRAL_URL).replace(/\/+$/, '');
  let u: URL;
  try {
    u = new URL(url);
  } catch {
    throw new CliError(`${CENTRAL_URL_ENV} is "${raw}", which isn't a URL.`);
  }
  const loopback = ['127.0.0.1', 'localhost', '[::1]'].includes(u.hostname);
  if (!(u.protocol === 'https:' || u.protocol === 'file:' || (u.protocol === 'http:' && loopback))) {
    throw new CliError(`${CENTRAL_URL_ENV} must be an https:// or file:// URL (http:// only on a loopback address), got "${url}".`);
  }
  return { url, overridden: Boolean(raw) };
}

/** `<repo>/dev/atakreactive/takx-javafx/<v>/takx-javafx-<v>.jar` */
export function hostJarUrl(repo: string, version: string): string {
  return `${repo}/${HOST_ARTIFACT_PATH}/${version}/takx-javafx-${version}.jar`;
}

export class NotFoundError extends Error {}

function timeoutFrom(env: NodeJS.ProcessEnv): number {
  const v = Number(env[DOWNLOAD_TIMEOUT_ENV]);
  return env[DOWNLOAD_TIMEOUT_ENV] && Number.isFinite(v) && v > 0 ? v * 1000 : DEFAULT_DOWNLOAD_TIMEOUT_MS;
}

/** A readable stream of `url`'s body. Throws NotFoundError for a 404 (or a missing file). */
async function open(url: string, timeoutMs: number): Promise<{ body: Readable; signal?: AbortSignal }> {
  if (url.startsWith('file:')) {
    const path = fileURLToPath(url);
    const s = createReadStream(path);
    await new Promise<void>((resolve, reject) => {
      s.once('open', () => resolve());
      s.once('error', (e: NodeJS.ErrnoException) => reject(e.code === 'ENOENT' ? new NotFoundError(url) : e));
    });
    return { body: s };
  }
  const signal = AbortSignal.timeout(timeoutMs);
  let res: Response;
  try {
    res = await fetch(url, { signal, redirect: 'follow' });
  } catch (e) {
    const why = (e as Error).name === 'TimeoutError' ? `no answer within ${Math.round(timeoutMs / 1000)} s` : ((e as Error & { cause?: Error }).cause?.message ?? (e as Error).message);
    throw new CliError(`Couldn't download ${url}: ${why}.`);
  }
  if (res.status === 404) throw new NotFoundError(url);
  if (!res.ok || !res.body) throw new CliError(`Couldn't download ${url}: HTTP ${res.status}.`);
  return { body: Readable.fromWeb(res.body as import('node:stream/web').ReadableStream), signal };
}

/** A small text file (a `.sha256`), or null when the server has none (404). */
export async function fetchSmallText(url: string): Promise<string | null> {
  let body: Readable;
  try {
    ({ body } = await open(url, SMALL_TIMEOUT_MS));
  } catch (e) {
    if (e instanceof NotFoundError) return null;
    throw e;
  }
  const chunks: Buffer[] = [];
  let n = 0;
  try {
    for await (const c of body) {
      n += (c as Buffer).length;
      if (n > MAX_SUM_BYTES) throw new CliError(`${url} is larger than a checksum file (over ${MAX_SUM_BYTES} bytes).`);
      chunks.push(c as Buffer);
    }
  } catch (e) {
    if (e instanceof CliError) throw e;
    throw new CliError(`Couldn't download ${url}: ${(e as Error).message}.`);
  } finally {
    body.destroy();
  }
  return Buffer.concat(chunks).toString('utf-8');
}

/** The hex digest at the start of a checksum file (`<hex>` or `<hex>  <file>`), lowercased; null if there is none. */
export function parseSha256File(text: string): string | null {
  const m = /^\s*([0-9a-fA-F]{64})(?:\s|$)/.exec(text);
  return m ? m[1]!.toLowerCase() : null;
}

export interface Downloaded {
  file: string;
  sha256: string;
  size: number;
}

/**
 * Download `url` to `dest`, hashing it on the way. A failure removes `dest`. Throws NotFoundError for a 404.
 * The caller verifies the digest before using the file.
 */
export async function download(url: string, dest: string, env: NodeJS.ProcessEnv = process.env): Promise<Downloaded> {
  const timeoutMs = timeoutFrom(env);
  const { body } = await open(url, timeoutMs);
  const hash = createHash('sha256');
  let size = 0;
  const meter = new Transform({
    transform(chunk: Buffer, _enc, cb) {
      size += chunk.length;
      if (size > MAX_JAR_BYTES) return cb(new CliError(`${url} is larger than ${MAX_JAR_BYTES / 1024 / 1024} MiB; that isn't the JavaFX host.`));
      hash.update(chunk);
      cb(null, chunk);
    },
  });
  try {
    await pipeline(body, meter, createWriteStream(dest, { mode: 0o644 }));
  } catch (e) {
    rmSync(dest, { force: true });
    if (e instanceof CliError) throw e;
    const err = e as Error;
    const why = err.name === 'TimeoutError' || err.name === 'AbortError' ? `not finished within ${Math.round(timeoutMs / 1000)} s` : err.message;
    throw new CliError(`Couldn't download ${url}: ${why}.`);
  }
  return { file: dest, sha256: hash.digest('hex'), size };
}
