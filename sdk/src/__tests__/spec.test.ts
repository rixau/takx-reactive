// Coverage check for the TAKX spec (spec/, docs/decisions/43-takx-spec.md): every NativeBridge method and every
// AtakEventMap event (plus the host event channel) has exactly one contract entry whose signature matches
// sdk/src/types/bridge.ts, a TAKX API mapping, behaviour clauses that exist, and a golden fixture; every
// atak-reactive clause is accounted for; and every fixture value type-checks against the SDK's own types.
import fs from 'node:fs';
import path from 'node:path';
import ts from 'typescript';
import { describe, expect, it } from 'vitest';
import { HOST_EVENT_CHANNEL } from '../bridge/hostEventRules';
import {
  type EventFixture,
  type MethodFixture,
  type TypeFixture,
  encodeJson,
  eventFixtures,
  isJsonWire,
  listJson,
  methodFixtures,
  readJson,
  sdkDir,
  specDir,
  typeFixtures,
} from './specFiles';

// ---------- the SDK's declared surface ----------

function sourceFile(rel: string): ts.SourceFile {
  const file = path.join(sdkDir, rel);
  return ts.createSourceFile(file, fs.readFileSync(file, 'utf8'), ts.ScriptTarget.ES2020, true);
}

/** NativeBridge's methods: name -> { signature, interface }. */
function bridgeMethods(): Map<string, { signature: string; iface: string }> {
  const sf = sourceFile('src/types/bridge.ts');
  const ifaces = new Map<string, ts.InterfaceDeclaration>();
  sf.forEachChild((n) => {
    if (ts.isInterfaceDeclaration(n)) ifaces.set(n.name.text, n);
  });
  const native = ifaces.get('NativeBridge');
  if (!native) throw new Error('NativeBridge not found in bridge.ts');
  const parts: [string, ts.InterfaceDeclaration][] = [['NativeBridge', native]];
  for (const h of native.heritageClauses ?? []) {
    for (const t of h.types) {
      const name = t.expression.getText(sf);
      const decl = ifaces.get(name);
      if (!decl) throw new Error(`NativeBridge extends ${name}, which isn't declared in bridge.ts`);
      parts.push([name, decl]);
    }
  }
  const out = new Map<string, { signature: string; iface: string }>();
  for (const [iface, decl] of parts) {
    for (const m of decl.members) {
      if (!ts.isMethodSignature(m) && !ts.isPropertySignature(m)) continue;
      const name = m.name.getText(sf);
      if (!ts.isMethodSignature(m)) throw new Error(`${iface}.${name} is a property; bridge members are methods`);
      const params = m.parameters.map((p) => `${p.name.getText(sf)}: ${p.type?.getText(sf) ?? 'any'}`).join(', ');
      out.set(name, { signature: `${name}(${params}): ${m.type?.getText(sf) ?? 'any'}`, iface });
    }
  }
  return out;
}

/** AtakEventMap's keys, plus the host event bus channel. */
function eventNames(): string[] {
  const sf = sourceFile('src/types/events.ts');
  let names: string[] | undefined;
  sf.forEachChild((n) => {
    if (ts.isTypeAliasDeclaration(n) && n.name.text === 'AtakEventMap' && ts.isTypeLiteralNode(n.type)) {
      names = n.type.members.map((m) => m.name!.getText(sf));
    }
  });
  if (!names) throw new Error('AtakEventMap not found in events.ts');
  return [...names, HOST_EVENT_CHANNEL];
}

// ---------- the spec ----------

interface Param {
  name: string;
  schema?: string;
}

interface Entry {
  id: string;
  section: string;
  file: string;
  fields: Map<string, string>;
  params: Param[];
}

/**
 * The contract files are YAML in a fixed layout (spec/README.md): top-level keys at column 0, entries as
 * `  - id: XX-name`, entry fields as `    key: value` on one line. Read that layout without a YAML dependency.
 */
