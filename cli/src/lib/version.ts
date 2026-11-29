declare const __CLI_VERSION__: string;

/** The CLI's version, injected from the repo's version.txt by tsup (and by vitest for unit tests). */
export const CLI_VERSION: string = __CLI_VERSION__;

/** The npm package name, used by the update check and the `npx …@latest` hint. */
export const PACKAGE_NAME = '@takx-reactive/cli';

/** The binary name, as printed in the banner and usage text. */
export const BIN_NAME = 'takx-reactive';

/** The first line of every command's output (except `--version`). */
export function bannerLine(): string {
  return `${BIN_NAME} v${CLI_VERSION}`;
}
