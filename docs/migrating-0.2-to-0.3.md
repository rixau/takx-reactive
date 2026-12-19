# Migrating from 0.2 to 0.3

What changes for a plugin built on takx-reactive 0.2 when it moves to 0.3. In 0.3 JavaFX moves out of the runtime into
one shared JavaFX host plugin, and each plugin carries its own copy of the runtime and the bridge, so plugins built on
different takx-reactive versions can run in the same TAKX (#298). 0.1 and 0.2 plugins are not compatible with it:
rebuild them on 0.3. Every section names the issue that made the change.

## Build: the Gradle plugin bundles the runtime and the bridge (#303)

With `dev.atakreactive.takx-reactive` 0.3 (see [building.md](building.md#the-takx-reactive-gradle-plugin)):

- **Depend on the JavaFX host, not the runtime.** Your plugin class (`@AppPlugin`) needs
  `@PluginDependency("plugin.takx-reactive-javafx")` instead of `@PluginDependency("plugin.takx-reactive-runtime")`.
  The jar task fails while any class still names `plugin.takx-reactive-runtime`, or a plugin class lacks the host.
- **`takxReactive.version` must be 0.3.0 or later**; an older one fails the build. Use the Gradle plugin of the older
  line to build an older plugin.
- **Remove any dependency of your own on `dev.atakreactive:takx-bridge` or `takx-runtime`** (0.2 plugins outside the
  scaffold declared the bridge as `implementation`). The Gradle plugin adds both at `takxReactive.version`; declaring
  them as `implementation` or `runtimeOnly` fails the build. Keep importing `dev.atakreactive.takx.runtime.*` and
  `dev.atakreactive.takx.bridge.*`: the jar task relocates them, and your references to them, into
  `takxr.<plugin id, with . and - as _>`.
- **A dev jar (`-PtakxReactiveDevJar=true`) bundles the dev runtime**, with its panel test hook; a release jar bundles
  the release runtime and never the hook.
- **Code that finds runtime or bridge classes by name still works** when the name is a string constant in your code
  (`Class.forName("dev.atakreactive.takx.runtime.X")`): string constants are relocated too. Names built at run time
  from pieces, or written in your own resource files, are not; the jar task fails on a resource that still names the
  old packages, so move such a name into code.
- **A jar nested in your plugin jar is not relocated.** A helper jar under `lib/` compiled against the runtime or the
  bridge would reach classes that no longer exist under those names, so the jar task fails and names the nested jar
  and its entry (`lib/helper.jar!/com/acme/Helper.class`). That goes for any zip in the jar, whatever its name, and a
  nested zip the jar task can't read fails it too. Build that code as part of the plugin (its own sources or
  a dependency, which are unpacked and relocated) instead of nesting it as a jar. A zip data asset that is encrypted
  or uses Deflate64 builds as long as every entry in it is, apart from directories and empty files (no `java.util.zip`
  reader, class loaders included, can read it; the build logs it). If one entry is readable, encrypt or recompress that
  one too, or ship the asset outside the jar.
- **The Gradle plugin has a dependency now**, ASM (`org.ow2.asm:asm` and `asm-commons`, for its relocator), from
  Maven Central. A build whose `pluginManagement { repositories { } }` takes the plugin from a local or private
  repository only must reach Central (or a mirror of it) there too, for `org.ow2.asm`.
- **New manifest entries:** `TAKX-Reactive-Model: bundled`, `TAKX-Reactive-Runtime-Build`, `TAKX-Reactive-Package`
  and `TAKX-Reactive-JavaFX-Api` (the lowest JavaFX host API level the plugin needs).

## TAKX: install the JavaFX host, not the runtime (#307)

TAKX needs one shared jar now, the JavaFX host `plugin.takx-reactive-javafx-<host version>.jar` (OpenJFX and its
once-per-process setup; it has its own version, starting at 1.0.0). The runtime is no longer a TAKX plugin.

```sh
npx @takx-reactive/cli@0.3 preflight          # what is installed, and what is in the way
npx @takx-reactive/cli@0.3 install-runtime    # the JavaFX host this CLI pins
```

- **`install-runtime` installs the host.** It downloads `dev.atakreactive:takx-javafx` from Maven Central, checks it
  against the sha256 pinned in the CLI (`--sha256` for a CLI built without a pin, or for another `--version`), and
  installs it as the only host. Older hosts, the host under its Maven name (`takx-javafx-*.jar`) and the runtime under
  its Maven name (`takx-runtime-*.jar`) are moved to `replaced/<UTC time>/`, with the commands to move them back.
- **A 0.1/0.2 runtime is moved aside, not kept.** `plugin.takx-reactive-runtime-*.jar` carries its own OpenJFX, and TAKX
  can't load two. `install-runtime` lists the plugins built for it (rebuild these on 0.3), asks, and moves it to
  `replaced/<UTC time>/` (`--yes` answers; without a terminal the answer is no). Those plugins don't load on the host
  until they are rebuilt on 0.3.
- **`preflight` checks the split model.** It fails with no host, with more than one, with a 0.1/0.2 runtime beside the
  host, and when the host's API level is below what an installed plugin's `TAKX-Reactive-JavaFX-Api` asks for. It warns
  on 0.1/0.2 plugins, on dev-built plugins (they carry the panel test hook), and on a `takx-runtime-*.jar` in
  `plugins/` (a library, not a TAKX plugin). The checks `runtime.present`, `runtime.compatible`, `runtime.build`,
  `runtime.mavenName` and `plugins.bridgeVersion` are gone; `host.present`, `host.mavenName`, `host.api`,
  `runtime.legacy`, `runtime.library`, `plugins.legacy` and `plugins.devBuild` replace them (`preflight --json`).
- **`dev` no longer swaps the runtime.** The dev jar bundles the dev runtime, so `dev` installs only your plugin's dev
  jar, and needs the host installed. `dev --restore-runtime` only prints that it is retired; to go back to a release
  build, run `build --install`.
- **`build --install`** checks the host instead of the runtime, and refuses a jar that needs a higher host API level
  than the installed host has.
- **For a release pipeline:** the CLI's pin is set at build time from `TAKX_REACTIVE_JAVAFX_HOST_SHA256` (the host
  version comes from `javafx-host/version.txt`). The 0.2 variable `TAKX_REACTIVE_RUNTIME_SHA256` now fails the build.

## Runtime: a library on the JavaFX host (#304)

- **The runtime jar is a library, not a TAKX plugin**: it no longer carries OpenJFX, and the Gradle plugin bundles it
  into your jar (see the TAKX section above for installing the host).
- **A host that is too old** shows "JavaFX host too old: needs API N, installed M, run `takx-reactive install-runtime`"
  in place of your page (`ReactivePanel.hostProblem()` returns the same text; it is null when the panel runs). Your
  plugin's minimum is in its manifest as `TAKX-Reactive-JavaFX-Api`.
- **Plugin ids are claimed per TAKX.** A panel's owner and a `ReactiveRuntime.hostEvents(id)` handle claim their id
  from the host before first use. Two plugins with the same id in one TAKX are refused (`IllegalStateException`), as
  are a missing or too-old host. A plugin that stops and starts again in the same TAKX keeps its claim.
- **Counts and diagnostics are TAKX-wide.** `ReactiveRuntime.openPanels()` and `liveWebViews()` count every plugin's
  panels, as before, now through the host; `ReactiveRuntime.diagnostics()` reports the host's figures (one JavaFX
  setup per TAKX, `initCount` 1) and your runtime's `version`.
