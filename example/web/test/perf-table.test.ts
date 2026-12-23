// The JSON-to-table script (#103): example/web/scripts/perf-table.ts, on small files of the schema PerfChecks.java
// writes. Every number in the tables is recomputed from the raw rows.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { batchStats, cpuCosts, deadlineSummary, footprints, loadSummary, pairedCosts, pingAccount, slope, tables, type PerfDoc } from '../scripts/perf-table.ts';

const doc: PerfDoc = {
  schema: 'takx-reactive-perf/2',
  set: 'perf',
  versions: { takxReactive: '0.1.0', runtime: '0.1.0', runtimeBuild: 'release', takx: '5.8.0' },
  machine: { os: 'Linux 6', arch: 'amd64', cpus: 8, java: 'Temurin 17' },
  config: { items: 100, hz: 1, pingMs: 1000, sampleMs: 1000 },
  sampleIntervalMs: 1000,
  paintPoint: 'edt-paint-pass',
  paintPointText: 'end of the EDT paint pass',
  roundTrips: { syncRead: { samples: [1, 2, 3, 4] }, queuedWrite: { samples: [0.5] }, queuedWriteApplied: { samples: [] }, eventDelivery: { samples: [2, 4] } },
  scenario: [{ run: 1, closedSettled: { heapAfterGcMb: 300, rssMb: 2000 }, closedAfterSettled: { heapAfterGcMb: 310, rssMb: 2100 }, page: { metrics: { 'load.driver': 'java-cot', 'churn.eventsReceived': 33, 'unsubscribed.eventsReceived': 0 } } }],
  compare: {
    phases: [
      { rep: 1, phase: 'compare-react', before: { heapAfterGcMb: 300, rssMb: 2000, nonHeapRssMb: 1000 }, after: { heapAfterGcMb: 310, rssMb: 2050, nonHeapRssMb: 1020 } },
      { rep: 2, phase: 'compare-react', before: { heapAfterGcMb: 300, rssMb: 2000, nonHeapRssMb: 1000 }, after: { heapAfterGcMb: 320, rssMb: 2030, nonHeapRssMb: 1040 } },
      { rep: 1, phase: 'compare-native', before: { heapAfterGcMb: 300, rssMb: 2000 }, after: { heapAfterGcMb: 302, rssMb: 2010 } },
    ],
  },
  leak: { heapVerdict: 'levels off', rssVerdict: 'levels off', rssThresholdMb: 128 },
  threading: { edtFxWaits: 0 },
  sampleColumns: ['tMs', 'durMs', 'run', 'phase', 'cpuPct', 'heapMb', 'rssMb', 'edtLagMs'],
  samples: [
    [1, 1000, 1, 'idle', 10, 200, 900, 1],
    [2, 1000, 1, 'idle', 20, 210, 910, 3],
    [3, 200, 1, 'idle', 900, 210, 910, 99], // a short tail sample: not in CPU or lag statistics
    [4, 1000, 1, '~gc-closed', 400, 210, 910, 50], // a transition: left out
    [5, 1000, 1, 'churn', 50, 250, 950, 12],
    [6, 1000, 1, 'compare-react', 40, 260, 960, 5],
    [7, 1000, 2, 'compare-react', 60, 260, 960, 5],
    [8, 1000, 1, 'compare-native', 30, 255, 955, 7],
    [9, 1000, 1, 'compare-none', 25, 250, 950, null],
  ],
  latencyColumns: ['run', 'phase', 'panel', 'sentMs', 'stage1Ms', 'stage2Ms', 'stage3Ms', 'paintMs', 'batches'],
  latencies: [
    [1, 'compare-react', 'react', 1, 100, 120, 140, 150, 1],
    [1, 'compare-react', 'react', 2, 200, 220, 240, 250, 2],
    [1, 'compare-native', 'native', 3, 5, 110, -1, 130, 1],
    [1, 'compare-native', 'react', 4, 1, 1, 1, 9999, 1], // another panel's sample in the native phase: not counted
    [1, '~setup-compare-native', 'native', 5, 1, 1, -1, 800, 1], // a setup paint: not counted
  ],
  pingColumns: ['run', 'phase', 'sentMs'],
  pings: [[1, 'compare-react', 1], [1, 'compare-react', 2], [1, 'compare-react', 3], [1, 'compare-native', 3]],
};

