import { describe, it, expect, afterAll } from 'vitest';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { check, compare, describeDts, keysOf, report, type Difference } from './parity-lib.ts';

/** The parity check's comparison and allowlist rules (#31), on small hand-written declaration files. */

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'parity-'));
afterAll(() => fs.rmSync(dir, { recursive: true, force: true }));
let n = 0;

function dts(src: string): string {
  const file = path.join(dir, `f${n++}.d.ts`);
  fs.writeFileSync(file, src);
  return file;
}

function diff(atak: string, takx: string): Difference[] {
  return compare(describeDts(dts(atak)), describeDts(dts(takx)));
}

const BASE = `
interface GeoPoint { lat: number; lng: number; alt?: number; }
type Listener<T> = (data: T) => void;
type EventMap = { a: GeoPoint; b: string | null };
declare class Store {
  private items;
  subscribe(filter: { type?: string } | undefined, cb: Listener<GeoPoint[]>): () => void;
  reset(): void;
}
declare const store: Store;
declare function on<E extends keyof EventMap>(event: E, fn: Listener<EventMap[E]>): void;
declare function find(lat: number, lng: number, zoom?: number): GeoPoint | null;
export { type GeoPoint, type EventMap, store, on, find };
`;

describe('compare', () => {
  it('finds no difference between identical files', () => {
    expect(diff(BASE, BASE)).toEqual([]);
  });

  it('ignores formatting, comments, parameter names, member and union order, helper aliases and privates', () => {
    const takx = `
/** docs */
interface GeoPoint {
  alt?: number;
  lng: number; lat: number
}
type EventMap = { b: null | string; a: GeoPoint };
declare class TheStore {
  private other;
  reset(): void;
  subscribe(f: { type?: string; } | undefined, callback: (items: GeoPoint[]) => void): () => void;
}
declare const store: TheStore;
declare function on<E extends keyof EventMap>(name: E, listener: (data: EventMap[E]) => void): void;
declare function find(a: number, b: number, c?: number): (null | GeoPoint);
export { type GeoPoint, type EventMap, store, on, find };
`;
    expect(diff(BASE, takx)).toEqual([]);
  });

  it('reports a changed parameter type, return type, optionality and an added overload', () => {
    const takx = BASE.replace('zoom?: number): GeoPoint | null', 'zoom: number): GeoPoint').replace(
      'declare function on<',
      'declare function on(event: string, fn: Listener<unknown>): void;\ndeclare function on<',
    );
    const d = diff(BASE, takx);
    expect(d.map((x) => [x.type, x.key])).toEqual([
      ['changed', 'find'],
      ['changed', 'on'],
    ]);
    expect(d[0]).toMatchObject({
      atak: 'function (p0: number, p1: number, p2?: number) => GeoPoint | null',
      takx: 'function (p0: number, p1: number, p2: number) => GeoPoint',
    });
  });

  it('reports missing and extra exports, members and kind changes', () => {
    const takx = BASE.replace('alt?: number;', 'alt: number; speed: number;')
      .replace('b: string | null', 'c: number')
      .replace('reset(): void;', '')
      .replace(
        'export { type GeoPoint, type EventMap, store, on, find };',
        'declare const extra: number;\nexport { type GeoPoint, type EventMap, store, on, extra };',
      );
    expect(diff(BASE, takx).map((x) => [x.type, x.key])).toEqual([
      ['missing', 'EventMap.b'],
      ['extra', 'EventMap.c'],
      ['changed', 'GeoPoint.alt'],
      ['extra', 'GeoPoint.speed'],
      ['extra', 'extra'],
      ['missing', 'find'],
      ['missing', 'store.reset'],
    ]);
    const kind = diff(
      BASE,
      BASE.replace('type EventMap = {', 'interface EventMap {').replace('string | null };', 'string | null }'),
    );
    // The ticket counts the kind (function, const, type, interface): an object type turned interface is a change.
    expect(kind).toMatchObject([{ type: 'changed', key: 'EventMap', atak: 'type { a: GeoPoint; b: null | string }' }]);
    const fn = diff(
      BASE,
      BASE.replace(
        'declare function find(lat: number, lng: number, zoom?: number): GeoPoint | null;',
        'declare const find: (lat: number, lng: number, zoom?: number) => GeoPoint | null;',
      ),
    );
    expect(fn.map((x) => [x.type, x.key])).toEqual([['changed', 'find']]); // and so is a function turned const
  });
});