- **The panel test hook is per plugin** ([#306](https://github.com/rixau/takx-reactive/issues/306)). Each dev-built
  plugin's runtime opens its own hook in `$TAKX_REACTIVE_TEST_HOOK/plugins/<plugin id>/` instead of the directory
  itself. `takx-reactive hook` finds them all and routes by plugin, so `hook wait|eval|click|... <plugin>` scripts
  work unchanged. What changes: a test that reads `hook.json` or the socket itself reads
  `<dir>/plugins/<plugin id>/hook.json`; `hook ping` prints a list (one answer per hook; `hook ping <plugin>` prints
  one); `hook panels` lists every plugin's panels as before, gathered from each hook; a plugin no hook has fails
  `no-panel` (exit 1) at the deadline.
- **A bridge/runtime version mismatch** (a jar not built by the Gradle plugin) now says to rebuild the plugin, since
  there is no shared runtime to install.

## Scaffold: `init` upgrades a 0.2 project (#308)

Run the 0.3 CLI's `init` in a project 0.2's `init` made (`npx @takx-reactive/cli@0.3 init`, `--dry-run` first to see
the plan). As in 0.2 (#73, #265), it replaces only the CLI-owned files (the Gradle wrapper) that you haven't edited,
and never rewrites your own files. For those it prints the exact lines to change:

- in `gradle.properties`, `takxReactive.version=0.2.0` to `takxReactive.version=0.3.0`;
- in `web/package.json`, `"@takx-reactive/sdk": "0.2.0"` to `"0.3.0"` (an `init --local` project: the new tarball's
  `file:vendor/...` name, and how to pack it);
- in your Java sources under `src/`, each line naming `"plugin.takx-reactive-runtime"`, with the file, the line number
  and the line with `"plugin.takx-reactive-javafx"` instead.

Once you've made them, a re-run says it's up to date, and `takx-reactive install-runtime` then
`takx-reactive build --install` put the host and the rebuilt plugin in TAKX. The self-check overlay's classes
(`init --self-check`, takx-reactive's own tests) are yours too, and 0.2's still compile on 0.3; a new 0.3 scaffold's
self-check also checks that the plugin runs its own relocated runtime on the JavaFX host.

`init --local` now checks the local Maven repository the build will read, in Gradle's order: `systemProp.maven.repo.local`
in the Gradle user home's `gradle.properties`, then the same line in the project's own `gradle.properties` (one already
there when `--force` keeps the file), then `-Dmaven.repo.local` in `$GRADLE_OPTS`, then in `$JAVA_OPTS` (the last one
in each counts), then `$MAVEN_REPO_LOCAL`, else `~/.m2`. Every `systemProp` line beats a `-D` in `$GRADLE_OPTS` or
`$JAVA_OPTS`; only `./gradlew -Dmaven.repo.local=...` on the command line beats them all. A repository named only in the
environment is written into the scaffold's `gradle.properties` as `systemProp.maven.repo.local`, so `./gradlew` and the
CLI's own builds read the same one. When a lower source names another repository than the one Gradle reads, init says
which source wins; when `--force` keeps an existing `gradle.properties` without the line, it prints the line to add
instead of recording it.
