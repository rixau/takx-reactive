import { spawn } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, join, relative } from 'node:path';
import { checkPluginJar, takxShippedJarNames } from '../lib/jarCheck';
import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { CliError, UsageError } from '../lib/errors';
import { formatCommand } from '../lib/exec';
import { type Logger } from '../lib/log';
import { refuseOnWindows } from '../lib/platform';
import { requireProject, type Project } from '../lib/project';
import { inspectTakxInstall, resolveTakxHome, type ResolvedTakxHome } from '../lib/takxHome';
import { restoreHint } from '../takx/backup';
import { countJarsOf, install, restartAfterInstall } from '../takx/install';
import { checkSessionLock, stop } from '../takx/process';
import { runPreflight, type CheckResult, type PreflightResult } from '../preflight';
import { checkCompatibility } from '../preflight/runtime';

export const build = defineCommand({
  name: 'build',
  summary: 'Build the plugin jar with its web assets',
  usage: ['build [--takx <path>]', 'build --install [--yes] [--force] [--start] [--takx <path>]'],
  details: [
    'Runs the project\'s Gradle wrapper (./gradlew jar), which builds web/ too unless takxReactive.buildWeb=false,',
    'checks the jar and prints its path on stdout.',
    '',
    '--install puts the jar into <TAKX>/plugins. Older versions of this plugin there are moved (never deleted) to',
    '${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/; other jars are left alone. A compatible',
    'takx-reactive runtime must already be installed. A running TAKX is stopped first (after asking, unless --yes)',
    'with SIGTERM, so it saves its project, and started again afterwards. Linux only: on Windows, --install refuses',
    '(install the jar by hand with TAKX closed).',
  ],
  flags: {
    ...pick('takx', 'yes'),
    install: { type: 'boolean', description: 'Install the jar into <TAKX>/plugins' },
    force: { type: 'boolean', description: 'With --install: kill a TAKX that ignores SIGTERM for 30 s (it will not save)' },
    start: { type: 'boolean', description: "With --install: start TAKX afterwards even if it wasn't running" },
  },
  async run({ flags, cwd, env, log }) {
    if (!flags.install && (flags.force || flags.start || flags.yes)) {
      throw new UsageError(`${flags.force ? '--force' : flags.start ? '--start' : '--yes'} only applies with --install.`);
    }
    if (flags.install) refuseOnWindows('build --install');
    const project = requireProject(cwd);

    // With --install, check the TAKX install and its runtime (preflight) before a long build.
    let takx: ResolvedTakxHome | undefined;
    let pf: PreflightResult | undefined;
    if (flags.install) {
      takx = resolveTakxHome({ flag: flags.takx, env });
      pf = await installPreflight(cwd, flags.takx, env, log);
      inspectTakxInstall(takx, process.platform, env);
    }

    const jar = await gradleJar(project, env, log, flags.takx);
    const report = checkPluginJar(jar, { takxJarNames: takxShippedJarNames(installedHome(flags.takx, env)) });
    if (report.problems.length) {
      throw new CliError(`${relative(project.root, jar)} failed the jar check:\n${report.problems.map((p) => `  - ${p}`).join('\n')}`);
    }
    log.done(
      `Built ${relative(project.root, jar)} (${formatSize(report.size)}, ${report.entries} files, ${report.webFiles} under web/; plugin ${report.pluginClasses.join(', ')})`,
    );
    log.out(jar);

    if (!flags.install || !takx || !pf) return;
    // The jar's own stamp is what TAKX's runtime will check; preflight read gradle.properties.
    const bridge = report.manifest['TAKX-Reactive-Version'];
    if (pf.runtime && bridge && bridge !== pf.project?.bridgeVersion) {
      const c = checkCompatibility(bridge, pf.runtime.version);
      if (c.status === 'incompatible') throw new CliError(`Not installed: ${c.problem}.`, 1, `Install runtime ${c.bridgeLine ?? bridge}.x, or rebuild against ${pf.runtime.version}.`);
    }
    await installJar(jar, project, takx, { yes: flags.yes, force: flags.force, start: flags.start }, env, log);
  },
});