function contract(): { entries: Entry[]; files: Map<string, Map<string, string>>; text: string } {
  const entries: Entry[] = [];
  const files = new Map<string, Map<string, string>>();
  let text = '';
  for (const file of fs.readdirSync(path.join(specDir, 'contract')).filter((f) => f.endsWith('.yaml')).sort()) {
    const src = fs.readFileSync(path.join(specDir, 'contract', file), 'utf8');
    text += src;
    const top = new Map<string, string>();
    files.set(file, top);
    let section = '';
    let current: Entry | undefined;
    for (const line of src.split('\n')) {
      const topKey = /^([a-z_]+):\s*(.*)$/.exec(line);
      if (topKey) {
        section = topKey[1]!;
        top.set(section, topKey[2]!.replace(/^"|"$/g, ''));
        current = undefined;
        continue;
      }
      const id = /^ {2}- id: (\S+)\s*$/.exec(line);
      if (id) {
        current = { id: id[1]!, section, file, fields: new Map(), params: [] };
        entries.push(current);
        continue;
      }
      const param = /^ {6}- \{ name: (\w+),(.*)\}\s*$/.exec(line);
      if (param && current) {
        const schema = /\bschema: ("[^"]*"|[^,}\s]+)/.exec(param[2]!)?.[1]?.replace(/^"|"$/g, '');
        current.params.push({ name: param[1]!, ...(schema ? { schema } : {}) });
        continue;
      }
      const field = /^ {4}([a-z_]+):\s*(.*)$/.exec(line);
      if (field && current) current.fields.set(field[1]!, field[2]!.replace(/^"|"$/g, ''));
    }
  }
  return { entries, files, text };
}

function behaviourText(): string {
  return fs
    .readdirSync(path.join(specDir, 'behavior'))
    .filter((f) => f.endsWith('.md'))
    .sort()
    .map((f) => fs.readFileSync(path.join(specDir, 'behavior', f), 'utf8'))
    .join('\n');
}

function listOf(v: string | undefined): string[] {
  const m = /^\[(.*)\]$/.exec(v ?? '');
  return m ? m[1]!.split(',').map((s) => s.trim()).filter(Boolean) : [];
}

