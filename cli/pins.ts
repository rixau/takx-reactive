/**
 * The pin `install-runtime` checks the JavaFX host against (#182, #307), worked out at build time and inlined by
 * tsup's `define` (cli/tsup.config.ts):
 *
 * - the host version is `javafx-host/version.txt` (the host has its own version, #301);
 * - its sha256 comes from `TAKX_REACTIVE_JAVAFX_HOST_SHA256`, which the release pipeline sets to the sha256 of
 *   `plugin.takx-reactive-javafx-<host version>.jar` (the bytes Maven Central and the GitHub release serve). Unset in a
 *   dev build: `install-runtime` then needs `--sha256`.
 *
 * A malformed value fails the build rather than ship a pin nothing can match, and so does the 0.2 variable
 * (`TAKX_REACTIVE_RUNTIME_SHA256`): since 0.3 the CLI installs the host, not the runtime, and a pipeline that still
 * sets the old variable would otherwise build a CLI with no pin without anyone noticing.
 */

export const HOST_SHA256_ENV = 'TAKX_REACTIVE_JAVAFX_HOST_SHA256';
export const RUNTIME_SHA256_ENV_0_2 = 'TAKX_REACTIVE_RUNTIME_SHA256';

const HOST_VERSION = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z]+(?:\.[0-9A-Za-z-]+)*)?$/;

export interface HostPin {
  /** The host version this CLI installs by default. */
  version: string;
  /** The sha256 of `plugin.takx-reactive-javafx-<version>.jar`, lowercase; null in a dev build. */
  sha256: string | null;
}

/** The host pin for a build, from `javafx-host/version.txt`'s text and the build's environment. Throws on bad input. */
export function hostPin(env: NodeJS.ProcessEnv, hostVersionText: string): HostPin {
  const version = hostVersionText.trim();
  if (!HOST_VERSION.test(version)) {
    throw new Error(`javafx-host/version.txt must hold a version (major.minor.patch), got "${hostVersionText.trim()}"`);
  }
  if (env[RUNTIME_SHA256_ENV_0_2]?.trim()) {
    throw new Error(
      `${RUNTIME_SHA256_ENV_0_2} is set, but since 0.3 install-runtime installs the JavaFX host, not the runtime: ` +
        `set ${HOST_SHA256_ENV} to the sha256 of plugin.takx-reactive-javafx-${version}.jar instead`,
    );
  }
  const raw = env[HOST_SHA256_ENV]?.trim() ?? '';
  const sha256 = raw.toLowerCase() || null;
  if (sha256 !== null && !/^[0-9a-f]{64}$/.test(sha256)) {
    throw new Error(`${HOST_SHA256_ENV} must be 64 hex digits (a sha256), got "${env[HOST_SHA256_ENV]}"`);
  }
  return { version, sha256 };
}
