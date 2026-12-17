import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { dropChannelListeners } from './helpers';
import { createMockBridge } from './setup';

const sdkDir = join(__dirname, '..', '..');
const repoVersion = readFileSync(join(sdkDir, '..', 'version.txt'), 'utf-8').trim();
/** The SDK's line in license.txt (`sdk=<SPDX id>`, #109). */
const componentLicense = () =>
  /^sdk=(\S+)\s*$/m.exec(readFileSync(join(sdkDir, '..', 'license.txt'), 'utf-8'))?.[1] ?? '<no sdk= line>';

/** `versionChecked` latches on first use, so each case needs a fresh module registry. */
async function load() {
  vi.resetModules();
  dropChannelListeners();
  delete window.__atakBridge;
  return import('../index');
}

describe('SDK version', () => {
  it('is stamped from version.txt', async () => {
    const { SDK_VERSION } = await load();
    expect(SDK_VERSION).toBe(repoVersion);
  });

  // npm needs a version in package.json; version.txt is the source of truth.
  it('package.json matches version.txt', () => {
    const pkg = JSON.parse(readFileSync(join(sdkDir, 'package.json'), 'utf-8'));
    expect(pkg.version, 'update sdk/package.json to match version.txt').toBe(repoVersion);
  });

  // license.txt holds each component's licence (#109); npm needs sdk's in package.json.
  it('package.json license matches license.txt (sdk=)', () => {
    const license = componentLicense();
    const pkg = JSON.parse(readFileSync(join(sdkDir, 'package.json'), 'utf-8'));
    const lock = JSON.parse(readFileSync(join(sdkDir, 'package-lock.json'), 'utf-8'));
    expect(pkg.license, 'run scripts/set-license.sh sdk <id>: sdk/package.json must match license.txt').toBe(license);
    expect(lock.packages[''].license, 'run scripts/set-license.sh: sdk/package-lock.json must match').toBe(license);
  });

  // npm and pnpm refuse to publish a private package whatever the flags, so it stays private until a license is set.
  it('package.json is private exactly while license.txt says sdk=PENDING', () => {
    const license = componentLicense();
    const pkg = JSON.parse(readFileSync(join(sdkDir, 'package.json'), 'utf-8'));
    if (license === 'PENDING') expect(pkg.private, 'run scripts/set-license.sh sdk PENDING').toBe(true);
    else expect(pkg, 'run scripts/set-license.sh sdk <id>: no "private" once a license is set').not.toHaveProperty('private');
  });
});

/**
 * atak-reactive's bridge reported a hard-coded "0.0.0" through 0.2.0, so every matched install warned and no real
 * mismatch could be detected. These tests pin both halves of the check.
 */
describe('bridge/SDK version check', () => {
  let warn: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    vi.spyOn(console, 'log').mockImplementation(() => {});
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('stays silent when the bridge version matches the SDK', async () => {
    const { isNative, getVersionInfo, SDK_VERSION } = await load();
    window._takx = createMockBridge({ getBridgeVersion: () => SDK_VERSION });

    expect(isNative()).toBe(true);
    expect(getVersionInfo().mismatch).toBeNull();
    expect(warn).not.toHaveBeenCalled();
  });

  it('warns once, naming both versions and the TAKX build, when they differ', async () => {
    window._takx = createMockBridge({ getBridgeVersion: () => '9.9.9', getBridgeTakxVersion: () => '5.8.0' });

    const { getVersionInfo, SDK_VERSION } = await load();
    const info = getVersionInfo();
    getVersionInfo();

    expect(warn).toHaveBeenCalledTimes(1);
    const msg = String(warn.mock.calls[0]![0]);
    expect(msg).toContain('9.9.9');
    expect(msg).toContain(SDK_VERSION);
    expect(msg).toContain('built against TAKX 5.8.0');
    expect(info.mismatch).toBe(msg);
  });

  it('still checks the real bridge when the first call raced its injection', async () => {
    // window._takx is injected after the page's load event; an SDK call before that is answered by the mock,
    // and a check that latched on the mock's answer would never examine the real bridge.
    const { getVersionInfo } = await load();
    expect(getVersionInfo().bridge).toBe('mock');

    window._takx = createMockBridge({ getBridgeVersion: () => '9.9.9' });
    getVersionInfo();

    expect(warn).toHaveBeenCalledTimes(1);
    expect(String(warn.mock.calls[0]![0])).toContain('9.9.9');
  });

  it('skips a bridge built from source (unknown)', async () => {
    window._takx = createMockBridge({ getBridgeVersion: () => 'unknown' });

    const { getVersionInfo } = await load();
    expect(getVersionInfo().mismatch).toBeNull();
    expect(warn).not.toHaveBeenCalled();
  });

  it('does not warn against the mock bridge used in browser dev', async () => {
    const { getVersionInfo, isNative } = await load();
    const info = getVersionInfo();

    expect(isNative()).toBe(false);
    expect(info).toMatchObject({ native: false, bridge: 'mock', runtime: 'mock', takx: 'mock', mismatch: null });
    expect(warn).not.toHaveBeenCalled();
  });

  it('reports every version the bridge knows', async () => {
    const { getVersionInfo, SDK_VERSION } = await load();
    window._takx = createMockBridge({
      getBridgeVersion: () => SDK_VERSION,
      getRuntimeVersion: () => '0.1.2',
      getTakxVersion: () => '5.8.0.1234',
    });

    expect(getVersionInfo()).toEqual({
      native: true,
      sdk: SDK_VERSION,
      bridge: SDK_VERSION,
      bridgeTakx: '5.8.0',
      runtime: '0.1.2',
      takx: '5.8.0.1234',
      mismatch: null,
    });
  });
});
