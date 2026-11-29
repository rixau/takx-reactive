// Reads the TAKX spec (repo-root spec/) for spec.test.ts and specFixtures.test.ts: the contract entries, the golden
// fixtures and the bridge JSON encoder rule (BHV-TX-03). docs/decisions/43-takx-spec.md.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export const sdkDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
export const repoDir = path.resolve(sdkDir, '..');
export const specDir = path.join(repoDir, 'spec');

/** A fixture value that crosses the wire as JSON text: `{ "json": <value>, "schema": "<TS type>" }`. */
export interface JsonWire {
  json: unknown;
  schema: string;
}

/** A wire argument or result: an exact string/number/boolean, or JSON text. */
export type Wire = string | number | boolean | JsonWire;

export function isJsonWire(w: unknown): w is JsonWire {
  return typeof w === 'object' && w !== null && 'json' in w;
}

export interface SdkStep {
  call: string;
  args: unknown[];
  as?: string;
}

export interface MethodCase {
  name: string;
  given?: string;
  args: Wire[];
  returns?: Wire;
  match?: 'prefix';
  sdk?: SdkStep & {
    steps?: SdkStep[];
    result?: unknown;
    partial?: boolean;
    throws?: { name: string } & Record<string, unknown>;
  };
}

export interface MethodFixture {
  method: string;
  contract: string;
  cases: MethodCase[];
}

export interface EventCase {
  name: string;
  given?: string;
  payload: unknown;
  /**
   * How the test listens: `on`, `subscribeHostEvent` (with `topic`), or through a store: `mapItemStore` (seeded from
   * `getMapItemsSnapshot` = `seed`) or `cotStore`, whose items after the event must equal `expect` (by uid).
   */
  sdk: { listen: 'on' | 'subscribeHostEvent' | 'mapItemStore' | 'cotStore'; topic?: string; seed?: unknown[]; expect?: unknown[] };
}

export interface EventFixture {
  event: string;
  contract: string;
  schema: string;
  cases: EventCase[];
}

export interface TypeFixture {
  type: string;
  cases: { name: string; given?: string; value: unknown }[];
}

export function readJson<T>(file: string): T {
  return JSON.parse(fs.readFileSync(file, 'utf8')) as T;
}

export function listJson(dir: string): string[] {
  return fs
    .readdirSync(path.join(specDir, dir))
    .filter((f) => f.endsWith('.json'))
    .sort();
}

export function methodFixtures(): MethodFixture[] {
  return listJson('fixtures/methods').map((f) => readJson<MethodFixture>(path.join(specDir, 'fixtures/methods', f)));
}

export function eventFixtures(): EventFixture[] {
  return listJson('fixtures/events').map((f) => readJson<EventFixture>(path.join(specDir, 'fixtures/events', f)));
}

export function typeFixtures(): TypeFixture[] {
  return listJson('fixtures/types').map((f) => readJson<TypeFixture>(path.join(specDir, 'fixtures/types', f)));
}

/**
 * The bridge's JSON encoder, as BHV-TX-03 specifies it (spec/behavior/takx.md): the escapes of the runtime's
 * `Js.string`, so JSON text is safe to splice into a script. A reference for the fixtures, not SDK code.
 */
export function encodeJson(value: unknown): string {
  if (value === null) return 'null';
  if (typeof value === 'boolean') return String(value);
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) throw new Error(`non-finite number ${value} can't be encoded (BHV-TX-02)`);
    return JSON.stringify(value);
  }
  if (typeof value === 'string') return encodeString(value);
  if (Array.isArray(value)) return `[${value.map(encodeJson).join(',')}]`;
  if (typeof value === 'object') {
    return `{${Object.entries(value as Record<string, unknown>)
      .map(([k, v]) => `${encodeString(k)}:${encodeJson(v)}`)
      .join(',')}}`;
  }
  throw new Error(`can't encode ${typeof value}`);
}

function encodeString(s: string): string {
  let out = '"';
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    const ch = s[i]!;
    if (ch === '"') out += '\\"';
    else if (ch === '\\') out += '\\\\';
    else if (ch === '\n') out += '\\n';
    else if (ch === '\r') out += '\\r';
    else if (ch === '\t') out += '\\t';
    else if (c < 0x20 || c === 0x2028 || c === 0x2029 || ch === '<' || ch === '>') {
      out += `\\u${c.toString(16).padStart(4, '0')}`;
    } else out += ch;
  }
  return `${out}"`;
}

/** The exact wire text for a fixture value. */
export function toWire(w: Wire): string | number | boolean {
  return isJsonWire(w) ? encodeJson(w.json) : w;
}
