// Turns the Perf harness's raw JSON (<session dir>/perf/perf-run<k>.json, schema takx-reactive-perf/3 or /2, written by
// PerfChecks.java) into Markdown tables (#103). Every number is derived here from the raw rows (samples, latency
// samples, pings, round-trip samples, settled memory readings), never copied from a summary, so #106's tables can be
// regenerated and checked. Several files (repeated sessions of one cell) are pooled into one set of tables.
//
//   node --experimental-strip-types example/web/scripts/perf-table.ts <perf-run1.json> [...more]
//   node --experimental-strip-types example/web/scripts/perf-table.ts --by-load '<label>=<file>[,<file>]' ...   # one table across loads (#106)
//   node --experimental-strip-types example/web/scripts/perf-table.ts --deadline '<label>=<file>[,<file>]' ... # the deadline sweep (#382)
//
// Rules (review round 1 on PR #127):
// - Phases named "~..." are transitions (open/close, GC and settle, a panel's setup) and are left out.
// - CPU and EDT lag use only samples at least half a sampling interval long (each sample lies wholly inside its phase,
//   so the last one of a phase is short).
// - Memory is never a mean of heap-in-use (GC noise): the scenario reports heap after a GC and RSS after a settle at
//   fixed points; the comparison reports each panel's change in those across its measured phase, per repetition.
// - Every statistic has its n, mean, median (p50), p95 and standard deviation.
//
// Tested by test/perf-table.test.ts.
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { fmt, summarize, type Summary } from '../src/perf/stats.ts';

export const SCHEMA = 'takx-reactive-perf/3';
/** Schemas this script reads: /3 (#382: batches, load periods, ping due times, stress) and /2 (0.1.0's files). */
export const SCHEMAS = ['takx-reactive-perf/3', 'takx-reactive-perf/2'];
const checkSchema = (d: PerfDoc, name: string) => {
  if (!SCHEMAS.includes(d.schema)) throw new Error(`${name}: schema ${String(d.schema)}, expected one of ${SCHEMAS.join(', ')}`);
};

type Cell = string | number | null;
type Row = Cell[];

interface Settled {
  heapAfterGcMb?: number | null;
  rssMb?: number | null;
  nonHeapRssMb?: number | null;
}

export interface PerfDoc {
  schema: string;
  set?: string;
  versions?: Record<string, string | null>;
  machine?: Record<string, unknown>;
  provenance?: { commit?: string; display?: string; exampleBuild?: string; jarsSha256?: Record<string, string> } & Record<string, unknown>;
  config?: Record<string, number>;
  paintPoint?: string;
  paintPointText?: string;
  sampleIntervalMs?: number;
  roundTrips?: Record<string, { samples?: number[] } | string> | null;
  scenario?: { run: number; closedSettled?: Settled; closedAfterSettled?: Settled; page?: { metrics?: Record<string, unknown> } }[];
  compare?: { phases?: { rep: number; phase: string; before?: Settled; after?: Settled }[] } & Record<string, unknown>;
  leak?: Record<string, unknown>;
  threading?: Record<string, unknown>;
  sampleColumns?: string[];
  samples?: Row[];
  latencyColumns?: string[];
  latencies?: Row[];
  pingColumns?: string[];
  pings?: Row[];
  batchColumns?: string[];
  batches?: Row[];
  tickColumns?: string[];
  ticks?: Row[];
  stress?: Stress;
}

interface StressPhase {
  rep: number;
  phase: string;
  before?: Settled;
  after?: Settled;
  startMs?: number;
  endMs?: number;
  batches?: number;
  eventsEmitted?: number;
}

/** What the bridge stress sets recorded (#382, PerfStress.java). */
export interface Stress {
  batchTiming?: { debounceMs?: number; libraryDeadlineMs?: number; deadlineMs?: number; overridden?: boolean };
  deadline?: { phases?: StressPhase[] } & Record<string, unknown>;
  saturation?: { phases?: StressPhase[] } & Record<string, unknown>;
  soak?: { startMs?: number; endMs?: number; checkpoints?: Record<string, number | boolean | null>[] } & Record<string, unknown>;
  hidden?: { phases?: StressPhase[]; reopen?: Record<string, unknown>[] };
  bulk?: Record<string, unknown>[];
  reload?: { reloads?: Record<string, unknown>[] } & Record<string, unknown>;
}

type Rec = Record<string, Cell>;

/** Rows as objects keyed by the file's own column names. */
function records(columns: string[] | undefined, rows: Row[] | undefined): Rec[] {
  if (!columns || !rows) return [];
  return rows.map((r) => Object.fromEntries(columns.map((c, i) => [c, r[i] ?? null])));
}

function table(head: string[], rows: string[][]): string {
  const line = (cells: string[]) => `| ${cells.join(' | ')} |`;
  return [line(head), line(head.map(() => '---')), ...rows.map(line)].join('\n');
}

const num = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);

/** n, mean, median, p95, sd. */
const STAT_HEAD = ['n', 'mean', 'median', 'p95', 'sd'];
function stat(s: Summary, digits = 1): string[] {
  return [String(s.n), fmt(s.mean, digits), fmt(s.p50, digits), fmt(s.p95, digits), fmt(s.sd, digits)];
}

