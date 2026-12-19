import { readdirSync } from 'node:fs';
import { basename, join } from 'node:path';
import { classFileStrings, readManifest, SMALL_ENTRY_MAX, withJar, type Jar } from './jar';
import { isMavenRuntimeName, hasRuntimeClasses, readPluginBridge, RUNTIME_JAR } from './runtime';

/**
 * The 0.3 split model (#298, #307): one JavaFX host per TAKX, `plugin.takx-reactive-javafx-<host version>.jar`
 * (javafx-host/), which holds OpenJFX and the once-per-process setup; every takx-reactive plugin bundles its own
 * runtime and bridge, relocated into its own package, and depends on the host with
 * `@PluginDependency("plugin.takx-reactive-javafx")`.
 *
 * What preflight and `install-runtime` read here, from jars in `plugins/`, without loading them:
 * - the host jar's manifest (`TAKX-Reactive-JavaFX-Host-Version`, `-JavaFX-Api-Level`, `-OpenJFX-Version`, #301);
 * - a plugin's manifest as the takx-reactive Gradle plugin stamps it (#303): `TAKX-Reactive-Model: bundled`,
 *   `TAKX-Reactive-Runtime-Build: release|dev`, `TAKX-Reactive-JavaFX-Api` (the lowest host API level it needs) and
 *   `TAKX-Reactive-Package`;
 * - for a jar without those stamps, its class strings: an `@PluginDependency("plugin.takx-reactive-runtime")` (a
 *   0.1/0.2 plugin, which needs the shared runtime 0.3 no longer has), and the 0.1/0.2 bridge merged unrelocated.
 */

/** The host's plugin id: TAKX resolves `@PluginDependency("plugin.takx-reactive-javafx")` by this file-name prefix. */
export const HOST_ID = 'takx-reactive-javafx';
export const HOST_DEPENDENCY = 'plugin.takx-reactive-javafx';
/** Every jar TAKX would take for the host. More than one is ambiguous, and every dependent plugin fails to deploy. */
export const HOST_JAR = /^plugin\.takx-reactive-javafx-.*\.jar$/;
/** The host under its Maven Central file name (`dev.atakreactive:takx-javafx`), group 1 the version. */
export const MAVEN_HOST_JAR = /^takx-javafx-(\d.*)\.jar$/;
const MAVEN_CLASSIFIER_JAR = /-(?:sources|javadoc|tests?|test-sources|test-fixtures|all|shadow)\.jar$/;
/** The host's own classes. */
const HOST_PACKAGE = 'dev/atakreactive/takx/javafx/';

/** The 0.1/0.2 shared runtime's dependency name. */
export const RUNTIME_DEPENDENCY = 'plugin.takx-reactive-runtime';

// ---- The host jar ----

export function isMavenHostName(name: string): boolean {
  return MAVEN_HOST_JAR.test(name) && !MAVEN_CLASSIFIER_JAR.test(name);
}

/** Whether the jar at `path` carries the host's classes (central directory only). False if it isn't a readable jar. */
export function hasHostClasses(path: string): boolean {
  try {
    return withJar(path, (jar) => jar.entries.some((e) => e.name.startsWith(HOST_PACKAGE) && e.name.endsWith('.class')));
  } catch {
    return false;
  }
}

/** Host jars under the name TAKX resolves, sorted. */
export function listHostJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => HOST_JAR.test(n))
    .sort();
}

/** The host under its Maven Central name (with the host's classes, so a sources jar or a stray file isn't taken for it), sorted. */
export function listMavenHostJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => isMavenHostName(n) && hasHostClasses(join(pluginsDir, n)))
    .sort();
}

/** The name TAKX needs for a Maven-named host jar: `takx-javafx-1.0.0.jar` → `plugin.takx-reactive-javafx-1.0.0.jar`. */
export function takxHostName(mavenName: string): string | null {
  const m = isMavenHostName(mavenName) ? MAVEN_HOST_JAR.exec(mavenName) : null;
  return m ? `plugin.${HOST_ID}-${m[1]}.jar` : null;
}

export interface HostJarInfo {
  file: string;
  /** `TAKX-Reactive-JavaFX-Host-Version`, else `Implementation-Version`, else null. */
  version: string | null;
  /** `TAKX-Reactive-JavaFX-Api-Level`: the highest host API level it provides; null if missing or not a number. */
  apiLevel: number | null;
  /** `TAKX-Reactive-OpenJFX-Version`. */
  openjfx: string | null;
  /** The jar holds the host's classes. */
  hostClasses: boolean;
}

