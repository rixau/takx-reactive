# The host event bus's Java side: how the bridge reaches the bus, and the Java API's shape

**Decision:** #51 builds `30-host-event-bus.md` "Phase 3: the Java side" as written. These are the points where the
plan left a choice open, or where the code adds to it.

### 1. The bridge reaches the bus through public, JavaFX-only methods on `ReactivePanel` (public runtime API)
- `ReactivePanel.publishHostEvent(topic, payloadJson): String`, `subscribeHostEvent(topic)`,
  `unsubscribeHostEvent(topic)`: the page's operations, as this panel. They throw `IllegalStateException` off the
  JavaFX thread, because the panel's count and byte buckets are plain fields used only there.
- lib's `HostEventsDomain` calls them through `BridgeContext.HostEventPort` (the real one is `PanelTarget`), and never
  lets anything throw into the page. Before a panel exists, which is before any page can call, it answers
  `'refused:unavailable'`; the SDK maps that to `unknown`.
- Also public: `ReactivePanel.hostEventRefusals()` (diagnostics).
- **Why:** the rules, limits and delivery must be one implementation shared by every plugin's pages, so they live in
  the runtime (`HostEventBus`, `PanelHostEvents`, `HostEventRules`). lib is a different package, so it needs a public
  entry. A plugin's own Java can call these too, but only as its own panel, metered like its page, and Java is not a
  security boundary in TAKX anyway (`30-…`, "Who may publish where").
- The delivery path stays package-private, as planned: `ReactivePanel.deliverHostEvent(envelope, stillWanted)` →
  `BridgeInjector.emitHostEvent`. `BridgeInjector.emit`, `ReactivePanel.emit` (both overloads) and `TakxBridge.emit`
  refuse names starting with `__takx`.

### 2. Page generations gate delivery (as #44 did for streams)
`deliverHostEvent` takes a `stillWanted` check, asked on the JavaFX thread just before the script runs: same page
generation (bumped in the runtime's own page-loading hook, which `BridgeInjector` runs before the bridge's
`pageLoading`), panel not destroyed, topic still subscribed. The generation is read before the subscription check.
So an event fanned out to the old page never reaches the new one, even if the new page subscribes the same topic.

### 3. The Java API
- `ReactiveRuntime.hostEvents(pluginId)` returns a new `HostEvents` handle each call. Several per plugin id are
  allowed, and each is closed on its own.
- `HostEvents.publish(topic, json)` throws `HostEventRefusedException` (an `IllegalArgumentException` with
  `reason()`) for `topic`, `namespace`, `reserved`, `size` or `payload`. `null` publishes JSON `null`.
- **Java publishes are held to the 64 KiB payload limit too.** `30-…` only says "the same namespace rules and the
  same strict parse"; the limit protects the pages that receive the event, whoever sent it. Java stays unmetered
  (no rate or byte budget), as planned.
- `subscribe(topic, HostEventListener)` returns `HostEvents.Subscription` (`AutoCloseable`). Java may subscribe to
  any valid topic, `takx/…` included; there is no 256-topic cap for Java.
- `HostEvent` is a record: `topic`, `payloadJson` (canonical text; `payload()` parses it), `from`, `panel` (null for
  Java), and `self`, which is true when the receiving handle published the event itself, the Java counterpart of a
  page's own echo.
- The leak check runs on a panel's `destroy()`: when it was the last live panel of its owner, every still-open handle
  of that plugin id is logged once.

### 4. Refusal log
Per panel: the first refusal is logged at once, the rest are counted and summarised about a second later (a daemon
timer hands the summary to the JavaFX thread, as `ConsoleRouter` does for dropped console lines). Ignored
subscriptions (invalid topic, 257th) are logged as warnings for the first five per page, then at debug.

