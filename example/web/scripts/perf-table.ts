// Turns the Perf harness's raw JSON (<session dir>/perf/perf-run<k>.json, schema takx-reactive-perf/1, written by
// PerfChecks.java) into Markdown tables (#103). Every number is derived here from the raw rows (samples, latencies,
// pings, round-trip samples), never copied from a summary, so #106's tables can be regenerated and checked.
//
//   node --experimental-strip-types example/web/scripts/perf-table.ts <perf-run1.json> [...more]
//
// Tested by test/perf-table.test.ts.
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { fmt, summarize, type Summary } from '../src/perf/stats.ts';

export const SCHEMA = 'takx-reactive-perf/1';

type Row = (string | number | null)[];

export interface PerfDoc {
  schema: string;
  set?: string;
  versions?: Record<string, string | null>;
  machine?: Record<string, unknown>;
  config?: Record<string, number>;
  roundTrips?: Record<string, { samples?: number[] } | string> | null;
  scenario?: { run: number; closedHeapAfterGcMb?: number; closedAfterHeapAfterGcMb?: number; page?: { metrics?: Record<string, unknown> } }[];
  compare?: Record<string, unknown>;
  threading?: Record<string, unknown>;
  sampleColumns?: string[];
  samples?: Row[];
  latencyColumns?: string[];
  latencies?: Row[];
  pingColumns?: string[];
  pings?: Row[];
}

/** Rows as objects keyed by the file's own column names. */
function records(columns: string[] | undefined, rows: Row[] | undefined): Record<string, string | number | null>[] {
  if (!columns || !rows) return [];
  return rows.map((r) => Object.fromEntries(columns.map((c, i) => [c, r[i] ?? null])));
}

function table(head: string[], rows: string[][]): string {
  const line = (cells: string[]) => `| ${cells.join(' | ')} |`;
  return [line(head), line(head.map(() => '---')), ...rows.map(line)].join('\n');
}

const num = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);

function stat(s: Summary, digits = 1): string[] {
  return [String(s.n), fmt(s.mean, digits), fmt(s.p95, digits), fmt(s.max, digits)];
}

/** The scenario's phase order (Java's closed phases around the page's). */
export const SCENARIO_ORDER = ['closed', 'idle', 'subscribed', 'load', 'loaded', 'churn', 'unsubscribed', 'cleanup', 'cleaned', 'closed-after'];
export const COMPARE_ORDER = ['compare-none', 'compare-react', 'compare-native'];

