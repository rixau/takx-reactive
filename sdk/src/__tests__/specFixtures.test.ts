// Decodes every golden fixture in spec/fixtures through the real SDK functions (#43):
// - methods: the SDK call in the case's `sdk` sends exactly the case's wire `args` to `window._takx.<method>`, and
//   turns the case's wire `returns` into the case's `result` (or throws what `throws` says);
// - events: the payload, encoded by the bridge's JSON rule (BHV-TX-03) and parsed as the runtime does
//   (`JSON.parse`), reaches an `on` / `subscribeHostEvent` listener unchanged.
// Each case imports a fresh copy of the SDK, so module state (listeners, managed uids, stores) can't leak between cases.
import { describe, expect, it, vi } from 'vitest';
import type { NativeBridge } from '../types';
import { createMockBridge } from './setup';
import { emitFromNative, dropChannelListeners } from './helpers';
import { encodeJson, eventFixtures, isJsonWire, methodFixtures, toWire, type SdkStep, type Wire } from './specFiles';

type Sdk = Record<string, unknown>;

async function freshSdk(): Promise<Sdk> {
  vi.resetModules();
  dropChannelListeners();
  delete window.__atakBridge;
  return (await import('../index')) as unknown as Sdk;
}

function resolve(sdk: Sdk, call: string, saved: Map<string, unknown>): (...args: unknown[]) => unknown {
  if (call.startsWith('$')) {
    const fn = saved.get(call.slice(1));
    if (typeof fn !== 'function') throw new Error(`${call} is not a saved function`);
    return fn as (...args: unknown[]) => unknown;
  }
  const [head, member] = call.split('.');
  const target = sdk[head!];
  if (member === undefined) {
    if (typeof target !== 'function') throw new Error(`the SDK exports no function ${call}`);
    return target as (...args: unknown[]) => unknown;
  }
  const fn = (target as Record<string, unknown> | undefined)?.[member];
  if (typeof fn !== 'function') throw new Error(`the SDK has no ${call}`);
  return (fn as (...args: unknown[]) => unknown).bind(target);
}

function argsOf(step: SdkStep, fns: Map<string, unknown>): unknown[] {
  return step.args.map((a) => {
    if (typeof a === 'object' && a !== null && '$fn' in a) {
      const name = String((a as { $fn: unknown }).$fn);
      if (!fns.has(name)) fns.set(name, vi.fn());
      return fns.get(name);
    }
    return a;
  });
}

function expectWire(actual: unknown, expected: Wire, label: string): void {
  if (isJsonWire(expected)) {
    expect(typeof actual, `${label}: JSON text`).toBe('string');
    expect(JSON.parse(actual as string), label).toEqual(expected.json);
  } else {
    expect(actual, label).toEqual(expected);
  }
}

describe.each(methodFixtures().map((f) => [f.method, f] as const))('method fixture %s', (method, fixture) => {
  const cases = fixture.cases.filter((c) => c.sdk);
  it.each(cases.map((c) => [c.name, c] as const))('%s', async (_name, c) => {
    const sdk = await freshSdk();
    const calls: unknown[][] = [];
    const answer = c.returns === undefined ? undefined : toWire(c.returns);
    window._takx = createMockBridge({
      getBridgeVersion: () => 'unknown',
      [method]: (...args: unknown[]) => {
        calls.push(args);
        return answer;
      },
    } as Partial<NativeBridge>);
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    try {
      const fns = new Map<string, unknown>();
      const saved = new Map<string, unknown>();
      for (const step of c.sdk!.steps ?? []) {
        const r = resolve(sdk, step.call, saved)(...argsOf(step, fns));
        if (step.as) saved.set(step.as, r);
      }
      calls.length = 0; // only the final call's traffic counts
      let result: unknown;
      let thrown: unknown;
      try {
        result = resolve(sdk, c.sdk!.call, saved)(...argsOf(c.sdk!, fns));
      } catch (e) {
        thrown = e;
      }

      if (c.sdk!.throws) {
        expect(thrown, 'expected the SDK call to throw').toBeInstanceOf(Error);
        expect(thrown).toMatchObject(c.sdk!.throws);
      } else {
        if (thrown) throw thrown;
        if ('result' in c.sdk!) {
          if (c.sdk!.partial) expect(result).toMatchObject(c.sdk!.result as object);
          else expect(result).toEqual(c.sdk!.result);
        }
      }

      expect(calls.length, `${method} was called`).toBeGreaterThanOrEqual(1);
      const last = calls[calls.length - 1]!;
      expect(last.length, 'argument count').toBe(c.args.length);
      c.args.forEach((a, i) => expectWire(last[i], a, `argument ${i}`));
    } finally {
      warn.mockRestore();
    }
  });
});