describe('check', () => {
  const repoRoot = dir;
  fs.mkdirSync(path.join(dir, 'docs', 'decisions'), { recursive: true });
  fs.writeFileSync(path.join(dir, 'docs', 'decisions', '1-x.md'), '# x\n');
  const decision = 'docs/decisions/1-x.md';
  const opts = { repoRoot, takxExports: new Set(['on', 'store', 'store.subscribe']), atakExports: new Set(['on', 'gone']) };
  const diffs: Difference[] = [
    { type: 'missing', key: 'gone', atak: 'function () => void' },
    { type: 'extra', key: 'mine', takx: 'function () => void' },
    { type: 'changed', key: 'on', atak: 'function A', takx: 'function B' },
  ];
  const entry = (e: object) => ({ reason: 'why', decision, ...e });

  it('passes when every difference is explained', () => {
    const r = check(
      diffs,
      {
        entries: [
          entry({ export: 'gone', category: 'deferred' }),
          entry({ export: 'mine', category: 'takx-only' }),
          entry({ export: 'on', category: 'signature', atak: 'function A', takx: 'function B' }),
          entry({ export: 'store', category: 'behaviour' }),
        ],
      },
      opts,
    );
    expect(r.unexplained).toEqual([]);
    expect(r.stale).toEqual([]);
    expect(r.invalid).toEqual([]);
    expect(r.behaviour).toBe(1);
  });

  it('fails on unexplained differences, stale entries, a changed allowlisted signature and wrong categories', () => {
    const r = check(
      diffs,
      {
        entries: [
          entry({ export: 'gone', category: 'takx-only' }),
          entry({ export: 'on', category: 'signature', atak: 'function A', takx: 'function OLD' }),
          entry({ export: 'fixed', category: 'android-only' }),
        ],
      },
      opts,
    );
    expect(r.unexplained.map((d) => d.key)).toEqual(['gone', 'mine', 'on']);
    expect(r.stale.map((s) => s.entry.export)).toEqual(['gone', 'on', 'fixed']);
  });

  it('fails when the reference side of an allowlisted signature changes (a version bump)', () => {
    const allowlist = {
      entries: [entry({ export: 'on', category: 'signature', atak: 'function A', takx: 'function B' })],
    };
    const bumped: Difference[] = [{ type: 'changed', key: 'on', atak: 'function A2', takx: 'function B' }];
    const r = check(bumped, allowlist, opts);
    expect(r.unexplained.map((d) => d.key)).toEqual(['on']);
    expect(r.stale).toHaveLength(1);
    expect(r.stale[0]!.why).toContain('the reference');
    expect(check([{ ...bumped[0]!, atak: 'function A' } as Difference], allowlist, opts).unexplained).toEqual([]);
  });

  it('fails end to end when the reference .d.ts changes an allowlisted signature', () => {
    const atakSrc = BASE;
    const takxSrc = BASE.replace(
      'declare function on<',
      'declare function on(event: string, fn: Listener<unknown>): void;\ndeclare function on<',
    );
    const [d] = diff(atakSrc, takxSrc);
    const allowlist = {
      entries: [
        entry({
          export: 'on',
          category: 'signature',
          atak: (d as { atak: string }).atak,
          takx: (d as { takx: string }).takx,
        }),
      ],
    };
    expect(check(diff(atakSrc, takxSrc), allowlist, opts).unexplained).toEqual([]);
    const atakBumped = BASE.replace(
      'fn: Listener<EventMap[E]>): void',
      'fn: Listener<EventMap[E]>, once?: boolean): () => void',
    );
    const r = check(diff(atakBumped, takxSrc), allowlist, opts);
    expect(r.unexplained.map((x) => x.key)).toEqual(['on']);
    expect(r.stale.map((x) => x.entry.export)).toEqual(['on']);
  });

  it('rejects a repeated (export, category) entry, behaviour notes included, naming both (#79)', () => {
    const allowlist = {
      entries: [
        entry({ export: 'gone', category: 'deferred' }),
        entry({ export: 'mine', category: 'takx-only' }),
        entry({ export: 'on', category: 'signature', atak: 'function A', takx: 'function B' }),
        entry({ export: 'on', category: 'behaviour' }),
        entry({ export: 'store', category: 'behaviour', reason: 'first note' }),
      ],
    };
    const ok = check(diffs, allowlist, opts);
    expect(ok.invalid).toEqual([]);
    expect(ok.behaviour).toBe(2);

    const dup = entry({ export: 'store', category: 'behaviour', reason: 'second note' });
    const r = check(diffs, { entries: [...allowlist.entries, dup] }, opts);
    expect(r.invalid).toHaveLength(1);
    expect(r.invalid[0]!.entry).toBe(dup);
    expect(r.invalid[0]!.why).toContain('duplicate entry: store (behaviour)');
    const lines = report(r, 'ref', 'sdk/parity-allowlist.json');
    expect(lines.some((l) => l.startsWith('INVALID') && l.includes('duplicate entry: store (behaviour)'))).toBe(true);

    const deferredTwice = check(
      diffs,
      { entries: [...allowlist.entries, entry({ export: 'gone', category: 'deferred' })] },
      opts,
    );
    expect(deferredTwice.invalid.map((i) => i.why)).toEqual([expect.stringContaining('duplicate entry: gone (deferred)')]);
  });

  it('rejects a behaviour note on a near-duplicate or nonexistent key (#81 review)', () => {
    const base = [entry({ export: 'store', category: 'behaviour' }), entry({ export: 'store.subscribe', category: 'behaviour' })];
    expect(check(diffs, { entries: base }, opts).invalid).toEqual([]);
    for (const variant of ['store.', 'store. ', 'store.x', 'store.subscribe ', 'store..subscribe']) {
      const r = check(diffs, { entries: [...base, entry({ export: variant, category: 'behaviour' })] }, opts);
      expect(r.invalid, variant).toHaveLength(1);
      expect(r.behaviour, variant).toBe(2);
    }
    const lone = check(diffs, { entries: [entry({ export: 'store.x', category: 'behaviour' })] }, opts);
    expect(lone.invalid[0]!.why).toContain(`"store.x", which isn't store or one of its members`);
    const dotted = check(diffs, { entries: [...base, entry({ export: 'store.', category: 'behaviour' })] }, opts);
    expect(dotted.invalid[0]!.why).toContain('duplicate entry: store. (behaviour)');
  });

  it('keysOf lists exports and their members', () => {
    expect([...keysOf(describeDts(dts(BASE)))]).toEqual(
      expect.arrayContaining(['store', 'store.subscribe', 'store.reset', 'GeoPoint.lat', 'find']),
    );
    expect(keysOf(describeDts(dts(BASE))).has('store.items')).toBe(false);
  });

  it('has no repeated (export, category) entry in sdk/parity-allowlist.json', () => {
    const file = path.join(path.dirname(new URL(import.meta.url).pathname), '..', 'parity-allowlist.json');
    const keys = JSON.parse(fs.readFileSync(file, 'utf8')).entries.map(
      (e: { export: string; category: string }) => `${e.export} (${e.category})`,
    );
    expect(keys.filter((k: string, i: number) => keys.indexOf(k) !== i)).toEqual([]);
  });

  it('rejects malformed entries', () => {
    const r = check(
      [],
      {
        entries: [
          { export: 'x', category: 'deferred', reason: 'why', decision: 'docs/decisions/404-nope.md' },
          { export: 'x', category: 'nonsense', reason: '', decision },
          entry({ export: 'y', category: 'signature', takx: 'only ours' }),
          entry({ export: 'notours', category: 'behaviour' }),
        ],
      },
      opts,
    );
    expect(r.invalid).toHaveLength(4);
  });
});
