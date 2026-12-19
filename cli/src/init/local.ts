import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { CliError } from '../lib/errors';
import { exec } from '../lib/exec';

/** `init --local <checkout>` can also come from this variable. */
export const LOCAL_CHECKOUT_ENV = 'TAKX_REACTIVE_LOCAL';

/** Where a local-mode scaffold keeps the SDK tarball, relative to web/. */
export const VENDOR_DIR = 'vendor';

export interface LocalCheckout {
  root: string;
  /** The checkout's version.txt: the bridge, runtime and SDK it builds. */
  version: string;
}

/**
 * A takx-reactive checkout to build against before anything is published (#71):
 * jars from ~/.m2 (`./gradlew publishToMavenLocal` there) and the SDK as an `npm pack` tarball.
 */
export function readLocalCheckout(root: string): LocalCheckout {
  const versionFile = join(root, 'version.txt');
  const sdkPackage = join(root, 'sdk', 'package.json');
  let sdkName: unknown;
  try {
    sdkName = JSON.parse(readFileSync(sdkPackage, 'utf-8')).name;
  } catch {
    sdkName = undefined;
  }
  if (!existsSync(versionFile) || sdkName !== '@takx-reactive/sdk') {
    throw new CliError(
      `${root} is not a takx-reactive checkout (no version.txt, or sdk/package.json isn't @takx-reactive/sdk).`,
      1,
      `--local (or ${LOCAL_CHECKOUT_ENV}) takes the root of a takx-reactive clone.`,
    );
  }
  return { root, version: readFileSync(versionFile, 'utf-8').trim() };
}

/** A local Maven repository to build against, as Gradle's `mavenLocal()` would find it. */
export interface MavenRepo {
  /** Absolute path of the repository (the folder holding `dev/atakreactive/...`). */
  path: string;
  /** Where it came from, for messages: `~/.m2`, `$MAVEN_REPO_LOCAL`, `-Dmaven.repo.local in $GRADLE_OPTS`, ... */
  source: string;
  /**
   * True when only this process knows the path (an environment variable): a later `./gradlew` run, or the CLI's own,
   * may not see it, so a `--local` scaffold records it in its gradle.properties (`systemProp.maven.repo.local`).
   */
  transient: boolean;
  /** Why `$MAVEN_REPO_LOCAL` is set but not this repository (a source Gradle ranks higher names another), if so. */
  overridden?: string;
}

/** The variable scripts in this repo (and the loop) use for a scratch Maven repository; Gradle itself ignores it. */
export const MAVEN_REPO_LOCAL_ENV = 'MAVEN_REPO_LOCAL';

// -Dmaven.repo.local=<path> as a shell would split it: the whole argument quoted, the value quoted, or neither.
const REPO_PROPERTY = /(?:^|\s)(?:"-Dmaven\.repo\.local=([^"]*)"|'-Dmaven\.repo\.local=([^']*)'|-Dmaven\.repo\.local=(?:"([^"]*)"|'([^']*)'|(\S+)))/;

/**
 * The local Maven repository a `--local` build reads (#308), in Gradle's own precedence for the system property
 * `maven.repo.local`: `-Dmaven.repo.local=` in `$GRADLE_OPTS` or `$JAVA_OPTS` (the command line); then
 * `systemProp.maven.repo.local` in `$GRADLE_USER_HOME/gradle.properties` (default `~/.gradle`); then the project's own
 * gradle.properties, which is where `$MAVEN_REPO_LOCAL` goes (Gradle ignores the variable itself, so init records it,
 * {@link mavenRepoProperties}); else `~/.m2/repository`. A `$MAVEN_REPO_LOCAL` that a higher source overrides is
 * reported in `overridden`, since Gradle won't read it. (Maven's `settings.xml` `<localRepository>` is not read.)
 * A relative path is taken from `cwd`; of repeated keys in a properties file the last counts, as in Java.
 */
