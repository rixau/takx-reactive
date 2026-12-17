import { readFileSync } from 'node:fs';
import { defineConfig } from 'vitest/config';

// Unit tests import src/ directly; give them the version tsup injects into dist.
const repoVersion = readFileSync(new URL('../version.txt', import.meta.url), 'utf-8').trim();

export default defineConfig({
  define: {
    __CLI_VERSION__: JSON.stringify(repoVersion),
    // No pin, like a dev build; install-runtime's unit tests pass one explicitly.
    __RUNTIME_SHA256__: 'null',
  },
  test: {
    environment: 'node',
    // Guards TAKX_HOME and ProjectData for in-process tests too (test/setup.ts).
    setupFiles: ['test/setup.ts'],
  },
});
