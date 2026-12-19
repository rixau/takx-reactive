/**
 * Builds jars for preflight tests: a runtime plugin jar with the manifest the real build
 * stamps (runtime/build.gradle: `Implementation-Version`, `TAKX-Reactive-Build`), and
 * plain plugin jars with chosen entries. Written in the test, never copied from /opt/TAKX.
 */
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { constants as zc, deflateRawSync } from 'node:zlib';

const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c >>> 0;
  }
  return t;
})();

function crc32(b: Buffer): number {
  let c = 0xffffffff;
  for (const x of b) c = CRC_TABLE[(c ^ x) & 0xff]! ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

/** An entry already deflated, with the sizes the zip should declare (which a zip bomb lies about). */
export interface PreDeflated {
  deflated: Buffer;
  /** Declared uncompressed size. */
  size: number;
}

/** A zip with `entries` (name → content), deflated unless `store` is set. */
export function zipBytes(entries: Record<string, string | Buffer | PreDeflated>, opts: { store?: boolean } = {}): Buffer {
  const locals: Buffer[] = [];
  const cens: Buffer[] = [];
  let offset = 0;
  for (const [name, content] of Object.entries(entries)) {
    const pre = typeof content === 'object' && !Buffer.isBuffer(content) ? content : null;
    const data = pre ? Buffer.alloc(0) : Buffer.isBuffer(content) ? content : Buffer.from(content as string, 'utf-8');
    const method = pre ? 8 : opts.store || name.endsWith('/') ? 0 : 8;
    const comp = pre ? pre.deflated : method === 8 ? deflateRawSync(data) : data;
    const nameBuf = Buffer.from(name, 'utf-8');
    const crc = pre ? 0 : crc32(data);
    const loc = Buffer.alloc(30);
    loc.writeUInt32LE(0x04034b50, 0);
    loc.writeUInt16LE(20, 4);
    loc.writeUInt16LE(0x0800, 6);
    loc.writeUInt16LE(method, 8);
    loc.writeUInt32LE(crc, 14);
    loc.writeUInt32LE(comp.length, 18);
    loc.writeUInt32LE(pre ? pre.size : data.length, 22);
    loc.writeUInt16LE(nameBuf.length, 26);
    const cen = Buffer.alloc(46);
    cen.writeUInt32LE(0x02014b50, 0);
    cen.writeUInt16LE(20, 4);
    cen.writeUInt16LE(20, 6);
    cen.writeUInt16LE(0x0800, 8);
    cen.writeUInt16LE(method, 10);
    cen.writeUInt32LE(crc, 16);
    cen.writeUInt32LE(comp.length, 20);
    cen.writeUInt32LE(pre ? pre.size : data.length, 24);
    cen.writeUInt16LE(nameBuf.length, 28);
    cen.writeUInt32LE(offset, 42);
    locals.push(loc, nameBuf, comp);
    cens.push(cen, nameBuf);
    offset += 30 + nameBuf.length + comp.length;
  }
  const cenBuf = Buffer.concat(cens);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  const count = Object.keys(entries).length;
  eocd.writeUInt16LE(count, 8);
  eocd.writeUInt16LE(count, 10);
  eocd.writeUInt32LE(cenBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, cenBuf, eocd]);
}

/**
 * A class file whose constant pool holds `strings` as UTF-8 entries, like the runtime's
 * generated `RuntimeBuildInfo` (`VERSION = "<v>"`). Only the constant pool is real.
 */
