import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// Relative base: the runtime serves the bundle from the plugin's web/ folder.
export default defineConfig({
  base: './',
  plugins: [react()],
  server: { host: '127.0.0.1' },
});
