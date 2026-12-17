import { closeSync, fstatSync, openSync, readSync } from 'node:fs';
import { inflateRawSync } from 'node:zlib';

/**
 * A minimal, read-only ZIP/JAR reader: entry names from the central directory, and one
 * entry's bytes (stored or deflated). Enough for `preflight` to read a manifest and list
 * a jar's contents without a dependency or a JDK. No ZIP64: plugin jars are far below
 * 4 GB and 65535 entries. Reads only the parts it needs, so a large runtime jar (which
 * bundles OpenJFX) costs a few reads, not a full load.
 */

export interface JarEntry {
  name: string;
  method: number;
  compressedSize: number;
  size: number;
  localHeaderOffset: number;
}

const EOCD_SIG = 0x06054b50;
const CEN_SIG = 0x02014b50;
const LOC_SIG = 0x04034b50;
/** End-of-central-directory record (22 bytes) plus the longest possible comment. */
const EOCD_SEARCH = 22 + 0xffff;

function readAt(fd: number, offset: number, length: number): Buffer {
  const buf = Buffer.alloc(length);
  let got = 0;
  while (got < length) {
    const n = readSync(fd, buf, got, length - got, offset + got);
    if (n === 0) break;
    got += n;
  }
  if (got < length) throw new Error('unexpected end of file');
  return buf;
}

function entriesOf(fd: number): JarEntry[] {
  const size = fstatSync(fd).size;
  if (size < 22) throw new Error('not a zip file (too short)');
  const tailLen = Math.min(size, EOCD_SEARCH);
  const tail = readAt(fd, size - tailLen, tailLen);
  let eocd = -1;
  for (let i = tail.length - 22; i >= 0; i--) {
    if (tail.readUInt32LE(i) === EOCD_SIG) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) throw new Error('not a zip file (no end of central directory)');
  const count = tail.readUInt16LE(eocd + 10);
  const cenSize = tail.readUInt32LE(eocd + 12);
  const cenOffset = tail.readUInt32LE(eocd + 16);
  if (cenOffset === 0xffffffff || count === 0xffff) throw new Error('ZIP64 archives are not supported');
  if (cenOffset + cenSize > size) throw new Error('corrupt zip (central directory out of range)');
  const cen = readAt(fd, cenOffset, cenSize);
  const out: JarEntry[] = [];
  let p = 0;
  for (let i = 0; i < count; i++) {
    if (p + 46 > cen.length || cen.readUInt32LE(p) !== CEN_SIG) throw new Error('corrupt zip (bad central directory entry)');
    const nameLen = cen.readUInt16LE(p + 28);
    const extraLen = cen.readUInt16LE(p + 30);
    const commentLen = cen.readUInt16LE(p + 32);
    out.push({
      method: cen.readUInt16LE(p + 10),
      compressedSize: cen.readUInt32LE(p + 20),
      size: cen.readUInt32LE(p + 24),
      localHeaderOffset: cen.readUInt32LE(p + 42),
      name: cen.toString('utf-8', p + 46, p + 46 + nameLen),
    });
    p += 46 + nameLen + extraLen + commentLen;
  }
  return out;
}

/**
 * The most a {@link Jar.read} with `maxBytes` lets one entry inflate to. Manifests and the generated build-info
 * classes are a few hundred bytes; a third-party jar in `plugins/` (read by `readPluginBridge`) gets no more.
 */
export const SMALL_ENTRY_MAX = 1024 * 1024;

/** An entry over a read's `maxBytes` (declared, or found while inflating). */
export class EntryTooLargeError extends Error {}

function entryBytes(fd: number, fileSize: number, e: JarEntry, maxBytes: number | undefined): Buffer {
  if (e.method !== 0 && e.method !== 8) throw new Error(`unsupported compression method ${e.method} for ${e.name}`);
  // Declared sizes are checked before anything is allocated: compressed data can't extend past the file.
  if (e.localHeaderOffset + 30 > fileSize) throw new Error(`corrupt zip (local header for ${e.name} out of range)`);
  const loc = readAt(fd, e.localHeaderOffset, 30);
  if (loc.readUInt32LE(0) !== LOC_SIG) throw new Error(`corrupt zip (bad local header for ${e.name})`);
  const dataStart = e.localHeaderOffset + 30 + loc.readUInt16LE(26) + loc.readUInt16LE(28);
  if (dataStart + e.compressedSize > fileSize) throw new Error(`corrupt zip (${e.name}'s data runs past the end of the file)`);
  if (maxBytes !== undefined) {
    const tooLarge = () => new EntryTooLargeError(`${e.name} is larger than ${maxBytes} bytes`);
    if (e.size > maxBytes) throw tooLarge();
    // Stored data is the entry; deflate never shrinks below ~1/1032, but it doesn't grow by more than a few
    // bytes per 16 KiB block either, so compressed data much larger than the cap can't inflate to within it.
    if (e.compressedSize > maxBytes + (maxBytes >>> 7) + 1024) throw tooLarge();
    const raw = readAt(fd, dataStart, e.compressedSize);
    if (e.method === 0) return raw;
    try {
      // Stops inflating at the cap whatever the (attacker-controlled) declared size says.
      return inflateRawSync(raw, { maxOutputLength: maxBytes });
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code === 'ERR_BUFFER_TOO_LARGE' || err instanceof RangeError) throw tooLarge();
      throw err;
    }
  }
  const raw = readAt(fd, dataStart, e.compressedSize);
  return e.method === 0 ? raw : inflateRawSync(raw);
}

