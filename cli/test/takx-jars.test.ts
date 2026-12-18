import { execFileSync, spawnSync } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { takxShippedJarNames } from '../src/lib/jarCheck';
import { CLI_DIR, tempDir } from './testkit';

// The TAKX jar list that takx-reactive.gradle's jar guard reads where there is no TAKX install (#88, #140;
// #88, #112). It describes TAKX's internals, so it is
// private: it lives on the takx-5.8.0 release of rixau/tak-ci-resources and never in this repo or an npm package.
// Everything here uses synthetic jars ("fake-takx-*"), never TAKX's real names.
const REPO = join(CLI_DIR, '..');

function tracked(): string[] {
  return execFileSync('git', ['ls-files', '-z'], { cwd: REPO, encoding: 'utf-8' }).split('\0').filter(Boolean);
}

describe('the TAKX jar list', () => {
  it('is not in the repo: no list file, and no list line naming anything but a synthetic jar', () => {
    const files = tracked();
    expect(files.filter((f) => /takx-jars-[^/]*\.txt$/.test(f))).toEqual([]);
    expect(files.filter((f) => f.startsWith('cli/src/templates/') && f.includes('/gradle/takx-reactive/'))).toEqual([]);
    const leaks: string[] = [];
    for (const f of files) {
      const buf = readFileSync(join(REPO, f));
      if (buf.includes(0)) continue;
      // A list line ("jar <name>.jar" at the start of a line): only the synthetic jars tests use, and the compile jars
      // (public: build.gradle names them), may appear.
      for (const m of buf.toString('utf-8').matchAll(/^jar (\S+\.jar)$/gm)) {
        if (!/^(fake-|platform-|takkernel-(engine|shared)-)/.test(m[1]!)) leaks.push(`${f}: a jar line of ${m[1]!.length} chars`);
      }
    }
    expect(leaks).toEqual([]);
  });

  it('is downloaded from the private release with its sha256 pinned, like the compile jars', () => {
    const script = readFileSync(join(REPO, 'scripts/download-takx-jar.sh'), 'utf-8');
    // The repo and tag are arguments since #263; these are the defaults every caller here relies on.
    expect(script).toMatch(/^DEFAULT_REPO="rixau\/tak-ci-resources"$/m);
    expect(script).toMatch(/^DEFAULT_TAG="takx-5\.8\.0"$/m);
    expect(script).toMatch(/^REPO="\$\{TAKX_RESOURCES_REPO:-\$\{DEFAULT_REPO\}\}"$/m);
    expect(script).toMatch(/^TAG="\$\{TAKX_RESOURCES_TAG:-\$\{DEFAULT_TAG\}\}"$/m);
    expect(script).toMatch(/^LIST="takx-jars-5\.8\.0\.txt [0-9a-f]{64}"$/m);
    // The takx-reactive Gradle plugin reads it (#262, #265): takxReactive.takxJarList, then TAKX_JAR_LIST.
    const plugin = readFileSync(join(REPO, 'gradle-plugin/src/main/java/dev/atakreactive/takx/gradle/TakxReactivePlugin.java'), 'utf-8');
    expect(plugin).toContain('setting(project, "takxReactive.takxJarList")');
    expect(plugin).toContain('providers.environmentVariable("TAKX_JAR_LIST")');
  });

  // The generator reads an install with bash and unzip; Windows CI runs the rest.
  it.skipIf(process.platform === 'win32')('is generated from an install: version, jar names and directory prefixes only', () => {
    const t = tempDir('takx-jar-list-');
    const install = join(t, 'TAKX');
    const zip = (jar: string, files: Record<string, string>) => {
      const d = join(t, 'src', jar.replaceAll('/', '_'));
      for (const [p, c] of Object.entries(files)) {
        mkdirSync(join(d, p, '..'), { recursive: true });
        writeFileSync(join(d, p), c);
      }
      mkdirSync(join(install, jar, '..'), { recursive: true });
      execFileSync('zip', ['-qrX', join(install, jar), '.'], { cwd: d });
    };
    zip('load/platform-5.8.0.jar', { 'META-INF/MANIFEST.MF': 'Manifest-Version: 1.0\nImplementation-Version: 5.8.0\n', 'fake/takx/api/Api.class': 'x' });
    zip('modules/x/y/fake-takx-core-1.0.jar', {
      'META-INF/MANIFEST.MF': 'Manifest-Version: 1.0\n',
      'module-info.class': 'x',
      'fake/takx/core/A.class': 'x',
      'fake/takx/core/inner/B.class': 'x',
      'fake/takx/core/res/deep/data.bin': 'x',
      'icons/x.png': 'x',
      'LICENSE.txt': 'x',
    });
    zip('modules/x/fake-takx-empty-1.0.jar', { 'META-INF/MANIFEST.MF': 'Manifest-Version: 1.0\n' });
    const out = join(t, 'out/list.txt');
    const gen = join(REPO, 'scripts/generate-takx-jar-manifest.sh');
    const r = spawnSync('bash', [gen, install, '--out', out], { encoding: 'utf-8' });
    expect(r.status, r.stderr).toBe(0);
    const body = readFileSync(out, 'utf-8').split('\n').filter((l) => l && !l.startsWith('#'));
    expect(body).toEqual([
      'takx-version 5.8.0',
      'jar platform-5.8.0.jar',
      ' fake/takx/api/',
      'jar fake-takx-empty-1.0.jar',
      'jar fake-takx-core-1.0.jar',
      ' fake/takx/core/',
      ' fake/takx/core/inner/',
      ' fake/takx/core/res/deep/',
    ]);
    expect(readFileSync(out, 'utf-8')).toMatch(/PRIVATE: never commit or publish it/);
    expect(spawnSync('bash', [gen, install, '--out', out, '--check'], { encoding: 'utf-8' }).status).toBe(0);
    writeFileSync(out, `${readFileSync(out, 'utf-8')} fake/takx/extra/\n`);
    const check = spawnSync('bash', [gen, install, '--out', out, '--check'], { encoding: 'utf-8' });
    expect(check.status).toBe(1);
    // A difference is reported without printing the list's lines (the output may be a public CI log).
    expect(check.stdout + check.stderr).not.toContain('fake/takx');
  });

  it("feeds the CLI's jar check: every jar it names counts as TAKX's (TAKX_JAR_LIST)", () => {
    const list = join(tempDir('takx-jar-list-'), 'list.txt');
    writeFileSync(list, 'takx-version 5.8.0\njar fake-takx-core-1.0.jar\n fake/takx/core/\njar fake-takx-data-1.0.jar\n');
    expect([...takxShippedJarNames(undefined, list)].sort()).toEqual(['fake-takx-core-1.0.jar', 'fake-takx-data-1.0.jar']);
    expect(takxShippedJarNames(undefined, join(list, 'missing')).size).toBe(0);
    expect(takxShippedJarNames(undefined, '').size).toBe(0);
  });

  it('defaults to the gitignored takx/ folder, never the templates', () => {
    const script = readFileSync(join(REPO, 'scripts/generate-takx-jar-manifest.sh'), 'utf-8');
    expect(script).toContain('[ -n "$OUT" ] || OUT=$REPO/takx/takx-jars-$VERSION.txt');
    expect(script).not.toContain('cli/src/templates');
    expect(readFileSync(join(REPO, '.gitignore'), 'utf-8')).toMatch(/^\/takx\/$/m);
  });
});
