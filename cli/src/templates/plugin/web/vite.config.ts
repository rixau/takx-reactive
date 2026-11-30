import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// This plugin's dev port, from the project marker (`takx-reactive dev` and `npm run dev` both use it). Each plugin has
// its own, so two can run their dev servers at once. Change it in takx-reactive.json.
const marker = JSON.parse(readFileSync(fileURLToPath(new URL('../takx-reactive.json', import.meta.url)), 'utf-8'));

export default defineConfig({
  // Relative URLs: TAKX serves the bundle from the plugin jar's web/ folder under a session-token path, where
  // root-absolute URLs ("/assets/...") get 403. The jar task fails on them.
  base: './',
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    port: marker.devPort,
    // Fail on a taken port rather than move to another one TAKX doesn't know about.
    strictPort: true,
  },
});
