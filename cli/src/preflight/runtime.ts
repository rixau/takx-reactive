import { readdirSync } from 'node:fs';
import { basename, join } from 'node:path';
import { classFileStrings, classStringConstants, readManifest, withJar } from './jar';

/** Runtime plugin jars in `plugins/`: TAKX resolves `@PluginDependency("plugin.takx-reactive-runtime")` by this prefix. */
export const RUNTIME_JAR = /^plugin\.takx-reactive-runtime-.*\.jar$/;

/**
 * The runtime under its Maven Central file name (`dev.atakreactive:takx-runtime` or `:takx-runtime-dev`), group 1
 * the version. TAKX can't resolve `@PluginDependency("plugin.takx-reactive-runtime")` from this name (#148): it
 * deploys as a separate module nothing depends on.
 */
export const MAVEN_RUNTIME_JAR = /^takx-runtime(?:-dev)?-(\d.*)\.jar$/;

/** Runtime jars under their Maven Central name in `plugins/`, sorted. */
export function listMavenRuntimeJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => MAVEN_RUNTIME_JAR.test(n))
    .sort();
}

/** The name TAKX needs for a Maven-named runtime jar: `takx-runtime-0.1.0.jar` → `plugin.takx-reactive-runtime-0.1.0.jar`. */
export function takxRuntimeName(mavenName: string): string | null {
  const m = MAVEN_RUNTIME_JAR.exec(mavenName);
  return m ? `plugin.takx-reactive-runtime-${m[1]}.jar` : null;
}

const BUILD_INFO_CLASS = 'dev/atakreactive/takx/runtime/RuntimeBuildInfo.class';

/** What a build without a stamped version reports (`RuntimeCompatibility.UNKNOWN`). */
export const UNKNOWN = 'unknown';

/** `RuntimeCompatibility.VERSION`. */
const VERSION = /^(\d+)\.(\d+)(?:\.\d+)?(?:[-+].*)?$/;

export type RuntimeBuild = 'release' | 'dev' | 'unknown';

export interface RuntimeJarInfo {
  file: string;
  /** From the manifest's `Implementation-Version`, else `RuntimeBuildInfo.VERSION`, else `unknown`. */
  version: string;
  versionFrom: 'manifest' | 'RuntimeBuildInfo' | 'none';
  /** The manifest's `TAKX-Reactive-Build` (#7). */
  build: RuntimeBuild;
}

export function listRuntimeJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => RUNTIME_JAR.test(n))
    .sort();
}

/** Read a runtime jar's version and build stamp. Throws if the file isn't a readable jar. */
export function readRuntimeJar(path: string): RuntimeJarInfo {
  return withJar(path, (jar) => {
    const mf = readManifest(jar) ?? {};
    let version = mf['Implementation-Version']?.trim() || '';
    let versionFrom: RuntimeJarInfo['versionFrom'] = version ? 'manifest' : 'none';
    if (!version) {
      const cls = jar.read(BUILD_INFO_CLASS);
      const v = cls ? classFileStrings(cls).find((s) => s === UNKNOWN || VERSION.test(s)) : undefined;
      if (v) {
        version = v;
        versionFrom = 'RuntimeBuildInfo';
      }
    }
    const stamp = mf['TAKX-Reactive-Build']?.trim();
    return {
      file: path,
      version: version || UNKNOWN,
      versionFrom,
      build: stamp === 'release' || stamp === 'dev' ? stamp : 'unknown',
    };
  });
}

/** "major.minor", or null if `v` isn't a version (`RuntimeCompatibility.line`). */
export function versionLine(v: string): string | null {
  const m = VERSION.exec(v);
  return m ? `${Number(m[1])}.${Number(m[2])}` : null;
}

export type Compatibility =
  | { status: 'compatible'; bridge: string; runtime: string }
  | { status: 'skipped'; bridge: string; runtime: string }
  | { status: 'incompatible'; bridge: string; runtime: string; problem: string; bridgeLine: string | null };

/**
 * The runtime's own rule (`RuntimeCompatibility.check`, #9):
 * same major.minor; `unknown` on either side skips; an unreadable version is incompatible.
 */
export function checkCompatibility(bridgeVersion: string | null | undefined, runtimeVersion: string | null | undefined): Compatibility {
  const b = bridgeVersion?.trim() || UNKNOWN;
  const r = runtimeVersion?.trim() || UNKNOWN;
  if (b === UNKNOWN || r === UNKNOWN) return { status: 'skipped', bridge: b, runtime: r };
  const bl = versionLine(b);
  const rl = versionLine(r);
  if (!bl || !rl) {
    return {
      status: 'incompatible',
      bridge: b,
      runtime: r,
      bridgeLine: bl,
      problem: `can't read version ${!bl ? `'${b}' of the bridge` : `'${r}' of the runtime`} (expected major.minor.patch)`,
    };
  }
  if (bl === rl) return { status: 'compatible', bridge: b, runtime: r };
  return {
    status: 'incompatible',
    bridge: b,
    runtime: r,
    bridgeLine: bl,
    problem: `the project's bridge is ${b} but the installed runtime is ${r}; they must share major.minor (${bl}.x vs ${rl}.x)`,
  };
}

/** Plugin jar entries that mean the jar bundles its own JavaFX (the list `takx-reactive.gradle` refuses). */
const JAVAFX_ENTRY = /^(?:javafx\/|com\/sun\/javafx\/|com\/sun\/(?:glass|prism|webkit|scenario|marlin|pisces|openpisces|media)\/)|(?:^|\/)javafx-[^/]*\.jar$/;