/** An open jar. Call `close()` when done (or use {@link withJar}). */
export interface Jar {
  entries: JarEntry[];
  /**
   * An entry's bytes, or null if there's no such entry. With `maxBytes`, an entry that is (or inflates to) more
   * than that throws {@link EntryTooLargeError} without inflating past it: use it for jars that aren't ours.
   */
  read(name: string, opts?: { maxBytes?: number }): Buffer | null;
  close(): void;
}

export function openJar(path: string): Jar {
  const fd = openSync(path, 'r');
  try {
    const entries = entriesOf(fd);
    const fileSize = fstatSync(fd).size;
    const byName = new Map(entries.map((e) => [e.name, e]));
    return {
      entries,
      read(name, opts) {
        const e = byName.get(name);
        return e ? entryBytes(fd, fileSize, e, opts?.maxBytes) : null;
      },
      close: () => closeSync(fd),
    };
  } catch (err) {
    closeSync(fd);
    throw err;
  }
}

export function withJar<T>(path: string, fn: (jar: Jar) => T): T {
  const jar = openJar(path);
  try {
    return fn(jar);
  } finally {
    jar.close();
  }
}

/** The main section of a `META-INF/MANIFEST.MF` (continuation lines joined). Later sections are ignored. */
export function parseManifest(text: string): Record<string, string> {
  const out: Record<string, string> = {};
  let last: string | undefined;
  for (const line of text.split(/\r\n|\r|\n/)) {
    if (line === '') break; // end of the main section
    if (line.startsWith(' ') && last !== undefined) {
      out[last] += line.slice(1);
      continue;
    }
    const i = line.indexOf(':');
    if (i <= 0) continue;
    last = line.slice(0, i).trim();
    out[last] = line.slice(i + 1).trim();
  }
  return out;
}

export function readManifest(jar: Jar, opts?: { maxBytes?: number }): Record<string, string> | null {
  const b = jar.read('META-INF/MANIFEST.MF', opts);
  return b ? parseManifest(b.toString('utf-8')) : null;
}

/**
 * The UTF-8 strings in a class file's constant pool, in order. Used to read the
 * `VERSION` constant of the runtime's generated `RuntimeBuildInfo` when the manifest
 * doesn't carry it.
 */
export function classFileStrings(b: Buffer): string[] {
  if (b.length < 10 || b.readUInt32BE(0) !== 0xcafebabe) throw new Error('not a class file');
  const count = b.readUInt16BE(8);
  const out: string[] = [];
  let p = 10;
  for (let i = 1; i < count; i++) {
    const tag = b[p]!;
    p += 1;
    switch (tag) {
      case 1: {
        const len = b.readUInt16BE(p);
        out.push(b.toString('utf-8', p + 2, p + 2 + len));
        p += 2 + len;
        break;
      }
      case 7: case 8: case 16: case 19: case 20: p += 2; break; // class, string, method type, module, package
      case 15: p += 3; break; // method handle
      case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: p += 4; break;
      case 5: case 6: p += 8; i++; break; // long, double take two slots
      default: throw new Error(`bad constant pool tag ${tag}`);
    }
  }
  return out;
}

/**
 * A class file's `static final String` constants, by field name: each field whose
 * `ConstantValue` attribute points at a string. Reads the fields, not the order of the
 * constant pool, so `BridgeBuildInfo`'s `VERSION` and `TAKX_VERSION` (both version-shaped)
 * can't be mixed up.
 */
export function classStringConstants(b: Buffer): Record<string, string> {
  if (b.length < 10 || b.readUInt32BE(0) !== 0xcafebabe) throw new Error('not a class file');
  const count = b.readUInt16BE(8);
  const utf8: (string | undefined)[] = [];
  const stringRef: (number | undefined)[] = [];
  let p = 10;
  for (let i = 1; i < count; i++) {
    const tag = b[p]!;
    p += 1;
    switch (tag) {
      case 1: {
        const len = b.readUInt16BE(p);
        utf8[i] = b.toString('utf-8', p + 2, p + 2 + len);
        p += 2 + len;
        break;
      }
      case 8: stringRef[i] = b.readUInt16BE(p); p += 2; break;
      case 7: case 16: case 19: case 20: p += 2; break;
      case 15: p += 3; break;
      case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: p += 4; break;
      case 5: case 6: p += 8; i++; break;
      default: throw new Error(`bad constant pool tag ${tag}`);
    }
  }
  p += 6; // access flags, this class, super class
  const interfaces = b.readUInt16BE(p);
  p += 2 + 2 * interfaces;
  const fields = b.readUInt16BE(p);
  p += 2;
  const out: Record<string, string> = {};
  for (let f = 0; f < fields; f++) {
    const name = utf8[b.readUInt16BE(p + 2)];
    const attrs = b.readUInt16BE(p + 6);
    p += 8;
    for (let a = 0; a < attrs; a++) {
      const attrName = utf8[b.readUInt16BE(p)];
      const len = b.readUInt32BE(p + 2);
      if (attrName === 'ConstantValue' && len === 2 && name !== undefined) {
        const ref = stringRef[b.readUInt16BE(p + 6)];
        const s = ref !== undefined ? utf8[ref] : undefined;
        if (s !== undefined) out[name] = s;
      }
      p += 6 + len;
    }
  }
  return out;
}
