// The JSON-to-table script (#103): example/web/scripts/perf-table.ts, on a small file of the schema PerfChecks.java
// writes. Every number in the tables is recomputed from the raw rows.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { tables, type PerfDoc } from '../scripts/perf-table.ts';

const doc: PerfDoc = {
  schema: 'takx-reactive-perf/1',
  set: 'perf',
  versions: { takxReactive: '0.1.0', runtime: '0.1.0', runtimeBuild: 'release', takx: '5.8.0' },
  machine: { os: 'Linux 6', arch: 'amd64', cpus: 8, java: 'Temurin 17' },
  config: { items: 100, hz: 1, pingMs: 1000 },
  roundTrips: { syncRead: { samples: [1, 2, 3, 4] }, queuedWrite: { samples: [0.5] }, queuedWriteApplied: { samples: [] }, eventDelivery: { samples: [2, 4] } },
  scenario: [{ run: 1, closedHeapAfterGcMb: 300, closedAfterHeapAfterGcMb: 310, page: { metrics: { 'load.driver': 'java-cot', 'churn.eventsReceived': 33, 'unsubscribed.eventsReceived': 0 } } }],
  threading: { edtFxWaits: 0 },
  sampleColumns: ['tMs', 'run', 'phase', 'cpuPct', 'heapMb', 'rssMb', 'edtLagMs'],
  samples: [
    [1, 1, 'idle', 10, 200, 900, 1],
    [2, 1, 'idle', 20, 210, 910, 3],
    [3, 1, 'churn', 50, 250, 950, 12],
    [4, 0, 'compare-react', 40, 260, 960, 5],
    [5, 0, 'compare-native', 30, 255, 955, 7],
    [6, 0, 'compare-none', 25, 250, 950, null],
  ],
  latencyColumns: ['run', 'phase', 'panel', 'sentMs', 'stage1Ms', 'stage2Ms', 'paintMs', 'batches'],
  latencies: [
    [0, 'compare-react', 'react', 1, 100, 120, 150, 1],
    [0, 'compare-react', 'react', 2, 200, 220, 250, 2],
    [0, 'compare-native', 'native', 3, 5, 110, 130, 1],
    [0, 'compare-native', 'react', 4, 1, 1, 9999, 1], // another panel's sample in the native phase: not counted
  ],
  pingColumns: ['run', 'phase', 'sentMs'],
  pings: [[0, 'compare-react', 1], [0, 'compare-react', 2], [0, 'compare-react', 3], [0, 'compare-native', 3]],
};

test('round trips are summarized from the raw samples', () => {
  const md = tables(doc, 't');
  assert.match(md, /\| syncRead \| 4 \| 2\.5 \| 4 \| 4 \|/);
  assert.match(md, /\| queuedWriteApplied \| 0 \|  \|  \|  \|/);
  assert.match(md, /\| eventDelivery \| 2 \| 3 \| 4 \| 4 \|/);
});

test('scenario phases average the samples of each run and phase', () => {
  const md = tables(doc, 't');
  // idle: CPU (10+20)/2, heap 205, RSS 905, EDT lag max 3
  assert.match(md, /\| idle \| 15 \| 205 \| 905 \| 3 \|/);
  assert.match(md, /\| churn \| 50 \| 250 \| 950 \| 12 \|/);
  assert.match(md, /\| 1 \| java-cot \|  \| 33 \|  \| 0 \|  \| 300 \| 310 \|/);
});

test('the comparison counts only the phase panel\'s samples, and pings sent in that phase', () => {
  const md = tables(doc, 't');
  assert.match(md, /\| compare-react \| 40 \| 260 \| 960 \| 5 \| 2\/3 \| 150 \| 170 \| 200 \| 250 \| 250 \|/);
  assert.match(md, /\| compare-native \| 30 \| 255 \| 955 \| 7 \| 1\/1 \| 5 \| 110 \| 130 \| 130 \| 130 \|/);
  assert.match(md, /\| compare-none \| 25 \| 250 \| 950 \|  \| -\/0 \|/);
  assert.match(md, /waited on JavaFX 0 time/);
});

test('refuses another schema', () => {
  assert.throws(() => tables({ ...doc, schema: 'other' }), /schema other/);
});

test('runs as a script on files', () => {
  const dir = mkdtempSync(join(tmpdir(), 'perf-table-'));
  const f = join(dir, 'perf-run1.json');
  writeFileSync(f, JSON.stringify(doc));
  const script = fileURLToPath(new URL('../scripts/perf-table.ts', import.meta.url));
  const out = execFileSync(process.execPath, ['--experimental-strip-types', '--disable-warning=ExperimentalWarning', script, f], { encoding: 'utf-8' });
  assert.match(out, /## .*perf-run1\.json/);
  assert.match(out, /\| syncRead \| 4 \|/);
});
