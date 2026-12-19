import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { type Server } from 'node:net';
import { basename, join, relative } from 'node:path';
import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { CliError, UsageError } from '../lib/errors';
import { refuseOnWindows } from '../lib/platform';
import { checkPluginJar, takxShippedJarNames } from '../lib/jarCheck';
import { type Logger } from '../lib/log';
import { requireProject, type Project } from '../lib/project';
import { effectiveProjectDataDir, inspectTakxInstall, resolveTakxHome, type ResolvedTakxHome, type TakxInstall } from '../lib/takxHome';
import { MANIFEST_PATH, parseManifest } from '../init/manifest';
import { runPreflight, type CheckResult, type PreflightResult } from '../preflight';
import { manifestValue } from '../preflight/host';
import { restoreHint } from '../takx/backup';
import { countJarsOf, install, jarsOf, keepTakxStopped } from '../takx/install';
import { askYesNo, checkSessionLock, findRunning, start, stop } from '../takx/process';
import { autostartStatus, ensureAutostart } from '../dev/autostart';
import { devJarFingerprint } from '../dev/fingerprint';
import { devUrl, holdPort, releasePort } from '../dev/port';
import { listDevStates, readConsent, readDevState, writeConsent, writeDevState, type DevState, type JarRecord } from '../dev/state';
import { resolveProjectVite, startVite, type RunningVite } from '../dev/vite';
import { gradleBuild } from './build';

/**
 * `takx-reactive dev`: the plugin's React UI from Vite inside TAKX, with hot reload over
 * long-polling (the WebView has no WebSockets). See #76.
 *
 *   dev           preflight, hold the port, build + install what changed, start Vite, (re)start TAKX
 *                 with the dev URL if needed; Ctrl-C stops Vite and leaves TAKX running
 *   dev install   the same without Vite (TAKX ends up running with the dev URL)
 *   dev serve     Vite only
 *
 * Since 0.3 (#298, #307) the plugin's dev jar bundles the dev runtime (relocated into its own package), so `dev` installs
 * only that jar: it no longer swaps a shared runtime, and `--restore-runtime` is retired. The JavaFX host must be
 * installed (`takx-reactive install-runtime`); preflight fails without it.
 */

/** What `dev --restore-runtime` prints since 0.3: there is no shared runtime to restore. */
export const RESTORE_RUNTIME_RETIRED =
  '--restore-runtime is retired: since takx-reactive 0.3 dev never replaces a shared runtime (each plugin bundles its own), so there is nothing to restore; install the release build with "takx-reactive build --install".';

/** Since 0.3 `dev` needs the JavaFX host as well as Linux. */
const WINDOWS_HINT =
  'Run "takx-reactive build", close TAKX, copy the jar into <TAKX>\\plugins next to plugin.takx-reactive-javafx-<v>.jar (the JavaFX host; no runtime jar since takx-reactive 0.3) and start TAKX again. Hot reload from Vite needs Linux.';

/** The JVM system property the dev runtime reads (`DevMode.DEV_URL_PROPERTY_PREFIX` + plugin id). */
export const DEV_URL_PROPERTY_PREFIX = 'takx.reactive.devUrl.';

export function devUrlJvmArg(pluginId: string, url: string): string {
  return `-J-D${DEV_URL_PROPERTY_PREFIX}${pluginId}=${url}`;
}

const SUBCOMMANDS = ['install', 'serve'] as const;
type Sub = (typeof SUBCOMMANDS)[number] | 'run';

