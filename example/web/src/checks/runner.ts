// In-page check runner. The plugin's headless checks (HeadlessChecks.java) emit `run-checks {set, runId, expect}`;
// the page runs the checks registered for that set and reports through the custom bridge window.exampleChecks:
//   checksPlanned(runId, plan)  first: one "<id> <deadline ms>" line per check, so Java knows what to wait for;
//   reportCheck(runId, ...)     each result as soon as that check finishes;
//   checksDone(runId, count)    after the last one.
// Java merges the results into the same results JSON as its own checks (scripts/README.md, "Headless results
// channel"), and names any planned check that never reported as failed. Phase 2's ported Test page registers its
// checks here and feeds the same channel.
//
// Rules for checks (rixau/atak-reactive#13): wait on conditions with a deadline (waitFor), never a fixed sleep.
// Every check also has its own deadline here, so one that never settles fails alone and the run goes on. (A check
// that blocks the JS thread can't be stopped; Java's per-check wait then fails it.)
import { on } from '@takx-reactive/sdk';
import { checksBridge } from '../exampleBridge';

export type CheckStatus = 'pass' | 'fail' | 'skip';

export interface CheckResult {
  id: string;
  status: CheckStatus;
  detail: string;
  ms: number;
}

/** What Java sent with run-checks: values the page must show, as Java knows them. */
export interface CheckContext {
  expect: Record<string, string>;
}

/** A check returns its detail text on pass and throws on failure. `skip(reason)` marks it skipped. */
export type CheckFn = (ctx: CheckContext) => string | Promise<string>;

/** A check's own deadline unless it registers another. */
export const DEFAULT_CHECK_DEADLINE_MS = 10_000;

class Skip extends Error {}

interface Registered {
  id: string;
  fn: CheckFn;
  deadlineMs: number;
}

const sets = new Map<string, Registered[]>();

/** Adds `id` to check set `set`. Checks run in registration order, each with its own deadline. */
export function registerCheck(set: string, id: string, fn: CheckFn, deadlineMs = DEFAULT_CHECK_DEADLINE_MS): void {
  let list = sets.get(set);
  if (!list) sets.set(set, (list = []));
  list.push({ id, fn, deadlineMs });
}

export function expect(ok: boolean, failure: string): void {
  if (!ok) throw new Error(failure);
}

export function skip(reason: string): never {
  throw new Skip(reason);
}

/** Polls `probe` until it returns something other than null/undefined/false, or fails after `ms`. */
export function waitFor<T>(what: string, probe: () => T | null | undefined | false, ms = 5000): Promise<T> {
  const deadline = performance.now() + ms;
  return new Promise<T>((resolve, reject) => {
    const tick = () => {
      let v: T | null | undefined | false;
      try {
        v = probe();
      } catch (e) {
        reject(e);
        return;
      }
      if (v !== null && v !== undefined && v !== false) resolve(v);
      else if (performance.now() > deadline) reject(new Error(`timed out after ${ms} ms waiting for ${what}`));
      else setTimeout(tick, 25);
    };
    tick();
  });
}

function withDeadline<T>(p: Promise<T>, ms: number): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<never>((_, reject) => {
    timer = setTimeout(() => reject(new Error(`check did not finish within its ${ms} ms deadline`)), ms);
  });
  return Promise.race([p, timeout]).finally(() => clearTimeout(timer));
}

/** The checks in `set` with their deadlines; empty for a set nobody registered. */
export function planOf(set: string): { id: string; deadlineMs: number }[] {
  return (sets.get(set) ?? []).map(({ id, deadlineMs }) => ({ id, deadlineMs }));
}

/** Runs every check in `set` in order, calling `report` as each one finishes. */
export async function runChecks(
  set: string,
  ctx: CheckContext,
  report: (r: CheckResult) => void = () => {},
): Promise<CheckResult[]> {
  const results: CheckResult[] = [];
  for (const { id, fn, deadlineMs } of sets.get(set) ?? []) {
    const t0 = performance.now();
    let status: CheckStatus = 'pass';
    let detail: string;
    try {
      detail = await withDeadline(Promise.resolve().then(() => fn(ctx)), deadlineMs);
    } catch (e) {
      status = e instanceof Skip ? 'skip' : 'fail';
      detail = e instanceof Error ? e.message : String(e);
    }
    const r = { id, status, detail, ms: Math.round(performance.now() - t0) };
    console.log(`[checks] ${set} ${id} ${status} (${r.ms} ms): ${detail}`);
    results.push(r);
    report(r);
  }
  return results;
}

/** run-checks {set, runId, expect}: plan, then report every result as it finishes, then done. */
on<{ set: string; runId: string; expect?: Record<string, string> }>('run-checks', async ({ set, runId, expect }) => {
  const bridge = checksBridge();
  if (!bridge) return;
  bridge.checksPlanned(runId, planOf(set).map((c) => `${c.id} ${c.deadlineMs}`).join('\n'));
  const results = await runChecks(set, { expect: expect ?? {} }, (r) =>
    bridge.reportCheck(runId, r.id, r.status, r.detail, String(r.ms)),
  );
  bridge.checksDone(runId, String(results.length));
});
