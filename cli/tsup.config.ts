import { chmodSync, cpSync, mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'tsup';
import { repoVersion } from './version';

const here = (p: string) => fileURLToPath(new URL(p, import.meta.url));

// install-runtime's pin (#182): the sha256 of the takx-runtime-<version>.jar this release publishes. Unset in a dev
// build (the CLI then needs --sha256); a malformed value fails the build rather than ship a pin nothing can match.
const runtimeSha256 = process.env.TAKX_REACTIVE_RUNTIME_SHA256?.trim().toLowerCase() || null;
if (runtimeSha256 !== null && !/^[0-9a-f]{64}$/.test(runtimeSha256)) {
  throw new Error(`TAKX_REACTIVE_RUNTIME_SHA256 must be 64 hex digits (a sha256), got "${process.env.TAKX_REACTIVE_RUNTIME_SHA256}"`);
}

export default defineConfig((cli) => ({
  entry: ['src/index.ts'],
  format: ['cjs'],
  target: 'node22',
  sourcemap: true,
  clean: true,
  banner: { js: '#!/usr/bin/env node' },
  define: {
    __CLI_VERSION__: JSON.stringify(repoVersion),
    __RUNTIME_SHA256__: JSON.stringify(runtimeSha256),
  },
  // init's templates ship in the package (files: dist): src/templates, plus the repo's own Gradle wrapper, so a
  // scaffold builds with the same Gradle as this repo and needs no Gradle install.
  // Into the output folder of this build (dist/ unless --out-dir says otherwise, e.g. the tests' pinned build).
  onSuccess: async () => {
    const out = cli.outDir ? resolve(cli.outDir) : here('./dist');
    cpSync(here('./src/templates'), `${out}/templates`, { recursive: true });
    const wrapper = `${out}/templates/wrapper`;
    mkdirSync(`${wrapper}/gradle/wrapper`, { recursive: true });
    for (const f of ['gradlew', 'gradlew.bat', 'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties']) {
      cpSync(here(`../${f}`), `${wrapper}/${f}`);
    }
    chmodSync(`${wrapper}/gradlew`, 0o755);
  },
}));
