import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

// Runs the built CLI (npm test builds first), the same file npm publishes.
const cliDir = join(__dirname, '..');
const bin = join(cliDir, 'dist', 'index.cjs');
const repoVersion = readFileSync(join(cliDir, '..', 'version.txt'), 'utf-8').trim();

describe('takx-reactive CLI', () => {
  it('reports the version from version.txt', () => {
    expect(execFileSync(process.execPath, [bin, '--version'], { encoding: 'utf-8' }).trim()).toBe(repoVersion);
  });

  it('package.json matches version.txt', () => {
    const pkg = JSON.parse(readFileSync(join(cliDir, 'package.json'), 'utf-8'));
    expect(pkg.version, 'update cli/package.json to match version.txt').toBe(repoVersion);
  });

  it('fails on an unknown command', () => {
    const r = spawnSync(process.execPath, [bin, 'nope'], { encoding: 'utf-8' });
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('nope');
  });
});
