# Host event bus behaviour (BHV-HE)

TAKX-only; replaces atak-reactive's intents (BHV-CO-25..27, Android-only). The full design, reasons and rejected
options are in #30; these clauses are its testable rules. #51 builds the Java side.

**Across runtime copies (0.3, #298).** Each plugin bundles its own runtime copy, relocated into its own package, and
the copies share one JavaFX host (`plugin.takx-reactive-javafx`). The bus still spans every plugin in the TAKX JVM:
routing lives in the host's one table (`TakxJavaFx.subscribeHostEvent`, #302), and a publish goes there through the
publishing plugin's claim (`PluginClaim.publishHostEvent`), which stamps `from` with the claimed plugin id. Everything
else stays in each copy: topic and namespace checks, the size and strict-parse rules, canonical JSON, rate limits and
the recipient's pause queue (#304). A copy holds its own open registrations strongly, since the host holds them
weakly. The clauses below hold the same between two panels of one copy and between plugins in different copies (#305).

### BHV-HE-01 — Topic grammar
- **Rule:** A topic is `<namespace>/<name>`, at most 200 characters. The namespace follows the runtime's plugin-id
  grammar (`RuntimeData.validId`: `[a-z0-9._-]{1,64}`, not `.` or `..`). The name is ASCII letters, digits and
  `. _ - : /`, with no empty segment. Matching is exact; no wildcards. Anything else is `refused:topic` (the SDK
  throws a `TypeError` before calling).
- **Verify:** `spec/fixtures/methods/publishHostEvent.json` `topic` case; runtime JUnit.
- **Refs:** JM-publishHostEvent, JM-subscribeHostEvent

### BHV-HE-02 — Who may publish where
- **Rule:** A page may publish on its own plugin's namespace (`<own id>/...`) and on another plugin's inbox
  (`<other id>/inbox/...`). Anything else is `refused:namespace`. `takx/...` is `refused:reserved` (the SDK throws
  first). The plugin ids `takx` and `unknown` are reserved: `ReactivePanel.Builder` refuses them as owners and the bus
  refuses them too. A plugin's Java code publishes through a `HostEvents` handle bound to its id, with the same rules.
  The same holds when the other plugin runs in another runtime copy: the publishing copy applies these rules, and the
  host delivers into the other copy's inbox subscribers with `from` set to the publisher's claimed id, so no copy can
  publish as another plugin.
- **Verify:** Runtime JUnit: `other/x` refused, `other/inbox/x` accepted, `takx/x` reserved. Across copies,
  `RuntimeCopiesFxTest.hostEventsReachAnotherCopysInboxThroughTheHost`: two runtime copies in separate class loaders
  over one host; A's page publishes to `B/inbox/x` and B's page and B's Java handle get it with `from: A`; A's
  `B/other` is `refused:namespace`, `takx/x` `refused:reserved`.
- **Refs:** JM-publishHostEvent

### BHV-HE-03 — The runtime stamps the sender; the payload is re-serialised
- **Rule:** The payload must be exactly one JSON value (RFC 8259, depth ≤ 64, then only whitespace), at most 64 KiB,
  else `refused:payload` / `refused:size`. The size is counted as UTF-8 bytes of the page's text before the parse and,
  again, of the **canonical script-safe text** that is delivered (`JSON.stringify` form with `<`, `>`, U+2028, U+2029
  and other control characters as `\uXXXX`, so `<` counts 6 bytes); the SDK and its mock count the same way. The runtime re-serialises it from a strict parse and only that
  text goes into the envelope. The envelope is `{"payload":<canonical>,"topic":…,"from":…,"panel":…,"self":…}`,
  payload first: `from` is the publisher's plugin id (or `takx`), `panel` its panel name or `null` for Java, `self`
  true only in the copy delivered to the publishing page. Payload keys named `from`/`panel`/`self` stay inside
  `payload`.
- **Verify:** Splice payloads (`1,"from":"x"`, `{"a":1}}`, `{"a":1},{"from":"x"}`) → `refused:payload`;
  `spec/fixtures/events/__takxHostEvent.json`.
- **Refs:** JM-publishHostEvent, EV-__takxHostEvent, TY-HostEvent

### BHV-HE-04 — Delivery is asynchronous, FIFO per publisher, pause-gated
- **Rule:** `publishHostEvent` returns before any delivery, the publisher's own included. Each recipient page gets
  its own `Platform.runLater`; each Java listener its own `SwingUtilities.invokeLater`. Order is FIFO per publisher
  and recipient, none across publishers. A paused panel queues the event in order with its other events, under
  the host events' own budget (count and bytes, so it never evicts the plugin's events, #226), and gets it on
  resume if it is still subscribed (BHV-TX-07, #186); there is no sticky value. Delivery uses a package-private path; `ReactivePanel.emit`/`TakxBridge.emit` refuse names starting with
  `__takx`. Nothing waits; no lock is held across `runLater`/`invokeLater`.
  Across runtime copies the queue is the recipient's, in the recipient's copy: the host only hands the event over, and
  `self` holds there too (the publisher's identity travels with the event).
- **Verify:** Two-panel FX test: A → B with `from: A`; B paused queues it and gets it first on resume; A gets
  `self: true`. The same with A and B in two runtime copies (`RuntimeCopiesFxTest`, #305).
- **Refs:** EV-__takxHostEvent

### BHV-HE-05 — Subscriptions are per page, exact, and end at the next page load
- **Rule:** `subscribeHostEvent`/`unsubscribeHostEvent` are idempotent. A page may hold at most 256 topics; the
  runtime ignores and logs the 257th (the SDK throws `RangeError` first). `pageLoading` and `destroy()` drop the
  page's topics; the SDK re-subscribes on `takxready`.
- **Verify:** Runtime JUnit: the 257th topic; a page-load drop.
- **Refs:** JM-subscribeHostEvent, JM-unsubscribeHostEvent

### BHV-HE-06 — Flood limits are visible to the publisher
- **Rule:** Per panel, in the publishing panel's own runtime copy: at most 100 publishes and 1 MiB of payload per second (`refused:rate`, `refused:bytes`),
  counted on the JavaFX thread. The bytes are those of the canonical script-safe text (BHV-HE-03), so the script each
  recipient runs is at most about 2 MiB a second per publishing panel. Java handle publishes are unmetered. Refusals are counted per panel and logged at
  most once a second. The SDK maps an unknown reason to `unknown`. The limits are API: raising them is compatible,
  lowering isn't.
- **Verify:** The 101st publish and 1 MiB + 1 byte within one second; a payload of `<` counted at 6 bytes each.
- **Refs:** JM-publishHostEvent
