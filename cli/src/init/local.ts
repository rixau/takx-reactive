import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';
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

/** Problems a local build will hit with ~/.m2 as it is now (warnings: the author can publish after init). */
export function mavenLocalProblems(version: string, env: NodeJS.ProcessEnv): string[] {
  const m2 = join(env.HOME || homedir(), '.m2', 'repository', 'dev', 'atakreactive');
  // The bridge and the runtime, and the takx-reactive Gradle plugin that builds against them (#265).
  return ['takx-bridge', 'takx-runtime', 'takx-gradle-plugin']
    .filter((a) => !existsSync(join(m2, a, version, `${a}-${version}.pom`)))
    .map((a) => `dev.atakreactive:${a}:${version} is not in ~/.m2`);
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
