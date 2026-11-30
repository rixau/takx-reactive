/**
 * Builds jars for preflight tests: a runtime plugin jar with the manifest the real build
 * stamps (runtime/build.gradle: `Implementation-Version`, `TAKX-Reactive-Build`), and
 * plain plugin jars with chosen entries. Written in the test, never copied from /opt/TAKX.
 */
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { deflateRawSync } from 'node:zlib';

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

/** A zip with `entries` (name → content), deflated unless `store` is set. */
export function zipBytes(entries: Record<string, string | Buffer>, opts: { store?: boolean } = {}): Buffer {
  const locals: Buffer[] = [];
  const cens: Buffer[] = [];
  let offset = 0;
  for (const [name, content] of Object.entries(entries)) {
    const data = Buffer.isBuffer(content) ? content : Buffer.from(content, 'utf-8');
    const method = opts.store || name.endsWith('/') ? 0 : 8;
    const comp = method === 8 ? deflateRawSync(data) : data;
    const nameBuf = Buffer.from(name, 'utf-8');
    const crc = crc32(data);
    const loc = Buffer.alloc(30);
    loc.writeUInt32LE(0x04034b50, 0);
    loc.writeUInt16LE(20, 4);
    loc.writeUInt16LE(0x0800, 6);
    loc.writeUInt16LE(method, 8);
    loc.writeUInt32LE(crc, 14);
    loc.writeUInt32LE(comp.length, 18);
    loc.writeUInt32LE(data.length, 22);
    loc.writeUInt16LE(nameBuf.length, 26);
    const cen = Buffer.alloc(46);
    cen.writeUInt32LE(0x02014b50, 0);
    cen.writeUInt16LE(20, 4);
    cen.writeUInt16LE(20, 6);
    cen.writeUInt16LE(0x0800, 8);
    cen.writeUInt16LE(method, 10);
    cen.writeUInt32LE(crc, 16);
    cen.writeUInt32LE(comp.length, 20);
    cen.writeUInt32LE(data.length, 24);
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
