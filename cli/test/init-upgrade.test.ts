import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync, rmSync, statSync, symlinkSync, writeFileSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { contentHash, MANIFEST_PATH, parseManifest } from '../src/init/manifest';
import { migrateMarker, NEW_SUFFIX } from '../src/init/upgrade';
import { cleanupAll, CLI_DIR, REPO_VERSION, runCli, tempDir, writeTree } from './testkit';

// Re-running init in an existing project (#73, docs/decisions/73-init-upgrade.md). Runs the built CLI.
afterAll(cleanupAll);

const ACME = ['--name', 'Acme Map', '--package', 'com.acme.map', '--yes'];
const TEMPLATE_GRADLE = readFileSync(join(CLI_DIR, 'src/templates/plugin/takx-reactive.gradle'));
const TAKX_JARS = 'gradle/takx-reactive/takx-jars-5.8.0.txt';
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
    expect(m.files['takx-reactive.gradle']).toMatchObject({ owner: 'cli', template: 'plugin/takx-reactive.gradle' });
    expect(m.files['gradlew']).toMatchObject({ owner: 'cli', template: 'wrapper/gradlew' });
    expect(m.files[TAKX_JARS]).toMatchObject({ owner: 'cli', template: `plugin/${TAKX_JARS}` });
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
    asIfOlderInitWrote(dir, 'takx-reactive.gradle', '// takx-reactive.gradle from an older template\n');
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
      '  upgrade  takx-reactive.gradle (unchanged since init wrote the 0.0.9 template)',
      `  update   ${MANIFEST_PATH}`,
    ]);
    expect(readFileSync(join(dir, 'takx-reactive.gradle'))).toEqual(TEMPLATE_GRADLE);
    expect(read(dir, 'gradle/wrapper/gradle-wrapper.properties')).toContain('gradle-8.14.3-');
    expect(manifestOf(dir).cliVersion).toBe(REPO_VERSION);
    const after = state(dir);
    for (const [f, s] of Object.entries(authorBefore)) {
      if (!['takx-reactive.gradle', 'gradle/wrapper/gradle-wrapper.properties', MANIFEST_PATH].includes(f)) expect(after[f], f).toBe(s);
    }
    expect(existsSync(join(dir, `takx-reactive.gradle${NEW_SUFFIX}`))).toBe(false);

    const second = rerun(dir);
    expect(second.stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(after);
  });

  it('upgrades the takx-reactive.gradle init shipped before the TAKX jar manifest, and adds the manifest (#88)', () => {
    expect(createHash('sha256').update(PRE_88_GRADLE).digest('hex')).toBe(PRE_88_GRADLE_SHA256);
    const dir = scaffold();
    // As a 0.1.0 init from before #88 left it: its takx-reactive.gradle, no TAKX jar manifest and no entry for one.
    asIfOlderInitWrote(dir, 'takx-reactive.gradle', PRE_88_GRADLE.toString(), REPO_VERSION);
    rmSync(join(dir, 'gradle/takx-reactive'), { recursive: true });
    const m = JSON.parse(read(dir, MANIFEST_PATH));
    delete m.files[TAKX_JARS];
    writeFileSync(join(dir, MANIFEST_PATH), `${JSON.stringify(m, null, 2)}\n`);

    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(reportLines(r.stderr)).toEqual([
      `  create   ${TAKX_JARS} (missing)`,
      `  upgrade  takx-reactive.gradle (unchanged since init wrote the ${REPO_VERSION} template)`,
      `  update   ${MANIFEST_PATH}`,
    ]);
    expect(readFileSync(join(dir, 'takx-reactive.gradle'))).toEqual(TEMPLATE_GRADLE);
    expect(readFileSync(join(dir, TAKX_JARS))).toEqual(readFileSync(join(CLI_DIR, 'src/templates/plugin', TAKX_JARS)));
    expect(manifestOf(dir).files[TAKX_JARS]).toMatchObject({ owner: 'cli', template: `plugin/${TAKX_JARS}` });
    expect(rerun(dir).stderr).toContain('Already up to date');
  });

  it('upgrades an unedited TAKX jar manifest; an edited one is kept with the template next to it', () => {
    const dir = scaffold();
    asIfOlderInitWrote(dir, TAKX_JARS, 'takx-version 5.8.0\njar old.jar\n old/\n');
    expect(reportLines(rerun(dir).stderr)).toContain(`  upgrade  ${TAKX_JARS} (unchanged since init wrote the 0.0.9 template)`);
    writeFileSync(join(dir, TAKX_JARS), `${read(dir, TAKX_JARS)} mine/\n`);
    const r = rerun(dir);
    expect(r.stderr).toContain(`⚠ keep     ${TAKX_JARS}: edited since init wrote it`);
    expect(existsSync(join(dir, `${TAKX_JARS}${NEW_SUFFIX}`))).toBe(true);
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
    asIfOlderInitWrote(dir, 'takx-reactive.gradle', '// older\n');
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(read(dir, 'web/vite.config.ts')).toBe(custom);
    expect(existsSync(join(dir, `web/vite.config.ts${NEW_SUFFIX}`))).toBe(false);
    expect(r.stderr).not.toContain('vite.config.ts');
  });
});

