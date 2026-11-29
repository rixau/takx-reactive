import { readFileSync } from 'node:fs';
import { defineConfig } from 'vitest/config';

// Unit tests import src/ directly; give them the version tsup injects into dist.
const repoVersion = readFileSync(new URL('../version.txt', import.meta.url), 'utf-8').trim();

export default defineConfig({
  define: {
    __CLI_VERSION__: JSON.stringify(repoVersion),
  },
  test: {
    environment: 'node',
  },
});
