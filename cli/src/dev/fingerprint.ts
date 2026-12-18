import { createHash } from 'node:crypto';
import { lstatSync, readdirSync, readFileSync, readlinkSync } from 'node:fs';
import { join } from 'node:path';

/**
 * What decides whether `dev` rebuilds and reinstalls the plugin jar (and so restarts TAKX):
 * a hash over everything that goes into the dev jar, and nothing that doesn't
 * (#76). A web-only change never changes it, since a
 * dev jar has no web bundle: its page comes from Vite.
 *
 * In scope, relative to the project root:
 * - `src/main/**` (Java sources and resources);
 * - the Gradle files: `build.gradle(.kts)`, `settings.gradle(.kts)`, `gradle.properties`,
 *   `gradle/**` (the wrapper), `libs/**` (local jars);
 * - `takx-reactive.gradle`, 0.1's build script, in a project that still has it (the Gradle plugin replaces it, #265);
 * - the plugin id from takx-reactive.json (it names the jar and the generated build info;
 *   `devPort` does not go into the jar, so changing it doesn't rebuild).
 * Each file counts by its path, whether it is executable, and its bytes (CRLF and LF differ:
 * Gradle sees bytes too). Symlinks count by their target path, not followed.
 */

export const FINGERPRINT_VERSION = 1;

export const FINGERPRINT_FILES = [
  'build.gradle',
  'build.gradle.kts',
  'settings.gradle',
  'settings.gradle.kts',
  'gradle.properties',
  'takx-reactive.gradle',
] as const;

export const FINGERPRINT_DIRS = ['src/main', 'gradle', 'libs'] as const;

function walk(root: string, rel: string, out: string[]): void {
  let names: string[];
  try {
    names = readdirSync(join(root, rel));
  } catch {
    return;
  }
  for (const n of names.sort()) {
    const r = `${rel}/${n}`;
    let st;
    try {
      st = lstatSync(join(root, r));
    } catch {
      continue;
    }
    if (st.isDirectory()) walk(root, r, out);
    else out.push(r);
  }
}

/** The files the fingerprint covers, relative and sorted. */
export function fingerprintFiles(root: string): string[] {
  const out: string[] = [];
  for (const f of FINGERPRINT_FILES) {
    try {
      lstatSync(join(root, f));
      out.push(f);
    } catch {
      /* absent */
    }
  }
  for (const d of FINGERPRINT_DIRS) walk(root, d, out);
  return out.sort();
}

/** The dev jar's fingerprint: `v<version>:<sha256 hex>`. */
export function devJarFingerprint(root: string, pluginId: string): string {
  const h = createHash('sha256');
  h.update(`takx-reactive dev jar ${FINGERPRINT_VERSION}\0plugin ${pluginId}\0`);
  for (const rel of fingerprintFiles(root)) {
    const p = join(root, rel);
    let st;
    try {
      st = lstatSync(p);
    } catch {
      continue;
    }
    h.update(`${rel}\0${st.isSymbolicLink() ? 'l' : st.mode & 0o111 ? 'x' : 'f'}\0`);
    if (st.isSymbolicLink()) {
      try {
        h.update(readlinkSync(p));
      } catch {
        /* unreadable link */
      }
    } else if (st.isFile()) {
      h.update(readFileSync(p));
    }
    h.update('\0');
  }
  return `v${FINGERPRINT_VERSION}:${h.digest('hex')}`;
}
