// Tables for perf-results/<version>/jars.json and openjfx-unpack.jsonl (#106). Run by regen.sh.
//   node --experimental-strip-types perf-results/extra-tables.ts <dir>
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fmt, summarize } from '../example/web/src/perf/stats.ts';

const dir = process.argv[2]!;
const mb = (b?: number) => (typeof b === 'number' ? fmt(b / 1e6) : '');
const line = (c: string[]) => `| ${c.join(' | ')} |`;
const jars = JSON.parse(readFileSync(join(dir, 'jars.json'), 'utf-8')) as { jars: { name: string; bytes?: number; contentsBytes?: number }[] };
const out = ['### Jar sizes (MB, 10^6 bytes)', '', line(['jar', 'on disk', 'uncompressed contents']), line(['---', '---', '---'])];
for (const j of jars.jars) out.push(line([j.name.trim().startsWith('of which') ? `&nbsp;&nbsp;${j.name.trim()}` : j.name, mb(j.bytes), mb(j.contentsBytes)]));

type U = { run: number; cache?: string; cacheMb?: number; r?: { totalMs: number; libs: Record<string, number> } };
const rows = readFileSync(join(dir, 'openjfx-unpack.jsonl'), 'utf-8').split('\n').filter(Boolean).map((l) => JSON.parse(l) as U);
out.push('', '### OpenJFX native libraries: load time with and without the cache (ms, one JVM start each)', '');
out.push(line(['cache', 'n', 'mean', 'median', 'p95', 'sd', 'of which libjfxwebkit.so, mean']), line(['---', '---', '---', '---', '---', '---', '---']));
for (const c of ['cold', 'warm']) {
  const xs = rows.filter((r) => r.cache === c && r.r);
  const s = summarize(xs.map((r) => r.r!.totalMs));
  out.push(line([c === 'cold' ? 'cold (no cache: unpack and load)' : 'warm (cache present: check and load)', String(s.n), fmt(s.mean, 0), fmt(s.p50, 0), fmt(s.p95, 0), fmt(s.sd, 0), fmt(summarize(xs.map((r) => r.r!.libs.jfxwebkit)).mean, 0)]));
}
const cache = summarize(rows.filter((r) => typeof r.cacheMb === 'number').map((r) => r.cacheMb!));
out.push('', `Cache written: ${fmt(cache.mean, 0)} MiB (du -sm, n=${cache.n}).`);
console.log(out.join('\n'));