/** "mean ± sd (n)" for a few repetition values. */
function pm(values: (number | null)[], digits = 1): string {
  const s = summarize(values);
  if (s.n === 0) return '';
  return `${fmt(s.mean, digits)}${s.sd === null ? '' : ` ± ${fmt(s.sd, digits)}`} (n=${s.n})`;
}

/** The scenario's measured phases, in order (Java's closed phases around the page's). */
export const SCENARIO_ORDER = ['closed', 'idle', 'subscribed', 'load', 'loaded', 'churn', 'unsubscribed', 'cleanup', 'cleaned', 'closed-after'];
export const COMPARE_ORDER = ['compare-none', 'compare-react', 'compare-native'];

interface Pooled {
  name: string;
  samples: Rec[];
  full: Rec[];
  latencies: Rec[];
  pings: Rec[];
}

function pool(docs: PerfDoc[], names: string[]): Pooled {
  const samples: Rec[] = [];
  const full: Rec[] = [];
  const latencies: Rec[] = [];
  const pings: Rec[] = [];
  for (const d of docs) {
    const iv = num(d.sampleIntervalMs) ?? num(d.config?.sampleMs) ?? 1000;
    for (const s of records(d.sampleColumns, d.samples)) {
      if (typeof s.phase === 'string' && s.phase.startsWith('~')) continue;
      samples.push(s);
      if ((num(s.durMs) ?? iv) * 2 >= iv) full.push(s);
    }
    latencies.push(...records(d.latencyColumns, d.latencies));
    pings.push(...records(d.pingColumns, d.pings));
  }
  return { name: names.join(', '), samples, full, latencies, pings };
}

/**
 * Comparison repetitions treated as warm-up and left out of every CPU figure (#106 review round 1): repetition 1 starts
 * a few seconds after TAKX does, and its phases read 2-3x the later ones in every compare-only session.
 */
export const WARMUP_REPS = 1;

const settledCpu = (p: Pooled, ph: string) =>
  p.full.filter((s) => s.phase === ph && (num(s.run) ?? 0) > WARMUP_REPS).map((s) => num(s.cpuPct));

/**
 * Each panel's CPU cost as the paired difference per repetition: its phase's mean CPU less the no-panel phase's mean
 * in the same repetition (warm-up repetitions left out), one value per file and repetition.
 */
export function cpuCosts(docs: PerfDoc[]): { panel: 'react' | 'native'; rep: number; cost: number }[] {
  const out: { panel: 'react' | 'native'; rep: number; cost: number }[] = [];
  for (const d of docs) {
    const p = pool([d], []);
    const reps = [...new Set(p.full.map((s) => num(s.run)).filter((r): r is number => r !== null && r > WARMUP_REPS))].sort((a, b) => a - b);
    for (const rep of reps) {
      const mean = (ph: string) => summarize(p.full.filter((s) => s.phase === ph && s.run === rep).map((s) => num(s.cpuPct))).mean;
      const none = mean('compare-none');
      if (none === null) continue;
      for (const panel of ['react', 'native'] as const) {
        const m = mean(`compare-${panel}`);
        if (m !== null) out.push({ panel, rep, cost: m - none });
      }
    }
  }
  return out;
}

/** Leak trend: growth per run of heap after GC and RSS outside the heap, read after closed-after. */
function leakTrend(d: PerfDoc): string {
  const sc = (d.scenario ?? []).slice().sort((a, b) => a.run - b.run);
  const series = (k: keyof Settled) => sc.map((s) => num(s.closedAfterSettled?.[k]));
  const steps = (xs: (number | null)[]) => xs.slice(1).map((x, i) => (x !== null && xs[i] !== null ? fmt(x - xs[i]!, 2) : '?'));
  const h = series('heapAfterGcMb');
  const r = series('nonHeapRssMb');
  return `heap after GC ${h.map((x) => fmt(x)).join(' → ')} MB (per run ${steps(h).join(', ')}); RSS outside the heap ${r.map((x) => fmt(x)).join(' → ')} MB (per run ${steps(r).join(', ')})`;
}

/** Phases with fewer full CPU samples than this are not reported in the scenario table. */
export const MIN_PHASE_SAMPLES = 2;

export interface Footprint {
  panel: 'react' | 'native';
  rep: number;
  heap: number | null;
  nonHeap: number | null;
  rss: number | null;
}

/** Each panel's settled start-of-phase reading less the no-panel phase's, per file and repetition. */
export function footprints(docs: PerfDoc[]): Footprint[] {
  const out: Footprint[] = [];
  for (const d of docs) {
    const ph = d.compare?.phases ?? [];
    const reps = [...new Set(ph.map((r) => r.rep))];
    for (const rep of reps) {
      const none = ph.find((r) => r.rep === rep && r.phase === 'compare-none')?.before;
      if (!none) continue;
      for (const panel of ['react', 'native'] as const) {
        const b = ph.find((r) => r.rep === rep && r.phase === `compare-${panel}`)?.before;
        if (!b) continue;
        const diff = (k: keyof Settled) => (num(b[k]) !== null && num(none[k]) !== null ? b[k]! - none[k]! : null);
        out.push({ panel, rep, heap: diff('heapAfterGcMb'), nonHeap: diff('nonHeapRssMb'), rss: diff('rssMb') });
      }
    }
  }
  return out;
}

