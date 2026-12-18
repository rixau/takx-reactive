import { accessSync, constants, existsSync, readFileSync, statSync } from 'node:fs';
import { basename, join } from 'node:path';
import { CliError } from '../lib/errors';
import { type Logger } from '../lib/log';
import { CLI_VERSION } from '../lib/version';
import { findProjectRoot, parseProjectConfig, PROJECT_MARKER, type ProjectConfig } from '../lib/project';
import { readTakxVersion, resolveTakxHome, type ResolvedTakxHome } from '../lib/takxHome';
import { portFree, readProperties, resolveViteBase, rootAbsoluteUrls } from './project';
import {
  checkCompatibility,
  incompatiblePlugins,
  isRuntimeJar,
  javafxEntries,
  listMavenRuntimeJars,
  listPluginJars,
  listRuntimeJars,
  readRuntimeJar,
  takxRuntimeName,
  UNKNOWN,
  versionLine,
  type RuntimeJarInfo,
} from './runtime';
import { MAX_GRADLE_JAVA, MIN_JAVA, MIN_NODE, probeJava, probeNode } from './toolchain';

/**
 * `takx-reactive preflight`: can this machine build and run a takx-reactive plugin?
 * Read-only. It never writes to TAKX or the project (the dev-port check binds the port
 * and closes it at once). `dev` and `build --install` (#76) call {@link runPreflight}
 * and stop on a failure.
 */

export type CheckStatus = 'ok' | 'warn' | 'fail';

export interface CheckResult {
  /** Stable id, e.g. `takx.version`, `runtime.compatible`. */
  id: string;
  title: string;
  status: CheckStatus;
  message: string;
  /** One line saying what to do; absent when status is ok. */
  fix?: string;
}

export interface PreflightOptions {
  /** Where to look for the project (walks up to `takx-reactive.json`). Default: process.cwd(). */
  cwd?: string;
  /** `--takx <path>`, already absolute. */
  takx?: string;
  env?: NodeJS.ProcessEnv;
  /** `preflight --dev`: checks for `dev` (a dev runtime, which `dev` installs if missing; a free dev port). */
  dev?: boolean;
  /** Dev port override (`--port`); default the marker's `devPort`. */
  port?: number;
  platform?: NodeJS.Platform;
  /**
   * Run the Java and Node checks (default true). `build --install` passes false: it reads only the TAKX and
   * runtime checks, and probing Java starts a JVM (`java -version`) whose answer it would throw away (#257).
   */
  toolchain?: boolean;
}

export interface PreflightResult {
  /** No check failed (warnings allowed). */
  ok: boolean;
  dev: boolean;
  takx: { home: string; source: ResolvedTakxHome['source']; version: string | null } | null;
  /** The project, or null outside one (machine checks only). */
  project: { root: string; pluginId: string | null; bridgeVersion: string | null } | null;
  runtime: RuntimeJarInfo | null;
  checks: CheckResult[];
}

/** TAKX versions this release supports (#1). */
const SUPPORTED_TAKX = /^5\.8(?:\.|$)/;