export function classWithStrings(strings: string[]): Buffer {
  const parts: Buffer[] = [];
  const head = Buffer.alloc(10);
  head.writeUInt32BE(0xcafebabe, 0);
  head.writeUInt16BE(61, 6); // Java 17
  // Mix in other tags the reader must skip: a Long (two slots) and a String ref.
  const pool: Buffer[] = [];
  let slots = 0;
  const long = Buffer.alloc(9);
  long[0] = 5;
  pool.push(long);
  slots += 2;
  for (const s of ['RuntimeBuildInfo', 'VERSION', 'Ljava/lang/String;', 'ConstantValue', ...strings]) {
    const b = Buffer.from(s, 'utf-8');
    const e = Buffer.alloc(3);
    e[0] = 1;
    e.writeUInt16BE(b.length, 1);
    pool.push(e, b);
    slots += 1;
  }
  const str = Buffer.alloc(3);
  str[0] = 8;
  str.writeUInt16BE(3, 1);
  pool.push(str);
  slots += 1;
  head.writeUInt16BE(slots + 1, 8);
  parts.push(head, ...pool, Buffer.alloc(8));
  return Buffer.concat(parts);
}

export interface RuntimeJarOptions {
  /** `Implementation-Version`; `null` leaves it out. Default 0.1.0. */
  version?: string | null;
  /** `TAKX-Reactive-Build`; `null` leaves it out. Default release. */
  build?: 'release' | 'dev' | string | null;
  /** Version in a `RuntimeBuildInfo.class` (the fallback when the manifest has none). */
  buildInfoVersion?: string;
  /** Bundle OpenJFX under lib/ like the real runtime (default true). */
  bundleJavafx?: boolean;
}

export function runtimeJarBytes(opts: RuntimeJarOptions = {}): Buffer {
  const version = opts.version === undefined ? '0.1.0' : opts.version;
  const build = opts.build === undefined ? 'release' : opts.build;
  const mf = ['Manifest-Version: 1.0', 'Implementation-Title: takx-reactive runtime'];
  if (version !== null) mf.push(`Implementation-Version: ${version}`);
  if (build !== null) mf.push(`TAKX-Reactive-Build: ${build}`);
  const entries: Record<string, string | Buffer> = {
    'META-INF/': '',
    'META-INF/MANIFEST.MF': `${mf.join('\r\n')}\r\n\r\n`,
    'dev/atakreactive/takx/runtime/ReactiveRuntime.class': 'x',
  };
  if (opts.buildInfoVersion !== undefined) {
    entries['dev/atakreactive/takx/runtime/RuntimeBuildInfo.class'] = classWithStrings([opts.buildInfoVersion, 'RuntimeBuildInfo.java']);
  }
  if (opts.bundleJavafx !== false) entries['lib/javafx-web-21.0.5-linux.jar'] = 'jar';
  return zipBytes(entries);
}

/** Write a runtime jar into `dir` as `name` (default `plugin.takx-reactive-runtime-<version>.jar`). Returns its path. */
export function writeRuntimeJar(dir: string, opts: RuntimeJarOptions & { name?: string } = {}): string {
  const p = join(dir, opts.name ?? `plugin.takx-reactive-runtime-${opts.version ?? '0.1.0'}.jar`);
  writeFileSync(p, runtimeJarBytes(opts));
  return p;
}

/** Write a plain plugin jar with `entries` into `dir`. */
export function writePluginJar(dir: string, name: string, entries: string[] = ['com/acme/Plugin.class']): string {
  const p = join(dir, name);
  writeFileSync(p, zipBytes(Object.fromEntries([['META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\r\n\r\n'], ...entries.map((e) => [e, 'x'])])));
  return p;
}

/**
 * `BridgeBuildInfo.class` as javac 21 (`--release 17`) compiles lib/build.gradle's generated source with
 * `VERSION = "0.2.0"` and `TAKX_VERSION = "5.8.0"`: real compiler output, to check the reader against.
 */
export const JAVAC_BRIDGE_BUILD_INFO_0_2_0 = Buffer.from(
  'yv66vgAAAD0AFQoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWBwAIAQAsZGV2L2F0YWtyZWFjdGl2ZS90YWt4L2JyaWRnZS9CcmlkZ2VCdWlsZEluZm8BAAdWRVJTSU9OAQASTGphdmEvbGFuZy9TdHJpbmc7AQANQ29uc3RhbnRWYWx1ZQgADQEABTAuMi4wAQAMVEFLWF9WRVJTSU9OCAAQAQAFNS44LjABAARDb2RlAQAPTGluZU51bWJlclRhYmxlAQAKU291cmNlRmlsZQEAFEJyaWRnZUJ1aWxkSW5mby5qYXZhADAABwACAAAAAgAYAAkACgABAAsAAAACAAwAGAAOAAoAAQALAAAAAgAPAAEAAgAFAAYAAQARAAAAIQABAAEAAAAFKrcAAbEAAAABABIAAAAKAAIAAAAKAAQACwABABMAAAACABQ=',
  'base64',
);