/** A manifest value by key, ignoring case as java.util.jar does. */
export function manifestValue(mf: Record<string, string> | null, key: string): string | null {
  if (!mf) return null;
  const k = key.toLowerCase();
  for (const [name, v] of Object.entries(mf)) if (name.toLowerCase() === k) return v.trim() || null;
  return null;
}

function positiveInt(v: string | null): number | null {
  return v !== null && /^[1-9]\d{0,8}$/.test(v) ? Number(v) : null;
}

/** Read a host jar's manifest. Throws if the file isn't a readable jar. */
export function readHostJar(path: string): HostJarInfo {
  return withJar(path, (jar) => {
    const mf = readManifest(jar, { maxBytes: SMALL_ENTRY_MAX });
    return {
      file: path,
      version: manifestValue(mf, 'TAKX-Reactive-JavaFX-Host-Version') ?? manifestValue(mf, 'Implementation-Version'),
      apiLevel: positiveInt(manifestValue(mf, 'TAKX-Reactive-JavaFX-Api-Level')),
      openjfx: manifestValue(mf, 'TAKX-Reactive-OpenJFX-Version'),
      hostClasses: jar.entries.some((e) => e.name.startsWith(HOST_PACKAGE) && e.name.endsWith('.class')),
    };
  });
}

// ---- Legacy (0.1/0.2) runtimes ----

/**
 * The 0.1/0.2 shared runtime in `plugins/`: every `plugin.takx-reactive-runtime-*.jar` (TAKX resolves those for 0.1/0.2
 * plugins, and each carries its own OpenJFX, so beside the host TAKX would load two JavaFX). Sorted.
 */
export function listLegacyRuntimeJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => RUNTIME_JAR.test(n))
    .sort();
}

/**
 * The runtime under its Maven Central name (`takx-runtime-<v>.jar`, `takx-runtime-dev-<v>.jar`) with the runtime's
 * classes: since 0.3 a library each plugin bundles, never a TAKX plugin. Sorted.
 */
export function listRuntimeLibraryJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => isMavenRuntimeName(n) && hasRuntimeClasses(join(pluginsDir, n)))
    .sort();
}

// ---- Plugins ----

export type PluginModel = 'bundled' | 'legacy' | 'none';

export interface InstalledPlugin {
  file: string;
  /**
   * `bundled`: built for 0.3 (manifest `TAKX-Reactive-Model: bundled`). `legacy`: a 0.1/0.2 takx-reactive plugin (it
   * depends on `plugin.takx-reactive-runtime`, or merges the 0.1/0.2 bridge unrelocated). `none`: not a takx-reactive
   * plugin, as far as its manifest and classes show.
   */
  model: PluginModel;
  /** `TAKX-Reactive-Runtime-Build` of a bundled plugin; null for the others. */
  runtimeBuild: 'release' | 'dev' | 'unknown' | null;
  /** It carries the runtime's test hook (a dev build: `Runtime-Build: dev`, or `PanelTestHook` classes in the jar). */
  devBuild: boolean;
  /** `TAKX-Reactive-JavaFX-Api` of a bundled plugin (1 when it isn't stamped); null for the others. */
  javafxApi: number | null;
  /** `TAKX-Reactive-Package` of a bundled plugin. */
  package: string | null;
  /** The takx-reactive version it was built with: `TAKX-Reactive-Version`, or a legacy plugin's bridge version. */
  takxReactiveVersion: string | null;
}

/** The runtime's test hook, under any package (relocated per plugin since 0.3). */
const TEST_HOOK_CLASS = /(?:^|\/)PanelTestHook[^/]*\.class$/;
/** The annotation TAKX reads a plugin's dependencies from, as it appears in an annotated class's constant pool. */
const PLUGIN_DEPENDENCY = Buffer.from('Lgov/takx/api/plugin/annotations/PluginDependency;');
const RUNTIME_DEPENDENCY_BYTES = Buffer.from(RUNTIME_DEPENDENCY);
const BRIDGE_PACKAGE = 'dev/atakreactive/takx/bridge/';
/** The unrelocated 0.1/0.2 bridge and runtime: never a plugin's own classes. */
const TAKX_REACTIVE_PACKAGES = /^dev\/atakreactive\/takx\/(?:bridge|runtime|javafx)\//;
/** Bounds for reading other people's jars: classes looked at, and bytes inflated, per jar. */
const MAX_CLASSES_SCANNED = 10_000;
const MAX_BYTES_SCANNED = 64 * 1024 * 1024;

