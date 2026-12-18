# Migrating from 0.1 to 0.2

What changes for a plugin built on takx-reactive 0.1 when it moves to 0.2: the breaking changes first, each with what
to do. Every section names the issue that made the change.

## Events come on the runtime's own channel, not `window.__atakBridge` (#185)

**What changed.** In 0.1 the runtime delivered `ReactivePanel.emit(name, json)` by calling
`window.__atakBridge.emit(name, data)`, a global only the SDK defined, so a page without the SDK lost every event with
no trace (#146). In 0.2 the runtime dispatches every event as a DOM `CustomEvent` named `takx:<name>` on `window`, with
the data as `detail`. The page doesn't need to define anything for it, and a listener works whether it was added by the
page's first script or by a bundle that starts after `takxready`. An event emitted while no page holds the bridge
(before the first load, between loads) is still dropped, and the runtime now logs the first such drop of each panel.

**Pages that use `@takx-reactive/sdk`:** nothing to do. `on`/`off` and every hook listen on the channel.
`window.__atakBridge.emit(name, data)` still exists as a shim that re-dispatches on the channel, so code that calls it
to simulate an event keeps working.

**Pages that defined `window.__atakBridge` themselves** (the 0.1 workaround for pages without the SDK):

- It keeps working: the runtime still calls a page's own `window.__atakBridge.emit` for every event, once, after the
  channel's dispatch. Nothing is delivered twice to it.
- To move to the supported channel, delete the global and listen on `window` instead:

  ```js
  // 0.1
  window.__atakBridge = window.__atakBridge || {
    emit: (name, data) => window.dispatchEvent(new CustomEvent(name, { detail: data })),
  };
  window.addEventListener('sign-in', (e) => show(e.detail));

  // 0.2
  window.addEventListener('takx:sign-in', (e) => show(e.detail));
  ```

  It no longer has to run before anything else: the channel exists without it.
- Don't keep both a page-defined `__atakBridge` that re-dispatches and a `takx:` listener for the same event: the page
  would get the event once from each.
- A page-defined `__atakBridge` that re-dispatches on the channel itself must set `_takxShim: true` on the object, or
  the runtime calls it as well as dispatching, and channel listeners get the event twice.
- **A page or library that wraps the SDK's `__atakBridge`** (`const prev = window.__atakBridge; window.__atakBridge =
  { emit(n, d) { prev.emit(n, d); /* own handling */ } }`, the shape of #146's workaround when it ran after the SDK)
  works: its own handling gets each event once, and the SDK's listeners get it once. The runtime sets
  `window.__takxDelivering` to the event's name while it calls the wrapper, and the SDK's shim ignores a call for that
  same event then, since the runtime has already dispatched it on the channel. A call for another event goes through,
  so a wrapper that maps `a` to `b` (`if (n === 'a') prev.emit('b', d)`) still delivers `b` once. A shim of your own
  that re-dispatches on the channel should do the same (or carry `_takxShim: true`). The wrapper can simply be deleted
  once the page listens on `takx:` events.
- **Delayed forwarding is not covered.** A wrapper that forwards later (`setTimeout(() => prev.emit(n, d))`, or after
  an `await`) calls the shim after the runtime's call has returned and the guard is cleared, so the SDK's listeners get
  that event twice: once from the runtime, once from the wrapper. Forward synchronously, or drop the forwarding (the
  SDK already gets every event on the channel) and keep only the wrapper's own handling.

**Telling that the page runs inside TAKX.** Synchronously, from the page's first script:
`navigator.userAgent.includes('TakxReactive/')`. Use it instead of a build-time flag per host. The bridges themselves
still arrive after the page's load event: wait for `takxready`, or find them already there (README, "Pages without the
SDK").

**Panel visibility.** `visibilitychange` never fires in a TAKX panel: listen for `takx:dropDownVisible` and read
`window._takxPanel.isVisible()`.

## Events emitted while the panel is hidden are queued, not dropped (#186)

**What changed.** In 0.1 every event emitted while the panel was paused (collapsed to its dock button, moving into a
pop-out window, or paused by the plugin with `ReactivePanel.pause()`) was dropped, so a page had to re-read its state
on `dropDownVisible` `true` or show stale data (#146). In 0.2 those events are queued and delivered when the panel comes
back: first `dropDownVisible` `true`, then the queued events in emit order, each once. Host events are queued the same
way. The queue is bounded (256 events by default; the oldest is dropped when it is full) and belongs to the page: a
page load or `destroy()` discards it. The built-in map item, CoT, location and preference streams are unchanged: they
still skip delivery while hidden, and the SDK's hooks still re-read on `dropDownVisible` `true`.

**What a page may now see that it didn't.** Events it used to miss: right after `dropDownVisible` `true`, a burst of
everything emitted while it was hidden.

- A page that re-reads its state on `dropDownVisible` `true` keeps working. It may now also get the queued events after
  the re-read; for state-like events that is the same value again. If your handler isn't idempotent (it appends to a
  list, counts, plays a sound, shows a toast per event), check that it copes with the burst, or drop the re-read and
  rely on the events.
- A page that never re-read (the bug #146 describes) now shows the current state without changes.

**What a plugin can tune** on `ReactivePanel.builder(...)`:

- `.latestOnlyWhilePaused("sign-in", "selection")`: for state-like events, keep only the last value while hidden, so the
  page gets one current value instead of every intermediate one. Recommended for any event whose last value is all
  that matters.
- `.pausedQueueCapacity(n)`: the bound for the other events (0 to 10 000). `.pausedQueueCapacity(0)` restores 0.1's
  behaviour: every event emitted while hidden is dropped (latest-only names are still kept).
- `.pausedQueueMaxBytes(bytes)`: the byte bound for those events (default 8 MiB, 1 KiB to 64 MiB). A plugin that emits
  large JSON (map snapshots, track lists) while hidden hits this before the count; the oldest are dropped first.
- `.pausedHostEventBudget(count, bytes)`: host events (the host event bus) queue under their own bound, 128 events and
  2 MiB by default, so a busy topic can't push your own events out. `.pausedHostEventBudget(0, ...)` drops host events
  while hidden; `.pausedQueueCapacity(0)` no longer does.
- A producer that emits continuously (a stream, a timer) should still stop in `LifecycleListener.paused()` and restart
  in `resumed()`, as before: otherwise it fills the queue and the oldest events are dropped.

**Java code that read `ReactivePanel.eventsDroppedWhilePaused()`:** it now counts only events dropped because the queue
was full, not every event emitted while paused. In 0.2 it stays at 0 unless the queue overflows.

**`emit(event, json, deliverIf)`:** for a queued event `deliverIf` is asked when the queue is delivered on resume, not
when the event was emitted. A producer stopped while the panel was hidden therefore doesn't have its stale events
delivered.

## The page can call only methods marked `@BridgeMethod` (#187)

**What changed.** In 0.1 the runtime handed WebKit the bridge object itself, so the page could call every public
method of `window._takx` and of each `addBridge` object, inherited ones and `Object`'s included (`getClass()`), and
read every public field: a public helper silently became page API (#151). In 0.2 the page never gets a Java object.
`window._takx`, `window._takxPanel` and every custom bridge are frozen plain JS objects with one function per method
marked `@dev.atakreactive.takx.runtime.BridgeMethod`, like Android's `@JavascriptInterface`.

**What to do.** Mark every method your page calls on a custom bridge, and on a `TakxBridge` subclass that adds page
methods:

```java
import dev.atakreactive.takx.runtime.BridgeMethod;

public final class TrackSimBridge
{
    @BridgeMethod
    public String getTracks() { ... }       // the page can call it

    public void update(String uid) { ... }  // public for your Java, invisible to the page
}
```

- `TakxBridge` already marks its page contract: a plugin that only registers `new TakxBridge(env)` has nothing to do.
  An override of a `TakxBridge` method (a version, `subscribe`) stays callable without a new mark: a mark on an
  interface or superclass method covers its overrides and implementations.
- A method you don't mark is `undefined` in the page, so the page's call throws `TypeError: ... is not a function`
  (the SDK: `BridgeMethodMissingError`). A bridge with no marked method at all logs a warning naming it when the panel
  is built (`bridge window.<name> (<class>) has no @BridgeMethod methods`), and every panel logs, at its first page
  load, each bridge and the methods its page can call (`the page can call window._takx [...]; window.<name> [...]`).
  Check that line after upgrading.
- A marked method must be public and not static, and have a page-compatible signature: `String`, primitives and their
  boxes, `Number`, `Object`, `JSObject` in; those, `void` or `char` out. Two marked methods with one name are refused.
  The builder (`bridge`, `addBridge`) throws `IllegalArgumentException` naming the method otherwise.
- The 0.1 discipline of keeping everything else package-private, and a test reflecting over `getMethods()`, can go:
  compare `BridgeMethods.exposedBy(MyBridge.class)` with your page's contract instead.

**What else changed with it.**

- Arguments and results convert as in 0.1 (strings, numbers, booleans, null, JS objects; a call with the wrong number
  of arguments still returns `undefined` without calling Java).
- **A Java exception thrown by a bridge method** reaches the page as a JS `Error` whose `message` is the exception's
  `toString()` (`java.lang.IllegalStateException: boom`). 0.1 threw the Java exception object itself into the page, so
  `e.message` was `undefined` and the page could call its Java methods (`e.getMessage()`, `e.getClass()`): use
  `e.message`.
- **A result that is a Java object** never reaches the page. A method declared to return a type other than a string,
  number, boolean, `void`, `char` or `JSObject` is refused at registration; one declared `Object` or `Number` that
  returns another Java object throws in the page. Return JSON text. A `char` result arrives as a one-character string
  (0.1 gave the page a live `java.lang.Character`).
- `window._takx` and the custom bridges are frozen: a page can't add or replace their functions (it could not on 0.1's
  Java objects either). `window._takxPanel` has only `isVisible()`.

## The core bridge is optional: a page can get only your own bridges (#188)

**What changed.** In 0.1 `ReactivePanel.Builder.build()` threw `bridge(...) is required`, so every plugin registered a
full `TakxBridge` and every page got its map, marker, CoT and preference write API, used or not (#151). In 0.2
`bridge(...)` is optional: a panel can have a core bridge, custom bridges, both, or none.

**To drop the core bridge** (a page that talks to your plugin only through `addBridge` objects):

```java
// 0.1
panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .bridge(new TakxBridge(programEnvironment))   // required, although the page never used it
        .addBridge("_api", apiBridge)
        .build();

// 0.2
panel = ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .addBridge("_api", apiBridge)
        .build();
```

Keep the `dev.atakreactive:takx-bridge` dependency (`implementation`, as the scaffold has it) even though you no
longer construct `TakxBridge`: the runtime reads that jar's version for its version check (below). A plugin that keeps
`.bridge(new TakxBridge(...))` has nothing to do.

**What the page loses without it.**

- `window._takx` doesn't exist (not an empty object). Everything else is the same: `window._takxPanel`, the custom
  bridges, `takxready`, every `ReactivePanel.emit` event on the `takx:<name>` channel, queued while hidden.
- `@takx-reactive/sdk` still imports and runs. Its host functions (markers, preferences, CoT, map items, the host event
  bus) throw `NoCoreBridgeError`, a `BridgeUnavailableError`; its hooks return their empty values with one warning per
  method; `isNative()` is `false`; `on`/`off` work for your own events. The SDK can tell this apart from "not injected
  yet" because the runtime sets `window._takxPanel` in the same injection.
- The SDK's in-page version comparison (`getVersionInfo().mismatch`) has no bridge to compare against.

**Pages that waited for `window._takx`.** A page without the SDK that detects "already injected" with
`window._takx !== undefined` waits forever (or times out) once the core bridge is gone: test `window._takxPanel`, or
your own bridge, instead.

**The version check without `TakxBridge`.** In 0.1 a core bridge that wasn't a `TakxBridge` skipped the
bridge/runtime version check. In 0.2, a panel whose core bridge isn't a `PanelBridge` (or that has none) is checked
against the version of the `takx-bridge` jar in the plugin, read through the plugin's class loader (the anchor class
given to `ReactivePanel.builder`). A plugin built against another major.minor shows the version error page instead of
its page, as with `TakxBridge`. **Breaking** for a plugin that registered a plain object as its core bridge and was
built against another runtime line: it was loaded before and is refused now; rebuild it against this runtime. A plugin
with no `takx-bridge` jar at all isn't checked, and the runtime logs a warning naming it.

**`ReactivePanel.holdsBridge()`** now also counts the runtime's own `window._takxPanel` object, so it is `true` until
`destroy()` for a panel with no bridge of its own as well.

## Build: the takx-reactive Gradle plugin replaces takx-reactive.gradle (#152)

**What changed.** In 0.1 a scaffolded project built with `takx-reactive.gradle`, a script the CLI wrote into the
project and owned, which `build.gradle` applied with `apply from`. A plugin built outside the scaffold had none of it
and copied the parts it needed by hand (#152). In 0.2 the same build logic is a Gradle plugin,
`dev.atakreactive.takx-reactive` (artifact `dev.atakreactive:takx-gradle-plugin`, #262), published with the bridge and
the runtime at the same version. A scaffold applies it by id; any other build can too. The script is gone from the
template, and a 0.2 build that applies both fails (they register the same tasks).

**What `init` does to a 0.1 project.** Run the 0.2 CLI's `init` in the project (`--dry-run` first shows the same
report without writing anything). It:

- **removes `takx-reactive.gradle`** if it is the file a 0.1 CLI wrote, byte for byte (its manifest entry, or the hash
  of any released version). An **edited** one is kept, with a warning: move your changes into `build.gradle` (a
  `takxReactive { }` block sets the plugin id, web folder and bundle) and delete it.
- **replaces `settings.gradle`** with the 0.2 template if it is still the one line 0.1 wrote
  (`rootProject.name = '<id>'`). The new one resolves the plugin, from Maven Central (or, for an `init --local`
  project, `~/.m2` for `dev.atakreactive` only), at `takxReactive.version` from `gradle.properties`. An **edited**
  `settings.gradle` is left alone, and `init` prints the `pluginManagement { }` block to paste at its top.
- **never rewrites `build.gradle`**, which is yours. It prints the change to make:

  ```groovy
  plugins {
      id 'java'
      id 'dev.atakreactive.takx-reactive'    // add
  }
  version = '0.1.0'
  apply from: 'takx-reactive.gradle'          // delete
  ```

  (`id 'java'` can stay or go: the plugin applies it.) No version on the `id` line: `settings.gradle` gives it.
- **prints the version to set.** The plugin exists from 0.2.0, so `takxReactive.version` in `gradle.properties` must be
  0.2.0 or later, the same as `@takx-reactive/sdk` in `web/package.json`. `init` shows both lines.

Everything else is unchanged: `gradle.properties` keeps `takxReactive.version`, `takxReactive.javaPackage`,
`takxReactive.buildWeb`, `takxReactive.takxJarList` and (local mode) `takxReactive.mavenLocal`; `-PtakxReactiveDevJar=true`
still builds a dev jar; `takx-reactive build` and `dev` work as before; the jar is still
`build/libs/plugin.<id>-<version>.jar` with the same contents. Then `./gradlew jar`.

**A plugin built outside the scaffold.** Apply the plugin and set what the scaffold's files would have said:

```groovy
// settings.gradle
pluginManagement { repositories { mavenCentral() } }

// build.gradle
plugins { id 'dev.atakreactive.takx-reactive' version '0.2.0' }
version = '1.4.0'
takxReactive {
    pluginId = 'com.acme.store'        // no takx-reactive.json: required
    webDir = file('../web')            // where npm runs; default web/
    webDist = file('../web/dist')      // the bundle packed under web/ in the jar; default <webDir>/dist
    buildWeb = false                   // the bundle is built elsewhere (CI, a monorepo task); default true
    javaPackage = 'com.acme.store'     // optional: generates TakxReactiveBuildInfo there
}
```

It replaces what such a build carried by hand:

| 0.1, by hand | 0.2, the plugin |
|---|---|
| Finding TAKX's three compile jars (`platform-5.8.0`, `takkernel-engine/shared-9.11.5`) and TAKX's `modules/` dependencies | `compileOnly`, from `TAKX_PLATFORM_JAR`/`TAKX_KERNEL_ENGINE_JAR`/`TAKX_KERNEL_SHARED_JAR`, then `$TAKX_HOME`, then `/opt/TAKX` |
| `implementation` on `takx-bridge` and the merge into the jar, `compileOnly` on `takx-runtime` | both, at `takxReactive.version` (default: the plugin's own version) |
| An `npm ci`/`npm run build` task and copying the bundle into the jar | `webInstall`, `webBuild` (up to date when the web app is unchanged), the bundle under `web/`; `buildWeb = false` skips it |
| Checking `index.html` exists and loads no root-absolute URLs | `checkWebBundle` fails the jar on either (a dev jar, `-PtakxReactiveDevJar=true`, skips it) |
| Keeping JavaFX, the runtime and TAKX's own jars out of the jar | the jar guard: JavaFX and the runtime by name, TAKX's jars from the TAKX install, or a TAKX jar list (`takxReactive.takxJarList` or `TAKX_JAR_LIST`), whole or unpacked; with neither, a `NOT CHECKED` warning |
| `plugin.<id>-<version>.jar` and the `TAKX-Reactive-Version` manifest attribute | the same |

Leave out of your build what the plugin now does: a second copy of a task with the same name (`webBuild`,
`checkWebBundle`, ...) fails the build. Your own `repositories { }` can stay; `takxReactive.repositories=false` stops the
plugin adding Maven Central (or `~/.m2` with `takxReactive.mavenLocal=true`) when the build declares its repositories
itself. [docs/building.md](building.md#the-takx-reactive-gradle-plugin) lists every setting.

## Installing and updating plugins from a plugin (#153)

**New capability, nothing breaks.** 0.1 had no API for a plugin that installs or updates plugins (a store), so such a
plugin reflected into TAKX itself (#153). That path is unsupported, but 0.2 doesn't break it: it keeps working on TAKX
5.8.0 as before. It breaks silently when TAKX renames anything, though, and each installed copy of the plugin carries
its own version of it. 0.2's runtime has one maintained copy, `dev.atakreactive.takx.runtime.TakxPlugins` (#229),
which a newer runtime can fix for every plugin at once. The README's
[Installing plugins from a plugin](../README.md#installing-plugins-from-a-plugin) covers it in full.

#153's reflection path, step by step, and what replaces each step:

| # | 0.1: your own reflection | 0.2: `TakxPlugins` |
|---|---|---|
| 1 | Load TAKX's plugin module manager interface by name from TAKX's client module, trying the class loader of the program environment TAKX injected, your plugin's, then the thread's context loader | Nothing to load: the runtime finds it through TAKX's own loaders (the injected environment's, then that of TAKX's windows: TAKX 5.8.0 injects a proxy whose loader can't see the interface, #228) and accepts it only if TAKX defined it |
| 2 | Get the instance through CDI (`CDI.current().select(type)`, `isResolvable() ? get() : null`) | Nothing: internal to `TakxPlugins`. If TAKX's internals moved, the methods throw `TakxPlugins.InternalsMissingException` naming what is missing, instead of returning null |
| 3 | `loadPluginJars(List.of(jar))` by reflection, on the EDT through `SwingUtilities.invokeAndWait` from a worker thread, waiting as long as TAKX's "start these plugins?" dialog stays open | `TakxPlugins.load(jar, timeout)` from your own thread (an async bridge method): TAKX's same call on the EDT, a bounded wait (`PENDING`, then `result.later()`), and a `LoadResult` that says whether the app plugin was started, refused, needs a restart or failed |
| 4 | `getAllKnownDeployments()`, then `getJarPhysicalFile()` on each, to tell what TAKX loaded | `TakxPlugins.deployedJars()` (`List<Path>`) |
| 5 | `findDeploymentForClassLoader(MyPlugin.class.getClassLoader())`, then `getJarPhysicalFile()`; else the last `*.jar` segment of your class's code source (`file:`, `jar:` or `vfs:`) | `TakxPlugins.ownJar(MyPlugin.class)` (`Optional<Path>`), with the same fallback |

```java
// 0.1 (sketched): your own reflection, on a worker thread
final Class<?> type = Class.forName(MANAGER_INTERFACE, false, takxClientLoader);   // step 1
final Object manager = CDI.current().select(type).get();                         // step 2
SwingUtilities.invokeAndWait(() -> type.getMethod("loadPluginJars", List.class)  // step 3: waits for the dialog
        .invoke(manager, List.of(jar.toFile())));                                // (exceptions elided)

// 0.2: from an async bridge method
final TakxPlugins.LoadResult r = TakxPlugins.load(jar, Duration.ofSeconds(60));
switch (r.status())
{
    case LOADED_STARTED, LOADED_NOT_STARTED, LOADED -> record(jar, r);           // installed (started or not)
    case PENDING -> r.later().thenAcceptAsync(fin -> report(fin), myExecutor);    // dialog still open
    case RESTART_REQUIRED -> moveOldJarOutAndAskForRestart();                     // a loaded version exists
    case REFUSED, FAILED -> removeAndReport(jar, r.reason());
}
```

What changes when you switch:

- **Threads.** Every method throws `IllegalStateException` on the EDT and on the JavaFX thread. Call it from a thread
  of your own (an async bridge method's executor thread, or your install worker), never from a synchronous bridge
  method.
- **The wait is bounded.** `load` waits for TAKX for at most your `timeout`. TAKX's "start these plugins?" dialog
  holds TAKX's load until a person answers it; past your timeout you get `PENDING` (the dialog stays open), and the
  final result arrives through `result.later()`. While it waits, don't hold a lock the EDT needs. Only one load runs at
  a time: a second one is `REFUSED` if the first is still waiting when its own timeout passes.
- **The result says what happened.** `LOADED_STARTED` (every app plugin it added runs: the person said yes),
  `LOADED_NOT_STARTED` (the person said no: the plugin is deployed, not running, and can be started from TAKX's Plugins
  panel), `LOADED` (a library, or TAKX's app list was unreadable), `PENDING`, `REFUSED`, `RESTART_REQUIRED`, `FAILED`,
  with a reason and each jar's sha256 and whether TAKX deployed it.
- **What it refuses**, without calling TAKX: anything but a regular `.jar` directly in TAKX's `plugins/` folder
  (symbolic links included), a takx-reactive runtime jar (use `takx-reactive install-runtime`, #182), more than 32
  jars or more than 256 MiB in one load (`MAX_JARS`, `MAX_LOAD_BYTES`; each jar is hashed again on the EDT, #248; place
  bigger sets in `plugins/` for TAKX's next start instead), and a jar whose
  TAKX module name (its file name up to the first `-<digit>`) is a prefix of a deployed module's, or the other way
  round, without being equal (#148: replace a plugin's file, never add a second version beside it). A new version of an already loaded module (your own update included) is `RESTART_REQUIRED`: TAKX can't
  unload a module. Delete the old jar from `plugins/` before that restart, or TAKX finds both.
- **When TAKX's internals move**, `deployedJars` and `load` fail closed (`TakxPlugins.InternalsMissingException`, or a
  `FAILED` result, naming what is missing) instead of degrading silently; `ownJar` still answers from the code source.
  A newer runtime can then fix it for every plugin at once.
- It never answers or skips TAKX's dialog and never writes TAKX's auto-start preferences, so a plugin started from the
  dialog is not started again after a TAKX restart (#76). Never let a page choose the jar path or the URL a jar comes
  from: `TakxPlugins` has no bridge methods on purpose.
- **Your store's own duties don't change.** Check a checksum or signature before a jar goes into `plugins/` (the
  runtime doesn't know what you meant to download), and keep your own record of what you installed: a vendor's
  `family` doesn't prove which installed jar is the older version of yours, so remove only jars you have a record of.
- The Arsenal-shaped fixture is a store built this way, checked in TAKX (#231): `fixtures/arsenal-shaped/`,
  `StoreBridge.java`.

## Async bridge methods: blocking work off the JavaFX thread (#189)

**New, nothing breaks.** A bridge method marked `@BridgeMethod(async = true)` runs on your plugin's bridge threads
(`takx-reactive-<plugin id>-bridge-N`) instead of the JavaFX thread that every panel in TAKX shares, and its page
function returns a `Promise` of the result. It has a timeout (30 s by default, `timeoutMillis` per method). See the
README, "Custom bridges", "Async methods".

**0.1's workaround still works.** A method that starts a worker thread, returns at once, and answers through
`ReactivePanel.emit` behaves as before. To move a request to an async method:

```java
// 0.1: return at once, answer later as an event the page matches by id
@BridgeMethod
public String request(String id, String path)
{
    workers.execute(() -> panel.emit("api", "{\"id\":" + quote(id) + ",\"body\":" + quote(fetch(path)) + "}"));
    return "{\"accepted\":" + quote(id) + "}";
}

// 0.2: the runtime runs it off the JavaFX thread; the page awaits it
@BridgeMethod(async = true)
public String request(String path) throws IOException
{
    return fetch(path);
}
```

```ts
// 0.1
window._api.request('r1', '/plugins'); // ... then, in a 'takx:api' listener, find id 'r1'
// 0.2
const body = await window._api.request('/plugins');
```

- The page's function now returns a `Promise`: update its type (`AsyncBridgeMethod` in `@takx-reactive/sdk`) and every
  call site. Changing a method from sync to async changes its page contract.
- Your own worker pool for these calls can go: the runtime's executor is bounded and shut down with your last panel.
- A hidden panel's results wait for it to be shown again, as its events do (#186).
- Keep `emit` for state other views listen to (a sign-in that every view shows), not for the answer to one call.
- An async method can't take or return a `JSObject`; pass JSON text.

## Serving resources the plugin fetches (#149)

**New capability, nothing breaks.** In 0.1 a page could not load a sub-resource that the plugin has to fetch with its
own credential (an icon or logo behind the user's session): the CSP allows nothing from another origin, and the asset
server served only the bundle (#149). The workaround was a bridge method per kind of resource that fetched it in Java
and returned a base64 `data:` URI. That still works in 0.2. The replacement is a **plugin route** (#227): a handler for
a path prefix on the panel's own asset server, which the page loads with a plain relative URL. The bytes never cross
the bridge, nothing runs on the JavaFX thread, the page keeps no decoded copy in a JS string, and the credential stays
in Java. The README's [Serving resources the plugin fetches](../README.md#serving-resources-the-plugin-fetches) covers
it in full.

```java
// 0.1: a bridge method per kind of image, base64 over the bridge
@BridgeMethod(async = true)
public String getIcon(String id) throws IOException
{
    final Response r = api.get("/apps/" + id + "/icon");           // with the session
    return r.ok() ? "data:image/png;base64," + Base64.getEncoder().encodeToString(r.body()) : null;
}

// 0.2: a route on the panel's builder
ReactivePanel.builder(PLUGIN_ID, MyPlugin.class)
        .addRoute("/x/icon/", req -> {                             // a route thread, never the FX thread or EDT
            if (!req.path().matches("[0-9]{1,9}")) return RouteResponse.notFound(); // untrusted: validate it
            final Response r = api.get("/apps/" + req.path() + "/icon"); // with the session
            return r.ok() ? RouteResponse.ok("image/png", r.body()) : RouteResponse.text(r.status(), "unavailable");
        })
        .build();
```

```tsx
// 0.1
const [src, setSrc] = useState<string | null>(null);
useEffect(() => { window._api.getIcon(app.id).then(setSrc); }, [app.id]);
return src && <img src={src} alt="" />;

// 0.2: relative to index.html, so it resolves under the panel's session token
return <img src={`x/icon/${app.id}`} alt="" />;
```

- **Validate the path.** `req.path()` (below the prefix) and `req.query()` come from the page: check them against what
  you serve (an id pattern, an allowlist) before they become part of a URL your plugin fetches.
- **Relative URLs.** `x/icon/42`, not `/x/icon/42`: the page is served under `/<session token>/`, and an absolute path
  would drop it (`403`).
- **Errors are statuses.** Return the upstream's `401`/`403`/`404` (`RouteResponse.text`, `notFound`); the `<img>`
  fires `error`, as with any failed image. A route can't redirect or set headers, and serves no JavaScript or
  WebAssembly.
- **No caching.** Route responses are `no-cache` without an `ETag`: an image the page shows many times should keep one
  `src` per resource.
- **Under `takx-reactive dev`** the same relative URL works: the CLI's Vite forwards your route prefixes to the asset
  server (#230). A dev server you run yourself, without the CLI, doesn't.
- The `data:` URI bridge method can go once nothing calls it; remove it from your page contract too (#187).

