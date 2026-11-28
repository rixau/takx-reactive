# Custom bridges: explicit names on the panel builder, reserved names, per-panel console tags

**Decision:**
- **API:** `ReactivePanel.Builder.addBridge(String name, Object bridge)`, called before `build()`, any number of times. The page sees the object as `window.<name>`. The name is always the one given; it is never derived from the class name. This **differs intentionally from atak-reactive's `addBridge(Object)`**, which named the bridge `_` + the class's simple name.
- **Valid names:** an ASCII JS identifier (`[A-Za-z_$][A-Za-z0-9_$]*`, at most 64 characters), not a JS reserved word, and not a browser global the page depends on (`window`, `location`, `fetch`, `console`, `JSON`, `setTimeout`, ...; the list is in `BridgeNames`).
- **Reserved names:** the runtime's globals `_takx`, `_takxPanel` (#8), `__atakBridge` (#9) and `_atak`, plus everything starting with `_takx`, `__takx` or `__atak`, so the runtime can add globals later without breaking a plugin.
- **Duplicates:** a second `addBridge` with a name already used on the same builder throws. Nothing is ever replaced.
- Invalid, reserved and duplicate names, and objects that aren't of a named public class (anonymous classes, lambdas: WebKit can't call them), throw `IllegalArgumentException` from `addBridge`, so at registration, before any page exists.
- **Same treatment as the core bridge:** the panel's `BridgeInjector` keeps strong references to its custom bridges (WebKit's are weak, FINDINGS gotcha 5) until `destroy()`, and sets them on every page load, only into a page on the panel's origin (the #7 check runs first), before `window._takx` and before `takxready`. After setting each one it reads it back and logs an error if the page kept its own read-only property of that name.
- **Isolation:** each panel has its own registry and injector, so the same name on two panels (two plugins, or two panels of one plugin) is two objects, each visible only to its own page.
- **Console isolation:** console lines are tagged `[console:<plugin id>/<panel name>]`. The panel name is new (`Builder.panelName`, default the web root); if another live panel of the same plugin has it, `-2`, `-3`, ... is appended. One page can't affect another's logging: line breaks and control characters in messages are escaped (no forged `[console:other/...]` lines), messages are cut at 4000 characters, and each panel may log 200 lines a second; the rest are dropped, counted, and reported in one line when the next second starts.
- No SDK change. A page uses `window.<name>` directly, as with atak-reactive's custom bridges; the SDK had no accessor there either.

**Context:** #10; roadmap #1 Phase 1 "Bridge naming"; rixau/atak-reactive#81 (bridges silently overwrote each other, a class name that came out as `_atak` blanked the app, minification renamed bridges in release builds).

**Options considered:**
- atak-reactive's `addBridge(Object)` with the class name. Rejected: the failures above.
- `addBridge(name, obj)` on the built panel, applied on the next load as atak-reactive does. Rejected for 0.1.0: registering on the builder means the set is fixed before the first page loads (a bridge added later would only appear after a reload, which TAKX panels rarely do) and needs no locking between the EDT and the JavaFX thread. Can be added later without breaking the builder method.
- An annotation on the bridge class for the name. Rejected: still tied to the class, and ProGuard configs would need to keep it.
- Namespacing custom bridges under one runtime object (`window._takx.plugins.myPlugin`). Rejected: a different access pattern from atak-reactive, where custom bridges are top-level globals.
- Refusing at injection time any name the page already defines. Rejected: in TAKX the page's bundle may run before or after the load event, so the result would depend on timing. The read-back check covers read-only built-ins the static list misses.
- Console: tag by plugin only (#6). Rejected by the ticket: two panels of one plugin need telling apart. Rate limiting is new; without it one page in a `console.log` loop fills the shared TAKX log for every plugin.

**Consequences:**
- Public API: `Builder.addBridge`, `Builder.panelName`, `ReactivePanel.panelName()`, `bridgeNames()`, `panelConsoleLines()`. `holdsBridge()` now also counts custom bridges.
- The console tag in the TAKX log changes from `[console:<plugin>]` to `[console:<plugin>/<panel>]` (e.g. `[console:takx-reactive-example/web]`). Anything grepping the old form must change.
- Console lines beyond 200 a second per panel are lost (the count is logged). Escaped messages show `\n` instead of line breaks; trailing line breaks (WebKit adds one to CSP warnings) are dropped.
- The browser-global list is a deny list, so it can miss a name; the injection read-back logs that case instead of failing silently.
- Verified in TAKX 5.8 (`scripts/takx-session.sh --checks bridges` and `--checks no-restart`): three panels (two plugin ids, and two panels of one id) each registered `exampleEcho` with a different value; each page got its own, and the log showed `[console:takx-reactive-example-bridge-a/web]`, `[console:takx-reactive-example-bridge-b/web]` and `[console:takx-reactive-example-bridge-b/second]`.

**Made by:** implementer agent, #10.
