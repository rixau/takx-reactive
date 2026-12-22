// The Perf harness's page side (#103, after atak-reactive's Perf tab, rixau/atak-reactive#36). It drives the fixed
// scenario's phases from the page, idle -> subscribed -> load -> loaded -> churn -> unsubscribed -> cleanup -> cleaned,
// and tells Java each one (window.examplePerf.phase), so Java's sampler tags TAKX's CPU and memory with it. Java adds
// `closed` before and `closed-after` after (the docked panel collapsed), and runs it twice in one TAKX process for
// the leak check (PerfChecks.java).
//
// The load is Java's (PerfLoad: CoT into TAKX's receive path, as in the field); the page only asks for it. Without
// a load generator (an interactive run) the page drives a stand-in load itself with addMarker/updateMarker, and the
// result says so (`load.driver`). The stand-in's markers are removed at cleanup, and also when the run is cut short
// (the page unmounts or unloads: abortPageRun); Java deletes any left over when the panel goes away.
//
// Phases named "~..." are transitions (draining the last batch, unmounting the hook): Java tags them so no measured
// phase carries them, and the tables leave them out.
//
// The pair that matters is `churn` vs `unsubscribed`: same load, but in the second no hook is mounted, so the bridge's
// stream is detached and nothing crosses into the WebView. The page also counts mapItemsChanged batches itself in
// both (expect 0 in `unsubscribed`).
//
// Java's events: perf-show (switch to this page), perf-roundtrips {runId, n}, perf-run {runId, run, config},
// perf-compare {runId, subscribe}. Each is answered with examplePerf.result(runId, json).
import { addMarker, getMapItemsSnapshot, off, on, removeMarker, updateMarker, type MapItemData } from '@takx-reactive/sdk';
import { perfBridge } from '../exampleBridge';
import { measureRoundTrips, type ReactLatency, type RoundTrips } from '../latencyProbe';
import { meanGap } from './stats';

export interface PerfConfig {
  items: number;
  hz: number;
  phaseMs: number;
  churnMs: number;
  compareMs: number;
  pingMs: number;
  sampleMs: number;
  runs: number;
  roundTrips: number;
  compareReps: number;
  settleMs: number;
  leakRssMb: number;
  deadlineMs: number;
  spread: number;
  soakMs: number;
  soakCheckMs: number;
  hiddenEvents: number;
  reloads: number;
  bulkReps: number;
}

/** PerfConfig.defaults() in Java; replaced by examplePerf.config() when the bridge is there. */
export const DEFAULT_CONFIG: PerfConfig = {
  items: 100, hz: 1, phaseMs: 5000, churnMs: 10000, compareMs: 15000, pingMs: 1000, sampleMs: 1000, runs: 3, roundTrips: 50,
  compareReps: 2, settleMs: 2000, leakRssMb: 128, deadlineMs: 0, spread: 0, soakMs: 300000, soakCheckMs: 60000,
  hiddenEvents: 200, reloads: 3, bulkReps: 5,
};

/** The page's phases, in order (PerfChecks.PAGE_PHASES). */
export const SCENARIO_PHASES = ['idle', 'subscribed', 'load', 'loaded', 'churn', 'unsubscribed', 'cleanup', 'cleaned'] as const;

/** Uids of the load's items (PerfLoad.UID_PREFIX), the probe included. */
export const PERF_UID_PREFIX = 'takx-reactive-perf-';

export interface PerfState {
  /** Bumped when Java asks for the Perf page (App switches to it). */
  showRequests: number;
  /** Whether the map item list (and so useMapItems) is mounted. */
  subscribed: boolean;
  phase: string;
  running: boolean;
  log: string[];
  /** Load items the list currently shows (the probe included). */
  seen: number;
  /** React panel latency samples reported so far. */
  reactSamples: number;
  lastSample: ReactLatency | null;
  roundTrips: RoundTrips | null;
  lastResult: unknown;
}

let state: PerfState = {
  showRequests: 0, subscribed: false, phase: 'ready', running: false, log: [], seen: 0, reactSamples: 0, lastSample: null,
  roundTrips: null, lastResult: null,
};
const listeners = new Set<() => void>();

