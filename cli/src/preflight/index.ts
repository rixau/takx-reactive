import { accessSync, constants, existsSync, readFileSync, statSync } from 'node:fs';
import { basename, join } from 'node:path';
import { CliError } from '../lib/errors';
import { type Logger } from '../lib/log';
import { JAVAFX_HOST_VERSION } from '../lib/version';
import { findProjectRoot, parseProjectConfig, PROJECT_MARKER, type ProjectConfig } from '../lib/project';
import { readTakxVersion, resolveTakxHome, type ResolvedTakxHome } from '../lib/takxHome';
import { portFree, readProperties, resolveViteBase, rootAbsoluteUrls } from './project';
import {
  classifyPlugins,
  HOST_DEPENDENCY,
  HOST_ID,
  listHostJars,
  listLegacyRuntimeJars,
  listMavenHostJars,
  listRuntimeLibraryJars,
  readHostJar,
  takxHostName,
  type HostJarInfo,
  type InstalledPlugin,
} from './host';
import { javafxEntries } from './runtime';
import { jarsOf } from '../takx/install';
import { MAX_GRADLE_JAVA, MIN_JAVA, MIN_NODE, probeJava, probeNode } from './toolchain';

/**
 * `takx-reactive preflight`: can this machine build and run a takx-reactive plugin?
 * Read-only. It never writes to TAKX or the project (the dev-port check binds the port
 * and closes it at once). `dev` and `build --install` (#76) call {@link runPreflight}
 * and stop on a failure.
 */

export type CheckStatus = 'ok' | 'warn' | 'fail';

export interface CheckResult {
  /** Stable id, e.g. `takx.version`, `host.present`. */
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
  /** `preflight --dev`: checks for `dev` (a free dev port; the project's own dev jar isn't reported as a dev build). */
  dev?: boolean;
  /** Dev port override (`--port`); default the marker's `devPort`. */
  port?: number;
  platform?: NodeJS.Platform;
  /**
   * Run the Java and Node checks (default true). `build --install` passes false: it reads only the TAKX and
   * host checks, and probing Java starts a JVM (`java -version`) whose answer it would throw away (#257).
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
  /** The JavaFX host installed, when there is exactly one readable host jar. */
  host: HostJarInfo | null;
  /** The plugins in `plugins/` (not the host or a runtime), classified by model. */
  plugins: InstalledPlugin[];
  /** 0.1/0.2 shared runtimes in `plugins/` (`plugin.takx-reactive-runtime-*.jar`). */
  legacyRuntimes: string[];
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

  // ---- Project (read first: dev's checks need its plugin id) ----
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

