# The host event bus: named JSON events between pages, plugins and Java, with runtime-stamped senders

**Decision:**

### What an event is
- A **topic** and a **JSON payload**. The topic is `<namespace>/<name>`:
  - The namespace is a plugin id, the owner string passed to `ReactivePanel.builder(owner, ...)`. `takx` is reserved for the runtime itself.
  - **The namespace grammar is the runtime's plugin-id grammar, exactly:** `RuntimeData.validId`, which is `[a-z0-9._-]{1,64}` and neither `.` nor `..`. The SDK follows the runtime, and plugin ids are not tightened. Ids that start with `.`, `_` or `-` work as namespaces, and uppercase namespaces are invalid because no plugin can have one.
  - **Reserved plugin ids (Phase 3):**
    - `ReactivePanel.Builder` refuses the owner `takx`, so a panel can never be stamped `from: "takx"`. The bus also refuses a publish whose owner is `takx`, as a second check.
    - `unknown` (`ConsoleRouter.UNKNOWN_OWNER`) is reserved the same way.
  - Name: ASCII letters, digits and `. _ - : /`, with no empty segments.
  - At most 200 characters. Matching is **exact**: no wildcards in 0.1.0.
- A listener receives a `HostEvent<T>`: `{ topic, payload, from, panel, self }`.
  - `from` is the publisher's plugin id, or `takx` for the runtime.
  - `panel` is the publishing panel's name (`10-custom-bridge-names.md`), or `null` when the plugin's Java code published the event.
  - `self` is true when this page published the event.
  - **The runtime stamps `from`, `panel` and `self`. The publishing page never supplies them.** The payload is nested under `payload`, so payload keys named `from`, `panel` or `self` are just data. An SDK test covers this.

