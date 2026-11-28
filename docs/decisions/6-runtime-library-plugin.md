# The runtime is a library plugin that app plugins depend on; it holds the JavaFX host, `lib/` holds the bridge

**Decision:**
- `plugin.takx-reactive-runtime` is a **library plugin**: no `@AppPlugin`, no Plugins panel entry, nothing to start. TAKX loads it as a JBoss module like the stock `plugin.sectorselector`.
- App plugins declare `@PluginDependency("plugin.takx-reactive-runtime")` (TAKX matches the jar name by prefix) and compile against it with `compileOnly`. They bundle no JavaFX; the example's jar build fails if JavaFX or runtime classes end up in it.
- The runtime **initialises lazily and once per JVM**, when the first `ReactivePanel` is created: `Platform.setImplicitExit(false)`, the HTTP/2 loader flag, then the first `JFXPanel` starts the FX toolkit. The console listener is installed on the FX thread before the first WebView.
- **Split:** `runtime/` holds everything that touches JavaFX or is JVM-global: `ReactivePanel`, `ReactiveDocking`, the asset server, bridge injection, `emit`, console routing, FX lifecycle. `lib/` (#9) holds the bridge object (TAKX API calls, JSON), compiled into each app plugin. The runtime injects whatever object the app plugin passes to `ReactivePanel.Builder.bridge(...)` as `window._takx`, so it never depends on `lib/`, and an app plugin's bridge version can differ from the shared runtime's (#9 decides the compatibility rule).
- `@LibraryDependency("jdk.jsobject")` is on `ReactiveRuntime`; app plugins don't need it, since they never touch `JSObject`.

**Context:** #6. Roadmap #1 ("`runtime/`: a shared TAKX plugin holding JavaFX"); spike FINDINGS "Multi-plugin shared runtime" and "Shared globals". Ticket #6 listed "how the runtime starts" and "the runtime/bridge split" as likely decisions.

**Options considered:**
- `@AppPlugin(autoStartMode = background)` runtime. Rejected: it needs an auto-start preference entry to start after install (gotcha 10), and its `start()` can run after a dependent's, so dependents would still need lazy init. It adds a lifecycle without adding anything.
- Runtime started by the user from the Plugins panel. Rejected: a missing click gives a blank panel.
- Bridge object in `runtime/`. Rejected for now: every app plugin would get the runtime's bridge version, and new bridge features would need a runtime upgrade for all plugins at once.
- Verified in TAKX 5.8 (PR for #6): the example module sees the runtime's classes through the dependency, and the runtime's `lib/` OpenJFX module loads once.

**Consequences:**
- "Runtime started" means "the first panel was created". `ReactiveRuntime.diagnostics()` reports the init count, which must stay 1.
- The runtime has no hook at TAKX start or shutdown. Nothing needs one yet: shutdown leaves the FX toolkit to the JVM exit (never `Platform.exit()`).
- A missing runtime jar fails the dependent's deployment (TAKX logs that the `@PluginDependency` can't be resolved). `preflight` (Phase 4) should check for it.
- The JS event global stays `window.__atakBridge` (spike, `@atak-reactive/sdk`) in `BridgeInjector.EVENT_GLOBAL` until #9 settles it.

**Made by:** implementer agent, #6.
