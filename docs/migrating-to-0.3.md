# Moving to 0.3

In 0.3 JavaFX moves out of the runtime into one shared JavaFX host plugin, and each plugin bundles its own copy of the
runtime and the bridge, relocated into its own package. So plugins built on different takx-reactive versions, 0.3 or
later, run in the same TAKX (#298).

Plugins built on 0.1 or 0.2 don't load on 0.3's JavaFX host, and there is no compatibility layer: rebuild them on 0.3.
0.2.0 was never published (#273), so the last published version before 0.3.0 is 0.1.1. From 0.1, the changes in
[migrating-0.1-to-0.2.md](migrating-0.1-to-0.2.md) apply first (`@BridgeMethod` and the Gradle plugin above all); this
guide replaces its section on installing the runtime.

## Rebuild on 0.3

1. **Resolve the Gradle plugin from Maven Central.** `dev.atakreactive.takx-reactive` is on Maven Central with its
   plugin marker, not on the Gradle Plugin Portal, so `settings.gradle` needs `mavenCentral()` under
   `pluginManagement` ([building.md](building.md#the-takx-reactive-gradle-plugin)):

   ```groovy
   pluginManagement {
       repositories { mavenCentral() }
   }
   ```

2. **Set the versions:** `takxReactive.version=0.3.0` in `gradle.properties` (an older one fails the build), and
   `"@takx-reactive/sdk": "0.3.0"` in `web/package.json`. An `init --local` project names the SDK as a packed tarball
   instead (`"file:vendor/..."`): use the 0.3 checkout's tarball name; `init` prints it and how to pack it.
3. **Depend on the JavaFX host:** on your plugin class, `@PluginDependency("plugin.takx-reactive-javafx")` in place of
   `@PluginDependency("plugin.takx-reactive-runtime")`. The jar task fails while any class still names the runtime.
4. **Drop your own `dev.atakreactive:takx-bridge` and `takx-runtime` dependencies.** The Gradle plugin adds both at
   `takxReactive.version`; declaring them as `implementation` or `runtimeOnly` fails the build.
5. **Install the host and the rebuilt plugin:**

   ```sh
   npx @takx-reactive/cli@0.3 install-runtime    # the JavaFX host; moves an old runtime aside
   npx @takx-reactive/cli@0.3 preflight          # nothing should fail
   npx @takx-reactive/cli@0.3 build --install
   ```

In a project `init` made, run `npx @takx-reactive/cli@0.3 init --dry-run`, then `init`. It prints the exact lines to
change for steps 2 and 3 (file and line number for each `@PluginDependency`) and never rewrites your own files, with
one exception: a 0.1 `settings.gradle` that `init` wrote and you haven't edited gets step 1's lines, and `init` prints
the change to make in `build.gradle`. It replaces the CLI-owned files (the Gradle wrapper) you haven't edited, and a
re-run says it's up to date once you've made the changes. The self-check overlay (`init --self-check`) is your code
too: 0.2's still compiles on 0.3, and a new 0.3 scaffold's also checks that the plugin runs its own relocated runtime
on the JavaFX host.

`init --local` looks for the local Maven repository where Gradle does, in Gradle's order (#348):
`systemProp.maven.repo.local` in the Gradle user home's `gradle.properties`, then in the project's, then
`-Dmaven.repo.local` in `$GRADLE_OPTS`, then in `$JAVA_OPTS`, then `$MAVEN_REPO_LOCAL`, else `~/.m2`. A repository named
only in the environment is written into the scaffold's `gradle.properties` as `systemProp.maven.repo.local`, so
`./gradlew` and the CLI read the same one. When sources disagree, `init` says which one wins.

## What changed

### Build: the runtime and the bridge are bundled and relocated (#303)

- The jar task relocates the runtime and the bridge, and your references to them, into
  `takxr.<plugin id, with . and - as _>`. Keep importing `dev.atakreactive.takx.runtime.*` and
  `dev.atakreactive.takx.bridge.*`. String constants naming those classes are relocated too; names built at run time
  or written in your own resource files are not, and the jar task fails on a resource that names them.
- A jar nested in your plugin jar (`lib/helper.jar`) is not relocated, so the jar task fails on one compiled against
  the runtime or the bridge. Build that code into the plugin instead.
- The Gradle plugin needs ASM (`org.ow2.asm`) from Maven Central: a `pluginManagement` that only lists a local or
  private repository must reach Central (or a mirror) too.
- A dev jar (`-PtakxReactiveDevJar=true`) bundles the dev runtime with its panel test hook; a release jar bundles the
  release runtime and never the hook.
- New manifest entries: `TAKX-Reactive-Model: bundled`, `TAKX-Reactive-Runtime-Build`, `TAKX-Reactive-Package` and
  `TAKX-Reactive-JavaFX-Api` (the lowest JavaFX host API level the plugin needs).

### TAKX: `install-runtime` installs the JavaFX host (#307)

- TAKX needs one shared jar, `plugin.takx-reactive-javafx-<host version>.jar` (OpenJFX and its once-per-process setup,
  versioned on its own from 1.0.0). The runtime is no longer a TAKX plugin.
- `install-runtime` downloads `dev.atakreactive:takx-javafx` from Maven Central, checks it against the sha256 the CLI
  pins (for another `--version`: `--sha256`, else Maven Central's own `.sha256`), and installs it as the only host.
- An old 0.1/0.2 runtime (`plugin.takx-reactive-runtime-*.jar`) carries its own OpenJFX and can't stay beside the host.
  `install-runtime` lists the plugins built for it, asks (`--yes` answers; without a terminal the answer is no), and
  moves it to `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/` with the commands to move it back.
  Older hosts and a `takx-runtime-*.jar` or `takx-javafx-*.jar` in `plugins/` go there too. Nothing is deleted.
- `build --install` needs the host installed, and refuses a jar that needs a higher host API level than it has.

### Preflight (#307)

`preflight` **fails** on: no host (`host.present`), more than one, a 0.1/0.2 runtime beside the host (`runtime.legacy`),
and a host API level below what an installed plugin needs (`host.api`). The host under its Maven name
(`host.mavenName`, `takx-javafx-*.jar`) fails when no host is installed under its TAKX name and warns beside one. It
**warns** on 0.1/0.2 plugins (`plugins.legacy`: rebuild them), dev-built plugins (`plugins.devBuild`: they carry the
test hook) and the runtime library in `plugins/` (`runtime.library`). `runtime.present`,
`runtime.compatible`, `runtime.build`, `runtime.mavenName` and `plugins.bridgeVersion` are gone (`preflight --json`).

### Dev mode is per plugin (#307)

`dev` installs only your plugin's dev jar, which bundles the dev runtime; nothing else in `plugins/` changes, and other
plugins keep their own release runtimes. It needs the host installed. `dev --restore-runtime` is retired: it prints a
notice and exits. To go back to a release build, run `build --install`.

### The test hook: one directory per plugin (#306)

Each dev-built plugin opens its own hook in `$TAKX_REACTIVE_TEST_HOOK/plugins/<plugin id>/`, not in the directory
itself. `takx-reactive hook` finds them all and routes by plugin, so `hook wait|eval|click|... <plugin>` scripts work
unchanged. A test that reads `hook.json` or the socket itself reads `<dir>/plugins/<plugin id>/hook.json`. `hook ping`
prints one answer per hook (`hook ping <plugin>` prints one), and `--hook` takes the session's directory or one
plugin's.

### `ReactiveRuntime` is your plugin's own copy (#304)

- `ReactiveRuntime` is the runtime bundled in your jar, under your plugin's package. `ReactiveRuntime.version()` is the
  version your plugin was built on, not a version installed in TAKX.
- `openPanels()` and `liveWebViews()` count every plugin's panels in the TAKX, through the host.
  `diagnostics()` reports the host's process-wide figures (one JavaFX setup per TAKX, `initCount` 1) with your
  runtime's `version`.
- Plugin ids are claimed per TAKX: a panel's owner and a `ReactiveRuntime.hostEvents(id)` handle claim theirs from the
  host. A second plugin with the same id, a missing host and a too-old host throw `IllegalStateException`. A plugin
  that stops and starts again in the same TAKX keeps its claim.
- A host that is too old shows "JavaFX host too old: needs API N, installed M, run `takx-reactive install-runtime`" in
  place of your page; `ReactivePanel.hostProblem()` returns the same text.

### Plugins on different 0.3+ versions share one TAKX (#298, #305, #312)

Each plugin runs its own runtime on the one host, so plugins built on different takx-reactive versions, 0.3 or later,
load side by side in any opening order. Host events between them, console attribution
(`[console:<plugin id>/<panel>]`) and stopping one while the other runs work across versions. The bridge and the
runtime always ship together, so the Gradle plugin checks their version at build time. The run-time check stays for a
jar not built by the Gradle plugin: on a major.minor mismatch it says to rebuild the plugin, since there is no shared
runtime to install.

### Pages without the SDK: read visibility after adding the listener (#361)

A page that doesn't use `@takx-reactive/sdk` reads `window._takxPanel.isVisible()` after adding its
`takx:dropDownVisible` listener (and again on `takxready` if `_takxPanel` wasn't there yet): an event sent before the
listener existed is not repeated. In React, a value read during the first render plus a listener added in `useEffect`
leaves a gap; read again in the effect. The SDK's `useDropdownVisible` already does this.

### Release pipelines

The CLI's pin comes from `TAKX_REACTIVE_JAVAFX_HOST_SHA256` at build time, and the host version from
`javafx-host/version.txt`; the 0.2 `TAKX_REACTIVE_RUNTIME_SHA256` fails the build. The runtime is no longer a release asset: the Gradle plugin resolves it from Maven Central.
