# Arsenal-shaped fixture

A test plugin shaped like the first real third-party plugin built on takx-reactive, a plugin store (#157). It exercises
the paths the example plugin doesn't, and it is the test bed for 0.2.0: it lands **with the 0.1 workarounds in place
and passing**, and each ticket that replaces a workaround with a supported API changes the fixture and flips or adds
the check that proves it (#184, #159).

What makes it different from the example:

- **Built outside the `init` scaffold, with the Gradle plugin.** `plugin/` is its own Gradle build (not in the root
  `settings.gradle`, no `takx-reactive.json`) that applies the takx-reactive Gradle plugin,
  `dev.atakreactive.takx-reactive` (#262, #266), as a third party does: `takxReactive { pluginId, javaPackage, webDir,
  webDist, buildWeb = false }` in `plugin/build.gradle`. The plugin (from `settings.gradle`'s `pluginManagement`),
  `dev.atakreactive:takx-bridge` and `:takx-runtime` (or `:takx-runtime-dev`) all come from the local Maven repository,
  never the Gradle Plugin Portal or Central, as a third party gets them before or instead of Central. The bridge and the
  runtime are bundled into the jar, relocated into `takxr.arsenal_shaped_fixture` (#303), and in TAKX the fixture
  needs only the JavaFX host, `plugin.takx-reactive-javafx` (`@PluginDependency`, #309): no shared runtime jar. Its web app is in another directory,
  `web/`, built on its own (`build.sh`, so `buildWeb = false`) and copied into the jar's `web/`.
- **Custom bridges only, no `@takx-reactive/sdk`.** The page talks to `window._authBridge` and `window._apiBridge`
  directly. `check-no-sdk.sh` checks that the web app doesn't depend on the SDK and that the bundle has none of the
  SDK's string markers (each marker is first checked to still be in `sdk/src`).
- **Network I/O.** The bridges call a fake registry API (`FakeApi.java`) that the plugin runs on `127.0.0.1` in TAKX's
  own process, because isolated sessions have their network inputs off: a short synchronous request, a long one as an
  async bridge method that returns a `Promise` (#189), an async sign-in whose state also arrives as an event, and an
  image that needs the session, which a plugin route (#227) fetches in Java and serves on the panel's own origin (#230).
- **A store.** `StoreBridge` (`window._storeBridge`) installs plugins from a catalog into TAKX's `plugins/` and
  hot-loads them through the runtime's `TakxPlugins` (#229, #231), from async bridge methods, as Arsenal installs what
  it downloaded. The "downloads" are four tiny app plugins (`plugin.arsenal-store-{alpha,bravo,charlie}-1.0.0.jar` and
  `alpha` 1.1.0) that `plugin/build.gradle` builds from `plugin/src/storeItem/StoreItemApp.java.in` and the fixture's
  jar carries under `store/` (as `.bin`), with their sha256s in `store/catalog.tsv`; the store checks each against it
  before writing it to `plugins/`. The page names a catalog entry, never a path. The store keeps its own record of what
  it installed and, on `RESTART_REQUIRED` for a new version of one of its own, moves the old jar out of `plugins/` (to
  `arsenal-store/replaced/` under TAKX's working directory); with no record of the old jar, or when the move fails, it
  takes the new jar back out of `plugins/` and the result says the update didn't happen (`StoreBridgeTest`). Catalog
  file names must be plain jar names in `plugins/`, and the wait for TAKX is what is left of `install`'s timeout. The e2e runs in an isolated session, so those jars only
  ever reach the session's copy of TAKX.
- **No test code in the jar.** `e2e/` drives the page from outside, only through the panel test hook of the dev runtime
  that the fixture's dev jar bundles (`build.sh` builds it next to the release jar)
  (`takx-reactive hook wait/eval/click/text/hide/show`), with no helper in the plugin: `hook hide`/`show` (#205) collapse
  the panel to its dock button and bring it back, as a person's click on TAKX's dock does. `hook dialogs`/`answer`
  (#228) answer TAKX's "start these plugins?" dialog as a person would; nothing in the fixture or the runtime answers it.

## Layout

| Path | What |
|---|---|
| `build.sh` | Builds the web app (npm), then the plugin and its unit test (Gradle, with the Gradle plugin), then checks the jar and the jar guard (`check-jar-guard.sh`), then the dev jar (`-PtakxReactiveDevJar=true`, into `plugin/build/dev-libs/`) |
| `check-jar-guard.sh` | The Gradle plugin's jar guard still refuses: the fixture with a TAKX compile jar added as `implementation` must fail to build, with the guard's message (#266) |
| `check-fresh.sh` | Fails unless a built jar was built from this checkout's sources as they are now, by content (#209) |
| `source-hash.sh` | The content hash of a set of sources that the jars carry and `check-fresh.sh` recomputes |
| `check-no-sdk.sh` | No SDK dependency and no SDK code in the bundle (`web/dist`, or a jar's `web/`) |
| `plugin/` | The plugin: `ArsenalShapedPlugin` (the panel, `FakeApi` on loopback), `AuthBridge`, `ApiBridge`, `StoreBridge` (the store, #231), `IconRoute` (the `/x/icon/` route, #230); `BridgeContractTest`, `StoreBridgeTest`, `IconRouteTest`; `src/storeItem/` the store items' template, built into `store/` |
| `web/` | The page: React and Vite, no SDK. `src/host.ts` is its side of the bridges; `src/bridge-contract.json` is the bridges' contract, which the page and `BridgeContractTest` both read |
| `e2e/run.sh` | The headless e2e: an isolated TAKX session with the JavaFX host, the fixture's dev jar and the example plugin's dev jar alongside, `e2e/fixture-e2e.mjs` as its `--cmd` |

## Running it

Node 20+ (22 as in `.nvmrc`), Java 17+, and the TAKX compile jars (`scripts/download-takx-jar.sh`, or an install at
`/opt/TAKX` or `$TAKX_HOME`, only read). `build.sh` hands the Gradle plugin what `download-takx-jar.sh` put in `takx/`
(the compile jars and the TAKX jar list for its jar guard) through their environment variables, unless they are set.

```sh
fixtures/arsenal-shaped/build.sh       # publishToMavenLocal from this checkout into a scratch repo (build/fixture-m2), then the fixture
# -> fixtures/arsenal-shaped/plugin/build/libs/plugin.arsenal-shaped-fixture-0.1.0.jar      (release)
#    fixtures/arsenal-shaped/plugin/build/dev-libs/plugin.arsenal-shaped-fixture-0.1.0.jar  (dev: the e2e's)
MAVEN_REPO_LOCAL=~/.m2/repository fixtures/arsenal-shaped/build.sh   # against your own publishToMavenLocal instead

fixtures/arsenal-shaped/e2e/run.sh     # builds the JavaFX host, the example, the fixture (as above) and the CLI, then the session
fixtures/arsenal-shaped/e2e/run.sh --no-build [--out DIR]   # with what is already built
```

`version.txt` stays the same for a whole release, so a jar's version can't tell an old build from a current one.
`check-fresh.sh` compares content instead (#209). The Gradle plugin, bridge, runtime and JavaFX host jars carry the content hash of the sources
they were built from in their manifests (`TAKX-Reactive-Source-Hash`, over the paths in `TAKX-Reactive-Sources`;
the root `build.gradle`'s `takxSourceHash`), and `build.sh` stamps the fixture jar the same way.
`check-fresh.sh` recomputes the hash from the checkout with `source-hash.sh`, so an edit, a deleted source, a branch
switch or another worktree's publish into a shared `MAVEN_REPO_LOCAL` is caught, whatever the file times or where the
checkout lives. `build.sh` checks the Gradle plugin, bridge and runtime jars it builds with, before and after the fixture's build
(a stale one is refused with "publish again"),
and `run.sh` checks the JavaFX host jar and the fixture's dev jar before the session. Each says what to rebuild.

`run.sh` runs `scripts/takx-session.sh --isolated --checks none` (10 minute cap) beside any TAKX you have open, never
touching it. It prints one line per check and exits 0 only if every check passed. CI runs it as the `arsenal-fixture`
suite of `scripts/takx-ci-e2e.sh` in the `takx-e2e` job.

## Checks

Each check has a stable id, so a later ticket can add one or flip one when it replaces a workaround.

| Id | What |
|---|---|
| `page-loaded` | The panel loaded and the page found its bridges |
| `panel-shown` | `hook show` brings the fixture's panel up (the example plugin, installed alongside, docks in the same place and may cover it); the page hears `dropDownVisible: true`. Before the show the page's own visibility must match `window._takxPanel.isVisible()`, since a show of a panel that is already showing sends no event (#361). Before that it waits for the example's panel and for both panels' docks to settle (no `dockGuarded` panel in `hook panels`, nothing moving for 2 s), since a startup re-dock brings a panel to the front of its side (#353) |
| `custom-bridges-present` | `hook panels` lists `_authBridge` and `_apiBridge`; the page found every method of `bridge-contract.json` |
| `core-bridge-absent` | The panel has no core bridge (#188): `window._takx` doesn't exist, no global on `window` offers the core bridge's map, marker, CoT, preference or host event write API, `_takxPanel` is there, and `takx.log` says the version was checked against the bridge jar the plugin carries |
| `unmarked-method-unreachable` | Each bridge's page object has exactly its `@BridgeMethod` methods (the contract); the public, unmarked `AuthBridge.sessionToken` and `getClass` are `undefined` from the page (#187) |
| `no-sdk-in-bundle` | `check-no-sdk.sh` on the jar under test |
| `runtime-event-channel` | The page defines no `window.__atakBridge` and nothing else did: its events come on the runtime's `takx:<name>` channel (#185) |
| `in-takx-from-first-script` | The page's first script knew it runs in TAKX from `navigator.userAgent` (`TakxReactive/`), before any injection (#185) |
| `waited-for-takxready` | The page's first bridge call came after `takxready` or after the bridges were already there |
| `sync-call-returns` | Click "Ping the API": the synchronous `_apiBridge.get('/ping')` answer is shown |
| `long-call-async` | Click "Slow request" (1.5 s, an async bridge method, #189): `_apiBridge.request` returns a `Promise`, the page answers at once meanwhile (the JavaFX thread isn't blocked), then shows the promise's answer and the bridge thread's name (`takx-reactive-arsenal-shaped-bridge-N`) |
| `slow-sync-call-logged` | A direct `_apiBridge.slowSync(note)` (a deliberately slow synchronous method, 400 ms): `takx.log` has the runtime's slow-call warning naming `arsenal-shaped`, `_apiBridge.slowSync` and the duration, and no log line holds the argument (#190) |
| `async-call-keeps-panels-responsive` | A 5 s async call: for its first 3.5 s the fixture's page, its synchronous `_apiBridge.get` and the example plugin's panel (installed alongside) each answer a hook round trip in under 1.2 s; then the promise resolves (#189). The example's panel is reached through its own hook (its dev jar, one hook per runtime copy, #306); with `ARSENAL_E2E_EXAMPLE_DEV=0` (its release jar) only the fixture's page and calls are sampled |
| `sign-in-via-emit` | Click "Sign in" (async, #189): the session state arrives as a `fixture-auth` event |
| `image-route` | Click "Load the icon": an image that needs the session, `<img src="x/icon/fixture">` served by the plugin's route (`IconRoute`, #227), which fetches it from `FakeApi` with the session (#230; was `image-data-uri`, #149's workaround). It is 4x4, its `src` is on the panel's own origin under the page's base (not `data:`), and the page holds no credential: the session token is in none of its document, cookies, `localStorage`/`sessionStorage`, `_authBridge`/`_apiBridge` or the auth state |
| `image-route-signed-out` | Sign out, click "Load the icon": the image fails (`error`, 0 px), and a `fetch` of the route from the page answers 401/403 |
| `route-needs-session-token` | From Node, as another local process: the route on the panel's origin without the session token, and with a wrong one, is 403 |
| `hidden-event-delivered-on-show` | Sign out, hide the panel (`hook hide`), sign in while hidden (the `fixture-auth` event is emitted while the panel is paused): the hidden page still shows "signed out". Show it (`hook show`): the queued event arrives once, after `dropDownVisible: true`, and the page shows the sign-in from the event, with no re-read (#186; `fixture-auth` is `latestOnlyWhilePaused`) |
| `takx-log-no-error` | The session's `takx.log` has the fixture's `start()` line and a runtime line (else the check would see nothing), and no ERROR line from the runtime (`takx-reactive-*` loggers) or the fixture (`arsenal-shaped`) in the session's `takx.log` |
| `own-jar` | Click "Installed plugins" (`_storeBridge.installed`, async): `TakxPlugins.ownJar` is the fixture's jar, and `deployedJars` lists it and the JavaFX host's, and no shared runtime jar (#229, #231, #309) |
| `install-plugin-yes` | Install alpha 1.0.0: the store writes it to the copy's `plugins/` and calls `TakxPlugins.load` from its async `install`; TAKX's dialog (`Input`, "...Do you want to start these plugin(s)", naming the app, Yes/No) opens and the promise waits; `hook answer Yes`: `LOADED_STARTED`, `deployedJars` lists it, the app logged `start()` |
| `install-plugin-no` | Install bravo, `hook answer No`: `LOADED_NOT_STARTED`, still deployed, no `start()` |
| `install-pending-timeout` | Install charlie with a 2 s wait: `PENDING` while the dialog stays open; the page and a sync bridge call answer in under 1.2 s meanwhile; `hook answer Yes`: `later()` completes (on the EDT, handed to the store's thread) and its `LOADED_STARTED` arrives as a `fixture-store` event |
| `replace-loaded-refused` | Install alpha 1.1.0 while 1.0.0 is loaded: `RESTART_REQUIRED` with no dialog; 1.0.0 still deployed, 1.1.0 not; the store moved 1.0.0 out of `plugins/`, so only 1.1.0 is there for the next start |
| `owner-side-unchanged` | (`run.sh`, before and after the session) `$TAKX_HOME/plugins`' listing (`ls -l --time-style=full-iso`), the owner's TAKX (pid and start time, by its JVM's executable) and `/tmp/jcommoncommo`'s sha256s are identical, no `plugin.arsenal-store-*` jar is in the install's `plugins/`, and the session reports no isolation violation |
| `takx-log-no-error-at-exit` | (`run.sh`, after the session) the same over the session's `takx.log`, `error.log`, `output.log` and `launcher.out`, TAKX's exit included |

Plus `BridgeContractTest` in `plugin/` (Gradle `test`, run by `build.sh`): each bridge's `@BridgeMethod` methods
(`BridgeMethods.exposedBy`) are exactly `web/src/bridge-contract.json` (#187).

`run.sh` also fails (`check-count`) unless exactly 26 checks ran (`EXPECTED_CHECKS`): change it with the table.

## The workarounds

The fixture landed with the 0.1 workarounds of #157 that a plugin of its shape needs, each marked
`WORKAROUND(#finding, removed by #ticket)` in the source. None is left. The migration guide maps every #157 workaround,
including those the fixture never carried, to its 0.2 replacement: [The 0.1 workarounds and what replaces
them](../../docs/migrating-0.1-to-0.2.md#the-01-workarounds-and-what-replaces-them). This table agrees with it.

| Workaround (0.1) | Where it was | Finding | Replaced by | Now | Guide |
|---|---|---|---|---|---|
| The page defines `window.__atakBridge` itself, or every `emit` is dropped | `web/src/host.ts` `installEventChannel` | #146 | #185 | Removed: `runtime-event-channel` | [Events](../../docs/migrating-0.1-to-0.2.md#events-come-on-the-runtimes-own-channel-not-window__atakbridge-185) |
| The page waits for `takxready` before its first bridge call | `web/src/host.ts` `whenHostReady` | #146 | #185 | Kept: still the supported pattern (bridges still arrive after the load event). The page also knows it is in TAKX from its first script: `in-takx-from-first-script`, `waited-for-takxready` | [Events](../../docs/migrating-0.1-to-0.2.md#events-come-on-the-runtimes-own-channel-not-window__atakbridge-185) |
| The page re-reads its state on `dropDownVisible: true`, since events emitted while hidden are dropped | `web/src/App.tsx` | #146 | #186 | Removed: `hidden-event-delivered-on-show` | [Hidden panels](../../docs/migrating-0.1-to-0.2.md#events-emitted-while-the-panel-is-hidden-are-queued-not-dropped-186) |
| Only the page's contract is public on a bridge; everything else is package-private, and `BridgeContractTest` reflects over each bridge's public methods | `plugin/` bridges, `BridgeContractTest` | #151 | #187 | Removed: `@BridgeMethod`, `BridgeMethods.exposedBy`; `unmarked-method-unreachable` | [`@BridgeMethod`](../../docs/migrating-0.1-to-0.2.md#the-page-can-call-only-methods-marked-bridgemethod-187) |
| A full `TakxBridge` is registered (map, CoT, preference API) because `bridge(...)` is required | `ArsenalShapedPlugin.showPanel` | #151 | #188 | Removed: `core-bridge-absent` | [Core bridge](../../docs/migrating-0.1-to-0.2.md#the-core-bridge-is-optional-a-page-can-get-only-your-own-bridges-188) |
| Long work runs on worker threads and answers through `ReactivePanel.emit` | `AuthBridge.signIn`, `ApiBridge.request`/`fetchImage` | #147 | #189 | Removed: `long-call-async`, `async-call-keeps-panels-responsive` | [Async bridge methods](../../docs/migrating-0.1-to-0.2.md#async-bridge-methods-blocking-work-off-the-javafx-thread-189) |
| An image that needs the plugin's session is fetched in Java and handed over as a base64 `data:` URI | `ApiBridge.fetchImage` | #149 | #227, #230 | Removed: `image-route`, `image-route-signed-out`, `route-needs-session-token` | [Serving resources](../../docs/migrating-0.1-to-0.2.md#serving-resources-the-plugin-fetches-149) |
| `window._fixtureDock` hides and shows the panel, since the hook can't | `DockBridge` | #150 | #205 | Removed: `hook hide`/`show` | [Testing](../../docs/migrating-0.1-to-0.2.md#testing-a-plugin-end-to-end-the-panel-test-hook-and-isolated-sessions-150) |
| The scaffold template's build logic reimplemented in the plugin's own `build.gradle` | `plugin/build.gradle` | #152 | #262, #266 | Removed: the Gradle plugin; `check-jar-guard.sh` | [Build](../../docs/migrating-0.1-to-0.2.md#build-the-takx-reactive-gradle-plugin-replaces-takx-reactivegradle-152) |

Never in the fixture, because it was built on the 0.2 API from the start or has no such part: #148's runtime served
under its TAKX name (the session installs the runtime it built), #150's `-javaagent` and quarantine (the fixture was
driven through the hook in isolated sessions from the start), #153's reflection (the store uses `TakxPlugins`), #147's
browser opener (no browser), and #152's forked download script.

How each was replaced:

- **#152, build logic outside the scaffold (#262, #266).** 0.1's build logic lived only in the scaffold's
  `takx-reactive.gradle`, so a plugin with its own layout copied it: `plugin/build.gradle` had its own TAKX jar lookup,
  the `dev.atakreactive` and TAKX `compileOnly` dependencies, the Java settings, the web-bundle and root-absolute URL
  checks and a JavaFX/runtime/TAKX jar check. Now it applies the Gradle plugin and keeps only what is the fixture's
  own: the store items, the contract test, the source-hash stamp and its required-entries and no-nested-jar checks.
  The jar's entries are the same, except the build-info class (`FixtureBuildInfo` is now the plugin's
  `TakxReactiveBuildInfo`). `build.sh` checks the plugin jar's freshness like the bridge's and runtime's, and
  `check-jar-guard.sh` that the plugin's jar guard still refuses a TAKX jar added as `implementation`.

- **#149, sub-resources the plugin fetches (#227, #230).** 0.1 had no way for a page to load a resource that needs the
  plugin's credential, so `ApiBridge.fetchImage` fetched the icon in Java (async, #189) and resolved a base64 `data:`
  URI the page set as `src`. Now `IconRoute` is a plugin route (`addRoute("/x/icon/", ...)`): the page sets
  `<img src="x/icon/fixture">`, relative to its `index.html`, so it resolves under the session token, and the handler
  fetches the image with the session, from an allowlist of ids (the page's path never becomes part of a URL the plugin
  fetches). `image-route` (was `image-data-uri`), `image-route-signed-out` and `route-needs-session-token` check it.
  Under `takx-reactive dev` the same relative URL works: the CLI's Vite forwards the route prefixes to the asset
  server (the main README's "Serving resources the plugin fetches").

- **#153, installing plugins from a plugin (#229, #231).** 0.1 had no API: a store reflected into TAKX's plugin module
  manager itself (the five steps in #153). The fixture's store uses the runtime's `TakxPlugins` instead (`own-jar`,
  `install-plugin-yes`, `install-plugin-no`, `install-pending-timeout`, `replace-loaded-refused`).

- **#147, async bridge methods (#189).** 0.1: a bridge method ran on the JavaFX thread that every panel shares, so
  `AuthBridge.signIn`, `ApiBridge.request` and `fetchImage` started work on the plugin's own worker pool, returned at
  once, and answered through `ReactivePanel.emit` (`fixture-api`), with request ids the page matched up. Now each is
  `@BridgeMethod(async = true)`: the page gets a `Promise`, the runtime runs the method on the plugin's bridge threads,
  and the plugin has no worker pool for them. `long-call-async` (was `long-call-via-emit`) and
  `async-call-keeps-panels-responsive` check it; `BridgeContractTest` checks which methods are async. The sign-in
  still pushes the session as `fixture-auth`: it is state every view listens to, not a reply.

- **#151, no core bridge (#188).** 0.1: `bridge(...)` was required, so the panel registered a full `TakxBridge` and its
  page got the map, marker, CoT and preference API it never used. Now `showPanel` registers only `_authBridge` and
  `_apiBridge`; `core-bridge-absent` checks that nothing of the core API is reachable from the page. The plugin still
  carries `dev.atakreactive:takx-bridge`: the runtime reads that jar's version for the version check.

- **#151, opt-in bridge methods (#187).** 0.1: only the page's contract was public on a bridge, everything else
  package-private, and `BridgeContractTest` reflected over `getMethods()`. Now each contract method is `@BridgeMethod`,
  `BridgeContractTest` compares `BridgeMethods.exposedBy` with the contract, a public Java-facing method
  (`AuthBridge.sessionToken`) is fine, and `unmarked-method-unreachable` checks it is `undefined` from the page.