describe('init re-run: an edited CLI-owned file', () => {
  it('is kept, the template goes next to it, a warning says so, and a second run writes nothing', () => {
    const dir = scaffold();
    const edited = `${TEMPLATE_GRADLE.toString()}\n// my tweak\n`;
    writeFileSync(join(dir, 'takx-reactive.gradle'), edited);
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(
      `⚠ keep     takx-reactive.gradle: edited since init wrote it; the ${REPO_VERSION} template is in takx-reactive.gradle${NEW_SUFFIX}`,
    );
    expect(r.stderr).toContain('Kept 1 CLI-owned file you edited');
    expect(read(dir, 'takx-reactive.gradle')).toBe(edited);
    expect(readFileSync(join(dir, `takx-reactive.gradle${NEW_SUFFIX}`))).toEqual(TEMPLATE_GRADLE);

    const before = state(dir);
    const again = rerun(dir);
    expect(again.stderr).toContain('Nothing written');
    expect(state(dir)).toEqual(before);

    // --force doesn't replace it.
    expect(rerun(dir, ['--force']).stderr).toContain('--force has no effect on a re-run');
    expect(read(dir, 'takx-reactive.gradle')).toBe(edited);
  });

  it('is replaced only when named with --replace; author files cannot be named', () => {
    const dir = scaffold();
    writeFileSync(join(dir, 'takx-reactive.gradle'), '// mine\n');
    const bad = rerun(dir, ['--replace', 'build.gradle']);
    expect(bad.status).toBe(1);
    expect(bad.stderr).toContain('only CLI-owned files can be replaced');
    expect(read(dir, 'takx-reactive.gradle')).toBe('// mine\n');

    const r = rerun(dir, ['--replace', 'takx-reactive.gradle']);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('replace  takx-reactive.gradle (named with --replace');
    expect(readFileSync(join(dir, 'takx-reactive.gradle'))).toEqual(TEMPLATE_GRADLE);
  });

  it('--replace also removes the side file in the same run, so the next run is a no-op', () => {
    const dir = scaffold();
    writeFileSync(join(dir, 'takx-reactive.gradle'), '// mine\n');
    rerun(dir);
    expect(existsSync(join(dir, `takx-reactive.gradle${NEW_SUFFIX}`))).toBe(true);
    const dry = rerun(dir, ['--replace', 'takx-reactive.gradle', '--dry-run']);
    expect(reportLines(dry.stderr)).toContain(
      `  remove   takx-reactive.gradle${NEW_SUFFIX} (takx-reactive.gradle matches the ${REPO_VERSION} template now)`,
    );
    const r = rerun(dir, ['--replace', 'takx-reactive.gradle']);
    expect(reportLines(r.stderr)).toEqual(reportLines(dry.stderr));
    expect(existsSync(join(dir, `takx-reactive.gradle${NEW_SUFFIX}`))).toBe(false);
    const before = state(dir);
    expect(rerun(dir).stderr).toContain('Already up to date');
    expect(state(dir)).toEqual(before);
  });

  it('once the author takes the template, the side file is removed and upgrades apply again', () => {
    const dir = scaffold();
    writeFileSync(join(dir, 'takx-reactive.gradle'), '// mine\n');
    rerun(dir);
    writeFileSync(join(dir, 'takx-reactive.gradle'), readFileSync(join(dir, `takx-reactive.gradle${NEW_SUFFIX}`)));
    const r = rerun(dir);
    expect(reportLines(r.stderr)).toEqual([`  remove   takx-reactive.gradle${NEW_SUFFIX} (takx-reactive.gradle matches the ${REPO_VERSION} template now)`]);
    expect(existsSync(join(dir, `takx-reactive.gradle${NEW_SUFFIX}`))).toBe(false);
    asIfOlderInitWrote(dir, 'takx-reactive.gradle', '// older\n');
    expect(rerun(dir).stderr).toContain('upgrade  takx-reactive.gradle');
  });

  it('a Windows checkout (CRLF) of an unedited file counts as unedited', () => {
    const dir = scaffold();
    writeFileSync(join(dir, 'takx-reactive.gradle'), TEMPLATE_GRADLE.toString().replaceAll('\n', '\r\n'));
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
    writeFileSync(outside, 'outside\n');
    rmSync(join(dir, 'takx-reactive.gradle'));
    symlinkSync(outside, join(dir, 'takx-reactive.gradle'));
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('skip     takx-reactive.gradle: takx-reactive.gradle is a symlink');
    expect(read(dir, 'takx-reactive.gradle')).toBe('outside\n');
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
    writeFileSync(join(dir, 'takx-reactive.gradle'), '// hand-made\n');
    rmSync(join(dir, 'web/src/pages/Home.tsx'));
    const r = rerun(dir);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`No ${MANIFEST_PATH}`);
    expect(r.stderr).toContain('keep     takx-reactive.gradle: no record of init writing it');
    expect(read(dir, 'takx-reactive.gradle')).toBe('// hand-made\n');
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
    writeFileSync(join(dir, 'takx-reactive.gradle'), '// hand-made\n');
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
    expect(r.stderr).toContain("    apply from: 'takx-reactive.gradle'");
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
    asIfOlderInitWrote(dir, 'takx-reactive.gradle', '// older\n');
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
    writeFileSync(join(dir, 'takx-reactive.gradle'), '// older\n');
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
