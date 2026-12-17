import { CliError } from './errors';

/**
 * What takx-reactive 0.1.0 supports on Windows (#107): `init`, `preflight` and
 * `build` without `--install`. `dev` and `build --install` find, stop and start TAKX through Linux's /proc, signals and
 * flock. On Windows they would see no running TAKX and replace jars under it, so they refuse before touching
 * anything.
 */
export function refuseOnWindows(
  what: string,
  platform: NodeJS.Platform = process.platform,
  hint = 'Run "takx-reactive build", close TAKX, copy the jar into <TAKX>\\plugins yourself and start TAKX again.',
): void {
  if (platform !== 'win32') return;
  throw new CliError(
    `${what} isn't supported on Windows in takx-reactive 0.1.0: it finds, stops and starts TAKX through Linux's /proc, ` +
      'signals and flock, which Windows doesn\'t have. Nothing was changed.',
    1,
    hint,
  );
}
