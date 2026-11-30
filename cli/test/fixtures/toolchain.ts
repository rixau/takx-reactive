/**
 * Fake `java`/`javac`/`node` for preflight tests: tiny shell scripts in a temp bin dir
 * that print what the real tools print for `-version` / `--version`. Tests put the dir
 * on PATH (or use it as JAVA_HOME/bin), so results don't depend on the machine's tools.
 */
import { chmodSync, mkdirSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { tempDir } from '../testkit';

function script(path: string, body: string): void {
  writeFileSync(path, `#!/bin/sh\n${body}\n`);
  chmodSync(path, 0o755);
}

export interface FakeJdkOptions {
  /** The quoted version `java -version` prints, e.g. `17.0.2`, `1.8.0_292`. Default 17.0.2. */
  version?: string;
  /** Write `javac` next to `java` (a JDK). Default true; false makes a JRE. */
  javac?: boolean;
}

/** A fake Java home (`<home>/bin/java`, `<home>/bin/javac`). Returns the home. */
export function makeFakeJdk(opts: FakeJdkOptions = {}): string {
  const home = join(tempDir('takx-cli-jdk-'), 'jdk');
  const bin = join(home, 'bin');
  mkdirSync(bin, { recursive: true });
  const v = opts.version ?? '17.0.2';
  script(join(bin, 'java'), `echo 'openjdk version "${v}" 2022-01-18' >&2\necho 'OpenJDK Runtime Environment' >&2`);
  if (opts.javac !== false) script(join(bin, 'javac'), `echo 'javac ${v}'`);
  return home;
}

/** A bin dir with a fake `node` printing `v<version>`. */
export function makeFakeNodeBin(version = '22.12.0'): string {
  const bin = tempDir('takx-cli-nodebin-');
  script(join(bin, 'node'), `echo 'v${version}'`);
  return bin;
}

/** A bin dir holding only a `java` symlink into `jdkHome`, like /usr/bin/java → /usr/lib/jvm/…/bin/java. */
export function makeJavaLinkBin(jdkHome: string): string {
  const bin = tempDir('takx-cli-javabin-');
  symlinkSync(join(jdkHome, 'bin', 'java'), join(bin, 'java'));
  return bin;
}

/**
 * A bin dir like Debian's /usr/bin with alternatives from two installs: `java` links to
 * `javaHome`'s java and `javac` to `javacHome`'s javac.
 */
export function makeMixedLinkBin(javaHome: string, javacHome: string): string {
  const bin = tempDir('takx-cli-mixedbin-');
  symlinkSync(join(javaHome, 'bin', 'java'), join(bin, 'java'));
  symlinkSync(join(javacHome, 'bin', 'javac'), join(bin, 'javac'));
  return bin;
}

/** An empty bin dir (nothing on PATH). */
export function emptyBin(): string {
  return tempDir('takx-cli-emptybin-');
}