  // ---- The JavaFX host and the plugins on it (the 0.3 split model, #298, #307) ----
  // TAKX resolves @PluginDependency("plugin.takx-reactive-javafx") by file-name prefix, as it did the runtime (#148).
  let host: HostJarInfo | null = null;
  let plugins: InstalledPlugin[] = [];
  let legacy: string[] = [];
  if (pluginsDir) {
    const installHint = `\`takx-reactive install-runtime\` downloads, checks and installs it (plugin.${HOST_ID}-${JAVAFX_HOST_VERSION}.jar).`;
    const hosts = listHostJars(pluginsDir);
    const mavenHosts = listMavenHostJars(pluginsDir);
    legacy = listLegacyRuntimeJars(pluginsDir);
    const library = listRuntimeLibraryJars(pluginsDir);
    const classified = classifyPlugins(pluginsDir);
    plugins = classified.plugins;
    const own = new Set(root && config && dev ? jarsOf(pluginsDir, config.pluginId) : []);

    const t = 'JavaFX host';
    if (hosts.length === 0) {
      const mavenNote = mavenHosts.length ? ` (${mavenHosts.join(', ')} is there under its Maven Central name, which TAKX can't resolve)` : '';
      add('host.present', t, 'fail', `No plugin.${HOST_ID}-*.jar in ${pluginsDir}${mavenNote}; every takx-reactive 0.3 plugin needs it and fails to deploy without it.`, installHint);
    } else if (hosts.length > 1) {
      add(
        'host.present',
        t,
        'fail',
        `${hosts.length} JavaFX host jars in ${pluginsDir}: ${hosts.join(', ')}. TAKX resolves @PluginDependency("${HOST_DEPENDENCY}") by file-name prefix and treats more than one match as ambiguous, so every plugin that depends on the host fails to deploy.`,
        `Keep exactly one: \`takx-reactive install-runtime\` installs one and moves the others out of ${pluginsDir}.`,
      );
    } else {
      const file = join(pluginsDir, hosts[0]!);
      try {
        const h = readHostJar(file);
        if (!h.hostClasses || h.apiLevel === null) {
          add('host.present', t, 'fail', `${hosts[0]} isn't a takx-reactive JavaFX host: ${!h.hostClasses ? 'it has no host classes' : 'its manifest has no TAKX-Reactive-JavaFX-Api-Level'}.`, `Move it out of ${pluginsDir}; ${installHint}`);
        } else {
          host = h;
          add('host.present', t, 'ok', `${hosts[0]} (host ${h.version ?? 'unknown'}, API level ${h.apiLevel}${h.openjfx ? `, OpenJFX ${h.openjfx}` : ''})`);
        }
      } catch (e) {
        add('host.present', t, 'fail', `${file} isn't a readable jar: ${(e as Error).message}.`, `Move it out of ${pluginsDir}; ${installHint}`);
      }
    }

    // The host under its Maven Central file name. Reported only when there is one.
    if (mavenHosts.length > 0) {
      const names = mavenHosts.join(', ');
      const target = takxHostName(mavenHosts[0]!)!;
      add(
        'host.mavenName',
        'Maven-named JavaFX host',
        hosts.length ? 'warn' : 'fail',
        hosts.length
          ? `${names} in ${pluginsDir} is the JavaFX host under its Maven Central file name, beside ${hosts.join(', ')}. TAKX deploys it as a separate module with its own OpenJFX (~80 MB unpacked on every start).`
          : `${names} in ${pluginsDir} is the JavaFX host under its Maven Central file name. TAKX can't resolve @PluginDependency("${HOST_DEPENDENCY}") from that name, so every plugin that depends on the host fails to deploy.`,
        hosts.length
          ? `Remove ${names} from ${pluginsDir} (\`takx-reactive install-runtime\` moves it out).`
          : `Rename ${mavenHosts[0]} to ${target} (move it, don't copy it; keep exactly one host), or run \`takx-reactive install-runtime\`, which does that.`,
      );
    }

    // A 0.1/0.2 shared runtime. No compatibility with 0.3 (owner decision, #298): its plugins are rebuilt on 0.3.
    if (legacy.length > 0) {
      const names = legacy.join(', ');
      const users = plugins.filter((p) => p.model === 'legacy').map((p) => basename(p.file));
      const usersNote = users.length ? ` Plugins built for it: ${users.join(', ')}.` : '';
      if (hosts.length > 0) {
        add(
          'runtime.legacy',
          'takx-reactive 0.1/0.2 runtime',
          'fail',
          `${names} (the 0.1/0.2 shared runtime, with its own OpenJFX) is installed beside the JavaFX host ${hosts.join(', ')}: TAKX would load two JavaFX into one process.${usersNote}`,
          `Run \`takx-reactive install-runtime\`, which moves ${legacy.length > 1 ? 'them' : 'it'} out of ${pluginsDir} (kept, not deleted); rebuild 0.1/0.2 plugins on takx-reactive 0.3.`,
        );
      } else {
        add(
          'runtime.legacy',
          'takx-reactive 0.1/0.2 runtime',
          'warn',
          `${names} is the 0.1/0.2 shared runtime. takx-reactive 0.3 plugins don't use it: they need the JavaFX host instead, and the two can't be installed together.${usersNote}`,
          `Run \`takx-reactive install-runtime\`: it installs the host and moves ${legacy.length > 1 ? 'these' : 'this'} out of ${pluginsDir}. Rebuild 0.1/0.2 plugins on takx-reactive 0.3.`,
        );
      }
    }

    // The runtime as a Maven library in plugins/: since 0.3 each plugin bundles it.
    if (library.length > 0) {
      add(
        'runtime.library',
        'Runtime library in plugins/',
        'warn',
        `${library.join(', ')} in ${pluginsDir} is the takx-reactive runtime as a library, not a TAKX plugin: since 0.3 each plugin bundles its own copy, and TAKX would deploy this one as a module nothing uses.`,
        `Remove ${library.length > 1 ? 'them' : 'it'} from ${pluginsDir} (\`takx-reactive install-runtime\` moves ${library.length > 1 ? 'them' : 'it'} out).`,
      );
    }

    // The host's API level against what each 0.3 plugin needs.
    const bundled = plugins.filter((p) => p.model === 'bundled');
    if (host && host.apiLevel !== null && bundled.length > 0) {
      const level = host.apiLevel;
      const tooNew = bundled.filter((p) => (p.javafxApi ?? 1) > level);
      if (tooNew.length > 0) {
        const list = tooNew.map((p) => `${basename(p.file)} (needs ${p.javafxApi})`).join(', ');
        const needs = tooNew.length === 1 ? 'this plugin needs' : 'these plugins need';
        const page = tooNew.length === 1 ? 'Its panel shows' : 'Their panels show';
        add(
          'host.api',
          'JavaFX host API',
          'fail',
          `The JavaFX host${host.version ? ` ${host.version}` : ''} provides API level ${level}, below what ${needs}: ${list}. ${page} the "host too old" page.`,
          'Install a newer JavaFX host: `takx-reactive install-runtime` (a newer takx-reactive CLI pins a newer host).',
        );
      } else {
        add('host.api', 'JavaFX host API', 'ok', `API level ${level} covers every takx-reactive 0.3 plugin installed (${bundled.length})`);
      }
    }

    // 0.1/0.2 plugins: they need the old shared runtime, which 0.3 replaces. Never compatible: rebuild them.
    const legacyPlugins = plugins.filter((p) => p.model === 'legacy');
    if (legacyPlugins.length > 0) {
      const list = legacyPlugins.map((p) => `${basename(p.file)}${p.takxReactiveVersion ? ` (takx-reactive ${p.takxReactiveVersion})` : ''}`).join(', ');
      add(
        'plugins.legacy',
        'takx-reactive 0.1/0.2 plugins',
        'warn',
        `${legacyPlugins.length} installed plugin${legacyPlugins.length === 1 ? ' was' : 's were'} built on takx-reactive 0.1/0.2 and need${legacyPlugins.length === 1 ? 's' : ''} the shared runtime 0.3 no longer has: ${list}. ${legacyPlugins.length === 1 ? 'It' : 'They'} won't load next to the JavaFX host.`,
        `Rebuild ${legacyPlugins.length === 1 ? 'it' : 'them'} on takx-reactive 0.3 (docs/migrating-0.2-to-0.3.md), or remove ${legacyPlugins.length === 1 ? 'it' : 'them'}.`,
      );
    }

    // Dev-built plugins carry the runtime's test hook. Under --dev, the project's own dev jar is what `dev` installs.
    const devBuilt = plugins.filter((p) => p.devBuild && !own.has(basename(p.file)));
    if (devBuilt.length > 0) {
      add(
        'plugins.devBuild',
        'Dev-built plugins',
        'warn',
        `${devBuilt.map((p) => basename(p.file)).join(', ')} ${devBuilt.length === 1 ? 'is a dev build' : 'are dev builds'} (the runtime's test hook is in the jar): fine for development, never for a fielded TAKX.`,
        `Install the release build (\`takx-reactive build --install\` in the plugin's project) before shipping this TAKX.`,
      );
    }

    // Plugins bundling their own JavaFX, which clashes with the host's.
    const flagged: string[] = [];
    for (const p of plugins) {
      try {
        const hits = javafxEntries(p.file);
        if (hits.length > 0) flagged.push(`${basename(p.file)} (${hits[0]}${hits.length > 1 ? `, +${hits.length - 1} more` : ''})`);
      } catch {
        /* unreadable: listed below */
      }
    }
    if (flagged.length > 0) {
      add('plugins.javafx', 'Other plugins', 'warn', `Bundle their own JavaFX, which clashes with the JavaFX host's: ${flagged.join('; ')}.`, 'Remove or rebuild those plugins without JavaFX if panels fail to load.');
    } else if (classified.unreadable.length > 0) {
      add('plugins.javafx', 'Other plugins', 'warn', `Couldn't read ${classified.unreadable.join(', ')} as jars.`, `Remove files that aren't plugin jars from ${pluginsDir}.`);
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
    host,
    plugins,
    legacyRuntimes: legacy,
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
