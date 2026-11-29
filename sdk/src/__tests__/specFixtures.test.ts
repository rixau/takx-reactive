// Decodes every golden fixture in spec/fixtures through the real SDK functions (docs/decisions/43-takx-spec.md):
// - methods: the SDK call in the case's `sdk` sends exactly the case's wire `args` to `window._takx.<method>`, and
//   turns the case's wire `returns` into the case's `result` (or throws what `throws` says);
// - events: the payload, encoded by the bridge's JSON rule (BHV-TX-03) and parsed as the runtime does
//   (`JSON.parse`), reaches an `on` / `subscribeHostEvent` listener unchanged.
// Each case imports a fresh copy of the SDK, so module state (listeners, managed uids, stores) can't leak between cases.
import { describe, expect, it, vi } from 'vitest';
import type { NativeBridge } from '../types';
import { createMockBridge } from './setup';
import { encodeJson, eventFixtures, isJsonWire, methodFixtures, toWire, type SdkStep, type Wire } from './specFiles';

type Sdk = Record<string, unknown>;

async function freshSdk(): Promise<Sdk> {
  vi.resetModules();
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

describe.each(eventFixtures().map((f) => [f.event, f] as const))('event fixture %s', (event, fixture) => {
  it.each(fixture.cases.map((c) => [c.name, c] as const))('%s', async (_name, c) => {
    const sdk = await freshSdk();
    window._takx = createMockBridge({ getBridgeVersion: () => 'unknown' });
    const got: unknown[] = [];
    const listener = (data: unknown) => got.push(data);
    if (c.sdk.listen === 'subscribeHostEvent') {
      (sdk.subscribeHostEvent as (topic: string, fn: (e: unknown) => void) => void)(c.sdk.topic!, listener);
    } else {
      (sdk.on as (event: string, fn: (d: unknown) => void) => void)(event, listener);
    }
    // What the runtime does: the bridge's JSON text, parsed in the page (docs/decisions/9-event-global-name.md).
    const text = encodeJson(c.payload);
    expect(text).not.toMatch(/[\u2028\u2029<>]/);
    window.__atakBridge!.emit(event, JSON.parse(text));
    expect(got).toEqual([c.payload]);
  });
});
