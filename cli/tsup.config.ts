import { chmodSync, cpSync, mkdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'tsup';
import { repoVersion } from './version';

const here = (p: string) => fileURLToPath(new URL(p, import.meta.url));

export default defineConfig({
  entry: ['src/index.ts'],
  format: ['cjs'],
  target: 'node22',
  sourcemap: true,
  clean: true,
  banner: { js: '#!/usr/bin/env node' },
  define: {
    __CLI_VERSION__: JSON.stringify(repoVersion),
  },
  // init's templates ship in the package (files: dist): src/templates, plus the repo's own Gradle wrapper, so a
  // scaffold builds with the same Gradle as this repo and needs no Gradle install.
  onSuccess: async () => {
    cpSync(here('./src/templates'), here('./dist/templates'), { recursive: true });
    const wrapper = here('./dist/templates/wrapper');
    mkdirSync(`${wrapper}/gradle/wrapper`, { recursive: true });
    for (const f of ['gradlew', 'gradlew.bat', 'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties']) {
      cpSync(here(`../${f}`), `${wrapper}/${f}`);
    }
    chmodSync(`${wrapper}/gradlew`, 0o755);
  },
});