### Who sees it
- Every subscriber in the TAKX JVM, on that exact topic: every panel of every plugin, and Java listeners in any app plugin.
- Topics are not private. Every plugin can subscribe to every topic. Don't put secrets in a payload.
- Events stay inside the JVM. Nothing goes to TAK Server or other devices (that is CoT's job).

### Who may publish where (impersonation)
A page may publish on:
1. **its own plugin's namespace**, `<own plugin id>/...`. Only that plugin can publish here, so the topic itself proves the sender. A listener on `nav-plugin/route-changed` knows the event came from `nav-plugin`.
2. **another plugin's inbox**, `<other plugin id>/inbox/...`. Anyone may publish here. It is how one plugin asks another to act. The receiver reads `from` to decide whether to trust the request.

A page may never publish on `takx/...`. The SDK throws a `TypeError`, and the runtime refuses it as well (`reserved`).

Java code in an app plugin publishes through a handle bound to its plugin id (see the Phase 3 plan). Java is not a security boundary in TAKX, because every plugin runs with full trust in one JVM. These rules only stop pages, which are the untrusted part, from posing as another plugin.

### Delivery
- **Asynchronous, never re-entrant.** A publish returns before any delivery happens, including the delivery back to the publishing page.
- **Delivered to the sender too**, as Android broadcasts are. `event.self` tells a page its own echo.
- **FIFO per publisher and recipient.** No ordering is guaranteed across different publishers.
- **Paused panels drop events, not queue them** (`8-panel-lifecycle.md`). Delivery goes through `BridgeInjector`'s pause-gated emit. A page that needs current state after a resume asks for it, for example by publishing to the owner's inbox.
- No sticky or last-value replay in 0.1.0.
- A page's subscriptions end at its next page load. The bridge drops them in `PanelBridge.pageLoading`, and the SDK re-subscribes on `takxready`, as `on` does (`9-event-global-name.md`).
- **Wire format:**
  - Delivery uses the existing event channel: `window.__atakBridge.emit('__takxHostEvent', envelope)`. The envelope is passed as a JSON string literal through `JSON.parse` (`9-event-global-name.md`), and the SDK adds no new global. `__takxHostEvent` uses the runtime's reserved `__takx` prefix (`10-custom-bridge-names.md`).
  - Only the bus reaches that name, through a **separate internal path** (see Phase 3 step 2). The public `ReactivePanel.emit`, and `TakxBridge.emit`, which delegates to it, refuse any event name that starts with `__takx`. So a plugin's Java code can't forge an envelope.

### Limits (flooding), and what the publisher gets
Every refusal is visible to the page. The bridge returns `'refused:<reason>'`, and `publishHostEvent` throws `HostEventRefusedError` with that `.reason`. The runtime also counts refusals per panel and logs them once a second, the same way `ConsoleRouter` rate-limits console output. Nothing is dropped silently on the publisher's side.

| Limit | Per | On excess |
|---|---|---|
| Payload: 64 KiB of UTF-8 JSON | event | SDK: `RangeError`. Runtime: `refused:size` |
| 100 publishes a second | panel | `refused:rate` |
| **1 MiB of payload a second** (UTF-8 bytes) | panel | `refused:bytes` |
| 256 subscribed topics | page | SDK: `subscribeHostEvent` throws `RangeError`; the hooks log it. Runtime: ignores the subscription and logs it, as a second check |

- **What the limits count** (#51, review round 1 on PR #60): the size cap and the byte budget count the UTF-8 bytes of the **canonical payload text that is delivered**, not the page's text. The canonical text escapes `<`, `>`, U+2028, U+2029 and control characters as six-character `\uXXXX`, so a 64 KiB page text of `<` would otherwise grow sixfold. The runtime checks size on the page's text before the parse (the SDK's `RangeError` check), and again on the canonical text after it.
- **Worst case on the shared JavaFX thread:** at most 1 MiB/s of canonical payload per publishing panel, and the script that carries it at most doubles it (only `\` and `"` are escaped again). That is about 2 MiB/s of script per recipient, plus the stamped fields, multiplied by the number of recipients. Each delivery is one `executeScript` plus a `JSON.parse` of that payload.
  - With the count limit alone, the worst case would have been 6.4 MB/s per recipient. The byte budget brings it down to 1 MiB/s.
  - A page can add itself as a recipient, but that only doubles its own cost.
  - The rate limit also stops a listener that republishes what it receives from storming the bus.
- **Fan-out:** each recipient gets its own `Platform.runLater`. The runtime parses and re-serialises the payload once per publish, never per recipient, and never blocks the publisher.

### SDK API (TAKX-only additions; replace atak-reactive's intents)
| `@takx-reactive/sdk` | replaces in `@atak-reactive/sdk` |
|---|---|
| `publishHostEvent(topic, payload?): void`. A plain function that throws bridge errors, invalid topics and payloads, and refusals | `sendBroadcast(action, extras?)` |
| `subscribeHostEvent(topic, fn): () => void` | `registerAction(action)` + `on('intentReceived', fn)` |
| `unsubscribeHostEvent(topic, fn)` | `unregisterAction(action)` + `off(...)` |
| `useHostEvent<T>(topic): HostEvent<T> \| null` | `useIntent(action): IntentData \| null` |
| `useHostEventCallback<T>(topic, cb)` | `useIntentCallback(action, cb)` |
| types `HostEvent<T>`, `HostEventListener<T>`, `HostEventRefusal`; class `HostEventRefusedError` | `IntentData { action, extras }` |

**Porting guide:**

| atak-reactive code | `@takx-reactive/sdk` |
|---|---|
| Plugin B asks plugin A to act: `sendBroadcast('com.a.DO_THING', {uid})` in B, with `useIntentCallback('com.a.DO_THING', cb)` in A | B: `publishHostEvent('a-plugin/inbox/do-thing', {uid})`. A: `useHostEventCallback('a-plugin/inbox/do-thing', e => { if (trusted(e.from)) act(e.payload.uid) })`. A subscribes to its **own inbox** and checks `from`. |
| Plugin A announces something to whoever listens: `sendBroadcast('com.a.UPDATED', extras)` | A: `publishHostEvent('a-plugin/updated', payload)`. Listeners: `useHostEvent('a-plugin/updated')`, and the topic proves the sender. |
| Intents to or from **ATAK core** actions (`com.atakmap.android.maps.*`, `com.atakmap.android.cot.*`, ...) | **No bus equivalent in 0.1.0.** No `takx/` topics are defined. Use the typed SDK features instead (`mapClick`, `itemSelected`, `panTo`, `sendCot`, ...). Future `takx/` topics are additive. |
| Direct `on('intentReceived', fn)` / `off(...)`, filtering `data.action` itself | One `subscribeHostEvent(topic, fn)` per topic. There is no catch-all, because wildcards are deferred. `on('intentReceived')` still compiles through the custom-name overload but never fires (`25-event-map-and-on-off.md`). |
| Handler reads `data.action` / `data.extras.uid` | `event.topic` / `event.payload.uid`. Extras were flattened to scalars; payloads are any JSON value. |

**#25 rules:**
- `publishHostEvent` is a feature call. It uses `callBridge` and throws `BridgeUnavailableError`. It also throws `HostEventRefusedError` when the runtime refuses the event. It returns `void`: every failure is a throw.
- `subscribeHostEvent`/`unsubscribeHostEvent` are subscriptions like `on`/`off`, and they **never throw a bridge error**.
  - Before injection they are recorded locally and replayed on `takxready`.
  - On a bridge without the bus they warn once per method through `callBridgeOr`, and the listener never fires. `isSupported('subscribeHostEvent')` probes for this.
  - They do throw for programming errors: a `TypeError` for an invalid topic, and a `RangeError` for a 257th topic.
- The hooks catch those errors and log them, so they can't unmount the panel.
- A listener that throws is logged and doesn't stop the other listeners.
- `useHostEventCallback` always calls the latest callback, through a ref. atak-reactive's `useIntentCallback` froze the first one (`useCallback(cb, [])`). The hook's shape is unchanged.
- `useHostEvent` returns `null` again after its topic changes.

**Mock:**
- Outside TAKX it loops published events back to this page's subscribed topics, on a later task.
- It builds the envelope the way the runtime will: payload first, stamped fields `from: 'mock'`, `panel: 'mock'`, `self: true` after it.
- It applies the runtime's checks and reason codes: topic, `takx/`, exactly one JSON value (`JSON.parse`, which refuses `1,"from":"x"`), size, count and bytes per second.
- It can't check namespace ownership, because a page outside TAKX has no plugin id.

**`NativeBridge`** (`HostEventsBridge`) keeps #25's names:
- `publishHostEvent(topic, payloadJson): string` returns `'true'` or `'refused:<reason>'`, where the reason is one of `topic`, `namespace`, `reserved`, `payload`, `size`, `rate`, `bytes`. The SDK maps an unknown reason to `unknown`.
- `subscribeHostEvent(topic)` and `unsubscribeHostEvent(topic)` are `void`.

### Phase 3: the Java side
1. **`HostEventBus` in the runtime** (the library plugin, `dev.atakreactive.takx.runtime`): one per JVM, as `ConsoleRouter` is. The registry is plain Java with no CDI, because the runtime has no CDI beans (`8-panel-lifecycle.md`).
   - **Registry threading:** `ConcurrentHashMap<String, CopyOnWriteArraySet<Subscriber>>`. Page subscribe and unsubscribe run on the FX thread; Java `subscribe`, `close` and `publish` run on any thread; `destroy()` runs on the EDT. Subscriptions are rare and publishes are frequent, so copy-on-write fits.
     - Add and remove use `computeIfPresent`/`compute`, so an empty set is removed atomically and a concurrent add can't be lost.
     - Fan-out iterates a snapshot (the COW set's iterator), so it never throws `ConcurrentModificationException`.
     - **No lock is held across `runLater`/`invokeLater`, and nothing waits.**
     - A subscriber removed during a fan-out may still get that one event. The page's SDK has already dropped its listener, and a closed Java listener is skipped by a `closed` flag.
   - A subscriber is either a panel (a `ReactivePanel`) or a Java listener. `ReactivePanel.destroy()` removes all of the panel's subscriptions, and so does `pageLoading`. Each panel also keeps its own topic set, which bounds it to 256 and makes removal O(topics).
   - **Rate buckets:** a page's count and byte bucket belongs to its panel and is used only on the **FX thread**, where every page publish arrives. Plain fields, no synchronisation. Java handle publishes are trusted and unmetered.
2. **Bridge methods in `TakxBridge`** (JavaFX thread, called by WebKit):
   - `subscribeHostEvent` and `unsubscribeHostEvent` update the bus for this panel. The 257th topic is ignored and logged.
   - `publishHostEvent` checks the following, in this order, and returns `'refused:<reason>'` on the first failure:
     - topic grammar and length (`topic`);
     - the namespace rule: own `owner`, `<other>/inbox/...`, never `takx` (`namespace`, `reserved`);
     - payload size of at most 64 KiB UTF-8 (`size`);
     - **strict whole-value JSON** (`payload`). A small strict JSON parser in the runtime, which has no JSON library: one value, then only whitespace to the end of input; RFC 8259 grammar; no NaN or comments; nesting depth at most 64. The parser **re-serialises** the value into canonical text. Only that re-serialised text is ever placed in an envelope, never the page's text. A prefix check or a lenient parse is not acceptable.
     - the panel's count and byte buckets (`rate`, `bytes`).
   - It then builds the envelope with the payload **first** and the stamped fields **after** it: `{"payload":<canonical>,"topic":…,"from":owner,"panel":panelName,"self":…}`. Because of the strict parse, `<canonical>` is exactly one value, so it can't add keys. Even if it could, `JSON.parse` keeps the last duplicate, and the stamped fields come last. Only `self` differs per recipient. Then it returns `'true'`.
   - **Delivery path:** the bus calls a **package-private** `ReactivePanel.deliverHostEvent(String envelope)`. That calls the package-private `BridgeInjector.emit("__takxHostEvent", envelope)`, which is pause-gated and queues `Platform.runLater`. That keeps delivery FIFO, asynchronous and never re-entrant, and it drops events for paused panels.
   - The public `ReactivePanel.emit` (and so `TakxBridge.emit`) refuses names that start with `__takx`, with an `IllegalArgumentException`. Only code inside `dev.atakreactive.takx.runtime` can reach the delivery path.
3. **Java API for app plugins:**
   - `ReactiveRuntime.hostEvents(String pluginId)` returns a `HostEvents` handle bound to that id. `pluginId` must pass `validId` and isn't `takx` or `unknown`.
     - `publish(topic, json)` applies the same namespace rules and the same strict parse, and stamps `panel: null`.
     - `subscribe(topic, HostEventListener)` returns an `AutoCloseable`.
   - **Threading rule:** the bus never waits. The FX thread only queues to the EDT (`invokeLater`, never `invokeAndWait`), and the EDT only queues to the FX thread (`runLater`). **The EDT never waits on the JavaFX thread.**
     - Listeners are called on the **EDT** through `SwingUtilities.invokeLater`, because TAKX's APIs are EDT-bound.
     - Java may publish on any thread. Panel deliveries go through `deliverHostEvent`, which queues to the FX thread.
   - `HostEvents` is `AutoCloseable` too. A plugin closes its handle in `stop()`, which removes all of its listeners. A handle that is still open when its plugin id's last panel is destroyed is logged as a leak.
   - A thrown listener is logged with the plugin id and doesn't stop delivery.
4. **Optional CDI bridge (deferred, not in 0.1.0):** a `HostEventFired` CDI event that implements `gov.takx.api.event.CrossContainerEvent`. TAKX's `CrossContainerEventDistributor` refires such events into dependent containers, so app plugins could `@Observes` bus events. It needs a CDI bean in a plugin and decisions on qualifiers, so the registry API above comes first.
5. **Tests:**
   - Runtime unit tests for every refusal reason:
     - an impersonation attempt (`other/x`) and an inbox publish;
     - `takx/`, and the owner `takx` refused by the builder;
     - oversize;
     - **splice payloads** (`1,"from":"nav-plugin","self":false`, `{"a":1}}`, `{"a":1},{"from":"x"}`), each refused as `payload`;
     - payload keys named `from`/`panel`/`self` delivered nested, with the stamped fields unchanged;
     - the 101st publish, and 1 MiB + 1 byte, within one second;
     - the 257th topic;
     - a page-load drop.
   - A concurrency test: subscribe, unsubscribe and publish from the EDT, FX and a pool thread at once, with no exception and the final registry as expected.
   - An FX test with two panels of two owners: an event from A reaches B with `from: A`; a paused B drops it; A gets `self: true`. `ReactivePanel.emit("__takxHostEvent", …)` throws.
   - A Test page check (#32), skipped when `isSupported('publishHostEvent')` is false.

**Context:** #30, and review round 1 on PR #37 (envelope forging, the delivery path, the id grammar, the byte budget and topic cap, registry threading, the porting guide). Roadmap #1 Phase 2 calls for a host event bus as the cross-platform replacement for intents; Phase 3 has its Java side. The bus replaces the intents dropped in `25-sdk-port-scope.md`, and uses the event channel from `9-event-global-name.md`. atak-reactive's `IntentBridge` used `AtakBroadcast` with any action, unstamped senders, extras flattened to scalars, and no limits.

**Options considered:**
- *Publish anywhere, with only a stamped `from`.* This is the ATAK model. Rejected because a listener on `a/x` would assume the event came from `a`, and every receiver would have to check `from` to stay safe. Under the ownership rule the topic itself is proof of the sender, and `inbox/` keeps the request pattern open, with `from` stamped.
- *Owner-only namespaces with no inbox.* Rejected: plugin B couldn't send a request to plugin A without A subscribing to B's namespace in advance.
- *Per-plugin ACLs (an owner lists who may publish to which topics).* Rejected for 0.1.0: it needs a declaration API and makes the bus harder to explain. Adding it later doesn't break anything.
- *Wildcard or prefix subscriptions.* Deferred: they make fan-out cost harder to predict, and exact match ports intents one to one. Adding them later doesn't break anything.
- *Relative topics, where the runtime prefixes the own namespace.* Rejected: delivered topics would differ from subscribed ones, or the SDK would need the plugin id before injection. Plugin authors already know their own plugin id.
- *A separate global, or one event name per topic (`on(topic)`).* Rejected: one reserved channel name keeps plugin events and bus topics from colliding, and adds nothing to `window`.
- *Queue events for paused panels, or keep sticky last values.* Rejected for the same reasons as in `8-panel-lifecycle.md`.
- *`subscribeHostEvent` throwing bridge errors, as plain functions do.* Rejected: it is a subscription like `on`. Throwing before `takxready` would make every early subscription fail, though `on` handles the same case by replaying it.
- *Tighten plugin ids to the SDK's first namespace grammar* (alphanumeric first character, mixed case). Rejected: it would break existing valid ids (`_tools`), and asset-server data directories are already keyed by `validId`. Matching the SDK to the runtime changes nothing that already works.
- *Refusal as `false` (the first version) or a silent drop.* Rejected in review: a page couldn't tell "over the rate limit" from "wrong namespace". A thrown `HostEventRefusedError` with a reason is visible and catchable.
- *Splicing the page's payload text after the stamped fields, checked with a validation parse* (the first version). Rejected in review: a lenient or prefix parser would let `,"from":…` override the sender. Now the parse is strict, the runtime re-serialises the value, and the stamped fields come last.

**Consequences:**
- **Parity allowlist (#31), `takx-only`:** `publishHostEvent`, `subscribeHostEvent`, `unsubscribeHostEvent`, `useHostEvent`, `useHostEventCallback`, `HostEvent`, `HostEventListener`, `HostEventRefusal`, `HostEventRefusedError`. The intents stay `android-only`, and the allowlist entry names this bus as the replacement.
- Plugin authors must use their plugin id as the topic namespace, so two plugins with the same id would share one namespace. Plugin ids are already meant to be unique (asset servers and console tags are keyed by them).
- Phase 3 reserves the plugin ids `takx` and `unknown` in `ReactivePanel.Builder`.
- Phase 3 adds a small strict JSON parser and serialiser to the runtime, which has no JSON dependency today.
- Until Phase 3, a real TAKX makes `publishHostEvent` throw `BridgeMethodMissingError`, and subscriptions never fire, with one warning. The mock works fully in a browser.
- The limits (64 KiB, 100/s, 1 MiB/s, 256 topics) are API: raising them later is compatible, lowering them is not.
- `self` is computed per recipient, so the runtime builds one envelope string per recipient.

**Made by:** implementer agent, #30. Revised after review round 1 on PR #37.
