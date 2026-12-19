import { createHash } from 'node:crypto';
import { gunzipSync } from 'node:zlib';
import { cpSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync, symlinkSync, writeFileSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { contentHash, entryFor, MANIFEST_PATH, parseManifest, serializeManifest } from '../src/init/manifest';
import { devPortFor } from '../src/init/names';
import { planScaffold, renderText, writeScaffold } from '../src/init/scaffold';
import { GRADLE_PLUGIN_ID, HOST_PLUGIN, LEGACY_RUNTIME_PLUGIN, migrateMarker, NEW_SUFFIX, planUpgrade, RETIRED_FILES } from '../src/init/upgrade';
import { cleanupAll, CLI_DIR, REPO_VERSION, runCli, tempDir, writeTree } from './testkit';

// Re-running init in an existing project (#73). Runs the built CLI.
afterAll(cleanupAll);

const ACME = ['--name', 'Acme Map', '--package', 'com.acme.map', '--yes'];
// A CLI-owned text file: the Gradle wrapper's properties (tsup copies the repo's wrapper into the templates).
const PROPS = 'gradle/wrapper/gradle-wrapper.properties';
const TEMPLATE_PROPS = readFileSync(join(CLI_DIR, '..', PROPS));
// The TAKX jar list #88 shipped in every scaffold, retired by #140 (#112).
// The tests stand in a synthetic list for it: the real one is private.
const TAKX_JARS = 'gradle/takx-reactive/takx-jars-5.8.0.txt';
const FAKE_LIST = 'takx-version 5.8.0\njar fake-takx-core-1.0.jar\n fake/takx/core/\njar fake-takx-data-1.0.jar\n fake/takx/data/\n';
// takx-reactive.gradle as init shipped it before the TAKX jar manifest (#88), byte for byte.
const PRE_88_GRADLE = readFileSync(join(CLI_DIR, 'test/fixtures/takx-reactive.gradle.pre-88'));
const PRE_88_GRADLE_SHA256 = 'e0fad90748911c1f3d19c59e32de68a017ff1d2a3b16f654df1077552d007735';

function scaffold(extra: string[] = []): string {
  const cwd = tempDir('takx-cli-upgrade-');
  const r = runCli(['init', 'acme', ...ACME, ...extra], { cwd });
  expect(r.status, r.stderr).toBe(0);
  return join(cwd, 'acme');
}

const rerun = (dir: string, args: string[] = []) => runCli(['init', ...args], { cwd: dir });

function files(root: string): string[] {
  const out: string[] = [];
  const walk = (d: string) => {
    for (const e of readdirSync(d).sort()) {
      const p = join(d, e);
      if (statSync(p).isDirectory()) walk(p);
      else out.push(relative(root, p).split(sep).join('/'));
    }
  };
  walk(root);
  return out;
}

/** Every file's bytes, mode and mtime: equal snapshots mean not one byte (or timestamp) was written. */
function state(root: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const f of files(root)) {
    const st = statSync(join(root, f));
    out[f] = `${contentHash(readFileSync(join(root, f)))} ${st.mode.toString(8)} ${st.mtimeMs}`;
  }
  return out;
}

const read = (dir: string, f: string) => readFileSync(join(dir, f), 'utf-8');
const manifestOf = (dir: string) => parseManifest(read(dir, MANIFEST_PATH));

/** Pretend `init` of an older CLI wrote `content` for `path`: put it there and record it in the manifest. */
function asIfOlderInitWrote(dir: string, path: string, content: string, version = '0.0.9'): void {
  writeFileSync(join(dir, path), content);
  const m = JSON.parse(read(dir, MANIFEST_PATH));
  m.cliVersion = version;
  m.files[path].sha256 = contentHash(Buffer.from(content));
  writeFileSync(join(dir, MANIFEST_PATH), `${JSON.stringify(m, null, 2)}\n`);
}

/** The per-file lines of a run's report (between the header and the summary). */
const reportLines = (stderr: string) => stderr.split('\n').filter((l) => /^(  |⚠ )(create|upgrade|replace|keep|remove|append|migrate|update|skip) /.test(l));

describe('init re-run: fresh project', () => {
  it('records every generated file in the manifest', () => {
    const dir = scaffold();
    const m = manifestOf(dir);
    expect(m.cliVersion).toBe(REPO_VERSION);
    expect(m.options).toEqual({ name: 'Acme Map', package: 'com.acme.map', id: 'com.acme.map', local: false, selfCheck: false });
    const generated = files(dir).filter((f) => f !== MANIFEST_PATH);
    expect(Object.keys(m.files).sort()).toEqual(generated.sort());
    for (const f of generated) expect(m.files[f]!.sha256, f).toBe(contentHash(readFileSync(join(dir, f))));
    expect(m.files['takx-reactive.gradle']).toBeUndefined();
    expect(m.files['settings.gradle']).toMatchObject({ owner: 'author', template: 'plugin/settings.gradle.tmpl' });
    expect(m.files['gradlew']).toMatchObject({ owner: 'cli', template: 'wrapper/gradlew' });
    expect(m.files[TAKX_JARS]).toBeUndefined();
    expect(existsSync(join(dir, 'gradle/takx-reactive'))).toBe(false);
    expect(m.files['build.gradle']).toMatchObject({ owner: 'author' });
    expect(m.files['web/vite.config.ts']).toMatchObject({ owner: 'author' });
  });

  it('a re-run is a no-op: not one file written, "Already up to date"', () => {
    const dir = scaffold();
    const before = state(dir);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`Already up to date with the ${REPO_VERSION} template.`);
    expect(reportLines(r.stderr)).toEqual([]);
    expect(state(dir)).toEqual(before);
  });

  it('refuses the new-project flags on a re-run', () => {
    const dir = scaffold();
    const before = state(dir);
    for (const extra of [['--name', 'X'], ['--port', '6000'], ['--self-check']]) {
      const r = rerun(dir, extra);
      expect(r.status).toBe(1);
      expect(r.stderr).toContain('only apply to a new project');
    }
    expect(state(dir)).toEqual(before);
  });
});