### 4b. Review round 1 on PR #60
- **The limits count what is delivered.**
  - The 64 KiB cap and the 1 MiB/s budget used to count the publisher's text. The envelope carries the canonical
    text, whose script-safe escapes make `<` six characters. A 64 KiB payload of `<` became a 459 KB script for each
    recipient, about 6.3 MB/s from one panel.
  - Now `size` is checked twice. It is checked on the page's text before the parse, so the contract's check order
    holds. It is checked again on the canonical text's UTF-8 bytes (`HostEventRules.deliveredBytes`). The `bytes`
    budget meters that same canonical count.
  - Java publishes get the same second check.
  - Bound: the emit script at most doubles the canonical text, so the worst case is about 128 KiB of script per event
    and about 2 MiB/s per publishing panel per recipient. `30-…` is updated with these figures.
  - Round 2: the SDK counts the same way. `deliveredBytes` in `hostEventRules.ts` gives the canonical script-safe
    size, which both the `RangeError` check and the mock's `size`/`bytes` use. So a page that passes in the browser
    passes in TAKX. Spec BHV-HE-03/06 now say which text is counted.
- **`HostEvents.subscribe` racing `close()`.** If the subscription was closed before it was registered, `close()`
  became a no-op, and the registration stayed forever. The undo is now unguarded, as in the panel fix.
  - The leak check now also sweeps the registry when a plugin's last panel is destroyed. It removes and logs any of
    that plugin's subscriptions that are closed or belong to a closed handle.
  - Test: `HostEventBusTest.subscribeRacingCloseLeavesNothingRegistered` failed at round 415 without the fix.

### 5. The strict parser's `\u` escapes are ASCII only
`Json`'s parser used `Character.digit`, which accepts digits of any script (`"\u０１２３"` parsed). It now takes only
`0-9a-fA-F`, as RFC 8259 says. Found while writing the bus's payload tests; `HostEventBusTest` covers it.

### 6. The example's Java side and its Test page check
`ExamplePlugin` opens a handle in `start()` and closes it in `stop()`. It answers every event on
`takx-reactive-example/java/ping` with the same payload on `…/java/pong`. The new Test page check
`host-event-from-java` publishes a ping and requires the pong with `panel: null`, `from: takx-reactive-example`,
`self: false`. Cross-panel delivery in TAKX isn't checked: the example has one panel with the real bridge (the second
panel, `test-page-stub-bridge`'s, has a stub bridge on purpose), so it's covered by `HostEventFxTest` with two real
panels of two owners, and in TAKX by the loopback (`host-event-round-trip`, `use-host-event`) and the Java echo.

**Context:** #51 (Phase 3), PR for #51. Inputs: `30-host-event-bus.md` (the plan), `44-bridge-split.md` (shared
`Json`, the gated emit, file ownership), spec `hostevents.yaml`/`hostevents.md` and its fixtures.

**Options considered:**
- *Bus rules in lib, next to the domain.* Rejected: each app plugin compiles its own copy of lib, so the rules and
  limits could differ between plugins in one JVM, and the bus itself must be one per JVM in the runtime.
- *A public "page endpoint" object instead of methods on `ReactivePanel`.* Same reach, one more public type; the
  panel already is the page's identity (owner, panel name).
- *Package-private bus methods reached from lib by reflection.* Rejected: brittle, and hides an API that exists.
- *No size limit on Java publishes.* Rejected: a Java plugin could push multi-megabyte envelopes into every
  subscribed page; the limit costs a trusted publisher nothing.
- *`self` always false for Java listeners.* Rejected: a plugin that publishes and listens on one topic wants to
  recognise its own events, as a page does.

**Consequences:**
- New public runtime API: `ReactiveRuntime.hostEvents`, `HostEvents` (+ `Subscription`), `HostEvent`,
  `HostEventListener`, `HostEventRefusedException`, `ReactivePanel.publishHostEvent`/`subscribeHostEvent`/
  `unsubscribeHostEvent`/`hostEventRefusals`. The `__takx` refusal on the public emits is a behaviour change for any
  plugin that used such a name (none should: the prefix was already reserved by `10-custom-bridge-names.md`).
- `ReactivePanel.Builder` refuses the owners `takx` and `unknown`.
- Reversible: the panel methods could move to another type later with a deprecation; the handle API follows `30-…`.

**Made by:** implementer agent, #51.
