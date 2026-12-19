import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join, relative, resolve, sep } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import {
  RUNTIME_RESERVED_IDS,
  classNameFor,
  defaultId,
  defaultName,
  defaultPackage,
  devPortFor,
  validateId,
  validateName,
  validatePackage,
} from '../src/init/names';
import { LOCAL_ARTIFACTS, localMavenRepo, mavenRepoProperties } from '../src/init/local';
import { renderText } from '../src/init/scaffold';
import { parseProjectConfig } from '../src/lib/project';
import { cleanupAll, CLI_DIR, REPO_VERSION, runCli, tempDir, writeTree } from './testkit';

// Runs the built CLI (npm test builds first), so the templates come from dist/templates as npm ships them.
afterAll(cleanupAll);

const ACME = ['--name', 'Acme Map', '--package', 'com.acme.map', '--yes'];
/** The gradle.properties line init records for a repository: a properties value, backslashes (Windows) escaped. */
const repoLine = (path: string) => `systemProp.maven.repo.local=${path.replaceAll('\\', '\\\\')}`;
const lines = (text: string) => text.split(/\r?\n/);

function tree(root: string): string[] {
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

const BINARY = /\.(png|jar|tgz)$/;

/** Every generated file: text as is (the version replaced, so a version bump doesn't churn the snapshot), binaries hashed. */
function snapshotOf(root: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const f of tree(root)) {
    const buf = readFileSync(join(root, f));
    out[f] = BINARY.test(f)
      ? `<binary ${buf.length} bytes, sha256 ${createHash('sha256').update(buf).digest('hex').slice(0, 16)}>`
      : buf.toString('utf-8').replaceAll(REPO_VERSION, '<version>');
    // The manifest's hashes cover files with the version in them; the hashes themselves are tested in init-upgrade.
    if (f === '.takx-reactive/manifest.json') out[f] = out[f]!.replace(/"[0-9a-f]{64}"/g, '"<sha256>"');
  }
  return out;
}

function scaffold(args: string[] = ACME, dirName = 'acme-map'): { dir: string; r: ReturnType<typeof runCli> } {
  const cwd = tempDir('takx-cli-init-');
  const r = runCli(['init', dirName, ...args], { cwd });
  return { dir: join(cwd, dirName), r };
}

const read = (dir: string, f: string) => readFileSync(join(dir, f), 'utf-8');