describe('init re-run: template bump', () => {
  it('upgrades unedited CLI-owned files, leaves author files and build output alone, then is a no-op', () => {
    const dir = scaffold();
    asIfOlderInitWrote(dir, 'gradlew.bat', '@rem gradlew.bat from an older template\r\n');
    asIfOlderInitWrote(dir, 'gradle/wrapper/gradle-wrapper.properties', 'distributionUrl=gradle-8.0-bin.zip\n');
    // Author files, even unedited ones, and what the build makes.
    writeTree(dir, {
      'web/node_modules/x/index.js': 'x',
      'web/dist/index.html': '<html></html>',
      'build/libs/old.jar': 'jar',
      'web/src/pages/Mine.tsx': 'export {};\n',
    });
    writeFileSync(join(dir, 'build.gradle'), `${read(dir, 'build.gradle')}\n// mine\n`);
    const authorBefore = state(dir);

    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual([
      '  upgrade  gradle/wrapper/gradle-wrapper.properties (unchanged since init wrote the 0.0.9 template)',
      '  upgrade  gradlew.bat (unchanged since init wrote the 0.0.9 template)',
      `  update   ${MANIFEST_PATH}`,
    ]);
    expect(readFileSync(join(dir, 'gradlew.bat'))).toEqual(readFileSync(join(CLI_DIR, '..', 'gradlew.bat')));
    expect(read(dir, 'gradle/wrapper/gradle-wrapper.properties')).toContain('gradle-8.14.3-');
    expect(manifestOf(dir).cliVersion).toBe(REPO_VERSION);
    const after = state(dir);
    for (const [f, s] of Object.entries(authorBefore)) {
      if (!['gradlew.bat', 'gradle/wrapper/gradle-wrapper.properties', MANIFEST_PATH].includes(f)) expect(after[f], f).toBe(s);
    }
    expect(existsSync(join(dir, `gradlew.bat${NEW_SUFFIX}`))).toBe(false);

    const second = rerun(dir);
    expect(second.stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(after);
  });


  it('keeps a customised web/vite.config.ts byte for byte (rixau/atak-reactive#5)', () => {
    const dir = scaffold();
    const custom = `import { readFileSync } from 'node:fs';
import { fileURLToPath, URL } from 'node:url';
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import svgr from 'vite-plugin-svgr';
import checker from 'vite-plugin-checker';

const marker = JSON.parse(readFileSync(fileURLToPath(new URL('../takx-reactive.json', import.meta.url)), 'utf-8'));

export default defineConfig({
  base: './',
  plugins: [react(), svgr(), checker({ typescript: true })],
  resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)), '@ui': '/src/ui' } },
  server: {
    host: '127.0.0.1',
    port: marker.devPort,
    strictPort: true,
    proxy: { '/api': { target: 'http://127.0.0.1:8080', changeOrigin: true } },
  },
});
`;
    writeFileSync(join(dir, 'web/vite.config.ts'), custom);
    asIfOlderInitWrote(dir, PROPS, '# older\n');
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(read(dir, 'web/vite.config.ts')).toBe(custom);
    expect(existsSync(join(dir, `web/vite.config.ts${NEW_SUFFIX}`))).toBe(false);
    expect(r.stderr).not.toContain('vite.config.ts');
  });
});

/** As #88's init left a project: the TAKX jar list in gradle/takx-reactive/, recorded in the manifest. */
function withRetiredList(dir: string, content = FAKE_LIST, recorded = content): void {
  mkdirSync(join(dir, 'gradle/takx-reactive'), { recursive: true });
  writeFileSync(join(dir, TAKX_JARS), content);
  const m = JSON.parse(read(dir, MANIFEST_PATH));
  m.cliVersion = '0.0.9';
  m.files[TAKX_JARS] = { template: `plugin/${TAKX_JARS}`, owner: 'cli', sha256: contentHash(Buffer.from(recorded)) };
  writeFileSync(join(dir, MANIFEST_PATH), `${JSON.stringify(m, null, 2)}\n`);
}

describe('init re-run: the retired TAKX jar list (#140)', () => {
  it('removes the unedited copy init wrote, and its folder, drops it from the manifest, and never recreates it', () => {
    const dir = scaffold();
    withRetiredList(dir);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual([
      `  remove   ${TAKX_JARS} (unedited; the TAKX jar list is no longer part of the template)`,
      `  update   ${MANIFEST_PATH}`,
    ]);
    expect(existsSync(join(dir, 'gradle/takx-reactive'))).toBe(false);
    expect(existsSync(join(dir, 'gradle/wrapper/gradle-wrapper.jar'))).toBe(true);
    expect(manifestOf(dir).files[TAKX_JARS]).toBeUndefined();
    const after = state(dir);
    const second = rerun(dir);
    expect(second.stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(after);
  });

  it('removes a leftover side file holding the old template next to it', () => {
    const dir = scaffold();
    withRetiredList(dir);
    writeFileSync(join(dir, TAKX_JARS + NEW_SUFFIX), FAKE_LIST);
    const r = rerun(dir);
    expect(reportLines(r.stderr)).toEqual([
      `  remove   ${TAKX_JARS} (unedited; the TAKX jar list is no longer part of the template)`,
      `  remove   ${TAKX_JARS}${NEW_SUFFIX} (unedited; the TAKX jar list is no longer part of the template)`,
      `  update   ${MANIFEST_PATH}`,
    ]);
    expect(existsSync(join(dir, 'gradle/takx-reactive'))).toBe(false);
  });

  it('keeps an edited copy byte for byte with a warning saying how to use or delete it, on every run', () => {
    const dir = scaffold();
    withRetiredList(dir, `${FAKE_LIST} mine/\n`, FAKE_LIST);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`⚠ keep     ${TAKX_JARS}: edited, so not removed, though the TAKX jar list is no longer part of the template.`);
    expect(r.stderr).toContain('point takxReactive.takxJarList');
    expect(read(dir, TAKX_JARS)).toBe(`${FAKE_LIST} mine/\n`);
    expect(manifestOf(dir).files[TAKX_JARS]).toBeUndefined();
    const second = rerun(dir);
    expect(second.stderr).toContain(`⚠ keep     ${TAKX_JARS}: edited`);
    expect(second.stderr).toContain('Already up to date');
    expect(read(dir, TAKX_JARS)).toBe(`${FAKE_LIST} mine/\n`);
  });

  it('without a manifest entry, removes a copy whose hash is one an earlier init wrote, and keeps any other', () => {
    const retired = [{ ...RETIRED_FILES[0]!, sha256: [contentHash(Buffer.from(FAKE_LIST))] }];
    for (const [content, removed] of [[FAKE_LIST, true], [FAKE_LIST.replace('\n', '\r\n'), true], [`${FAKE_LIST} x/\n`, false]] as const) {
      const root = tempDir('takx-cli-retired-');
      writeTree(root, { [TAKX_JARS]: content });
      const plan = planUpgrade({ root, files: [], options: { name: 'A', package: 'a.b', id: 'a.b', local: false, selfCheck: false }, manifest: null, cliVersion: REPO_VERSION, replace: new Set(), retired });
      expect(plan.ops.some((o) => o.kind === 'remove' && o.path === TAKX_JARS), content).toBe(removed);
      expect(plan.report.some((l) => l.level === 'warn' && l.text.startsWith(`keep     ${TAKX_JARS}`)), content).toBe(!removed);
    }
  });

  it('knows the hash of the list #88 shipped (a hash only: the list itself is private)', () => {
    expect(RETIRED_FILES.map((r) => r.path)).toEqual([TAKX_JARS, 'takx-reactive.gradle']);
    expect(RETIRED_FILES[0]!.sha256).toEqual(['4c1e3fcf65f4634904060d9caefca93a46c4fe152e09171cbd957dfde974e84a']);
  });
});

// A project 0.1.0's init made (#265): its build.gradle, settings.gradle, gradle.properties and takx-reactive.gradle
// rendered from the v0.1.0 tag's templates (test/fixtures/scaffold-0.1.0), recorded in a 0.1.0 manifest.
const V010 = join(CLI_DIR, 'test/fixtures/scaffold-0.1.0');
const SCRIPT = 'takx-reactive.gradle';
// Gzipped: 0.1.0's script cites decision-log paths, which the public tree may no longer contain as text (#161), and the
// test needs its exact bytes.
const SCRIPT_010 = gunzipSync(readFileSync(join(V010, `${SCRIPT}.gz`)));
const APPLY_FROM = "apply from: 'takx-reactive.gradle'";

function as010(dir: string, opts: { local?: boolean; manifest?: boolean } = {}): void {
  const values = { name: 'Acme Map', id: 'com.acme.map', package: 'com.acme.map', takxReactiveVersion: '0.1.0' };
  const m = JSON.parse(read(dir, MANIFEST_PATH));
  for (const f of ['build.gradle', 'settings.gradle', 'gradle.properties']) {
    const text = renderText(read(V010, `${f}.tmpl`), values, { local: Boolean(opts.local) }, f);
    writeFileSync(join(dir, f), text);
    m.files[f].sha256 = contentHash(Buffer.from(text));
  }
  writeFileSync(join(dir, SCRIPT), SCRIPT_010);
  m.files[SCRIPT] = { template: `plugin/${SCRIPT}`, owner: 'cli', sha256: contentHash(SCRIPT_010) };
  m.cliVersion = '0.1.0';
  if (opts.manifest === false) rmSync(join(dir, '.takx-reactive'), { recursive: true });
  else writeFileSync(join(dir, MANIFEST_PATH), `${JSON.stringify(m, null, 2)}\n`);
}

/** What the current template renders for settings.gradle (a fresh scaffold's). */
function currentSettings(extra: string[] = []): string {
  return read(scaffold(extra), 'settings.gradle');
}

describe('init re-run: a 0.1 project moves to the Gradle plugin (#265)', () => {
  it("knows 0.1.0's takx-reactive.gradle as one init wrote (and every earlier one)", () => {
    expect(createHash('sha256').update(SCRIPT_010).digest('hex')).toBe('3eff51097a0135a8d381469e4da919ea67c02fa8a4e39ed30b9e4a3ef2f0f171');
    expect(createHash('sha256').update(PRE_88_GRADLE).digest('hex')).toBe(PRE_88_GRADLE_SHA256);
    const retired = RETIRED_FILES.find((r) => r.path === SCRIPT)!;
    expect(retired.sha256).toContain(contentHash(SCRIPT_010));
    expect(retired.sha256).toContain(PRE_88_GRADLE_SHA256);
  });

  it('removes the unedited takx-reactive.gradle, upgrades the unedited settings.gradle, and prints the build.gradle change', () => {
    const dir = scaffold();
    as010(dir);
    const build = read(dir, 'build.gradle');
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual([
      `  remove   ${SCRIPT} (unedited; the takx-reactive Gradle plugin (${GRADLE_PLUGIN_ID}) replaces it)`,
      '  upgrade  settings.gradle (unedited since init wrote it; it now resolves the takx-reactive Gradle plugin)',
      `  update   ${MANIFEST_PATH}`,
    ]);
    expect(existsSync(join(dir, SCRIPT))).toBe(false);
    expect(read(dir, 'settings.gradle')).toBe(currentSettings());
    // build.gradle is the author's: never rewritten, the exact lines to change are printed.
    expect(read(dir, 'build.gradle')).toBe(build);
    expect(r.stderr).toContain(
      `⚠ build.gradle applies takx-reactive.gradle, which the takx-reactive Gradle plugin replaces (#265). In build.gradle,\n` +
        `  add this line to the plugins { } block:\n        id '${GRADLE_PLUGIN_ID}'\n  and delete this line:\n    ${APPLY_FROM}`,
    );
    // 0.1.0 has no Gradle plugin: the version must move too.
    expect(r.stderr).toContain(`gradle.properties builds against takx-reactive 0.1.0, which has no Gradle plugin`);
    expect(r.stderr).toContain(`    takxReactive.version=${REPO_VERSION}\n`);
    expect(manifestOf(dir).files[SCRIPT]).toBeUndefined();

    // A second run changes nothing and repeats the advice; once the author makes the changes, it is quiet.
    const after = state(dir);
    const again = rerun(dir);
    expect(reportLines(again.stderr)).toEqual([]);
    expect(again.stderr).toContain(APPLY_FROM);
    expect(state(dir)).toEqual(after);
    writeFileSync(join(dir, 'build.gradle'), build.replace("    id 'java'\n", `    id 'java'\n    id '${GRADLE_PLUGIN_ID}'\n`).replace(`${APPLY_FROM}\n`, ''));
    writeFileSync(join(dir, 'gradle.properties'), read(dir, 'gradle.properties').replace('takxReactive.version=0.1.0', `takxReactive.version=${REPO_VERSION}`));
    const done = rerun(dir);
    expect(done.stderr).toContain('Already up to date');
    expect(done.stderr).not.toContain('⚠');
  });

  it('upgrades a local 0.1 project to the local settings.gradle (the plugin from ~/.m2)', () => {
    const dir = scaffold();
    const m = JSON.parse(read(dir, MANIFEST_PATH));
    m.options.local = true;
    writeFileSync(join(dir, MANIFEST_PATH), JSON.stringify(m));
    as010(dir, { local: true });
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('upgrade  settings.gradle');
    expect(read(dir, 'settings.gradle')).toContain("mavenLocal { content { includeGroupByRegex 'dev\\\\.atakreactive(\\\\..*)?' } }");
    expect(read(dir, 'gradle.properties')).toMatch(/^takxReactive\.mavenLocal=true$/m);
  });

  it('without a manifest, still recognises the files 0.1 wrote', () => {
    const dir = scaffold();
    as010(dir, { manifest: false });
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual(
      expect.arrayContaining([
        `  remove   ${SCRIPT} (unedited; the takx-reactive Gradle plugin (${GRADLE_PLUGIN_ID}) replaces it)`,
        '  upgrade  settings.gradle (unedited since init wrote it; it now resolves the takx-reactive Gradle plugin)',
        `  create   ${MANIFEST_PATH}`,
      ]),
    );
    expect(existsSync(join(dir, SCRIPT))).toBe(false);
    // The name comes from the directory without a manifest ("Acme"), as for every file init renders then.
    expect(read(dir, 'settings.gradle')).toBe(currentSettings().replace('// Acme Map:', '// Acme:'));
  });

  it('keeps an edited takx-reactive.gradle and an edited settings.gradle, with the lines to add', () => {
    const dir = scaffold();
    as010(dir);
    const script = `${SCRIPT_010.toString()}\n// my tweak\n`;
    const settings = "rootProject.name = 'com.acme.map'\ninclude 'tools'\n";
    writeFileSync(join(dir, SCRIPT), script);
    writeFileSync(join(dir, 'settings.gradle'), settings);
    const before = state(dir);
    const dry = rerun(dir, ['--dry-run']);
    expect(state(dir)).toEqual(before);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual(reportLines(dry.stderr));
    expect(r.stderr).toContain(`⚠ keep     ${SCRIPT}: edited, so not removed, though the takx-reactive Gradle plugin (${GRADLE_PLUGIN_ID}) replaces it.`);
    expect(r.stderr).toContain('delete takx-reactive.gradle: applied together, the two register the same tasks');
    expect(read(dir, SCRIPT)).toBe(script);
    expect(read(dir, 'settings.gradle')).toBe(settings);
    // The block the template has, indented, ready to paste at the top of settings.gradle.
    const want = currentSettings();
    const block = want.slice(want.indexOf('pluginManagement {'), want.indexOf('\n}\n') + 2);
    expect(r.stderr).toContain(
      `settings.gradle doesn't resolve the takx-reactive Gradle plugin, and it isn't the file init wrote, so init left it as it is. Add this block at its top:\n${block.replace(/^/gm, '    ')}`,
    );
    expect(r.stderr).toContain(`    id '${GRADLE_PLUGIN_ID}' version takxReactiveVersion`);
  });

  it('without a manifest, keeps an edited settings.gradle (only the 0.1 one-liner counts as init\'s)', () => {
    const dir = scaffold();
    as010(dir, { manifest: false });
    const settings = "rootProject.name = 'com.acme.map'\ninclude 'tools'\n";
    writeFileSync(join(dir, 'settings.gradle'), settings);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).not.toContain('upgrade  settings.gradle');
    expect(read(dir, 'settings.gradle')).toBe(settings);
    expect(r.stderr).toContain("settings.gradle doesn't resolve the takx-reactive Gradle plugin, and it isn't the file init wrote");
  });

  it('build.gradle that applies both the plugin and the script: only the line to delete', () => {
    const dir = scaffold();
    writeFileSync(join(dir, 'build.gradle'), `${read(dir, 'build.gradle')}\n${APPLY_FROM}\n`);
    const r = rerun(dir);
    expect(r.stderr).toContain(`build.gradle applies both the takx-reactive Gradle plugin and takx-reactive.gradle. Delete this line:\n    ${APPLY_FROM}`);
  });

  it('a fresh 0.2 project gets no settings or build.gradle advice, and --dry-run reports the same as a real run', () => {
    const dir = scaffold();
    const r = rerun(dir);
    expect(r.stderr).toContain('Already up to date');
    expect(r.stderr).not.toContain('⚠');
    as010(dir);
    const before = state(dir);
    const dry = rerun(dir, ['--dry-run']);
    expect(state(dir)).toEqual(before);
    const real = rerun(dir);
    expect(reportLines(dry.stderr)).toEqual(reportLines(real.stderr));
    const advice = (e: string) => e.split('\n').filter((l) => l.startsWith('⚠') || l.startsWith('    ') || l.startsWith('  add') || l.startsWith('  and'));
    expect(advice(dry.stderr)).toEqual(advice(real.stderr));
  });
});