test('round trips are summarized from the raw samples, with median and sd', () => {
  const md = tables(doc, ['t']);
  assert.match(md, /\| syncRead \| 4 \| 2\.5 \| 2 \| 4 \| 1\.291 \|/);
  assert.match(md, /\| queuedWriteApplied \| 0 \|  \|  \|  \|  \|/);
});

test('scenario CPU leaves out transitions and short tail samples', () => {
  const md = tables(doc, ['t']);
  // idle: (10+20)/2, median 10, p95 20, sd 7.1; EDT lag max 3 (not the tail's 99)
  assert.match(md, /\| idle \| 1 \| 2 \| 15 \| 10 \| 20 \| 7\.1 \| 3 \|/);
  assert.doesNotMatch(md, /~gc-closed/);
  assert.match(md, /\| 1 \| java-cot \|  \| 33 \|  \| 0 \|  \| 300 \| 2000 \| 310 \| 2100 \|  \|/);
  assert.match(md, /Java heap levels off; RSS outside the heap levels off/);
});

test('the comparison reports per-rep memory deltas and only the phase panel\'s paints', () => {
  const md = tables(doc, ['t']);
  // CPU leaves out repetition 1 (warm-up): react keeps only its rep-2 sample, native has none left
  assert.match(md, /\| compare-react \| 2 \| 60 \| 60 \| 60 \|  \| 15 ± 7\.1 \(n=2\) \| 30 ± 14\.1 \(n=2\) \| 40 ± 14\.1 \(n=2\) \|/);
  assert.match(md, /\| compare-native \| 1 \|  \|  \|  \|  \| 2 \(n=1\) \|  \| 10 \(n=1\) \|/);
  assert.match(md, /\| react \| 2\/3 \| 2 \| 200 \| 150 \| 250 \| 70\.7 \| 250 \| 150 \| 170 \| 190 \|/);
  assert.match(md, /\| native \| 1\/1 \| 1 \| 130 \| 130 \| 130 \|  \| 130 \| 5 \| 110 \|  \|/);
  assert.match(md, /"Painted": end of the EDT paint pass/);
});