/**
 * A class file with `static final String` fields (name → value) carrying `ConstantValue` attributes, like the
 * generated `BridgeBuildInfo`. The constant pool lists the values in `poolOrder` (default: the fields' order),
 * so a test can put `TAKX_VERSION`'s value first and prove the reader goes by field, not by pool position.
 */
export function classWithConstants(fields: Record<string, string>, opts: { poolOrder?: string[] } = {}): Buffer {
  const pool: Buffer[] = [];
  let next = 1;
  const utf8 = (s: string) => {
    const b = Buffer.from(s, 'utf-8');
    const e = Buffer.alloc(3);
    e[0] = 1;
    e.writeUInt16BE(b.length, 1);
    pool.push(e, b);
    return next++;
  };
  const ref = (tag: number, idx: number) => {
    const e = Buffer.alloc(3);
    e[0] = tag;
    e.writeUInt16BE(idx, 1);
    pool.push(e);
    return next++;
  };
  // A Long first: two slots, which the reader must count.
  const long = Buffer.alloc(9);
  long[0] = 5;
  pool.push(long);
  next += 2;
  const thisClass = ref(7, utf8('dev/atakreactive/takx/bridge/BridgeBuildInfo'));
  const superClass = ref(7, utf8('java/lang/Object'));
  const desc = utf8('Ljava/lang/String;');
  const cv = utf8('ConstantValue');
  const valueRef: Record<string, number> = {};
  for (const name of opts.poolOrder ?? Object.keys(fields)) valueRef[name] = ref(8, utf8(fields[name]!));
  const nameIdx: Record<string, number> = {};
  for (const name of Object.keys(fields)) nameIdx[name] = utf8(name);
  const head = Buffer.alloc(10);
  head.writeUInt32BE(0xcafebabe, 0);
  head.writeUInt16BE(61, 6);
  head.writeUInt16BE(next, 8);
  const mid = Buffer.alloc(10);
  mid.writeUInt16BE(0x0030, 0); // final super
  mid.writeUInt16BE(thisClass, 2);
  mid.writeUInt16BE(superClass, 4);
  mid.writeUInt16BE(0, 6); // interfaces
  mid.writeUInt16BE(Object.keys(fields).length, 8);
  const fieldBufs = Object.keys(fields).map((name) => {
    const f = Buffer.alloc(16);
    f.writeUInt16BE(0x0018, 0); // static final
    f.writeUInt16BE(nameIdx[name]!, 2);
    f.writeUInt16BE(desc, 4);
    f.writeUInt16BE(1, 6);
    f.writeUInt16BE(cv, 8);
    f.writeUInt32BE(2, 10);
    f.writeUInt16BE(valueRef[name]!, 14);
    return f;
  });
  return Buffer.concat([head, ...pool, mid, ...fieldBufs, Buffer.alloc(4)]); // no methods, no attributes
}

export interface BridgePluginJarOptions {
  /** `TAKX-Reactive-Version` in the manifest, as the scaffold's takx-reactive.gradle stamps it. */
  manifestVersion?: string;
  /** `BridgeBuildInfo.class`: a version string (built with {@link classWithConstants}), or the class bytes. */
  buildInfo?: string | Buffer;
  /** Merge the bridge's classes (default true). */
  bridgeClasses?: boolean;
}

/**
 * An app plugin jar that bundles the bridge: scaffold-style (`manifestVersion`, bridge classes merged) or built
 * outside the scaffold (no manifest stamp, `BridgeBuildInfo.class` merged with the bridge).
 */
