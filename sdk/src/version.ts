declare const __SDK_VERSION__: string | undefined;

/** The SDK's version, stamped from the repo's version.txt at build time. */
export const SDK_VERSION: string =
  typeof __SDK_VERSION__ !== 'undefined' ? __SDK_VERSION__ : 'unknown';
