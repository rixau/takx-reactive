import { existsSync, readFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { join } from 'node:path';

/** `key=value` / `key: value` lines of a `.properties` file (no escapes or continuations: enough for gradle.properties). */
export function readProperties(path: string): Record<string, string> | null {
  let text: string;
  try {
    text = readFileSync(path, 'utf-8');
  } catch {
    return null;
  }
  const out: Record<string, string> = {};
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith('#') || line.startsWith('!')) continue;
    const m = /^([^=:\s]+)\s*[=:]\s*(.*)$/.exec(line);
    if (m) out[m[1]!] = m[2]!.trim();
  }
  return out;
}

export const VITE_CONFIGS = ['vite.config.ts', 'vite.config.mts', 'vite.config.js', 'vite.config.mjs', 'vite.config.cts', 'vite.config.cjs'];

/** Drop `/* … *\/` blocks and `//` line comments (not `://` in URLs). Rough, but enough to ignore a commented-out `base`. */
function stripComments(src: string): string {
  return src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:\\'"`])\/\/.*$/gm, '$1');
}

export type ViteBase =
  | { kind: 'relative'; value: string; from: string }
  | { kind: 'absolute'; value: string; from: string }
  | { kind: 'unresolved'; expr: string; from: string }
  | { kind: 'default'; from: string }
  | { kind: 'no-config' };

const isRelative = (v: string) => v === '' || v === './' || v === '.';

/**
 * What `base` the web build uses: a literal `base:` in `web/vite.config.*`, else a
 * `--base` in `web/package.json`'s build script, else Vite's default `'/'`.
 */
export function resolveViteBase(webDir: string): ViteBase {
  const config = VITE_CONFIGS.map((n) => join(webDir, n)).find((p) => existsSync(p));
  if (!config) return { kind: 'no-config' };
  const src = stripComments(readFileSync(config, 'utf-8'));
  const literals = [...src.matchAll(/\bbase\s*:\s*(['"`])([^'"`$]*)\1/g)].map((m) => m[2]!);
  if (literals.length > 0) {
    const bad = literals.find((v) => !isRelative(v));
    return bad !== undefined ? { kind: 'absolute', value: bad, from: config } : { kind: 'relative', value: literals[0]!, from: config };
  }
  const expr = /\bbase\s*:\s*([^,\n}]+)/.exec(src);
  if (expr) return { kind: 'unresolved', expr: expr[1]!.trim(), from: config };

  const pkgPath = join(webDir, 'package.json');
  try {
    const pkg = JSON.parse(readFileSync(pkgPath, 'utf-8')) as { scripts?: Record<string, string> };
    const m = /--base[= ](['"]?)([^\s'"]*)\1/.exec(pkg.scripts?.build ?? '');
    if (m) return isRelative(m[2]!) ? { kind: 'relative', value: m[2]!, from: pkgPath } : { kind: 'absolute', value: m[2]!, from: pkgPath };
  } catch {
    /* no package.json or not JSON: Vite's default applies */
  }
  return { kind: 'default', from: config };
}

/** `src`/`href` attributes in built HTML that start with `/` (403 behind the session token: 7-session-token-and-port.md). */
export function rootAbsoluteUrls(html: string): string[] {
  return [...html.matchAll(/\b(?:src|href)\s*=\s*(["']?)(\/[^"'\s>]*)\1/gi)].map((m) => m[2]!);
}

/** Whether `port` can be bound on 127.0.0.1 (where Vite listens). Binds and closes at once. */
export function portFree(port: number): Promise<{ free: true } | { free: false; code: string }> {
  return new Promise((resolve) => {
    const server = createServer();
    server.once('error', (e: NodeJS.ErrnoException) => resolve({ free: false, code: e.code ?? 'error' }));
    server.listen(port, '127.0.0.1', () => server.close(() => resolve({ free: true })));
  });
}
