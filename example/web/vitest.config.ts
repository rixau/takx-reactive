// Component tests of the demo pages (test/components/, #137) in jsdom, against the SDK's mock bridge, with
// vite.config.ts's aliases as a plain build has them (no Perf page). The node:test suites in test/*.test.ts run with
// `node --test` (package.json).
import { defineConfig, mergeConfig } from 'vitest/config';
import viteConfig from './vite.config';

export default defineConfig((env) =>
  mergeConfig(viteConfig({ ...env, command: 'build' }), {
    test: { environment: 'jsdom', include: ['test/components/**/*.test.tsx'] },
  }),
);
