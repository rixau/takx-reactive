declare const __CLI_VERSION__: string;

/** The CLI's version, injected from the repo's version.txt by tsup (and by vitest for unit tests). */
export const CLI_VERSION: string = __CLI_VERSION__;

declare const __RUNTIME_SHA256__: string | null;

/**
 * The sha256 of `takx-runtime-<CLI_VERSION>.jar` as published to Maven Central, baked in at build time from
 * `TAKX_REACTIVE_RUNTIME_SHA256` (publish.yml sets it from the staged runtime jar, or in resume-npm from the jar on
 * Central, #182). Null in a CLI built without it (a dev checkout): `install-runtime` then needs `--sha256`.
 */
export const RUNTIME_SHA256_PIN: string | null = __RUNTIME_SHA256__;

/** The npm package name, used by the update check and the `npx …@latest` hint. */
export const PACKAGE_NAME = '@takx-reactive/cli';

/** The binary name, as printed in the banner and usage text. */
export const BIN_NAME = 'takx-reactive';

/** The first line of every command's output (except `--version`). */
export function bannerLine(): string {
  return `${BIN_NAME} v${CLI_VERSION}`;
}
