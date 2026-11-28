# The host event bus: named JSON events between pages, plugins and Java, with runtime-stamped senders

**Decision:**

### What an event is
- A **topic** and a **JSON payload**. The topic is `<namespace>/<name>`:
  - The namespace is a plugin id, the owner string passed to `ReactivePanel.builder(owner, ...)`. `takx` is reserved for the runtime itself.
  - Namespace: `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`. Name: ASCII letters, digits and `. _ - : /`, with no empty segments.
  - At most 200 characters. Matching is **exact**: no wildcards in 0.1.0.
- A listener receives a `HostEvent<T>`: `{ topic, payload, from, panel, self }`.
  - `from` is the publisher's plugin id, or `takx` for the runtime.
  - `panel` is the publishing panel's name (`10-custom-bridge-names.md`), or `null` when the plugin's Java code published the event.
  - `self` is true when this page published the event.
  - **The runtime stamps `from`, `panel` and `self`. The publishing page never supplies them.**

### Who sees it
- Every subscriber in the TAKX JVM, on that exact topic: every panel of every plugin, and Java listeners in any app plugin.
- Topics are not private. Every plugin can subscribe to every topic. Don't put secrets in a payload.
- Events stay inside the JVM. Nothing goes to TAK Server or other devices (that is CoT's job).

### Who may publish where (impersonation)
A page may publish on:
1. **its own plugin's namespace**, `<own plugin id>/...`. Only that plugin can publish here, so the topic itself proves the sender. A listener on `nav-plugin/route-changed` knows the event came from `nav-plugin`.
2. **another plugin's inbox**, `<other plugin id>/inbox/...`. Anyone may publish here. It is how one plugin asks another to act. The receiver reads `from` to decide whether to trust the request.

A page may never publish on `takx/...`. The SDK throws a `TypeError`, and the runtime refuses it as well.

Java code in an app plugin publishes through a handle bound to its plugin id (see the Phase 3 plan). Java is not a security boundary in TAKX, because every plugin runs with full trust in one JVM. These rules only stop pages, which are the untrusted part, from posing as another plugin.

### Delivery
- **Asynchronous, never re-entrant.** A publish returns before any delivery happens, including the delivery back to the publishing page.
- **Delivered to the sender too**, as Android broadcasts are. `event.self` tells a page its own echo.
- **FIFO per publisher and recipient.** No ordering is guaranteed across different publishers.
- **Paused panels drop events, not queue them** (`8-panel-lifecycle.md`). Each delivery is a `ReactivePanel.emit`. A page that needs current state after a resume asks for it, for example by publishing to the owner's inbox.
- No sticky or last-value replay in 0.1.0.
- A page's subscriptions end at its next page load. The bridge drops them in `PanelBridge.pageLoading`, and the SDK re-subscribes on `takxready`, as `on` does (`9-event-global-name.md`).
- **Wire format:** delivery uses the existing event channel. The runtime calls `window.__atakBridge.emit('__takxHostEvent', envelope)`, with the envelope passed as a JSON string literal through `JSON.parse` (`9-event-global-name.md`). The SDK adds no new global. `__takxHostEvent` uses the runtime's reserved `__takx` prefix (`10-custom-bridge-names.md`). In Phase 3, `ReactivePanel.emit` refuses event names that start with `__takx`, so a plugin's own Java code can't forge an envelope.

### Limits (flooding)
- **Payload:** at most 64 KiB of UTF-8 JSON. The SDK throws a `RangeError` and the runtime refuses anything larger. Send a reference (a uid or a key) rather than bulk data.
- **Publish rate:** 100 per second per panel. A publish over the limit returns `false`. The runtime counts refusals and logs them once a second per panel, the same way `ConsoleRouter` rate-limits console output. The rate limit also stops a listener that republishes what it receives from storming the bus.
- **Subscriptions:** at most 256 topics per panel. Further `subscribeHostEvent` calls are ignored and logged.
- **Fan-out:** each recipient gets its own `Platform.runLater`. The runtime copies the payload text once per recipient, never parses it per recipient, and never blocks the publisher.

### SDK API (TAKX-only additions; replace atak-reactive's intents)
| `@takx-reactive/sdk` | replaces in `@atak-reactive/sdk` |
|---|---|
| `publishHostEvent(topic, payload?): boolean`, a plain function that throws bridge errors, invalid topics and invalid payloads | `sendBroadcast(action, extras?)` |
| `subscribeHostEvent(topic, fn): () => void` | `registerAction(action)` + `on('intentReceived', fn)` |
| `unsubscribeHostEvent(topic, fn)` | `unregisterAction(action)` + `off(...)` |
| `useHostEvent<T>(topic): HostEvent<T> \| null` | `useIntent(action): IntentData \| null` |
| `useHostEventCallback<T>(topic, cb)` | `useIntentCallback(action, cb)` |
| types `HostEvent<T>`, `HostEventListener<T>` | `IntentData { action, extras }` |

- **Porting an intent:** `sendBroadcast('com.x.ACTION', {uid})` becomes `publishHostEvent('x-plugin/action', {uid})`. A handler that read `data.extras.uid` reads `event.payload.uid`. Extras were flattened to strings and numbers; payloads are any JSON value.
- **#25 rules:**
  - `publishHostEvent` is a feature call. It uses `callBridge` and throws `BridgeUnavailableError`.
  - `subscribeHostEvent`/`unsubscribeHostEvent` are subscriptions like `on`/`off`. They **never throw a bridge error**. Before injection they are recorded locally and replayed on `takxready`. On a bridge without the bus they warn once per method through `callBridgeOr`, and the listener never fires; `isSupported('subscribeHostEvent')` probes for this. They do throw a `TypeError` for an invalid topic, which is a programming error.
  - The hooks catch that `TypeError` and log it, so a bad topic can't unmount the panel.
  - A listener that throws is logged and doesn't stop the other listeners.
- `useHostEventCallback` always calls the latest callback, through a ref. atak-reactive's `useIntentCallback` froze the first one (`useCallback(cb, [])`). The hook's shape is unchanged.
- `useHostEvent` returns `null` again after its topic changes.
- **Mock:** outside TAKX it loops published events back to this page's subscribed topics on a later task, stamped `from: 'mock'`, `panel: 'mock'`, `self: true`. It applies the topic, `takx/`, JSON, size and rate rules. It can't check namespace ownership, because a page outside TAKX has no plugin id.
- **`NativeBridge`** (`HostEventsBridge`) keeps #25's names: `publishHostEvent(topic, payloadJson): string` (`'true'`/`'false'`), and `subscribeHostEvent(topic)` and `unsubscribeHostEvent(topic)`, both `void`.

### Phase 3: the Java side
1. **`HostEventBus` in the runtime** (the library plugin, `dev.atakreactive.takx.runtime`): one per JVM, as `ConsoleRouter` is.
   - It holds `topic → subscribers`. A subscriber is either a panel (a weak key on its `ReactivePanel`) or a Java listener. Removal is O(1).
   - `ReactivePanel.destroy()` removes all of the panel's subscriptions.
   - The registry is plain Java with no CDI, because the runtime has no CDI beans (`8-panel-lifecycle.md`).
2. **Bridge methods in `TakxBridge`** (JavaFX thread, called by WebKit):
   - `subscribeHostEvent` and `unsubscribeHostEvent` update the bus for this panel. They are dropped in `pageLoading` together with `subscriptions`.
   - `publishHostEvent` checks the following, in this order, and returns `'false'` on the first failure:
     - topic grammar and length;
     - the namespace rule (own `owner`, `<other>/inbox/...`, never `takx`);
     - payload size of at most 64 KiB UTF-8;
     - that the payload parses as JSON (one parse, to validate);
     - the panel's rate bucket.
   - It then builds the envelope `{"topic":…,"from":owner,"panel":panelName,"self":…,"payload":<payloadJson>}` once per recipient (only `self` differs) and returns `'true'`.
   - Delivery is `recipient.emit("__takxHostEvent", envelope)`, which queues `Platform.runLater`. That keeps delivery FIFO, asynchronous and never re-entrant, and it drops events for paused panels.
3. **Java API for app plugins:**
   - `ReactiveRuntime.hostEvents(String pluginId)` returns a `HostEvents` handle bound to that id. It has `publish(topic, json)`, under the same namespace rules, with `panel: null`, and `subscribe(topic, HostEventListener) → AutoCloseable`.
   - Listeners are called on the **EDT** through `SwingUtilities.invokeLater`, because TAKX's APIs are EDT-bound. Publishing from Java is allowed on any thread. Panel deliveries go through `emit`, which queues to the FX thread.
   - **Threading rule:** the bus never waits. The FX thread only queues to the EDT (`invokeLater`, never `invokeAndWait`), and the EDT only queues to the FX thread (`runLater`). **The EDT never waits on the JavaFX thread.**
   - `HostEvents` is `AutoCloseable` too. A plugin closes its handle in `stop()`, which removes all of its listeners. A handle that is still open when its plugin id's last panel is destroyed is logged as a leak.
   - A thrown listener is logged with the plugin id and doesn't stop delivery.
4. **Optional CDI bridge (deferred, not in 0.1.0):** a `HostEventFired` CDI event that implements `gov.takx.api.event.CrossContainerEvent`. TAKX's `CrossContainerEventDistributor` refires such events into dependent containers, so app plugins could `@Observes` bus events. It needs a CDI bean in a plugin and decisions on qualifiers, so the registry API above comes first.
5. **Tests:**
   - Runtime unit tests for every refusal rule: an impersonation attempt (`other/x`), an inbox publish, `takx/`, oversize, bad JSON, the 101st publish within one second, and a page-load drop.
   - An FX test with two panels of two owners: an event from A reaches B with `from: A`; a paused B drops it; A gets `self: true`.
   - A Test page check (#32), skipped when `isSupported('publishHostEvent')` is false.
   - Add `ReactivePanel.emit` refusing `__takx*` names.

**Context:** #30. Roadmap #1 Phase 2 calls for a host event bus as the cross-platform replacement for intents; Phase 3 has its Java side. The bus replaces the intents dropped in `25-sdk-port-scope.md`, and uses the event channel from `9-event-global-name.md`. atak-reactive's `IntentBridge` used `AtakBroadcast` with any action, unstamped senders, extras flattened to scalars, and no limits.

**Options considered:**
- *Publish anywhere, with only a stamped `from`.* This is the ATAK model. Rejected because a listener on `a/x` would assume the event came from `a`, and every receiver would have to check `from` to stay safe. Under the ownership rule the topic itself is proof of the sender, and `inbox/` keeps the request pattern open, with `from` stamped.
- *Owner-only namespaces with no inbox.* Rejected: plugin B couldn't send a request to plugin A without A subscribing to B's namespace in advance.
- *Per-plugin ACLs (an owner lists who may publish to which topics).* Rejected for 0.1.0: it needs a declaration API and makes the bus harder to explain. Adding it later doesn't break anything.
- *Wildcard or prefix subscriptions.* Deferred: they make fan-out cost harder to predict, and exact match ports intents one to one. Adding them later doesn't break anything.
- *Relative topics, where the runtime prefixes the own namespace.* Rejected: delivered topics would differ from subscribed ones, or the SDK would need the plugin id before injection. Plugin authors already know their own plugin id.
- *A separate global, or one event name per topic (`on(topic)`).* Rejected: one reserved channel name keeps plugin events and bus topics from colliding, and adds nothing to `window`.
- *Queue events for paused panels, or keep sticky last values.* Rejected for the same reasons as in `8-panel-lifecycle.md`.
- *`subscribeHostEvent` throwing bridge errors, as plain functions do.* Rejected: it is a subscription like `on`. Throwing before `takxready` would make every early subscription fail, though `on` handles the same case by replaying it.

**Consequences:**
- **Parity allowlist (#31), `takx-only`:** `publishHostEvent`, `subscribeHostEvent`, `unsubscribeHostEvent`, `useHostEvent`, `useHostEventCallback`, `HostEvent`, `HostEventListener`. The intents stay `android-only`, and the allowlist entry names this bus as the replacement.
- Plugin authors must use their plugin id as the topic namespace, so two plugins with the same id would share one namespace. Plugin ids are already meant to be unique (asset servers and console tags are keyed by them).
- Until Phase 3, a real TAKX makes `publishHostEvent` throw `BridgeMethodMissingError`, and subscriptions never fire, with one warning. The mock works fully in a browser.
- The limits (64 KiB, 100/s, 256 topics) are API: raising them later is compatible, lowering them is not.
- `self` is computed per recipient, so the runtime builds one envelope string per recipient.

**Made by:** implementer agent, #30.