export const dev = defineCommand({
  name: 'dev',
  summary: 'Run the plugin in TAKX with the UI served by Vite and hot reload',
  usage: [
    'dev [--port <n>] [--takx <path>] [--yes] [--force] [--rebuild] [--autostart|--no-autostart] [--app <family/type>]',
    'dev install [same options]     build and install only; TAKX runs with the dev URL, no Vite',
    'dev serve [--port <n>]         Vite only',
  ],
  details: [
    "dev installs this plugin's dev jar, which bundles the dev build of the takx-reactive runtime (the one that reads the",
    'dev server URL). Since takx-reactive 0.3 nothing else changes in plugins/: TAKX needs the JavaFX host',
    '(takx-reactive install-runtime), and other plugins keep their own runtimes. --restore-runtime is retired.',
    '',
    'The plugin jar is rebuilt (-PtakxReactiveDevJar=true: no web build) and TAKX restarted only when the Java side',
    'changed: src/main/**, the Gradle files or gradle.properties (--rebuild forces it). A running',
    'TAKX that already has this dev runtime, jar and dev URL is left alone. TAKX is stopped with SIGTERM after asking',
    '(--yes: no question; --force: SIGKILL a TAKX that ignores SIGTERM for 30 s).',
    '',
    "TAKX doesn't auto-start app plugins. With your agreement (asked once per project, or --autostart), dev adds one",
    "entry for this plugin to your ProjectData's ProgramProperties.xml while TAKX is stopped, after backing the file up.",
    '',
    'The dev port is devPort in takx-reactive.json (--port for one run). It is held from the start and Vite runs with',
    'strictPort, so a taken port fails at once. Ctrl-C stops Vite; TAKX keeps running.',
    '',
    'Linux only: on Windows, dev refuses before touching anything.',
  ],
  flags: {
    ...pick('port', 'takx', 'yes'),
    force: { type: 'boolean', description: 'Kill a TAKX that ignores SIGTERM for 30 s (it will not save)' },
    rebuild: { type: 'boolean', description: "Rebuild and reinstall the plugin jar even if the Java side didn't change" },
    autostart: { type: 'boolean', description: "Agree to add this plugin's auto-start entry to TAKX's ProgramProperties.xml (remembered)" },
    'no-autostart': { type: 'boolean', description: 'Never add the auto-start entry for this project (remembered)' },
    app: { type: 'string', value: '<family/type>', description: "The app's TAKX key for auto-start (default: from .takx-reactive/manifest.json)" },
    'restore-runtime': { type: 'boolean', description: 'Retired in 0.3 (dev no longer replaces a runtime): prints a notice and exits' },
  },
  maxPositionals: 1,
  async run({ flags, positionals, cwd, env, log }) {
    refuseOnWindows('takx-reactive dev', process.platform, WINDOWS_HINT);
    const sub = (positionals[0] ?? 'run') as Sub;
    if (sub !== 'run' && !(SUBCOMMANDS as readonly string[]).includes(sub)) {
      throw new UsageError(`Unknown dev subcommand "${sub}" (expected install or serve).`);
    }
    if (flags.autostart && flags['no-autostart']) throw new UsageError('--autostart and --no-autostart contradict each other.');
    if (flags['restore-runtime']) {
      log.warn(RESTORE_RUNTIME_RETIRED);
      return 0;
    }
    if (sub === 'serve') {
      const extra = (['takx', 'yes', 'force', 'rebuild', 'autostart', 'no-autostart', 'app'] as const).find((f) => flags[f]);
      if (extra) throw new UsageError(`--${extra} doesn't apply to dev serve (Vite only).`);
    }
    const app = flags.app;
    if (app !== undefined && !/^[^/\s][^/]*\/[^/]+$/.test(app)) throw new UsageError(`--app must be <family>/<type>, got "${app}".`);
    return runDev(sub, cwd, flags, env, log);
  },
});

interface DevFlags {
  port?: number;
  takx?: string;
  yes: boolean;
  force: boolean;
  rebuild: boolean;
  autostart: boolean;
  'no-autostart': boolean;
  app?: string;
}

// ---------------------------------------------------------------------------------------------------------------

/** Preflight checks that don't apply: we hold the port ourselves, and a dev run doesn't use web/dist. */
const NOT_FOR_DEV = new Set(['project.dev-port', 'project.dist']);
/** `dev serve` needs only Node and the project. */
const SERVE_CHECKS = /^(?:node$|project\.)/;