describe('init: the generated tree', () => {
  it('matches the snapshot', () => {
    const { dir, r } = scaffold();
    expect(r.status, r.stderr).toBe(0);
    expect(snapshotOf(dir)).toMatchSnapshot();
  });

  it('substitutes names, the id, the dev port and the version', () => {
    const { dir } = scaffold();
    const java = read(dir, 'src/main/java/com/acme/map/AcmeMapPlugin.java');
    expect(java).toContain('package com.acme.map;');
    expect(java).toContain('public class AcmeMapPlugin extends AAppPlugin');
    expect(java).toContain('static final String FAMILY = "com.acme.map";');
    expect(java).toContain('static final String TYPE = "Acme Map";');
    expect(java).toContain('@PluginDependency("plugin.takx-reactive-javafx")');
    const marker = parseProjectConfig(read(dir, 'takx-reactive.json'));
    expect(marker).toEqual({ schemaVersion: 1, pluginId: 'com.acme.map', devPort: devPortFor('com.acme.map') });
    expect(read(dir, 'settings.gradle')).toMatch(/^rootProject.name = 'com.acme.map'$/m);
    expect(read(dir, 'gradle.properties')).toMatch(new RegExp(`^takxReactive.version=${REPO_VERSION.replaceAll('.', '\\.')}$`, 'm'));
    expect(read(dir, 'gradle.properties')).toMatch(/^takxReactive.javaPackage=com.acme.map$/m);
    expect(read(dir, 'gradle.properties')).toMatch(/^takxReactive.buildWeb=true$/m);
    expect(read(dir, 'gradle.properties')).not.toContain('mavenLocal');
    const pkg = JSON.parse(read(dir, 'web/package.json'));
    expect(pkg.name).toBe('com.acme.map-web');
    expect(pkg.dependencies['@takx-reactive/sdk']).toBe(REPO_VERSION);
    expect(read(dir, 'web/index.html')).toContain('<title>Acme Map</title>');
    for (const f of tree(dir)) {
      // The manifest names each file's template (`plugin/src/main/java/__packagePath__/...`).
      if (!BINARY.test(f) && f !== '.takx-reactive/manifest.json') {
        expect(read(dir, f), f).not.toMatch(/\{\{\w+\}\}|__packagePath__|__className__|@if:/);
      }
    }
  });

  it('writes no TAKX jar list: it is private (#140, #112)', () => {
    const { dir } = scaffold();
    const all = tree(dir);
    expect(all.filter((f) => f.startsWith('gradle/takx-reactive/') || /takx-jars/.test(f))).toEqual([]);
    for (const f of all.filter((x) => !BINARY.test(x))) expect(read(dir, f), f).not.toMatch(/^takx-version /m);
  });

  it('builds with the takx-reactive Gradle plugin, resolved from Maven Central at takxReactive.version (#265)', () => {
    const { dir } = scaffold();
    expect(tree(dir)).not.toContain('takx-reactive.gradle');
    const build = read(dir, 'build.gradle');
    expect(build).toMatch(/^plugins \{\n {4}id 'dev\.atakreactive\.takx-reactive'\n\}$/m);
    expect(build).not.toMatch(/apply\s*\(?\s*from|takx-reactive\.gradle'/);
    const settings = read(dir, 'settings.gradle');
    // One place for the version: the plugin's comes from gradle.properties' takxReactive.version, like the bridge's.
    expect(settings).toContain("def takxReactiveVersion = settings.providers.gradleProperty('takxReactive.version').orNull?.trim()");
    expect(settings).toMatch(/^ {8}id 'dev\.atakreactive\.takx-reactive' version takxReactiveVersion$/m);
    expect(settings).toMatch(/^ {4}repositories \{\n {8}mavenCentral\(\)\n {4}\}$/m);
    expect(settings).not.toMatch(/mavenLocal/);
    expect(build).not.toMatch(/\bversion\s+['"]\d/);
  });

  it('web/vite.config.ts: relative base, loopback, strict port from the marker', () => {
    const { dir } = scaffold();
    const vite = read(dir, 'web/vite.config.ts');
    expect(vite).toMatch(/base: '\.\/'/);
    expect(vite).toMatch(/host: '127\.0\.0\.1'/);
    expect(vite).toMatch(/port: marker\.devPort/);
    expect(vite).toMatch(/strictPort: true/);
    expect(vite).toContain("'../takx-reactive.json'");
    expect(read(dir, 'web/index.html')).not.toMatch(/(src|href)="\//);
  });

  it('ships the Gradle wrapper from the repo (8.14.3), gradlew executable', () => {
    const { dir } = scaffold();
    // Windows has no executable bit (cli-windows, #107).
    if (process.platform !== 'win32') expect(statSync(join(dir, 'gradlew')).mode & 0o111).not.toBe(0);
    expect(readFileSync(join(dir, 'gradle/wrapper/gradle-wrapper.jar'))).toEqual(
      readFileSync(join(CLI_DIR, '..', 'gradle/wrapper/gradle-wrapper.jar')),
    );
    expect(read(dir, 'gradle/wrapper/gradle-wrapper.properties')).toContain('gradle-8.14.3-');
    expect(tree(dir)).toContain('.gitignore');
  });

  it('--port sets the dev port; the default is derived from the id, so two ids differ', () => {
    const { dir } = scaffold([...ACME, '--port', '6123']);
    expect(parseProjectConfig(read(dir, 'takx-reactive.json')).devPort).toBe(6123);
    expect(devPortFor('com.acme.map')).not.toBe(devPortFor('com.acme.other'));
  });

  it('derives every name from the directory with --yes (and warns about the placeholder package)', () => {
    const { dir, r } = scaffold(['--yes'], 'field-notes');
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('placeholder package com.example.fieldnotes');
    expect(existsSync(join(dir, 'src/main/java/com/example/fieldnotes/FieldNotesPlugin.java'))).toBe(true);
    expect(parseProjectConfig(read(dir, 'takx-reactive.json')).pluginId).toBe('com.example.fieldnotes');
  });

  it('--dry-run lists the files and writes nothing', () => {
    const { dir, r } = scaffold([...ACME, '--dry-run']);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('create settings.gradle');
    expect(r.stderr).not.toContain('takx-reactive.gradle');
    expect(r.stderr).toContain('create src/main/java/com/acme/map/AcmeMapPlugin.java');
    expect(existsSync(dir)).toBe(false);
  });
});

describe('init: the Java follows the Jandex rules', () => {
  const javaFiles = (dir: string) => tree(dir).filter((f) => f.endsWith('.java'));

  it.each([[[]], [['--self-check']]])('no anonymous classes and no enum with constructor arguments %j', (extra) => {
    const { dir } = scaffold([...ACME, ...extra]);
    const files = javaFiles(dir);
    expect(files.length).toBeGreaterThan(0);
    for (const f of files) {
      const src = read(dir, f);
      // `new Foo(...) {` or `new Foo<>() {`: an anonymous class.
      expect(src, f).not.toMatch(/\bnew\s+[\w.<>?,\s]+\([^;{}]*\)\s*\{/);
      // An enum constant list with arguments: `enum E { A(1), ... }`.
      expect(src, f).not.toMatch(/\benum\s+\w+\s*\{[^}]*\w\s*\(/);
    }
  });
});

describe('init --self-check', () => {
  it('a normal scaffold has no self-check code at all', () => {
    const { dir } = scaffold();
    for (const f of tree(dir)) {
      if (!BINARY.test(f) && f !== '.takx-reactive/manifest.json') {
        expect(read(dir, f), f).not.toMatch(/SelfCheck|selfCheck|TAKX_REACTIVE_RESULTS_DIR/);
      }
    }
  });

  it('adds the overlay: two classes, two lines in the plugin class, the page module and its import', () => {
    const { dir, r } = scaffold([...ACME, '--self-check']);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain("don't ship it");
    const added = tree(dir).filter((f) => /self-?check/i.test(f));
    expect(added.sort()).toEqual([
      'src/main/java/com/acme/map/TakxReactiveSelfCheck.java',
      'src/main/java/com/acme/map/TakxReactiveSelfCheckBridge.java',
      'web/src/selfCheck.ts',
    ]);
    const plugin = read(dir, 'src/main/java/com/acme/map/AcmeMapPlugin.java');
    expect(plugin).toContain('final TakxReactiveSelfCheck selfCheck = TakxReactiveSelfCheck.attach(builder);');
    expect(plugin).toContain('selfCheck.start(panel);');
    expect(read(dir, 'web/src/main.tsx')).toContain("import './selfCheck';");
    // #76: App reports its React state, so a dev session can tell a hot update from a reload.
    expect(read(dir, 'web/src/App.tsx')).toContain('  useSelfCheckMount();\n');
    expect(read(dir, 'src/main/java/com/acme/map/TakxReactiveSelfCheck.java')).toContain('"dev-hmr"');
    expect(read(dir, 'src/main/java/com/acme/map/TakxReactiveSelfCheck.java')).toContain('"dev-reconnect"');
    expect(read(dir, 'src/main/java/com/acme/map/TakxReactiveSelfCheck.java')).toContain('"TAKX_REACTIVE_RESULTS_DIR"');
    // #308: the runtime is this plugin's own relocated copy, on the JavaFX host. The expected class name must not be a
    // string naming the runtime's package: the Gradle plugin relocates such strings too, and the check would pass on
    // any runtime.
    const selfCheck = read(dir, 'src/main/java/com/acme/map/TakxReactiveSelfCheck.java');
    expect(selfCheck).toContain('check("runtime-bundled"');
    expect(selfCheck).toContain('"takxr." + TakxReactiveBuildInfo.PLUGIN_ID.replaceAll("[.-]", "_")');
    expect(selfCheck).toContain('panel.hostProblem()');
    expect(selfCheck).not.toMatch(/"dev[./]atakreactive[./]takx[./]runtime/);
    // Apart from those lines, the plugin class is the normal scaffold's.
    const plain = scaffold().dir;
    const strip = (s: string) => s.split('\n').filter((l) => !/selfCheck|SelfCheck/.test(l)).join('\n');
    expect(strip(plugin)).toBe(read(plain, 'src/main/java/com/acme/map/AcmeMapPlugin.java'));
  });
});

describe('init: names and ids', () => {
  it.each([
    [['--id', 'Com.Acme'], 'Invalid plugin id "Com.Acme"'],
    [['--id', 'a'.repeat(65)], 'Invalid plugin id'],
    [['--id', 'acme map'], 'Invalid plugin id'],
    [['--id', '.hidden'], 'Invalid plugin id'],
    [['--id', 'takx-reactive-example'], "takx-reactive's own"],
    [['--id', 'takx-reactive-runtime'], "takx-reactive's own"],
    [['--id', 'takx'], 'the runtime reserves it'],
    [['--id', 'unknown'], 'the runtime reserves it'],
    [['--package', 'acme'], 'at least two segments'],
    [['--package', 'com.Acme.map'], 'segment "Acme"'],
    [['--package', 'com.class.map'], 'Java keyword'],
    [['--package', 'com.1acme'], 'segment "1acme"'],
    [['--package', 'dev.atakreactive.takx.example'], "takx-reactive's own"],
    [['--package', 'dev.atakreactive.mine'], "takx-reactive's own"],
    [['--package', 'gov.takx.mine'], 'reserved'],
    [['--name', 'takx-reactive Example'], "example plugin's TAKX app type"],
    [['--name', 'Acme/Map'], 'Invalid name'],
    [['--name', 'Acme "Map"'], 'Invalid name'],
    [['--name', '1st'], 'Invalid name'],
  ])('refuses %j', (bad, message) => {
    const args = ['--name', 'Acme Map', '--package', 'com.acme.map', '--yes'];
    for (let i = 0; i < bad.length; i += 2) {
      const at = args.indexOf(bad[i]!);
      if (at >= 0) args.splice(at, 2);
      args.push(bad[i]!, bad[i + 1]!);
    }
    const { dir, r } = scaffold(args);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(message);
    expect(existsSync(dir)).toBe(false);
  });

  it('derives names', () => {
    expect(defaultName('acme-map')).toBe('Acme Map');
    expect(defaultName('2024_fieldNotes')).toBe('Field Notes');
    expect(defaultName('---')).toBe('My Plugin');
    expect(defaultPackage('Acme Map')).toBe('com.example.acmemap');
    expect(defaultPackage('Class')).toBe('com.example.plugin');
    expect(defaultId('com.acme.map')).toBe('com.acme.map');
    expect(defaultId(`com.${'x'.repeat(70)}.tool`)).toBe('tool');
    expect(classNameFor('Acme Map')).toBe('AcmeMapPlugin');
    expect(classNameFor('Map Plugin')).toBe('MapPlugin');
    for (const n of ['Acme Map', 'x', 'A.b_c-d 1']) expect(validateName(n)).toBeNull();
    for (const p of ['com.acme.map', 'org.x_y.z9']) expect(validatePackage(p)).toBeNull();
    for (const id of ['com.acme.map', 'a', 'my-plugin_2']) expect(validateId(id)).toBeNull();
  });

  it("mirrors the runtime's reserved ids (HostEventRules.RESERVED_IDS)", () => {
    const rt = join(CLI_DIR, '..', 'runtime/src/main/java/dev/atakreactive/takx/runtime');
    const rules = readFileSync(join(rt, 'HostEventRules.java'), 'utf-8');
    const set = /RESERVED_IDS\s*=\s*Set\.of\(([^)]*)\)/.exec(rules)?.[1];
    expect(set, 'RESERVED_IDS = Set.of(...) not found').toBeDefined();
    // Each element is a constant `[Class.]NAME`; resolve it in the runtime's sources.
    const values = set!.split(',').map((ref) => {
      const [cls, name] = ref.trim().includes('.') ? ref.trim().split('.') : ['HostEventRules', ref.trim()];
      const src = readFileSync(join(rt, `${cls}.java`), 'utf-8');
      const v = new RegExp(`\\b${name}\\s*=\\s*"([^"]*)"`).exec(src)?.[1];
      expect(v, `${cls}.${name}`).toBeDefined();
      return v!;
    });
    expect([...RUNTIME_RESERVED_IDS].sort()).toEqual(values.sort());
  });

  it('dev ports are in 5180-5979', () => {
    for (const id of ['a', 'b', 'com.acme.map', 'x'.repeat(64)]) {
      expect(devPortFor(id)).toBeGreaterThanOrEqual(5180);
      expect(devPortFor(id)).toBeLessThan(5980);
    }
  });
});

describe('init: never overwrites', () => {
  it('refuses a non-empty directory without --force, writing nothing', () => {
    const cwd = tempDir();
    writeTree(join(cwd, 'acme'), { 'notes.txt': 'mine' });
    const r = runCli(['init', 'acme', ...ACME], { cwd });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('is not empty (notes.txt)');
    expect(r.stderr).toContain('--force');
    expect(tree(join(cwd, 'acme'))).toEqual(['notes.txt']);
  });

  it('a directory with only .git counts as empty', () => {
    const cwd = tempDir();
    mkdirSync(join(cwd, 'acme', '.git'), { recursive: true });
    const r = runCli(['init', 'acme', ...ACME], { cwd });
    expect(r.status, r.stderr).toBe(0);
  });

  it('--force adds the missing files and keeps existing ones byte for byte', () => {
    const cwd = tempDir();
    const mine = { 'build.gradle': '// my build\n', 'web/vite.config.ts': '// my vite config\n', 'README.md': 'mine\n' };
    writeTree(join(cwd, 'acme'), mine);
    const r = runCli(['init', 'acme', ...ACME, '--force'], { cwd });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toMatch(/Kept 2 existing files/);
    for (const [f, content] of Object.entries(mine)) expect(read(join(cwd, 'acme'), f)).toBe(content);
    expect(existsSync(join(cwd, 'acme', 'settings.gradle'))).toBe(true);
    expect(existsSync(join(cwd, 'acme', 'takx-reactive.gradle'))).toBe(false);
  });

  it('in an existing project, refuses the new-project flags and changes nothing (re-runs: init-upgrade.test.ts)', () => {
    const { dir } = scaffold();
    const before = snapshotOf(dir);
    const r = runCli(['init', '.', ...ACME], { cwd: dir });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('--name, --package only apply to a new project');
    expect(snapshotOf(dir)).toEqual(before);
  });

  it('refuses a file as the target', () => {
    const cwd = tempDir();
    writeFileSync(join(cwd, 'acme'), 'x');
    const r = runCli(['init', 'acme', ...ACME], { cwd });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('is not a directory');
  });
});

describe('init --local', () => {
  /** A stand-in takx-reactive checkout whose SDK packs without a build. */
  function fakeCheckout(version = REPO_VERSION): string {
    const root = tempDir('takx-cli-checkout-');
    writeTree(root, {
      'version.txt': `${version}\n`,
      'sdk/package.json': JSON.stringify({ name: '@takx-reactive/sdk', version, files: ['index.js'] }),
      'sdk/index.js': 'export const x = 1;\n',
    });
    return root;
  }

  it('points Gradle at ~/.m2 and web/ at the packed SDK, and warns when ~/.m2 lacks the jars', () => {
    const checkout = fakeCheckout();
    const { dir, r } = scaffold([...ACME, '--local', checkout]);
    expect(r.status, r.stderr).toBe(0);
    expect(read(dir, 'gradle.properties')).toMatch(/^takxReactive.mavenLocal=true$/m);
    // The Gradle plugin from ~/.m2 too: its artifact (group dev.atakreactive) and its marker (dev.atakreactive.takx-reactive).
    const settings = read(dir, 'settings.gradle');
    expect(settings).toContain(String.raw`        mavenLocal { content { includeGroupByRegex 'dev\\.atakreactive(\\..*)?' } }`);
    expect(settings).toContain(String.raw`        mavenCentral { content { excludeGroupByRegex 'dev\\.atakreactive(\\..*)?' } }`);
    expect(settings).not.toMatch(/^ {8}mavenCentral\(\)$/m);
    const tgz = `takx-reactive-sdk-${REPO_VERSION}.tgz`;
    expect(JSON.parse(read(dir, 'web/package.json')).dependencies['@takx-reactive/sdk']).toBe(`file:vendor/${tgz}`);
    expect(readFileSync(join(dir, 'web/vendor', tgz)).subarray(0, 2)).toEqual(Buffer.from([0x1f, 0x8b]));
    // The test kit's HOME is a fresh temp dir, so nothing is in its ~/.m2.
    expect(r.stderr).toContain(`dev.atakreactive:takx-bridge:${REPO_VERSION} is not in ~/.m2`);
    expect(r.stderr).toContain(`dev.atakreactive:takx-gradle-plugin:${REPO_VERSION} is not in ~/.m2`);
    expect(r.stderr).toContain(`./gradlew publishToMavenLocal in ${checkout}`);
  });

  /** A local Maven repository holding the poms of `artifacts` at `version`. */
  function fakeRepo(artifacts: readonly string[] = LOCAL_ARTIFACTS, version = REPO_VERSION): string {
    const repo = tempDir('takx-cli-m2-');
    for (const a of artifacts) writeTree(repo, { [`dev/atakreactive/${a}/${version}/${a}-${version}.pom`]: '<project/>\n' });
    return repo;
  }

  it('without a repository in the environment: no systemProp line, and the warning names ~/.m2', () => {
    const { dir, r } = scaffold([...ACME, '--local', fakeCheckout()]);
    expect(r.status, r.stderr).toBe(0);
    expect(read(dir, 'gradle.properties')).not.toMatch(/^systemProp\.maven\.repo\.local/m);
    expect(r.stderr).toContain(`dev.atakreactive:takx-runtime-dev:${REPO_VERSION} is not in ~/.m2`);
  });

  // #308: with MAVEN_REPO_LOCAL set, init checked ~/.m2 and warned, though the build then found the jars.
  it('honours $MAVEN_REPO_LOCAL: checks that repository, records it in gradle.properties, no false warning', () => {
    const checkout = fakeCheckout();
    const repo = fakeRepo();
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME, '--local', checkout], { cwd, env: { MAVEN_REPO_LOCAL: repo } });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).not.toContain('is not in');
    expect(r.stderr).toContain(`from ${repo} ($MAVEN_REPO_LOCAL, recorded in gradle.properties)`);
    const dir = join(cwd, 'acme');
    expect(lines(read(dir, 'gradle.properties'))).toContain(repoLine(repo));
    // The line is this machine's, not the template's: the manifest keeps the template's hash, so a re-run is quiet.
    const again = runCli(['init'], { cwd: dir });
    expect(again.status, again.stderr).toBe(0);
    expect(again.stderr).toContain('Already up to date');
    expect(again.stderr).not.toContain('⚠');
  });

  it('warns about each artifact missing from $MAVEN_REPO_LOCAL by path, with the publish command for it', () => {
    const checkout = fakeCheckout();
    const repo = fakeRepo(['takx-bridge', 'takx-gradle-plugin']);
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME, '--local', checkout], { cwd, env: { MAVEN_REPO_LOCAL: repo } });
    expect(r.status, r.stderr).toBe(0);
    for (const a of ['takx-runtime', 'takx-runtime-dev']) {
      expect(r.stderr).toContain(`dev.atakreactive:${a}:${REPO_VERSION} is not in ${repo} ($MAVEN_REPO_LOCAL)`);
    }
    expect(r.stderr).not.toContain('takx-bridge:');
    expect(r.stderr).toContain(`run ./gradlew -Dmaven.repo.local=${repo} publishToMavenLocal in ${checkout}`);
  });

  // Review round 1 on PR #345.
  it('a plain init (not --local) records no repository, whatever $MAVEN_REPO_LOCAL says', () => {
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME], { cwd, env: { MAVEN_REPO_LOCAL: fakeRepo() } });
    expect(r.status, r.stderr).toBe(0);
    expect(read(join(cwd, 'acme'), 'gradle.properties')).not.toContain('maven.repo.local');
    expect(r.stderr).not.toContain('Local mode');
  });

  it('--force keeping an existing gradle.properties: says the repository was not recorded and prints the line', () => {
    const repo = fakeRepo();
    const cwd = tempDir();
    writeTree(cwd, { 'acme/gradle.properties': 'org.gradle.jvmargs=-Xmx1g\n' });
    const r = runCli(['init', 'acme', ...ACME, '--force', '--local', fakeCheckout()], { cwd, env: { MAVEN_REPO_LOCAL: repo } });
    expect(r.status, r.stderr).toBe(0);
    expect(read(join(cwd, 'acme'), 'gradle.properties')).toBe('org.gradle.jvmargs=-Xmx1g\n');
    expect(r.stderr).toContain(`from ${repo} ($MAVEN_REPO_LOCAL, not recorded: gradle.properties was kept)`);
    expect(r.stderr).toContain(`gradle.properties existed and was kept, so builds read ~/.m2 unless you add this line to it:\n    ${repoLine(repo)}`);
    expect(r.stderr).not.toContain('recorded in gradle.properties');
    // Already there: it counts as recorded.
    const cwd2 = tempDir();
    writeTree(cwd2, { 'acme/gradle.properties': `${repoLine(repo)}\n` });
    const r2 = runCli(['init', 'acme', ...ACME, '--force', '--local', fakeCheckout()], { cwd: cwd2, env: { MAVEN_REPO_LOCAL: repo } });
    expect(r2.status, r2.stderr).toBe(0);
    expect(r2.stderr).toContain(`from ${repo} (systemProp.maven.repo.local in ${join(cwd2, 'acme', 'gradle.properties')})`);
    expect(r2.stderr).not.toContain('not recorded');
    expect(r2.stderr).not.toContain('is not what Gradle reads');
  });

  it('warns when $GRADLE_OPTS names another repository than $MAVEN_REPO_LOCAL, and checks the one Gradle reads', () => {
    const repo = fakeRepo();
    const mine = tempDir('takx-cli-m2-unused-');
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME, '--local', fakeCheckout()], {
      cwd,
      env: { MAVEN_REPO_LOCAL: mine, GRADLE_OPTS: `-Dmaven.repo.local=${repo}` },
    });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`$MAVEN_REPO_LOCAL (${mine}) is not what Gradle reads: -Dmaven.repo.local in $GRADLE_OPTS takes precedence; init checked ${repo}.`);
    expect(r.stderr).not.toContain('is not in');
    expect(read(join(cwd, 'acme'), 'gradle.properties')).not.toContain(mine);
  });

  // #348: the Gradle home's systemProp beats the launcher's -D, so init checks it and blames it, recording nothing.
  it("checks the Gradle home's systemProp over -Dmaven.repo.local in $GRADLE_OPTS, and says which one Gradle reads", () => {
    const repo = fakeRepo();
    const other = tempDir('takx-cli-m2-unused-');
    const gradleHome = tempDir('takx-cli-gradle-home-');
    const homeProps = join(gradleHome, 'gradle.properties');
    writeFileSync(homeProps, `${repoLine(repo)}\n`);
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME, '--local', fakeCheckout()], {
      cwd,
      env: { GRADLE_USER_HOME: gradleHome, GRADLE_OPTS: `-Dmaven.repo.local=${other}`, MAVEN_REPO_LOCAL: other },
    });
    expect(r.status, r.stderr).toBe(0);
    for (const loser of ['-Dmaven.repo.local in $GRADLE_OPTS', '$MAVEN_REPO_LOCAL']) {
      expect(r.stderr).toContain(
        `${loser} (${other}) is not what Gradle reads: systemProp.maven.repo.local in ${homeProps} takes precedence; init checked ${repo}.`,
      );
    }
    expect(r.stderr).not.toContain('is not in');
    expect(read(join(cwd, 'acme'), 'gradle.properties')).not.toMatch(/^systemProp\.maven\.repo\.local/m);
  });

  it('honours -Dmaven.repo.local in $GRADLE_OPTS, and a systemProp in the Gradle user home without writing it', () => {
    const repo = fakeRepo();
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME, '--local', fakeCheckout()], { cwd, env: { GRADLE_OPTS: `-Xmx1g -Dmaven.repo.local=${repo}` } });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).not.toContain('is not in');
    expect(lines(read(join(cwd, 'acme'), 'gradle.properties'))).toContain(repoLine(repo));

    const gradleHome = tempDir('takx-cli-gradle-home-');
    writeFileSync(join(gradleHome, 'gradle.properties'), `org.gradle.daemon=false\nsystemProp.maven.repo.local=${repo}\n`);
    const cwd2 = tempDir();
    const r2 = runCli(['init', 'acme', ...ACME, '--local', fakeCheckout()], { cwd: cwd2, env: { GRADLE_USER_HOME: gradleHome } });
    expect(r2.status, r2.stderr).toBe(0);
    expect(r2.stderr).not.toContain('is not in');
    // Gradle reads its own gradle.properties on every build: nothing to record in the project.
    expect(read(join(cwd2, 'acme'), 'gradle.properties')).not.toMatch(/^systemProp\.maven\.repo\.local/m);
  });

  it('takes the checkout from TAKX_REACTIVE_LOCAL, and builds against its version', () => {
    const checkout = fakeCheckout('9.8.7');
    const cwd = tempDir();
    const r = runCli(['init', 'acme', ...ACME], { cwd, env: { TAKX_REACTIVE_LOCAL: checkout } });
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('builds against 9.8.7');
    expect(read(join(cwd, 'acme'), 'gradle.properties')).toMatch(/^takxReactive.version=9\.8\.7$/m);
  });

  it('refuses a directory that is not a takx-reactive checkout', () => {
    const { dir, r } = scaffold([...ACME, '--local', tempDir()]);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('is not a takx-reactive checkout');
    expect(existsSync(dir)).toBe(false);
  });
});

