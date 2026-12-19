import { chmodSync, cpSync, mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'tsup';
import { hostPin } from './pins';
import { repoVersion } from './version';

const here = (p: string) => fileURLToPath(new URL(p, import.meta.url));

// install-runtime's pin (#182, #307): the JavaFX host version (javafx-host/version.txt) and the sha256 of the
// plugin.takx-reactive-javafx-<host version>.jar this release publishes (TAKX_REACTIVE_JAVAFX_HOST_SHA256). The sha256
// is unset in a dev build (the CLI then needs --sha256); a malformed one fails the build (pins.ts).
const pin = hostPin(process.env, readFileSync(here('../javafx-host/version.txt'), 'utf-8'));

export default defineConfig((cli) => ({
  entry: ['src/index.ts'],
  format: ['cjs'],
  target: 'node22',
  sourcemap: true,
  clean: true,
  banner: { js: '#!/usr/bin/env node' },
  define: {
    __CLI_VERSION__: JSON.stringify(repoVersion),
    __JAVAFX_HOST_VERSION__: JSON.stringify(pin.version),
    __JAVAFX_HOST_SHA256__: JSON.stringify(pin.sha256),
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
