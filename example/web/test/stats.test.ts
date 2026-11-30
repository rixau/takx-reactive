// The Perf harness's maths (#103): example/web/src/perf/stats.ts. Same cases as PerfStatsTest.java.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fmt, meanGap, percentile, probeSent, summarize } from '../src/perf/stats.ts';

test('nearest-rank percentiles', () => {
  const s = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10];
  assert.equal(percentile(s, 50), 5);
  assert.equal(percentile(s, 95), 10);
  assert.equal(percentile(s, 90), 9);
  assert.equal(percentile([7], 95), 7);
  assert.throws(() => percentile([], 50));
});

test('summarize sorts, skips non-finite samples and handles none', () => {
  const s = summarize([3, 1, null, Number.NaN, 2, undefined, 4]);
  assert.deepEqual({ ...s, sd: Math.round(s.sd! * 1000) / 1000 }, { n: 4, mean: 2.5, p50: 2, p95: 4, max: 4, min: 1, sd: 1.291 });
  assert.equal(summarize([5]).sd, null);
  assert.deepEqual(summarize([]), { n: 0, mean: null, p50: null, p95: null, max: null, min: null, sd: null });
  // 20 samples: p95 is the 19th.
  const twenty = Array.from({ length: 20 }, (_, i) => i + 1);
  assert.equal(summarize(twenty).p95, 19);
});

test('probe titles carry the send time', () => {
  assert.equal(probeSent('LAT-1732990000123'), 1732990000123);
  assert.equal(probeSent('LAT-0'), 0);
  for (const t of ['LAT-', 'LAT-12a', 'PERF 1', 'lat-5', null, undefined, 'LAT-123456789012345678901']) assert.equal(probeSent(t), 0);
});

test('fmt and meanGap', () => {
  assert.equal(fmt(1.25), '1.3');
  assert.equal(fmt(2), '2');
  assert.equal(fmt(null), '');
  assert.equal(fmt(0.12345, 3), '0.123');
  assert.equal(meanGap([0, 300, 600, 900]), 300);
  assert.equal(meanGap([5]), null);
});