const methods = bridgeMethods();
const events = eventNames();
const spec = contract();
const behaviour = behaviourText();
const clauseHeaders = [...behaviour.matchAll(/^### (BHV-[A-Z]{2}-\d{2}) — /gm)].map((m) => m[1]!);
const clauseRows = [...behaviour.matchAll(/^\| (BHV-[A-Z]{2}-\d{2}) \|/gm)].map((m) => m[1]!);

describe('spec coverage of the 0.1.0 bridge', () => {
  it('reads a plausible surface (guards the parsers)', () => {
    expect(methods.size).toBeGreaterThanOrEqual(40);
    expect(methods.get('panTo')?.signature).toBe('panTo(lat: number, lng: number, zoom: number): void');
    expect(events).toContain('mapItemsChanged');
    expect(events).toContain('__takxHostEvent');
    expect(spec.entries.length).toBeGreaterThan(50);
  });

  it('every NativeBridge method has exactly one contract entry, with the same signature', () => {
    const problems: string[] = [];
    const jm = spec.entries.filter((e) => e.id.startsWith('JM-'));
    for (const [name, { signature, iface }] of methods) {
      const found = jm.filter((e) => e.id === `JM-${name}`);
      if (found.length !== 1) {
        problems.push(`JM-${name}: ${found.length} contract entries (want 1)`);
        continue;
      }
      const e = found[0]!;
      if (e.section !== 'methods') problems.push(`JM-${name} (${e.file}) is under ${e.section}:, not methods:`);
      if (e.fields.get('signature') !== signature) {
        problems.push(`JM-${name} (${e.file}): signature "${e.fields.get('signature')}" != bridge.ts "${signature}"`);
      }
      const fileIface = spec.files.get(e.file)?.get('interface');
      if (fileIface !== iface) problems.push(`JM-${name} is in ${e.file} (interface ${fileIface}); bridge.ts has it in ${iface}`);
    }
    for (const e of jm) {
      if (!methods.has(e.id.slice(3))) problems.push(`${e.id} (${e.file}) is not a NativeBridge method`);
    }
    expect(problems).toEqual([]);
  });

  it('every AtakEventMap event and the host event channel has exactly one contract entry', () => {
    const problems: string[] = [];
    const ev = spec.entries.filter((e) => e.id.startsWith('EV-'));
    for (const name of events) {
      const found = ev.filter((e) => e.id === `EV-${name}`);
      if (found.length !== 1) problems.push(`EV-${name}: ${found.length} contract entries (want 1)`);
      else if (found[0]!.section !== 'events') problems.push(`EV-${name} is under ${found[0]!.section}:, not events:`);
    }
    for (const e of ev) if (!events.includes(e.id.slice(3))) problems.push(`${e.id} (${e.file}) is not an event in events.ts`);
    expect(problems).toEqual([]);
  });

  it('every method and event entry names its TAKX API, its clauses and its fixture', () => {
    const problems: string[] = [];
    for (const e of spec.entries.filter((x) => x.id.startsWith('JM-') || x.id.startsWith('EV-'))) {
      const name = e.id.slice(3);
      if (!e.fields.get('takx_api')) problems.push(`${e.id}: no takx_api`);
      if (listOf(e.fields.get('behaviors')).length === 0) problems.push(`${e.id}: no behaviors`);
      const want = `${e.id.startsWith('JM-') ? 'methods' : 'events'}/${name}.json`;
      if (e.fields.get('fixture') !== want) problems.push(`${e.id}: fixture "${e.fields.get('fixture')}" (want ${want})`);
    }
    expect(problems).toEqual([]);
  });

  it('every clause the contract or a clause refers to exists, once', () => {
    const dupes = clauseHeaders.filter((c, i) => clauseHeaders.indexOf(c) !== i);
    expect(dupes).toEqual([]);
    const defined = new Set(clauseHeaders);
    const referenced = new Set([...`${spec.text}\n${behaviour}`.matchAll(/\bBHV-(?:TX|HE|HO|MI|GE|CO|HI)-\d{2}\b/g)].map((m) => m[0]));
    const rows = new Set(clauseRows);
    const missing = [...referenced].filter((c) => !defined.has(c) && !rows.has(c)).sort();
    expect(missing).toEqual([]);
    // A contract entry may only cite clauses that are in 0.1.0 (headers), not ones listed as out of scope.
    const cited = new Set(spec.entries.flatMap((e) => listOf(e.fields.get('behaviors'))));
    expect([...cited].filter((c) => !defined.has(c)).sort()).toEqual([]);
  });

  it("every JM/EV/TY id a clause refers to is defined in the contract", () => {
    const defined = new Set(spec.entries.map((e) => e.id));
    const referenced = new Set([...behaviour.matchAll(/\b(?:JM|EV|TY)-[A-Za-z_]+\b/g)].map((m) => m[0]));
    expect([...referenced].filter((id) => !defined.has(id)).sort()).toEqual([]);
  });

  it("accounts for every atak-reactive clause (BHV-HO/MI/GE/CO/HI), exactly once", () => {
    // Clause counts in atak-reactive's spec at 3fb707b (its README's size table). Tooling (BHV-TO-01..84) is
    // Phase 4 as a whole (spec/README.md).
    const atak: Record<string, number> = { HO: 50, MI: 41, GE: 44, CO: 31, HI: 43 };
    const seen = [...clauseHeaders, ...clauseRows];
    const problems: string[] = [];
    for (const [prefix, n] of Object.entries(atak)) {
      for (let i = 1; i <= n; i++) {
        const id = `BHV-${prefix}-${String(i).padStart(2, '0')}`;
        const count = seen.filter((c) => c === id).length;
        if (count !== 1) problems.push(`${id}: accounted for ${count} times (want 1, as a clause or a "Not in 0.1.0" row)`);
      }
      const extra = seen.filter((c) => c.startsWith(`BHV-${prefix}-`) && Number(c.slice(-2)) > n);
      for (const c of extra) problems.push(`${c}: atak-reactive has no such clause`);
    }
    expect(problems).toEqual([]);
  });

  it('has exactly one golden fixture per method and per event, and every type fixture belongs to a TY entry', () => {
    expect(listJson('fixtures/methods')).toEqual([...methods.keys()].map((m) => `${m}.json`).sort());
    expect(listJson('fixtures/events')).toEqual(events.map((e) => `${e}.json`).sort());
    const tyFixtures = spec.entries.filter((e) => e.id.startsWith('TY-') && e.fields.has('fixture')).map((e) => e.fields.get('fixture'));
    expect(listJson('fixtures/types').map((f) => `types/${f}`)).toEqual([...new Set(tyFixtures)].sort());
  });

  it('each fixture names its method or event, and has at least one case decoded through the SDK', () => {
    const problems: string[] = [];
    for (const f of methodFixtures()) {
      if (f.contract !== `JM-${f.method}`) problems.push(`${f.method}.json: contract ${f.contract}`);
      if (!f.cases.some((c) => c.sdk)) problems.push(`${f.method}.json: no case with an sdk step`);
      const isVoid = methods.get(f.method)?.signature.endsWith('): void');
      for (const c of f.cases) {
        if (isVoid && 'returns' in c) problems.push(`${f.method}.json "${c.name}": a void method has no returns`);
        if (!isVoid && !('returns' in c)) problems.push(`${f.method}.json "${c.name}": no returns`);
        for (const w of [...c.args, c.returns]) {
          if (isJsonWire(w) && !w.schema) problems.push(`${f.method}.json "${c.name}": a json value without a schema`);
        }
      }
    }
    for (const f of eventFixtures()) {
      if (f.contract !== `EV-${f.event}`) problems.push(`${f.event}.json: contract ${f.contract}`);
      if (f.cases.length === 0) problems.push(`${f.event}.json: no cases`);
    }
    expect(problems).toEqual([]);
  });

  it('pins the ownership rules (BHV-TX-11): reserved meta keys refused by every setter, no takeover through sendCot', () => {
    const fx = new Map(methodFixtures().map((f) => [f.method, f]));
    for (const setter of ['setItemMeta', 'setItemMetaDouble', 'setItemMetaBool']) {
      const refused = fx.get(setter)!.cases.filter((c) => String(c.args[1]).startsWith('takx-reactive.') && c.returns === 'false');
      expect(refused.map((c) => c.args[1]), setter).toEqual(expect.arrayContaining(['takx-reactive.owner']));
      expect(refused.some((c) => c.sdk), `${setter}: a reserved-key case decoded through the SDK`).toBe(true);
      expect(fx.get(setter)!.cases.filter((c) => String(c.args[1]).startsWith('takx-reactive.') && c.returns !== 'false'), setter).toEqual([]);
    }
    const takeover = fx.get('sendCot')!.cases.filter((c) => String(c.returns).startsWith('uid not owned: '));
    expect(takeover.length).toBeGreaterThanOrEqual(2);
    const removeFx = fx.get('removeMarker')!.cases.find((c) => c.args[0] === 'rally-1' && c.returns === 'false');
    expect(removeFx, 'removeMarker refuses the item a takeover send targeted').toBeDefined();

    // #54: another plugin creates the uid first, while this plugin's internal send for it is unapplied. The round-2
    // clause stamped the sender's tag on the item "as soon as it appears", which made these 'true'/'false' the
    // other way round.
    const raceAdd = fx.get('addMarker')!.cases.find((c) => c.returns === 'rally-2' && /sent CoT for/.test(c.name));
    expect(raceAdd?.sdk, 'addMarker keeps a uid another plugin just sent CoT for').toBeDefined();
    const raceRemove = fx.get('removeMarker')!.cases.find((c) => c.args[0] === 'rally-2');
    expect(raceRemove?.returns, "the sender can't remove an item another plugin created first").toBe('false');
    expect(raceRemove?.sdk?.result).toBe(false);
    const raceSend = fx.get('sendCot')!.cases.find((c) => c.returns === 'uid not owned: rally-2');
    expect(raceSend, "the sender's next internal send for that uid is refused").toBeDefined();
    const tx11 = (fs.readFileSync(path.join(specDir, 'behavior/takx.md'), 'utf8').split('### BHV-TX-11')[1] ?? '').split('\n### ')[0];
    expect(tx11).toMatch(/stamps only the object its own call created/);
    expect(tx11).toMatch(/a stamp never overwrites a tag/);
    expect(tx11).toMatch(/Creates never adopt/);
    expect(tx11).toMatch(/A refused create releases its uid/);
    expect(tx11).toMatch(/no uid-based or time-bound\s+fallback/);
    expect(tx11).toMatch(/initializer/);
    expect(tx11).not.toMatch(/as soon as it appears|keep the uid pending/);

    // PR #56 review round 1: a create refused on the EDT releases its uid, so later calls answer from the map.
    const refusedRemove = fx.get('removeMarker')!.cases.find((c) => c.args[0] === 'rally-3');
    expect(refusedRemove?.returns, 'removeMarker after a refused create').toBe('false');
    const refusedList = fx.get('getPluginMarkers')!.cases.find((c) => /refused/.test(c.name));
    expect(refusedList?.returns, 'getPluginMarkers after a refused create').toBe('[]');
  });

  it('encoding.json matches the BHV-TX-03 encoder and round-trips', () => {
    const enc = readJson<{ cases: { name: string; value: string; json: string }[] }>(path.join(specDir, 'fixtures/encoding.json'));
    expect(enc.cases.length).toBeGreaterThan(5);
    for (const c of enc.cases) {
      expect(encodeJson(c.value), c.name).toBe(c.json);
      expect(JSON.parse(c.json), c.name).toBe(c.value);
      expect(c.json, c.name).not.toMatch(/[\u2028\u2029<>]/);
    }
  });
});

// ---------- fixtures are bound to the contract's types, not their own ----------

/** The SDK type an event's payload must have, from AtakEventMap (or HostEvent for the bus channel). */
function eventSchema(event: string): string {
  return event === HOST_EVENT_CHANNEL ? 'HostEvent' : `AtakEventMap['${event}']`;
}

/**
 * A fixture's `schema` must be the one its method or event implies: each JSON argument's the contract param's
 * `schema`, a JSON result the entry's `returns_schema`, an event's `eventSchema`, a type file's its file name.
 * Otherwise a fixture could declare `unknown` and type-check anything.
 */
function bindingProblems(mf: MethodFixture[], ef: EventFixture[], tf: TypeFixture[], files: string[]): string[] {
  const problems: string[] = [];
  const byId = new Map(spec.entries.map((e) => [e.id, e]));
  for (const f of mf) {
    const entry = byId.get(`JM-${f.method}`);
    if (!entry) {
      problems.push(`${f.method}.json: no contract entry`);
      continue;
    }
    const returnsSchema = entry.fields.get('returns_schema');
    for (const c of f.cases) {
      const at = `${f.method}.json "${c.name}"`;
      if (c.args.length !== entry.params.length) problems.push(`${at}: ${c.args.length} args, the contract has ${entry.params.length}`);
      c.args.forEach((a, i) => {
        const want = entry.params[i]?.schema;
        if (isJsonWire(a)) {
          if (a.schema !== want) problems.push(`${at} arg ${i}: schema "${a.schema}", the contract says "${want ?? '(none: not JSON)'}"`);
        } else if (want && want !== 'unknown' && c.sdk) {
          problems.push(`${at} arg ${i}: raw text where the contract has ${want}; only wire-only cases may send malformed input`);
        }
      });
      if (isJsonWire(c.returns)) {
        if (c.returns.schema !== returnsSchema) problems.push(`${at} returns: schema "${c.returns.schema}", the contract says "${returnsSchema ?? '(none: not JSON)'}"`);
      } else if (returnsSchema && c.returns !== 'null' && c.returns !== '[]') {
        problems.push(`${at} returns: raw ${JSON.stringify(c.returns)} where the contract returns ${returnsSchema}`);
      }
    }
  }
  for (const f of ef) {
    const want = eventSchema(f.event);
    if (f.schema !== want) problems.push(`events/${f.event}.json: schema "${f.schema}" (want ${want})`);
    const entrySchema = byId.get(`EV-${f.event}`)?.fields.get('schema');
    if (entrySchema !== want) problems.push(`EV-${f.event}: contract schema "${entrySchema}" (want ${want})`);
  }
  tf.forEach((f, i) => {
    if (`${f.type}.json` !== files[i]) problems.push(`types/${files[i]}: type "${f.type}" doesn't match the file name`);
  });
  return problems;
}

describe('fixtures are bound to the contract', () => {
  it('every fixture uses the type its method, event or file implies', () => {
    expect(bindingProblems(methodFixtures(), eventFixtures(), typeFixtures(), listJson('fixtures/types'))).toEqual([]);
  });

  it('rejects a fixture that declares its own type (guards the binding)', () => {
    const mf = structuredClone(methodFixtures());
    const ef = structuredClone(eventFixtures());
    const getMapItem = mf.find((f) => f.method === 'getMapItem')!;
    const found = getMapItem.cases.find((c) => isJsonWire(c.returns))!;
    (found.returns as { schema: string }).schema = 'unknown';
    const addMarker = mf.find((f) => f.method === 'addMarker')!;
    (addMarker.cases[0]!.args[0] as { schema: string }).schema = 'unknown';
    ef.find((f) => f.event === 'mapClick')!.schema = 'unknown';
    ef.find((f) => f.event === 'cotReceived')!.schema = 'unknown[]';
    const problems = bindingProblems(mf, ef, typeFixtures(), listJson('fixtures/types'));
    expect(problems.some((p) => p.startsWith('getMapItem.json') && p.includes('returns'))).toBe(true);
    expect(problems.some((p) => p.startsWith('addMarker.json') && p.includes('arg 0'))).toBe(true);
    expect(problems.some((p) => p.startsWith('events/mapClick.json'))).toBe(true);
    expect(problems.some((p) => p.startsWith('events/cotReceived.json'))).toBe(true);
  });
});

// ---------- every fixture value against the SDK's TypeScript types ----------

interface Typed {
  label: string;
  schema: string;
  value: unknown;
}

function typedValues(): Typed[] {
  const out: Typed[] = [];
  for (const f of typeFixtures()) for (const c of f.cases) out.push({ label: `types/${f.type}.json "${c.name}"`, schema: f.type, value: c.value });
  for (const f of methodFixtures()) {
    for (const c of f.cases) {
      c.args.forEach((a, i) => {
        if (isJsonWire(a)) out.push({ label: `methods/${f.method}.json "${c.name}" arg ${i}`, schema: a.schema, value: a.json });
      });
      if (isJsonWire(c.returns)) out.push({ label: `methods/${f.method}.json "${c.name}" returns`, schema: c.returns.schema, value: c.returns.json });
    }
  }
  for (const f of eventFixtures()) for (const c of f.cases) out.push({ label: `events/${f.event}.json "${c.name}"`, schema: f.schema, value: c.payload });
  return out;
}

/** Type-checks `const v: <schema> = <value>` for every value in one in-memory program; returns errors by label. */
function typeCheck(values: Typed[]): Map<string, string[]> {
  const virtual = path.join(sdkDir, 'src', '__spec_fixtures__.ts');
  const lines = [
    "import type * as T from './types';",
    "import type { HostEvent } from './types/hostEvents';",
    'type AtakEventMap = T.AtakEventMap;',
    ...[
      'GeoPoint', 'SelfLocation', 'MarkerOptions', 'MarkerUpdateOptions', 'MarkerIconOptions', 'MapItemData',
      'MapGroupData', 'MapItemsChangedEvent', 'MapClickEvent', 'ItemSelectedEvent', 'CotEventData', 'ShapeOptions',
      'CircleOptions', 'EllipseOptions', 'RectangleOptions', 'ShapeUpdateOptions',
    ].map((t) => `type ${t} = T.${t};`),
    'export type { HostEvent };',
  ];
  const first = lines.length;
  values.forEach((v, i) => lines.push(`export const v${i}: ${v.schema} = ${JSON.stringify(v.value)};`));
  const text = lines.join('\n');
  const options: ts.CompilerOptions = {
    target: ts.ScriptTarget.ES2020,
    module: ts.ModuleKind.ESNext,
    moduleResolution: ts.ModuleResolutionKind.Bundler,
    strict: true,
    noUncheckedIndexedAccess: true,
    skipLibCheck: true,
    noEmit: true,
    lib: ['lib.es2020.d.ts', 'lib.dom.d.ts'],
    types: [],
  };
  const host = ts.createCompilerHost(options);
  const getSourceFile = host.getSourceFile.bind(host);
  host.getSourceFile = (name, lang, ...rest) =>
    path.resolve(name) === virtual ? ts.createSourceFile(name, text, lang, true) : getSourceFile(name, lang, ...rest);
  const fileExists = host.fileExists.bind(host);
  host.fileExists = (name) => path.resolve(name) === virtual || fileExists(name);
  const program = ts.createProgram([virtual], options, host);
  const sf = program.getSourceFile(virtual)!;
  const errors = new Map<string, string[]>();
  for (const d of [...program.getSyntacticDiagnostics(sf), ...program.getSemanticDiagnostics(sf)]) {
    const line = d.start === undefined ? -1 : sf.getLineAndCharacterOfPosition(d.start).line;
    const label = line >= first ? values[line - first]!.label : '(preamble)';
    const msg = ts.flattenDiagnosticMessageText(d.messageText, ' ');
    errors.set(label, [...(errors.get(label) ?? []), msg]);
  }
  return errors;
}

describe('golden fixtures type-check against the SDK types', () => {
  it('rejects a value that breaks its type (guards the check itself)', () => {
    const bad = typeCheck([
      { label: 'missing title', schema: 'MapItemData', value: { uid: 'x' } },
      { label: 'null for an optional field', schema: 'SelfLocation', value: { lat: 1, lng: 2, alt: null, bearing: 0, speed: 0 } },
      { label: 'extra field', schema: 'MapClickEvent', value: { lat: 1, lng: 2, alt: 3 } },
    ]);
    expect([...bad.keys()].sort()).toEqual(['extra field', 'missing title', 'null for an optional field']);
  });

  it('every json value in spec/fixtures matches its declared type', () => {
    const values = typedValues();
    expect(values.length).toBeGreaterThan(100);
    expect(Object.fromEntries(typeCheck(values))).toEqual({});
  });
});