async function devPreflight(sub: Sub, cwd: string, flags: DevFlags, port: number, env: NodeJS.ProcessEnv, log: Logger): Promise<PreflightResult> {
  const pf = await runPreflight({ cwd, takx: flags.takx, env, dev: true, port });
  const relevant = pf.checks.filter((c) => !NOT_FOR_DEV.has(c.id) && (sub !== 'serve' || SERVE_CHECKS.test(c.id)));
  const print = (c: CheckResult, as: 'warn' | 'error') => {
    log[as](`${c.title}: ${c.message}`);
    if (c.fix) log.detail(`Fix: ${c.fix}`);
  };
  const fails = relevant.filter((c) => c.status === 'fail');
  if (fails.length) {
    for (const c of fails) print(c, 'error');
    throw new CliError(`Preflight failed (${fails.map((c) => c.id).join(', ')}). Nothing was built, installed or started.`, 1, 'Run "takx-reactive preflight --dev" for the full report.');
  }
  for (const c of relevant.filter((c) => c.status === 'warn')) print(c, 'warn');
  return pf;
}

/** The app's TAKX key, `<family>/<type>`: `--app`, else the package and name `init` recorded. */
function appKey(project: Project, flag: string | undefined): string | null {
  if (flag) return flag;
  try {
    const m = parseManifest(readFileSync(join(project.root, MANIFEST_PATH), 'utf-8'));
    return `${m.options.package}/${m.options.name}`;
  } catch {
    return null;
  }
}

