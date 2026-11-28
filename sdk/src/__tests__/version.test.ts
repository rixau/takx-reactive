import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { SDK_VERSION } from '../index';

const sdkDir = join(__dirname, '..', '..');
const repoVersion = readFileSync(join(sdkDir, '..', 'version.txt'), 'utf-8').trim();

describe('SDK version', () => {
  it('is stamped from version.txt', () => {
    expect(SDK_VERSION).toBe(repoVersion);
  });

  // npm needs a version in package.json; version.txt is the source of truth.
  it('package.json matches version.txt', () => {
    const pkg = JSON.parse(readFileSync(join(sdkDir, 'package.json'), 'utf-8'));
    expect(pkg.version, 'update sdk/package.json to match version.txt').toBe(repoVersion);
  });
});
