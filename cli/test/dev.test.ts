// `takx-reactive dev`, run as the built CLI against the fake TAKX install (#70/#74's kit) and a project whose
// ./gradlew is a stub (makeBuildableProject). Since 0.3 (#307) the dev jar bundles the dev runtime, and TAKX holds the
// JavaFX host: dev installs only the plugin's dev jar. The real TAKX: the PR's sessions.
import { spawn, type ChildProcess } from 'node:child_process';
import { createServer, type Server } from 'node:net';
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { freshPrefsFile } from '../src/dev/autostart';
import { makeFakeJdk } from './fixtures/toolchain';
import { writeBundledPluginJar } from './fixtures/runtimeJar';
import {
  bundledManifest,
  CLI_DIR,
  CLI_ENTRY,
  cleanEnv,
  cleanupAll,
  freePort,
  makeBuildableProject,
  makeFakeTakx,
  pluginJarEntries,
  REPO_VERSION,
  runCli,
  tempDir,
  waitFor,
  writeTree,
  type BuildableProject,
  type FakeTakx,
  type RunResult,
} from './testkit';

const children: ChildProcess[] = [];
const servers: Server[] = [];
afterEach(async () => {
  for (const c of children.splice(0)) if (c.exitCode === null) c.kill('SIGKILL');
  for (const s of servers.splice(0)) await new Promise((r) => s.close(r));
  cleanupAll();
});

const ID = 'com.acme.map';
const APP = 'com.acme.map/Acme Map';
const JAR = `plugin.${ID}-0.1.0.jar`;
const HOST = 'plugin.takx-reactive-javafx-1.0.0.jar';

interface Setup {
  p: BuildableProject;
  takx: FakeTakx;
  port: number;
  /** HOME (and so XDG_STATE_HOME) shared by every run of this setup, as on an author's machine. */
  home: string;
  env: Record<string, string>;
  run(args: string[], extra?: Record<string, string | undefined>): RunResult;
}

/** A project in dev with the JavaFX host in a fake TAKX; `withVite` links the CLI's Vite into web/ as its own. */
function setup(
  o: { running?: boolean; withVite?: boolean; prefs?: string | null; id?: string; takx?: FakeTakx; home?: string } = {},
): Promise<Setup> | Setup {
  const id = o.id ?? ID;
  const p = makeBuildableProject({ pluginId: id, manifest: bundledManifest(id, 'dev') });
  const port = freePort();
  writeFileSync(join(p.root, 'takx-reactive.json'), JSON.stringify({ schemaVersion: 1, pluginId: id, devPort: port }));
  writeTree(p.root, {
    'src/main/java/com/acme/map/MapPlugin.java': 'class MapPlugin {}',
    'web/package.json': '{"name":"w","private":true,"type":"module"}',
    'web/index.html': '<!doctype html><html><head></head><body><h1>one</h1></body></html>',
    'web/vite.config.mjs': "export default { base: './', server: { host: '127.0.0.1', strictPort: true } };\n",
  });
  if (o.withVite) {
    mkdirSync(join(p.root, 'web', 'node_modules'));
    symlinkSync(join(CLI_DIR, 'node_modules', 'vite'), join(p.root, 'web', 'node_modules', 'vite'));
  }
  const takx = o.takx ?? makeFakeTakx();
  if (!o.takx) takx.addHost();
  if (o.prefs !== null && !o.takx) {
    writeFileSync(join(takx.projectDataDir, 'LocalProgramProperties.xml'), '<preferences/>');
    if (o.prefs !== undefined) writeFileSync(join(takx.projectDataDir, 'ProgramProperties.xml'), o.prefs);
  }
  const home = o.home ?? tempDir('takx-cli-devhome-');
  const env = { HOME: home, XDG_STATE_HOME: join(home, '.local', 'state'), JAVA_HOME: makeFakeJdk() };
  const s: Setup = {
    p,
    takx,
    port,
    home,
    env,
    run: (args, extra = {}) => runCli(['dev', ...args], { cwd: p.root, takx, env: { ...env, ...extra }, timeoutMs: 60_000 }),
  };
  if (o.running === false || o.takx) return s;
  return takx.start().then(() => s);
}

