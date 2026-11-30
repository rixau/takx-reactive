# Project marker: `takx-reactive.json`

**Decision:** a takx-reactive plugin project is the directory holding `takx-reactive.json`. `init` (#72) writes it at the project root and the author commits it. Every command finds the project with `findProjectRoot()` (`cli/src/lib/project.ts`), which walks up from the working directory to the nearest marker, so commands work from `web/src/...` too. The file is JSON:

```json
{
  "schemaVersion": 1,
  "pluginId": "com.acme.map",
  "devPort": 5180
}
```

- `schemaVersion` (required, `1`): a marker with a higher number fails with "newer than this CLI understands" and the `npx @takx-reactive/cli@latest` hint, so an old cached CLI never misreads a newer project.
- `pluginId` (required): the asset server's owner id, `[a-z0-9._-]{1,64}` (`6-asset-server-per-plugin.md`).
- `devPort` (required): the plugin's Vite port, 1024–65535. `--port` overrides it for one run (rixau/atak-reactive PR #4: one port per plugin, so two can run `dev` at once).
- Unknown keys are kept and ignored, so later tickets add fields (for example the app's `<family>/<type>` for #76's auto-start) without a schema bump. Changing or removing a field bumps `schemaVersion`.

The marker holds settings that the CLI and the build share. It is not #73's upgrade manifest (`.takx-reactive/manifest.json`), which records hashes of generated files.

**Context:** #70 ("the marker's name and shape are decided here"); #72 and #76 read the dev port and plugin id from it.

**Options considered:**
- *Keys in `gradle.properties`* (`takxReactive.pluginId=…`): Gradle reads them natively, but Vite's config and the CLI would have to parse a properties file, and the file also holds the author's own settings, which makes "is this a takx-reactive project?" fuzzy.
- *`settings.gradle` as the marker* (atak-reactive's `findProjectRoot`): any Gradle project matches, so `dev` in an unrelated project would get past the first check and fail later with a confusing error.
- *A section in `web/package.json`*: the project root is the Gradle project, not `web/`, and the Java side needs the same values.

**Consequences:**
- `web/vite.config.ts` (#72) reads `devPort` with a plain `JSON.parse` of `../takx-reactive.json`. A Gradle build that needs a value reads it with `JsonSlurper`.
- A project made without `init` needs this file before any command treats it as a project. `requireProject()` says so and points at `init`.
- Nested projects resolve to the nearest marker.

**Made by:** implementer agent, #70.
