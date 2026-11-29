import { isAbsolute, resolve } from 'node:path';
import { UsageError } from './errors';

/**
 * A small typed flag parser. Each command declares the flags it accepts; anything else
 * is a {@link UsageError}, which the dispatcher prints with the command's usage.
 *
 * - `boolean`: `--yes`. `--yes=false` is refused (just leave it out).
 * - `string`:  `--name foo` or `--name=foo`.
 * - `port`:    an integer 1024–65535.
 * - `path`:    a string resolved against the working directory.
 *
 * `--` ends flag parsing; everything after it is positional.
 */
export type FlagType = 'boolean' | 'string' | 'port' | 'path';

export interface FlagDef {
  type: FlagType;
  /** One-letter alias, without the dash (`y` for `-y`). */
  short?: string;
  /** Placeholder shown in usage, e.g. `<n>`. */
  value?: string;
  description: string;
}

export type FlagSpec = Record<string, FlagDef>;

type ValueOf<T extends FlagType> = T extends 'boolean' ? boolean : T extends 'port' ? number : string;

/** Parsed flags: booleans are always present (false when absent); others are optional. */
export type FlagValues<S extends FlagSpec> = {
  [K in keyof S as S[K]['type'] extends 'boolean' ? K : never]: boolean;
} & {
  [K in keyof S as S[K]['type'] extends 'boolean' ? never : K]?: ValueOf<S[K]['type']>;
};

export interface ParsedArgs<S extends FlagSpec> {
  flags: FlagValues<S>;
  positionals: string[];
}

/** The shared flags. Commands pick the ones they accept, e.g. `{ ...pick('port', 'takx') }`. */
export const COMMON_FLAGS = {
  port: { type: 'port', value: '<n>', description: 'Dev server port (1024-65535)' },
  takx: { type: 'path', value: '<path>', description: 'TAKX install (default: $TAKX_HOME, then /opt/TAKX)' },
  yes: { type: 'boolean', short: 'y', description: "Don't ask for confirmation" },
  'dry-run': { type: 'boolean', description: 'Print what would happen, change nothing' },
} as const satisfies FlagSpec;

export type CommonFlag = keyof typeof COMMON_FLAGS;

/** Pick shared flags by name, keeping their exact types. */
export function pick<K extends CommonFlag>(...names: K[]): Pick<typeof COMMON_FLAGS, K> {
  const out = {} as Pick<typeof COMMON_FLAGS, K>;
  for (const n of names) out[n] = COMMON_FLAGS[n];
  return out;
}

export function parsePort(raw: string | undefined, flag = '--port'): number {
  const n = Number(raw);
  if (!raw || !/^\d+$/.test(raw) || !Number.isInteger(n) || n < 1024 || n > 65535) {
    throw new UsageError(`Invalid ${flag} "${raw ?? ''}": expected an integer 1024-65535.`);
  }
  return n;
}

export function parseArgs<S extends FlagSpec>(
  argv: readonly string[],
  spec: S,
  opts: { cwd?: string; maxPositionals?: number } = {},
): ParsedArgs<S> {
  const cwd = opts.cwd ?? process.cwd();
  const byShort = new Map<string, string>();
  for (const [name, def] of Object.entries(spec)) if (def.short) byShort.set(def.short, name);

  const flags: Record<string, unknown> = {};
  for (const [name, def] of Object.entries(spec)) if (def.type === 'boolean') flags[name] = false;
  const positionals: string[] = [];
  const seen = new Set<string>();

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]!;
    if (arg === '--') {
      positionals.push(...argv.slice(i + 1));
      break;
    }
    let name: string | undefined;
    let inline: string | undefined;
    let shown: string;
    if (arg.startsWith('--')) {
      const eq = arg.indexOf('=');
      name = eq < 0 ? arg.slice(2) : arg.slice(2, eq);
      inline = eq < 0 ? undefined : arg.slice(eq + 1);
      shown = `--${name}`;
      if (!Object.hasOwn(spec, name)) throw new UsageError(`Unknown option ${shown}.`);
    } else if (arg.startsWith('-') && arg.length > 1) {
      shown = arg;
      name = arg.length === 2 ? byShort.get(arg[1]!) : undefined;
      if (!name) throw new UsageError(`Unknown option ${arg}.`);
    } else {
      positionals.push(arg);
      continue;
    }

    const def = spec[name]!;
    if (seen.has(name)) throw new UsageError(`${shown} given more than once.`);
    seen.add(name);
    if (def.type === 'boolean') {
      if (inline !== undefined) throw new UsageError(`${shown} doesn't take a value.`);
      flags[name] = true;
      continue;
    }
    let raw = inline;
    if (raw === undefined) {
      const next = argv[i + 1];
      if (next === undefined || (next.startsWith('-') && next !== '-')) {
        throw new UsageError(`${shown} needs a value${def.value ? ` ${def.value}` : ''}.`);
      }
      raw = next;
      i++;
    }
    if (def.type === 'port') flags[name] = parsePort(raw, shown);
    else if (def.type === 'path') {
      if (raw === '') throw new UsageError(`${shown} needs a non-empty path.`);
      flags[name] = isAbsolute(raw) ? raw : resolve(cwd, raw);
    } else flags[name] = raw;
  }

  if (opts.maxPositionals !== undefined && positionals.length > opts.maxPositionals) {
    const extra = positionals.slice(opts.maxPositionals);
    throw new UsageError(`Unexpected argument${extra.length > 1 ? 's' : ''}: ${extra.join(' ')}.`);
  }
  return { flags: flags as FlagValues<S>, positionals };
}

/** Usage lines for a flag spec, aligned: `  --port <n>   Dev server port`. */
export function formatFlags(spec: FlagSpec): string[] {
  const rows = Object.entries(spec).map(([name, def]) => [
    `${def.short ? `-${def.short}, ` : '    '}--${name}${def.value ? ` ${def.value}` : ''}`,
    def.description,
  ]);
  const width = Math.max(0, ...rows.map(([l]) => l!.length));
  return rows.map(([l, d]) => `  ${l!.padEnd(width)}  ${d}`);
}