/** Send → painted per panel, and compare CPU per phase, pooled over a set of files. */
function paintedStats(docs: PerfDoc[], panel: 'react' | 'native'): { painted: number; sent: number; s: Summary } {
  const p = pool(docs, []);
  const ph = `compare-${panel}`;
  const ls = p.latencies.filter((l) => l.phase === ph && l.panel === panel && (num(l.paintMs) ?? -1) >= 0);
  return { painted: ls.length, sent: p.pings.filter((x) => x.phase === ph).length, s: summarize(ls.map((l) => num(l.paintMs))) };
}

/**
 * One headline table across loads (#106): each cell is a label and the files measured at that load. Send → painted
 * for both panels, and TAKX CPU in each compare phase.
 */
export function loadSummary(cells: { label: string; docs: PerfDoc[] }[]): string {
  for (const c of cells) for (const d of c.docs) checkSchema(d, c.label);
  const out: string[] = ['### Send → painted by load (ms; pooled over repetitions and sessions)', ''];
  const rows: string[][] = [];
  for (const c of cells) {
    for (const panel of ['react', 'native'] as const) {
      const { painted, sent, s } = paintedStats(c.docs, panel);
      rows.push([c.label, panel, `${painted}/${sent}`, ...stat(s), fmt(s.max)]);
    }
  }
  out.push(table(['load', 'panel', 'painted/sent', ...STAT_HEAD, 'max'], rows));
  out.push('', `### TAKX CPU by load (% of one core; full samples in each compare phase, repetitions after the first ${WARMUP_REPS} left out as warm-up)`, '');
  const crow: string[][] = [];
  for (const c of cells) {
    const p = pool(c.docs, []);
    for (const ph of COMPARE_ORDER) crow.push([c.label, ph.replace('compare-', ''), ...stat(summarize(settledCpu(p, ph)))]);
  }
  out.push(table(['load', 'panel shown', ...STAT_HEAD], crow));
  out.push('', "### Each panel's CPU cost by load (points of one core; per repetition, the panel's phase mean less the no-panel phase mean of the same repetition)", '');
  const krow: string[][] = [];
  for (const c of cells) {
    const k = cpuCosts(c.docs);
    for (const panel of ['react', 'native'] as const) {
      const xs = k.filter((x) => x.panel === panel).map((x) => x.cost);
      const sm = summarize(xs);
      krow.push([c.label, panel, String(sm.n), fmt(sm.mean), fmt(sm.sd), fmt(sm.min), fmt(sm.max)]);
    }
  }
  out.push(table(['load', 'panel', 'reps', 'mean', 'sd', 'min', 'max'], krow));
  return out.join('\n');
}

