import { PLUGIN_ID_PATTERN } from '../lib/project';

/**
 * The names a scaffold is made of, derived and validated (docs/decisions/72-init-scaffold.md).
 *
 * - **name**: the display name. It is the panel title and TAKX's app `type` (`@PluginSpecification(type=…)`).
 * - **package**: the Java package of the plugin class. It is TAKX's app `family`.
 * - **id**: the plugin id: the asset server's owner id (`ReactivePanel.builder(id, …)`), the results id of a headless
 *   session, the jar name (`plugin.<id>-<version>.jar`) and `pluginId` in `takx-reactive.json`. Derived from the package.
 */
export interface PluginNames {
  name: string;
  package: string;
  id: string;
  /** The plugin class's simple name, from `name`. */
  className: string;
}

/** The example plugin's own names. A scaffold must never reuse them (TAKX tells apps apart by family/type, the runtime plugins by id). */
export const EXAMPLE_NAMES = {
  family: 'dev.atakreactive.takx.example',
  type: 'takx-reactive Example',
  id: 'takx-reactive-example',
} as const;

/**
 * Ids the runtime refuses as a panel owner (`HostEventRules.RESERVED_IDS`: `HOST_NAMESPACE` and
 * `ConsoleRouter.UNKNOWN_OWNER`); `ReactivePanel.builder` throws for them, so the plugin would never dock. Mirrored
 * here; test/init.test.ts reads the runtime's sources so the two can't drift.
 */
export const RUNTIME_RESERVED_IDS: readonly string[] = ['takx', 'unknown'];

const NAME_PATTERN = /^[A-Za-z][A-Za-z0-9 ._-]{0,63}$/;
const PACKAGE_SEGMENT = /^[a-z_][a-z0-9_]*$/;

/** Java keywords and literals, which can't be package segments. */
const JAVA_RESERVED = new Set(
  (
    'abstract assert boolean break byte case catch char class const continue default do double else enum extends ' +
    'final finally float for goto if implements import instanceof int interface long native new package private ' +
    'protected public return short static strictfp super switch synchronized this throw throws transient try void ' +
    'volatile while true false null _'
  ).split(' '),
);

/**
 * Packages a plugin may not use. `dev.atakreactive` holds the bridge (merged into every plugin jar) and the runtime:
 * a plugin class there would split their packages. `gov.takx`/`gov.tak` are TAKX's own.
 */
const FORBIDDEN_PACKAGE_ROOTS = ['dev.atakreactive', 'gov.takx', 'gov.tak', 'java', 'javax', 'javafx', 'jdk', 'sun'];

/** The problem with a display name, or null when it is valid. */
export function validateName(name: string): string | null {
  if (!NAME_PATTERN.test(name)) {
    return `Invalid name "${name}": use 1-64 characters, starting with a letter: letters, digits, spaces, ".", "_" and "-".`;
  }
  if (name !== name.trim()) return `Invalid name "${name}": no leading or trailing spaces.`;
  if (name.toLowerCase() === EXAMPLE_NAMES.type.toLowerCase()) {
    return `Invalid name "${name}": that is the example plugin's TAKX app type. Pick your own.`;
  }
  return null;
}

export function validatePackage(pkg: string): string | null {
  const segments = pkg.split('.');
  if (segments.length < 2) return `Invalid package "${pkg}": use at least two segments, e.g. com.acme.${pkg || 'map'}.`;
  for (const s of segments) {
    if (!PACKAGE_SEGMENT.test(s)) {
      return `Invalid package "${pkg}": segment "${s}" must be lowercase letters, digits and "_", not starting with a digit.`;
    }
    if (JAVA_RESERVED.has(s)) return `Invalid package "${pkg}": "${s}" is a Java keyword.`;
  }
  const root = FORBIDDEN_PACKAGE_ROOTS.find((r) => pkg === r || pkg.startsWith(`${r}.`));
  if (root) {
    return `Invalid package "${pkg}": ${root} is ${root === 'dev.atakreactive' ? "takx-reactive's own (the bridge and runtime live there)" : 'reserved'}. Use your organisation's package.`;
  }
  if (pkg.length > 200) return `Invalid package "${pkg}": too long.`;
  return null;
}

