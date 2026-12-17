// TEMPORARY diagnostic for #175: times the suspect operations on the Windows runner. Not merged.
import { spawnSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { it } from 'vitest';
import { runPreflight } from '../src/preflight';
import { probeJava, probeNode } from '../src/preflight/toolchain';
import { writePluginJar, writeRuntimeJar } from './fixtures/runtimeJar';
import { makeFakeJdk, makeFakeNodeBin } from './fixtures/toolchain';
import { freePort, makeFakeTakx, tempDir, TEMP_ROOT, ephemeralPort } from './testkit';
import { TEST_ROOT_ENV } from '../src/lib/takxHome';

function t(label: string, n: number, f: () => unknown) {
  const ds: number[] = [];
  for (let i = 0; i < n; i++) { const s = performance.now(); f(); ds.push(performance.now() - s); }
  ds.sort((a, b) => a - b);
  process.stderr.write(`\n` + `DIAG ${label}: n=${n} min=${ds[0]!.toFixed(1)} med=${ds[n >> 1]!.toFixed(1)} max=${ds[n - 1]!.toFixed(1)} ms\n`);
}

it('diag #175', { timeout: 300_000 }, async () => {
  t('freePort (spawnSync node)', 10, () => freePort());
  { const ds: number[] = []; for (let i = 0; i < 10; i++) { const s = performance.now(); await ephemeralPort(); ds.push(performance.now() - s); } process.stderr.write(`\n` + `DIAG ephemeralPort max=${Math.max(...ds).toFixed(1)}\n`); }
  t('makeFakeTakx', 10, () => makeFakeTakx());
  t('makeFakeJdk', 10, () => makeFakeJdk());
  t('makeFakeNodeBin', 10, () => makeFakeNodeBin());
  t('probeJava fresh fake jdk', 10, () => probeJava({ JAVA_HOME: makeFakeJdk(), PATH: '' }, 'linux'));
  const jdk = makeFakeJdk();
  t('probeJava same fake jdk', 10, () => probeJava({ JAVA_HOME: jdk, PATH: '' }, 'linux'));
  t('probeNode fresh fake node', 10, () => probeNode({ PATH: makeFakeNodeBin() }, 'linux'));
  t('spawnSync process.execPath -e 0', 5, () => spawnSync(process.execPath, ['-e', '0']));
  const d = tempDir();
  let i = 0;
  t('write+read fresh jar', 20, () => { const p = writeRuntimeJar(d, { name: `r${i++}.jar` }); readFileSync(p); });
  t('write+read fresh non-zip .jar', 20, () => { const p = join(d, `b${i++}.jar`); writeFileSync(p, 'nope'); readFileSync(p); });
  const { makeProject } = await import('./testkit');
  for (let k = 0; k < 5; k++) {
    const takx = makeFakeTakx(); writeRuntimeJar(takx.pluginsDir);
    const env = { PATH: makeFakeNodeBin(), JAVA_HOME: makeFakeJdk(), TAKX_HOME: takx.home, [TEST_ROOT_ENV]: TEMP_ROOT };
    const s0 = performance.now(); const root = makeProject({ config: { devPort: await ephemeralPort() }, files: { 'gradle.properties': 'takxReactive.version=0.1.0\n', 'web/package.json': '{}', 'web/vite.config.ts': "export default { base: './' }" } });
    const s = performance.now(); await runPreflight({ cwd: root, env, platform: 'linux' }); process.stderr.write(`\nDIAG makeProject ${(s - s0).toFixed(1)} ms; runPreflight in project #${k}: ${(performance.now() - s).toFixed(1)} ms\n`);
  }
  for (let k = 0; k < 8; k++) {
    const takx = makeFakeTakx(); writeRuntimeJar(takx.pluginsDir); writePluginJar(takx.pluginsDir, 'plugin.other-1.0.0.jar');
    const env = { PATH: makeFakeNodeBin(), JAVA_HOME: makeFakeJdk(), TAKX_HOME: takx.home, [TEST_ROOT_ENV]: TEMP_ROOT };
    const s = performance.now(); await runPreflight({ cwd: tempDir(), env, platform: 'linux' }); process.stderr.write(`\n` + `DIAG runPreflight fresh machine #${k}: ${(performance.now() - s).toFixed(1)} ms\n`);
    const s2 = performance.now(); await runPreflight({ cwd: tempDir(), env, platform: 'linux' }); process.stderr.write(`\n` + `DIAG runPreflight same machine #${k}: ${(performance.now() - s2).toFixed(1)} ms\n`);
  }
});