export function tables(input: PerfDoc | PerfDoc[], names: string[] = ['perf']): string {
  const docs = Array.isArray(input) ? input : [input];
  docs.forEach((d, i) => checkSchema(d, names[i] ?? 'perf'));
  const p = pool(docs, names);
  const out: string[] = [];
  const d0 = docs[0]!;
  const v = d0.versions ?? {};
  const c = d0.config ?? {};
  out.push(`## ${docs.length} file(s): ${p.name}`);
  out.push(
    `takx-reactive ${v.takxReactive ?? '?'} (runtime ${v.runtime ?? '?'}, ${v.runtimeBuild ?? '?'} build), TAKX ${v.takx ?? '?'}; ` +
      `${String(d0.machine?.os ?? '?')} ${String(d0.machine?.arch ?? '')}, ${String(d0.machine?.cpus ?? '?')} CPUs, ${String(d0.machine?.java ?? '?')}; ` +
      `set ${d0.set ?? '?'}; ${c.items ?? '?'} items at ${c.hz ?? '?'} Hz, ping every ${c.pingMs ?? '?'} ms. ` +
      `CPU: % of one core per sample of ${c.sampleMs ?? '?'} ms.`,
  );
  for (const [i, d] of docs.entries()) {
    const pv = d.provenance;
    if (!pv) continue;
    const jars = Object.entries(pv.jarsSha256 ?? {}).map(([j, h]) => `${j} ${h.slice(0, 12)}`).join(', ');
    out.push(`${docs.length > 1 ? `${names[i] ?? 'file'}: ` : ''}commit ${(pv.commit ?? '?').slice(0, 7)}, example ${pv.exampleBuild ?? '?'}, display ${pv.display ?? '?'}; jars ${jars || '?'}.`);
  }

  // Round trips, pooled.
  const rtKeys = ['syncRead', 'queuedWrite', 'queuedWriteApplied', 'eventDelivery'];
  if (docs.some((d) => d.roundTrips && typeof d.roundTrips === 'object')) {
    out.push('', '### Bridge round trips (ms)', '');
    const rows = rtKeys.map((k) => {
      const xs: number[] = [];
      for (const d of docs) {
        const x = d.roundTrips?.[k];
        if (x && typeof x === 'object') xs.push(...(x.samples ?? []));
      }
      return [k, ...stat(summarize(xs), 3)];
    });
    out.push(table(['round trip', ...STAT_HEAD], rows));
  }

  // Scenario CPU per phase, pooled over runs and files.
  const scen = p.full.filter((s) => SCENARIO_ORDER.includes(String(s.phase)) && (num(s.run) ?? 0) > 0);
  if (scen.length > 0) {
    out.push('', '### Scenario: TAKX CPU per phase (% of one core; samples pooled over runs and files)', '');
    const thin: string[] = [];
    const rows = SCENARIO_ORDER.map((ph) => {
      const xs = scen.filter((s) => s.phase === ph);
      const runs = new Set(xs.map((s) => `${String(s.run)}`)).size;
      // A phase with fewer than MIN_PHASE_SAMPLES full samples (load and cleanup are shorter than one interval) is
      // not reported: one sample that happens to straddle the item burst reads as a phase figure (#106, PR #127 round 2).
      if (xs.length < MIN_PHASE_SAMPLES) {
        if (xs.length > 0) thin.push(`${ph} (n=${xs.length}: ${xs.map((s) => fmt(num(s.cpuPct))).join(', ')} %)`);
        return [ph, String(runs), String(xs.length), '', '', '', '', ''];
      }
      return [ph, String(runs), ...stat(summarize(xs.map((s) => num(s.cpuPct)))), fmt(summarize(xs.map((s) => num(s.edtLagMs))).max, 0)];
    });
    out.push(table(['phase', 'runs', ...STAT_HEAD, 'EDT lag max ms'], rows));
    out.push('', `Phases with fewer than ${MIN_PHASE_SAMPLES} full samples are left blank: they are shorter than the sampling interval, so a lone sample is the burst that starts or ends them, not the phase.` +
      (thin.length > 0 ? ` Left out: ${thin.join('; ')}.` : ''));
  }
  const scenRecs = docs.flatMap((d) => d.scenario ?? []);
  if (scenRecs.length > 0) {
    out.push('', '### Scenario: page metrics, and memory at fixed points (after a GC and a settle)', '');
    const keys = ['load.driver', 'load.timeToConsistentMs', 'churn.eventsReceived', 'churn.batchCadenceMs', 'unsubscribed.eventsReceived', 'cleanup.timeToConsistentMs'];
    const rows = scenRecs.map((s) => {
      const m = s.page?.metrics ?? {};
      return [String(s.run), ...keys.map((k) => (typeof m[k] === 'number' ? fmt(m[k] as number) : String(m[k] ?? ''))),
        fmt(num(s.closedSettled?.heapAfterGcMb)), fmt(num(s.closedSettled?.rssMb)), fmt(num(s.closedAfterSettled?.heapAfterGcMb)), fmt(num(s.closedAfterSettled?.rssMb)),
        fmt(num(s.closedAfterSettled?.nonHeapRssMb))];
    });
    out.push(table(['run', ...keys, 'closed heap MB', 'closed RSS MB', 'closed-after heap MB', 'closed-after RSS MB', 'closed-after RSS outside heap MB'], rows));
    for (const [i, d] of docs.entries()) {
      if (d.leak) out.push('', `Leak check (${names[i] ?? 'file'}): ${leakTrend(d)}. The harness's verdict, against its thresholds only: Java heap ${String(d.leak.heapVerdict ?? '?')}; RSS outside the heap ${String(d.leak.rssVerdict ?? '?')} (threshold ${String(d.leak.rssThresholdMb ?? '?')} MB per run).`);
    }
  }

  // React vs native, pooled over repetitions and files.
  const cmpRecs = docs.flatMap((d) => d.compare?.phases ?? []);
  if (cmpRecs.length > 0 || p.full.some((s) => COMPARE_ORDER.includes(String(s.phase)))) {
    out.push('', `### React panel vs native Swing panel under the same load (pooled over repetitions; panel order alternated; CPU leaves out the first ${WARMUP_REPS} repetition(s) as warm-up)`, '');
    const rows = COMPARE_ORDER.map((ph) => {
      const cpu = summarize(settledCpu(p, ph));
      const reps = cmpRecs.filter((r) => r.phase === ph);
      const delta = (k: keyof Settled) =>
        reps.map((r) => (num(r.after?.[k]) !== null && num(r.before?.[k]) !== null ? r.after![k]! - r.before![k]! : null));
      return [ph, String(reps.length), fmt(cpu.mean), fmt(cpu.p50), fmt(cpu.p95), fmt(cpu.sd), pm(delta('heapAfterGcMb')), pm(delta('nonHeapRssMb')), pm(delta('rssMb'))];
    });
    out.push(table(['phase', 'reps', 'CPU mean', 'CPU median', 'CPU p95', 'CPU sd', 'Δ heap after GC MB', 'Δ RSS outside the heap MB', 'Δ RSS MB'], rows));
    const k = cpuCosts(docs);
    out.push('', 'CPU cost per panel, paired by repetition (panel phase mean less the no-panel phase mean, same repetition): ' +
      (['react', 'native'] as const).map((panel) => `${panel} ${pm(k.filter((x) => x.panel === panel).map((x) => x.cost))}`).join('; ') + '.');
    out.push('', "Δ: the panel's change across its measured phase, each end read after full GCs and a settle. RSS outside the heap = RSS less the Java heap's resident pages (/proc/self/smaps): WebKit, JavaFX, native. Δ is drift while the panel is in steady state, not what the panel costs: see the footprint table.");
    const fp = footprints(docs);
    if (fp.length > 0) {
      out.push('', "### Each panel's own footprint (its phase's settled start, less the no-panel phase's, same repetition)", '');
      out.push(table(['panel', 'reps', 'heap after GC MB', 'RSS outside the heap MB', 'RSS MB'], (['react', 'native'] as const).map((panel) => {
        const xs = fp.filter((f) => f.panel === panel);
        return [panel, String(xs.length), pm(xs.map((f) => f.heap)), pm(xs.map((f) => f.nonHeap)), pm(xs.map((f) => f.rss))];
      })));
      out.push('', "Read after the panel's setup (shown, subscribed, every item listed), full GCs and a settle, against the same reading in the no-panel phase of the same repetition. The panel order alternates, so steady growth of TAKX's own memory cancels over an even number of repetitions. The React panel's WebView stays loaded (collapsed and paused) in the other phases, so its figure is what showing and subscribing the page costs, not what loading JavaFX and WebKit into TAKX costs; native's is creating, docking and filling the JTable.");
    }
    out.push('', '### Send → painted (ms after the send)', '');
    const lrows = (['react', 'native'] as const).map((panel) => {
      const ph = `compare-${panel}`;
      const ls = p.latencies.filter((l) => l.phase === ph && l.panel === panel);
      const painted = ls.filter((l) => (num(l.paintMs) ?? -1) >= 0);
      const sent = p.pings.filter((x) => x.phase === ph).length;
      const st = (k: string) => fmt(summarize(painted.map((l) => num(l[k])).filter((x) => x !== null && x >= 0)).mean);
      return [panel, `${painted.length}/${sent}`, ...stat(summarize(painted.map((l) => num(l.paintMs)))), fmt(summarize(painted.map((l) => num(l.paintMs))).max), st('stage1Ms'), st('stage2Ms'), panel === 'react' ? st('stage3Ms') : ''];
    });
    out.push(table(['panel', 'painted/sent', ...STAT_HEAD, 'max', 'stage 1 mean', 'stage 2 mean', 'stage 3 mean'], lrows));
    out.push(
      '',
      `"Painted": ${d0.paintPointText ?? d0.paintPoint ?? '?'}. Stages: React 1 = the batch reached the page, 2 = React committed (layout effect), ` +
        '3 = the page\'s second animation frame after the commit; native 1 = TAKX notified the listener, 2 = the batch flushed.',
    );
  }

  out.push(...stressTables(docs, p));

  for (const [i, d] of docs.entries()) {
    const t = d.threading;
    if (t) out.push('', `Threading (${names[i] ?? 'file'}): the EDT waited on JavaFX ${String(t.edtFxWaits ?? '?')} time(s).`);
  }
  return out.join('\n');
}