describe('init re-run: an edited CLI-owned file', () => {
  it('is kept, the template goes next to it, a warning says so, and a second run writes nothing', () => {
    const dir = scaffold();
    const edited = `${TEMPLATE_PROPS.toString()}\n# my tweak\n`;
    writeFileSync(join(dir, PROPS), edited);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(
      `⚠ keep     ${PROPS}: edited since init wrote it; the ${REPO_VERSION} template is in ${PROPS}${NEW_SUFFIX}`,
    );
    expect(r.stderr).toContain('Kept 1 CLI-owned file you edited');
    expect(read(dir, PROPS)).toBe(edited);
    expect(readFileSync(join(dir, `${PROPS}${NEW_SUFFIX}`))).toEqual(TEMPLATE_PROPS);

    const before = state(dir);
    const again = rerun(dir);
    expect(again.stderr).toContain('Nothing written');
    expect(state(dir)).toEqual(before);

    // --force doesn't replace it.
    expect(rerun(dir, ['--force']).stderr).toContain('--force has no effect on a re-run');
    expect(read(dir, PROPS)).toBe(edited);
  });

  it('is replaced only when named with --replace; author files cannot be named', () => {
    const dir = scaffold();
    writeFileSync(join(dir, PROPS), '# mine\n');
    const bad = rerun(dir, ['--replace', 'build.gradle']);
    expect(bad.status).toBe(1);
    expect(bad.stderr).toContain('only CLI-owned files can be replaced');
    expect(read(dir, PROPS)).toBe('# mine\n');

    const r = rerun(dir, ['--replace', PROPS]);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`replace  ${PROPS} (named with --replace`);
    expect(readFileSync(join(dir, PROPS))).toEqual(TEMPLATE_PROPS);
  });

  it('--replace also removes the side file in the same run, so the next run is a no-op', () => {
    const dir = scaffold();
    writeFileSync(join(dir, PROPS), '# mine\n');
    rerun(dir);
    expect(existsSync(join(dir, `${PROPS}${NEW_SUFFIX}`))).toBe(true);
    const dry = rerun(dir, ['--replace', PROPS, '--dry-run']);
    expect(reportLines(dry.stderr)).toContain(
      `  remove   ${PROPS}${NEW_SUFFIX} (${PROPS} matches the ${REPO_VERSION} template now)`,
    );
    const r = rerun(dir, ['--replace', PROPS]);
    expect(reportLines(r.stderr)).toEqual(reportLines(dry.stderr));
    expect(existsSync(join(dir, `${PROPS}${NEW_SUFFIX}`))).toBe(false);
    const before = state(dir);
    expect(rerun(dir).stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(before);
  });

  it('once the author takes the template, the side file is removed and upgrades apply again', () => {
    const dir = scaffold();
    writeFileSync(join(dir, PROPS), '# mine\n');
    rerun(dir);
    writeFileSync(join(dir, PROPS), readFileSync(join(dir, `${PROPS}${NEW_SUFFIX}`)));
    const r = rerun(dir);
    expect(reportLines(r.stderr)).toEqual([`  remove   ${PROPS}${NEW_SUFFIX} (${PROPS} matches the ${REPO_VERSION} template now)`]);
    expect(existsSync(join(dir, `${PROPS}${NEW_SUFFIX}`))).toBe(false);
    asIfOlderInitWrote(dir, PROPS, '# older\n');
    expect(rerun(dir).stderr).toContain(`upgrade  ${PROPS}`);
  });

  it('a Windows checkout (CRLF) of an unedited file counts as unedited', () => {
    const dir = scaffold();
    writeFileSync(join(dir, PROPS), TEMPLATE_PROPS.toString().replaceAll('\n', '\r\n'));
    const before = state(dir);
    expect(rerun(dir).stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(before);
  });

  it('a CRLF checkout of the whole project, manifest included, is a no-op', () => {
    const dir = scaffold();
    for (const f of files(dir)) {
      const buf = readFileSync(join(dir, f));
      if (!buf.includes(0)) writeFileSync(join(dir, f), buf.toString('latin1').replace(/\r?\n/g, '\r\n'), 'latin1');
    }
    const before = state(dir);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(before);
  });

  it("doesn't follow a symlinked CLI-owned file out of the project", () => {
    const dir = scaffold();
    const outside = join(tempDir(), 'outside.gradle');
    const owned = 'gradlew.bat';
    writeFileSync(outside, 'outside\n');
    rmSync(join(dir, owned));
    symlinkSync(outside, join(dir, owned));
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`skip     ${owned}: ${owned} is a symlink`);
    expect(read(dir, owned)).toBe('outside\n');
    expect(readFileSync(outside, 'utf-8')).toBe('outside\n');
  });
});

