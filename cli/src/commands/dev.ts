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
import { checkCompatibility, readRuntimeJar } from '../preflight/runtime';
import { listBackups, restoreHint, type BackupRecord } from '../takx/backup';
import { install, jarsOf, RUNTIME_ID, RUNTIME_JAR, restoreBackup } from '../takx/install';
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
 *   dev --restore-runtime   put back the runtime the dev runtime replaced
 */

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
    'dev --restore-runtime [--takx <path>] [--yes] [--force]',
  ],
  details: [
    'dev installs a dev build of the takx-reactive runtime (dev.atakreactive:takx-runtime-dev, at takxReactive.version):',
    'a release runtime ignores the dev server. The runtime it replaces is moved (never deleted) to',
    '${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/; --restore-runtime puts it back.',
    '',
    'The plugin jar is rebuilt (-PtakxReactiveDevJar=true: no web build) and TAKX restarted only when the Java side',
    'changed: src/main/**, the Gradle files, gradle.properties or takx-reactive.gradle (--rebuild forces it). A running',
    'TAKX that already has this dev runtime, jar and dev URL is left alone. TAKX is stopped with SIGTERM after asking',
    '(--yes: no question; --force: SIGKILL a TAKX that ignores SIGTERM for 30 s).',
    '',
    "TAKX doesn't auto-start app plugins. With your agreement (asked once per project, or --autostart), dev adds one",
    "entry for this plugin to your ProjectData's ProgramProperties.xml while TAKX is stopped, after backing the file up.",
    '',
    'The dev port is devPort in takx-reactive.json (--port for one run). It is held from the start and Vite runs with',
    'strictPort, so a taken port fails at once. Ctrl-C stops Vite; TAKX keeps running.',
    '',
    'Linux only in 0.1.0: on Windows, dev refuses before touching anything.',
  ],
  flags: {
    ...pick('port', 'takx', 'yes'),
    force: { type: 'boolean', description: 'Kill a TAKX that ignores SIGTERM for 30 s (it will not save)' },
    rebuild: { type: 'boolean', description: "Rebuild and reinstall the plugin jar even if the Java side didn't change" },
    autostart: { type: 'boolean', description: "Agree to add this plugin's auto-start entry to TAKX's ProgramProperties.xml (remembered)" },
    'no-autostart': { type: 'boolean', description: 'Never add the auto-start entry for this project (remembered)' },
    app: { type: 'string', value: '<family/type>', description: "The app's TAKX key for auto-start (default: from .takx-reactive/manifest.json)" },
    'restore-runtime': { type: 'boolean', description: 'Put back the runtime the dev runtime replaced, and stop' },
  },
  maxPositionals: 1,
  async run({ flags, positionals, cwd, env, log }) {
    refuseOnWindows('takx-reactive dev');
    const sub = (positionals[0] ?? 'run') as Sub;
    if (sub !== 'run' && !(SUBCOMMANDS as readonly string[]).includes(sub)) {
      throw new UsageError(`Unknown dev subcommand "${sub}" (expected install or serve).`);
    }
    if (flags.autostart && flags['no-autostart']) throw new UsageError('--autostart and --no-autostart contradict each other.');
    if (flags['restore-runtime']) {
      if (sub !== 'run') throw new UsageError('--restore-runtime is a mode of its own: no subcommand.');
      const extra = (['port', 'rebuild', 'autostart', 'no-autostart', 'app'] as const).find((f) => flags[f]);
      if (extra) throw new UsageError(`--${extra} doesn't apply with --restore-runtime.`);
      return restoreRuntime(cwd, flags, env, log);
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
  // The runtime warnings are what dev is about to fix; the others are the author's to read.
  for (const c of relevant.filter((c) => c.status === 'warn' && !c.id.startsWith('runtime.'))) print(c, 'warn');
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
  installRuntime: boolean;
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
      log.info(`Serving only: TAKX needs the dev runtime, this plugin's dev jar and ${devUrlJvmArg(id, url).slice(2)} ("takx-reactive dev install").`);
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
      printRuntimeHint(result.state, takx, log);
      return 0;
    }
    return await serveUntilInterrupted(result.vite, log, () => printRuntimeHint(result.state, takx, log));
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
  const bridge = pf.project?.bridgeVersion ?? null;
  const prev = readDevState(project.root, takx.home, env);
  const fingerprint = devJarFingerprint(project.root, id);

  // ---- What needs doing ----
  const rt = pf.runtime;
  const runtimeOk = rt !== null && rt.build === 'dev' && checkCompatibility(bridge, rt.version).status === 'compatible';
  const plan: Plan = {
    buildJar: flags.rebuild || !prev || prev.fingerprint !== fingerprint || !installedMatches(inst.pluginsDir, id, prev.pluginJar),
    installRuntime: !runtimeOk,
    restart: [],
  };
  if (!runtimeOk) log.info(rt ? `The installed runtime (${basename(rt.file)}, ${rt.build} build ${rt.version}) can't serve a dev server; installing the dev runtime.` : 'No runtime installed; installing the dev runtime.');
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
  if (plan.installRuntime) plan.restart.push('the dev runtime');

  const running = findRunning(takx, env);
  const withUrl = running.filter((pid) => runningDevUrl(pid, id) === url);
  if (running.length && !withUrl.length && !plan.restart.length) plan.restart.push(`the dev URL ${url}`);
  if (!running.length) plan.restart.push('TAKX is not running');

  // ---- Build (before touching TAKX) ----
  let jar: string | undefined;
  let runtimeFile: string | undefined;
  if (plan.buildJar || plan.installRuntime) {
    const built = await gradleBuild(project, { jar: plan.buildJar, devJar: plan.buildJar, devRuntime: plan.installRuntime }, env, log, flags.takx);
    jar = built.jar;
    runtimeFile = built.devRuntime;
  }
  let runtimeVersion = rt?.version ?? null;
  if (runtimeFile) {
    const info = readRuntimeJar(runtimeFile);
    if (info.build !== 'dev') throw new CliError(`${runtimeFile} is not a dev build of the runtime (its manifest says ${info.build}). Nothing was installed.`);
    const c = checkCompatibility(bridge, info.version);
    if (c.status === 'incompatible') throw new CliError(`The dev runtime ${info.version} doesn't fit the project: ${c.problem}. Nothing was installed.`);
    runtimeVersion = info.version;
    log.done(`Dev runtime ${info.version}: ${runtimeFile}`);
  }
  if (jar) {
    const report = checkPluginJar(jar, { takxJarNames: takxShippedJarNames(inst.home), devJar: true });
    if (report.problems.length) {
      throw new CliError(`${relative(project.root, jar)} failed the jar check:\n${report.problems.map((p) => `  - ${p}`).join('\n')}`);
    }
    const stamp = report.manifest['TAKX-Reactive-Version'];
    if (stamp && runtimeVersion) {
      const c = checkCompatibility(stamp, runtimeVersion);
      if (c.status === 'incompatible') throw new CliError(`Not installed: ${c.problem}.`);
    }
    log.done(`Built the dev jar ${relative(project.root, jar)} (plugin ${report.pluginClasses.join(', ')}; no web bundle: the page comes from Vite)`);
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
    runtimeJar: prev?.runtimeJar ?? null,
    runtimeBackup: prev?.runtimeBackup ?? null,
    takx: prev?.takx ?? null,
    devUrl: url,
    updatedAt: '',
  };

  if (!plan.restart.length) {
    log.done(`TAKX (pid ${withUrl.join(', ')}) already runs this dev runtime, plugin jar and ${url}: not restarting it.`);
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
  let failure: unknown;
  try {
    if (runtimeFile && runtimeVersion) {
      const name = `plugin.takx-reactive-runtime-${runtimeVersion}.jar`;
      log.step(`Installing the dev runtime as ${name}`);
      const r = install(runtimeFile, { takx, id: RUNTIME_ID, as: name, env });
      log.done(`Installed ${r.installed}`);
      if (r.moved.length) {
        log.info(`Moved the runtime it replaces out of plugins/ (kept, not deleted): ${r.moved.map((m) => m.name).join(', ')} -> ${r.backupDir}`);
        // Only a release runtime is worth restoring (--restore-runtime): a dev runtime it replaces is kept in
        // the backup folder, but never recorded as the one to restore.
        const replacedRelease = r.moved.length === 1 && isReleaseRuntime(r.moved[0]!.to);
        if (replacedRelease) state.runtimeBackup = r.backupDir;
      }
      state.runtimeJar = { name, sha256: sha256(r.installed) };
    } else if (!state.runtimeJar && rt) {
      state.runtimeJar = { name: basename(rt.file), sha256: sha256(rt.file) };
    }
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

function printRuntimeHint(state: DevState | null, takx: ResolvedTakxHome, log: Logger): void {
  if (!state?.runtimeJar) return;
  log.info(`TAKX at ${takx.home} keeps the dev runtime (${state.runtimeJar.name}); don't ship that install as is.`);
  log.detail('Put the release runtime back with: takx-reactive dev --restore-runtime');
  if (state.runtimeBackup) log.detail(`(The runtime it replaced is in ${state.runtimeBackup}.)`);
}

// ---------------------------------------------------------------------------------------------------------------
// --restore-runtime

function isReleaseRuntime(jar: string): boolean {
  try {
    return readRuntimeJar(jar).build === 'release';
  } catch {
    return false;
  }
}

/** A backup `--restore-runtime` may put back: of this install, exactly one runtime jar, stamped as a release build. */
function isReleaseRuntimeBackup(b: BackupRecord, home: string): boolean {
  return b.takxHome === home && b.jars.length === 1 && RUNTIME_JAR.test(b.jars[0]!) && isReleaseRuntime(join(b.dir, b.jars[0]!));
}

/** The newest backup of this install holding exactly one release runtime. */
function findReleaseRuntimeBackup(home: string, env: NodeJS.ProcessEnv): BackupRecord | null {
  return listBackups(env).find((b) => isReleaseRuntimeBackup(b, home)) ?? null;
}

async function restoreRuntime(cwd: string, flags: { takx?: string; yes: boolean; force: boolean }, env: NodeJS.ProcessEnv, log: Logger): Promise<number> {
  const takx = resolveTakxHome({ flag: flags.takx, env });
  const inst = inspectTakxInstall(takx, process.platform, env);
  let state: DevState | null = null;
  try {
    state = readDevState(requireProject(cwd).root, takx.home, env);
  } catch {
    /* outside a project: search the backups */
  }
  // Only ever a release runtime: the recorded backup if it is one, else the newest of this install's backups that is.
  const recorded = state?.runtimeBackup ? (listBackups(env).find((b) => b.dir === state!.runtimeBackup) ?? null) : null;
  const record = recorded && isReleaseRuntimeBackup(recorded, takx.home) ? recorded : findReleaseRuntimeBackup(takx.home, env);
  if (!record) {
    throw new CliError(
      `No backup of a release runtime for ${takx.home} under ${join(env.XDG_STATE_HOME || '~/.local/state', 'takx-reactive', 'replaced')}` +
        `${recorded ? ` (${recorded.dir} holds no release runtime)` : ''}. Nothing was changed.`,
      1,
      `Install the release runtime (dev.atakreactive:takx-runtime) into ${inst.pluginsDir} by hand, as plugin.takx-reactive-runtime-<version>.jar, after moving the dev runtime out.`,
    );
  }
  checkSessionLock(env, 'Nothing was restored.');
  const stopped = await stop({ takx, log, yes: flags.yes, force: flags.force, purpose: 'to put the release runtime back', env });
  let failure: unknown;
  try {
    const r = restoreBackup(record, { takx, ids: [RUNTIME_ID], env });
    log.done(`Restored ${r.restored.join(', ')} into ${r.pluginsDir}`);
    if (r.moved.length) log.detail(`The dev runtime moved to ${r.backupDir}`);
    if (!isReleaseRuntime(join(r.pluginsDir, r.restored[0]!))) throw new CliError(`${r.restored[0]} in ${r.pluginsDir} is not a release build after the restore.`);
    if (state) writeDevState({ ...state, runtimeJar: null, runtimeBackup: null }, env);
    warnDevJars(takx.home, inst.pluginsDir, env, log);
  } catch (e) {
    failure = e;
  }
  if (stopped.stopped.length) {
    // Without the dev URL: the release runtime ignores it anyway.
    await start({ takx, log, env }).catch((e: Error) => log.error(`TAKX didn't start again: ${e.message}`));
  }
  if (failure) throw failure;
  return 0;
}

/** After a restore: dev jars `dev` installed are still in plugins/, and have no bundle the release runtime can serve. */
function warnDevJars(home: string, pluginsDir: string, env: NodeJS.ProcessEnv, log: Logger): void {
  for (const s of listDevStates(home, env)) {
    if (!installedMatches(pluginsDir, s.pluginId, s.pluginJar)) continue;
    log.warn(
      `${s.pluginJar!.name} is still the dev jar dev built without the web build (no bundle, or a stale web/dist: its page came from Vite), and the release runtime ignores the dev server.`,
    );
    log.detail(`Build and install the release jar: cd ${s.projectRoot} && takx-reactive build --install --yes`);
  }
}

