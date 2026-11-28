# takx-reactive

React UIs for TAKX plugins: a Java bridge, a shared JavaFX runtime plugin, a TypeScript SDK, a CLI and an example plugin. The TAKX counterpart of [atak-reactive](https://github.com/rixau/atak-reactive). Work in progress; see the roadmap (#1).

## Layout

| Path | What | Built with |
|---|---|---|
| `lib/` | Bridge jar (`takx-bridge`) | Gradle |
| `runtime/` | Shared TAKX plugin that owns OpenJFX 21 (bundled under `lib/` in its jar) | Gradle |
| `example/` | Example TAKX plugin; its jar carries the `example/web` bundle under `web/` | Gradle (runs the web build) |
| `example/web/` | Example's React app (Vite) | npm |
| `sdk/` | `@takx-reactive/sdk` | npm (tsup, vitest) |
| `cli/` | `@takx-reactive/cli` | npm (tsup, vitest) |
| `scripts/` | Helper scripts | |
| `docs/decisions/` | Decision log | |

`version.txt` sets the version of `lib`, `runtime`, `sdk` and `cli` (lockstep). `example/version.txt` is the example plugin's own version. `sdk/package.json` and `cli/package.json` must match `version.txt`; their tests fail if they don't.

## Building locally

Needs JDK 17 or newer (bytecode targets Java 17), Node 22 (`.nvmrc`), and three jars from TAKX 5.8.0: `platform-5.8.0.jar`, `takkernel-engine-9.11.5.jar` and `takkernel-shared-9.11.5.jar`.

The Java builds look for each jar in this order:
1. its env var: `TAKX_PLATFORM_JAR`, `TAKX_KERNEL_ENGINE_JAR`, `TAKX_KERNEL_SHARED_JAR`
2. `takx/<name>` in the repo (gitignored)
3. a local TAKX install: `/opt/TAKX/load/platform-5.8.0.jar`, `/opt/TAKX/modules/gov/tak/kernel/main/takkernel-*.jar`

Without a TAKX install, download them (needs read access to the private `rixau/atak-ci-resources`; each jar's sha256 is checked):

```sh
GH_TOKEN=... ./scripts/download-takx-jar.sh   # or after `gh auth login`
```

Then:

```sh
./gradlew build                  # lib, runtime and example jars (example runs npm ci + the web build)
./gradlew :lib:build             # one project
(cd sdk && npm ci && npm run typecheck && npm run build && npm test)
(cd cli && npm ci && npm run typecheck && npm test)
(cd example/web && npm ci && npm run build)
```

Jars land in `lib/build/libs/`, `runtime/build/libs/` and `example/build/libs/`. The TAKX jars are compile-only and never bundled; the build fails if one ends up in a jar.

## CI

`.github/workflows/test.yml` runs on every pull request and on pushes to `main` and `release/0.1.0`. The SDK, CLI and example web jobs need nothing private. `lib-compile`, `runtime-compile` and `example-build` download the TAKX jars with the `CI_SDK_TOKEN` secret, so they skip on fork PRs; `jar-jobs-deferred` reports the skip there.