function formatSize(n: number): string {
  return n >= 1024 * 1024 ? `${(n / 1024 / 1024).toFixed(1)} MB` : `${Math.max(1, Math.round(n / 1024))} KB`;
}

/** The TAKX install, if there is one, for the jar check's list of TAKX jar names. Never fails the build. */
function installedHome(flag: string | undefined, env: NodeJS.ProcessEnv): string | undefined {
  try {
    const r = resolveTakxHome({ flag, env });
    return existsSync(join(r.home, 'load')) ? r.home : undefined;
  } catch {
    return undefined;
  }
}

/**
 * `./gradlew jar` in the project. Gradle's output goes to stderr, so stdout carries only
 * the jar path. Returns the jar the `jar` task produced (reported by an init script).
 */
export async function gradleJar(project: Project, env: NodeJS.ProcessEnv, log: Logger, takxFlag: string | undefined): Promise<string> {
  return (await gradleBuild(project, { jar: true }, env, log, takxFlag)).jar!;
}

export interface GradleBuildOptions {
  /** Run the `jar` task and report its jar. */
  jar?: boolean;
  /** A dev jar (`-PtakxReactiveDevJar=true`): no web build and no bundle check, since its page comes from Vite (#76). */
  devJar?: boolean;
  /** Resolve `dev.atakreactive:takx-runtime-dev` at `takxReactive.version` from the project's repositories (#76). */
  devRuntime?: boolean;
}

export interface GradleBuildResult {
  jar?: string;
  devRuntime?: string;
}

/**
 * One Gradle run in the project, for `build` and `dev`. Throw-away init scripts report the
 * `jar` task's exact archive file and, for `dev`, resolve the dev runtime with the project's
 * own repositories (`mavenLocal` in local mode, Maven Central otherwise); they change nothing
 * in the build. `--takx` is passed to Gradle as TAKX_HOME.
 */