/** Whether some class of the jar has `@PluginDependency("plugin.takx-reactive-runtime")`. Bounded; unreadable classes are skipped. */
function dependsOnLegacyRuntime(jar: Jar): boolean {
  let classes = 0;
  let bytes = 0;
  for (const e of jar.entries) {
    if (!e.name.endsWith('.class') || TAKX_REACTIVE_PACKAGES.test(e.name)) continue;
    if (++classes > MAX_CLASSES_SCANNED || bytes > MAX_BYTES_SCANNED) return false;
    let b: Buffer | null;
    try {
      b = jar.read(e.name, { maxBytes: SMALL_ENTRY_MAX });
    } catch {
      continue;
    }
    bytes += b?.length ?? 0; // what was inflated, whatever the jar declares
    if (!b || !b.includes(PLUGIN_DEPENDENCY) || !b.includes(RUNTIME_DEPENDENCY_BYTES)) continue;
    try {
      if (classFileStrings(b).includes(RUNTIME_DEPENDENCY)) return true;
    } catch {
      /* not a class file */
    }
  }
  return false;
}

/** Classify one plugin jar. Throws if the file isn't a readable jar. */
export function classifyPlugin(path: string): InstalledPlugin {
  const fromJar = withJar(path, (jar) => {
    let mf: Record<string, string> | null = null;
    try {
      mf = readManifest(jar, { maxBytes: SMALL_ENTRY_MAX });
    } catch {
      mf = null; // too large or corrupt: read as unstamped
    }
    const testHook = jar.entries.some((e) => TEST_HOOK_CLASS.test(e.name));
    const version = manifestValue(mf, 'TAKX-Reactive-Version');
    if (manifestValue(mf, 'TAKX-Reactive-Model') === 'bundled') {
      const rb = manifestValue(mf, 'TAKX-Reactive-Runtime-Build');
      const runtimeBuild: InstalledPlugin['runtimeBuild'] = rb === 'release' || rb === 'dev' ? rb : 'unknown';
      return {
        model: 'bundled' as const,
        runtimeBuild,
        devBuild: runtimeBuild === 'dev' || testHook,
        javafxApi: positiveInt(manifestValue(mf, 'TAKX-Reactive-JavaFX-Api')) ?? 1,
        package: manifestValue(mf, 'TAKX-Reactive-Package'),
        takxReactiveVersion: version,
      };
    }
    // 0.3 relocates the bridge, so its classes under their own package mean a 0.1/0.2 plugin merged it.
    const legacy = dependsOnLegacyRuntime(jar) || jar.entries.some((e) => e.name.startsWith(BRIDGE_PACKAGE) && e.name.endsWith('.class'));
    return { model: legacy ? ('legacy' as const) : ('none' as const), runtimeBuild: null, devBuild: testHook, javafxApi: null, package: null, takxReactiveVersion: version };
  });
  if (fromJar.model === 'bundled') return { file: path, ...fromJar };
  // The version of a merged 0.1/0.2 bridge (manifest stamp, else BridgeBuildInfo), and a 0.1/0.2 stamp alone (the
  // scaffold stamped it): also legacy. A 0.3 stamp without the bundled model is a jar built outside the Gradle plugin.
  let bridge = null;
  try {
    bridge = readPluginBridge(path);
  } catch {
    bridge = null;
  }
  const legacy = fromJar.model === 'legacy' || (bridge !== null && bridge.line !== null && isBefore03(bridge.line));
  return {
    file: path,
    ...fromJar,
    model: legacy ? 'legacy' : 'none',
    takxReactiveVersion: fromJar.takxReactiveVersion ?? (bridge && bridge.version !== 'unknown' ? bridge.version : null),
  };
}

function isBefore03(line: string): boolean {
  const [major, minor] = line.split('.').map(Number) as [number, number];
  return major === 0 && minor < 3;
}

/** Whether a file in `plugins/` is the host or a runtime (TAKX or Maven name), not a plugin to classify. */
export function isHostOrRuntimeJar(path: string): boolean {
  const name = basename(path);
  return HOST_JAR.test(name) || RUNTIME_JAR.test(name) || (isMavenHostName(name) && hasHostClasses(path)) || (isMavenRuntimeName(name) && hasRuntimeClasses(path));
}

/** Every plugin jar in `pluginsDir` (not the host, not a runtime), classified; files that aren't readable jars listed apart. */
export function classifyPlugins(pluginsDir: string): { plugins: InstalledPlugin[]; unreadable: string[] } {
  const plugins: InstalledPlugin[] = [];
  const unreadable: string[] = [];
  for (const n of readdirSync(pluginsDir).filter((x) => x.endsWith('.jar')).sort()) {
    const p = join(pluginsDir, n);
    if (isHostOrRuntimeJar(p)) continue;
    try {
      plugins.push(classifyPlugin(p));
    } catch {
      unreadable.push(n);
    }
  }
  return { plugins, unreadable };
}
