import { spawnSync } from 'node:child_process';
import { accessSync, constants, realpathSync, statSync } from 'node:fs';
import { delimiter, dirname, join } from 'node:path';

/** Minimum JDK for Gradle and `--release 17` (docs/decisions/5-*). */
export const MIN_JAVA = 17;
/** The newest Java the scaffold's Gradle (8.14.x) runs on. */
export const MAX_GRADLE_JAVA = 24;
/** Minimum Node (`.nvmrc`, docs/decisions/5-node-toolchain.md). */
export const MIN_NODE = 22;

function isExecutable(p: string): boolean {
  try {
    if (!statSync(p).isFile()) return false;
    if (process.platform !== 'win32') accessSync(p, constants.X_OK);
    return true;
  } catch {
    return false;
  }
}

function exeNames(name: string, platform: NodeJS.Platform): string[] {
  return platform === 'win32' ? [`${name}.exe`, `${name}.cmd`, name] : [name];
}

/** The first `name` on `env.PATH`, like `which`. */
export function which(name: string, env: NodeJS.ProcessEnv, platform: NodeJS.Platform = process.platform): string | null {
  const path = env.PATH ?? env.Path ?? '';
  for (const dir of path.split(delimiter)) {
    if (!dir) continue;
    for (const n of exeNames(name, platform)) {
      const p = join(dir, n);
      if (isExecutable(p)) return p;
    }
  }
  return null;
}

function inDir(dir: string, name: string, platform: NodeJS.Platform): string | null {
  for (const n of exeNames(name, platform)) {
    const p = join(dir, n);
    if (isExecutable(p)) return p;
  }
  return null;
}

/** Java's feature version from `java -version` output: `"17.0.2"` → 17, `"1.8.0_292"` → 8. */
export function parseJavaVersion(text: string): number | null {
  const m = /version "(\d+)(?:\.(\d+))?[^"]*"/.exec(text);
  if (!m) return null;
  const first = Number(m[1]);
  return first === 1 && m[2] !== undefined ? Number(m[2]) : first;
}

export interface JavaProbe {
  /** Where Gradle would get Java from. */
  source: 'JAVA_HOME' | 'PATH';
  java: string | null;
  javac: string | null;
  major: number | null;
  /** First line of `java -version`, for the report. */
  versionLine: string | null;
  error?: string;
}

/**
 * Find the Java Gradle would use (`JAVA_HOME`, else `java` on PATH, as `gradlew` does)
 * and require `javac` in that same JDK: next to the real `java` after following
 * symlinks (`/usr/bin/java` is usually a link into the JDK), never from elsewhere.
 */
export function probeJava(env: NodeJS.ProcessEnv, platform: NodeJS.Platform = process.platform): JavaProbe {
  const home = env.JAVA_HOME?.trim();
  let java: string | null;
  let source: JavaProbe['source'];
  if (home) {
    source = 'JAVA_HOME';
    java = inDir(join(home, 'bin'), 'java', platform);
  } else {
    source = 'PATH';
    java = which('java', env, platform);
  }
  if (!java) return { source, java: null, javac: null, major: null, versionLine: null };
  let binDir = dirname(java);
  try {
    binDir = dirname(realpathSync(java));
  } catch {
    /* keep the link's dir */
  }
  // Only the javac of the JDK that java belongs to counts: gradlew runs on this java, and a
  // javac elsewhere on PATH (Debian alternatives: java -> JRE 21, javac -> JDK 17) is not its compiler.
  const javac = inDir(binDir, 'javac', platform);
  const r = spawnSync(java, ['-version'], { encoding: 'utf-8', env, timeout: 15_000 });
  const out = `${r.stderr ?? ''}${r.stdout ?? ''}`;
  if (r.error || r.status !== 0) {
    return { source, java, javac, major: null, versionLine: null, error: r.error?.message ?? `exit ${r.status}: ${out.trim().split('\n')[0] ?? ''}` };
  }
  return { source, java, javac, major: parseJavaVersion(out), versionLine: out.trim().split(/\r?\n/)[0] ?? null };
}

export interface NodeProbe {
  node: string | null;
  version: string | null;
  major: number | null;
  error?: string;
}

/** `node` on PATH: what Gradle's web build and `dev`'s Vite run with. */
export function probeNode(env: NodeJS.ProcessEnv, platform: NodeJS.Platform = process.platform): NodeProbe {
  const node = which('node', env, platform);
  if (!node) return { node: null, version: null, major: null };
  const r = spawnSync(node, ['--version'], { encoding: 'utf-8', env, timeout: 15_000 });
  if (r.error || r.status !== 0) return { node, version: null, major: null, error: r.error?.message ?? `exit ${r.status}` };
  const version = (r.stdout ?? '').trim();
  const m = /^v?(\d+)\./.exec(version);
  return { node, version, major: m ? Number(m[1]) : null };
}