const devUrlArg = (port: number) => `-Dtakx.reactive.devUrl.${ID}=http://127.0.0.1:${port}/`;
const starts = (t: FakeTakx) => t.events().filter((l) => l.startsWith('start pid='));
const sigterms = (t: FakeTakx) => t.events().filter((l) => l.startsWith('sigterm pid='));
const devGradle = (s: Setup) => s.p.gradleCalls().map((l) => l.replace(/ --init-script \S+/, '').replace(/ TAKX_HOME=.*$/, ''));

describe('dev install (against the fake TAKX)', () => {
  it('first run: the dev jar built and installed, nothing else in plugins/ touched, TAKX restarted with the dev URL', async () => {
    const s = await setup();
    const other = writeBundledPluginJar(s.takx.pluginsDir, 'plugin.other-1.0.0.jar');
    const otherBytes = readFileSync(other);
    const r = s.run(['install', '--yes', '--no-autostart']);
    expect(r.status, r.stderr).toBe(0);
    expect(devGradle(s)).toEqual(['gradlew jar -PtakxReactiveDevJar=true']);
    // Stopped once with SIGTERM, started once with the -J-D property (the launcher turns -J into a JVM option).
    expect(sigterms(s.takx)).toHaveLength(1);
    expect(starts(s.takx)).toHaveLength(2);
    expect(starts(s.takx)[1]).toContain(devUrlArg(s.port));
    expect(s.takx.events().find((l) => l.startsWith('launch ') && l.includes('devUrl'))).toBe(`launch -J${devUrlArg(s.port)}`);
    // No runtime swap (#307): the host and the other plugin are untouched, and nothing was backed up.
    expect(s.takx.plugins()).toEqual([JAR, 'plugin.other-1.0.0.jar', HOST]);
    expect(readFileSync(other)).toEqual(otherBytes);
    expect(existsSync(join(s.env.XDG_STATE_HOME, 'takx-reactive', 'replaced'))).toBe(false);
    expect(r.stderr).not.toContain('restore-runtime');
    expect(r.stderr).toContain('(plugin com.acme.map.MapPlugin; dev runtime bundled; no web bundle: the page comes from Vite)');
    expect(r.stderr).toContain(`cd ${s.p.root} && takx-reactive build --install`);
    expect(r.stderr).toContain("TAKX doesn't auto-start app plugins");
  });

  it('the state matches: no build, no restart; a web-only edit changes nothing either', async () => {
    const s = await setup();
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    const calls = s.p.gradleCalls().length;
    const events = s.takx.events().length;
    const again = s.run(['install', '--yes']);
    expect(again.status, again.stderr).toBe(0);
    expect(again.stderr).toContain('Java side unchanged');
    expect(again.stderr).toMatch(/already runs this dev jar and http:\/\/127\.0\.0\.1:\d+\/: not restarting it/);
    writeFileSync(join(s.p.root, 'web', 'index.html'), '<!doctype html><h1>edited</h1>');
    writeTree(s.p.root, { 'web/src/App.tsx': 'export const x = 2;' });
    const web = s.run(['install', '--yes']);
    expect(web.status, web.stderr).toBe(0);
    expect(s.p.gradleCalls()).toHaveLength(calls);
    expect(s.takx.events()).toHaveLength(events); // no stop, no start
  });

  it('the installed plugin jar is no longer the one dev recorded (fingerprint unchanged): rebuilds and restarts', async () => {
    const s = await setup();
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    // Something else put a jar of the same name there (build --install, a copy by hand).
    writeFileSync(join(s.takx.pluginsDir, JAR), 'another jar');
    const r = s.run(['install', '--yes']);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain("The installed plugin jar isn't the dev jar dev built last");
    expect(devGradle(s)).toEqual(['gradlew jar -PtakxReactiveDevJar=true', 'gradlew jar -PtakxReactiveDevJar=true']);
    expect(sigterms(s.takx)).toHaveLength(2);
    expect(readFileSync(join(s.takx.pluginsDir, JAR), 'utf-8')).not.toBe('another jar');
    // And removed altogether: the same.
    rmSync(join(s.takx.pluginsDir, JAR));
    expect(s.run(['install', '--yes']).status).toBe(0);
    expect(devGradle(s)).toHaveLength(3);
    expect(s.takx.plugins()).toContain(JAR);
  });

  it('a Java edit rebuilds only the jar (-PtakxReactiveDevJar=true) and restarts TAKX; --rebuild forces it', async () => {
    const s = await setup();
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    writeFileSync(join(s.p.root, 'src/main/java/com/acme/map/MapPlugin.java'), 'class MapPlugin { int x; }');
    const r = s.run(['install', '--yes']);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain('The Java side changed');
    expect(devGradle(s)).toEqual(['gradlew jar -PtakxReactiveDevJar=true', 'gradlew jar -PtakxReactiveDevJar=true']);
    expect(sigterms(s.takx)).toHaveLength(2);
    expect(starts(s.takx)).toHaveLength(3);
    expect(starts(s.takx)[2]).toContain(devUrlArg(s.port));

    const forced = s.run(['install', '--yes', '--rebuild']);
    expect(forced.status, forced.stderr).toBe(0);
    expect(forced.stderr).toContain('--rebuild');
    expect(devGradle(s)).toHaveLength(3);
    expect(sigterms(s.takx)).toHaveLength(3);
  });

  it('gradle.properties or takx-reactive.gradle changes rebuild too', async () => {
    const s = await setup({ running: false });
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    writeFileSync(join(s.p.root, 'takx-reactive.gradle'), '// new CLI build file\n');
    expect(s.run(['install', '--yes']).status).toBe(0);
    writeFileSync(join(s.p.root, 'gradle.properties'), `takxReactive.version=${REPO_VERSION}\nx=1\n`);
    expect(s.run(['install', '--yes']).status).toBe(0);
    expect(devGradle(s).slice(1)).toEqual(['gradlew jar -PtakxReactiveDevJar=true', 'gradlew jar -PtakxReactiveDevJar=true']);
  });

  it('another port: restarts TAKX with the new dev URL, without rebuilding', async () => {
    const s = await setup();
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    const other = freePort();
    const r = s.run(['install', '--yes', '--port', String(other)]);
    expect(r.status, r.stderr).toBe(0);
    expect(devGradle(s)).toHaveLength(1);
    expect(starts(s.takx).at(-1)).toContain(devUrlArg(other));
  });

  it('TAKX not running: starts it with the dev URL, stopping nothing', async () => {
    const s = await setup({ running: false });
    const r = s.run(['install', '--no-autostart']); // no --yes needed: nothing to stop
    expect(r.status, r.stderr).toBe(0);
    expect(sigterms(s.takx)).toEqual([]);
    expect(starts(s.takx)).toHaveLength(1);
    expect(starts(s.takx)[0]).toContain(devUrlArg(s.port));
  });

  it("a TAKX that fails to start: the install is still recorded, so the next run doesn't rebuild", async () => {
    const s = await setup({ running: false });
    s.takx.setLaunchFailure(3);
    const r = s.run(['install', '--no-autostart']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain("Installed for dev, but TAKX didn't start");
    expect(s.takx.plugins()).toEqual([JAR, HOST]);
    s.takx.setLaunchFailure(null);
    const again = s.run(['install', '--no-autostart']);
    expect(again.status, again.stderr).toBe(0);
    expect(devGradle(s)).toHaveLength(1);
    expect(starts(s.takx)).toHaveLength(1);
    expect(starts(s.takx)[0]).toContain(devUrlArg(s.port));
  });

  it('declining the stop (no terminal, no --yes) changes nothing', async () => {
    const s = await setup();
    const before = s.takx.plugins();
    const r = s.run(['install', '--no-autostart']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain("it wasn't stopped. Nothing was changed.");
    expect(s.takx.plugins()).toEqual(before);
    expect(sigterms(s.takx)).toEqual([]);
  });

  it('honours the hand-over contract: TAKX_PROJECTDATA_DIR goes last, and the auto-start entry goes into that ProjectData', async () => {
    const s = await setup({ prefs: freshPrefsFile('other/Other') });
    const owner = readFileSync(join(s.takx.projectDataDir, 'ProgramProperties.xml'), 'utf-8');
    const throwAway = join(tempDir(), 'takx-data');
    mkdirSync(join(throwAway, 'ProjectData'), { recursive: true });
    writeFileSync(join(throwAway, 'ProjectData', 'LocalProgramProperties.xml'), '<preferences/>');
    const r = s.run(['install', '--yes', '--autostart', '--app', APP], { TAKX_PROJECTDATA_DIR: throwAway, TAKX_REACTIVE_HANDOVER: '1' });
    expect(r.status, r.stderr).toBe(0);
    expect(s.takx.events().filter((l) => l.startsWith('launch ')).at(-1)).toBe(`launch -J${devUrlArg(s.port)} -J-Dprojectdata.dir=${throwAway}`);
    expect(readFileSync(join(throwAway, 'ProjectData', 'ProgramProperties.xml'), 'utf-8')).toBe(freshPrefsFile(APP));
    expect(readFileSync(join(s.takx.projectDataDir, 'ProgramProperties.xml'), 'utf-8')).toBe(owner); // the author's untouched
  });
});

describe('dev: two plugins in dev on one TAKX', () => {
  const urlArg = (id: string, port: number) => `-Dtakx.reactive.devUrl.${id}=http://127.0.0.1:${port}/`;
  const urlsOf = (line: string) => [...line.matchAll(/-Dtakx\.reactive\.devUrl\.([^=]+)=(\S+)/g)].map((m) => `${m[1]}=${m[2]}`);

  it('every restart keeps the dev URLs of the other plugins whose dev jar is installed; a replaced jar drops out', async () => {
    const a = await setup({ id: 'com.acme.a', prefs: null });
    const b = await setup({ id: 'com.acme.b', takx: a.takx, home: a.home });
    const both = [`com.acme.a=http://127.0.0.1:${a.port}/`, `com.acme.b=http://127.0.0.1:${b.port}/`];
    expect(a.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    const rb = b.run(['install', '--yes', '--no-autostart']);
    expect(rb.status, rb.stderr).toBe(0);
    expect(rb.stderr).toContain('Keeping the dev URLs of the other plugins in dev: com.acme.a');
    expect(urlsOf(starts(a.takx).at(-1)!).sort()).toEqual(both);

    // A restarts TAKX for a Java edit: B's URL stays.
    writeFileSync(join(a.p.root, 'src/main/java/com/acme/map/MapPlugin.java'), 'class MapPlugin { int a; }');
    expect(a.run(['install', '--yes']).status).toBe(0);
    expect(urlsOf(starts(a.takx).at(-1)!).sort()).toEqual(both);
    // A's own URL comes last (it is the one this run is about).
    expect(starts(a.takx).at(-1)!.indexOf(urlArg('com.acme.b', b.port))).toBeLessThan(starts(a.takx).at(-1)!.indexOf(urlArg('com.acme.a', a.port)));

    // B's dev jar is replaced (as build --install does): B's URL is pruned, though the running TAKX still has it.
    writeFileSync(join(a.takx.pluginsDir, 'plugin.com.acme.b-0.1.0.jar'), 'a release jar');
    writeFileSync(join(a.p.root, 'src/main/java/com/acme/map/MapPlugin.java'), 'class MapPlugin { int a2; }');
    expect(a.run(['install', '--yes']).status).toBe(0);
    expect(urlsOf(starts(a.takx).at(-1)!)).toEqual([`com.acme.a=http://127.0.0.1:${a.port}/`]);
  });

  it('a dev URL set by hand on the running TAKX (no dev state for it) is kept too', async () => {
    const s = await setup({ running: false });
    await s.takx.start(['-J-Dtakx.reactive.devUrl.hand.made=http://127.0.0.1:5999/']);
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    expect(urlsOf(starts(s.takx).at(-1)!)).toEqual(['hand.made=http://127.0.0.1:5999/', `${ID}=http://127.0.0.1:${s.port}/`]);
  });
});

describe('dev: auto-start (option a, opt-in)', () => {
  const OWNER = `<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<!DOCTYPE preferences SYSTEM "http://java.sun.com/dtd/preferences.dtd">
<preferences EXTERNAL_XML_VERSION="1.0">
  <root type="user">
    <map/>
    <node name="rx">
      <map/>
      <node name="program_user_changes">
        <map>
          <entry key="callSign" value="ALPHA"/>
        </map>
      </node>
    </node>
  </root>
</preferences>
`;

  it('without consent (no terminal, no flag): the file is never touched, and the plugin is to be started by hand', async () => {
    const s = await setup({ prefs: OWNER });
    const r = s.run(['install', '--yes', '--app', APP]);
    expect(r.status, r.stderr).toBe(0);
    expect(readFileSync(join(s.takx.projectDataDir, 'ProgramProperties.xml'), 'utf-8')).toBe(OWNER);
    expect(r.stderr).toContain(`start "Acme Map" in TAKX's Plugins panel`);
    expect(r.stderr).toContain('takx-reactive dev --autostart');
    expect(existsSync(join(s.env.XDG_STATE_HOME, 'takx-reactive', 'prefs-backup'))).toBe(false);
  });

  it('--autostart: written while TAKX is stopped, after a backup, this plugin only; remembered for the project', async () => {
    const s = await setup({ prefs: OWNER });
    const r = s.run(['install', '--yes', '--autostart', '--app', APP]);
    expect(r.status, r.stderr).toBe(0);
    const file = join(s.takx.projectDataDir, 'ProgramProperties.xml');
    const after = readFileSync(file, 'utf-8');
    expect(after).toContain(`<entry key="${APP}" value="start"/>`);
    // Only lines were added.
    const added = after.split('\n').filter((l) => !OWNER.split('\n').includes(l));
    expect(added.map((l) => l.trim())).toEqual(['<node name="apps">', '<map/>', '<node name="configuration">', '<map>', `<entry key="${APP}" value="start"/>`, '</map>', '</node>', '</node>']);
    const backups = join(s.env.XDG_STATE_HOME, 'takx-reactive', 'prefs-backup');
    const [b] = readdirSync(backups);
    expect(readFileSync(join(backups, b!, 'ProgramProperties.xml'), 'utf-8')).toBe(OWNER);
    // Written between the stop and the start: the fake TAKX logged its stop before the restart.
    const ev = s.takx.events();
    expect(ev.findIndex((l) => l.startsWith('stop pid='))).toBeLessThan(ev.findIndex((l, i) => i > 0 && l.startsWith('start pid=') && l.includes('devUrl')));
    expect(r.stderr).toContain(`Set "${APP}" to auto-start`);

    // Remembered: the author removes the entry; the next restart (a Java edit) puts it back without the flag.
    writeFileSync(file, OWNER);
    writeFileSync(join(s.p.root, 'src/main/java/com/acme/map/MapPlugin.java'), 'class MapPlugin { int y; }');
    const again = s.run(['install', '--yes', '--app', APP]);
    expect(again.status, again.stderr).toBe(0);
    expect(readFileSync(file, 'utf-8')).toContain(`<entry key="${APP}" value="start"/>`);
  });

  it('--no-autostart is remembered too; the app key comes from .takx-reactive/manifest.json without --app', async () => {
    const s = await setup({ prefs: OWNER });
    writeTree(s.p.root, {
      '.takx-reactive/manifest.json': JSON.stringify({ schemaVersion: 1, cliVersion: REPO_VERSION, options: { name: 'Acme Map', package: 'com.acme.map', id: ID, local: false, selfCheck: false }, files: {} }),
    });
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    writeFileSync(join(s.p.root, 'src/main/java/com/acme/map/MapPlugin.java'), 'class MapPlugin { int z; }');
    const r = s.run(['install', '--yes']);
    expect(r.status, r.stderr).toBe(0);
    expect(readFileSync(join(s.takx.projectDataDir, 'ProgramProperties.xml'), 'utf-8')).toBe(OWNER);
    expect(r.stderr).toContain(`start "Acme Map"`);
    // Changing one's mind:
    writeFileSync(join(s.p.root, 'src/main/java/com/acme/map/MapPlugin.java'), 'class MapPlugin { int w; }');
    expect(s.run(['install', '--yes', '--autostart']).status).toBe(0);
    expect(readFileSync(join(s.takx.projectDataDir, 'ProgramProperties.xml'), 'utf-8')).toContain(`<entry key="${APP}" value="start"/>`);
  });

  it("an entry already there: nothing written, nothing asked", async () => {
    const s = await setup({ prefs: freshPrefsFile(APP) });
    const r = s.run(['install', '--yes', '--app', APP]);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toContain(`"${APP}" is set to auto-start`);
    expect(readFileSync(join(s.takx.projectDataDir, 'ProgramProperties.xml'), 'utf-8')).toBe(freshPrefsFile(APP));
    expect(existsSync(join(s.env.XDG_STATE_HOME, 'takx-reactive', 'prefs-backup'))).toBe(false);
  });
});

describe('dev on the JavaFX host (#307)', () => {
  it('--restore-runtime is retired: one line, exit 0, nothing built, stopped or changed', async () => {
    const s = await setup();
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    const plugins = s.takx.plugins();
    const events = s.takx.events().length;
    const calls = s.p.gradleCalls().length;
    for (const args of [['--restore-runtime'], ['--restore-runtime', '--yes'], ['serve', '--restore-runtime']]) {
      const r = s.run(args);
      expect(r.status, r.stderr).toBe(0);
      const lines = r.stderr.trim().split('\n').slice(1); // after the banner
      expect(lines).toEqual([expect.stringContaining('--restore-runtime is retired: since takx-reactive 0.3 dev never replaces a shared runtime')]);
    }
    expect(s.takx.plugins()).toEqual(plugins);
    expect(s.takx.events()).toHaveLength(events);
    expect(s.p.gradleCalls()).toHaveLength(calls);
  });

  it('no JavaFX host: preflight fails before anything is built; the fix is install-runtime', async () => {
    const s = await setup({ running: false });
    rmSync(join(s.takx.pluginsDir, HOST));
    s.takx.addRuntime('0.2.0'); // a 0.2 runtime is no substitute
    const r = s.run(['install', '--yes', '--no-autostart']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('JavaFX host: No plugin.takx-reactive-javafx-*.jar');
    expect(r.stderr).toContain('takx-reactive install-runtime');
    expect(r.stderr).toContain('Preflight failed (host.present)');
    expect(s.p.gradleCalls()).toEqual([]);
    expect(s.takx.plugins()).toEqual(['plugin.takx-reactive-runtime-0.2.0.jar']);
  });

  it('a 0.1/0.2 runtime beside the host: fails (two JavaFX), changes nothing', async () => {
    const s = await setup({ running: false });
    s.takx.addRuntime('0.2.0');
    const before = s.takx.plugins();
    const r = s.run(['install', '--yes', '--no-autostart']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('runtime.legacy');
    expect(s.p.gradleCalls()).toEqual([]);
    expect(s.takx.plugins()).toEqual(before);
  });

  it('the dev jar must be a 0.3 dev build the installed host can serve; otherwise nothing is installed', async () => {
    for (const [manifest, why] of [
      [{ 'Implementation-Title': ID, 'TAKX-Reactive-Version': '0.2.0' }, "isn't a takx-reactive 0.3 plugin (no TAKX-Reactive-Model: bundled"],
      [bundledManifest(ID, 'release'), 'bundles the release build of the runtime, not the dev build'],
      [bundledManifest(ID, 'dev', 5), 'needs JavaFX host API level 5, but the installed host 1.0.0 provides 2'],
    ] as const) {
      const s = await setup({ running: false });
      s.p.setJar(pluginJarEntries(), undefined, manifest);
      const r = s.run(['install', '--yes', '--no-autostart']);
      expect(r.status).toBe(1);
      expect(r.stderr).toContain(why);
      expect(r.stderr).toContain('Nothing was installed.');
      expect(s.takx.plugins()).toEqual([HOST]);
      expect(s.takx.events()).toEqual([]);
    }
  });

  it("another plugin's dev jar is reported (never field it); the project's own is not", async () => {
    const s = await setup({ running: false });
    writeBundledPluginJar(s.takx.pluginsDir, 'plugin.other-1.0.0.jar', { runtimeBuild: 'dev' });
    expect(s.run(['install', '--yes', '--no-autostart']).status).toBe(0);
    const r = s.run(['install', '--yes', '--rebuild']);
    expect(r.status, r.stderr).toBe(0);
    expect(r.stderr).toMatch(/Dev-built plugins: plugin\.other-1\.0\.0\.jar is a dev build/);
    expect(r.stderr).not.toContain(`${JAR} is a dev build`);
  });

  it('usage', () => {
    const p = makeBuildableProject();
    expect(runCli(['dev', 'serve', '--yes'], { cwd: p.root }).stderr).toContain("--yes doesn't apply to dev serve");
    expect(runCli(['dev', 'bogus'], { cwd: p.root }).stderr).toContain('Unknown dev subcommand "bogus"');
    expect(runCli(['dev', '--autostart', '--no-autostart'], { cwd: p.root }).stderr).toContain('contradict');
    expect(runCli(['dev', '--app', 'nofamily'], { cwd: p.root }).stderr).toContain('--app must be <family>/<type>');
    const h = runCli(['dev', '--help']);
    expect(h.stdout).toContain('--restore-runtime is retired');
    expect(h.stdout).not.toContain('dev --restore-runtime [');
  });
});

describe('dev: the port', () => {
  async function occupy(port?: number): Promise<number> {
    const server = createServer();
    servers.push(server);
    return new Promise((r) => server.listen(port ?? 0, '127.0.0.1', () => r((server.address() as { port: number }).port)));
  }

  it('a busy port fails in about a second, naming the port and the setting; nothing built, TAKX untouched', async () => {
    const s = await setup();
    await occupy(s.port);
    const events = s.takx.events().length;
    const t0 = Date.now();
    const r = s.run([]);
    expect(Date.now() - t0).toBeLessThan(3000);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(`Dev port ${s.port} on 127.0.0.1 is already in use (devPort in takx-reactive.json)`);
    expect(r.stderr).toContain('change devPort in takx-reactive.json, or pass --port <n>');
    expect(s.p.gradleCalls()).toEqual([]);
    expect(s.takx.events()).toHaveLength(events);
    const flag = await occupy();
    expect(s.run(['serve', '--port', String(flag)]).stderr).toContain(`Dev port ${flag} on 127.0.0.1 is already in use (from --port)`);
  });
});

describe('dev (with Vite)', () => {
  /** Run `dev` in the background; resolves once Vite serves, with the child to signal. */
  async function startDev(s: Setup, args: string[]): Promise<{ child: ChildProcess; out: () => string; exit: Promise<number | null> }> {
    const child = spawn(process.execPath, [CLI_ENTRY, 'dev', ...args], { cwd: s.p.root, env: cleanEnv({ takx: s.takx, env: s.env }), stdio: ['ignore', 'pipe', 'pipe'] });
    children.push(child);
    let out = '';
    child.stdout!.on('data', (d: Buffer) => (out += d));
    child.stderr!.on('data', (d: Buffer) => (out += d));
    const exit = new Promise<number | null>((r) => child.on('exit', (code) => r(code)));
    await waitFor(() => out.includes('Press Ctrl-C') || child.exitCode !== null, 30_000, 'dev to start Vite');
    if (child.exitCode !== null) throw new Error(`dev exited ${child.exitCode}:\n${out}`);
    return { child, out: () => out, exit };
  }

  it('starts Vite before TAKX loads the panel; Ctrl-C stops Vite and leaves TAKX running', async () => {
    const s = await setup({ withVite: true });
    const d = await startDev(s, ['--yes', '--no-autostart']);
    const page = await fetch(`http://127.0.0.1:${s.port}/`).then((r) => r.text());
    expect(page).toContain('window.__takxHmrPoll');
    expect(starts(s.takx).at(-1)).toContain(devUrlArg(s.port));
    expect(d.out().indexOf('Vite 6')).toBeLessThan(d.out().indexOf('Starting TAKX'));
    const takxPid = s.takx.jvmPids();
    expect(takxPid).toHaveLength(1);
    d.child.kill('SIGINT');
    expect(await d.exit).toBe(0);
    expect(d.out()).toContain('Vite stopped. TAKX is still running.');
    expect(d.out()).toContain(`cd ${s.p.root} && takx-reactive build --install`);
    expect(d.out()).not.toContain('restore-runtime');
    expect(s.takx.jvmPids()).toEqual(takxPid);
    await expect(fetch(`http://127.0.0.1:${s.port}/`)).rejects.toThrow();
  }, 60_000);

  it('dev serve: Vite only; two plugins at once on their own ports', async () => {
    const a = await setup({ running: false, withVite: true });
    const b = await setup({ running: false, withVite: true });
    const da = await startDev(a, ['serve']);
    const db = await startDev(b, ['serve']);
    expect((await fetch(`http://127.0.0.1:${a.port}/`)).status).toBe(200);
    expect((await fetch(`http://127.0.0.1:${b.port}/`)).status).toBe(200);
    expect(a.p.gradleCalls()).toEqual([]);
    expect(a.takx.events()).toEqual([]);
    da.child.kill('SIGINT');
    db.child.kill('SIGTERM');
    expect(await da.exit).toBe(0);
    expect(await db.exit).toBe(0);
  }, 60_000);
});