const read = (f: string) => JSON.parse(readFileSync(f, 'utf-8')) as PerfDoc;

/** '<label>=<file>[,<file>...]' */
function cell(a: string): { label: string; docs: PerfDoc[] } {
  const i = a.indexOf('=');
  if (i <= 0) throw new Error(`wants <label>=<file>[,<file>...], got ${a}`);
  return { label: a.slice(0, i), docs: a.slice(i + 1).split(',').filter(Boolean).map(read) };
}

function main(files: string[]): number {
  if (files[0] === '--deadline') {
    console.log(deadlineSummary(files.slice(1).map(cell)));
    return 0;
  }
  if (files[0] === '--by-load') {
    // --by-load '<label>=<file>[,<file>...]' ...
    const cells = files.slice(1).map((a) => {
      const i = a.indexOf('=');
      if (i <= 0) throw new Error(`--by-load wants <label>=<file>[,<file>...], got ${a}`);
      return { label: a.slice(0, i), docs: a.slice(i + 1).split(',').filter(Boolean).map(read) };
    });
    console.log(loadSummary(cells));
    return 0;
  }
  if (files.length === 0) {
    console.error("usage: node --experimental-strip-types perf-table.ts <perf-run1.json> [...] | --by-load '<label>=<file>[,<file>]' ...");
    return 64;
  }
  console.log(tables(files.map(read), files));
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));

// --- the bridge stress sets (#382)

/** Paired CPU cost per repetition: `panel`'s phase mean less `none`'s in the same repetition (warm-up left out). */
export function pairedCosts(docs: PerfDoc[], none: string, panel: string): number[] {
  const out: number[] = [];
  for (const d of docs) {
    const p = pool([d], []);
    const reps = [...new Set(p.full.map((s) => num(s.run)).filter((r): r is number => r !== null && r > WARMUP_REPS))].sort((a, b) => a - b);
    for (const rep of reps) {
      const mean = (ph: string) => summarize(p.full.filter((s) => s.phase === ph && s.run === rep).map((s) => num(s.cpuPct))).mean;
      const a = mean(panel);
      const b = mean(none);
      if (a !== null && b !== null) out.push(a - b);
    }
  }
  return out;
}