export function writeBridgePluginJar(dir: string, name: string, opts: BridgePluginJarOptions = {}): string {
  const mf = ['Manifest-Version: 1.0', `Implementation-Title: ${name}`];
  if (opts.manifestVersion !== undefined) mf.push(`TAKX-Reactive-Version: ${opts.manifestVersion}`);
  const entries: Record<string, string | Buffer> = {
    'META-INF/MANIFEST.MF': `${mf.join('\r\n')}\r\n\r\n`,
    'com/acme/Plugin.class': 'x',
  };
  if (opts.bridgeClasses !== false) {
    entries['dev/atakreactive/takx/bridge/TakxBridge.class'] = 'x';
    entries['dev/atakreactive/takx/bridge/BridgeInfo.class'] = 'x';
  }
  if (opts.buildInfo !== undefined) {
    entries['dev/atakreactive/takx/bridge/BridgeBuildInfo.class'] = Buffer.isBuffer(opts.buildInfo)
      ? opts.buildInfo
      : classWithConstants({ VERSION: opts.buildInfo, TAKX_VERSION: '5.8.0' }, { poolOrder: ['TAKX_VERSION', 'VERSION'] });
  }
  const p = join(dir, name);
  writeFileSync(p, zipBytes(entries));
  return p;
}

/**
 * A raw deflate stream that inflates to `mib` MiB of spaces, built without ever holding that much: one MiB
 * sync-flushed (a non-final block, so copies concatenate into one valid stream) repeated, then an empty final
 * block. 512 MiB is about half a megabyte compressed.
 */
export function deflateBomb(mib: number): Buffer {
  const chunk = deflateRawSync(Buffer.alloc(1024 * 1024, 0x20), { finishFlush: zc.Z_SYNC_FLUSH });
  return Buffer.concat([...Array.from({ length: mib }, () => chunk), deflateRawSync(Buffer.alloc(0))]);
}

// ---- The 0.3 split model (#298, #307) ----

export interface HostJarOptions {
  /** `TAKX-Reactive-JavaFX-Host-Version` (and `Implementation-Version`); `null` leaves both out. Default 1.0.0. */
  version?: string | null;
  /** `TAKX-Reactive-JavaFX-Api-Level`; `null` leaves it out. Default 2. */
  apiLevel?: number | string | null;
  /** `TAKX-Reactive-OpenJFX-Version`. Default 21.0.5. */
  openjfx?: string;
  /** Put the host's classes in (default true). */
  classes?: boolean;
}

/** A JavaFX host jar with the manifest javafx-host/build.gradle stamps, and OpenJFX under lib/ like the real one. */
export function hostJarBytes(opts: HostJarOptions = {}): Buffer {
  const version = opts.version === undefined ? '1.0.0' : opts.version;
  const level = opts.apiLevel === undefined ? 2 : opts.apiLevel;
  const mf = ['Manifest-Version: 1.0', 'Implementation-Title: takx-reactive JavaFX host'];
  if (version !== null) mf.push(`Implementation-Version: ${version}`, `TAKX-Reactive-JavaFX-Host-Version: ${version}`);
  if (level !== null) mf.push(`TAKX-Reactive-JavaFX-Api-Level: ${level}`);
  mf.push(`TAKX-Reactive-OpenJFX-Version: ${opts.openjfx ?? '21.0.5'}`);
  const entries: Record<string, string | Buffer> = {
    'META-INF/': '',
    'META-INF/MANIFEST.MF': `${mf.join('\r\n')}\r\n\r\n`,
    'lib/javafx-web-21.0.5-linux.jar': 'jar',
  };
  if (opts.classes !== false) entries['dev/atakreactive/takx/javafx/TakxJavaFx.class'] = 'x';
  return zipBytes(entries);
}

/** Write a host jar into `dir` as `name` (default `plugin.takx-reactive-javafx-<version>.jar`). Returns its path. */
export function writeHostJar(dir: string, opts: HostJarOptions & { name?: string } = {}): string {
  const p = join(dir, opts.name ?? `plugin.takx-reactive-javafx-${opts.version ?? '1.0.0'}.jar`);
  writeFileSync(p, hostJarBytes(opts));
  return p;
}