describe('init re-run: missing files', () => {
  it('recreates a deleted CLI-owned file; a deleted author file stays deleted', () => {
    const dir = scaffold();
    rmSync(join(dir, 'gradlew'));
    rmSync(join(dir, 'web/src/pages/Home.tsx'));
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual(['  create   gradlew (missing)']);
    if (process.platform !== 'win32') expect(statSync(join(dir, 'gradlew')).mode & 0o111).not.toBe(0); // no executable bit on Windows
    expect(existsSync(join(dir, 'web/src/pages/Home.tsx'))).toBe(false);
  });

  it('creates an author file that is new in the template (not in the manifest)', () => {
    const dir = scaffold();
    rmSync(join(dir, 'web/src/connection.ts'));
    const m = JSON.parse(read(dir, MANIFEST_PATH));
    delete m.files['web/src/connection.ts'];
    writeFileSync(join(dir, MANIFEST_PATH), JSON.stringify(m));
    const r = rerun(dir);
    expect(r.stderr).toContain(`create   web/src/connection.ts (new in the ${REPO_VERSION} template)`);
    expect(existsSync(join(dir, 'web/src/connection.ts'))).toBe(true);
  });
});

describe('init re-run: no manifest', () => {
  it('treats every differing file as customised, keeps author files, and writes the manifest', () => {
    const dir = scaffold();
    rmSync(join(dir, '.takx-reactive'), { recursive: true });
    writeFileSync(join(dir, PROPS), '# hand-made\n');
    rmSync(join(dir, 'web/src/pages/Home.tsx'));
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`No ${MANIFEST_PATH}`);
    expect(r.stderr).toContain(`keep     ${PROPS}: no record of init writing it`);
    expect(read(dir, PROPS)).toBe('# hand-made\n');
    // Without a manifest a missing author file may have been deleted on purpose: not recreated.
    expect(existsSync(join(dir, 'web/src/pages/Home.tsx'))).toBe(false);
    const m = manifestOf(dir);
    expect(m.options.package).toBe('com.acme.map');
    expect(m.options.id).toBe('com.acme.map');
  });
});

