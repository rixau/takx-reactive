import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The example builds the SDK from source (../../sdk/src), so it always tests current code (#1, "Example plugin").
const sdkSrc = fileURLToPath(new URL('../../sdk/src/index.ts', import.meta.url));
// What sdk/tsup.config.ts stamps into the published SDK.
const repoVersion = readFileSync(fileURLToPath(new URL('../../version.txt', import.meta.url)), 'utf-8').trim();

// The Perf harness (#103) only in a perf build (VITE_PERF=true, set by `./gradlew :example:jar -PexamplePerf=true`) and
// on the dev server; a plain build resolves `@perf` to a module with nothing in it.
const perfModule = (perf: boolean) =>
  fileURLToPath(new URL(perf ? './src/perf/enabled.ts' : './src/perf/disabled.ts', import.meta.url));

// Relative base: the runtime serves the bundle from the plugin's web/ folder.
export default defineConfig(({ command }) => ({
  base: './',
  plugins: [react()],
  // dedupe: the SDK source imports react from ../../sdk/src, which has no node_modules in CI; resolve it (and bundle
  // one copy) from the example's own.
  resolve: {
    alias: { '@takx-reactive/sdk': sdkSrc, '@perf': perfModule(command === 'serve' || process.env.VITE_PERF === 'true') },
    dedupe: ['react', 'react-dom'],
  },
  define: { __SDK_VERSION__: JSON.stringify(repoVersion) },
  server: { host: '127.0.0.1' },
}));