export function localMavenRepo(env: NodeJS.ProcessEnv, cwd: string): MavenRepo {
  const home = env.HOME || homedir();
  const m2 = resolve(home, '.m2', 'repository');
  // Named in the environment: written into the scaffold, unless it is the default Gradle finds anyway.
  const named = (p: string, source: string): MavenRepo => {
    const path = resolve(cwd, p);
    return { path, source, transient: path !== m2 };
  };
  const found = ((): MavenRepo | null => {
    for (const v of ['GRADLE_OPTS', 'JAVA_OPTS']) {
      const m = REPO_PROPERTY.exec(env[v] ?? '');
      const p = m && (m[1] ?? m[2] ?? m[3] ?? m[4] ?? m[5]);
      if (p) return named(p, `-Dmaven.repo.local in $${v}`);
    }
    const gradleHome = env.GRADLE_USER_HOME?.trim() ? resolve(cwd, env.GRADLE_USER_HOME.trim()) : join(home, '.gradle');
    const props = join(gradleHome, 'gradle.properties');
    let text = '';
    try {
      text = existsSync(props) ? readFileSync(props, 'utf-8') : '';
    } catch {
      // unreadable: Gradle would fail on it too
    }
    const all = [...text.matchAll(/^\s*systemProp\.maven\.repo\.local\s*[=:\s]\s*(.*?)\s*$/gm)];
    const last = all.at(-1)?.[1];
    if (last) return { path: resolve(gradleHome, last.replaceAll('\\\\', '\\')), source: `systemProp.maven.repo.local in ${props}`, transient: false };
    return null;
  })();
  const fromEnv = env[MAVEN_REPO_LOCAL_ENV]?.trim();
  if (found) {
    if (fromEnv && resolve(cwd, fromEnv) !== found.path) {
      found.overridden = `$${MAVEN_REPO_LOCAL_ENV} (${resolve(cwd, fromEnv)}) is not what Gradle reads: ${found.source} takes precedence`;
    }
    return found;
  }
  if (fromEnv) return named(fromEnv, `$${MAVEN_REPO_LOCAL_ENV}`);
  return { path: m2, source: '~/.m2', transient: false };
}

/** The gradle.properties lines that point a `--local` scaffold's builds at `repo` (none for one Gradle finds itself). */
export function mavenRepoProperties(repo: MavenRepo): string {
  if (!repo.transient) return '';
  // A properties value: backslashes escaped (a Windows path), so Gradle reads the path back as written.
  return (
    `\n# Local mode: the Maven repository init --local found (${repo.source}), for every build of this project, the\n` +
    '# takx-reactive CLI\'s included. Machine-specific: remove it with takxReactive.mavenLocal once the version is on\n' +
    '# Maven Central.\n' +
    `systemProp.maven.repo.local=${repo.path.replaceAll('\\', '\\\\')}\n`
  );
}

/**
 * The artifacts a local build needs: the bridge and the runtime (release and dev) the Gradle plugin bundles, and the
 * plugin itself (#265, #303).
 */
export const LOCAL_ARTIFACTS = ['takx-bridge', 'takx-runtime', 'takx-runtime-dev', 'takx-gradle-plugin'] as const;

/** Problems a local build will hit with the repository as it is now (warnings: the author can publish after init). */
export function mavenLocalProblems(version: string, repo: MavenRepo): string[] {
  const root = join(repo.path, 'dev', 'atakreactive');
  const where = repo.source === '~/.m2' ? '~/.m2' : `${repo.path} (${repo.source})`;
  return LOCAL_ARTIFACTS.filter((a) => !existsSync(join(root, a, version, `${a}-${version}.pom`))).map(
    (a) => `dev.atakreactive:${a}:${version} is not in ${where}`,
  );
}

/** The SDK tarball's file name for a version, as `npm pack` names it. */
export function sdkTarballName(version: string): string {
  return `takx-reactive-sdk-${version}.tgz`;
}

/** `npm pack` the checkout's SDK (its prepack builds dist/) and return the tarball. */
export async function packSdk(checkout: LocalCheckout, env: NodeJS.ProcessEnv): Promise<Buffer> {
  const sdkDir = join(checkout.root, 'sdk');
  const tmp = mkdtempSync(join(tmpdir(), 'takx-reactive-sdk-pack-'));
  try {
    // npm is npm.cmd on Windows, which runs only through cmd.exe (#107).
    const win = process.platform === 'win32';
    const r = await exec('npm', ['pack', '--silent', '--pack-destination', win ? `"${tmp}"` : tmp], { cwd: sdkDir, env, check: false, shell: win });
    const name = r.stdout.trim().split('\n').pop() ?? '';
    if (r.code !== 0 || !name || !existsSync(join(tmp, name))) {
      throw new CliError(
        `npm pack in ${sdkDir} failed (exit ${r.code}).${r.stderr ? `\n${r.stderr.trimEnd()}` : ''}`,
        1,
        `Install the SDK's dependencies first: cd ${sdkDir} && npm ci`,
      );
    }
    return readFileSync(join(tmp, name));
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}