/** The page's batches in `phase`: per counted phase (file and repetition), the gaps between them and how many. */
export function batchStats(docs: PerfDoc[], phase: string): { gaps: number[]; perPhase: number[]; perSecond: number[]; items: number[] } {
  const gaps: number[] = [];
  const perPhase: number[] = [];
  const perSecond: number[] = [];
  const items: number[] = [];
  for (const d of docs) {
    const rows = records(d.batchColumns, d.batches).filter((b) => b.phase === phase);
    const phases = [...(d.stress?.deadline?.phases ?? []), ...(d.stress?.saturation?.phases ?? [])].filter((r) => r.phase === phase);
    for (const run of [...new Set(rows.map((b) => num(b.run)))]) {
      const at = rows.filter((b) => num(b.run) === run).map((b) => num(b.atMs)!).sort((a, b) => a - b);
      for (let i = 1; i < at.length; i++) gaps.push(at[i]! - at[i - 1]!);
      perPhase.push(at.length);
      const ph = phases.find((r) => r.rep === run);
      if (ph?.startMs !== undefined && ph?.endMs !== undefined && ph.endMs > ph.startMs) perSecond.push((at.length * 1000) / (ph.endMs - ph.startMs));
    }
    items.push(...rows.map((b) => num(b.items)).filter((x): x is number => x !== null));
  }
  return { gaps, perPhase, perSecond, items };
}

/** Least-squares slope of y on x; null below two points. */
export function slope(xs: number[], ys: number[]): number | null {
  const n = Math.min(xs.length, ys.length);
  if (n < 2) return null;
  const mx = xs.slice(0, n).reduce((a, b) => a + b, 0) / n;
  const my = ys.slice(0, n).reduce((a, b) => a + b, 0) / n;
  let sxy = 0;
  let sxx = 0;
  for (let i = 0; i < n; i++) {
    sxy += (xs[i]! - mx) * (ys[i]! - my);
    sxx += (xs[i]! - mx) ** 2;
  }
  return sxx === 0 ? null : sxy / sxx;
}

/**
 * Pings in `phase`: sent, delivered to the page (each once), coalesced away, lost, painted; send → painted; sender
 * lateness. Coalesced and lost are the session's own counts (`pingsCoalesced`, `pingsLost`, #390: coalescing counted on
 * evidence) when every file has them; a file from before #390 has only sent − delivered, which can't tell a lost ping
 * from a coalesced one, so then `counted` is false and `lost` null.
 */
export function pingAccount(docs: PerfDoc[], phase: string) {
  const p = pool(docs, []);
  const sent = p.pings.filter((x) => x.phase === phase);
  const lat = p.latencies.filter((l) => l.phase === phase && l.panel === 'react');
  const delivered = new Set(lat.filter((l) => (num(l.stage1Ms) ?? -1) >= 0).map((l) => `${String(l.sentMs)}`)).size;
  const painted = lat.filter((l) => (num(l.paintMs) ?? -1) >= 0);
  const late = sent.map((x) => {
    const sentMs = num(x.sentMs);
    const dueMs = num(x.dueMs);
    return sentMs !== null && dueMs !== null ? sentMs - dueMs : null;
  });
  const prefix = phase.endsWith('-react') ? phase.slice(0, -'-react'.length) : null;
  const recs = docs.map((d) => (prefix === 'deadline' || prefix === 'saturation' ? d.stress?.[prefix] : undefined));
  const counted = recs.length > 0 && recs.every((r) => typeof r?.pingsLost === 'number' && typeof r?.pingsCoalesced === 'number');
  const total = (k: string) => recs.reduce((a, r) => a + (r?.[k] as number), 0);
  return {
    sent: sent.length,
    delivered,
    coalesced: counted ? total('pingsCoalesced') : sent.length - delivered,
    lost: counted ? total('pingsLost') : null,
    counted,
    painted,
    late: summarize(late),
  };
}

/** One row per deadline cell (#382 item 4): cadence, send → painted, CPU against no panel in the same cell, batches. */
export function deadlineSummary(cells: { label: string; docs: PerfDoc[] }[]): string {
  for (const c of cells) for (const d of c.docs) checkSchema(d, c.label);
  const rows = cells.map((c) => {
    const d0 = c.docs[0]!;
    const dl = d0.stress?.batchTiming?.deadlineMs;
    const b = batchStats(c.docs, 'deadline-react');
    const a = pingAccount(c.docs, 'deadline-react');
    const paint = summarize(a.painted.map((l) => num(l.paintMs)));
    const cost = summarize(pairedCosts(c.docs, 'deadline-none', 'deadline-react'));
    const per90 = summarize(b.perSecond.map((x) => x * 90));
    return [c.label, String(dl ?? '?'), fmt(summarize(b.gaps).mean, 0), fmt(paint.mean), fmt(paint.p50), fmt(paint.p95), String(paint.n),
      cost.n === 0 ? '' : `${fmt(cost.mean)} ± ${fmt(cost.sd)} (n=${cost.n})`, fmt(per90.mean, 0), fmt(summarize(b.items).mean, 0), `${a.painted.length}/${a.sent}`];
  });
  return ['### Batch deadline sweep (React panel; CPU: React phase less the no-panel phase of the same repetition, repetition 1 left out)', '',
    table(['cell', 'deadline ms', 'cadence ms (mean gap)', 'send → painted mean', 'median', 'p95', 'n', 'TAKX CPU cost (points)', 'batches / 90 s', 'items / batch', 'painted/sent'], rows)].join('\n');
}

