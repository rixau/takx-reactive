declare const __CLI_VERSION__: string;

/** The CLI's version, injected from the repo's version.txt by tsup (and by vitest for unit tests). */
export const CLI_VERSION: string = __CLI_VERSION__;

declare const __JAVAFX_HOST_VERSION__: string;
declare const __JAVAFX_HOST_SHA256__: string | null;

/**
 * The JavaFX host version `install-runtime` installs by default (`javafx-host/version.txt` when this CLI was built,
 * #307). The host has its own version line, apart from the CLI's.
 */
export const JAVAFX_HOST_VERSION: string = __JAVAFX_HOST_VERSION__;

/**
 * The sha256 of `plugin.takx-reactive-javafx-<JAVAFX_HOST_VERSION>.jar` as the release publishes it, baked in at build
 * time from `TAKX_REACTIVE_JAVAFX_HOST_SHA256` (cli/pins.ts; the release pipeline sets it, #182's mechanism). Null in a
 * CLI built without it (a dev checkout): `install-runtime` then needs `--sha256`.
 */
export const JAVAFX_HOST_SHA256_PIN: string | null = __JAVAFX_HOST_SHA256__;

/** The npm package name, used by the update check and the `npx …@latest` hint. */
export const PACKAGE_NAME = '@takx-reactive/cli';

/** The binary name, as printed in the banner and usage text. */
export const BIN_NAME = 'takx-reactive';

/** The first line of every command's output (except `--version`). */
export function bannerLine(): string {
  return `${BIN_NAME} v${CLI_VERSION}`;
}