export function javafxEntries(jarPath: string): string[] {
  return withJar(jarPath, (jar) => jar.entries.map((e) => e.name).filter((n) => JAVAFX_ENTRY.test(n)));
}

export function listPluginJars(pluginsDir: string): string[] {
  return readdirSync(pluginsDir)
    .filter((n) => n.endsWith('.jar'))
    .sort()
    .map((n) => join(pluginsDir, n));
}

// ---- The bridge other plugins bundle (#148) ----

/** Every class of the takx-reactive bridge (`dev.atakreactive:takx-bridge`), which app plugins merge into their jar. */
const BRIDGE_PACKAGE = 'dev/atakreactive/takx/bridge/';
const BRIDGE_BUILD_INFO_CLASS = `${BRIDGE_PACKAGE}BridgeBuildInfo.class`;

export interface PluginBridge {
  file: string;
  /** The manifest's `TAKX-Reactive-Version`, else `BridgeBuildInfo.VERSION`, else `unknown`. */
  version: string;
  versionFrom: 'manifest' | 'BridgeBuildInfo' | 'none';
  /** major.minor of `version`, or null when it's `unknown` or unreadable. */
  line: string | null;
}

/**
 * Which takx-reactive bridge a plugin jar bundles, or null if it bundles none. The version comes from the
 * manifest's `TAKX-Reactive-Version` (stamped by the scaffold's `takx-reactive.gradle`), else the `VERSION`
 * constant of the generated `BridgeBuildInfo` (a plugin built outside the scaffold, which merges the bridge's
 * classes), else `unknown`. Throws if the file isn't a readable jar.
 */
export function readPluginBridge(jarPath: string): PluginBridge | null {
  return withJar(jarPath, (jar) => {
    const stamped = readManifest(jar)?.['TAKX-Reactive-Version']?.trim();
    const hasClasses = jar.entries.some((e) => e.name.startsWith(BRIDGE_PACKAGE));
    if (!stamped && !hasClasses) return null;
    let version = stamped || '';
    let versionFrom: PluginBridge['versionFrom'] = version ? 'manifest' : 'none';
    if (!version) {
      const cls = jar.read(BRIDGE_BUILD_INFO_CLASS);
      let v: string | undefined;
      try {
        v = cls ? classStringConstants(cls)['VERSION']?.trim() : undefined;
      } catch {
        v = undefined; // a malformed class: unknown, as BridgeInfo itself would report
      }
      if (v) {
        version = v;
        versionFrom = 'BridgeBuildInfo';
      }
    }
    version ||= UNKNOWN;
    return { file: jarPath, version, versionFrom, line: version === UNKNOWN ? null : versionLine(version) };
  });
}

/** Whether `name` in `plugins/` is a runtime jar, under its TAKX name or its Maven name. */
export function isRuntimeJarName(name: string): boolean {
  return RUNTIME_JAR.test(name) || MAVEN_RUNTIME_JAR.test(name);
}

/**
 * The plugins in `pluginsDir` that bundle the bridge, grouped by the bridge's major.minor (`unknown` for a version
 * that is unknown or unreadable). Runtime jars, jars without the bridge, and files that aren't readable jars are
 * left out. For `preflight` and `install-runtime`: which plugins a given runtime line would leave failing.
 */
export function pluginsByBridgeLine(pluginsDir: string): Map<string, PluginBridge[]> {
  const out = new Map<string, PluginBridge[]>();
  for (const jar of listPluginJars(pluginsDir)) {
    if (isRuntimeJarName(basename(jar))) continue;
    let b: PluginBridge | null;
    try {
      b = readPluginBridge(jar);
    } catch {
      continue; // not a jar; plugins.javafx reports it
    }
    if (!b) continue;
    const key = b.line ?? UNKNOWN;
    out.set(key, [...(out.get(key) ?? []), b]);
  }
  return out;
}

export interface BridgeMismatch {
  plugin: PluginBridge;
  /** checkCompatibility's problem for this plugin's bridge against the runtime. */
  problem: string;
}

/**
 * The plugins in `pluginsDir` whose bridge a runtime of `runtimeVersion` would refuse (`checkCompatibility`: a
 * different major.minor, or an unreadable version). Plugins with an `unknown` bridge are skipped, as the runtime
 * skips them. Sorted by file name.
 */
export function incompatiblePlugins(pluginsDir: string, runtimeVersion: string): { mismatched: BridgeMismatch[]; skipped: PluginBridge[]; compatible: PluginBridge[] } {
  const mismatched: BridgeMismatch[] = [];
  const skipped: PluginBridge[] = [];
  const compatible: PluginBridge[] = [];
  for (const plugins of pluginsByBridgeLine(pluginsDir).values()) {
    for (const p of plugins) {
      const c = checkCompatibility(p.version, runtimeVersion);
      if (c.status === 'compatible') compatible.push(p);
      else if (c.status === 'skipped') skipped.push(p);
      else mismatched.push({ plugin: p, problem: c.problem });
    }
  }
  const byFile = (a: PluginBridge, b: PluginBridge) => (a.file < b.file ? -1 : a.file > b.file ? 1 : 0);
  mismatched.sort((a, b) => byFile(a.plugin, b.plugin));
  skipped.sort(byFile);
  compatible.sort(byFile);
  return { mismatched, skipped, compatible };
}