function sha256(file: string): string {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

function cmdline(pid: number): string[] {
  try {
    return readFileSync(`/proc/${pid}/cmdline`, 'utf-8').replace(/\0+$/, '').split('\0');
  } catch {
    return [];
  }
}

/** The dev URL a running TAKX JVM was given for this plugin (the last `-D` wins, as in the JVM), or null. */
export function runningDevUrl(pid: number, pluginId: string): string | null {
  const prefix = `-D${DEV_URL_PROPERTY_PREFIX}${pluginId}=`;
  let v: string | null = null;
  for (const a of cmdline(pid)) if (a.startsWith(prefix)) v = a.slice(prefix.length);
  return v;
}

/** Every dev URL a running TAKX JVM was given, by plugin id (the last `-D` of each wins). */
export function runningDevUrls(pid: number): Map<string, string> {
  const out = new Map<string, string>();
  for (const a of cmdline(pid)) {
    if (!a.startsWith(`-D${DEV_URL_PROPERTY_PREFIX}`)) continue;
    const eq = a.indexOf('=');
    if (eq < 0) continue;
    out.set(a.slice(2 + DEV_URL_PROPERTY_PREFIX.length, eq), a.slice(eq + 1));
  }
  return out;
}

/**
 * The dev URLs of the other plugins in `dev` on this TAKX, which every restart must keep
 * (two plugins can be in `dev` at once; a dev jar has no bundle, so without its URL its
 * panel is blank):
 * - each plugin with a `dev` state for this install whose recorded dev jar is still the one
 *   in `plugins/` (by name and sha256): its recorded URL. One whose jar is gone or was
 *   replaced (`build --install`) is pruned, even if the running TAKX still has its URL;
 * - any other `-Dtakx.reactive.devUrl.<id>` the running TAKX has, for ids `dev` has no state
 *   for (set by hand): kept as they are.
 */
export function otherDevUrls(id: string, home: string, pluginsDir: string, runningUrls: Map<string, string>[], env: NodeJS.ProcessEnv): Map<string, string> {
  const out = new Map<string, string>();
  const known = new Set<string>([id]);
  for (const s of listDevStates(home, env)) {
    known.add(s.pluginId);
    if (s.pluginId === id || !s.devUrl || !installedMatches(pluginsDir, s.pluginId, s.pluginJar)) continue;
    out.set(s.pluginId, s.devUrl);
  }
  for (const urls of runningUrls) for (const [k, v] of urls) if (!known.has(k) && !out.has(k)) out.set(k, v);
  return new Map([...out].sort(([a], [b]) => a.localeCompare(b)));
}

/** The one installed jar of `id` if it is exactly what the state recorded. */
function installedMatches(pluginsDir: string, id: string, rec: JarRecord | null): boolean {
  if (!rec) return false;
  const jars = jarsOf(pluginsDir, id);
  if (jars.length !== 1 || jars[0] !== rec.name) return false;
  try {
    return sha256(join(pluginsDir, rec.name)) === rec.sha256;
  } catch {
    return false;
  }
}

interface Plan {
  buildJar: boolean;
  /** Why TAKX must be (re)started; empty: leave it as it is. */
  restart: string[];
}

async function runDev(sub: Sub, cwd: string, flags: DevFlags, env: NodeJS.ProcessEnv, log: Logger): Promise<number> {
  const project = requireProject(cwd);
  const id = project.config.pluginId;
  const port = flags.port ?? project.config.devPort;
  const url = devUrl(port);
  const webDir = join(project.root, 'web');

  // The port first: a taken one fails in about a second, before any build or TAKX restart.
  let held: Server | null = null;
  if (sub !== 'install') {
    held = await holdPort(port, flags.port !== undefined);
    log.done(`Dev port ${port} reserved on 127.0.0.1${flags.port !== undefined ? ' (--port)' : ' (devPort in takx-reactive.json)'}`);
  }
  try {
    const pf = await devPreflight(sub, cwd, flags, port, env, log);
    if (sub !== 'install') resolveProjectVite(webDir); // fails now, not after a build, when web/ has no Vite

    if (sub === 'serve') {
      log.info(`Serving only: TAKX needs the JavaFX host, this plugin's dev jar and ${devUrlJvmArg(id, url).slice(2)} ("takx-reactive dev install").`);
      const vite = await startVite({ webDir, port, held, fromFlag: flags.port !== undefined, log, pluginId: id });
      held = null;
      return await serveUntilInterrupted(vite, log, null);
    }

    const takx = resolveTakxHome({ flag: flags.takx, env });
    const inst = inspectTakxInstall(takx, process.platform, env);
    const result = await prepareTakx(project, takx, inst, pf, flags, url, env, log, sub === 'run' ? { webDir, port, held, fromFlag: flags.port !== undefined } : null);
    held = null;
    if (!result.vite) {
      log.done(`Installed for dev. Run "takx-reactive dev serve" in ${project.root} to start Vite on ${url}.`);
      printDevJarHint(result.state, takx, log);
      return 0;
    }
    return await serveUntilInterrupted(result.vite, log, () => printDevJarHint(result.state, takx, log));
  } finally {
    await releasePort(held);
  }
}

interface ViteStart {
  webDir: string;
  port: number;
  held: Server | null;
  fromFlag: boolean;
}

/**
 * Build, install, auto-start and (re)start TAKX, as needed, and start Vite (when `vite` is
 * given) before TAKX loads the panel. Returns the state written and the running Vite.
 */
async function prepareTakx(
  project: Project,
  takx: ResolvedTakxHome,
  inst: TakxInstall,
  pf: PreflightResult,
  flags: DevFlags,
  url: string,
  env: NodeJS.ProcessEnv,
  log: Logger,
  viteStart: ViteStart | null,
): Promise<{ state: DevState; vite: RunningVite | null }> {
  const id = project.config.pluginId;
  const prev = readDevState(project.root, takx.home, env);
  const fingerprint = devJarFingerprint(project.root, id);

  // ---- What needs doing ----
  const plan: Plan = {
    buildJar: flags.rebuild || !prev || prev.fingerprint !== fingerprint || !installedMatches(inst.pluginsDir, id, prev.pluginJar),
    restart: [],
  };
  if (plan.buildJar) {
    log.info(
      flags.rebuild
        ? 'Rebuilding the plugin jar (--rebuild).'
        : !prev || !prev.fingerprint
          ? 'No dev jar of this plugin installed by dev yet; building it.'
          : prev.fingerprint !== fingerprint
            ? 'The Java side changed (src/main, Gradle files); rebuilding the plugin jar.'
            : "The installed plugin jar isn't the dev jar dev built last; rebuilding it.",
    );
  } else {
    log.done('Java side unchanged since the installed dev jar: no rebuild (web changes reach TAKX through Vite).');
  }
  if (plan.buildJar) plan.restart.push('a new plugin jar');

  const running = findRunning(takx, env);
  const withUrl = running.filter((pid) => runningDevUrl(pid, id) === url);
  if (running.length && !withUrl.length && !plan.restart.length) plan.restart.push(`the dev URL ${url}`);
  if (!running.length) plan.restart.push('TAKX is not running');

  // ---- Build (before touching TAKX) ----
  let jar: string | undefined;
  if (plan.buildJar) {
    jar = (await gradleBuild(project, { jar: true, devJar: true }, env, log, flags.takx)).jar;
    const report = checkPluginJar(jar!, { takxJarNames: takxShippedJarNames(inst.home), devJar: true });
    if (report.problems.length) {
      throw new CliError(`${relative(project.root, jar!)} failed the jar check:\n${report.problems.map((p) => `  - ${p}`).join('\n')}`);
    }
    checkDevJarManifest(relative(project.root, jar!), report.manifest, pf);
    log.done(`Built the dev jar ${relative(project.root, jar!)} (plugin ${report.pluginClasses.join(', ')}; dev runtime bundled; no web bundle: the page comes from Vite)`);
  }

  // ---- Auto-start: the question comes now, the write only while TAKX is stopped ----
  const app = appKey(project, flags.app);
  const pd = effectiveProjectDataDir(inst, env);
  const autostart = plan.restart.length && app ? await autostartConsent(project, app, pd.dir, flags, env, log) : null;

  let state: DevState = {
    version: 1,
    projectRoot: project.root,
    takxHome: takx.home,
    pluginId: id,
    fingerprint: prev?.fingerprint ?? null,
    pluginJar: prev?.pluginJar ?? null,
    takx: prev?.takx ?? null,
    devUrl: url,
    updatedAt: '',
  };

  if (!plan.restart.length) {
    log.done(`TAKX (pid ${withUrl.join(', ')}) already runs this dev jar and ${url}: not restarting it.`);
    const vite = viteStart ? await startVite({ ...viteStart, log, pluginId: id }) : null;
    state = writeDevState({ ...state, takx: { pid: withUrl[0]!, devUrl: url } }, env);
    return { state, vite };
  }

  // ---- Stop, install, auto-start ----
  checkSessionLock(env, 'Nothing was installed.');
  // Read before the stop: the other plugins' dev URLs the running TAKX was given.
  const runningUrls = running.map((p) => runningDevUrls(p));
  const stopped = running.length
    ? await stop({ takx, log, yes: flags.yes, force: flags.force, purpose: `to restart it for dev (${plan.restart.join(', ')})`, env })
    : { stopped: [], killed: false };
  const before = countJarsOf(inst.pluginsDir, id);
  let failure: unknown;
  try {
    if (jar) {
      log.step(`Installing ${basename(jar)}`);
      const r = install(jar, { takx, id, env });
      log.done(`Installed ${r.installed}`);
      if (r.moved.length) {
        log.info(`Moved ${r.moved.length} earlier jar${r.moved.length > 1 ? 's' : ''} of this plugin out of plugins/ (kept): ${r.backupDir}`);
        for (const l of restoreHint({ dir: r.backupDir!, pluginsDir: r.pluginsDir, jars: r.moved.map((m) => m.name) })) log.detail(l);
      }
      state.pluginJar = { name: basename(r.installed), sha256: sha256(r.installed) };
      state.fingerprint = fingerprint;
    }
    if (autostart === 'yes' && app) applyAutostart(pd.dir, app, takx, env, log);
  } catch (e) {
    failure = e;
  }
  // Recorded now, so a TAKX that then fails to start doesn't cost a rebuild next time.
  state = writeDevState({ ...state, takx: null }, env);

  // ---- Vite before TAKX, so the panel finds its dev server ----
  let vite: RunningVite | null = null;
  let viteError: unknown;
  if (viteStart && !failure) {
    try {
      vite = await startVite({ ...viteStart, log, pluginId: id });
    } catch (e) {
      viteError = e;
    }
  }
  // An install that couldn't put back the jar it moved out: TAKX would run without it. Say so, and stop (#337).
  if (keepTakxStopped(failure, { pluginsDir: inst.pluginsDir, id, before, what: 'plugin', log })) throw failure;
  let pid: number | undefined;
  // The plugin jars as they are now (after this run's installs), the running JVM's URLs as they were before the stop.
  const others = otherDevUrls(id, takx.home, inst.pluginsDir, runningUrls, env);
  if (others.size) log.info(`Keeping the dev URLs of the other plugins in dev: ${[...others.keys()].join(', ')}`);
  try {
    pid = await start({ takx, log, env, jvmArgs: [...[...others].map(([k, v]) => devUrlJvmArg(k, v)), devUrlJvmArg(id, url)] });
  } catch (e) {
    if (vite) await vite.close();
    if (failure) log.error(`Couldn't restart TAKX either: ${(e as Error).message}`);
    else throw new CliError(`Installed for dev, but TAKX didn't start: ${(e as Error).message}`, 1, (e as CliError).hint);
  }
  if (failure) {
    if (vite) await vite.close();
    throw failure;
  }
  state = writeDevState({ ...state, takx: pid ? { pid, devUrl: url } : null }, env);
  if (!stopped.stopped.length && running.length === 0) log.detail(`TAKX was not running; started it with ${devUrlJvmArg(id, url).slice(2)}.`);
  if (autostart !== 'yes' && app) {
    log.warn(`TAKX doesn't auto-start app plugins: start "${app.split('/').slice(1).join('/')}" in TAKX's Plugins panel.`);
    log.detail('Or let dev add an auto-start entry for this plugin to your ProjectData (backed up first): takx-reactive dev --autostart');
  } else if (!app) {
    log.warn("TAKX doesn't auto-start app plugins: start this plugin in TAKX's Plugins panel (pass --app <family>/<type> to let dev set it to auto-start).");
  }
  if (viteError) throw viteError;
  return { state, vite };
}

async function autostartConsent(project: Project, app: string, projectDataDir: string, flags: DevFlags, env: NodeJS.ProcessEnv, log: Logger): Promise<'yes' | 'no' | null> {
  const status = autostartStatus(projectDataDir, app);
  if (status === 'present') {
    log.done(`"${app}" is set to auto-start in ${join(projectDataDir, 'ProgramProperties.xml')}`);
    return 'yes';
  }
  if (flags.autostart || flags['no-autostart']) {
    const c = flags.autostart ? 'yes' : 'no';
    writeConsent(project.root, app, c, env);
    return c;
  }
  const remembered = readConsent(project.root, app, env);
  if (remembered) return remembered;
  if (!process.stdin.isTTY) return null;
  const ok = await askYesNo(
    `TAKX doesn't auto-start app plugins, so after each restart "${app.split('/').slice(1).join('/')}" would wait in the Plugins panel.\n` +
      `  Add one auto-start entry for it (${app} = start) to ${join(projectDataDir, 'ProgramProperties.xml')}?\n` +
      '  The file is backed up first, written only while TAKX is stopped, and nothing else in it changes. Remembered for this project.',
  );
  writeConsent(project.root, app, ok ? 'yes' : 'no', env);
  return ok ? 'yes' : 'no';
}

function applyAutostart(projectDataDir: string, app: string, takx: ResolvedTakxHome, env: NodeJS.ProcessEnv, log: Logger): void {
  const r = ensureAutostart({ projectDataDir, app, takxRunning: () => findRunning(takx, env).length > 0, env });
  switch (r.status) {
    case 'present':
      return;
    case 'added':
    case 'created':
    case 'replaced':
      log.done(`Set "${app}" to auto-start in ${r.file}${r.status === 'replaced' ? ` (it was "${r.previous}")` : ''}`);
      if (r.backup) log.detail(`The file as it was: ${join(r.backup, 'ProgramProperties.xml')} (cp it back to undo)`);
      return;
    case 'no-projectdata':
    case 'no-local-prefs':
      log.warn(`No TAKX preferences in ${projectDataDir} yet (has TAKX run on it?), so no auto-start entry was added.`);
  }
}

/** Run until Ctrl-C (or SIGTERM/SIGHUP): then close Vite, and leave TAKX running. */
async function serveUntilInterrupted(vite: RunningVite, log: Logger, onExit: (() => void) | null): Promise<number> {
  log.info('Press Ctrl-C to stop Vite (TAKX keeps running).');
  const signal = await new Promise<NodeJS.Signals>((resolve) => {
    const on = (s: NodeJS.Signals) => {
      for (const x of ['SIGINT', 'SIGTERM', 'SIGHUP'] as const) process.off(x, on);
      resolve(s);
    };
    for (const x of ['SIGINT', 'SIGTERM', 'SIGHUP'] as const) process.on(x, on);
  });
  log.info('');
  log.step(`Stopping Vite (${signal})`);
  await vite.close();
  log.done('Vite stopped. TAKX is still running.');
  onExit?.();
  // Whatever handle a plugin of the author's leaves open, don't hang after Ctrl-C.
  setTimeout(() => process.exit(process.exitCode ?? 0), 2000).unref();
  return 0;
}

/** After a dev install: the plugin's dev jar stays in TAKX after Ctrl-C; it is not for a fielded TAKX. */
function printDevJarHint(state: DevState | null, takx: ResolvedTakxHome, log: Logger): void {
  if (!state?.pluginJar) return;
  log.info(`TAKX at ${takx.home} keeps this plugin's dev jar (${state.pluginJar.name}: the dev runtime and its test hook, the page from Vite); don't ship that install as is.`);
  log.detail(`Install the release build with: cd ${state.projectRoot} && takx-reactive build --install`);
}

/**
 * The dev jar must be a 0.3 dev build (the takx-reactive Gradle plugin stamps it, #303): it bundles the dev runtime
 * (the one that reads the dev server URL), and needs no more of the JavaFX host than is installed.
 */
export function checkDevJarManifest(jar: string, manifest: Record<string, string>, pf: Pick<PreflightResult, 'host'>): void {
  const model = manifestValue(manifest, 'TAKX-Reactive-Model');
  const build = manifestValue(manifest, 'TAKX-Reactive-Runtime-Build');
  if (model !== 'bundled') {
    throw new CliError(
      `${jar} isn't a takx-reactive 0.3 plugin (no TAKX-Reactive-Model: bundled in its manifest), so it has no runtime of its own to serve the dev URL. Nothing was installed.`,
      1,
      'Build it with the takx-reactive Gradle plugin 0.3 (takxReactive.version 0.3.0 or later); docs/migrating-0.2-to-0.3.md has the steps.',
    );
  }
  if (build !== 'dev') {
    throw new CliError(`${jar} bundles the ${build ?? 'unknown'} build of the runtime, not the dev build, so it would ignore the dev server. Nothing was installed.`, 1, 'Check that the build honours -PtakxReactiveDevJar=true.');
  }
  const needs = Number(manifestValue(manifest, 'TAKX-Reactive-JavaFX-Api') ?? '1');
  const level = pf.host?.apiLevel;
  if (level != null && Number.isInteger(needs) && needs > level) {
    throw new CliError(
      `${jar} needs JavaFX host API level ${needs}, but the installed host${pf.host?.version ? ` ${pf.host.version}` : ''} provides ${level}. Nothing was installed.`,
      1,
      'Install a newer JavaFX host: takx-reactive install-runtime (from a takx-reactive CLI as new as the plugin).',
    );
  }
}
