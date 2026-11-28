import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, it, expect } from 'vitest';

/**
 * src/geo/geodesic.ts is a port of GeographicLib's MIT-licensed geodesic.js; the licence requires its notice in
 * copies. It is a /*! legal comment so the bundler keeps it. This builds with the package's own tsup config (to a
 * temporary folder, in a child process: esbuild can't run under jsdom) and checks both bundles carry it.
 */
describe('third-party notice in the built SDK', () => {
  it('dist/index.js and dist/index.cjs keep the GeographicLib MIT notice', () => {
    const outDir = mkdtempSync(join(tmpdir(), 'takx-sdk-build-'));
    try {
      const script =
        "import('tsup').then((t) => t.build({ outDir: process.argv[1], dts: false, sourcemap: false, clean: false, silent: true }))";
      execFileSync(process.execPath, ['-e', script, outDir], { cwd: join(__dirname, '..', '..'), stdio: 'pipe' });
      for (const file of ['index.js', 'index.cjs']) {
        const code = readFileSync(join(outDir, file), 'utf8');
        expect(code, file).toContain('Copyright (c) Charles Karney (2011-2022)');
        expect(code, file).toContain('Permission is hereby granted, free of charge');
        expect(code, file).toContain('THE SOFTWARE IS PROVIDED "AS IS"');
      }
    } finally {
      rmSync(outDir, { recursive: true, force: true });
    }
  }, 60_000);
});