type Item = { uid: string };
const byUid = (items: unknown[]) => [...(items as Item[])].sort((a, b) => a.uid.localeCompare(b.uid));

describe.each(eventFixtures().map((f) => [f.event, f] as const))('event fixture %s', (event, fixture) => {
  it.each(fixture.cases.map((c) => [c.name, c] as const))('%s', async (_name, c) => {
    const sdk = await freshSdk();
    window._takx = createMockBridge({
      getBridgeVersion: () => 'unknown',
      getMapItemsSnapshot: () => encodeJson(c.sdk.seed ?? []),
    });
    const got: unknown[] = [];
    const listener = (data: unknown) => got.push(data);
    const listen = c.sdk.listen;
    if (listen === 'subscribeHostEvent') {
      (sdk.subscribeHostEvent as (topic: string, fn: (e: unknown) => void) => void)(c.sdk.topic!, listener);
    } else if (listen === 'mapItemStore' || listen === 'cotStore') {
      const store = sdk[listen] as { subscribe(filter: undefined, cb: (items: unknown[]) => void): () => void };
      store.subscribe(undefined, listener);
      if (listen === 'mapItemStore') expect(byUid(got.at(-1) as unknown[]), 'seeded').toEqual(byUid(c.sdk.seed ?? []));
    } else {
      (sdk.on as (event: string, fn: (d: unknown) => void) => void)(event, listener);
    }
    // What the runtime does: the bridge's JSON text, parsed in the page (#9).
    const text = encodeJson(c.payload);
    expect(text).not.toMatch(/[\u2028\u2029<>]/);
    emitFromNative(event, JSON.parse(text));
    if (listen === 'mapItemStore' || listen === 'cotStore') {
      expect(byUid(got.at(-1) as unknown[])).toEqual(byUid(c.sdk.expect!));
    } else {
      expect(got).toEqual([c.payload]);
    }
  });
});

// The store cases are only worth having if a store that applies a batch in the wrong order fails them (BHV-MI-24).
describe('mapItemsChanged store fixtures', () => {
  const fixture = eventFixtures().find((f) => f.event === 'mapItemsChanged')!;

  it('every case goes through mapItemStore', () => {
    expect(fixture.cases.every((c) => c.sdk.listen === 'mapItemStore' && c.sdk.expect)).toBe(true);
  });

  it('catch a store that applies added before removed', () => {
    const wrongOrder = (seed: unknown[], ev: { added: Item[]; removed: string[]; updated: Item[] }) => {
      const items = new Map((seed as Item[]).map((i) => [i.uid, i]));
      for (const i of ev.added) items.set(i.uid, i);
      for (const i of ev.updated) items.set(i.uid, i);
      for (const uid of ev.removed) items.delete(uid);
      return byUid([...items.values()]);
    };
    const caught = fixture.cases.filter(
      (c) => JSON.stringify(wrongOrder(c.sdk.seed!, c.payload as never)) !== JSON.stringify(byUid(c.sdk.expect!)),
    );
    expect(caught.map((c) => c.name)).toContain('removed and re-added in one batch (apply removed first)');
  });
});
