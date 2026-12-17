import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// base './': the runtime serves the page under a session-token path, so asset URLs must be relative.
export default defineConfig({ base: './', plugins: [react()], build: { outDir: 'dist', emptyOutDir: true } });
