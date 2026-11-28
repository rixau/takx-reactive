import { defineConfig } from 'vitest/config';
import { repoVersion } from './version';

export default defineConfig({
  define: {
    __SDK_VERSION__: JSON.stringify(repoVersion),
  },
  test: {
    // The SDK reads and sets window globals (window._takx, window.__atakBridge), as in a WebView.
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/__tests__/setup.ts'],
  },
});