/** A plugin class with `@PluginDependency(<dependency>)` in its constant pool, as javac writes the annotation. */
export function pluginClassDependingOn(dependency: string): Buffer {
  return classWithStrings(['Lgov/takx/api/plugin/annotations/AppPlugin;', 'Lgov/takx/api/plugin/annotations/PluginDependency;', 'value', dependency]);
}

export interface BundledPluginJarOptions {
  /** `TAKX-Reactive-Runtime-Build`. Default release. */
  runtimeBuild?: 'release' | 'dev' | null;
  /** `TAKX-Reactive-JavaFX-Api`; `null` leaves it out. Default 1. */
  javafxApi?: number | null;
  /** `TAKX-Reactive-Version`. Default 0.3.0. */
  version?: string;
  /** The relocated test hook's classes (a dev jar has them). Default: when runtimeBuild is dev. */
  testHook?: boolean;
  /** Leave the `TAKX-Reactive-Model: bundled` stamp out (a jar built outside the Gradle plugin). */
  unstamped?: boolean;
}

/** A plugin as the takx-reactive Gradle plugin 0.3 builds it: runtime relocated under takxr.<id>, manifest stamped (#303). */
export function writeBundledPluginJar(dir: string, name: string, opts: BundledPluginJarOptions = {}): string {
  const build = opts.runtimeBuild === undefined ? 'release' : opts.runtimeBuild;
  const api = opts.javafxApi === undefined ? 1 : opts.javafxApi;
  const pkg = 'takxr.com_acme_map';
  const mf = ['Manifest-Version: 1.0', `Implementation-Title: ${name}`, `TAKX-Reactive-Version: ${opts.version ?? '0.3.0'}`];
  if (!opts.unstamped) {
    mf.push('TAKX-Reactive-Model: bundled', `TAKX-Reactive-Package: ${pkg}`);
    if (build !== null) mf.push(`TAKX-Reactive-Runtime-Build: ${build}`);
    if (api !== null) mf.push(`TAKX-Reactive-JavaFX-Api: ${api}`);
  }
  const entries: Record<string, string | Buffer> = {
    'META-INF/MANIFEST.MF': `${mf.join('\r\n')}\r\n\r\n`,
    'com/acme/Plugin.class': pluginClassDependingOn('plugin.takx-reactive-javafx'),
    'takxr/com_acme_map/runtime/ReactivePanel.class': 'x',
    'takxr/com_acme_map/bridge/TakxBridge.class': 'x',
  };
  if (opts.testHook ?? build === 'dev') entries['takxr/com_acme_map/runtime/PanelTestHook.class'] = 'x';
  const p = join(dir, name);
  writeFileSync(p, zipBytes(entries));
  return p;
}

/**
 * A 0.1/0.2 plugin: its class depends on `plugin.takx-reactive-runtime`; with `bridge`, it also merges the unrelocated
 * bridge and has the scaffold's `TAKX-Reactive-Version` stamp.
 */
export function writeLegacyPluginJar(dir: string, name: string, opts: { bridge?: string; dependency?: boolean } = {}): string {
  const mf = ['Manifest-Version: 1.0', `Implementation-Title: ${name}`];
  if (opts.bridge) mf.push(`TAKX-Reactive-Version: ${opts.bridge}`);
  const entries: Record<string, string | Buffer> = {
    'META-INF/MANIFEST.MF': `${mf.join('\r\n')}\r\n\r\n`,
    'com/acme/Plugin.class': opts.dependency === false ? classWithStrings(['Lgov/takx/api/plugin/annotations/AppPlugin;']) : pluginClassDependingOn('plugin.takx-reactive-runtime'),
  };
  if (opts.bridge) entries['dev/atakreactive/takx/bridge/TakxBridge.class'] = 'x';
  const p = join(dir, name);
  writeFileSync(p, zipBytes(entries));
  return p;
}
