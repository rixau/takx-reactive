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
import { requireProject, type Project } from '../lib/project';
import { inspectTakxInstall, resolveTakxHome, type ResolvedTakxHome } from '../lib/takxHome';
import { restoreHint } from '../takx/backup';
import { install } from '../takx/install';
import { checkSessionLock, start, stop } from '../takx/process';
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
    'with SIGTERM, so it saves its project, and started again afterwards.',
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
 * the jar path. Returns the newest `build/libs/plugin.<id>-<version>.jar`.
 */
async function gradleJar(project: Project, env: NodeJS.ProcessEnv, log: Logger, takxFlag: string | undefined): Promise<string> {
  const win = process.platform === 'win32';
  const wrapper = join(project.root, win ? 'gradlew.bat' : 'gradlew');
  if (!existsSync(wrapper)) {
    throw new CliError(`No Gradle wrapper (${wrapper}) in the project.`, 1, 'Re-run "takx-reactive init" in the project to restore it.');
  }
  // The init script reports the jar the `jar` task produces (its exact archive file), so any version build.gradle
  // sets is found, and a stale jar of another version in build/libs is never picked. It changes nothing in the build.
  const tmp = mkdtempSync(join(tmpdir(), 'takx-reactive-build-'));
  const report = join(tmp, 'jar-path');
  const initScript = join(tmp, 'report-jar.gradle');
  writeFileSync(initScript, REPORT_JAR_INIT_SCRIPT);
  const args = ['jar', '--init-script', initScript];
  // takx-reactive.gradle finds TAKX's jars through TAKX_HOME: --takx counts for the build too.
  const gradleEnv = { ...env, ...(takxFlag ? { TAKX_HOME: takxFlag } : {}), [JAR_REPORT_ENV]: report };
  log.step(`Building the plugin jar: ${formatCommand(win ? 'gradlew.bat' : './gradlew', ['jar'])}`);
  try {
    await new Promise<void>((resolve, reject) => {
      const child = spawn(wrapper, args, { cwd: project.root, env: gradleEnv, stdio: ['ignore', 2, 2], shell: win });
      child.on('error', (e) => reject(new CliError(`Couldn't run ${wrapper}: ${e.message}`)));
      child.on('close', (code, signal) => {
        if (code === 0) resolve();
        else reject(new CliError(`The Gradle build failed (${signal ?? `exit ${code}`}); its output is above.`));
      });
    });
    let jar = '';
    try {
      jar = readFileSync(report, 'utf-8').trim();
    } catch {
      /* not reported */
    }
    if (!jar) throw new CliError("Gradle finished, but didn't report the jar task's output.", 1, 'Is takx-reactive.gradle applied in build.gradle?');
    if (!existsSync(jar)) throw new CliError(`Gradle finished, but its jar ${jar} doesn't exist.`);
    const expected = `plugin.${project.config.pluginId}-`;
    if (!basename(jar).startsWith(expected)) {
      throw new CliError(`Gradle built ${basename(jar)}, not ${expected}<version>.jar.`, 1, 'Is takx-reactive.gradle applied in build.gradle, and does takx-reactive.json name this plugin?');
    }
    return jar;
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}

/** Env var naming the file the init script writes the jar path to (the test kit's stub gradlew honours it too). */
export const JAR_REPORT_ENV = 'TAKX_REACTIVE_JAR_REPORT';

const REPORT_JAR_INIT_SCRIPT = `// Written by takx-reactive build: reports the :jar task's archive file.
gradle.taskGraph.whenReady { graph ->
    def jar = graph.allTasks.find { it.path == ':jar' }
    def out = System.getenv('${JAR_REPORT_ENV}')
    if (jar != null && out) new File(out).text = jar.archiveFile.get().asFile.absolutePath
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
  const pf = await runPreflight({ cwd, takx: takxFlag, env });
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

  if (stopped.stopped.length || opts.start) {
    try {
      await start({ takx, log, env });
    } catch (e) {
      if (failure) log.error(`Couldn't restart TAKX either: ${(e as Error).message}`);
      else throw new CliError(`The plugin was installed, but TAKX didn't start again: ${(e as Error).message}`, 1, (e as CliError).hint);
    }
  } else {
    log.detail('TAKX was not running; start it to load the plugin (or pass --start).');
  }
  if (failure) throw failure;
}