test('several files are pooled', () => {
  const md = tables([doc, doc], ['a', 'b']);
  assert.match(md, /## 2 file\(s\): a, b/);
  assert.match(md, /\| syncRead \| 8 \| 2\.5 \|/);
  assert.match(md, /\| react \| 4\/6 \|/);
});

test('a scenario phase with fewer than two full samples is left blank and named', () => {
  const md = tables(doc, ['t']);
  // churn has one full sample (50 %): no statistics, listed under the table
  assert.match(md, /\| churn \| 1 \| 1 \|  \|  \|  \|  \|  \|/);
  assert.match(md, /Left out: churn \(n=1: 50 %\)/);
});

test("each panel's footprint is its settled start less the no-panel phase's, per repetition", () => {
  const d: PerfDoc = {
    ...doc,
    compare: {
      phases: [
        { rep: 1, phase: 'compare-none', before: { heapAfterGcMb: 300, rssMb: 2000, nonHeapRssMb: 1000 } },
        { rep: 1, phase: 'compare-react', before: { heapAfterGcMb: 303, rssMb: 2060, nonHeapRssMb: 1020 } },
        { rep: 1, phase: 'compare-native', before: { heapAfterGcMb: 301, rssMb: 2100, nonHeapRssMb: 1050 } },
        { rep: 2, phase: 'compare-native', before: { heapAfterGcMb: 301, rssMb: 2140, nonHeapRssMb: 1070 } },
        { rep: 2, phase: 'compare-react', before: { heapAfterGcMb: 303, rssMb: 2080, nonHeapRssMb: 1030 } },
        { rep: 2, phase: 'compare-none', before: { heapAfterGcMb: 300, rssMb: 2020, nonHeapRssMb: 1010 } },
        { rep: 3, phase: 'compare-react', before: { heapAfterGcMb: 1, rssMb: 1 } }, // no none phase in rep 3: skipped
      ],
    },
  };
  const fp = footprints([d]);
  assert.deepEqual(fp.map((f) => [f.panel, f.rep, f.heap, f.nonHeap, f.rss]), [
    ['react', 1, 3, 20, 60], ['native', 1, 1, 50, 100], ['react', 2, 3, 20, 60], ['native', 2, 1, 60, 120],
  ]);
  const md = tables(d, ['t']);
  assert.match(md, /\| react \| 2 \| 3 ± 0 \(n=2\) \| 20 ± 0 \(n=2\) \| 60 ± 0 \(n=2\) \|/);
  assert.match(md, /\| native \| 2 \| 1 ± 0 \(n=2\) \| 55 ± 7\.1 \(n=2\) \| 110 ± 14\.1 \(n=2\) \|/);
});

test('the by-load summary pools each load\'s files', () => {
  const md = loadSummary([{ label: '100 @ 1 Hz', docs: [doc, doc] }, { label: 'quiet', docs: [doc] }]);
  assert.match(md, /\| 100 @ 1 Hz \| react \| 4\/6 \| 4 \| 200 \| 150 \| 250 \| 57\.7 \| 250 \|/);
  assert.match(md, /\| quiet \| native \| 1\/1 \| 1 \| 130 \|/);
  assert.match(md, /\| quiet \| react \| 1 \| 60 \| 60 \| 60 \|  \|/);
  assert.throws(() => loadSummary([{ label: 'x', docs: [{ ...doc, schema: 'nope' }] }]), /x: schema nope/);
});

test('CPU cost is paired per repetition, with the warm-up repetition left out', () => {
  const S = (t: number, rep: number, phase: string, cpu: number) => [t, 1000, rep, phase, cpu, 1, 1, 0];
  const d: PerfDoc = {
    ...doc,
    samples: [
      S(1, 1, 'compare-none', 90), S(2, 1, 'compare-react', 95), S(3, 1, 'compare-native', 92), // warm-up: left out
      S(4, 2, 'compare-native', 30), S(5, 2, 'compare-native', 34), S(6, 2, 'compare-react', 40), S(7, 2, 'compare-none', 20),
      S(8, 3, 'compare-none', 10), S(9, 3, 'compare-react', 30), S(10, 3, 'compare-native', 18),
    ],
  };
  assert.deepEqual(cpuCosts([d]).map((k) => [k.panel, k.rep, k.cost]), [['react', 2, 20], ['native', 2, 12], ['react', 3, 20], ['native', 3, 8]]);
  const md = tables(d, ['t']);
  assert.match(md, /CPU cost per panel, paired by repetition .*: react 20 ± 0 \(n=2\); native 10 ± 2\.8 \(n=2\)\./);
  assert.match(loadSummary([{ label: 'L', docs: [d] }]), /\| L \| native \| 2 \| 10 \| 2\.8 \| 8 \| 12 \|/);
});

test('the leak line gives the growth per run, not only the verdict', () => {
  const d: PerfDoc = { ...doc, scenario: [1, 2, 3].map((run) => ({ run, closedAfterSettled: { heapAfterGcMb: 334 + run * 0.75, nonHeapRssMb: 1300 + run * 10 } })) };
  assert.match(tables(d, ['t']), /Leak check \(t\): heap after GC 334\.8 → 335\.5 → 336\.3 MB \(per run 0\.75, 0\.75\); RSS outside the heap 1310 → 1320 → 1330 MB \(per run 10, 10\)\. The harness's verdict, against its thresholds only/);
});

test('provenance from the file is printed under the heading', () => {
  const d: PerfDoc = { ...doc, provenance: { commit: 'c7a0d3ba9045', exampleBuild: 'perf', display: 'real :0', jarsSha256: { 'a.jar': 'b8240c503017730434a3' } } };
  assert.match(tables(d, ['t']), /commit c7a0d3b, example perf, display real :0; jars a\.jar b8240c503017\./);
});

test('refuses another schema', () => {
  assert.throws(() => tables({ ...doc, schema: 'takx-reactive-perf/1' }), /schema takx-reactive-perf\/1/);
});

test('runs as a script on files', () => {
  const dir = mkdtempSync(join(tmpdir(), 'perf-table-'));
  const f = join(dir, 'perf-run1.json');
  writeFileSync(f, JSON.stringify(doc));
  const script = fileURLToPath(new URL('../scripts/perf-table.ts', import.meta.url));
  const out = execFileSync(process.execPath, ['--experimental-strip-types', '--disable-warning=ExperimentalWarning', script, f, f], { encoding: 'utf-8' });
  assert.match(out, /## 2 file\(s\): .*perf-run1\.json/);
  assert.match(out, /\| syncRead \| 8 \|/);
});

// --- #382: the bridge stress sets (schema /3)

const stressDoc: PerfDoc = {
  schema: 'takx-reactive-perf/3',
  set: 'perf-deadline',
  config: { items: 100, hz: 1, pingMs: 1300, sampleMs: 1000 },
  sampleIntervalMs: 1000,
  sampleColumns: ['tMs', 'durMs', 'run', 'phase', 'cpuPct', 'heapMb', 'rssMb', 'edtLagMs'],
  samples: [
    [1, 1000, 1, 'deadline-none', 90, 1, 1, 1], // repetition 1: warm-up, left out of CPU
    [2, 1000, 1, 'deadline-react', 10, 1, 1, 1],
    [3, 1000, 2, 'deadline-none', 20, 1, 1, 1],
    [4, 1000, 2, 'deadline-react', 30, 1, 1, 4],
    [5, 1000, 3, 'deadline-none', 20, 1, 1, 1],
    [6, 1000, 3, 'deadline-react', 26, 1, 1, 2],
  ],
  latencyColumns: ['run', 'phase', 'panel', 'sentMs', 'stage1Ms', 'stage2Ms', 'stage3Ms', 'paintMs', 'batches'],
  latencies: [
    [2, 'deadline-react', 'react', 1000, 100, 110, 120, 200, 1],
    [2, 'deadline-react', 'react', 3000, 100, 110, 120, 100, 2],
  ],
  pingColumns: ['run', 'phase', 'sentMs', 'dueMs'],
  pings: [[2, 'deadline-react', 1000, 990], [2, 'deadline-react', 2000, 2000], [2, 'deadline-react', 3000, 2990]],
  batchColumns: ['run', 'phase', 'atMs', 'items'],
  batches: [[2, 'deadline-react', 0, 10], [2, 'deadline-react', 300, 20], [2, 'deadline-react', 900, 30], [3, 'deadline-react', 50, 40]],
  tickColumns: ['dueMs', 'startMs', 'endMs', 'items'],
  ticks: [[0, 5, 800, 100], [1000, 1015, 1800, 100]],
  stress: {
    batchTiming: { debounceMs: 100, libraryDeadlineMs: 300, deadlineMs: 150, overridden: true },
    deadline: { phases: [{ rep: 2, phase: 'deadline-react', startMs: 0, endMs: 9000, batches: 3 }, { rep: 3, phase: 'deadline-react', startMs: 0, endMs: 9000, batches: 1 }] },
  },
};

test('stress: paired CPU cost, batch cadence and the ping account come from the raw rows', () => {
  assert.deepEqual(pairedCosts([stressDoc], 'deadline-none', 'deadline-react'), [10, 6]);
  const b = batchStats([stressDoc], 'deadline-react');
  assert.deepEqual(b.gaps, [300, 600]);
  assert.deepEqual(b.perPhase, [3, 1]);
  assert.deepEqual(b.perSecond.map((x) => Math.round(x * 900) / 900), [1 / 3, 1 / 9].map((x) => Math.round(x * 900) / 900));
  const a = pingAccount([stressDoc], 'deadline-react');
  assert.equal(a.sent, 3);
  assert.equal(a.delivered, 2);
  assert.equal(a.coalesced, 1, 'a file from before #390: sent - delivered');
  assert.equal(a.counted, false);
  assert.equal(a.lost, null, 'a file from before #390 does not count lost pings');
  assert.equal(a.late.mean, 20 / 3);
  assert.equal(slope([0, 1, 2], [10, 8, 6]), -2);
  assert.equal(slope([1], [1]), null);
});

test('stress: the ping account uses the session\'s counted coalesced and lost pings (#390)', () => {
  // The same rows, as a session after #390 wrote them: of the 1 ping that didn't reach the page, PingAccount found no
  // evidence of coalescing, so it is lost, not "sent - delivered" coalesced.
  const counted: PerfDoc = { ...stressDoc, stress: { ...stressDoc.stress, deadline: { ...stressDoc.stress!.deadline, pingsCoalesced: 0, pingsLost: 1 } } };
  const a = pingAccount([counted], 'deadline-react');
  assert.equal(a.counted, true);
  assert.equal(a.coalesced, 0);
  assert.equal(a.lost, 1);
  assert.match(tables(counted, ['s']), /\| 3 \| 2 \| 0 \| 1 \| 2 \| 150 \| 100 \| 200 \| 200 \| 70\.7 \| 6\.7 \| 10 \|/);
  // Pooled with a file that lacks the counts, the pool falls back to sent - delivered, labelled.
  assert.equal(pingAccount([counted, stressDoc], 'deadline-react').counted, false);
});

test('stress: per-file tables and the deadline summary', () => {
  const md = tables(stressDoc, ['s']);
  assert.match(md, /deadline 150 ms \(library 300 ms, set for the session\)/);
  assert.match(md, /\| 2 \| 10 \| 5 \| 15 \| 15 \| 800 \| 800 \| 800 \|/); // load periods
  assert.match(md, /\| 3 \| 2 \| 1 \(sent − delivered: file from before #390\) \| not counted \(file from before #390\) \| 2 \| 150 \| 100 \| 200 \| 200 \| 70\.7 \| 6\.7 \| 10 \|/); // pings
  assert.match(md, /CPU cost of the React panel, paired by repetition: 8 ± 2\.8 \(n=2\)/);
  const sum = deadlineSummary([{ label: '150 @ 100', docs: [stressDoc] }]);
  assert.match(sum, /\| 150 @ 100 \| 150 \| 450 \| 150 \| 100 \| 200 \| 2 \| 8 ± 2\.8 \(n=2\) \| 20 \| 25 \| 2\/3 \|/);
});

test('stress: soak, hidden, bulk and reload sections', () => {
  const d: PerfDoc = {
    schema: 'takx-reactive-perf/3',
    samples: [],
    stress: {
      soak: { startMs: 0, endMs: 300000, checkpoints: [{ atS: 0, heapAfterGcMb: 100, nonHeapRssMb: 1000, rssMb: 2000, painted: 0, pageAnswered: true },
        { atS: 60, heapAfterGcMb: 101, nonHeapRssMb: 1010, rssMb: 2010, painted: 46, pageAnswered: true },
        { atS: 120, heapAfterGcMb: 102, nonHeapRssMb: 1010, rssMb: 2010, painted: 46, pageAnswered: true }] },
      hidden: { reopen: [{ rep: 1, ticksEmitted: 200, ticksReceived: 200, inOrder: true, droppedWhilePaused: 0, firstTickAfterShownMs: 40, lastTickAfterShownMs: 60, storeWholeAfterShownMs: 300, storeWhole: true }] },
      bulk: [{ rep: 1, items: 501, removed: 501, removeCallMs: 80, firstBatchMs: 190, timeToEmptyMs: 260, batches: 1, removalBatches: 1, removedItems: 501, takxLeft: 0, storeWhole: true }],
      reload: { countUnsubscribed: 0, countSubscribed: 1, countAfterUnsubscribe: 0, reloads: [{ reload: 1, injections: 1, countAfterReload: 0, countSubscribed: 1, active: true, batches: 9 }] },
    },
  };
  const md = tables(d, ['x']);
  assert.match(md, /heap after GC 1 \(1 without the first checkpoint\)/);
  assert.match(md, /RSS outside the heap 5 \(0\)/);
  assert.match(md, /\| 1 \| 200 \| 200 \| true \| 0 \| 40 \| 60 \| 300 \| true \|/);
  assert.match(md, /\| 1 \| 501 \| 501 \| 80 \| 190 \| 260 \| 1 \| 1 \| 501 \| 0 \| true \|/);
  assert.match(md, /stream start count 0 unsubscribed, 1 subscribed, 0 after the last unmount/);
});

test('reads 0.1.0 files (schema /2) unchanged', () => {
  assert.doesNotThrow(() => tables(doc, ['t']));
  assert.doesNotMatch(tables(doc, ['t']), /Load periods|Soak|Bulk/);
});
