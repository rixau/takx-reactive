import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

/** The repo's version.txt, which drives the SDK, CLI, bridge and runtime versions. */
export const repoVersion = readFileSync(
  fileURLToPath(new URL('../version.txt', import.meta.url)),
  'utf-8',
).trim();