export async function gradleBuild(
  project: Project,
  what: GradleBuildOptions,
  env: NodeJS.ProcessEnv,
  log: Logger,
  takxFlag: string | undefined,
): Promise<GradleBuildResult> {
  const win = process.platform === 'win32';
  const wrapper = join(project.root, win ? 'gradlew.bat' : 'gradlew');
  if (!existsSync(wrapper)) {
    throw new CliError(`No Gradle wrapper (${wrapper}) in the project.`, 1, 'Re-run "takx-reactive init" in the project to restore it.');
  }
  // The init script reports the jar the `jar` task produces (its exact archive file), so any version build.gradle
  // sets is found, and a stale jar of another version in build/libs is never picked. It changes nothing in the build.
  const tmp = mkdtempSync(join(tmpdir(), 'takx-reactive-build-'));
  const jarReport = join(tmp, 'jar-path');
  const runtimeReport = join(tmp, 'dev-runtime-path');
  const initScript = join(tmp, 'report-jar.gradle');
  writeFileSync(initScript, REPORT_JAR_INIT_SCRIPT + (what.devRuntime ? DEV_RUNTIME_INIT_SCRIPT : ''));
  const tasks = [...(what.jar ? ['jar'] : []), ...(what.devRuntime ? [DEV_RUNTIME_TASK] : [])];
  const props = what.devJar ? ['-PtakxReactiveDevJar=true'] : [];
  const args = [...tasks, ...props, '--init-script', initScript];
  // The takx-reactive Gradle plugin finds TAKX's jars through TAKX_HOME: --takx counts for the build too.
  const gradleEnv = {
    ...env,
    ...(takxFlag ? { TAKX_HOME: takxFlag } : {}),
    [JAR_REPORT_ENV]: jarReport,
    ...(what.devRuntime ? { [DEV_RUNTIME_REPORT_ENV]: runtimeReport } : {}),
  };
  const label = what.jar ? (what.devJar ? 'the dev jar' : 'the plugin jar') : 'the dev runtime';
  log.step(`Building ${label}: ${formatCommand(win ? 'gradlew.bat' : './gradlew', [...tasks, ...props])}`);
  const readReport = (f: string) => {
    try {
      return readFileSync(f, 'utf-8').trim();
    } catch {
      return '';
    }
  };
  try {
    await new Promise<void>((resolve, reject) => {
      // On Windows the .bat runs through cmd.exe, which gets one unquoted command line: run it by its name in the
      // project folder (cwd), and quote arguments with spaces (a temp dir under C:\Users\Jane Doe), #107.
      const child = win
        ? spawn('gradlew.bat', args.map((a) => (/\s/.test(a) ? `"${a}"` : a)), { cwd: project.root, env: gradleEnv, stdio: ['ignore', 2, 2], shell: true })
        : spawn(wrapper, args, { cwd: project.root, env: gradleEnv, stdio: ['ignore', 2, 2] });
      child.on('error', (e) => reject(new CliError(`Couldn't run ${wrapper}: ${e.message}`)));
      child.on('close', (code, signal) => {
        if (code === 0) resolve();
        else reject(new CliError(`The Gradle build failed (${signal ?? `exit ${code}`}); its output is above.`));
      });
    });
    const out: GradleBuildResult = {};
    if (what.jar) {
      const jar = readReport(jarReport);
      if (!jar) throw new CliError("Gradle finished, but didn't report the jar task's output.", 1, PLUGIN_HINT);
      if (!existsSync(jar)) throw new CliError(`Gradle finished, but its jar ${jar} doesn't exist.`);
      const expected = `plugin.${project.config.pluginId}-`;
      if (!basename(jar).startsWith(expected)) {
        throw new CliError(`Gradle built ${basename(jar)}, not ${expected}<version>.jar.`, 1, `${PLUGIN_HINT} Does takx-reactive.json name this plugin?`);
      }
      out.jar = jar;
    }
    if (what.devRuntime) {
      const rt = readReport(runtimeReport);
      if (!rt || !existsSync(rt)) throw new CliError("Gradle finished, but didn't resolve the dev runtime (dev.atakreactive:takx-runtime-dev).");
      out.devRuntime = rt;
    }
    return out;
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}

/** Env var naming the file the init script writes the jar path to (the test kit's stub gradlew honours it too). */
export const JAR_REPORT_ENV = 'TAKX_REACTIVE_JAR_REPORT';
/** Env var naming the file the dev-runtime init script writes the resolved jar's path to (the stub gradlew too). */
export const DEV_RUNTIME_REPORT_ENV = 'TAKX_REACTIVE_DEV_RUNTIME_REPORT';
export const DEV_RUNTIME_TASK = 'takxReactiveDevRuntime';

const PLUGIN_HINT = "Does build.gradle apply the takx-reactive Gradle plugin (plugins { id 'dev.atakreactive.takx-reactive' })?";

const REPORT_JAR_INIT_SCRIPT = `// Written by takx-reactive build: reports the :jar task's archive file.
gradle.taskGraph.whenReady { graph ->
    def jar = graph.allTasks.find { it.path == ':jar' }
    def out = System.getenv('${JAR_REPORT_ENV}')
    if (jar != null && out) new File(out).text = jar.archiveFile.get().asFile.absolutePath
}
`;

// The runtime jar for `dev`: the dev build of the runtime (#71) at the takx-reactive version the plugin builds
// against, resolved with the project's own repositories. That is the takx-reactive Gradle plugin's takxReactive.version
// (a takxReactive { } block, then gradle.properties, then the plugin's own version, #265); in a 0.1 project built with
// takx-reactive.gradle, gradle.properties' takxReactive.version. Nothing in the build changes.
const DEV_RUNTIME_INIT_SCRIPT = `// Written by takx-reactive dev: resolves dev.atakreactive:takx-runtime-dev at takxReactive.version.
gradle.rootProject { p ->
    p.tasks.register('${DEV_RUNTIME_TASK}') {
        doLast {
            def takx = p.extensions.findByName('takxReactive')
            def v = takx != null ? takx.version.getOrNull() : p.findProperty('takxReactive.version')
            if (!v) throw new GradleException('takxReactive.version is not set (the takxReactive { } block or gradle.properties).')
            def dep = p.dependencies.create("dev.atakreactive:takx-runtime-dev:\${v.toString().trim()}@jar")
            def conf = p.configurations.detachedConfiguration(dep)
            conf.transitive = false
            def out = System.getenv('${DEV_RUNTIME_REPORT_ENV}')
            if (out) new File(out).text = conf.singleFile.absolutePath
        }
    }
}
`;

/**
 * Preflight's TAKX and runtime checks (#75), which `--install` needs: the install, its
 * version and writable plugins/, exactly one runtime, compatible with the project's
 * bridge. A failure stops before the build, with preflight's message. The toolchain and
 * web checks are left to the build itself, which fails on them with Gradle's own message.
 */
const INSTALL_CHECKS = /^(?:takx\.|runtime\.)/;

async function installPreflight(cwd: string, takxFlag: string | undefined, env: NodeJS.ProcessEnv, log: Logger): Promise<PreflightResult> {
  // No toolchain probes: they'd start a JVM only to be ignored; the build fails on a bad JDK with Gradle's message (#257).
  const pf = await runPreflight({ cwd, takx: takxFlag, env, toolchain: false });
  const relevant = pf.checks.filter((c) => INSTALL_CHECKS.test(c.id));
  const print = (c: CheckResult, as: 'warn' | 'error') => {
    log[as](`${c.title}: ${c.message}`);
    if (c.fix) log.detail(`Fix: ${c.fix}`);
  };
  const fails = relevant.filter((c) => c.status === 'fail');
  if (fails.length) {
    for (const c of fails) print(c, 'error');
    throw new CliError(`Can't install into TAKX (preflight: ${fails.map((c) => c.id).join(', ')}). Nothing was built or installed.`, 1, 'Run "takx-reactive preflight" for the full report.');
  }
  for (const c of relevant.filter((c) => c.status === 'warn')) print(c, 'warn');
  const rt = pf.runtime;
  if (rt) log.done(`Runtime ${rt.version}${rt.build === 'dev' ? ' (dev build)' : ''} installed${pf.project?.bridgeVersion ? `, compatible with takx-reactive ${pf.project.bridgeVersion}` : ''}`);
  return pf;
}

async function installJar(
  jar: string,
  project: Project,
  takx: ResolvedTakxHome,
  opts: { yes: boolean; force: boolean; start: boolean },
  env: NodeJS.ProcessEnv,
  log: Logger,
): Promise<void> {
  const inst = inspectTakxInstall(takx, process.platform, env);
  // Before anything changes, whether TAKX is running or not; stop() and install() check again.
  checkSessionLock(env, 'Nothing was installed.');
  const name = jar.split(/[\\/]/).pop()!;
  const stopped = await stop({ takx, log, yes: opts.yes, force: opts.force, purpose: `to install ${name}`, env });
  const before = countJarsOf(inst.pluginsDir, project.config.pluginId);
  let failure: unknown;
  try {
    log.step(`Installing ${name} into ${inst.pluginsDir}`);
    const r = install(jar, { takx, id: project.config.pluginId, env });
    log.done(`Installed ${r.installed}`);
    if (r.moved.length) {
      log.info(`Moved ${r.moved.length} older jar${r.moved.length > 1 ? 's' : ''} of this plugin out of plugins/ (kept, not deleted):`);
      for (const m of r.moved) log.detail(`${m.name} -> ${m.to}`);
      log.info('To go back, move the new jar out of plugins/ and run:');
      for (const l of restoreHint({ dir: r.backupDir!, pluginsDir: r.pluginsDir, jars: r.moved.map((m) => m.name) })) log.detail(l);
    } else {
      log.detail('No earlier version of this plugin was installed; nothing was moved.');
    }
  } catch (e) {
    failure = e;
  }

  await restartAfterInstall({ failure, stopped: stopped.stopped.length > 0, start: opts.start, takx, id: project.config.pluginId, before, what: 'plugin', log, env });
}