export function validateId(id: string): string | null {
  if (!PLUGIN_ID_PATTERN.test(id) || !/^[a-z0-9]/.test(id)) {
    return `Invalid plugin id "${id}": use 1-64 of a-z, 0-9, ".", "_" and "-", starting with a letter or digit (the runtime's rule).`;
  }
  if (RUNTIME_RESERVED_IDS.includes(id)) {
    return `Invalid plugin id "${id}": the runtime reserves it (${RUNTIME_RESERVED_IDS.join(', ')}) and refuses to create its panel.`;
  }
  if (id === EXAMPLE_NAMES.id || id.startsWith('takx-reactive')) {
    // TAKX resolves @PluginDependency("plugin.takx-reactive-runtime") by jar-name prefix, so a plugin jar named
    // plugin.takx-reactive…-<v>.jar could be taken for the runtime; the example's id is taken.
    return `Invalid plugin id "${id}": ids starting with "takx-reactive" are takx-reactive's own (runtime and example).`;
  }
  return null;
}

/** "acme-map_tool" → ["acme", "map", "tool"]. */
function words(s: string): string[] {
  return s
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .split(/[^A-Za-z0-9]+/)
    .filter(Boolean);
}

/** A display name from a directory name: "acme-map" → "Acme Map". Falls back to "My Plugin". */
export function defaultName(dirName: string): string {
  const w = words(dirName);
  while (w.length && !/^[A-Za-z]/.test(w[0]!)) w.shift();
  const name = w.map((x) => x[0]!.toUpperCase() + x.slice(1)).join(' ').slice(0, 64).trim();
  return name && validateName(name) === null ? name : 'My Plugin';
}

/** A package from a display name: "Acme Map" → "com.example.acmemap". Only a placeholder: authors should pass their own. */
export function defaultPackage(name: string): string {
  let last = words(name).join('').toLowerCase().replace(/^[^a-z]+/, '');
  if (!last || JAVA_RESERVED.has(last)) last = 'plugin';
  return `com.example.${last}`;
}

/** The plugin id from the package (TAKX's app family), so it is as unique as the family. Long packages keep their tail. */
export function defaultId(pkg: string): string {
  let id = pkg.toLowerCase();
  if (id.length > 64) {
    const segs = id.split('.');
    while (segs.length > 1 && segs.join('.').length > 64) segs.shift();
    id = segs.join('.').slice(0, 64);
  }
  return id;
}

/** "Acme Map" → "AcmeMapPlugin". */
export function classNameFor(name: string): string {
  const base = words(name)
    .map((x) => x[0]!.toUpperCase() + x.slice(1))
    .join('');
  const cls = /^[A-Za-z]/.test(base) ? base : `P${base}`;
  return cls.endsWith('Plugin') ? cls : `${cls}Plugin`;
}

/** Vite's default dev port range starts here; 5173 itself is avoided. */
export const DEV_PORT_BASE = 5180;
export const DEV_PORT_SPAN = 800;

/** A dev port derived from the plugin id (FNV-1a), so two scaffolds rarely share one: 5180-5979. */
export function devPortFor(id: string): number {
  let h = 0x811c9dc5;
  for (const ch of Buffer.from(id, 'utf-8')) {
    h ^= ch;
    h = Math.imul(h, 0x01000193) >>> 0;
  }
  return DEV_PORT_BASE + (h % DEV_PORT_SPAN);
}

/** Every problem with a set of names, empty when they're all valid. */
export function validateNames(n: Pick<PluginNames, 'name' | 'package' | 'id'>): string[] {
  return [validateName(n.name), validatePackage(n.package), validateId(n.id)].filter((x): x is string => x !== null);
}
