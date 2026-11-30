# `init`: the scaffold's layout, names, web-build switch, dev port, local mode, and a test-only self-check

**Decision:**

1. **Layout.** `takx-reactive init [dir]` writes a standalone Gradle project shaped like `example/`:
   - `settings.gradle`, `build.gradle`, `gradle.properties`, the Gradle wrapper (8.14.3, the repo's own `gradlew` and `gradle/wrapper/*`, copied into `dist/templates/wrapper` by tsup so the wrapper jar ships in the npm package), `.gitignore` (stored as `_gitignore`: npm drops `.gitignore` files from packages), `takx-reactive.json` (`70-project-marker.md`).
   - `src/main/java/<package>/<Name>Plugin.java`: one `@AppPlugin` with `@PluginDependency("plugin.takx-reactive-runtime")`, docking a `ReactivePanel` pinned through `ReactiveDocking.dock` with a plain `TakxBridge`, and an icon `icons/plugin.png`.
   - `web/`: Vite 6, React 19, TypeScript 5.8, `@takx-reactive/sdk`, and a Home page with the connection state and versions (the example's, without its checks). `public/takxready-counter.js` counts `takxready` from the page's start, as a file because the CSP allows only `script-src 'self'`.

2. **CLI-owned vs user-owned.**
   - **CLI-owned:** `takx-reactive.gradle`. It holds all the takx-reactive build logic and **no per-project values**. It reads the plugin id from `takx-reactive.json` (JsonSlurper) and its settings from `gradle.properties` (`takxReactive.*`), so the generated file is byte-identical in every project and #73 can upgrade it by hash. The wrapper files are CLI-owned too.
   - **User-owned:** `build.gradle` (the plugin version and the author's dependencies; it `apply from:`s the CLI file), `gradle.properties` values, `settings.gradle`, the plugin class, everything under `web/` except what #73 decides, the icon and `.gitignore`.
   - `takx-reactive.gradle`:
     - finds the TAKX jars like the root `build.gradle` (`TAKX_PLATFORM_JAR`/`TAKX_KERNEL_ENGINE_JAR`/`TAKX_KERNEL_SHARED_JAR`, then `$TAKX_HOME/...`, then `/opt/TAKX/...`). The kernel jars are needed: the bridge's types reach into them (`5-ci-takx-jars.md`).
     - depends on `dev.atakreactive:takx-bridge` (`implementation`, merged) and `:takx-runtime` (`compileOnly`) at `takxReactive.version`, plus TAKX's shipped jakarta/slf4j APIs. It compiles with `--release 17` and `-proc:none`.
     - generates `TakxReactiveBuildInfo` (`VERSION`, `PLUGIN_ID`, `TAKX_REACTIVE_VERSION`) in `takxReactive.javaPackage`, so `@PluginSpecification(version=…)` and the panel's id come from one place.
     - names the jar `plugin.<id>-<version>.jar` and merges the whole `runtimeClasspath` into it (the bridge and any `implementation` dependency of the author's).
     - fails the jar, and deletes it, if it lacks the bridge or bundles any of these:
       - JavaFX (`javafx/**`, `com/sun/javafx/**`, `javafx-*.jar`);
       - the runtime (`dev/atakreactive/takx/runtime/**`);
       - TAKX, either as whole jars (`platform|client|bootstrap|takkernel-*-<v>.jar`) or as classes unpacked from an `implementation` dependency (`gov/tak/**`, `gov/takx/**`, `com/atakmap/**`: the packages of TAKX's platform and kernel jars).

       The class check was added after review round 1 on PR #87. Until then, only whole jars were caught, so a TAKX jar added with `implementation` was merged in unnoticed.

3. **The committed web-build switch is `takxReactive.buildWeb`** in `gradle.properties` (default `true`; rixau/atak-reactive PR #95's `atakReactive.buildWeb`, renamed). `false` turns off `webInstall` and `webBuild` with `onlyIf`, so `./gradlew jar` runs no Node at all. `webInstall` runs `npm ci` only when `web/node_modules` is missing, and `npm install` when there is no lockfile. The scaffold ships none: a lockfile written against one registry state, or against a local SDK tarball's integrity, would be wrong for the author. `webBuild` declares `web/**` minus `node_modules`/`dist` as inputs and `web/dist` as output.

4. **The release bundle check** is a task of its own, `checkWebBundle`, which `jar` depends on (rixau/atak-reactive#94). It fails:
   - without `web/dist/index.html`, with a message for each mode ("the web build produced no bundle" vs "`takxReactive.buildWeb=false` skips the web build: build `web/` … and commit `web/dist`");
   - when `index.html` has a `src`/`href` starting with `/` (`7-session-token-and-port.md`: 403 behind the token).

   Only `-PtakxReactiveDevJar=true` skips it, together with the web build. That is #76's dev jar, whose page comes from Vite.

5. **Names.** `--name` is the display name: the panel title and TAKX's app **type**. `--package` is the Java package and TAKX's app **family**. `--id` is the plugin id, which defaults to the package. Without the flags, `init` asks on a terminal, or derives the values from the directory name with `--yes` or without a terminal. The derived package is `com.example.<name>`, with a warning.
   - **name:** `[A-Za-z][A-Za-z0-9 ._-]{0,63}`, because it goes into Java string literals, JSX and `--app '<family>/<type>'`.
   - **package:** at least two lowercase segments and no Java keywords. Not under `dev.atakreactive` (the bridge is merged into every plugin jar, so a plugin class there splits its packages), `gov.takx`/`gov.tak`, or the JDK roots.
   - **id:** the runtime's `[a-z0-9._-]{1,64}`, starting with a letter or digit. Not one of the runtime's reserved ids (`takx`, `unknown`: `HostEventRules.RESERVED_IDS`, which `ReactivePanel.builder` refuses, so the plugin would never dock). The CLI mirrors that list, and a test reads the runtime's sources so the two can't drift (review round 1 on PR #87). Not starting with `takx-reactive`: TAKX resolves `@PluginDependency("plugin.takx-reactive-runtime")` by jar-name prefix (`6-runtime-library-plugin.md`), and the example's id is `takx-reactive-example`.

   The example's family is refused by the package rule, its type and id explicitly.

6. **Dev port:** stored in `takx-reactive.json` as `devPort` (`--port` at `init` sets it). The default is `5180 + FNV-1a(id) mod 800`, so 5180–5979. Two plugins get the same port only by a 1-in-800 chance, and #76's `strictPort` then fails fast, naming the setting. `web/vite.config.ts` reads it from the marker, with `base: './'`, `host: '127.0.0.1'` and `strictPort: true`.

7. **SDK version:** web/package.json pins `@takx-reactive/sdk` to the exact CLI version, the same as `takxReactive.version`. The SDK checks itself against the bridge, so the scaffold starts with them equal.

8. **Local mode** (`--local <checkout>` or `TAKX_REACTIVE_LOCAL`, `71-local-publishing.md`):
   - `gradle.properties` gets `takxReactive.mavenLocal=true`, which makes the CLI-owned file use `mavenLocal { content { includeGroup 'dev.atakreactive' } }` and exclude that group from Central. The CLI file stays the same as in a published-mode project.
   - The checkout's SDK is `npm pack`ed and copied into `web/vendor/takx-reactive-sdk-<v>.tgz`, depended on as `file:vendor/…`. The project then builds on its own (CI, the TAKX session), without a path back to the checkout.
   - The scaffold builds against the checkout's `version.txt` and warns if it differs from the CLI's. It also warns when `~/.m2` lacks the bridge or runtime.

9. **Never overwrites.**
   - A directory with anything but `.git` in it is refused without `--force`. With `--force`, only missing files are written, and every kept file is listed.
   - Files are written with `wx`, so a file that appears between the check and the write isn't replaced either.
   - A directory that already has `takx-reactive.json` is refused even with `--force`: re-running `init` is #73's upgrade path.
   - `--dry-run` lists what would be created or kept, and writes nothing.

10. **The headless self-check is a test-only overlay, `init --self-check`, not part of every scaffold.**
    - It adds two named public classes, `TakxReactiveSelfCheck` and `TakxReactiveSelfCheckBridge` (the page's handle `window.takxReactiveSelfCheck`, added only while `TAKX_REACTIVE_RESULTS_DIR` is set), plus `web/src/selfCheck.ts`.
    - It turns on two `@if:selfCheck` lines in the plugin class and one import in `main.tsx`. Without the flag those lines aren't generated, and a test checks that a normal scaffold has no self-check code at all. Apart from those lines, the plugin class is identical to a normal one (also tested).
    - With `TAKX_REACTIVE_RESULTS_DIR` set, it writes `<results dir>/<id>.json` per `scripts/README.md`. The checks:
      - `panel-docked`;
      - `takxready-received`, reported by the page with what `getVersionInfo()` says;
      - `page-origin`: the asset origin's token form, or a loopback dev server under a dev runtime, for #76/#77;
      - `versions-compatible`: native bridge, no SDK mismatch, SDK = bridge = `takxReactive.version`, the page's runtime = Java's, and `ReactivePanel.compatibility()` `COMPATIBLE`.
    - CI scaffolds both ways, and #76/#77's sessions use the overlay.

**Context:** #72 (Phase 4, #1); the planner's note that a self-check in the template would ship test code in every author's plugin; rixau/atak-reactive PR #95 (switch, inputs/outputs, release check), #94 (missing bundle), #5 (don't overwrite customised configs), PR #4 (dev port per plugin); `70-project-marker.md`, `70-cli-conventions.md`, `71-local-publishing.md`, `7-session-token-and-port.md`, `7-csp.md`, `6-asset-server-per-plugin.md`, `6-runtime-library-plugin.md`, `10-custom-bridge-names.md`; spike FINDINGS gotcha 9 (`-proc:none`) and the Jandex lessons (named classes only, no enum with constructor arguments).

**Options considered:**
- **Self-check in every scaffold, inert without the env var** (the ticket's default). Rejected:
  - every author's plugin would carry a class that writes files to a directory named by an environment variable, and a page-callable bridge for it;
  - #73 would have to manage it as CLI-owned Java in the author's source tree, and authors would ask whether they may delete it.
  The overlay costs one flag, and a scaffold under test differs from an author's by exactly the overlay lines, which a test pins.
- **Self-check as a separate plugin jar** that finds the scaffold's panel. Rejected: the runtime exposes no registry of other plugins' panels (only counts), and the session would need a second app to auto-start.
- **Build logic inline in `build.gradle`** (as atak-reactive patches `app/build.gradle`). Rejected: upgrades would have to edit a user-owned file, which is the substring-patching that caused rixau/atak-reactive#5.
- **Per-project values substituted into `takx-reactive.gradle`.** Rejected: then the CLI file differs per project, and #73 can't tell an author's edit from a template change by hash alone.
- **Plugin id from the name** (`acme-map`). Rejected for the default: #6 asks for it to come from the family, which TAKX already requires to be unique. Authors can still pass `--id`.
- **A lockfile in the template.** Rejected (decision 3).
- **Running `npm install` and the first build in `init`.** Not done: `init` stays fast and offline apart from `npm pack` in local mode, and `./gradlew jar` (or #74's `build`) does it.

**Consequences:**
- Without `--local`, a scaffold resolves `dev.atakreactive:*` from Maven Central and `@takx-reactive/sdk` from npm, so it doesn't build until Phase 5 publishes them. The loop uses `--local`. Remove `takxReactive.mavenLocal` and switch the SDK to the published version once it is out.
- `-PtakxReactiveDevJar=true` and the setting names `takxReactive.version`/`javaPackage`/`buildWeb`/`mavenLocal` are now an interface between the CLI-owned file, #76 and authors' `gradle.properties`. Renaming one is a migration for #73.
- The `.gitignore` ignores `web/dist/`. With `buildWeb=false` the author must remove that line (`gradle.properties` says so), and the missing-bundle message tells them to commit `web/dist`.
- An author's `implementation` dependencies are merged into the jar. A dependency that brings in JavaFX, the runtime or TAKX classes fails the jar task, whether they arrive as a nested jar or as unpacked classes. A third-party library that puts its own classes under `gov/tak` or `com/atakmap` would be refused too, which is acceptable: such a library is TAKX's.
- The dev-port default can collide (1 in 800). `strictPort` (#76) turns that into an immediate, named failure rather than a silently moved server.
- CI (`runtime-compile`, skipped on fork PRs with the other jar jobs) runs `cli/test/scaffold-build.sh` twice (plain and with the overlay): real Gradle on the scaffold against `~/.m2` and the packed SDK, with the switch, the bundle checks and the bundling guard. The guard is tested for the runtime as a dependency, a TAKX jar unpacked from an `implementation` dependency, and a whole TAKX jar under resources. `jar-jobs-deferred` now also warns about fork PRs that change the templates.

**TAKX check (TAKX 5.8.0, Linux, 2026-11-30):** `scripts/takx-session.sh --jar runtime/build/libs/plugin.takx-reactive-runtime-0.1.0.jar --jar <scaffold>/build/libs/plugin.dev.scaffoldcheck.app-0.1.0.jar --app 'dev.scaffoldcheck.app/Scaffold Check' --expect dev.scaffoldcheck.app` (release runtime; the scaffold from `init --local <repo> --self-check`, built by `cli/test/scaffold-build.sh`): **PASS**, 4 checks, 0 failed. `panel-docked` (pinned, 454x1236), `takxready-received` (x1), `page-origin` (asset origin, token form), `versions-compatible` (0.1.0 throughout, `COMPATIBLE`). TAKX loaded the scaffold's module, and Jandex indexed it, with no errors.

**Made by:** implementer agent, #72.