function stressTables(docs: PerfDoc[], p: Pooled): string[] {
  const out: string[] = [];
  const st = docs.map((d) => d.stress).filter((x): x is Stress => !!x && Object.keys(x).length > 0);
  if (st.length === 0) return out;
  const bt = st[0]!.batchTiming;
  if (bt) out.push('', `Map item batching in this session: debounce ${String(bt.debounceMs ?? '?')} ms, deadline ${String(bt.deadlineMs ?? '?')} ms (library ${String(bt.libraryDeadlineMs ?? '?')} ms${bt.overridden ? ', set for the session' : ''}).`);

  // Load periods: a period that starts late means the load thread (TAKX's receive path) is behind.
  const ticks = docs.flatMap((d) => records(d.tickColumns, d.ticks));
  if (ticks.length > 0) {
    const late = summarize(ticks.map((t) => (num(t.startMs) ?? 0) - (num(t.dueMs) ?? 0)));
    const span = summarize(ticks.map((t) => (num(t.endMs) ?? 0) - (num(t.dueMs) ?? 0)));
    out.push('', '### Load periods (ms; one per move period: how late its first move started, and when its last ended, after it was due)', '');
    out.push(table(['periods', 'start late mean', 'median', 'p95', 'max', 'end after due mean', 'p95', 'max'],
      [[String(ticks.length), fmt(late.mean), fmt(late.p50), fmt(late.p95), fmt(late.max), fmt(span.mean), fmt(span.p95), fmt(span.max)]]));
  }

  for (const prefix of ['deadline', 'saturation'] as const) {
    if (!st.some((x) => x[prefix])) continue;
    const none = `${prefix}-none`;
    const react = `${prefix}-react`;
    out.push('', `### ${prefix === 'deadline' ? 'Deadline cell' : 'Saturation'}: React panel vs no panel (CPU leaves out repetition 1 as warm-up)`, '');
    const rows = [none, react].map((ph) => [ph, ...stat(summarize(settledCpu(p, ph))), fmt(summarize(p.full.filter((s) => s.phase === ph).map((s) => num(s.edtLagMs))).max, 0)]);
    out.push(table(['phase', ...STAT_HEAD, 'EDT lag max ms'], rows));
    const cost = pairedCosts(docs, none, react);
    const b = batchStats(docs, react);
    const a = pingAccount(docs, react);
    const paint = summarize(a.painted.map((l) => num(l.paintMs)));
    out.push('', `CPU cost of the React panel, paired by repetition: ${pm(cost)}. Batches the page received: ${pm(b.perPhase, 0)} per phase, ` +
      `${pm(b.perSecond, 2)} per second, cadence (gap) ${fmt(summarize(b.gaps).mean, 0)} ms mean (median ${fmt(summarize(b.gaps).p50, 0)}, p95 ${fmt(summarize(b.gaps).p95, 0)}), ` +
      `${fmt(summarize(b.items).mean, 0)} items per batch.`);
    out.push('', '#### Probe pings (React phases)', '');
    out.push(table(['sent', 'delivered to the page', 'coalesced away', 'lost', 'painted', 'send → painted mean', 'median', 'p95', 'max', 'sd', 'sent late mean ms', 'max'],
      [[String(a.sent), String(a.delivered), a.counted ? String(a.coalesced) : `${a.coalesced} (sent − delivered: file from before #390)`,
        a.lost === null ? 'not counted (file from before #390)' : String(a.lost), String(a.painted.length), fmt(paint.mean), fmt(paint.p50), fmt(paint.p95),
        fmt(paint.max), fmt(paint.sd), fmt(a.late.mean), fmt(a.late.max)]]));
    // The trend within each phase: falling latency in seconds is a backlog upstream draining (atak-reactive's tell).
    const trend: string[][] = [];
    for (const d of docs) {
      for (const ph of (d.stress?.[prefix]?.phases ?? []).filter((r) => r.phase === react)) {
        const ls = records(d.latencyColumns, d.latencies).filter((l) => l.phase === react && l.panel === 'react' && num(l.run) === ph.rep && (num(l.paintMs) ?? -1) >= 0)
          .sort((x, y) => (num(x.sentMs) ?? 0) - (num(y.sentMs) ?? 0));
        const ys = ls.map((l) => num(l.paintMs)!);
        const xs = ls.map((l) => ((num(l.sentMs) ?? 0) - (ph.startMs ?? 0)) / 1000);
        const third = Math.max(1, Math.floor(ys.length / 3));
        trend.push([String(ph.rep), String(ys.length), fmt(summarize(ys.slice(0, third)).mean), fmt(summarize(ys.slice(-third)).mean), fmt(slope(xs, ys), 1), fmt(summarize(ys).max)]);
      }
    }
    if (trend.length > 0) {
      out.push('', '#### Send → painted over each React phase (ms)', '');
      out.push(table(['rep', 'painted', 'first third mean', 'last third mean', 'slope ms per s', 'max'], trend));
    }
  }

  const soak = st.find((x) => x.soak)?.soak;
  if (soak) {
    const cps = soak.checkpoints ?? [];
    out.push('', `### Soak: ${fmt(((soak.endMs ?? 0) - (soak.startMs ?? 0)) / 1000, 0)} s with the React panel open (checkpoints after a full GC)`, '');
    out.push(table(['at s', 'heap after GC MB', 'RSS outside the heap MB', 'RSS MB', 'pings painted since the last', 'page answered'],
      cps.map((c) => [fmt(num(c.atS), 0), fmt(num(c.heapAfterGcMb)), fmt(num(c.nonHeapRssMb)), fmt(num(c.rssMb)), String(c.painted ?? ''), String(c.pageAnswered ?? '')])));
    // Least squares over the checkpoints that have the reading (a missing /proc read is left out, never read as 0).
    const sl = (k: string, all: boolean) => {
      const pts = (all ? cps : cps.slice(1)).filter((c) => num(c[k]) !== null);
      return fmt(slope(pts.map((c) => (num(c.atS) ?? 0) / 60), pts.map((c) => num(c[k])!)), 2);
    };
    const soakCpu = summarize(p.full.filter((s) => s.phase === 'soak').map((s) => num(s.cpuPct)));
    const lag = summarize(p.full.filter((s) => s.phase === 'soak').map((s) => num(s.edtLagMs)));
    const a = pingAccount(docs, 'soak');
    const paint = summarize(a.painted.map((l) => num(l.paintMs)));
    const b = batchStats(docs, 'soak');
    const ends = (k: string) => {
      const v = cps.map((c) => num(c[k])).filter((x): x is number => x !== null);
      return v.length < 2 ? '' : `${fmt(v[0])} → ${fmt(v[v.length - 1])} MB, median ${fmt(summarize(v).p50)}`;
    };
    out.push('', `Trend (least squares, MB per minute): heap after GC ${sl('heapAfterGcMb', true)} (${sl('heapAfterGcMb', false)} without the first checkpoint), ` +
      `RSS outside the heap ${sl('nonHeapRssMb', true)} (${sl('nonHeapRssMb', false)}). First → last checkpoint: heap ${ends('heapAfterGcMb')}; RSS outside the heap ${ends('nonHeapRssMb')}. TAKX CPU in the soak ${fmt(soakCpu.mean)} % (sd ${fmt(soakCpu.sd)}, n=${soakCpu.n}); ` +
      `EDT lag mean ${fmt(lag.mean)} ms, p95 ${fmt(lag.p95, 0)}, max ${fmt(lag.max, 0)}. Pings ${a.painted.length}/${a.sent} painted, send → painted mean ${fmt(paint.mean)} ms (p95 ${fmt(paint.p95)}, max ${fmt(paint.max)}). ` +
      `${b.perPhase.reduce((x, y) => x + y, 0)} batches, cadence ${fmt(summarize(b.gaps).mean, 0)} ms.`);
  }

  const hidden = st.filter((x) => x.hidden).map((x) => x.hidden!);
  if (hidden.length > 0) {
    out.push('', '### Hidden panel under load (CPU leaves out repetition 1 as warm-up)', '');
    out.push(table(['phase', ...STAT_HEAD], ['hidden-none', 'hidden-subscribed'].map((ph) => [ph, ...stat(summarize(settledCpu(p, ph)))])));
    out.push('', `CPU cost of keeping the hook mounted while the panel is collapsed, paired by repetition: ${pm(pairedCosts(docs, 'hidden-none', 'hidden-subscribed'))}.`);
    out.push('', '#### On reopen', '');
    out.push(table(['rep', 'events emitted while hidden', 'arrived', 'in order', 'dropped while paused', 'first event after show ms', 'last event after show ms', 'store equals the map after show ms', 'store whole'],
      hidden.flatMap((h) => h.reopen ?? []).map((r) => [String(r.rep), String(r.ticksEmitted), String(r.ticksReceived), String(r.inOrder), String(r.droppedWhilePaused),
        fmt(num(r.firstTickAfterShownMs), 0), fmt(num(r.lastTickAfterShownMs), 0), fmt(num(r.storeWholeAfterShownMs), 0), String(r.storeWhole)])));
  }

  const bulk = st.flatMap((x) => x.bulk ?? []);
  if (bulk.length > 0) {
    out.push('', '### Bulk removal (every load item removed in one EDT task)', '');
    out.push(table(['rep', 'items', 'removed by TAKX', 'remove call ms', 'first batch after ms', 'list empty after ms', 'batches', 'with removals', 'uids removed', 'left on the map', 'store equals the map'],
      bulk.map((r) => [String(r.rep), String(r.items), String(r.removed), fmt(num(r.removeCallMs), 0), fmt(num(r.firstBatchMs), 0), fmt(num(r.timeToEmptyMs), 0),
        String(r.batches), String(r.removalBatches), String(r.removedItems), String(r.takxLeft), String(r.storeWhole)])));
    const t = summarize(bulk.map((r) => num(r.timeToEmptyMs)));
    out.push('', `List empty after the removal started: mean ${fmt(t.mean, 0)} ms, median ${fmt(t.p50, 0)}, max ${fmt(t.max, 0)} (n=${t.n}).`);
  }

  const reload = st.find((x) => x.reload)?.reload;
  if (reload) {
    out.push('', `### Page reloads while subscribed: stream start count ${String(reload.countUnsubscribed)} unsubscribed, ${String(reload.countSubscribed)} subscribed, ${String(reload.countAfterUnsubscribe)} after the last unmount`, '');
    out.push(table(['reload', 'page loads', 'count right after the reload', 'count with the hook mounted again', 'collecting', 'batches in 3 s'],
      (reload.reloads ?? []).map((r) => [String(r.reload), String(r.injections), String(r.countAfterReload), String(r.countSubscribed), String(r.active), String(r.batches)])));
  }
  return out;
}