export async function runPreflight(opts: PreflightOptions = {}): Promise<PreflightResult> {
  const env = opts.env ?? process.env;
  const cwd = opts.cwd ?? process.cwd();
  const platform = opts.platform ?? process.platform;
  const dev = opts.dev ?? false;
  const checks: CheckResult[] = [];
  const add = (id: string, title: string, status: CheckStatus, message: string, fix?: string) =>
    checks.push({ id, title, status, message, ...(status !== 'ok' && fix ? { fix } : {}) });

  // ---- Project (read first: the runtime check needs its bridge version) ----
  const root = findProjectRoot(cwd);
  let config: ProjectConfig | null = null;
  let markerError: string | null = null;
  let props: Record<string, string> | null = null;
  if (root) {
    try {
      config = parseProjectConfig(readFileSync(join(root, PROJECT_MARKER), 'utf-8'), join(root, PROJECT_MARKER));
    } catch (e) {
      markerError = e instanceof CliError ? e.message : (e as Error).message;
    }
    props = readProperties(join(root, 'gradle.properties'));
  }
  const bridgeVersion = props?.['takxReactive.version'] || null;
  const buildWeb = props?.['takxReactive.buildWeb']?.toLowerCase() !== 'false';

  // ---- TAKX install ----
  const resolved = resolveTakxHome({ flag: opts.takx, env }); // the test guard throws here, by design
  const from = resolved.source === 'flag' ? '--takx' : resolved.source === 'env' ? 'TAKX_HOME' : 'the default path';
  const pointHint = 'Point the CLI at your TAKX install with --takx <path> or TAKX_HOME.';
  let takxVersion: string | null = null;
  let pluginsDir: string | null = null;
  let homeOk = false;
  try {
    homeOk = statSync(resolved.home).isDirectory();
  } catch {
    /* missing */
  }
  if (!homeOk) {
    add('takx.install', 'TAKX install', 'fail', `No TAKX install at ${resolved.home} (from ${from}).`, pointHint);
  } else {
    const launcher = join(resolved.home, platform === 'win32' ? 'TAKX.exe' : 'TAKX');
    let launcherOk = false;
    try {
      launcherOk = statSync(launcher).isFile();
      if (launcherOk && platform !== 'win32') accessSync(launcher, constants.X_OK);
    } catch {
      launcherOk = false;
    }
    if (!launcherOk) add('takx.install', 'TAKX install', 'fail', `${resolved.home} (from ${from}) has no executable ${basename(launcher)} launcher.`, pointHint);
    else add('takx.install', 'TAKX install', 'ok', `${resolved.home} (from ${from})`);

    const v = readTakxVersion(resolved.home);
    takxVersion = v?.version ?? null;
    if (!v) {
      add('takx.version', 'TAKX version', 'fail', `No load/platform-<version>.jar in ${resolved.home}, so its version is unknown.`, pointHint);
    } else if (!SUPPORTED_TAKX.test(v.version)) {
      add('takx.version', 'TAKX version', 'fail', `TAKX ${v.version}; takx-reactive supports TAKX 5.8.x only.`, 'Install TAKX 5.8.x, or point --takx/TAKX_HOME at a 5.8 install.');
    } else {
      add('takx.version', 'TAKX version', 'ok', `TAKX ${v.version}`);
    }

    const pd = join(resolved.home, 'plugins');
    let isDir = false;
    try {
      isDir = statSync(pd).isDirectory();
    } catch {
      /* missing */
    }
    if (!isDir) {
      add('takx.plugins', 'TAKX plugins folder', 'fail', `${pd} doesn't exist.`, 'Check that this is a complete TAKX install.');
    } else {
      pluginsDir = pd;
      try {
        accessSync(pd, constants.W_OK);
        add('takx.plugins', 'TAKX plugins folder', 'ok', `${pd} is writable`);
      } catch {
        add('takx.plugins', 'TAKX plugins folder', 'fail', `${pd} isn't writable by this user, so plugins can't be installed.`, `Make it writable (e.g. sudo chown -R "$USER" "${pd}"), or use a TAKX install you own.`);
      }
    }
  }

  if (opts.toolchain ?? true) {
    // ---- Java (Gradle) ----
    const j = probeJava(env, platform);
    const javaWhere = j.source === 'JAVA_HOME' ? `JAVA_HOME=${env.JAVA_HOME}` : j.java ?? 'PATH';
    const jdkHint = `Install a JDK ${MIN_JAVA} (e.g. Temurin 17) and set JAVA_HOME to it.`;
    if (!j.java) {
      add('java', 'Java (JDK 17+)', 'fail', j.source === 'JAVA_HOME' ? `JAVA_HOME is ${env.JAVA_HOME}, which has no bin/java.` : 'No java on PATH and JAVA_HOME is not set.', jdkHint);
    } else if (j.major === null) {
      add('java', 'Java (JDK 17+)', 'fail', `Couldn't read the version of ${j.java}${j.error ? ` (${j.error})` : ''}.`, jdkHint);
    } else if (j.major < MIN_JAVA) {
      add('java', 'Java (JDK 17+)', 'fail', `Java ${j.major} (${javaWhere}); Gradle builds need Java ${MIN_JAVA} or newer.`, jdkHint);
    } else if (!j.javac) {
      add('java', 'Java (JDK 17+)', 'fail', `Java ${j.major} at ${j.java} is a JRE: no javac next to it, so Gradle can't compile.`, jdkHint);
    } else if (j.major > MAX_GRADLE_JAVA) {
      add('java', 'Java (JDK 17+)', 'warn', `JDK ${j.major} (${javaWhere}); the scaffold's Gradle 8.14 runs on Java ${MIN_JAVA}-${MAX_GRADLE_JAVA}.`, `Set JAVA_HOME to a JDK ${MIN_JAVA}-${MAX_GRADLE_JAVA}.`);
    } else {
      add('java', 'Java (JDK 17+)', 'ok', `JDK ${j.major} (${javaWhere})`);
    }

    // ---- Node ----
    const n = probeNode(env, platform);
    const nodeHint = `Install Node ${MIN_NODE} (e.g. nvm install ${MIN_NODE}) and put it on PATH.`;
    // With takxReactive.buildWeb=false the jar build runs no Node; dev still needs it.
    const nodeMiss: CheckStatus = root && !buildWeb && !dev ? 'warn' : 'fail';
    if (!n.node) add('node', `Node ${MIN_NODE}+`, nodeMiss, 'No node on PATH.', nodeHint);
    else if (n.major === null) add('node', `Node ${MIN_NODE}+`, nodeMiss, `Couldn't read the version of ${n.node}${n.error ? ` (${n.error})` : ''}.`, nodeHint);
    else if (n.major < MIN_NODE) add('node', `Node ${MIN_NODE}+`, nodeMiss, `Node ${n.version} at ${n.node}; takx-reactive needs Node ${MIN_NODE} or newer.`, nodeHint);
    else add('node', `Node ${MIN_NODE}+`, 'ok', `Node ${n.version} (${n.node})`);
  }

  // ---- Runtime plugin ----
  // TAKX resolves @PluginDependency("plugin.takx-reactive-runtime") by file-name prefix (#148).
  const dependency = '@PluginDependency("plugin.takx-reactive-runtime")';
  let runtime: RuntimeJarInfo | null = null;
  if (pluginsDir) {
    const jars = listRuntimeJars(pluginsDir);
    const maven = listMavenRuntimeJars(pluginsDir);
    const mavenNote = maven.length ? ` (${maven.join(', ')} is there under its Maven Central name, which TAKX can't resolve)` : '';
    if (jars.length === 0) {
      if (dev) add('runtime.present', 'Runtime plugin', 'warn', `No plugin.takx-reactive-runtime-*.jar in ${pluginsDir}${mavenNote}.`, '`takx-reactive dev` installs the dev runtime.');
      else add('runtime.present', 'Runtime plugin', 'fail', `No plugin.takx-reactive-runtime-*.jar in ${pluginsDir}${mavenNote}; plugins that need it fail to deploy.`, `Install plugin.takx-reactive-runtime-${bridgeVersion ?? CLI_VERSION}.jar (dev.atakreactive:takx-runtime) into ${pluginsDir}: \`takx-reactive install-runtime\`${bridgeVersion && bridgeVersion !== CLI_VERSION ? ` --version ${bridgeVersion}` : ''} downloads, checks and installs it.`);
    } else if (jars.length > 1) {
      add(
        'runtime.present',
        'Runtime plugin',
        'fail',
        `${jars.length} runtime jars in ${pluginsDir}: ${jars.join(', ')}. TAKX resolves ${dependency} by file-name prefix and treats more than one match as ambiguous, so every plugin that depends on the runtime fails to deploy.`,
        `Replace a runtime, never add one beside it: keep exactly one and move the others out of ${pluginsDir} (or run \`takx-reactive install-runtime\`, which leaves exactly one).`,
      );
    } else {
      const file = join(pluginsDir, jars[0]!);
      try {
        runtime = readRuntimeJar(file);
        add('runtime.present', 'Runtime plugin', 'ok', `${jars[0]} (runtime ${runtime.version})`);
      } catch (e) {
        add('runtime.present', 'Runtime plugin', 'fail', `${file} isn't a readable jar: ${(e as Error).message}.`, 'Reinstall the runtime jar.');
      }
    }

    // The runtime under its Maven Central file name (#148). Reported only when there is one.
    if (maven.length > 0) {
      const t = 'Maven-named runtime';
      const names = maven.join(', ');
      if (jars.length > 0) {
        add(
          'runtime.mavenName',
          t,
          'warn',
          `${names} in ${pluginsDir} is the runtime under its Maven Central file name. TAKX deploys it as a separate module nothing depends on, and unpacks it (~86 MB) into its temp folder on every start.`,
          `Remove ${names} from ${pluginsDir}; don't rename it while ${jars.join(', ')} is there (two runtimes make every dependent plugin fail). \`takx-reactive install-runtime\` moves it out for you.`,
        );
      } else {
        const target = takxRuntimeName(maven[0]!)!;
        const rename = maven.length === 1
          ? `Rename ${maven[0]} to ${target} (move it, don't copy it), or run \`takx-reactive install-runtime\`, which installs the runtime under that name and moves ${maven[0]} out.`
          : `Rename one of them to plugin.takx-reactive-runtime-<version>.jar (e.g. ${maven[0]} to ${target}) and remove the others: TAKX needs exactly one runtime. Or run \`takx-reactive install-runtime\`, which does that.`;
        add(
          'runtime.mavenName',
          t,
          dev ? 'warn' : 'fail',
          `${names} in ${pluginsDir} is the runtime under its Maven Central file name, and the only runtime. TAKX can't resolve ${dependency} from that name, so every plugin that depends on the runtime fails to deploy.`,
          rename,
        );
      }
    }
  }

  if (runtime) {
    // Compatibility with the project's bridge (#9).
    const title = 'Runtime compatible';
    const devFix = '`takx-reactive dev` installs a dev runtime matching the bridge.';
    if (!root) {
      add('runtime.compatible', title, 'ok', `runtime ${runtime.version}; not in a project, so no bridge to compare against`);
    } else {
      const c = checkCompatibility(bridgeVersion, runtime.version);
      if (c.status === 'compatible') {
        add('runtime.compatible', title, 'ok', `runtime ${c.runtime} and the project's bridge ${c.bridge} share major.minor`);
      } else if (c.status === 'skipped') {
        const which = c.bridge === 'unknown' ? `the project's bridge version (takxReactive.version in gradle.properties)` : `the runtime's version (${basename(runtime.file)})`;
        add('runtime.compatible', title, 'warn', `Can't check: ${which} is unknown (bridge ${c.bridge}, runtime ${c.runtime}).`, c.bridge === 'unknown' ? 'Set takxReactive.version in gradle.properties.' : 'Install a released runtime jar, which carries its version.');
      } else {
        const fix = c.bridgeLine
          ? `Install plugin.takx-reactive-runtime ${c.bridgeLine}.x, or set takxReactive.version to ${c.runtime} and rebuild the plugin.`
          : 'Fix the version, or install a released runtime jar.';
        add('runtime.compatible', title, dev ? 'warn' : 'fail', `Incompatible: ${c.problem}.`, dev ? devFix : fix);
      }
    }

    // Release or dev build (#7, #71).
    const t = 'Runtime build';
    if (runtime.build === 'release') {
      if (dev) add('runtime.build', t, 'warn', 'Release build installed; it ignores the dev-server override.', '`takx-reactive dev` replaces it with the dev runtime (and says how to restore it).');
      else add('runtime.build', t, 'ok', 'release build');
    } else if (runtime.build === 'dev') {
      if (dev) add('runtime.build', t, 'ok', 'dev build');
      else add('runtime.build', t, 'warn', 'Dev build installed: fine for development, never for a fielded TAKX.', 'Put the release runtime back before shipping this TAKX: `takx-reactive dev --restore-runtime`, or install dev.atakreactive:takx-runtime by hand.');
    } else {
      add('runtime.build', t, 'warn', `${basename(runtime.file)} has no TAKX-Reactive-Build stamp, so release or dev is unknown.`, 'Install a runtime jar built by takx-reactive 0.1.0 or later.');
    }
  }

  // ---- Other plugins' bridge against the runtime (#148) ----
  // Normally the installed runtime. Under --dev, the runtime `dev` is about to install instead: a dev build of the
  // project's takxReactive.version, which replaces whatever is installed (dev.ts), so that is what other plugins'
  // panels will meet. Without a known project version, --dev falls back to the installed runtime.
  const devTarget = dev && root && bridgeVersion && bridgeVersion !== UNKNOWN ? bridgeVersion : null;
  const target: { version: string; what: string } | null = devTarget
    ? { version: devTarget, what: `the dev runtime \`dev\` installs, ${devTarget} from the project's takxReactive.version` }
    : runtime
      ? { version: runtime.version, what: `the installed runtime ${runtime.version}` }
      : null;
  if (pluginsDir && target) {
    const t = "Other plugins' bridge";
    const rl = versionLine(target.version);
    const line = rl ? `${rl}.x` : target.version;
    const { mismatched, skipped, compatible } = incompatiblePlugins(pluginsDir, target.version);
    const unknownNote = skipped.length ? `; ${skipped.length} with an unknown bridge version skipped (${skipped.map((p) => basename(p.file)).join(', ')})` : '';
    if (target.version === UNKNOWN) {
      add('plugins.bridgeVersion', t, 'ok', `runtime version unknown (${basename(runtime!.file)}), so nothing to compare`);
    } else if (mismatched.length > 0) {
      const one = mismatched.length === 1;
      const list = mismatched.map((m) => `${basename(m.plugin.file)} (bridge ${m.plugin.version})`).join(', ');
      add(
        'plugins.bridgeVersion',
        t,
        'warn',
        `${mismatched.length} installed plugin${one ? '' : 's'} bundle${one ? 's' : ''} a takx-reactive bridge whose major.minor differs from ${target.what}${rl ? ` (${line})` : ''}, so that runtime refuses ${one ? 'its panel' : 'their panels'}: ${list}${unknownNote}.`,
        `Rebuild those plugins against takx-reactive ${line}, or remove them. One runtime serves every plugin: replace it, never add a second.`,
      );
    } else if (compatible.length > 0) {
      add('plugins.bridgeVersion', t, 'ok', `${compatible.length} plugin${compatible.length === 1 ? '' : 's'} bundle${compatible.length === 1 ? 's' : ''} the bridge, all ${line} like ${target.what}${unknownNote}`);
    } else if (skipped.length > 0) {
      add('plugins.bridgeVersion', t, 'ok', `nothing to compare${unknownNote.replace(/^; /, ': ')}`);
    } else {
      add('plugins.bridgeVersion', t, 'ok', 'no other plugin bundles the bridge');
    }
  }

  // ---- Other plugins bundling JavaFX ----
  if (pluginsDir) {
    const flagged: string[] = [];
    const unreadable: string[] = [];
    for (const jar of listPluginJars(pluginsDir)) {
      if (isRuntimeJar(jar)) continue; // the runtime owns the one copy
      try {
        const hits = javafxEntries(jar);
        if (hits.length > 0) flagged.push(`${basename(jar)} (${hits[0]}${hits.length > 1 ? `, +${hits.length - 1} more` : ''})`);
      } catch {
        unreadable.push(basename(jar));
      }
    }
    if (flagged.length > 0) {
      add('plugins.javafx', 'Other plugins', 'warn', `Bundle their own JavaFX, which clashes with the runtime's: ${flagged.join('; ')}.`, 'Remove or rebuild those plugins without JavaFX if panels fail to load.');
    } else if (unreadable.length > 0) {
      add('plugins.javafx', 'Other plugins', 'warn', `Couldn't read ${unreadable.join(', ')} as jars.`, `Remove files that aren't plugin jars from ${pluginsDir}.`);
    } else {
      add('plugins.javafx', 'Other plugins', 'ok', 'none bundles JavaFX');
    }
  }

  // ---- Project ----
  if (root) {
    if (config) add('project.marker', 'Project marker', 'ok', `${join(root, PROJECT_MARKER)} (plugin ${config.pluginId})`);
    else add('project.marker', 'Project marker', 'fail', markerError!, 'Fix takx-reactive.json by hand (schemaVersion, pluginId, devPort), or compare with a fresh `takx-reactive init`.');

    const web = join(root, 'web');
    if (existsSync(join(web, 'package.json')) && !existsSync(join(web, 'node_modules'))) {
      add('project.node-modules', 'web dependencies', 'warn', `${join(web, 'node_modules')} is missing.`, buildWeb ? 'The first build runs npm ci; or run it now: cd web && npm install' : 'cd web && npm install');
    } else if (existsSync(join(web, 'package.json'))) {
      add('project.node-modules', 'web dependencies', 'ok', 'web/node_modules present');
    }

    const base = resolveViteBase(web);
    const baseTitle = "Vite base './'";
    const baseFix = "Set base: './' in web/vite.config.ts.";
    switch (base.kind) {
      case 'relative':
        add('project.vite-base', baseTitle, 'ok', `base '${base.value}' (${basename(base.from)})`);
        break;
      case 'absolute':
        add('project.vite-base', baseTitle, 'fail', `base is '${base.value}' in ${base.from}; root-absolute asset URLs get 403 behind TAKX's session token (blank panel).`, baseFix);
        break;
      case 'default':
        add('project.vite-base', baseTitle, 'fail', `${base.from} sets no base, so Vite uses '/'; root-absolute asset URLs get 403 behind TAKX's session token (blank panel).`, baseFix);
        break;
      case 'unresolved':
        add('project.vite-base', baseTitle, 'warn', `Can't tell what base \`${base.expr}\` in ${base.from} resolves to.`, "Make it the literal './'.");
        break;
      case 'no-config':
        add('project.vite-base', baseTitle, 'fail', `No vite.config.ts in ${web}.`, "Restore web/vite.config.ts (with base: './') from a fresh `takx-reactive init`.");
        break;
    }

    const index = join(web, 'dist', 'index.html');
    if (existsSync(index)) {
      const bad = rootAbsoluteUrls(readFileSync(index, 'utf-8'));
      if (bad.length > 0) {
        add('project.dist', 'Built bundle', 'fail', `${index} has root-absolute URLs (${bad.slice(0, 3).join(', ')}${bad.length > 3 ? ', …' : ''}), which get 403 in TAKX.`, "Set base: './' and rebuild web/ (cd web && npm run build).");
      } else {
        add('project.dist', 'Built bundle', 'ok', 'web/dist/index.html uses relative URLs');
      }
    }

    const port = opts.port ?? config?.devPort;
    if (port !== undefined) {
      const p = await portFree(port);
      if (p.free) {
        add('project.dev-port', 'Dev port', 'ok', `${port} is free on 127.0.0.1`);
      } else {
        const what = p.code === 'EADDRINUSE' ? 'in use' : `not bindable (${p.code})`;
        add('project.dev-port', 'Dev port', dev ? 'fail' : 'warn', `Port ${port} is ${what} on 127.0.0.1${dev ? '' : '; `dev` would fail'}.`, `Stop what holds it (ss -ltnp | grep :${port}), or change devPort in takx-reactive.json (--port for one run).`);
      }
    }
  }

  return {
    ok: !checks.some((c) => c.status === 'fail'),
    dev,
    takx: homeOk ? { home: resolved.home, source: resolved.source, version: takxVersion } : null,
    project: root ? { root, pluginId: config?.pluginId ?? null, bridgeVersion } : null,
    runtime,
    checks,
  };
}

/** Print a result for a person (stderr, through the logger). */
export function reportPreflight(r: PreflightResult, log: Logger): void {
  if (!r.project) log.info('Not in a takx-reactive project: machine checks only.');
  for (const c of r.checks) {
    const line = `${c.title}: ${c.message}`;
    if (c.status === 'ok') log.done(line);
    else if (c.status === 'warn') log.warn(line);
    else log.error(line);
    if (c.fix) log.detail(`Fix: ${c.fix}`);
  }
  const fails = r.checks.filter((c) => c.status === 'fail').length;
  const warns = r.checks.filter((c) => c.status === 'warn').length;
  const counts = `${fails} failed, ${warns} warning${warns === 1 ? '' : 's'}`;
  if (fails > 0) log.error(`Preflight failed (${counts}).`);
  else log.done(`Preflight passed (${counts}).`);
}
