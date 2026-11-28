import { defineConfig } from 'tsup';
import { repoVersion } from './version';

export default defineConfig({
  entry: ['src/index.ts'],
  format: ['esm', 'cjs'],
  dts: true,
  sourcemap: true,
  clean: true,
  external: ['react'],
  define: {
    __SDK_VERSION__: JSON.stringify(repoVersion),
  },
});