describe('init re-run: no manifest, invalid derived options', () => {
  it("refuses an id init's rules reject before writing anything, so it never writes a manifest it can't read back", () => {
    const dir = scaffold();
    rmSync(join(dir, '.takx-reactive'), { recursive: true });
    const marker = JSON.parse(read(dir, 'takx-reactive.json'));
    writeFileSync(join(dir, 'takx-reactive.json'), `${JSON.stringify({ ...marker, pluginId: 'takx-reactive-foo' }, null, 2)}\n`);
    writeFileSync(join(dir, PROPS), '# hand-made\n');
    const before = state(dir);
    const r = rerun(dir);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain("Can't upgrade .: Invalid plugin id");
    expect(r.stderr).toContain('nothing was changed');
    expect(state(dir)).toEqual(before);
    expect(existsSync(join(dir, MANIFEST_PATH))).toBe(false);
  });
});

describe('init re-run: author settings', () => {
  it('appends the missing web-build switch, and gives the exact line for the rest', () => {
    const dir = scaffold();
    writeFileSync(join(dir, 'gradle.properties'), 'takxReactive.version=0.0.9\n');
    writeFileSync(join(dir, 'build.gradle'), "plugins { id 'java' }\n");
    writeFileSync(join(dir, 'web/vite.config.ts'), "export default { server: { port: 5300 } };\n");
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(read(dir, 'gradle.properties')).toMatch(/^takxReactive\.version=0\.0\.9\n\n# The web-build switch.*\ntakxReactive\.buildWeb=true\n$/);
    expect(r.stderr).toContain("build.gradle doesn't apply the takx-reactive Gradle plugin. Add this line to its plugins { } block:\n        id 'dev.atakreactive.takx-reactive'");
    expect(r.stderr).toContain('    takxReactive.javaPackage=com.acme.map');
    expect(r.stderr).toContain(`    takxReactive.version=${REPO_VERSION}`);
    expect(r.stderr).toContain("    base: './',");
    expect(r.stderr).toContain('    strictPort: true,');
    expect(read(dir, 'build.gradle')).toBe("plugins { id 'java' }\n");
    expect(read(dir, 'web/vite.config.ts')).toBe("export default { server: { port: 5300 } };\n");
    // Appended once.
    const before = state(dir);
    rerun(dir);
    expect(state(dir)).toEqual(before);
  });
});

describe('init re-run: --dry-run', () => {
  it('prints exactly what the real run then does, and writes nothing', () => {
    const dir = scaffold();
    asIfOlderInitWrote(dir, PROPS, '# older\n');
    writeFileSync(join(dir, 'gradlew.bat'), '@rem mine\r\n');
    rmSync(join(dir, 'gradlew'));
    writeFileSync(join(dir, 'gradle.properties'), read(dir, 'gradle.properties').replace(/^takxReactive\.buildWeb=.*$/m, ''));
    const before = state(dir);
    const dry = rerun(dir, ['--dry-run']);
    expect(dry.status, dry.stderr).toBe(0);
    expect(dry.stderr).toContain('nothing written');
    expect(state(dir)).toEqual(before);
    const real = rerun(dir);
    expect(real.status, real.stderr).toBe(0);
    expect(reportLines(real.stderr).length).toBe(5);
    expect(reportLines(dry.stderr)).toEqual(reportLines(real.stderr));
  });
});

describe('init re-run: versions', () => {
  it('refuses a manifest written by a newer CLI, and a newer manifest schema', () => {
    const dir = scaffold();
    const m = JSON.parse(read(dir, MANIFEST_PATH));
    writeFileSync(join(dir, MANIFEST_PATH), JSON.stringify({ ...m, cliVersion: '99.0.0' }));
    writeFileSync(join(dir, PROPS), '# older\n');
    const before = state(dir);
    const r = rerun(dir);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('last set up by takx-reactive 99.0.0, newer than this CLI');
    expect(state(dir)).toEqual(before);
    writeFileSync(join(dir, MANIFEST_PATH), JSON.stringify({ ...m, schemaVersion: 2 }));
    const r2 = rerun(dir);
    expect(r2.status).toBe(1);
    expect(r2.stderr).toContain('newer than this CLI understands');
  });

  it('migrates an older marker step by step, and refuses one it has no migration for', () => {
    const v0 = JSON.stringify({ schemaVersion: 0, pluginId: 'com.acme.map', port: 5300, extra: 'kept' });
    const migrated = migrateMarker(v0, { 0: ({ port, ...o }) => ({ ...o, schemaVersion: 1, devPort: port }) });
    expect(migrated?.from).toBe(0);
    expect(JSON.parse(migrated!.text)).toEqual({ schemaVersion: 1, pluginId: 'com.acme.map', devPort: 5300, extra: 'kept' });
    expect(() => migrateMarker(v0)).toThrow(/can't migrate/);
    expect(migrateMarker(JSON.stringify({ schemaVersion: 1, pluginId: 'a', devPort: 5300 }))).toBeNull();
    expect(() => migrateMarker(JSON.stringify({ schemaVersion: 2, pluginId: 'a', devPort: 5300 }))).toThrow(/newer than this CLI/);
  });

  it('keeps the overlay and local options of the first init', () => {
    const dir = scaffold(['--self-check']);
    const before = state(dir);
    expect(rerun(dir).stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(before);
    expect(manifestOf(dir).options.selfCheck).toBe(true);
  });
});

// A project 0.2.0's init made (#308): every file rendered from the v0.2.0 templates (main at 7fb4895), kept in
// test/fixtures/templates-0.2.0.json.gz with each file's git blob id pinned below, and the 0.2.0 manifest init wrote.
// The Gradle wrapper (a CLI-owned layer tsup copies from the repo) is the same at 7fb4895 and now.
const TEMPLATES_020: Record<string, Buffer> = Object.fromEntries(
  Object.entries(
    (JSON.parse(gunzipSync(readFileSync(join(CLI_DIR, 'test/fixtures/templates-0.2.0.json.gz'))).toString('utf-8')) as { files: Record<string, string> })
      .files,
  ).map(([k, v]) => [k, Buffer.from(v, 'base64')]),
);
// `git ls-tree -r 7fb4895 cli/src/templates`: the fixture is those bytes, nothing else.
const BLOBS_020: Record<string, string> = {
  'plugin/_gitignore': '823d1cad20797d715348ad329a3ce8746cf9ae7a',
  'plugin/build.gradle.tmpl': '0f36b74f6546a4374167cc581f5054d8deb1c082',
  'plugin/gradle.properties.tmpl': '7c7035966b531a8b171879a20441227997299c51',
  'plugin/settings.gradle.tmpl': 'da5bc094665d4db59dcd29079b5d705f0d73e9cb',
  'plugin/src/main/java/__packagePath__/__className__.java.tmpl': 'f90bfb59b0d4e60a70ca90735e01cd7c3a990c9e',
  'plugin/src/main/resources/icons/plugin.png': 'afe8cd2178026df4f7ffdcfaa0e816e5d4701ea8',
  'plugin/src/main/resources/icons/plugin_tab.png': '21c7fab63d7360522bc1ab86e1358263efa82e9c',
  'plugin/takx-reactive.json.tmpl': 'b8f82dead9e486596542e275ccdda1fcd8b2ee88',
  'plugin/web/index.html.tmpl': 'eff7cd3f9512c2407dc76bd63f291aa8c789b205',
  'plugin/web/package.json.tmpl': '055adb4f5ca45e07b4258cb727a6a85842800c36',
  'plugin/web/public/takxready-counter.js': '6c0c650ec8a8133b6824bd2b64846ab6e8278339',
  'plugin/web/src/App.tsx.tmpl': '86c422cf119403a5033074d8b400d4d56219e6e0',
  'plugin/web/src/connection.ts': '34ad66ee5f69c89e51d07bbf66c98337acf9bdf7',
  'plugin/web/src/globals.d.ts': '98fac6fd2dc27bec11ef6c87b9d70d5ec9ca8f5c',
  'plugin/web/src/index.css': 'fb7ec8f992b5e965b373cb8ffd65283422c71c88',
  'plugin/web/src/main.tsx.tmpl': '0760ab14b61888588e6e9418322ce0aa4f93c5a0',
  'plugin/web/src/pages/Home.tsx': '1901682f845f253fe344454d7fd4654df3ca7667',
  'plugin/web/tsconfig.json': '51884775f47709e862fc4fdf46fa3239a1efec8d',
  'plugin/web/vite.config.ts': '88f5092160122faa9a573820678b2dbc54b318aa',
  'self-check/src/main/java/__packagePath__/TakxReactiveSelfCheck.java.tmpl': 'b39e6ef07c6bfe359c8a380f2319dba3adabf978',
  'self-check/src/main/java/__packagePath__/TakxReactiveSelfCheckBridge.java.tmpl': '27cf9bc73c216e35db15951741c54c5fc0457749',
  'self-check/web/src/selfCheck.ts': 'b22d3beb5ca4663259d0194582446c4633dbb19b',
};
const gitBlobId = (b: Buffer) => createHash('sha1').update(`blob ${b.length}\0`).update(b).digest('hex');

const PLUGIN_CLASS = 'src/main/java/com/acme/map/AcmeMapPlugin.java';
const OLD_DEP = `@PluginDependency("${LEGACY_RUNTIME_PLUGIN}")`;
const NEW_DEP = `@PluginDependency("${HOST_PLUGIN}")`;

/** A takx-reactive project exactly as 0.2.0's `init --name 'Acme Map' --package com.acme.map` wrote it. */
function project020(opts: { local?: boolean; selfCheck?: boolean; manifest?: boolean } = {}): string {
  const root = tempDir('takx-cli-templates-020-');
  for (const [rel, content] of Object.entries(TEMPLATES_020)) {
    mkdirSync(join(root, rel, '..'), { recursive: true });
    writeFileSync(join(root, rel), content);
  }
  cpSync(join(CLI_DIR, 'dist/templates/wrapper'), join(root, 'wrapper'), { recursive: true });
  const options = { name: 'Acme Map', package: 'com.acme.map', id: 'com.acme.map', local: Boolean(opts.local), selfCheck: Boolean(opts.selfCheck) };
  const files = planScaffold(
    {
      names: { name: 'Acme Map', package: 'com.acme.map', id: 'com.acme.map', className: 'AcmeMapPlugin' },
      takxReactiveVersion: '0.2.0',
      devPort: devPortFor('com.acme.map'),
      sdkDependency: opts.local ? 'file:vendor/takx-reactive-sdk-0.2.0.tgz' : '0.2.0',
      local: options.local,
      selfCheck: options.selfCheck,
    },
    root,
  );
  const dir = join(tempDir('takx-cli-project-020-'), 'acme-map');
  writeScaffold(dir, files);
  if (opts.manifest !== false) {
    const manifest = serializeManifest({
      schemaVersion: 1,
      cliVersion: '0.2.0',
      options,
      files: Object.fromEntries(files.map((f) => [f.path, entryFor(f)])),
    });
    writeTree(dir, { [MANIFEST_PATH]: manifest });
  }
  return dir;
}

/** What 0.2.0's init wrote that this one leaves to the author: every file but the wrapper and the manifest. */
const authorFiles = (dir: string) => Object.fromEntries(Object.entries(state(dir)).filter(([f]) => !f.startsWith('gradle/wrapper/') && f !== MANIFEST_PATH && !f.startsWith('gradlew')));

/** Make the changes a run printed, by hand, as the author would. */
function applyAdvice(dir: string, opts: { local?: boolean } = {}): void {
  const sdk = opts.local ? `file:vendor/takx-reactive-sdk-${REPO_VERSION}.tgz` : REPO_VERSION;
  const was = opts.local ? 'file:vendor/takx-reactive-sdk-0.2.0.tgz' : '0.2.0';
  writeFileSync(join(dir, 'gradle.properties'), read(dir, 'gradle.properties').replace('takxReactive.version=0.2.0', `takxReactive.version=${REPO_VERSION}`));
  writeFileSync(join(dir, 'web/package.json'), read(dir, 'web/package.json').replace(`"@takx-reactive/sdk": "${was}"`, `"@takx-reactive/sdk": "${sdk}"`));
  writeFileSync(join(dir, PLUGIN_CLASS), read(dir, PLUGIN_CLASS).replace(OLD_DEP, NEW_DEP));
}

describe('init re-run: a 0.2 project moves to the split model (#308)', () => {
  it('the fixture is the v0.2.0 templates byte for byte', () => {
    expect(Object.keys(TEMPLATES_020).sort()).toEqual(Object.keys(BLOBS_020).sort());
    for (const [rel, content] of Object.entries(TEMPLATES_020)) expect(gitBlobId(content), rel).toBe(BLOBS_020[rel]);
    // And it is a 0.2 project: the class depends on the shared runtime, everything is at 0.2.0.
    const dir = project020();
    expect(read(dir, PLUGIN_CLASS)).toContain(OLD_DEP);
    expect(read(dir, 'gradle.properties')).toMatch(/^takxReactive\.version=0\.2\.0$/m);
    expect(JSON.parse(read(dir, 'web/package.json')).dependencies['@takx-reactive/sdk']).toBe('0.2.0');
  });

  it('never rewrites a file of the author\'s; prints the exact lines to change; quiet once they are made', () => {
    const dir = project020();
    const lineNo = read(dir, PLUGIN_CLASS).split('\n').findIndex((l) => l.includes(OLD_DEP)) + 1;
    const before = authorFiles(dir);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    // The wrapper is unchanged since 0.2.0: only the manifest moves to this CLI.
    expect(reportLines(r.stderr)).toEqual([`  update   ${MANIFEST_PATH}`]);
    expect(manifestOf(dir).cliVersion).toBe(REPO_VERSION);
    expect(authorFiles(dir)).toEqual(before);
    expect(r.stderr).toContain(
      `⚠ gradle.properties builds against takx-reactive 0.2.0; this CLI's template is ${REPO_VERSION}, which bundles the runtime\n` +
        `  into the plugin and runs it on the JavaFX host (#298): a 0.2.0 plugin doesn't load beside the host, so rebuild it on\n` +
        `  ${REPO_VERSION}. Change this line in gradle.properties:\n` +
        `    takxReactive.version=0.2.0\n  to\n    takxReactive.version=${REPO_VERSION}\n` +
        `  and this line in web/package.json (they must match):\n    "@takx-reactive/sdk": "0.2.0",\n  to\n    "@takx-reactive/sdk": "${REPO_VERSION}",\n` +
        `  In TAKX, ${REPO_VERSION} plugins need the JavaFX host (${HOST_PLUGIN}) instead of the takx-reactive runtime:\n` +
        '  takx-reactive install-runtime installs it and moves the old runtime aside.',
    );
    expect(r.stderr).toContain(
      `⚠ Your plugin depends on ${LEGACY_RUNTIME_PLUGIN}, the shared runtime of 0.1 and 0.2.`,
    );
    expect(r.stderr).toContain(`  Change this line:\n  ${PLUGIN_CLASS}:${lineNo}:\n    ${OLD_DEP}\n  to\n    ${NEW_DEP}\n`);

    // Every printed "to" line is what the current template has, so applying them gives a 0.3 project.
    const fresh = scaffold();
    expect(read(fresh, PLUGIN_CLASS)).toContain(NEW_DEP);
    expect(read(fresh, 'gradle.properties')).toContain(`takxReactive.version=${REPO_VERSION}\n`);

    // A second run writes nothing and repeats the advice; once the author made the changes, it is quiet.
    const after = state(dir);
    const again = rerun(dir);
    expect(reportLines(again.stderr)).toEqual([]);
    expect(again.stderr).toContain(OLD_DEP);
    expect(state(dir)).toEqual(after);
    applyAdvice(dir);
    const done = rerun(dir);
    expect(done.status, done.stderr).toBe(0);
    expect(done.stderr).toContain('Already up to date');
    expect(done.stderr).not.toContain('⚠');
  });

  it('--dry-run reports what the real run does and writes nothing', () => {
    const dir = project020({ selfCheck: true });
    const before = state(dir);
    const dry = rerun(dir, ['--dry-run']);
    expect(dry.status, dry.stderr).toBe(0);
    expect(state(dir)).toEqual(before);
    const real = rerun(dir);
    expect(reportLines(dry.stderr)).toEqual(reportLines(real.stderr));
    const warnings = (e: string) => e.slice(e.indexOf('⚠'), e.lastIndexOf('⚠')).split('\n');
    expect(warnings(dry.stderr)).toEqual(warnings(real.stderr));
  });

  it('keeps an edited CLI-owned file and an edited plugin class byte for byte; the advice names the edited line', () => {
    const dir = project020();
    writeFileSync(join(dir, PROPS), `${read(dir, PROPS)}# my mirror\n`);
    // The author's class, edited: the dependency on its own line among others, elsewhere in the file.
    const edited = read(dir, PLUGIN_CLASS).replace(OLD_DEP, `@PluginDependency({ "plugin.acme-maps", "${LEGACY_RUNTIME_PLUGIN}" })`);
    writeFileSync(join(dir, PLUGIN_CLASS), `// Acme's copy\n${edited}`);
    const props = read(dir, PROPS);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(read(dir, PROPS)).toBe(props);
    expect(read(dir, PLUGIN_CLASS)).toBe(`// Acme's copy\n${edited}`);
    expect(r.stderr).toContain(`⚠ keep     ${PROPS}: edited since init wrote it`);
    expect(read(dir, PROPS + NEW_SUFFIX)).toBe(TEMPLATE_PROPS.toString());
    const lineNo = read(dir, PLUGIN_CLASS).split('\n').findIndex((l) => l.includes('plugin.acme-maps')) + 1;
    expect(r.stderr).toContain(
      `  ${PLUGIN_CLASS}:${lineNo}:\n    @PluginDependency({ "plugin.acme-maps", "${LEGACY_RUNTIME_PLUGIN}" })\n` +
        `  to\n    @PluginDependency({ "plugin.acme-maps", "${HOST_PLUGIN}" })`,
    );
  });

  it('a 0.2 self-check project: the 0.2 self-check classes are the author\'s and stay as they were', () => {
    const dir = project020({ selfCheck: true });
    const before = authorFiles(dir);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(authorFiles(dir)).toEqual(before);
    expect(read(dir, 'src/main/java/com/acme/map/TakxReactiveSelfCheck.java')).not.toContain('runtime-bundled');
  });

  it('a local 0.2 project: the SDK line names the new tarball and says how to pack it', () => {
    const dir = project020({ local: true });
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    const tgz = `file:vendor/takx-reactive-sdk-${REPO_VERSION}.tgz`;
    expect(r.stderr).toContain(`    "@takx-reactive/sdk": "file:vendor/takx-reactive-sdk-0.2.0.tgz",\n  to\n    "@takx-reactive/sdk": "${tgz}",\n`);
    expect(r.stderr).toContain('npm pack --pack-destination <this project>/web/vendor');
    applyAdvice(dir, { local: true });
    const done = rerun(dir);
    expect(done.stderr).toContain('Already up to date');
    expect(done.stderr).not.toContain('⚠');
  });

  it('without a manifest: the same advice, and every file of the author\'s is left as it was', () => {
    const dir = project020({ manifest: false });
    const before = authorFiles(dir);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(authorFiles(dir)).toEqual(before);
    expect(r.stderr).toContain(`  create   ${MANIFEST_PATH}`);
    expect(r.stderr).toContain(`    ${OLD_DEP}\n  to\n    ${NEW_DEP}`);
    expect(r.stderr).toContain(`    takxReactive.version=0.2.0\n  to\n    takxReactive.version=${REPO_VERSION}`);
  });

  it("doesn't follow a symlink out of src/ when it looks for the old dependency", () => {
    const dir = project020();
    applyAdvice(dir);
    const outside = tempDir('takx-cli-outside-');
    writeTree(outside, { 'Other.java': `@PluginDependency("${LEGACY_RUNTIME_PLUGIN}")\nclass Other {}\n` });
    symlinkSync(outside, join(dir, 'src/main/java/linked'));
    const r = rerun(dir);
    expect(r.stderr).not.toContain(LEGACY_RUNTIME_PLUGIN);
  });
});

// Review round 1 on PR #345: gradle.properties is read as Java reads it.
describe('init re-run: takxReactive.version as Java properties read it', () => {
  it('a repeated key: the last line counts, and that is the line printed', () => {
    const dir = project020();
    const props = read(dir, 'gradle.properties');
    writeFileSync(join(dir, 'gradle.properties'), `${props}\ntakxReactive.version: 0.2.1\n`);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`builds against takx-reactive 0.2.1`);
    expect(r.stderr).toContain(`    takxReactive.version: 0.2.1\n  to\n    takxReactive.version=${REPO_VERSION}`);
    // The other way round: the current version last, nothing to say about it.
    writeFileSync(join(dir, 'gradle.properties'), `${props}\ntakxReactive.version=${REPO_VERSION}\n`);
    expect(rerun(dir).stderr).not.toContain('builds against takx-reactive');
  });

  it('the key last in the file without a newline, with a value or bare, never throws', () => {
    const dir = project020();
    const props = read(dir, 'gradle.properties').replace(/^takxReactive\.version=.*\n/m, '');
    writeFileSync(join(dir, 'gradle.properties'), `${props}takxReactive.version=0.2.0`);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`    takxReactive.version=0.2.0\n  to\n    takxReactive.version=${REPO_VERSION}`);
    writeFileSync(join(dir, 'gradle.properties'), `${props}takxReactive.version`);
    const bare = rerun(dir);
    expect(bare.status, bare.stderr).toBe(0);
    expect(bare.stderr).not.toContain('TypeError');
    expect(bare.stderr).toContain(`    takxReactive.version\n  to\n    takxReactive.version=${REPO_VERSION}`);
  });
});