export function perfState(): PerfState {
  return state;
}

export function subscribePerf(fn: () => void): () => void {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

function set(change: Partial<PerfState>): void {
  state = { ...state, ...change };
  for (const fn of listeners) fn();
}

function note(line: string): void {
  console.log(`[perf] ${line}`);
  set({ log: [...state.log.slice(-30), line] });
}

/** The list reports how many load items it shows (PerfPage's MapItemList). */
export function setSeen(n: number): void {
  if (n !== state.seen) set({ seen: n });
}

/** What the list renders now (the useMapItems store), for the stress checks' store comparisons (#382). */
let listed: readonly MapItemData[] = [];
export function setListed(items: readonly MapItemData[]): void {
  listed = items;
}

/** The list's latency probe reports a sample: to Java, and to the page's own display. */
export function reportLatency(s: ReactLatency): void {
  perfBridge()?.latency(String(s.sent), String(s.bridge), String(s.commit), String(s.frame), String(s.batches));
  set({ reactSamples: state.reactSamples + 1, lastSample: s });
}

export function setSubscribed(subscribed: boolean): void {
  set({ subscribed });
}

export function config(): PerfConfig {
  const b = perfBridge();
  if (!b) return DEFAULT_CONFIG;
  try {
    return { ...DEFAULT_CONFIG, ...(JSON.parse(b.config()) as Partial<PerfConfig>) };
  } catch {
    return DEFAULT_CONFIG;
  }
}

/** Set by abortPageRun: the running scenario stops at its next wait. */
let aborted = false;

class Aborted extends Error {}

const sleep = (ms: number) =>
  new Promise<void>((resolve, reject) => {
    const end = performance.now() + ms;
    const tick = () => {
      if (aborted) reject(new Aborted('the run was cut short'));
      else if (performance.now() >= end) resolve();
      else setTimeout(tick, Math.min(100, end - performance.now()));
    };
    tick();
  });

async function waitUntil(pred: () => boolean, ms: number): Promise<boolean> {
  const end = performance.now() + ms;
  while (performance.now() < end) {
    if (pred()) return true;
    await sleep(50);
  }
  return pred();
}

// --- the load: Java's generator, or the page's stand-in

let standIn: { uids: string[]; timer: ReturnType<typeof setInterval> | null; step: number } = { uids: [], timer: null, step: 0 };

/** Asks Java's load generator; falls back to the page's own markers. Returns which one ran. */
function load(op: 'create' | 'churn' | 'stop' | 'remove', arg: number, cfg: PerfConfig): 'java-cot' | 'page' {
  if (perfBridge()?.load(op, String(arg)) === 'true') return 'java-cot';
  if (op === 'create') {
    for (let i = 0; i < arg; i++) {
      const uid = addMarker({ uid: `${PERF_UID_PREFIX}page-${i}`, lat: 38.8977 + (i % 40) * 0.002, lng: -77.0365 + Math.floor(i / 40) * 0.002, title: `PERF ${i}` });
      if (uid) standIn.uids.push(uid);
    }
  } else if (op === 'churn') {
    if (standIn.timer) clearInterval(standIn.timer);
    standIn.timer = arg > 0 ? setInterval(() => {
      const a = (++standIn.step / 20) * Math.PI * 2;
      standIn.uids.forEach((uid, i) => updateMarker(uid, { lat: 38.8977 + (i % 40) * 0.002 + Math.sin(a + i) * 0.001, lng: -77.0365 + Math.cos(a + i) * 0.001 }));
    }, 1000 / arg) : null;
  } else if (op === 'stop') {
    if (standIn.timer) clearInterval(standIn.timer);
    standIn.timer = null;
  } else {
    removeStandIn();
  }
  void cfg;
  return 'page';
}

/** Stops the stand-in load and removes every marker it added. */
function removeStandIn(): void {
  if (standIn.timer) clearInterval(standIn.timer);
  for (const uid of standIn.uids) removeMarker(uid);
  standIn = { uids: [], timer: null, step: 0 };
}

/**
 * Cuts a page-started run short (the Perf page unmounted, or the page is unloading): the scenario stops at its next
 * wait, and the stand-in's markers are removed now, so leaving mid-run leaves nothing on the user's map.
 */
export function abortPageRun(): void {
  if (!state.running) return;
  aborted = true;
  removeStandIn();
}

if (typeof window !== 'undefined') window.addEventListener('pagehide', abortPageRun);

// --- the scenario

export interface ScenarioResult {
  runId: string;
  run: number;
  config: PerfConfig;
  metrics: Record<string, number | string | boolean | null>;
  phases: { name: string; atMs: number }[];
  error?: string;
}

interface BatchCount {
  events: number;
  items: number;
  times: number[];
}

function countBatches(): { stop: () => BatchCount } {
  const c: BatchCount = { events: 0, items: 0, times: [] };
  const handler = (ev: { added?: unknown[]; updated?: unknown[]; removed?: unknown[] }) => {
    c.events += 1;
    c.items += (ev?.added?.length ?? 0) + (ev?.updated?.length ?? 0) + (ev?.removed?.length ?? 0);
    c.times.push(performance.now());
  };
  on('mapItemsChanged', handler);
  return { stop: () => { off('mapItemsChanged', handler); return c; } };
}

/** Runs the page's part of the scenario once. Never throws: an error ends up in the result. */
export async function runScenario(runId: string, run: number, cfg: PerfConfig): Promise<ScenarioResult> {
  const m: ScenarioResult['metrics'] = {};
  const phases: ScenarioResult['phases'] = [];
  const enter = (name: string) => {
    phases.push({ name, atMs: Date.now() });
    perfBridge()?.phase(String(run), name);
    set({ phase: name });
    note(`run ${run}: ${name}`);
  };
  aborted = false;
  set({ running: true, log: [] });
  let error: string | undefined;
  try {
    enter('idle');
    setSubscribed(false);
    await sleep(cfg.phaseMs);

    enter('subscribed');
    setSubscribed(true);
    await sleep(cfg.phaseMs);

    enter('load');
    const want = cfg.items + 1; // the probe too, with Java's load
    const t0 = performance.now();
    const driver = load('create', cfg.items, cfg);
    m['load.driver'] = driver;
    const target = driver === 'java-cot' ? want : cfg.items;
    m['load.consistent'] = await waitUntil(() => state.seen >= target, 60_000);
    m['load.timeToConsistentMs'] = Math.round(performance.now() - t0);
    m['load.seen'] = state.seen;

    enter('loaded');
    await sleep(cfg.phaseMs);

    enter('churn');
    let count = countBatches();
    load('churn', cfg.hz, cfg);
    await sleep(cfg.churnMs);
    enter('~drain-churn');
    load('stop', 0, cfg);
    await sleep(500); // the last debounce window drains
    let c = count.stop();
    m['churn.eventsReceived'] = c.events;
    m['churn.itemsReceived'] = c.items;
    m['churn.batchCadenceMs'] = meanGap(c.times);

    setSubscribed(false);
    await sleep(500); // the hook's cleanup stops the stream
    enter('unsubscribed');
    count = countBatches();
    load('churn', cfg.hz, cfg);
    await sleep(cfg.churnMs);
    enter('~drain-unsubscribed');
    load('stop', 0, cfg);
    await sleep(500);
    c = count.stop();
    m['unsubscribed.eventsReceived'] = c.events;

    enter('cleanup');
    setSubscribed(true);
    // The hook's effect (and so the stream) starts on commit, after this task yields.
    await waitUntil(() => state.seen >= target, 30_000);
    const t1 = performance.now();
    load('remove', 0, cfg);
    m['cleanup.consistent'] = await waitUntil(() => state.seen === 0, 60_000);
    m['cleanup.timeToConsistentMs'] = Math.round(performance.now() - t1);
    m['cleanup.seen'] = state.seen;
    setSubscribed(false);

    enter('cleaned');
    await sleep(cfg.phaseMs);
  } catch (e) {
    error = e instanceof Error ? e.message : String(e);
    note(`error: ${error}`);
    removeStandIn();
  } finally {
    setSubscribed(false);
    set({ running: false, phase: 'done' });
  }
  const result: ScenarioResult = { runId, run, config: cfg, metrics: m, phases, ...(error ? { error } : {}) };
  set({ lastResult: result });
  note(`run ${run} complete`);
  return result;
}

/** The page's Run button: one scenario run (no `closed` phases; those are Java's). */
export function runFromPage(): void {
  if (state.running) return;
  void runScenario(`page-${Date.now()}`, 0, config()).then(() => perfBridge()?.phase('0', 'done')); // stops Java's sampler
}

function reply(runId: string, value: unknown): void {
  perfBridge()?.result(runId, JSON.stringify(value));
}

on<{ runId?: string }>('perf-show', (d) => {
  set({ showRequests: state.showRequests + 1 });
  if (d?.runId) reply(d.runId, { page: 'perf' });
});

on<{ runId: string; n?: number }>('perf-roundtrips', async ({ runId, n }) => {
  set({ running: true, phase: 'round-trips' });
  const r = await measureRoundTrips(Math.max(1, n ?? DEFAULT_CONFIG.roundTrips));
  set({ running: false, phase: 'ready', roundTrips: r });
  note(`round trips: read ${r.syncRead.mean?.toFixed(2)} ms, write ${r.queuedWrite.mean?.toFixed(2)} ms, echo ${r.eventDelivery.mean?.toFixed(2)} ms`);
  reply(runId, r);
});

on<{ runId: string; run: number; config?: Partial<PerfConfig> }>('perf-run', async ({ runId, run, config: c }) => {
  set({ showRequests: state.showRequests + 1 });
  reply(runId, await runScenario(runId, run, { ...config(), ...(c ?? {}) }));
});

on<{ runId: string; subscribe: boolean }>('perf-compare', async ({ runId, subscribe }) => {
  set({ showRequests: state.showRequests + 1, phase: subscribe ? 'compare' : 'ready' });
  setSubscribed(subscribe);
  reply(runId, { subscribed: subscribe });
  if (!subscribe) return;
  const want = config().items + 1;
  const ok = await waitUntil(() => state.seen >= want, 60_000);
  reply(`${runId}-ready`, { seen: state.seen, complete: ok });
});

// --- the bridge stress cases (#382): batch counting, the hidden panel's backlog, bulk removal, reloads.

/** Batches counted since `perf-batches start`: [arrival ms (Date.now, TAKX's clock too), items in the batch]. */
let batchLog: [number, number][] | null = null;
on<{ added?: unknown[]; updated?: unknown[]; removed?: unknown[] }>('mapItemsChanged', (ev) => {
  batchLog?.push([Date.now(), (ev?.added?.length ?? 0) + (ev?.updated?.length ?? 0) + (ev?.removed?.length ?? 0)]);
});

on<{ runId: string; op: 'start' | 'stop' }>('perf-batches', ({ runId, op }) => {
  if (op === 'start') {
    batchLog = [];
    reply(runId, { counting: true });
  } else {
    const rows = batchLog ?? [];
    batchLog = null;
    reply(runId, { batches: rows });
  }
});

/** Plugin events Java emitted while the panel was hidden: [seq, arrival ms]. */
let hiddenTicks: [number, number][] = [];
on<{ seq: number }>('perf-hidden-tick', (d) => {
  hiddenTicks.push([Number(d?.seq), Date.now()]);
});

type Fields = Pick<MapItemData, 'uid' | 'lat' | 'lng' | 'title' | 'type'>;
const key = (i: Fields) => `${i.uid}|${i.lat}|${i.lng}|${i.title}|${i.type}`;

/**
 * Compares the list's store with a fresh snapshot from TAKX: the same uids, and each item's position, title and type.
 * `prefix` limits it to the load's items. Returns the differences (none: whole).
 */
function storeDiff(prefix = ''): { listed: number; snapshot: number; missing: string[]; extra: string[]; stale: string[] } {
  const want = new Map<string, string>();
  for (const i of getMapItemsSnapshot()) if (i.uid.startsWith(prefix)) want.set(i.uid, key(i));
  const have = new Map<string, string>();
  for (const i of listed) if (i.uid.startsWith(prefix)) have.set(i.uid, key(i));
  const missing = [...want.keys()].filter((u) => !have.has(u));
  const extra = [...have.keys()].filter((u) => !want.has(u));
  const stale = [...want.keys()].filter((u) => have.has(u) && have.get(u) !== want.get(u));
  return { listed: have.size, snapshot: want.size, missing: missing.slice(0, 5), extra: extra.slice(0, 5), stale: stale.slice(0, 5) };
}

const whole = (d: ReturnType<typeof storeDiff>) => d.missing.length === 0 && d.extra.length === 0 && d.stale.length === 0;

on<{ runId: string }>('perf-hidden-reset', ({ runId }) => {
  hiddenTicks = [];
  reply(runId, { reset: true });
});

/**
 * After the hidden panel is shown again (the load stopped first, so the map holds still): waits until every plugin
 * event Java emitted while hidden has arrived and the list's store equals TAKX's map, then reports both.
 */
on<{ runId: string; expect: number; shownAt: number }>('perf-hidden-check', async ({ runId, expect, shownAt }) => {
  const t0 = performance.now();
  await waitUntil(() => hiddenTicks.length >= expect, 30_000);
  const ticksAt = Date.now();
  let d = storeDiff(PERF_UID_PREFIX);
  const ok = await waitUntil(() => whole((d = storeDiff(PERF_UID_PREFIX))), 30_000);
  const seqs = hiddenTicks.map(([q]) => q);
  reply(runId, {
    ticksReceived: hiddenTicks.length,
    inOrder: seqs.every((q, i) => q === i),
    firstTickAfterShownMs: hiddenTicks.length > 0 ? hiddenTicks[0]![1] - shownAt : null,
    lastTickAfterShownMs: hiddenTicks.length > 0 ? hiddenTicks[hiddenTicks.length - 1]![1] - shownAt : null,
    ticksDoneMs: ticksAt - shownAt,
    storeWhole: ok,
    storeWholeAfterShownMs: Date.now() - shownAt,
    waitedMs: Math.round(performance.now() - t0),
    diff: d,
  });
});

/** Compares the list's whole store with TAKX's map (every item, not only the load's). */
on<{ runId: string; prefix?: string }>('perf-store-check', async ({ runId, prefix }) => {
  let d = storeDiff(prefix ?? '');
  const ok = await waitUntil(() => whole((d = storeDiff(prefix ?? ''))), 15_000);
  reply(runId, { whole: ok, diff: d });
});

/**
 * Bulk removal (#382 item 8): answers at once, then (Java removes every load item in one burst) waits until the list
 * shows none and reports when, with the batches that carried the removal.
 */
on<{ runId: string }>('perf-bulk', async ({ runId }) => {
  const log: [number, number][] = [];
  const handler = (ev: { removed?: unknown[] }) => log.push([Date.now(), ev?.removed?.length ?? 0]);
  on('mapItemsChanged', handler);
  reply(runId, { watching: true, seen: state.seen });
  const ok = await waitUntil(() => state.seen === 0, 60_000);
  const emptyAt = Date.now();
  await sleep(300); // a straggling batch would land here
  off('mapItemsChanged', handler);
  const removedBatches = log.filter(([, n]) => n > 0);
  reply(`${runId}-empty`, {
    empty: ok,
    emptyAt,
    seenAfter: state.seen,
    batches: log.length,
    removalBatches: removedBatches.length,
    removedItems: removedBatches.reduce((a, [, n]) => a + n, 0),
    firstBatchAt: log.length > 0 ? log[0]![0] : null,
  });
});

/** Reloads the page (#382 item 10): answers first, then reloads on the next task. */
on<{ runId: string }>('perf-reload', ({ runId }) => {
  reply(runId, { reloading: true });
  setTimeout(() => window.location.reload(), 50);
});

/** The soak's liveness probe: the page answers with what its list shows. */
on<{ runId: string }>('perf-alive', ({ runId }) => {
  reply(runId, { seen: state.seen, reactSamples: state.reactSamples });
});
