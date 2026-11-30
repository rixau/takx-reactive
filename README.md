# takx-reactive

React UIs for TAKX plugins: a Java bridge, a shared JavaFX runtime plugin, a TypeScript SDK, a CLI and an example plugin. The TAKX counterpart of [atak-reactive](https://github.com/rixau/atak-reactive). Work in progress; see the roadmap (#1).

## Layout

| Path | What | Built with |
|---|---|---|
| `lib/` | Bridge jar (`takx-bridge`) | Gradle |
| `runtime/` | Shared TAKX plugin that owns OpenJFX 21 (bundled under `lib/` in its jar): `ReactivePanel`, the loopback asset server, bridge injection, console routing | Gradle |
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

`./gradlew :runtime:build` runs the runtime's tests, which start real JavaFX and need a display (`$DISPLAY`, or `xvfb-run -a ./gradlew :runtime:build`).

Jars land in `lib/build/libs/`, `runtime/build/libs/` and `example/build/libs/`. The TAKX jars are compile-only and never bundled; the build fails if one ends up in a jar.

### Testing in TAKX

`scripts/takx-session.sh` is the only way to run TAKX for tests on a machine with a TAKX install (one session at a time, under a lock; `scripts/README.md`). It runs the session's TAKX on a private X server, not on your desktop (#126). **Install Xvfb there: `sudo apt install xvfb`.** Without it, sessions fall back to Xephyr in a never-mapped window, and without that to your desktop, with a loud warning. `TAKX_SESSION_DISPLAY=real` runs a session on your desktop on purpose, for debugging.

## Using the runtime from an app plugin

The runtime (`plugin.takx-reactive-runtime-<version>.jar`) is installed once in TAKX's `plugins/`, next to the app plugins that use it. An app plugin bundles no JavaFX; it depends on the runtime and creates a `ReactivePanel` on the EDT (see `example/`):

```java
@AppPlugin(...)
@PluginDependency("plugin.takx-reactive-runtime")
public class MyPlugin extends AAppPlugin {
    // start(), on the EDT: serves this plugin's web/ folder on http://127.0.0.1:<port>/<session token>/
    panel = ReactivePanel.builder("my-plugin", MyPlugin.class).bridge(myBridge).build();
    ReactiveDocking.dock(uiSpaceManager, panel, "My Plugin", iconUrl);   // pinned, on the right
    // stop(), on the EDT
    uiSpaceManager.removeComponent(panel);
    panel.destroy();
}
```

The plugin id passed to `builder` keys its origin and its WebView storage (`<ProjectData>/takx-reactive/<id>/`): `localStorage` survives plugin stop/start and TAKX restarts, and plugins never share it.

In Gradle: `compileOnly project(':runtime')` (or the published runtime jar). The page gets `window._takx` after every load, followed by a `takxready` event. A large bundle can run after that event, so pages should also check for `window._takx` at startup.

The panel reports when it goes on or off screen (docs/decisions/8-panel-lifecycle.md): the page gets a `dropDownVisible` event with a boolean, and reads the current value from `window._takxPanel.isVisible()`, injected with `window._takx` (the SDK's `useDropdownVisible()` does both). The host can also hold a panel paused with `panel.pause()` / `panel.resume()` (EDT). `destroy()` is EDT-only and idempotent; `dispose()` is a deprecated alias.

The runtime locks the panel down (docs/decisions/7-*.md):
- **Build the web bundle with relative URLs (Vite `base: './'`).** Every request must carry the asset server's per-session token as the first path segment, so root-absolute URLs (`/assets/...`, Vite's default) get 403.
- The page can't navigate, redirect, post forms or open windows outside its own origin; external links are blocked, not opened in a browser. Blocked attempts are logged.
- A CSP limits scripts, styles, fetch/XHR and frames to the page's origin, with no inline or `eval`'d scripts (inline styles are allowed).
- `ReactivePanel.pageUrl()` contains the session token: log `origin()` instead.
- Runtime jars are release builds unless built with `-PtakxReactiveDevBuild=true`. Only a dev build honours the dev-server override (`TAKX_REACTIVE_DEV_URL_<PLUGIN_ID>` or `-Dtakx.reactive.devUrl.<plugin id>`).

## Using the artifacts from a plugin outside this repo

Nothing is on Maven Central or npm yet (Phase 5). Until then, install them from a checkout (docs/decisions/71-local-publishing.md):

| Artifact | Coordinates | Use in an app plugin |
|---|---|---|
| Bridge (`lib/`) | `dev.atakreactive:takx-bridge:<v>` | `implementation`, merged into the plugin jar |
| Runtime, release build | `dev.atakreactive:takx-runtime:<v>` | `compileOnly`; installed in TAKX |
| Runtime, dev build | `dev.atakreactive:takx-runtime-dev:<v>` | installed in TAKX instead of the release one, for `dev` only |
| SDK | `@takx-reactive/sdk` | `npm pack` tarball as a `file:` dependency |

```sh
./gradlew publishToMavenLocal          # all three jars into ~/.m2 (sources, javadoc and POMs included)
(cd sdk && npm ci && npm pack)         # sdk/takx-reactive-sdk-<v>.tgz (prepack builds dist/)
./scripts/check-local-consumer.sh      # optional: builds a scratch plugin against ~/.m2 and the packed SDK, and checks its jar
```

The plugin's `build.gradle`:

```groovy
repositories {
    mavenLocal { content { includeGroup 'dev.atakreactive' } }
    mavenCentral()
}
dependencies {
    implementation 'dev.atakreactive:takx-bridge:0.1.0'
    compileOnly 'dev.atakreactive:takx-runtime:0.1.0'
    compileOnly files(/* platform-5.8.0.jar, takkernel-engine/shared-9.11.5.jar from /opt/TAKX */)
}
jar { from({ configurations.runtimeClasspath.collect { zipTree(it) } }) { exclude 'META-INF/**' } }
```

and its web app's `package.json`: `"@takx-reactive/sdk": "file:<checkout>/sdk/takx-reactive-sdk-0.1.0.tgz"`.

In TAKX, install either runtime jar from `~/.m2` as `plugins/plugin.takx-reactive-runtime-<v>.jar`, never both: the dev build replaces the release one. Its manifest says `TAKX-Reactive-Build: dev` and TAKX logs it as a dev build at start.

## CI

`.github/workflows/test.yml` runs on every pull request and on pushes to `main` and `release/0.1.0`. The SDK, CLI and example web jobs need nothing private. `runtime-compile` runs the runtime's JavaFX tests under `xvfb-run`. `lib-compile`, `runtime-compile` and `example-build` download the TAKX jars with the `CI_SDK_TOKEN` secret, so they skip on fork PRs; `jar-jobs-deferred` reports the skip there.

`sdk-tests` also runs the **SDK API parity check** (`cd sdk && npm run build && npm run parity`). It compares the built `sdk/dist/index.d.ts` with the `dist/index.d.ts` of `@atak-reactive/sdk`, pinned to an exact version in `sdk/package.json` (its tarball's integrity is in `sdk/package-lock.json`): every export's name, kind and signature, and the members of interfaces, object types and stores. It fails on any difference that `sdk/parity-allowlist.json` doesn't explain, and on any allowlist entry that no longer matches a difference. Each entry names a category (`android-only`, `deferred`, `takx-only`, `signature`, `behaviour`), a reason and its decision file; `npm run parity -- --list` prints every difference. To bump the reference, `npm install --save-dev --save-exact @atak-reactive/sdk@<version>` in `sdk/`, run the check, then port or allowlist each new difference and remove the stale entries (`docs/decisions/31-sdk-parity-check.md`).
