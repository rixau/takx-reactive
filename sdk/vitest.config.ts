import { defineConfig } from 'vitest/config';
import { repoVersion } from './version';

export default defineConfig({
  define: {
    __SDK_VERSION__: JSON.stringify(repoVersion),
  },
  test: {
    environment: 'node',
    globals: true,
  },
});
