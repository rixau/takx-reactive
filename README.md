# takx-reactive

Build **TAKX** plugin UIs with React and TypeScript. A TAKX app plugin docks a panel whose UI is a React app, talking to
TAKX's map through a typed bridge, with Vite hot reload during development and the bundle inside the plugin jar for
release. It is the TAKX counterpart of [atak-reactive](https://github.com/rixau/atak-reactive), with the same SDK API
wherever TAKX supports the feature, so React code moves between ATAK and TAKX plugins by changing the import.

> **Status: 0.3.0, released.**
> - **What 0.3.0 changes:** JavaFX moves into one shared JavaFX host plugin and each plugin bundles its own runtime, so
>   plugins built on different takx-reactive versions (0.3 or later) share one TAKX
>   ([#298](https://github.com/rixau/takx-reactive/issues/298), [How it works](#how-it-works)). 0.1 plugins don't run
>   on it: rebuild them on 0.3.
> - **On npm:** `@takx-reactive/sdk` and `@takx-reactive/cli` 0.3.0. `npx @takx-reactive/cli` runs the latest release
>   ([Quick start](#quick-start)).
> - **On Maven Central:** the libraries each plugin bundles, `dev.atakreactive:takx-bridge`, `takx-runtime` and
>   `takx-runtime-dev` 0.3.0; the Gradle plugin `dev.atakreactive:takx-gradle-plugin` 0.3.0 with its plugin marker for
>   id `dev.atakreactive.takx-reactive` (new in 0.3.0; add `mavenCentral()` under `pluginManagement`, which the
>   scaffold does, [#267](https://github.com/rixau/takx-reactive/issues/267)); and the JavaFX host
>   `dev.atakreactive:takx-javafx` 1.0.0, on its own version line.
> - **On GitHub:** the [GitHub release `v0.3.0`](https://github.com/rixau/takx-reactive/releases/tag/v0.3.0) with the
>   JavaFX host under the name TAKX needs, `plugin.takx-reactive-javafx-1.0.0.jar`, the npm tarballs and their
>   `SHA256SUMS`. 0.1.0 and 0.1.1 stay where they were; 0.2.0 was skipped and never published
>   ([#273](https://github.com/rixau/takx-reactive/issues/273)).
> - **Moving a 0.1 plugin to 0.3:** [docs/migrating-0.1-to-0.2.md](docs/migrating-0.1-to-0.2.md), then
>   [docs/migrating-to-0.3.md](docs/migrating-to-0.3.md).
> - Licensed like atak-reactive: the Java side **GPLv3**, the SDK, CLI and Gradle plugin **MIT** (see [License](#license)).
> - **Linux** is tested in TAKX 5.8.0. **Windows** is untested in a real TAKX until the owner's smoke test ([#113](https://github.com/rixau/takx-reactive/issues/113)).
> - TAKX **5.8.x** only.

## Why this exists

A TAKX plugin UI is Swing. That works, but every UI change is a Gradle build, a jar copy and a TAKX restart, and none of
it carries over to an ATAK plugin. takx-reactive keeps your plugin a normal TAKX app plugin and moves its panel to
React: the page reloads as you edit it, and the same React code, through `@takx-reactive/sdk`, runs against
atak-reactive's API on ATAK.

## How it works

Six parts. Five are versioned together from `version.txt`; the JavaFX host has its own version:

- **JavaFX host** (`javafx-host/`, `dev.atakreactive:takx-javafx`, installed as
  `plugin.takx-reactive-javafx-<host version>.jar`). The one jar every takx-reactive plugin in a TAKX shares, installed
  once in TAKX's `plugins/` folder (`install-runtime` does it). It holds OpenJFX 21 for Linux and Windows x64, which
  can load only once per JVM, and the setup that must happen once per TAKX process: implicit exit off, the WebKit
  settings, console routing per WebView, the navigation hook, the host event routing table and the plugin-id claims,
  behind a small API that only ever grows (its **API level**). Its version line is `javafx-host/version.txt`,
  starting at 1.0.0 (#298, #301, #302); it changes when OpenJFX or that API does, not with every takx-reactive release.
- **Runtime** (`runtime/`, `dev.atakreactive:takx-runtime`, and `takx-runtime-dev` with the panel test hook). A
  library each app plugin **bundles**: `ReactivePanel`, a Swing panel holding a JavaFX WebView, the loopback server
  for the plugin's bundle, bridge injection, the security lockdown, async bridge methods and `TakxPlugins`. It runs on
  the JavaFX host (#304).
- **Bridge** (`lib/`, `dev.atakreactive:takx-bridge`). The Java object the page sees as `window._takx`: markers, map
  items, shapes, map groups, CoT, location and camera, preferences, theme, the host event bus. Bundled into each app
  plugin's jar with the runtime.
- **SDK** (`sdk/`, `@takx-reactive/sdk`). Hooks, functions and stores over `window._takx`, ported from
  `@atak-reactive/sdk` 0.5.1.
- **CLI** (`cli/`, `@takx-reactive/cli`). `init` scaffolds a plugin, `dev` runs it in TAKX with hot reload, `build`
  makes the release jar, `install-runtime` installs the JavaFX host into TAKX (the command kept its 0.2 name),
  `preflight` checks the machine, `hook` drives a panel from a test
  ([the panel test hook](#end-to-end-tests-the-panel-test-hook)).
- **Gradle plugin** (`gradle-plugin/`, `dev.atakreactive.takx-reactive`, artifact `dev.atakreactive:takx-gradle-plugin`,
  #262). The build logic of an app plugin: TAKX's compile jars, the web build, and the runtime and the bridge
  **bundled and relocated** into the plugin's own package, with the jar checks, for a scaffold or any other layout
  ([docs/building.md](docs/building.md#the-takx-reactive-gradle-plugin)).

**Plugins on different versions share one TAKX** (#298). Each plugin's jar carries its own copy of the runtime and
the bridge, relocated by the Gradle plugin into `takxr.<plugin id, with . and - as _>` (#303), so two plugins built on
different takx-reactive versions load side by side, each running its own version's code. What they share is the
JavaFX host. A plugin records the lowest host API level it needs in its manifest (`TAKX-Reactive-JavaFX-Api`), and any
host at that level or higher runs it; an older host shows "JavaFX host too old" in place of the page (#304). Across
the copies, the host routes host events between plugins, attributes each page's console lines to its plugin, and
refuses two plugins with the same id. CI runs two plugins on different runtime versions in one TAKX, in either
opening order and together, with events between them, console attribution, stop and restart, and HiDPI (#312).
The bridge and the runtime inside one plugin are always the same version: the build fails otherwise, so the 0.1/0.2
runtime handshake (bridge and installed runtime on the same major.minor, #9) is gone.

Calls from the page are synchronous, as in atak-reactive. Reads run on TAKX's UI thread (the Swing EDT) while the
JavaFX thread waits, with a timeout. Writes are queued to the EDT and return at once, so **a write's return value
means "accepted", not "applied"** (BHV-TX-04).
During `dev`, Vite serves the page and hot reload runs over HTTP long-polling, because the WebView has no WebSockets.

## Prerequisites

- **TAKX 5.8.x**, installed (default `/opt/TAKX`, or `--takx <path>` / `$TAKX_HOME`).
- **JDK 17 or newer** (the bytecode targets Java 17, TAKX's runtime).
- **Node.js 22+**, with `npm` and `npx`.
- **Linux** for `dev`, `build --install` and `install-runtime`. `init`, `build` and `preflight` also run on Windows
  ([Compatibility](#compatibility)).
- Only to build takx-reactive itself (contributors): a checkout of this repo and the three TAKX jars it compiles
  against. A TAKX install provides them; see [docs/building.md](docs/building.md).

## Quick start

The CLI runs through `npx`; the plugin it scaffolds resolves `dev.atakreactive:takx-*` from Maven Central and
`@takx-reactive/sdk` from npm. No checkout of this repo is needed. With a TAKX install at `/opt/TAKX`:

**1. Scaffold a plugin**

```sh
npx @takx-reactive/cli init my-plugin --package com.acme.myplugin --yes
```

```
takx-reactive v0.3.0
▸ Scaffolding My Plugin in my-plugin
✓ Wrote 24 files
  App (family/type): com.acme.myplugin/My Plugin
  Plugin id:         com.acme.myplugin
  Plugin class:      com.acme.myplugin.MyPlugin
  Dev port:          5545
```

This writes a standalone Gradle project (#72): a plugin class that docks a `ReactivePanel`, a React 19 + Vite app in
`web/` using `@takx-reactive/sdk`, and the Gradle wrapper. The build logic is the takx-reactive Gradle plugin,
`dev.atakreactive.takx-reactive` (#262, #265): `build.gradle` applies it by id, and `settings.gradle` resolves it from
Maven Central at `takxReactive.version` in `gradle.properties`, the same version as the runtime and the bridge it
bundles and the SDK; the plugin is published there with its plugin marker
([#267](https://github.com/rixau/takx-reactive/issues/267)). Its settings live in `gradle.properties` (`takxReactive.*`) or a `takxReactive { }` block in `build.gradle`
([docs/building.md](docs/building.md#the-takx-reactive-gradle-plugin)). TAKX tells apps apart by the Java package, so
pass your own `--package`; without it `init` uses a placeholder and warns. Re-running `init` in the project upgrades
the CLI-owned files (the Gradle wrapper) in place and never rewrites yours. `--dry-run` shows what it would do. A 0.1
project moves from its `takx-reactive.gradle` to the plugin the same way
([migration guide](docs/migrating-0.1-to-0.2.md#build-the-takx-reactive-gradle-plugin-replaces-takx-reactivegradle-152)),
and `init` prints the lines to change by hand for 0.3: `takxReactive.version`, the SDK's version, and
`@PluginDependency("plugin.takx-reactive-javafx")` in place of the runtime
([Moving to 0.3](docs/migrating-to-0.3.md#rebuild-on-03)).

Every command prints the CLI's version first. `npx` can reuse an older cached copy; `npx @takx-reactive/cli@latest
<command>` runs the newest.

**2. Build the release jar**

```sh
cd my-plugin
npx @takx-reactive/cli build
```

```
✓ Built build/libs/plugin.com.acme.myplugin-0.1.0.jar (582 KB, 289 files, 4 under web/; plugin com.acme.myplugin.MyPlugin)
```

`0.1.0` in the jar's name is your plugin's own version (`version` in `build.gradle`), not takx-reactive's. `build`
runs `./gradlew jar`, which builds `web/` (running `npm ci` there the first time), bundles it under `web/` in
the jar, bundles the release runtime and the bridge relocated into the plugin's own package
(`takxr.com_acme_myplugin`), and checks the jar: no reference to the unrelocated runtime or bridge left, no panel test
hook, no JavaFX and no TAKX jars inside it, and a plugin class that depends on the JavaFX host. The jar's path is
printed on stdout. `takxReactive.buildWeb=false` in `gradle.properties` builds without Node from a committed `web/dist`.

The TAKX check reads what TAKX ships from the TAKX install, jar by jar. On a machine without one, it can read a TAKX
jar list instead (`takxReactive.takxJarList=<path>` in `gradle.properties` or `-P`, or `TAKX_JAR_LIST`). The list
describes TAKX's internals, so it isn't published: it lives in a private repository that this repo's CI reads
(#112). With neither, the jar still builds,
checked only against the three TAKX jars it compiles against, and the build prints a `TAKX jar guard: NOT CHECKED`
warning saying what wasn't checked and how to enable it.

**3. Check the machine**

```sh
npx @takx-reactive/cli preflight
```

It checks the TAKX install and version, JDK 17+, Node 22+, the JavaFX host (exactly one, under the name TAKX
resolves, at an API level every installed takx-reactive plugin can run on), what is in the host's way (a 0.1/0.2 shared
runtime, a runtime library jar dropped into `plugins/`, other plugins that bundle JavaFX), the plugins still built for
0.1/0.2, dev-built plugins (they carry the panel test hook), and the project: its marker file, Vite `base: './'`,
`web/dist` and the dev port. It changes nothing. On a TAKX without the host, it fails, and says how to fix it:

```
✗ JavaFX host: No plugin.takx-reactive-javafx-*.jar in /opt/TAKX/plugins; every takx-reactive 0.3 plugin needs it and fails to deploy without it.
  Fix: `takx-reactive install-runtime` downloads, checks and installs it (plugin.takx-reactive-javafx-1.0.0.jar).
✗ Preflight failed (1 failed, 0 warnings).
```

**4. Install into TAKX (Linux)**

```sh
npx @takx-reactive/cli install-runtime        # the JavaFX host, once per TAKX
npx @takx-reactive/cli build --install        # your plugin
```

`install-runtime` downloads the JavaFX host from Maven Central, checks its sha256 against the one pinned in the CLI
and installs it as the only host, under the name TAKX needs ([Installing the JavaFX host](#installing-the-javafx-host)).
A 0.1/0.2 shared runtime in `plugins/` is in its way (TAKX would load two JavaFX): `install-runtime` lists the plugins
built for it and, after asking, moves it aside. On Windows, install the host by hand as that section says.
`build --install` copies the plugin's jar and moves older versions of the plugin aside (never deleting them); it
refuses a jar that needs a higher host API level than the installed host has. Both stop and restart a running TAKX
after asking.
On Linux the CLI starts TAKX in a systemd user unit of its own (`systemd-run --user`), so closing the terminal or
session that ran it doesn't stop TAKX; where that isn't available it warns and starts TAKX itself
(`TAKX_REACTIVE_SYSTEMD_RUN=off` skips the unit).

Then start "My Plugin" in TAKX's Plugins panel: TAKX doesn't auto-start app plugins. `preflight` now passes. On
Windows, close TAKX and copy `build/libs/plugin.com.acme.myplugin-0.1.0.jar` into its `plugins/` folder.

**5. Develop with hot reload (Linux)**

```sh
npx @takx-reactive/cli dev
```

`dev` makes TAKX load the page from Vite, so edits in `web/src` show up in the panel at once:

- It builds and installs your plugin's **dev jar** (`-PtakxReactiveDevJar=true`), which bundles the dev build of
  the runtime (`dev.atakreactive:takx-runtime-dev`, from Maven Central, or from `~/.m2` in local mode) in place of the
  release one, because a release runtime ignores dev servers. Only your plugin changes: other plugins keep their own
  runtimes, and the JavaFX host must already be installed (`install-runtime`). The jar it replaces is moved, never
  deleted.
- It rebuilds the plugin jar only when the Java side changed (`src/main/**`, the Gradle files or
  `gradle.properties`), and restarts TAKX, after asking, only for a new jar or a TAKX that wasn't started with this
  plugin's dev URL. A change under `web/` never restarts TAKX.
- It runs the project's own Vite on the dev port from `takx-reactive.json`, with `strictPort`: a taken port fails at
  once instead of moving.
- TAKX doesn't auto-start app plugins. With your agreement (asked once per project, or `--autostart`), `dev` adds one
  auto-start entry for this plugin to your ProjectData's `ProgramProperties.xml` while TAKX is stopped, after backing
  the file up (#76).

Ctrl-C stops Vite and leaves TAKX running, **with your plugin's dev jar still installed**. Put the release build back
with:

```sh
npx @takx-reactive/cli build --install
```

(`dev --restore-runtime`, which put 0.2's release runtime back, is retired: it only says so.) `dev install` builds and
installs only, `dev serve` runs Vite only. **A dev-built plugin must never be left in a fielded TAKX**: its runtime
honours the dev-server override, which lets a local server replace its bundled page, and it can open the panel test
hook. `preflight` warns about every dev-built plugin installed.

### From a checkout (contributors)

To work on takx-reactive itself, or to try an unreleased branch, build the jars into `~/.m2` and run the CLI from the
checkout. `init --local` makes a plugin that builds against those jars and a packed copy of the SDK (#71):

```sh
git clone -b release/0.3.0 https://github.com/rixau/takx-reactive.git
cd takx-reactive
./gradlew publishToMavenLocal                 # takx-bridge, takx-runtime(-dev), takx-javafx, the Gradle plugin into ~/.m2
(cd sdk && npm ci)                            # init --local packs the SDK from here
(cd cli && npm ci && npm run build)
export TAKX_REACTIVE_LOCAL=$PWD               # init's --local, for every command below
alias takx-reactive="node $PWD/cli/dist/index.cjs"
cd ..
takx-reactive init my-plugin --package com.acme.myplugin --yes
```

`init` then says `Local mode: dev.atakreactive:*:0.3.0 from ~/.m2, the SDK from web/vendor/takx-reactive-sdk-0.3.0.tgz.`
Its `settings.gradle` resolves the Gradle plugin from `~/.m2` too.
The other steps are the same, with `takx-reactive` in place of `npx @takx-reactive/cli`, except the JavaFX host: a
CLI built from a checkout pins no sha256, and a host version that isn't on Maven Central yet can't be downloaded, so
install the one you built, by hand ([Installing the JavaFX host](#installing-the-javafx-host)), from
`takx-reactive/javafx-host/build/libs/plugin.takx-reactive-javafx-1.0.0.jar` (`./gradlew :javafx-host:jar`; the
version is `javafx-host/version.txt`). A plugin scaffolded with `--local` switches
to the published packages by removing `takxReactive.mavenLocal` from `gradle.properties` and pointing
`web/package.json` at the published SDK.

<a id="installing-the-runtime"></a>

## Installing the JavaFX host

Every takx-reactive 0.3 plugin needs the JavaFX host, `plugin.takx-reactive-javafx-<host version>.jar`, in TAKX's
`plugins/` folder: one host per TAKX, shared by all of them, whatever takx-reactive version (0.3 or later) each was
built on. The runtime is not installed: each plugin carries its own. A plugin runs on any host whose API level is at
least the `TAKX-Reactive-JavaFX-Api` in its manifest ([Compatibility](#compatibility)).

**With the CLI (Linux).** The command kept its 0.2 name, `install-runtime`:

```sh
npx @takx-reactive/cli install-runtime                                    # the host version this CLI pins
npx @takx-reactive/cli install-runtime --version <hv> --sha256 <hex>      # another host version
```

- It downloads `takx-javafx-<hv>.jar` from Maven Central and checks its sha256 before anything in `plugins/` changes.
  For the host version the CLI pins, the sha256 is pinned in the released CLI. For another `--version`, it uses
  `--sha256`, or else Maven Central's `takx-javafx-<hv>.jar.sha256`, and says which. A CLI built from a checkout pins
  nothing and needs `--sha256`.
- It installs the jar as `plugin.takx-reactive-javafx-<hv>.jar` and leaves exactly one host. Other hosts, the host
  under its Maven name (`takx-javafx-*.jar`) and the runtime library under its Maven name (`takx-runtime-*.jar`) are
  moved (never deleted) to `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/`; the output names
  the folder and the commands that put them back.
- **A 0.1/0.2 shared runtime is moved aside, not kept.** `plugin.takx-reactive-runtime-*.jar` carries its own OpenJFX,
  and TAKX can't load two. Before changing anything, `install-runtime` lists the installed plugins built for it
  (they don't load on the host until they are rebuilt on 0.3) and asks. A running TAKX is stopped and restarted after
  asking, as `build --install` does. `--yes` answers both, for scripts; without a terminal the answer is no. `--json`
  prints what was downloaded, verified, installed and moved.
- On Windows it refuses and prints the steps below.

**By hand.** Close TAKX, then take the host from one of these and check its sha256:

| Source | File | sha256 |
|---|---|---|
| The [GitHub release](https://github.com/rixau/takx-reactive/releases) (0.3.0 on) | `plugin.takx-reactive-javafx-<hv>.jar`, already under the TAKX name | the release's `SHA256SUMS` |
| Maven Central, `dev/atakreactive/takx-javafx/<hv>/` | `takx-javafx-<hv>.jar` | `takx-javafx-<hv>.jar.sha256` beside it |

**From Maven Central, rename `takx-javafx-<hv>.jar` to `plugin.takx-reactive-javafx-<hv>.jar`; under any other name
TAKX cannot resolve app plugins' `@PluginDependency`.** TAKX matches `@PluginDependency("plugin.takx-reactive-javafx")`
against the start of each jar's file name. A `takx-javafx-<hv>.jar` doesn't match: TAKX loads it as a module nothing
uses (unpacking OpenJFX on every start), and, with no other host, every plugin that needs one fails (#148).

**Replace a host, never add one beside it, and take any 0.1/0.2 runtime out.** With two files that match
(`-1.0.0` beside `-1.1.0`), TAKX can't tell which one a plugin means and deploys none of the plugins that depend on it.
A `plugin.takx-reactive-runtime-*.jar` beside the host would load a second OpenJFX into the process. Move the old jars
out of `plugins/` before putting the new one in. `preflight` reports all three mistakes (`host.present`,
`host.mavenName`, `runtime.legacy`).

**Dropping jars on TAKX's map** was checked with 0.1's runtime, a library jar like the host (TAKX 5.8.0, #148), not
with the host itself: the library and the plugin dropped in one drag, or the library first, loaded without a restart;
the plugin alone, with no library, didn't start, and dropping the library afterwards didn't retry it (restart TAKX).
A drag that includes a jar TAKX already has copies nothing, and a second version makes TAKX warn "Possible
Duplicates": replace the file in `plugins/` instead of accepting it.

## Package names

The npm and Maven names don't match (#1). npm uses the
`@takx-reactive` scope. The jars use the `dev.atakreactive` Maven namespace that atak-reactive already verified, so no
new namespace was needed:

| Part | Coordinates | How a plugin uses it |
|---|---|---|
| SDK | `@takx-reactive/sdk` (npm) | dependency of the plugin's `web/` app |
| CLI | `@takx-reactive/cli` (npm) | `npx @takx-reactive/cli <command>`; the binary is `takx-reactive` |
| JavaFX host | `dev.atakreactive:takx-javafx`, its own version (`javafx-host/version.txt`, 1.0.0 first) | installed in TAKX once, as `plugin.takx-reactive-javafx-<hv>.jar` ([Installing the JavaFX host](#installing-the-javafx-host)); the plugin class declares `@PluginDependency("plugin.takx-reactive-javafx")` |
| Runtime, release build | `dev.atakreactive:takx-runtime` | bundled into the plugin jar and relocated by the Gradle plugin; never installed in TAKX |
| Runtime, dev build | `dev.atakreactive:takx-runtime-dev` | bundled **instead of** the release runtime in a dev jar (`-PtakxReactiveDevJar=true`), for `dev` and the panel test hook only |
| Bridge | `dev.atakreactive:takx-bridge` | bundled into the plugin jar and relocated with the runtime |
| Gradle plugin (published from 0.3.0) | id `dev.atakreactive.takx-reactive`, artifact `dev.atakreactive:takx-gradle-plugin` | `plugins { id 'dev.atakreactive.takx-reactive' }`; from Maven Central through its plugin marker, with `mavenCentral()` under `pluginManagement` (#267) |

**A dev jar must never be installed in a fielded TAKX.** Its runtime (`takx-runtime-dev`) honours the dev-server
override, which the release build ignores (#7), and it can open the panel test hook
(see [Testing](#end-to-end-tests-the-panel-test-hook)), which the release build doesn't contain. A dev jar's manifest
says `TAKX-Reactive-Runtime-Build: dev`, its runtime logs `DEV build` when it initialises, and `preflight` warns
about it (`plugins.devBuild`). The Gradle plugin refuses to build a release jar that contains the hook.

## React hooks

| Hook | Returns | Description |
|------|---------|-------------|
| `useMapItems(filter?)` | `MapItemData[]` | Live map items. Filter by `type`, `group`, `visible`, `meta`. |
| `useMapItem(uid)` | `MapItemData \| null` | One item by uid, live. |
| `useMapGroups()` | `MapGroupData[]` | TAKX's Explorer tree: its top-level groups, with user groups under Groups. |
| `usePluginMarkers()` | `MapItemData[]` | Items this plugin created. |
| `useSelfLocation()` | `SelfLocation \| null` | Own position, bearing, speed (m/s). |
| `useMapEvent(event)` | event payload `\| null` | Last `mapClick` (left click on the globe), `mapLongPress` (right click) or `itemSelected`. |
| `useAtakEvent(event, cb)` | `void` | Callback on each of those events. Calls the latest render's callback. |
| `useCotStream(filter?)` | `CotEventData[]` | Inbound CoT from the network, latest per uid. Type filter with a wildcard prefix (`a-f-*`). |
| `useCotEvent(cb)` | `void` | Callback for every inbound CoT. No state, no dedup. |
| `useCoordinateFormat()` | `CoordinateFormat` | TAKX's coordinate display format (`dd`, `dm`, `dms`, `mgrs`). |
| `usePreference(key)` | `[string \| null, setter]` | One preference from this plugin's own store, live. |
| `useDropdownVisible()` | `boolean` | Whether the panel is on screen. Use it to pause work when it isn't. |
| `useHostEvent(topic)` | `HostEvent \| null` | Last event on a host event bus topic. TAKX-only. |
| `useHostEventCallback(topic, cb)` | `void` | Callback on each event on a topic. TAKX-only. |
| `useTheme()` | `TakxTheme` | TAKX's look and feel as CSS variables (`--takx-color-*`, `--takx-font-*`), re-rendering when it changes. TAKX-only. |

Hooks return their empty value until the bridge arrives. The map, preference and location hooks re-read on every
`takxready` and when the panel comes back on screen: their streams skip delivery while it is hidden and re-sync
instead (your own events are queued, see [Events](#events)).

```tsx
import { addMarker, panTo, removeMarker, useMapEvent, usePluginMarkers, useSelfLocation } from '@takx-reactive/sdk';

export function Markers() {
  const self = useSelfLocation();
  const markers = usePluginMarkers();
  const click = useMapEvent('mapClick'); // a left click on the globe

  const drop = () => {
    if (!click) return;
    // Writes return "accepted", not "applied": the marker shows up in usePluginMarkers() once TAKX has added it.
    const uid = addMarker({ lat: click.lat, lng: click.lng, title: 'Waypoint', type: 'b-m-p-w' });
    if (uid === null) console.warn('TAKX refused the marker');
  };

  return (
    <div>
      <p>{self ? `${self.lat.toFixed(5)}, ${self.lng.toFixed(5)}` : 'No position yet'}</p>
      <button onClick={drop} disabled={!click}>Drop a marker at the last click</button>
      <ul>
        {markers.map((m) => (
          <li key={m.uid}>
            <button onClick={() => m.lat !== null && m.lng !== null && panTo(m.lat, m.lng, 14)}>{m.title}</button>
            <button onClick={() => removeMarker(m.uid)}>Remove</button>
          </li>
        ))}
      </ul>
    </div>
  );
}
```

## Functions

| Function | Description |
|----------|-------------|
| `addMarker(opts)` | Create a marker. Returns its uid, or `null` when TAKX refuses it (uid taken, invalid position). Options: `lat`, `lng`, `title`, `type?`, `uid?`, `iconUri?`. `iconColor?` and `group?` are accepted for API compatibility and ignored on TAKX (no icon tint; the group comes from the CoT type). |
| `updateMarker(uid, opts)` | Update title, type, position or icon. |
| `removeMarker(uid)` | Remove a marker. |
| `setMarkerIcon(uid, opts)` | Set a marker's icon. `asset://<path>` is a resource in your plugin jar. `iconColor` is ignored on TAKX. |
| `getMapItemsSnapshot()` / `getMapItem(uid)` / `getPluginMarkers()` | One-shot reads of map items. |
| `getManagedUids()` | Uids of markers this page added with `addMarker` and hasn't removed. |
| `setItemMeta(uid, key, value)` / `setItemMetaDouble` / `setItemMetaBool` | Write metadata on a map item. Keys starting `takx-reactive.` are reserved. |
| `getItemMeta(uid, key)` | Read metadata of any stored type. |
| `panTo(lat, lng, zoom?)` | Fly the camera there. `zoom` is a web map zoom level. |
| `getSelfLocation()` / `getMapCenter()` | One-shot position reads. |
| `getPreference(key)` / `setPreference(key, value)` / `removePreference(key)` | This plugin's own preference store, saved with TAKX's user preferences. Not shared with TAKX or other plugins. |
| `addShape(opts)` / `addCircle(opts)` / `addEllipse(opts)` / `addRectangle(opts)` | Create a shape. Returns its uid, or `null` when TAKX refuses it. |
| `updateShape(uid, opts)` / `removeShape(uid)` | Change or remove a shape this plugin owns. |
| `getPluginShapes()` / `getManagedShapeUids()` | Shapes this plugin created. |
| `getMapGroups()` | The Explorer tree, one-shot. |
| `createMapGroup(name)` / `removeMapGroup(name)` | Create or remove a TAKX user group. TAKX user groups are flat: a parent returns `false`. |
| `setGroupVisible(name, visible)` | Show or hide this plugin's own items in a group. TAKX groups have no visibility of their own. |
| `sendCot(event, dispatch)` | Send CoT: `'external'`, `'internal'` or `'both'`. |
| `sendCotToContacts(event, uids)` | Send CoT to specific contacts. |
| `toMGRS` / `toUTM` / `fromMGRS` / `fromUTM` | Coordinate conversions, computed in TypeScript with TAKX's strings. |
| `formatCoordinate(lat, lng)` / `getCoordinateFormat()` | Format in the user's display format. |
| `distanceTo(p1, p2)` | Distance (m) and bearing (degrees), Karney's geodesic. |
| `closeDropdown()` | Collapse the panel this page runs in. |
| `publishHostEvent(topic, payload?)` / `subscribeHostEvent` / `unsubscribeHostEvent` | The host event bus (below). TAKX-only. |
| `getTheme()` | TAKX's look and feel, one-shot. TAKX-only. |
| `getVersionInfo()` | SDK, bridge, runtime and TAKX versions, and any mismatch. TAKX-only. |
| `isSupported(method)` | Whether a bridge method is reachable, without calling it. TAKX-only. |
| `isNative()` | `true` inside TAKX once `window._takx` is there, `false` in a plain browser (where a mock answers) and in a panel without a core bridge. |
| `on(event, fn)` / `off(event, fn)` | Low-level event subscription, also for your own Java events. |

Inside TAKX, a plain function called before the bridge arrives throws `BridgeNotReadyError`, and one called in a panel
without a core bridge (custom bridges only, #188) throws `NoCoreBridgeError`; the mock answers only in a plain browser. Where a function behaves differently on TAKX, its `behaviour` entry in
[`sdk/parity-allowlist.json`](sdk/parity-allowlist.json) says how.

### The host event bus

TAKX has no Android intents, so takx-reactive replaces `sendBroadcast` and `useIntent` with a bus between plugins
(#30). A topic is `<plugin id>/<name>`. A page may publish
on its own plugin's namespace, and on another plugin's `<id>/inbox/...`; `takx/...` belongs to the runtime. Every plugin
can subscribe to every exact topic (no wildcards), so don't put secrets in a payload; `event.from` names the
publisher. Events are delivered asynchronously, to the publisher
too (`event.self`), and are queued while a panel is hidden, in order with its other events but under their own budget (see [Events](#events)). Payloads are at most 64 KiB, with rate limits per panel.
Java code publishes and subscribes through `ReactiveRuntime.hostEvents(pluginId)`.

```tsx
import { publishHostEvent, useHostEvent, useHostEventCallback } from '@takx-reactive/sdk';

// In the plugin whose id is com.acme.myplugin: publish on its own namespace...
export function PickButton({ uid }: { uid: string }) {
  return <button onClick={() => publishHostEvent('com.acme.myplugin/target-picked', { uid })}>Pick</button>;
}

// ...and in any plugin's page: listen to it. event.from is the publisher's plugin id.
export function LastPick() {
  const last = useHostEvent<{ uid: string }>('com.acme.myplugin/target-picked');
  useHostEventCallback<{ uid: string }>('com.acme.myplugin/target-picked', (e) => {
    if (!e.self) console.log(`${e.from} picked ${e.payload.uid}`);
  });
  return <span>{last ? last.payload.uid : 'nothing picked'}</span>;
}
```

### The panel and TAKX's theme

There is no back button, nav-button or drop-down sizing API on TAKX. The panel reports whether it is on screen, and the
runtime puts TAKX's look and feel on `:root` as CSS variables:

```tsx
import { useDropdownVisible, useTheme } from '@takx-reactive/sdk';

export function Panel() {
  const visible = useDropdownVisible(); // false while the panel is collapsed, off screen or paused by the plugin
  useTheme(); // re-renders when TAKX's look and feel changes
  return (
    <div style={{ background: 'var(--takx-color-background)', color: 'var(--takx-color-foreground)' }}>
      {visible ? 'On screen' : 'Hidden: events are queued until the panel is back'}
    </div>
  );
}
```

## Events

| Event | Payload | Description |
|-------|---------|-------------|
| `selfLocationChanged` | `SelfLocation` | Own position updated (coalesced to the latest fix). |
| `mapClick` | `{ lat, lng }` | Left click on the globe. |
| `mapLongPress` | `{ lat, lng }` | Right click on the globe. |
| `itemSelected` | `{ uid, type, title, lat?, lng? }` | A map item was selected, also by TAKX's own selection. |
| `mapItemsChanged` | `{ added, removed, updated }` | Map items changed. |
| `cotReceived` | `CotEventData[]` | CoT received from the network. The plugin's own internal sends never appear. |
| `dropDownVisible` | `boolean` | The panel went on or off screen. The current value is `window._takxPanel.isVisible()`. |
| `preferenceChanged` | `{ key, value }` | This plugin's preference store changed, from any writer. `value` is a string, or `null` once removed. |

Every event, these and your plugin's own (`ReactivePanel.emit`), arrives on the runtime's **event channel**: a DOM
`CustomEvent` named `takx:<event>` on `window`, with the data as `detail` (#185). `on`/`off` listen there. The channel
needs nothing from the page, so a listener added by the page's first script works, and so does one added by a bundle
that starts long after the page loaded. Events reach a page once the runtime has injected the bridge into it; one
emitted before that (before the first load finishes, or between two page loads) is dropped, and the runtime logs the
first such drop of each panel, naming the event.

The runtime also dispatches `takxready` on `window` after it injects the bridge, on every page load. A large bundle
can start after it, so check for `window._takx` at startup too (the SDK does). A panel without a core bridge (#188)
has no `window._takx`: check for `window._takxPanel` or your own bridge instead.

**While the panel is hidden** (collapsed, popped out and moving, or paused by the plugin), events are **queued, not
dropped** (#186). When it comes back, the page gets `dropDownVisible` `true`, then the queued events in the order they
were emitted, each once, before anything emitted after. The queue is bounded and belongs to the page:

- At most 256 events per panel (`ReactivePanel.builder(...).pausedQueueCapacity(n)`, up to 10 000; `0` drops them as
  0.1 did) and at most 8 MiB of them (`.pausedQueueMaxBytes(bytes)`, 1 KiB to 64 MiB; an event's size is the UTF-8 size of
  the script that delivers it: its name and JSON as escaped JS string literals, so quotes and backslashes count twice and
  `<`/`>` six times (typical JSON about 1.2–1.5× its raw size), plus about 300 bytes) (#226). When a new event doesn't fit, the oldest queued events are dropped until
  it does, each counted in `ReactivePanel.eventsDroppedWhilePaused()`; an event larger than the byte cap on its own is
  dropped and counted.
- Host events have a budget of their own: at most 128 events and 2 MiB (`.pausedHostEventBudget(count, bytes)`; count
  0 to 10 000, `0` drops them while hidden) (#226). Their overflow drops only older host events, so another plugin
  publishing a lot on a topic you subscribe to can't push your own queued events out, nor the reverse. Overflow is
  counted in the same `eventsDroppedWhilePaused()`.
- For a state-like event (sign-in status, a selection), `.latestOnlyWhilePaused("sign-in", ...)` keeps only its last
  value: a newer emit replaces the queued one. These take no capacity, count toward neither byte cap, and are never
  dropped for room.
- A page load or `destroy()` discards the queue: events queued for one page never reach the next.
- `emit(event, json, deliverIf)` asks `deliverIf` when the queue is delivered, not when it was emitted. Host events
  are queued in the same order and delivered only if the page is still subscribed.
- The built-in map item, CoT, location and preference streams don't queue: they skip delivery while hidden and the
  SDK's hooks re-read on `dropDownVisible` `true`, so they show the current state, not a replay.

### Pages without the SDK

A page that doesn't load `@takx-reactive/sdk` (a UI shared with an ATAK plugin, say, that only talks to its own
custom bridges) needs four things. Moving a 0.1 page: [`docs/migrating-0.1-to-0.2.md`](docs/migrating-0.1-to-0.2.md).

- **Events:** listen on the channel. `ReactivePanel.emit("sign-in", json)` in Java is
  `window.addEventListener('takx:sign-in', (e) => use(e.detail))` in the page. No global to define first. If the page
  also defines `window.__atakBridge.emit` (0.1 pages had to), it still gets each event there too, once.
- **Bridges:** `window._takx` (if the panel has a core bridge, #188), `window._takxPanel` and your custom bridges are
  injected after the page's load event, then `takxready` is dispatched. Wait for it before the first bridge call, and check whether the bridge is already
  there at startup, because a bundle can start after `takxready`:
  ```js
  function whenBridges(fn) {
    if (window._myBridge) fn(); else window.addEventListener('takxready', fn, { once: true });
  }
  ```
  The bridges can't come earlier: JavaFX gives the runtime no point between the new page's window being created and its
  first script running (a `setMember` on the earliest notification it has is gone by the time the page's scripts run),
  so `takxready` is the contract (#185).
- **Am I in TAKX?** Synchronously, from the first script: `navigator.userAgent.includes('TakxReactive/')`. The runtime
  sets the user agent (`ReactivePanel.USER_AGENT_TOKEN`, `TakxReactive/<runtime version>`) before the page loads, so it
  is there before any bridge. Use it to choose a code path (TAKX or ATAK or a browser), then wait for the bridges as
  above.
- **Visibility:** `visibilitychange` never fires in a TAKX panel. Listen for `takx:dropDownVisible` (`true`/`false`) and
  read the current value with `window._takxPanel.isVisible()`. Read it after the listener is added, in the same task
  or later (and again on `takxready` if `_takxPanel` wasn't there yet): an event sent before the listener existed is
  not repeated. In React, a value read during the first render and a listener added in `useEffect` leave a gap, since
  the effect runs in a later task, at startup sometimes seconds later; read again in the effect (#361). Events emitted
  while the panel is hidden are queued and arrive right after `dropDownVisible` `true` (see above), so the page doesn't
  need to re-read its state.

## Custom bridges

Your plugin's own Java logic reaches the page through custom bridges: any object of a named public class, registered
under a name of your choice (#10). The page calls the methods you mark `@BridgeMethod`
(`dev.atakreactive.takx.runtime.BridgeMethod`), and only those, on the JavaFX thread (#187), or off it with
`@BridgeMethod(async = true)`, which gives the page a `Promise` (#189, below); Java pushes events back with
`ReactivePanel.emit`.

**Example: a track simulator.** Java side:

```java
package com.acme.myplugin;

import dev.atakreactive.takx.runtime.BridgeMethod;
import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The page sees it as window._trackSim, with only the @BridgeMethod methods. A named public class. */
public final class TrackSimBridge
{
    private final Map<String, String> tracks = new ConcurrentHashMap<>(); // uid -> track as JSON
    private volatile ReactivePanel panel;

    void attach(ReactivePanel panel)
    {
        this.panel = panel;
    }

    /** Called by the page, on the JavaFX thread. */
    @BridgeMethod
    public String getTracks()
    {
        return "[" + String.join(",", tracks.values()) + "]";
    }

    /** Called by the page, on the JavaFX thread. Returns the new track's uid. */
    @BridgeMethod
    public String startTrack(int altitude)
    {
        final String uid = UUID.randomUUID().toString();
        update(uid, altitude);
        return uid;
    }

    /**
     * Your simulation calls this from any thread: emit() queues to the JavaFX thread and returns at once. Not marked,
     * so the page can't call it, even if you make it public.
     */
    void update(String uid, int altitude)
    {
        final String json = "{\"uid\":\"" + uid + "\",\"altitude\":" + altitude + "}";
        tracks.put(uid, json);
        final ReactivePanel p = panel;
        if (p != null) p.emit("trackUpdated", json);
    }
}
```

Register it next to the core bridge, where the scaffolded plugin class builds its panel (on the EDT):

```java
final TrackSimBridge trackSim = new TrackSimBridge();
panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .bridge(new TakxBridge(programEnvironment))     // window._takx, what @takx-reactive/sdk calls
        .addBridge("_trackSim", trackSim)               // window._trackSim
        .build();
trackSim.attach(panel);
```

**Custom bridges only.** The core bridge is optional (#188). A page that reaches your plugin only through its own
bridges, and doesn't use the SDK's map, marker, CoT or preference functions, should leave it out, so a page
compromised through content it renders can't drop markers or send CoT either:

```java
panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .addBridge("_trackSim", trackSim)               // window._trackSim; there is no window._takx
        .build();
```

The page then has no `window._takx` at all. It still gets `window._takxPanel`, its custom bridges before `takxready`,
and every `ReactivePanel.emit` event on the channel. What it loses: the SDK's host functions and hooks (they throw
`NoCoreBridgeError` or return their empty values), the host event bus, and the SDK/bridge version comparison in the
page (`getVersionInfo`). The bridge and the runtime in your jar are still one version: the Gradle plugin checks that
when it builds the jar (see "The Java side").

React side:

```tsx
import { useEffect, useState } from 'react';
import { off, on } from '@takx-reactive/sdk';

interface Track {
  uid: string;
  altitude: number;
}

declare global {
  interface Window {
    _trackSim?: { getTracks(): string; startTrack(altitude: number): string };
  }
}

function useTracks(): Track[] {
  const [tracks, setTracks] = useState<Track[]>([]);

  useEffect(() => {
    // window._trackSim arrives with window._takx, on every page load, before the takxready event.
    const load = () => setTracks(window._trackSim ? (JSON.parse(window._trackSim.getTracks()) as Track[]) : []);
    const onUpdate = (t: Track) => setTracks((prev) => [...prev.filter((x) => x.uid !== t.uid), t]);
    load();
    window.addEventListener('takxready', load);
    on<Track>('trackUpdated', onUpdate);
    return () => {
      window.removeEventListener('takxready', load);
      off<Track>('trackUpdated', onUpdate);
    };
  }, []);

  return tracks;
}

export function TrackSim() {
  const tracks = useTracks();
  return (
    <div>
      <button onClick={() => window._trackSim?.startTrack(5000)}>Start a track</button>
      {tracks.map((t) => (
        <div key={t.uid}>
          {t.uid}: {t.altitude} m
        </div>
      ))}
    </div>
  );
}
```

Rules (#10):
- The name is always the one you give; it is never derived from the class. It must be a JS identifier, not a browser
  global and not reserved: `_takx`, `_takxPanel`, `_atak`, `__atakBridge` and anything starting `_takx`, `__takx` or
  `__atak`. A bad or duplicate name throws from `addBridge`.
- No anonymous classes or lambdas: TAKX's plugin indexer refuses some of them.
- Custom bridges arrive with `window._takx` and `window._takxPanel` (without a core bridge, with `_takxPanel` alone),
  after the page's load event and before `takxready`, never before the page's first script (JavaFX allows no earlier
  injection, #185). See "Pages without the SDK".
- **The page can call only methods marked `@BridgeMethod`** (#187, like Android's `@JavascriptInterface`). The page
  never gets your object: `window.<name>` is a frozen JS object with one function per marked method. Unmarked public
  methods, public fields and everything from `Object` (`getClass()` included) are out of its reach, and a Java
  exception reaches it as a JS `Error` whose message is the exception's `toString()`.
  - A marked method must be public and not static; it may be inherited, or a default method of an interface. A mark on
    an interface or superclass method covers the methods that implement or override it. Two marked methods with one
    name (overloads) are refused.
  - Parameters: `String`, the primitives and their boxes, `Number`, `Object`, `JSObject`; results: those, `void` and
    `char` (sent as a one-character string). Pass structure as JSON text. A method declared to return any other Java
    type is refused when you register the bridge, and an `Object` result that is another Java object throws in the
    page: the page never holds a live Java object. Arguments convert as they did in 0.1 (a call with the wrong
    number of arguments returns `undefined` without calling Java).
  - A bridge with no marked method logs a warning naming it when the panel is built, and every panel logs each
    bridge with the methods its page can call at its first page load. `BridgeMethods.exposedBy(MyBridge.class)` lists
    them, for a unit test against your page's contract.
- Still expose a small facade, not a manager: every marked method is page API.
- Touch TAKX's API from the EDT. **The EDT must never wait on the JavaFX thread**: that is the one way this design
  deadlocks.

### Async methods: network I/O and anything else that can block

A synchronous bridge method runs on the JavaFX thread, and there is one for the whole of TAKX: while it runs, **every
plugin's panel** stops rendering and taking input. Never do network I/O, file I/O of unknown size, or anything that
waits in one. Never call `java.awt.Desktop` or `Toolkit` from one either: on Linux they can take TAKX's global AWT
lock and freeze all of TAKX (#147). Mark such a method `@BridgeMethod(async = true)` (#189):

```java
public final class StoreApi
{
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** Runs on the plugin's bridge threads; the page gets a Promise of the JSON text. */
    @BridgeMethod(async = true)                       // default timeout: 30 s
    public String listPlugins(String query) throws Exception
    {
        final HttpRequest req = HttpRequest.newBuilder(URI.create(BASE + "/plugins?q=" + encode(query)))
                .timeout(Duration.ofSeconds(20)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
    }

    @BridgeMethod(async = true, timeoutMillis = 120_000)   // a long download: its own timeout
    public String install(String id) throws Exception { ... }
}
```

```ts
declare global {
  interface Window {
    _store?: { listPlugins(query: string): Promise<string>; install(id: string): Promise<string> };
  }
}
const plugins = JSON.parse(await window._store!.listPlugins('maps'));
```

`AsyncBridgeMethod<Args, Result>` in `@takx-reactive/sdk` types such a function.

- The page's function returns a `Promise` at once. The arguments are converted on the JavaFX thread, as for a
  synchronous call; the method runs on your plugin's **bridge executor**: daemon threads named
  `takx-reactive-<plugin id>-bridge-N`, at most 4 per plugin, shared by its panels, shut down when its last panel is
  destroyed. Never on the JavaFX thread or the EDT, so one plugin's slow call never stalls another's panel.
- The promise resolves with the return value, converted as for a synchronous call (`void`: `undefined`), or rejects
  with a JS `Error` whose message is what a synchronous call would throw (the exception's `toString()`). No Java object
  reaches the page.
- **Timeout:** 30 s by default (`BridgeMethod.DEFAULT_TIMEOUT_MILLIS`), `timeoutMillis` per method (up to 10 min). A
  call that runs longer rejects with `"<bridge>.<method> timed out after N ms"`, is logged with your plugin and the
  method, and its thread is interrupted; whatever it returns later is dropped. Give your own I/O shorter timeouts, so
  your error reaches the page rather than the generic one.
- A result reaches only the page that made the call. If the page reloaded or navigated, or the panel was destroyed,
  it is dropped, and calls still running are interrupted. While the panel is **hidden (paused)**, the result waits
  with its events and arrives when the panel is shown again (#186), so a hidden page's promises settle on show.
- At most 64 calls may be pending per page (running, waiting for a thread, or waiting for the panel to be shown); one
  more rejects at once, as does a call when the plugin's executor already has 256 waiting.
- An async method can't take or return a `JSObject` (only the JavaFX thread may use one): pass JSON text.
- Inside it, post JavaFX work with `panel.runOnFxLater(...)` (never waits) and Swing or TAKX work with
  `SwingUtilities.invokeLater`. It may wait on the EDT (`invokeAndWait`); the EDT must never wait on it.
- `BridgeMethods.asyncBy(MyBridge.class)` lists a bridge's async methods, for a unit test.

0.1's idiom (start a worker thread, return at once, answer with `ReactivePanel.emit`) still works, and is still right
for state other views listen to; for a request and its answer, an async method is simpler.

### Synchronous methods: short, no AWT, no blocking I/O

A synchronous bridge method holds the one JavaFX thread of all of TAKX: every plugin's panel stops rendering and taking
input until it returns. Keep it to work that takes microseconds (read a field, build a small JSON string). Anything that
can wait (network, files of unknown size, a lock another thread holds, a process) goes in an async method (above).

**Never call AWT from a synchronous bridge method**: not `java.awt.Desktop`, `Toolkit` or `JOptionPane`, and nothing
else that takes the AWT lock or waits for the EDT. On Linux, `Desktop.browse` holds the global AWT lock around a native
call that can hang; TAKX's EDT then parks on that lock and all of TAKX freezes, not just your panel (#147). To open a URL
in the system browser, start the platform's opener as a process, off the JavaFX thread (an async method, or your own
thread), with the URL as one argument and never through a shell:

```java
@BridgeMethod(async = true)
public boolean openUrl(String url) throws Exception
{
    final URI uri = URI.create(url);                  // check it: http(s) only, your own hosts
    if (!uri.getScheme().matches("https?")) throw new IllegalArgumentException("not http(s): " + url);
    final String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    final List<List<String>> openers = os.contains("win") ? List.of(List.of("rundll32", "url.dll,FileProtocolHandler"))
            : os.contains("mac") ? List.of(List.of("open"))
            : Stream.of(System.getenv("BROWSER"), "xdg-open", "gio open").filter(Objects::nonNull)
                    .map(c -> List.of(c.split(" "))).toList();
    for (List<String> opener : openers)                // next opener on a quick nonzero exit (xdg-open: 3 or 4)
    {
        final List<String> cmd = new ArrayList<>(opener);
        cmd.add(uri.toString());
        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(2, TimeUnit.SECONDS) || p.exitValue() == 0) return true;
    }
    return false;
}
```

(`rundll32 url.dll,FileProtocolHandler`, not `cmd /c start`, whose shell splits the URL at `&`.)

**The slow-call watchdog** (#190) shows in TAKX's log when a synchronous call held the JavaFX thread too long:

- A call that took **250 ms** or more logs a warning when it returns, naming your plugin, the bridge, the method and
  the duration (`[takx-reactive] my-plugin: slow synchronous bridge call _api.load took 412 ms on JavaFX Application
  Thread ...`). At most one warning per method per minute; the next one says how many slow calls it left out.
- A call still running after **3 s** is reported while it runs, once, from the watchdog's own thread, with the stacks
  of the JavaFX thread and the EDT, so a call that never returns still leaves a trace of where it is stuck. Its end is
  logged too, if it comes.
- The log never holds arguments or results: names and durations only. The timing costs a fast call about 40 ns
  (a page-to-Java call costs about 5 µs); the watchdog never waits on the JavaFX thread or the EDT.
- The core bridge (`window._takx`) is timed too. Its reads (the SDK's `useSelfLocation`, `usePreference`, ...) run on
  the EDT and wait for it up to 2 s on the JavaFX thread, so a slow `_takx.getSelfLocation` means TAKX's EDT was busy
  or blocked, not your page.
- Thresholds are JVM system properties (milliseconds; `0` turns that part off): `takx.reactive.slowCall.warnMillis`
  (250), `takx.reactive.slowCall.hangMillis` (3000) and `takx.reactive.slowCall.logIntervalMillis` (60000). They are read
  once, when the first panel's bridges are created.

### Serving resources the plugin fetches

A page can't load anything from another origin (the CSP), and a credential must never reach the page. To show an
image (or a font, a document, JSON) that your plugin has to fetch with its own session, give the panel a **route**: a
handler for a path prefix on the panel's own asset server (#227). The page loads it with a plain relative URL, the
browser does the rest, and the bytes never cross the bridge as base64:

```java
panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .addBridge("_api", apiBridge)
        .addRoute("/x/icon/", req -> {                       // a route thread: may block, never the FX thread or EDT
            if (!req.path().matches("[0-9]{1,9}")) return RouteResponse.notFound(); // the page's input: validate it
            final byte[] png = api.fetchIcon(req.path());   // with the plugin's credential, in Java
            return png == null ? RouteResponse.notFound() : RouteResponse.ok("image/png", png);
        })
        .build();
```

```tsx
<img src={`x/icon/${app.id}`} alt="" />  {/* relative to index.html: http://127.0.0.1:<port>/<session token>/x/icon/42 */}
```

- **The credential stays in Java.** The page only sees the response bytes; the handler gets the method, the path below
  the prefix (decoded and checked like the bundle's file paths) and the raw query, never the page's headers.
- **Same security as the bundle.** Routes answer only behind the asset server's session token (other local processes
  get `403`), `GET` and `HEAD` only (`405` otherwise), and the page's CSP doesn't change (`img-src 'self'` already
  covers it). A handler returns a status, a content type and bytes (`RouteResponse`): it can't set headers, redirect
  (`3xx`), or serve JavaScript or WebAssembly (each a `500`, logged), and a body is at most 16 MiB.
- **A route never becomes a page with your bridges.** Route responses carry a stricter policy (`sandbox`,
  `script-src 'none'`): an HTML or SVG document from a route opened in an `<iframe>` runs no script and has an opaque
  origin, the navigation lock refuses to open a route as the panel's page, and the bridges are never injected into
  one. Use routes for images, styles, fonts, media and data the page fetches, not for pages.
- **Bounded, off the shared threads.** Handlers run on the asset server's own route threads
  (`takx-reactive-<plugin id>-route-N`, 4 of them, 32 requests waiting at most; one more gets `503`), never on the
  JavaFX thread, the EDT or the threads serving your bundle, so a slow upstream never stalls `index.html` or another
  plugin. A handler gets 10 s by default (`addRoute(prefix, handler, Duration)` sets 1 ms to 2 min), then the page
  gets `504` and the thread is interrupted; an exception is a `500`. Each is logged with the plugin and prefix, the
  session token redacted and the query never logged.
- **Prefixes** start and end with `/` (`/x/`, `/icons/v1/`), segments of `[A-Za-z0-9._-]`, not `/` and nothing under
  `/__takx`. The longest prefix wins, and a route wins over bundle files under its prefix.
- **Lifetime.** Panels with the same web root share an asset server, so a route serves all their pages while the panel
  that added it lives; two such panels may add one prefix only with the same handler object. When the panel is
  destroyed its routes go, and the server (kept for the TAKX run so the origin stays) holds no handler of a stopped
  plugin.
- **Under `takx-reactive dev`** the page comes from Vite, so the same relative URL goes to Vite. `dev` (and
  `dev serve`) add a small proxy to Vite for that (#230): requests under your route prefixes are forwarded to the
  panel's asset server, token added, and its answer (status, type, the route's policy) is passed back unchanged, so the
  page's code is the same in dev and in a release build. The dev runtime tells the proxy where the asset server is each
  time the panel loads a page from Vite (`POST /__takx-reactive/routes`, from TAKX to Vite on loopback); the token stays
  in the `dev` process's memory, never in a file, a log (four characters at most) or the page. Under dev, routes are
  reachable without the token by local processes through Vite, as the dev page and its sources are; a release runtime
  never takes a dev URL and never sends this. Routes must be relative to the page at Vite's root (`base: './'`, as the
  scaffold has it). A plain `vite` without the CLI doesn't know the routes: the runtime logs that it answered 404.

## Embedded views

0.3.0 has no counterpart of atak-reactive's `ReactiveWebView` example: the example plugin has no `Embedded` page. The
supported path is `ReactivePanel` docked with `ReactiveDocking.dock`, as the scaffold does. `ReactivePanel` is a Swing
`JPanel`, and it pauses and resumes itself whenever it leaves or returns to the screen, but placing it inside your own
Swing layout isn't covered by any example or check in 0.3.0.

## The Java side

An app plugin bundles its own runtime and bridge, relocated, and no JavaFX: JavaFX comes from the JavaFX host,
installed once in TAKX's `plugins/`. The plugin class declares `@PluginDependency("plugin.takx-reactive-javafx")` and
creates a `ReactivePanel` on the EDT. Your code imports `dev.atakreactive.takx.runtime.*` and
`dev.atakreactive.takx.bridge.*`; the Gradle plugin rewrites those references to the plugin's own package when it
builds the jar. The scaffold's plugin class does this:

```java
// start(), on the EDT
panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .bridge(new TakxBridge(programEnvironment))
        .build();
ReactiveDocking.dock(uiSpaceManager, panel, TITLE, icon);   // pinned, docked on the right

// stop(), on the EDT
uiSpaceManager.removeComponent(panel);
panel.destroy();
```

- **The core bridge is optional** (#188). `.bridge(new TakxBridge(programEnvironment))` is `window._takx`, what
  `@takx-reactive/sdk` calls: the map, markers, CoT, preferences and the host event bus. A page that needs only your
  own bridges leaves it out and gets none of that API:

  ```java
  panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
          .addBridge("_auth", authBridge)       // window._auth
          .addBridge("_api", apiBridge)         // window._api
          .build();                             // no window._takx
  ```

  Without it the page still gets `window._takxPanel`, its custom bridges, `takxready` and every event; it has no
  `window._takx` at all (not an empty object). The SDK's host functions throw `NoCoreBridgeError` there and its hooks
  return their empty values, so use the SDK only for its events (`on`/`off`) and pure helpers in such a page, or none
  of it. A panel with no bridge at all is allowed too. The bridge and the runtime your plugin bundles are always one
  version: the Gradle plugin fails the build otherwise. A jar not built by the Gradle plugin that pairs them wrongly
  shows a version error page that says to rebuild the plugin.
- **The JavaFX host's API level.** Your runtime copy checks the installed host when the first panel is built. A host
  older than the API level in your manifest (`TAKX-Reactive-JavaFX-Api`) shows "JavaFX host too old: needs API N,
  installed M, run `takx-reactive install-runtime`" in place of your page; `ReactivePanel.hostProblem()` returns the
  same text (null when the panel runs). A missing host, or another plugin already holding your plugin id in this
  TAKX, throws `IllegalStateException` (#304).
- **The plugin id** passed to `builder` keys the page's origin and its WebView storage
  (`<ProjectData>/takx-reactive/<id>/`). `localStorage` survives plugin stop/start and TAKX restarts, and plugins never
  share it. Changing the id starts with empty storage.
- **Lifecycle** (#8): leaving the screen pauses the panel
  (page kept, your events queued until it is back, [Events](#events), #186); only the plugin destroys it. `panel.pause()` / `panel.resume()` hold it paused.
  `destroy()` is EDT-only and idempotent.
- **Docking during TAKX's startup** (#333): TAKX starts app plugins before it loads its docking layout, and that load
  can take a panel docked just before it out of the dock. For a pinned panel, `ReactiveDocking.dock` puts it back
  (TAKX's log: `panel re-docked: TAKX took it out of its dock before it settled …`). It watches only until the panel
  settles: one EDT turn after it is placed (a load that drops it is normally queued by then; if TAKX queues it later,
  the panel falls back to its dock button). After a re-dock, it settles in
  TAKX's main window, in another window than the re-dock's, or once it has stayed in the re-dock's window for one
  more EDT turn (#351). From then on a collapse, close or removal is left alone. A re-dock brings the panel to the
  front of its dock side, as its dock did, so in the first seconds it can cover another panel on that side shown after
  the dock (#353; startup only, cosmetic: the dock button brings that one back). A test that shows a panel right after
  startup waits first until no panel is `dockGuarded` in `takx-reactive hook panels` (dev runtime) and nothing has
  moved for a moment, as the Arsenal-shaped fixture's e2e does. Remove and `destroy()` a panel in
  the same EDT task, as the scaffold's `stop()` does. An unpinned panel isn't covered: its dock button brings it
  back.
- **Gradle:** the takx-reactive Gradle plugin (`dev.atakreactive.takx-reactive`) adds `takx-runtime` (or
  `takx-runtime-dev` for a dev jar) and `takx-bridge` at `takxReactive.version` (0.3.0 or later), bundles them into the
  jar relocated into `takxr.<plugin id, with . and - as _>`, and checks the result, in a scaffold or any other build
  (`takxReactive { pluginId, webDir, webDist, ... }` for another layout). Don't declare the runtime or the bridge
  yourself: as `implementation` or `runtimeOnly` they fail the build. See
  [docs/building.md](docs/building.md#the-takx-reactive-gradle-plugin).

The runtime locks the panel down (#7):
- **Build the bundle with relative URLs (Vite `base: './'`).** Every request must carry the asset server's per-session
  token as its first path segment, so root-absolute URLs (`/assets/...`, Vite's default) get 403. The scaffold sets it
  and `preflight` checks it. **Blank panel?** A bundle built with Vite's default `base: '/'` loads its HTML and then
  nothing: its scripts and styles are 403. TAKX's log then names the cause, once per plugin (#264):
  `asset server <id>: GET /assets/index-….js without the session token -> 403 (1 refused so far); root-absolute URL:
  the page was built with an absolute base; build it with Vite `base: './'` …`. Set `base: './'` in `vite.config` and
  rebuild. A 403 without that hint is a request that isn't one of the bundle's files (another local process, for
  example).
- The asset server listens on 127.0.0.1 only and answers 403 to any request without the token.
- The page can't navigate, redirect, post forms or open windows outside its own origin. External links are blocked,
  not opened in a browser.
- A CSP limits scripts, styles, fetch/XHR and frames to the page's origin, with no inline or `eval`'d scripts (inline
  styles are allowed). One known gap is recorded in #7.
- `ReactivePanel.pageUrl()` contains the token: log `origin()` instead.

## Installing plugins from a plugin

A plugin that installs or updates plugins (a store) does it with `dev.atakreactive.takx.runtime.TakxPlugins`
([#229](https://github.com/rixau/takx-reactive/issues/229), [#153](https://github.com/rixau/takx-reactive/issues/153)),
which ships in the runtime: no reflection into TAKX in your plugin. It has three methods:

| Method | What |
|---|---|
| `TakxPlugins.ownJar(MyPlugin.class)` | `Optional<Path>`: the jar your plugin runs from (for updating yourself) |
| `TakxPlugins.deployedJars()` | `List<Path>`: every jar TAKX has deployed, the JavaFX host's and yours included |
| `TakxPlugins.load(jar, timeout)` | hot-loads jars you put in TAKX's `plugins/` folder, through TAKX's own load call; a `LoadResult` |

A store's install, as an async bridge method ([Async methods](#async-methods-network-io-and-anything-else-that-can-block)):

```java
private static final Pattern JAR_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*\\.jar");
private static final long TIMEOUT_MS = 120_000, MARGIN_MS = 15_000;

@BridgeMethod(async = true, timeoutMillis = TIMEOUT_MS)
public String install(String catalogId) throws Exception
{
    final long started = System.nanoTime();
    final Entry e = catalog.get(catalogId);                        // the page names an entry, never a path or URL
    // The catalog is downloaded too: its file name must be a plain jar name that stays in plugins/.
    final Path plugins = Path.of(System.getProperty("user.dir"), "plugins").toRealPath();
    final Path jar = plugins.resolve(e.fileName());
    if (!JAR_NAME.matcher(e.fileName()).matches() || !plugins.equals(jar.getParent()))
        throw new IllegalArgumentException("not a plain jar name: " + e.fileName());
    final boolean wrote = downloadVerified(e, plugins.resolve("." + e.fileName() + ".part"), jar);
    // Wait for TAKX only for what is left of this method's timeout after the download, minus a margin.
    final long left = TIMEOUT_MS - MARGIN_MS - (System.nanoTime() - started) / 1_000_000;
    if (left < 1_000)
    {
        if (wrote) Files.delete(jar);
        throw new TimeoutException("no time left to ask TAKX");
    }
    final TakxPlugins.LoadResult r = TakxPlugins.load(jar, Duration.ofMillis(left));
    if (r.status() == TakxPlugins.Status.PENDING)
    {
        // later() completes on the EDT: hand the follow-up to a thread of your own
        r.later().thenAcceptAsync(fin -> panel.emit("store-install", toJson(e, settle(e, jar, wrote, fin))), storeExecutor);
        return toJson(e, r);
    }
    return toJson(e, settle(e, jar, wrote, r));
}

/** Never deletes a jar this call didn't write: an install of something already installed must leave it alone. */
private TakxPlugins.LoadResult settle(Entry e, Path jar, boolean wrote, TakxPlugins.LoadResult r)
{
    switch (r.status())
    {
        case LOADED_STARTED, LOADED_NOT_STARTED, LOADED -> record(e, jar);   // your own record of what you installed
        case REFUSED, FAILED -> { if (wrote) deleteQuietly(jar); }           // else TAKX loads it at its next start
        case RESTART_REQUIRED -> replaceAtRestart(e, jar, wrote);            // see "Replacing, not adding"
        default -> { }
    }
    return r;
}

/**
 * Downloads to {@code part}, checks the sha256, moves it to {@code jar}; true if it wrote {@code jar}. A file already
 * there with the same bytes: false, nothing written (load then says what TAKX has, e.g. REFUSED "already loaded").
 * One with other bytes: an IOException, before any load. Synchronized, and {@code part} is created new: of two
 * installs of the same plugin at once (a double click), the second finds the first's jar and writes nothing.
 */
private synchronized boolean downloadVerified(Entry e, Path part, Path jar) throws IOException
{
    if (Files.exists(jar, LinkOption.NOFOLLOW_LINKS))
    {
        if (Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS) && e.sha256().equals(sha256(jar))) return false;
        throw new IOException(jar.getFileName() + " is already in plugins/ with other bytes: not replaced");
    }
    try
    {
        try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW))
        {
            download(e.url(), out);                                // your HTTP client, with its own timeouts
        }
        if (!e.sha256().equals(sha256(part))) throw new IOException("sha256 mismatch: " + e.fileName());
        Files.move(part, jar, StandardCopyOption.ATOMIC_MOVE);
        return true;
    } finally
    {
        Files.deleteIfExists(part);
    }
}
```

A jar that `load` refused or failed to deploy is still in `plugins/`, and TAKX would load it at its next start with
nothing in your record: delete it, as `settle` does, unless you keep it on purpose for the restart and record that.
But **never delete a jar this call didn't write**: installing a plugin that is already installed finds the same bytes
there, writes nothing, and gets `REFUSED` ("already loaded"); deleting then would remove the
person's installed plugin at TAKX's next start.

**Where plugins live.** TAKX loads plugins from `plugins/` under its working directory (`System.getProperty("user.dir")`).
`load` takes only regular `.jar` files directly in that folder (no symbolic links), compared by real path. Write a
download next to it under a name that doesn't end in `.jar`, check it, and move it into place.

**Threads.** Every method throws `IllegalStateException` on the EDT and on the JavaFX thread. Never call them from a
synchronous bridge method, which runs on the JavaFX thread. An async bridge method is the place, or a thread of
your own. `deployedJars` and `load` wait for TAKX's lookups on the EDT, at most 5 s each
(`TakxPlugins.EdtTimeoutException` after that). While `load` waits, don't hold a lock that the EDT or your Swing code
needs, and don't wait on the EDT for its result.

**TAKX's dialog.** For a new app plugin that has no auto-start preference, TAKX 5.8.0 shows a modal dialog (title
`Input`) with the text `New App Plugin(s) added - Do you want to start these plugin(s):` and the new apps' names below
it, and the buttons Yes, No and Close. TAKX's load call returns only once someone answers it. What that means for
you:

- `load` blocks the calling thread until the dialog is answered or your `timeout` passes. From an async bridge
  method that is one of your plugin's 4 bridge threads. Give it at most what is left of the method's `timeoutMillis`
  after the download and the check, minus a margin (as the example does), or download before you start counting.
  Otherwise the page's promise times out while `load` still waits, and the result `load` returns then reaches no one.
- When your `timeout` passes first, you get `PENDING` and the dialog stays open: nothing cancels it. The final result
  arrives through `result.later()`, which completes on the EDT, so hand any further work (including another
  `TakxPlugins` call) to your own thread.
- One load runs at a time. A second one waits for the first for at most its own timeout, then is `REFUSED`.
- `TakxPlugins` never answers, skips or suppresses the dialog and never writes TAKX's auto-start preferences. The
  person decides. A "no" (or Close) leaves the plugin deployed but not running; they can start it later from TAKX's
  Plugins panel.
- TAKX doesn't remember a plugin started from this dialog across a restart; only its auto-start preferences do
  ([#76](https://github.com/rixau/takx-reactive/issues/76)). After a restart the person starts it again.

**The result.** `r.status()`, with `r.reason()`, `r.jars()` (each jar's path, its sha256 and whether TAKX deployed it)
and `r.apps()` (the app plugins it added, and whether each runs):

| Status | Means |
|---|---|
| `LOADED_STARTED` | Deployed, and every app plugin it added runs (the person said yes) |
| `LOADED_NOT_STARTED` | Deployed, but an app plugin it added doesn't run (the person said no, or it failed to start) |
| `LOADED` | Deployed, and it added no app plugin (a library), or TAKX's app list couldn't be read |
| `PENDING` | Your timeout passed first; the dialog may still be open. See `later()` |
| `REFUSED` | Refused before TAKX was called; see the reason |
| `RESTART_REQUIRED` | A version of the module is already loaded: the jar takes effect after TAKX restarts. TAKX wasn't called |
| `FAILED` | TAKX was called (or its internals were missing) and didn't deploy every jar; see the reason and TAKX's log |

**What `load` refuses** (`REFUSED`, without calling TAKX): a path that isn't a regular `.jar` directly in
`plugins/`; a takx-reactive runtime that no plugin build relocated, by name (`plugin.takx-reactive-runtime*`,
`takx-runtime*`) or by content (a class under `dev/atakreactive/takx/runtime/`, whatever the jar is called): a 0.1/0.2
shared runtime would bring a second OpenJFX into TAKX (rebuild its plugins on 0.3), and the 0.3 runtime library isn't
a TAKX plugin; the JavaFX host, by name (`plugin.takx-reactive-javafx*`, `takx-javafx-<v>.jar`) or by content
(installed with [`install-runtime`](#installing-the-javafx-host) and a TAKX restart); more than 32 jars or more
than **256 MiB** in one load (`MAX_JARS`, `MAX_LOAD_BYTES`: each jar is hashed again on the EDT right before TAKX
reads it, and TAKX's window doesn't respond meanwhile; split it, or leave the jars in `plugins/` for TAKX's next start); a jar whose bytes changed
after the check; and a jar whose module name is prefix-ambiguous with a deployed module's or another jar's in the
same call (next paragraph). Every load is logged with the calling class, each jar's name and sha256, and the outcome.

**Replacing, not adding.** TAKX names a jar's module after its file name up to the first `-<digit>`
(`plugin.acme-maps-2.1.0.jar` is `plugin.acme-maps`), and `@PluginDependency` matches module names by prefix. Two
versions side by side in `plugins/` are ambiguous ([#148](https://github.com/rixau/takx-reactive/issues/148)): replace
the file, never add a second one beside it. And TAKX can't unload a module, so a new version of a loaded module can't
be hot-loaded. `load` answers `RESTART_REQUIRED` and leaves TAKX alone: move the old jar out of `plugins/` and ask the
person to restart TAKX, or it finds both at its next start. If you can't (you have no record of installing the old
jar, or the move fails), take the new jar back out of `plugins/` and tell the person the update didn't happen; never
leave both. **On Windows** the move usually fails while TAKX runs, since a jar it loaded is locked: keep the new jar
outside `plugins/` and swap the two before TAKX's next start (or ask the person to do it with TAKX closed).

**Updating yourself.** The same, with `ownJar`: write the new jar to `plugins/` under its new name, move or delete
the jar `ownJar` names (on Linux; on Windows, see above), and ask for a restart. `load` of your own new version is
`RESTART_REQUIRED`.

**Keep your own record.** A plugin's `family` is free text its vendor writes, so a jar that declares the family you
are installing doesn't prove it is the older version of yours: TAKX's own plugins and hand-installed ones can share
it. Record what you installed (file name and sha256) and only ever remove a jar you have a record of; never delete
a jar the current install didn't write.

**Security.** The store, not the runtime, is responsible for what it downloads: check a checksum or signature you
trust before you write a jar to `plugins/`, and before `load`. Never let the page choose a jar path, a URL to download
from, or whether to load: `TakxPlugins` has no bridge methods on purpose, and your bridge should take a catalog entry
and decide the rest itself. Java plugins share one JVM, so none of this is a sandbox against a hostile plugin.

**When TAKX changes.** TAKX's plugin module manager isn't public API. If what `TakxPlugins` uses is missing,
`deployedJars` and `load` fail closed (`TakxPlugins.InternalsMissingException`, or `FAILED`, naming what's missing);
`ownJar` still answers from the class's code source. Each plugin bundles its own runtime, so a fix reaches a plugin
when it is rebuilt on the runtime that has it.

**Tested end to end.** The [Arsenal-shaped fixture](fixtures/arsenal-shaped/README.md) is a store: it installs small
app plugins it carries through `TakxPlugins` from an async bridge method. Its e2e checks answer TAKX's dialog through
the [panel test hook](#end-to-end-tests-the-panel-test-hook) (Yes, No, too late for the caller's timeout) and update a
loaded plugin. They run in an isolated session's copy of TAKX ([#231](https://github.com/rixau/takx-reactive/issues/231)).
Moving from your own reflection: [docs/migrating-0.1-to-0.2.md](docs/migrating-0.1-to-0.2.md#installing-and-updating-plugins-from-a-plugin-153).

## Differences from atak-reactive

The SDK keeps `@atak-reactive/sdk`'s export names and signatures wherever TAKX supports the feature. CI's parity check
compares the two SDKs' type declarations and fails on any difference that
[`sdk/parity-allowlist.json`](sdk/parity-allowlist.json) doesn't explain
(#31); `cd sdk && npm run parity -- --list` prints
them all.

- **`window._takx`, not `window._atak`.** The SDK reads only `_takx`. Events come on the runtime's own channel
  (`takx:<name>` events on `window`, #185), not through atak-reactive's `window.__atakBridge`; `on`/`off` work unchanged,
  and the SDK keeps `window.__atakBridge.emit` as a shim for code that calls it.
- **Android-only exports are removed, not stubbed:** intents (`sendBroadcast`, `registerAction`,
  `unregisterAction`, `useIntent`, `useIntentCallback`), the back button (`useBackHandler`), ATAK's nav buttons
  (`setNavVisible`, `getNavVisible`, `useNavVisible`), and the `dropDownClose` event. Code that uses them doesn't
  compile against `@takx-reactive/sdk`, so you see what to port.
- **The host event bus** replaces intents (above). It has no ATAK counterpart yet.
- **Deferred, not exported in 0.3.0:** map routes and navigation (not the same as a panel's
  [plugin routes](#serving-resources-the-plugin-fetches)), geofences, chat, contacts (out of the MVP), and the radial
  menu and drop-down sizing (TAKX has the APIs, but they weren't in the MVP list).
- **A shared JavaFX host.** On ATAK, Android supplies the WebView. On TAKX, JavaFX lives in the JavaFX host,
  `plugin.takx-reactive-javafx`, installed once per TAKX; each plugin bundles its own runtime on top of it.
- **The write contract.** As on ATAK, writes return when TAKX has **accepted** them, not when it has applied them.
  Async variants that confirm the write aren't in 0.3.0 either. (Async *custom* bridge methods are, #189.)
- **Custom bridges are registered by name** (`addBridge(name, object)`). atak-reactive derived the name from the
  class, which minification broke.
- **TAKX-only additions:** `getVersionInfo`, `isSupported`, the `BridgeUnavailableError` family (with
  `NoCoreBridgeError`, #188), `AsyncBridgeMethod` (#189), the theme
  (`useTheme`, `getTheme`, `THEME_TOKENS`), and `on`/`off` overloads for your own Java events.
- **Behaviour differences** for ported functions are recorded per export in the allowlist's `behaviour` entries.
  Preferences, for example, are the plugin's own store, `mapLongPress` is a right click, and coordinate strings match
  TAKX's.

## Architecture

```
React hooks (useMapItems, useCotStream, useHostEvent, ...)
    ↕ subscribe/notify
Stores (mapItemStore, cotStore: in-memory cache, fan-out)
    ↕ on/off events
window._takx (calls)  ←→  takx:<name> events on window             [JavaFX WebView]
    ↕ reads run on the EDT while JavaFX waits (with a timeout); writes are queued to the EDT
Bridge (takx-bridge, in each app plugin's jar)
    ↕ TAKX plugin API, on the EDT
TAKX 5.8 (map, CoT, preferences, UI space manager)
```

What runs where in one TAKX process:

```
TAKX JVM
├── plugin.takx-reactive-javafx-<hv>.jar   JavaFX host, one per TAKX: OpenJFX 21, the once-per-process setup,
│                                          console routing, navigation hook, host event routing, plugin-id claims
├── plugin.com.acme.a-1.0.0.jar            app plugin on takx-reactive 0.3.x: its code, its web/ bundle, and
│     takxr.com_acme_a.runtime / .bridge   its own runtime and bridge (ReactivePanel, asset server, injection, lockdown)
└── plugin.com.acme.b-2.4.0.jar            another app plugin, on another 0.3+ version: its own copy, same host
      takxr.com_acme_b.runtime / .bridge
```

Repository layout:

| Path | What | Built with |
|---|---|---|
| `javafx-host/` | The JavaFX host (`takx-javafx`, `plugin.takx-reactive-javafx`), with OpenJFX 21 under `lib/` in its jar; its own version in `javafx-host/version.txt` | Gradle |
| `runtime/` | The runtime library (`takx-runtime`, `takx-runtime-dev`), bundled into each plugin | Gradle |
| `lib/` | Bridge jar (`takx-bridge`), bundled into each plugin | Gradle |
| `sdk/` | `@takx-reactive/sdk` | npm (tsup, vitest) |
| `cli/` | `@takx-reactive/cli` | npm (tsup, vitest) |
| `gradle-plugin/` | The takx-reactive Gradle plugin (`dev.atakreactive.takx-reactive`) | Gradle (`java-gradle-plugin`, TestKit) |
| `example/` | Example TAKX plugin: Home, Map, Settings, Events and Test pages (and Perf in perf builds), React app in `example/web/` | Gradle, npm |
| `fixtures/arsenal-shaped/` | A test plugin shaped like a third-party one, built outside the scaffold ([its README](fixtures/arsenal-shaped/README.md)) | its own Gradle build, npm |
| `fixtures/multi-version/` | Two plugins on different runtime versions in one TAKX, for CI ([its README](fixtures/multi-version/README.md)) | its own Gradle builds |
| `spec/` | The behaviour contract the bridge and SDK are tested against | |
| `scripts/` | TAKX sessions, release and license checks ([`scripts/README.md`](scripts/README.md)) | |
| `docs/` | Building, releasing, performance, the migration guides (0.1 → 0.2, and Moving to 0.3), the Windows smoke test | |

`version.txt` sets the version of `lib`, `runtime`, `gradle-plugin`, `sdk` and `cli` in lockstep. `javafx-host/version.txt`
is the JavaFX host's own, bumped only when its jar's bytes change ([docs/releasing.md](docs/releasing.md#when-the-javafx-host-needs-a-version-bump-356)).
`example/version.txt` is the example plugin's own.

## Performance

Measured on a release build of `release/0.1.0` in TAKX 5.8.0 on a Linux desktop, against a native Swing `JTable`
panel doing the same job, and again on 0.3.0 on a private Xvfb display with atak-reactive's bridge stress cases added
([0.3.0, measured](docs/perf.md#030-measured-382); [against atak-reactive](docs/perf.md#takx-against-atak-reactive)).
The full method, tables and caveats are in [docs/perf.md](docs/perf.md). Its summary:

- **Latency.** A React panel shows a map change **about 75–100 ms later than a native Swing `JTable` does**: 178 ms
  against 105 ms on a quiet map, and 205 ms against 106 ms with 500 items moving at 1 Hz (mean, send to painted on
  screen). Both panels wait the same ~103 ms for the bridge's batching. The rest of React's figure is WebKit (React's
  commit, then the page's next frames) and the JavaFX-to-Swing hop. React's figure may be up to one JavaFX pulse
  (~17 ms) too high.
- **CPU.** Showing the React panel costs TAKX about **3, 14, 26 and 64 points of one core** with 0, 100, 250 and 500
  moving items. The native panel costs about **0, 7, 7 and 14**. These are means of per-repetition differences, with a
  spread of 2–16 points. The Perf page renders one DOM row per item and re-renders the whole list on every batch;
  a virtualized list wasn't measured.
- **Memory.** Showing either panel adds about **2 MB of Java heap** (React) or less than 1 MB (native). The extra RSS is
  too noisy to measure at these sizes.
- **Leaks.** Over 5 runs in one TAKX process, the Java heap grew a steady **~0.7 MB per run** and didn't level off.
  RSS outside the heap grew unevenly (+91, +11, +37, +5 MB per run). No growth above the harness's thresholds was
  found. 0.3.0 shows the same ~0.7 MB per run, and a 6-minute soak at 500 moving items kept the heap after a GC flat.
- **Under stress (0.3.0).** The 300 ms batch deadline paces delivery as in atak-reactive (latency 216, 290 and 367 ms
  at a 150, 300 and 500 ms deadline, 100 items @ 1 Hz); TAKX ingested 2000 moving items a second with no backlog and
  no probe coalesced away; a bulk removal of 500 items reaches the page as one batch; a hidden panel gets its whole
  backlog on show; a page reload never moves the stream's subscriber count.
- **Startup.** The JavaFX host jar is **86 MB** (in 0.1, the runtime jar was; it holds the same OpenJFX). JavaFX copies **108 MiB** of native libraries into `~/.openjfx/cache`.
  Loading them takes **about 0.5 s the first time TAKX opens a React panel, and about 0.9 s on every later start**:
  the cache makes later starts slower, because OpenJFX hashes the cached copy to check it.

Not covered: Windows and macOS, and the one-off cost of loading JavaFX and WebKit into TAKX. On the private display
TAKX renders its map in software, so 0.3.0's CPU figures can't resolve a panel's cost below about 30 points.
The harness is in `example/` ([example/PERF.md](example/PERF.md)).

## Known risks

- **0.1 plugins don't run on 0.3, and the other way round.** There is no compatibility with the 0.1/0.2 shared
  runtime (#298): a 0.1 plugin needs that runtime, which can't be installed beside the JavaFX host (two OpenJFX in
  one process), so every takx-reactive plugin on a TAKX has to be rebuilt on 0.3 or later before the host goes in.
  `install-runtime` moves the old runtime aside and `preflight` names the plugins still built for it.
- **Each plugin carries its own runtime.** A runtime fix reaches a plugin only when that plugin is rebuilt on a
  takx-reactive version that has it; installing a newer host doesn't change the plugins' runtimes. What every plugin
  shares is the host's once-per-process setup (the WebKit settings, console routing, the navigation hook, host event
  routing), so a host bug affects them all, and a host change is a host version bump
  ([docs/releasing.md](docs/releasing.md#when-the-javafx-host-needs-a-version-bump-356)). The host's API only ever
  grows (a signature test guards it); a plugin built against a higher API level than the installed host shows the
  "JavaFX host too old" page until the host is updated.
- **Size.** The JavaFX host jar is 86 MB (OpenJFX for Linux and Windows), and JavaFX unpacks 108 MiB of native
  libraries into `~/.openjfx/cache`, which stays on disk. Each plugin jar also carries its relocated runtime and
  bridge (a scaffolded plugin's release jar is 582 KB).
- **JavaFX 21 is the ceiling** until TAKX moves to Java 21: no WebGL, and no WebSockets for app code. Hot reload
  works around the WebSockets gap with long-polling; your app can't use WebSockets.
- **The HTTP/2 loader flag is process-wide.** The runtime turns off JavaFX WebKit's HTTP/2 loader for the whole TAKX
  process, so any other plugin's JavaFX WebView gets HTTP/1.1 too
  (#6).
- **Two plugins bundling their own JavaFX would likely clash.** That is inferred, not tested, and it is why the JavaFX
  host exists and the Gradle plugin refuses to bundle JavaFX. `preflight` reports other plugins that bundle it.
- **OpenJFX internals.** The navigation lock uses a private WebKit hook (a test fails if an OpenJFX upgrade changes
  it; release builds refuse to show the page without it), and the runtime works around an OpenJFX 21.0.5 crash on
  destroy (#119).
- **Pop-out snaps back.** The scaffold docks panels pinned (flap mode collapsed around clicks in the WebView). A
  pinned panel that is popped out goes back into the dock on the first click that moves focus to it, about 100 ms
  later. The cause is TAKX's handling of every pinned panel, not JavaFX
  (#8); 0.3.0 doesn't work around it. Unpin the panel
  first to pop it out.
- **A panel can come forward once during TAKX's startup.** TAKX starts app plugins before it loads its docking layout,
  and that load can take a pinned panel out of its dock; `ReactiveDocking.dock` puts it back (#333, #351). The re-dock
  brings the panel to the front of its dock side, as its dock did, so in the first seconds after startup it can cover
  another panel on that side that was shown after it (#353). It is cosmetic and only at startup: the dock button brings
  the other panel back. A test that shows a panel right after startup waits until no panel is `dockGuarded` in
  `takx-reactive hook panels` (see [The Java side](#the-java-side)).
- **HiDPI is a page zoom.** When TAKX is scaled by its look and feel (GNOME at 200%: FlatLaf's 2x, Java2D at 1x),
  the runtime zooms the WebView by FlatLaf's scale, so text and layout match TAKX and stay crisp.
  `window.devicePixelRatio` and `resolution` media queries follow JavaFX's own GTK scale, not the zoom: 2 on GNOME at
  200% (right), but 1 with only `-Dflatlaf.uiScale=2`, where bitmaps picked by `srcset` or `image-set` come in at 1x
  and are upscaled. `-Dtakx.reactive.zoom.<plugin id>=1.5` overrides the zoom for one
  plugin. Tested on Linux (GNOME/X11 at 200%, `-Dflatlaf.uiScale`, `GDK_SCALE`, `-Dsun.java2d.uiScale`); Windows
  scaling is untested (#155).
- **Writes are "accepted", not "applied"**, as on ATAK. A page that reads right after writing may see the old value.
- **`localStorage` written in roughly the last second before TAKX exits can be lost**: WebKit flushes it on a timer.
- **CPU under load** (above): at 500 moving items the React panel costs TAKX about 64 points of one core, against
  about 14 for a native table.

## The example plugin

`example/` is a TAKX plugin built on takx-reactive, to try the SDK by hand and to copy from: its pages are short, use
only `@takx-reactive/sdk` exports and colour everything with the `--takx-*` theme tokens
(`example/web/src/pages/`). Build it with `./gradlew :example:jar` and install
`example/build/libs/plugin.takx-reactive-example-0.3.0.jar` (the example's own version, `example/version.txt`) beside
the JavaFX host ([Installing the JavaFX host](#installing-the-javafx-host); `./gradlew :javafx-host:jar` builds it, and
each pull request's example preview has both jars). The example bundles its own runtime, relocated into
`takxr.takx_reactive_example` (#309). Then start "TAKX Reactive Example" (app type `takx-reactive Example`) in TAKX's
Plugins panel.

**From Arsenal C2.** `publish-example.yml` publishes the example jar to [Arsenal C2](https://arsenalc2.com) (AC2) as
the TAKX plugin `dev.atakreactive.takx.example`, in the `user_rixau` namespace: each same-repo pull request to `alpha`,
a pull request that bumps `example/version.txt` to `rc`, and the bumped version on `main` to `release`
(#156). Install it with AC2's TAKX client, once the
owner has shared it with you or made a channel public; members of the namespace can also download the jar from the
portal and drop it on TAKX's map. Remove a hand-installed `plugin.takx-reactive-example-*.jar` first: the client
won't replace a jar it didn't install.

**The JavaFX host comes from AC2 itself** (#380). The example needs the host in TAKX, which finds it by its file name
(`plugin.takx-reactive-javafx-<hv>.jar`). AC2 reserves that name to its platform namespace and publishes the host
itself (JAMMS-US/arsenal-c2#402, #451); its TAKX client installs it with the example. The workflow never uploads the
host: before a real push it checks that AC2 offers the host at `javafx-host/version.txt`'s version, and if it doesn't,
an `alpha` or `rc` upload is a dry run with a notice and a `release` upload stops. A TAKX that didn't get the host from
AC2 needs it installed as [Installing the JavaFX host](#installing-the-javafx-host) says.
- **A TAKX that runs plugins built on takx-reactive 0.1 or 0.2** (an AC2 TAKX client built before 0.3, for example)
  has the old shared runtime installed. The 0.3 example can't run beside it: the runtime has to go, and those plugins
  need rebuilding on 0.3 first (`takx-reactive preflight` shows what is installed).

![The example's Map page docked in TAKX, after the demo checks dropped a marker and drew a circle](docs/images/example-map-page.png)

*The Map page in TAKX's dark look and feel, from a `--checks demo` session on its private display.*

| Page | What to try | SDK used |
|---|---|---|
| **Home** | The connection and every version, TAKX's self location, the last map click and the selected item. | `getVersionInfo`, `useSelfLocation`, `useMapEvent`, `formatCoordinate` |
| **Map** | Drop a named marker at self or at the last map click, draw a circle around self, list the plugin's own markers and shapes with Go To and Remove, **Remove all of mine**, hide or show the plugin's markers in TAKX's `Friendly` group, create or remove a map group of the plugin's own (it stays empty). | `addMarker`, `addCircle`, `useMapItems`, `panTo`, `removeMarker`, `removeShape`, `getPluginMarkers`, `getPluginShapes`, `setGroupVisible`, `createMapGroup`, `removeMapGroup`, `useMapGroups` |
| **Settings** | Write a string, a number and a boolean preference and see what TAKX stored; reset them. | `usePreference`, `removePreference` |
| **Events** | Publish on the plugin's own inbox (`takx-reactive-example/inbox/demo`) and see each message come back with its sender; a swatch for each theme token that follows TAKX's look and feel live. | `publishHostEvent`, `useHostEventCallback`, `useTheme`, `THEME_TOKENS` |
| **Test** | Run every SDK check against TAKX ("The Test page" below). | all of it |

The demos act only on items the example created: the bridge refuses to remove another plugin's or TAKX's items, and
**Remove all of mine** removes what the bridge lists as the plugin's (`getPluginMarkers`, `getPluginShapes`). Nothing
they make outlives TAKX, apart from the Settings page's keys: markers, non-archived shapes and the group go with the
panel. Before TAKX injects the bridge (`takxready`), or on a bridge without a method a page needs, a page shows why
instead of its controls. TAKX 5.8 files a marker under the Explorer group of its CoT type, and `addMarker`'s `group`
has no effect, so the Map page's Hide/Show acts on `Friendly`, where its `a-f-G` markers are, and changes only the
plugin's own markers there. Its button follows the markers' real visibility. The group the page creates stays empty,
since no call puts an item into a group, and the page says so
(#47).

The `demo` check set drives these pages headlessly, through their own buttons, and checks each result against TAKX
itself ([scripts/README.md](scripts/README.md#the-example-plugins-demo-pages---checks-demo)); `cd example/web && npm
test` runs their component tests against the SDK's mock bridge.

## Testing

```sh
# Unit tests (no TAKX)
(cd sdk && npm ci && npm test)               # vitest
(cd cli && npm ci && npm run typecheck && npm test)
./gradlew build                              # javafx-host, lib, runtime, gradle-plugin and example; the host's and the
                                             # runtime's JavaFX tests need a display: xvfb-run -a ./gradlew build

# SDK API parity against @atak-reactive/sdk
(cd sdk && npm run build && npm run parity)
```

**The Test page.** The example plugin carries atak-reactive's Test page, ported. It runs the spec's checks for every
feature the SDK exports against TAKX itself, reading TAKX's own state as ground truth. Open the example in TAKX and use its
Test page, or run it headless through `scripts/takx-session.sh` (example in
[docs/building.md](docs/building.md#testing-in-takx)).

**`scripts/takx-session.sh`** is the only way this repo's tooling runs TAKX, always on a throw-away ProjectData and a
private X display (install Xvfb: `sudo apt install xvfb`). An **isolated session** (`--isolated`, the default to
reach for, #150) runs its own copy of the install beside your TAKX, which it never stops: its own home, ProjectData,
temp dir and display, no fixed network ports, up to three at once. A classic session takes a lock, stops your TAKX,
runs on the install itself with `plugins/` restored afterwards, and restarts your TAKX. A plugin of your own can use
it for its e2e tests the same way (`--jar`, `--app`, `--hand-over`). See [scripts/README.md](scripts/README.md).

### End-to-end tests: the panel test hook

A test outside TAKX can list a TAKX's takx-reactive panels and run script in, read and click them, with no test code
in the plugin under test, through the **panel test hook** of the dev runtime (`takx-runtime-dev`, [#150](https://github.com/rixau/takx-reactive/issues/150)),
which a plugin's dev jar bundles (`-PtakxReactiveDevJar=true`, what `takx-reactive dev` builds).

- **Asking for it.** Start TAKX with `TAKX_REACTIVE_TEST_HOOK=<dir>` in its environment (or
  `-Dtakx.reactive.testHook=<dir>`). `scripts/takx-session.sh` does that for the TAKX it starts and passes the same
  variable to `--cmd` and `--hand-over` commands. Each plugin bundles its own copy of the runtime, and each dev copy
  opens its own hook in `<dir>/plugins/<plugin id>/`, named for the plugin of its first panel
  ([#306](https://github.com/rixau/takx-reactive/issues/306)), so two dev-built plugins in one TAKX never share a
  socket and a hook sees only its own plugin's panels. The runtime creates `<dir>`, `<dir>/plugins` and its plugin's
  directory (mode 700) if needed, or refuses one that isn't yours or is open to others, and puts a Unix socket
  (`hook.sock`, 0600) and `hook.json` (0600: plugin, socket path, a random token for this TAKX start, pid) in it. It
  never removes a socket another hook still listens on. No TCP port; every request carries the token. Linux only. A
  Unix socket's path is limited to 107 bytes: when the `hook.sock` path is longer, the socket goes in a new private directory
  (`takx-hook-<n>`, 700) under `$XDG_RUNTIME_DIR` or `/tmp`, which `hook.json` names and which is removed on exit. If
  none can be made, `hook.json` holds the `error` instead and the CLI reports it at once
  ([#172](https://github.com/rixau/takx-reactive/issues/172)).
- **A release-built plugin's runtime refuses it**: it logs `TAKX_REACTIVE_TEST_HOOK is set but this runtime is a release build` and
  opens nothing. The hook's code isn't in the release jar at all (the build checks that).
- **Using it.** `takx-reactive hook <op>` (the CLI) finds every hook under the variable's directory (or
  `--hook <dir>`), waits for the one it needs while TAKX starts, and prints the answer's value as JSON. A panel's
  request goes to its plugin's hook (a plugin no hook has is `no-panel` at the deadline; one two hooks have is
  `ambiguous-hook`: pass `--hook <dir>/plugins/<id>`); `panels` lists every hook's panels; `ping` prints every hook's
  answer (`ping <plugin>`: that plugin's); `dialogs` and `answer` go through any one hook, since the dialogs are
  TAKX's:

  ```sh
  takx-reactive hook panels                                         # [{plugin, panel, loaded, location, ...}]
  takx-reactive hook wait my-plugin --selector '#app' --timeout 120000
  takx-reactive hook eval my-plugin/web 'return document.title'     # a function body; a promise is awaited
  takx-reactive hook click my-plugin '#save'                        # element.click(), after waiting for it
  takx-reactive hook text my-plugin '#status' --raw
  takx-reactive hook fill my-plugin '#name' 'Alice'                  # works with React's controlled inputs
  takx-reactive hook screenshot my-plugin shot.png
  takx-reactive hook hide my-plugin                                 # collapse to its dock button: paused
  takx-reactive hook show my-plugin                                 # bring it back: resumed
  takx-reactive hook dialogs                                        # open modal dialogs: [{id, title, text, buttons}]
  takx-reactive hook answer Yes --text 'start these plugin(s)'      # waits for the dialog, presses Yes
  ```

  Panels are named by plugin id and panel name, as `ReactivePanel` knows them (`builder(owner, ...)`, `panelName(...)`,
  default the web root); the panel can be left out when the plugin has one. `hide` and `show`
  ([#205](https://github.com/rixau/takx-reactive/issues/205)) do what a click on TAKX's dock does
  (`IUISpaceManager.hideComponent`/`showComponent` on the EDT, for a panel docked with `ReactiveDocking`) and answer once
  the panel reports paused or resumed and has settled; an answer that reached the deadline before settling says
  `settled: false` and exits 1 unless `--allow-unsettled`
  ([#213](https://github.com/rixau/takx-reactive/issues/213)); `panels` shows each panel's `paused` state. `dialogs`
  and `answer` ([#228](https://github.com/rixau/takx-reactive/issues/228)) list TAKX's (or a plugin's) open modal Swing
  dialogs, such as the "start these plugins?" dialog TAKX shows when a plugin installs another, and press a button of
  one, so a test can install a plugin end to end; the hook never answers a dialog by itself. Page work runs on the JavaFX thread,
  never the EDT (which gets only `hide`'s and `show`'s dock calls and the dialog operations' reads and presses, never waiting on anything), and every request has a timeout (default 30 s, at most 120 s), so a hung page is a test failure
  (`fx-thread-timeout`, `timeout`), not a hung test. Exit codes: 0, 1 (the operation failed; its error code on stderr),
  2 (no hook answered). The wire protocol (one JSON line each way) is in
  [scripts/README.md](scripts/README.md#the-panel-test-hook-150).
- **Example.** `example/e2e/run-hook-e2e.sh` runs the example's dev jar and the JavaFX host in an isolated session and
  drives the example only through the hook (`example/e2e/hook-e2e.mjs`); `--release` checks that the release jar's
  runtime refuses it.
- **A plugin built outside the scaffold.** [fixtures/arsenal-shaped/](fixtures/arsenal-shaped/README.md) is a test
  plugin shaped like a real third-party one (#184): its own Gradle build with the Gradle plugin, a web app in
  another directory with custom bridges only and no SDK, network I/O on loopback, driven only through the hook
  (`fixtures/arsenal-shaped/e2e/run.sh`).
- **Two plugins on different runtime versions.** [fixtures/multi-version/](fixtures/multi-version/README.md) runs two
  dev-built plugins, one on this checkout's runtime and one on a pinned earlier 0.3 commit's, in one isolated TAKX
  with only the JavaFX host (#312): both opening orders and both at once, host events between them, each page's
  console lines attributed to its plugin, stop and restart of one, and HiDPI.

**Windows.** [docs/windows-smoke-test.md](docs/windows-smoke-test.md) is the kit for running the Test page in TAKX on
Windows (`scripts/windows-smoke.ps1`).

## Compatibility

- **TAKX 5.8.x only.** CI compiles against TAKX 5.8.0's jars. Other TAKX versions are after the MVP
  (#1).
- **Plugins on different versions share one TAKX** (from 0.3, #298). Each plugin carries its own runtime and bridge,
  one version, checked when it is built, so two plugins on different takx-reactive versions (0.3 or later) run side by
  side. What a plugin needs from TAKX is the JavaFX host at an API level of at least its `TAKX-Reactive-JavaFX-Api`;
  the host's API only grows, so the newest host runs every 0.3+ plugin. An older host shows "JavaFX host too old" in
  place of the page, and `preflight` (`host.api`) and `build --install` say so first. CI checks two plugins on
  different runtime code in one TAKX ([fixtures/multi-version](fixtures/multi-version/README.md), #312); the second
  is a pinned earlier 0.3 commit until a second 0.3.x release exists.
- **0.1 and 0.2 plugins:** not compatible with 0.3 (#298). They need the old shared runtime, which can't share a TAKX
  with the host; rebuild them on 0.3 ([0.1 → 0.2](docs/migrating-0.1-to-0.2.md) for a 0.1 plugin, then
  [Moving to 0.3](docs/migrating-to-0.3.md)). `install-runtime` and `preflight` list the installed plugins still built
  for 0.1/0.2. The SDK and the bridge ship in the same plugin, and the SDK warns once if their versions differ.
- **Linux:** tested in TAKX 5.8.0 on Linux x64, through the example's Test page.
- **Windows:** the JavaFX host carries JavaFX for Linux and Windows x64
  (#102). CI
  runs the host's and the runtime's tests, and the CLI's `init`, `build` and `preflight`, on Windows. **Nobody has run it in a real
  TAKX on Windows yet**: that is the owner's smoke test ([#113](https://github.com/rixau/takx-reactive/issues/113)). `dev`, `build --install`,
  and `install-runtime` are **Linux only** in 0.3.0 and refuse on Windows (#107), and so is the panel test hook. Windows on ARM
  isn't supported.
- **macOS:** not tested.
- JDK 17+, Node.js 22+, React 18+ (the scaffold uses React 19).

## Building, releasing and contributing

- **Building from source**, using the jars from a checkout in a plugin outside the repo, and CI:
  [docs/building.md](docs/building.md).
- **Building a plugin outside the scaffold** (a monorepo, another layout): apply the Gradle plugin and set
  `takxReactive { pluginId, webDir, webDist, ... }`
  ([docs/building.md](docs/building.md#the-takx-reactive-gradle-plugin)); the
  [Arsenal-shaped fixture](fixtures/arsenal-shaped/README.md) is built that way. A build without the Gradle plugin
  would have to bundle and relocate the runtime and the bridge itself, which isn't supported from 0.3 on.
- **Releasing:** [docs/releasing.md](docs/releasing.md). `publish.yml` publishes the jars to Maven Central (the JavaFX
  host only when Central doesn't hold its version yet), then the npm packages, then the tag; only the owner can start
  a real run, which publishes without an approval step, and pull requests that touch the publishing files run it as
  a dry run (#104).
- **Release assets:** from 0.3.0 a GitHub release carries the JavaFX host under the name TAKX needs
  (`plugin.takx-reactive-javafx-<hv>.jar`), the SDK and CLI tarballs, and their `SHA256SUMS`. The runtime and the
  bridge are libraries each plugin bundles, so they are on Maven Central only, no longer release assets (#311). The
  0.1.0 and 0.1.1 releases keep what they had.
- **Example previews:** `publish-example.yml` builds the example jar and the JavaFX host for pull requests that
  touch them, as a workflow artifact and a pre-release `example-preview-pr<N>`, replaced on each push and deleted when
  the PR closes (#105). A push to `main` by the owner that bumps `example/version.txt` creates the release
  `example-v<version>` by itself, as `publish.yml` does for the libraries; anyone else's bump only builds, and the
  owner can then run `publish-example.yml` on `main` with dry-run off. A version is released once.
  The same workflow publishes the example jar to Arsenal C2 (`alpha`, `rc`, `release`, as atak-reactive does) once the
  `ARSENAL_TOKEN` secret exists (#156), once Arsenal C2 offers the JavaFX host the example needs; until then they are
  dry runs, and a release stops ([The example plugin](#the-example-plugin)).
- **Decisions:** each significant choice is explained in the issue or pull request that made it (the `#N` references throughout).
- Work for 0.3.0 targets the `release/0.3.0` branch; the roadmap is [#318](https://github.com/rixau/takx-reactive/issues/318).

## License

This repository is split by component:

- **Java side (`lib/`, `runtime/`, `javafx-host/`, `example/`, published as `dev.atakreactive:takx-bridge`,
  `takx-runtime`, `takx-runtime-dev` and `takx-javafx`)**: **GPLv3** (see [LICENSE](LICENSE)). This is the project's
  choice, matching atak-reactive; it isn't something TAKX requires. A plugin built with takx-reactive carries the
  bridge and the runtime in its jar, so it is a GPLv3 work: if you distribute that plugin, its Corresponding Source
  must be available under GPLv3.
- **CLI (`@takx-reactive/cli`) and TypeScript SDK (`@takx-reactive/sdk`)**: **MIT** (see [cli/LICENSE](cli/LICENSE),
  [sdk/LICENSE](sdk/LICENSE)). These don't touch TAKX's Java side and can be reused freely.
- **Gradle plugin (`gradle-plugin/`, `dev.atakreactive:takx-gradle-plugin`)**: **MIT**, the CLI's licence (`license.txt`'s
  `cli=`; its jar carries `cli/LICENSE`): build tooling, like the CLI.

The JavaFX host jar bundles OpenJFX and its native libraries under their own licences; their notices are in the jar
under `META-INF/` (`THIRD-PARTY-NOTICES`, `legal/openjfx/`). How each component's licence is set and checked:
#109.

*Not affiliated with or endorsed by the TAK Product Center or the U.S. Government. "TAK" and "TAKX" are used only to
describe compatibility.*
