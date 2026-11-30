import { readdirSync } from 'node:fs';
import { join } from 'node:path';
import { classFileStrings, readManifest, withJar } from './jar';

/** Runtime plugin jars in `plugins/`: TAKX resolves `@PluginDependency("plugin.takx-reactive-runtime")` by this prefix. */
export const RUNTIME_JAR = /^plugin\.takx-reactive-runtime-.*\.jar$/;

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
  /** The manifest's `TAKX-Reactive-Build` (docs/decisions/7-release-build.md). */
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
 * The runtime's own rule (`RuntimeCompatibility.check`, docs/decisions/9-runtime-compatibility-rule.md):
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