export function tables(doc: PerfDoc, name = 'perf'): string {
  if (doc.schema !== SCHEMA) throw new Error(`${name}: schema ${String(doc.schema)}, expected ${SCHEMA}`);
  const out: string[] = [];
  const v = doc.versions ?? {};
  const c = doc.config ?? {};
  out.push(`## ${name}`);
  out.push(
    `takx-reactive ${v.takxReactive ?? '?'} (runtime ${v.runtime ?? '?'}, ${v.runtimeBuild ?? '?'} build), TAKX ${v.takx ?? '?'}; ` +
      `${String(doc.machine?.os ?? '?')} ${String(doc.machine?.arch ?? '')}, ${String(doc.machine?.cpus ?? '?')} CPUs, ${String(doc.machine?.java ?? '?')}; ` +
      `set ${doc.set ?? '?'}; ${c.items ?? '?'} items at ${c.hz ?? '?'} Hz, ping every ${c.pingMs ?? '?'} ms.`,
  );

  const rt = doc.roundTrips;
  if (rt && typeof rt === 'object') {
    out.push('', '### Bridge round trips (ms)', '');
    const rows = ['syncRead', 'queuedWrite', 'queuedWriteApplied', 'eventDelivery'].map((k) => {
      const x = rt[k];
      return [k, ...stat(summarize(typeof x === 'object' && x ? (x.samples ?? []) : []), 3)];
    });
    out.push(table(['round trip', 'n', 'mean', 'p95', 'max'], rows));
  }

  const samples = records(doc.sampleColumns, doc.samples);
  const runs = [...new Set(samples.map((s) => num(s.run)).filter((r): r is number => r !== null && r > 0))].sort((a, b) => a - b);
  const phaseStats = (run: number, phase: string) => {
    const xs = samples.filter((s) => s.run === run && s.phase === phase);
    return {
      cpu: summarize(xs.map((s) => num(s.cpuPct))),
      heap: summarize(xs.map((s) => num(s.heapMb))),
      rss: summarize(xs.map((s) => num(s.rssMb))),
      lag: summarize(xs.map((s) => num(s.edtLagMs))),
    };
  };
  if (runs.length > 0) {
    out.push('', '### Scenario: TAKX per phase (CPU % of one core, heap and RSS MB, means; EDT lag max ms)', '');
    const head = ['phase'];
    for (const r of runs) head.push(`run ${r} CPU`, `run ${r} heap`, `run ${r} RSS`, `run ${r} EDT lag`);
    const rows = SCENARIO_ORDER.map((ph) => {
      const cells = [ph];
      for (const r of runs) {
        const p = phaseStats(r, ph);
        cells.push(fmt(p.cpu.mean), fmt(p.heap.mean), fmt(p.rss.mean), fmt(p.lag.max, 0));
      }
      return cells;
    });
    out.push(table(head, rows));
    const scen = doc.scenario ?? [];
    if (scen.length > 0) {
      out.push('', '### Scenario: page metrics and leak check', '');
      const keys = ['load.driver', 'load.timeToConsistentMs', 'churn.eventsReceived', 'churn.batchCadenceMs', 'unsubscribed.eventsReceived', 'cleanup.timeToConsistentMs'];
      const rows = scen.map((s) => {
        const m = s.page?.metrics ?? {};
        return [String(s.run), ...keys.map((k) => (typeof m[k] === 'number' ? fmt(m[k] as number) : String(m[k] ?? ''))), fmt(num(s.closedHeapAfterGcMb)), fmt(num(s.closedAfterHeapAfterGcMb))];
      });
      out.push(table(['run', ...keys, 'closed heap after GC', 'closed-after heap after GC'], rows));
    }
  }

  const lat = records(doc.latencyColumns, doc.latencies);
  const pings = records(doc.pingColumns, doc.pings);
  const cmp = COMPARE_ORDER.filter((ph) => samples.some((s) => s.phase === ph));
  if (cmp.length > 0) {
    out.push('', '### React panel vs native Swing panel under the same load', '');
    const rows = cmp.map((ph) => {
      const p = phaseStats(0, ph);
      const panel = ph === 'compare-react' ? 'react' : ph === 'compare-native' ? 'native' : null;
      const ls = panel ? lat.filter((l) => l.phase === ph && l.panel === panel) : [];
      const sent = pings.filter((x) => x.phase === ph).length;
      const paint = summarize(ls.map((l) => num(l.paintMs)));
      const s1 = summarize(ls.map((l) => num(l.stage1Ms)).filter((x) => x !== null && x >= 0));
      const s2 = summarize(ls.map((l) => num(l.stage2Ms)).filter((x) => x !== null && x >= 0));
      return [ph, fmt(p.cpu.mean), fmt(p.heap.mean), fmt(p.rss.mean), fmt(p.lag.max, 0), panel ? `${paint.n}/${sent}` : `-/${sent}`,
        fmt(s1.mean), fmt(s2.mean), fmt(paint.mean), fmt(paint.p95), fmt(paint.max)];
    });
    out.push(table(['phase', 'CPU %', 'heap MB', 'RSS MB', 'EDT lag max', 'painted/sent', 'stage 1 mean', 'stage 2 mean', 'send->painted mean', 'p95', 'max'], rows));
    out.push('', 'Stages, ms after the send: React 1 = the batch reached the page, 2 = React committed; native 1 = TAKX notified the listener, 2 = the batch flushed.');
  }

  const t = doc.threading;
  if (t) out.push('', `Threading: the EDT waited on JavaFX ${String(t.edtFxWaits ?? '?')} time(s).`);
  return out.join('\n');
}

function main(files: string[]): number {
  if (files.length === 0) {
    console.error('usage: node --experimental-strip-types perf-table.ts <perf-run1.json> [...]');
    return 64;
  }
  const parts: string[] = [];
  for (const f of files) parts.push(tables(JSON.parse(readFileSync(f, 'utf-8')) as PerfDoc, f));
  console.log(parts.join('\n\n'));
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