describe('template rendering', () => {
  it('applies @if lines and substitutions, and rejects unknown keys and flags', () => {
    const t = 'a={{x}}\nkeep # @if:on\ndrop // @if:off\n{/* @if:on */}\nend';
    expect(renderText(t, { x: '1' }, { on: true, off: false })).toBe('a=1\nkeep\n\nend');
    expect(() => renderText('{{y}}', {}, {})).toThrow(/unknown template variable/);
    expect(() => renderText('x // @if:nope', {}, {})).toThrow(/unknown @if flag/);
  });
});

describe('init --local: the Maven repository (#308)', () => {
  const HOME = '/home/u';
  // The order measured on Gradle 8.14.3, with and without the daemon (#348): the Gradle home's systemProp, the
  // project's, -D in $GRADLE_OPTS, -D in $JAVA_OPTS, then $MAVEN_REPO_LOCAL (init's own), else ~/.m2.
  it("reads the environment's sources in Gradle's order: $GRADLE_OPTS, $JAVA_OPTS, $MAVEN_REPO_LOCAL, ~/.m2", () => {
    expect(localMavenRepo({ HOME }, '/w')).toEqual({ path: resolve('/home/u/.m2/repository'), source: '~/.m2', transient: false });
    expect(localMavenRepo({ HOME, MAVEN_REPO_LOCAL: 'scratch/m2' }, '/w')).toEqual({
      path: resolve('/w/scratch/m2'),
      source: '$MAVEN_REPO_LOCAL',
      transient: true,
    });
    // -D in the JVM options wins over $MAVEN_REPO_LOCAL, which Gradle never reads: said, not silently checked instead.
    expect(localMavenRepo({ HOME, MAVEN_REPO_LOCAL: 'scratch/m2', GRADLE_OPTS: '-Dmaven.repo.local=/x' }, '/w')).toEqual({
      path: resolve('/x'),
      source: '-Dmaven.repo.local in $GRADLE_OPTS',
      transient: true,
      overridden: [`$MAVEN_REPO_LOCAL (${resolve('/w/scratch/m2')}) is not what Gradle reads: -Dmaven.repo.local in $GRADLE_OPTS takes precedence`],
    });
    // The same path from both: nothing to say.
    expect(localMavenRepo({ HOME, MAVEN_REPO_LOCAL: '/x', GRADLE_OPTS: '-Dmaven.repo.local=/x' }, '/w').overridden).toBeUndefined();
    // gradlew runs `java $JAVA_OPTS $GRADLE_OPTS`, and the JVM keeps the last -D: $GRADLE_OPTS wins.
    expect(localMavenRepo({ HOME, JAVA_OPTS: '-Dmaven.repo.local=/j', GRADLE_OPTS: '-Dmaven.repo.local=/g' }, '/w')).toEqual({
      path: resolve('/g'),
      source: '-Dmaven.repo.local in $GRADLE_OPTS',
      transient: true,
      overridden: [`-Dmaven.repo.local in $JAVA_OPTS (${resolve('/j')}) is not what Gradle reads: -Dmaven.repo.local in $GRADLE_OPTS takes precedence`],
    });
    expect(localMavenRepo({ HOME, JAVA_OPTS: '-Dmaven.repo.local=/j', MAVEN_REPO_LOCAL: '/m' }, '/w')).toMatchObject({
      path: resolve('/j'),
      source: '-Dmaven.repo.local in $JAVA_OPTS',
    });
    // Repeated in one variable: the last.
    expect(localMavenRepo({ HOME, GRADLE_OPTS: '-Dmaven.repo.local=/g1 -Xmx1g -Dmaven.repo.local=/g2' }, '/w').path).toBe(resolve('/g2'));
    expect(localMavenRepo({ HOME, JAVA_OPTS: "-Dmaven.repo.local=/j1 '-Dmaven.repo.local=/j 2'" }, '/w').path).toBe(resolve('/j 2'));
    expect(localMavenRepo({ HOME, GRADLE_OPTS: '-Xmx1g "-Dmaven.repo.local=/a b/m2" -Dx=y' }, '/w').path).toBe(resolve('/a b/m2'));
    expect(localMavenRepo({ HOME, GRADLE_OPTS: '-Dmaven.repo.local="/d e/m2"' }, '/w').path).toBe(resolve('/d e/m2'));
    expect(localMavenRepo({ HOME, JAVA_OPTS: "-Dmaven.repo.local='/c/m2'" }, '/w')).toMatchObject({ path: resolve('/c/m2'), source: '-Dmaven.repo.local in $JAVA_OPTS' });
    // -Dmaven.repo.localX is another property.
    expect(localMavenRepo({ HOME, GRADLE_OPTS: '-Dmaven.repo.localX=/x' }, '/w').source).toBe('~/.m2');
    // The default, named explicitly, needs no line in the project.
    expect(localMavenRepo({ HOME, MAVEN_REPO_LOCAL: '/home/u/.m2/repository' }, '/w').transient).toBe(false);
  });

  it("ranks the Gradle home's systemProp (its last one) above the project's, $GRADLE_OPTS/$JAVA_OPTS and $MAVEN_REPO_LOCAL", () => {
    const gradleHome = tempDir('takx-cli-gradle-home-');
    const homeProps = join(gradleHome, 'gradle.properties');
    writeFileSync(homeProps, 'systemProp.maven.repo.local=/first\nsystemProp.maven.repo.local=/last');
    const env = { HOME, GRADLE_USER_HOME: gradleHome };
    const wins = `systemProp.maven.repo.local in ${homeProps} takes precedence`;
    expect(localMavenRepo(env, '/w')).toEqual({ path: resolve('/last'), source: `systemProp.maven.repo.local in ${homeProps}`, transient: false });
    // The launcher's -D loses to every systemProp (#348): Gradle reads the Gradle home's, and init blames it.
    const r = localMavenRepo({ ...env, GRADLE_OPTS: '-Dmaven.repo.local=/g', JAVA_OPTS: '-Dmaven.repo.local=/j', MAVEN_REPO_LOCAL: '/mine' }, '/w');
    expect(r).toMatchObject({ path: resolve('/last'), transient: false });
    expect(r.overridden).toEqual([
      `-Dmaven.repo.local in $GRADLE_OPTS (${resolve('/g')}) is not what Gradle reads: ${wins}`,
      `-Dmaven.repo.local in $JAVA_OPTS (${resolve('/j')}) is not what Gradle reads: ${wins}`,
      `$MAVEN_REPO_LOCAL (${resolve('/mine')}) is not what Gradle reads: ${wins}`,
    ]);
    // Above a project's own line too. (A rooted path is on the project's drive on Windows, as the build's JVM reads it.)
    const project = tempDir('takx-cli-project-');
    writeFileSync(join(project, 'gradle.properties'), 'systemProp.maven.repo.local=/project\n');
    expect(localMavenRepo(env, '/w', project)).toMatchObject({
      path: resolve(project, '/last'),
      overridden: [`systemProp.maven.repo.local in ${join(project, 'gradle.properties')} (${resolve(project, '/project')}) is not what Gradle reads: ${wins}`],
    });
    // A relative path is the build's: taken from the project directory, not the Gradle home.
    writeFileSync(homeProps, 'systemProp.maven.repo.local=rel/m2\n');
    expect(localMavenRepo(env, '/w', '/p').path).toBe(resolve('/p/rel/m2'));
  });

  it("ranks a project's existing systemProp above $GRADLE_OPTS/$JAVA_OPTS and $MAVEN_REPO_LOCAL, and records nothing", () => {
    const project = tempDir('takx-cli-project-');
    const props = join(project, 'gradle.properties');
    writeFileSync(props, 'org.gradle.jvmargs=-Xmx1g\nsystemProp.maven.repo.local=C:\\\\m2\nsystemProp.maven.repo.local=m2\n');
    const r = localMavenRepo({ HOME, GRADLE_OPTS: '-Dmaven.repo.local=/g', MAVEN_REPO_LOCAL: '/g' }, '/w', project);
    expect(r).toEqual({
      path: resolve(project, 'm2'),
      source: `systemProp.maven.repo.local in ${props}`,
      transient: false,
      overridden: [
        `-Dmaven.repo.local in $GRADLE_OPTS (${resolve('/g')}) is not what Gradle reads: systemProp.maven.repo.local in ${props} takes precedence`,
        `$MAVEN_REPO_LOCAL (${resolve('/g')}) is not what Gradle reads: systemProp.maven.repo.local in ${props} takes precedence`,
      ],
    });
    expect(mavenRepoProperties(r)).toBe('');
  });

  it('writes a properties line only for a repository the environment names, escaping backslashes', () => {
    expect(mavenRepoProperties({ path: '/home/u/.m2/repository', source: '~/.m2', transient: false })).toBe('');
    const lines = mavenRepoProperties({ path: 'C:\\scratch\\m2', source: '$MAVEN_REPO_LOCAL', transient: true });
    expect(lines).toMatch(/^systemProp\.maven\.repo\.local=C:\\\\scratch\\\\m2$/m);
    expect(lines.split('\n').filter((l) => l && !l.startsWith('#'))).toHaveLength(1);
  });
});

describe('init: what to do next', () => {
  it('says the plugin bundles the runtime and needs the JavaFX host in TAKX', () => {
    const { r } = scaffold();
    expect(r.status, r.stderr).toBe(0);
    const out = r.stdout + r.stderr;
    expect(out).toContain('-> build/libs/plugin.com.acme.map-0.1.0.jar, with the takx-reactive runtime bundled in.');
    expect(out).toContain('JavaFX host (plugin.takx-reactive-javafx)');
    expect(out).toContain('takx-reactive install-runtime, then the plugin with takx-reactive build --install');
    expect(out).not.toContain('next to the takx-reactive runtime');
  });
});
