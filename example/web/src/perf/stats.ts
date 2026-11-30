// The Perf harness's maths (#103), shared by the page (latencyProbe.ts, scenario.ts) and the JSON-to-table script
// (scripts/perf-table.ts). Pure, with no imports, so `node --test` can load it without a bundler
// (test/stats.test.ts). Percentiles are nearest-rank, the same rule as PerfStats.java, so a check's detail and a
// table built from the raw JSON agree.

export interface Summary {
  n: number;
  mean: number | null;
  p50: number | null;
  p95: number | null;
  max: number | null;
  min: number | null;
  /** Sample standard deviation (n - 1); null below two samples. */
  sd: number | null;
}

/** Nearest-rank percentile of an ascending, non-empty list: the sample at rank ceil(p/100 * n). */
export function percentile(ascending: readonly number[], p: number): number {
  const n = ascending.length;
  if (n === 0) throw new Error('percentile of no samples');
  const rank = Math.min(n, Math.max(1, Math.ceil((p / 100) * n)));
  return ascending[rank - 1]!;
}

/** n, mean, p50, p95, max and min of the finite samples (nulls for none). */
export function summarize(samples: readonly (number | null | undefined)[]): Summary {
  const s = samples.filter((v): v is number => typeof v === 'number' && Number.isFinite(v)).sort((a, b) => a - b);
  if (s.length === 0) return { n: 0, mean: null, p50: null, p95: null, max: null, min: null, sd: null };
  const mean = s.reduce((a, b) => a + b, 0) / s.length;
  const sd = s.length < 2 ? null : Math.sqrt(s.reduce((a, v) => a + (v - mean) ** 2, 0) / (s.length - 1));
  return { n: s.length, mean, p50: percentile(s, 50), p95: percentile(s, 95), max: s[s.length - 1]!, min: s[0]!, sd };
}

/** Rounds for display: one decimal, no trailing ".0"; '' for null. */
export function fmt(v: number | null | undefined, digits = 1): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '';
  const f = 10 ** digits;
  return String(Math.round(v * f) / f);
}

/** The latency probe's title: `LAT-<epoch ms at send>` (LatencyTitle.java). */
export const PROBE_PREFIX = 'LAT-';

/** The send time a probe title carries, or 0 for any other title (LatencyTitle.sent). */
export function probeSent(title: string | null | undefined): number {
  if (typeof title !== 'string' || !title.startsWith(PROBE_PREFIX)) return 0;
  const digits = title.slice(PROBE_PREFIX.length);
  if (digits.length === 0 || digits.length > 20 || !/^[0-9]+$/.test(digits)) return 0;
  return Number(digits);
}

/** Mean gap between consecutive timestamps (a batch cadence), or null for fewer than two. */
export function meanGap(times: readonly number[]): number | null {
  if (times.length < 2) return null;
  return (times[times.length - 1]! - times[0]!) / (times.length - 1);
}
