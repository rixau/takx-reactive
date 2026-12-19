// The build-time pin (#182's mechanism, for the JavaFX host since 0.3, #307): what tsup.config.ts inlines.
import { describe, expect, it } from 'vitest';
import { HOST_SHA256_ENV, hostPin, RUNTIME_SHA256_ENV_0_2 } from '../pins';
import { JAVAFX_HOST_SHA256_PIN, JAVAFX_HOST_VERSION } from '../src/lib/version';

const SUM = 'ab'.repeat(32);

describe('hostPin', () => {
  it('the version is javafx-host/version.txt (trimmed); the sha256 comes from the environment, lowercased', () => {
    expect(hostPin({ [HOST_SHA256_ENV]: ` ${SUM.toUpperCase()}\n` }, '1.0.0\n')).toEqual({ version: '1.0.0', sha256: SUM });
    expect(hostPin({}, '1.2.3-rc.1')).toEqual({ version: '1.2.3-rc.1', sha256: null });
    expect(hostPin({ [HOST_SHA256_ENV]: '  ' }, '1.0.0')).toEqual({ version: '1.0.0', sha256: null }); // set but empty: a dev build
  });

  it('refuses a malformed sha256 or version', () => {
    expect(() => hostPin({ [HOST_SHA256_ENV]: 'abc' }, '1.0.0')).toThrow(`${HOST_SHA256_ENV} must be 64 hex digits`);
    expect(() => hostPin({ [HOST_SHA256_ENV]: `${SUM}0` }, '1.0.0')).toThrow('must be 64 hex digits');
    expect(() => hostPin({}, '1.0')).toThrow('javafx-host/version.txt must hold a version');
    expect(() => hostPin({}, '')).toThrow('javafx-host/version.txt must hold a version');
  });

  it("refuses the 0.2 runtime variable, so a pipeline that wasn't updated can't build an unpinned CLI unnoticed", () => {
    expect(() => hostPin({ [RUNTIME_SHA256_ENV_0_2]: SUM, [HOST_SHA256_ENV]: SUM }, '1.0.0')).toThrow(`${RUNTIME_SHA256_ENV_0_2} is set, but since 0.3`);
    expect(hostPin({ [RUNTIME_SHA256_ENV_0_2]: '' }, '1.0.0').sha256).toBeNull();
  });

  it('the unit tests see what a dev build inlines: the host version, no pin', () => {
    expect(JAVAFX_HOST_VERSION).toMatch(/^\d+\.\d+\.\d+/);
    expect(JAVAFX_HOST_SHA256_PIN).toBeNull();
  });
});
