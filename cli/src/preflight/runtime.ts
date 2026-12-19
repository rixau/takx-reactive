import { classStringConstants, readManifest, SMALL_ENTRY_MAX, withJar } from './jar';

/**
 * The takx-reactive 0.1/0.2 runtime and bridge, as they appear in `plugins/` (#148, #182). Since 0.3 (#298) the runtime
 * is a library each plugin bundles, relocated, and TAKX holds the JavaFX host instead (host.ts): these helpers find a
 * leftover 0.1/0.2 runtime, the runtime under its Maven name, and the unrelocated 0.1/0.2 bridge a legacy plugin merged.
 */

/** 0.1/0.2 runtime plugin jars in `plugins/`: TAKX resolves `@PluginDependency("plugin.takx-reactive-runtime")` by this prefix. */
export const RUNTIME_JAR = /^plugin\.takx-reactive-runtime-.*\.jar$/;

/**
 * The runtime under its Maven Central file name (`dev.atakreactive:takx-runtime` or `:takx-runtime-dev`), group 1
 * the version. TAKX can't resolve `@PluginDependency("plugin.takx-reactive-runtime")` from this name (#148): it
 * deploys as a separate module nothing depends on. Use {@link isMavenRuntimeName}, which also leaves out the
 * artifacts Central serves beside the runtime (`-sources.jar`, `-javadoc.jar`), which this pattern alone matches.
 */
export const MAVEN_RUNTIME_JAR = /^takx-runtime(?:-dev)?-(\d.*)\.jar$/;

/** Maven classifier artifacts: not the runtime, whatever their prefix. */
const MAVEN_CLASSIFIER_JAR = /-(?:sources|javadoc|tests?|test-sources|test-fixtures|all|shadow)\.jar$/;

/** The runtime's own classes: what a Maven-named jar must contain to be reported as the runtime. */
const RUNTIME_PACKAGE = 'dev/atakreactive/takx/runtime/';

/** Whether `name` is the main or dev runtime jar under its Maven Central name (not a classifier artifact). */
export function isMavenRuntimeName(name: string): boolean {
  return MAVEN_RUNTIME_JAR.test(name) && !MAVEN_CLASSIFIER_JAR.test(name);
}

/** Whether the jar at `path` carries the runtime's classes (central directory only). False if it isn't a readable jar. */
export function hasRuntimeClasses(path: string): boolean {
  try {
    return withJar(path, (jar) => jar.entries.some((e) => e.name.startsWith(RUNTIME_PACKAGE) && e.name.endsWith('.class')));
  } catch {
    return false;
  }
}

/** What a build without a stamped version reports (`RuntimeCompatibility.UNKNOWN`). */
export const UNKNOWN = 'unknown';

/** `RuntimeCompatibility.VERSION`. */
const VERSION = /^(\d+)\.(\d+)(?:\.\d+)?(?:[-+].*)?$/;

/** "major.minor", or null if `v` isn't a version (`RuntimeCompatibility.line`). */
function versionLine(v: string): string | null {
  const m = VERSION.exec(v);
  return m ? `${Number(m[1])}.${Number(m[2])}` : null;
}

/** Plugin jar entries that mean the jar bundles its own JavaFX (the list the takx-reactive Gradle plugin refuses). */
const JAVAFX_ENTRY = /^(?:javafx\/|com\/sun\/javafx\/|com\/sun\/(?:glass|prism|webkit|scenario|marlin|pisces|openpisces|media)\/)|(?:^|\/)javafx-[^/]*\.jar$/;

export function javafxEntries(jarPath: string): string[] {
  return withJar(jarPath, (jar) => jar.entries.map((e) => e.name).filter((n) => JAVAFX_ENTRY.test(n)));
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
 * manifest's `TAKX-Reactive-Version` (stamped by the takx-reactive Gradle plugin, and by 0.1's `takx-reactive.gradle`), else the `VERSION`
 * constant of the generated `BridgeBuildInfo` (a plugin built outside the scaffold, which merges the bridge's
 * classes), else `unknown`. Throws if the file isn't a readable jar.
 */
export function readPluginBridge(jarPath: string): PluginBridge | null {
  return withJar(jarPath, (jar) => {
    // Other people's jars: every entry read is capped (zip bombs), and an entry that can't be read (too large,
    // corrupt) counts as absent, so its version falls through to the next source and, at worst, `unknown`.
    let stamped: string | undefined;
    try {
      stamped = readManifest(jar, { maxBytes: SMALL_ENTRY_MAX })?.['TAKX-Reactive-Version']?.trim();
    } catch {
      stamped = undefined;
    }
    const hasClasses = jar.entries.some((e) => e.name.startsWith(BRIDGE_PACKAGE));
    if (!stamped && !hasClasses) return null;
    let version = stamped || '';
    let versionFrom: PluginBridge['versionFrom'] = version ? 'manifest' : 'none';
    if (!version) {
      let v: string | undefined;
      try {
        const cls = jar.read(BRIDGE_BUILD_INFO_CLASS, { maxBytes: SMALL_ENTRY_MAX });
        v = cls ? classStringConstants(cls)['VERSION']?.trim() : undefined;
      } catch {
        v = undefined; // too large or malformed: unknown, as BridgeInfo itself would report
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
