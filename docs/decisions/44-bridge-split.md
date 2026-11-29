# The bridge split: per-domain interfaces with default methods, a strict JSON codec in the runtime, gated streams

**Decision:**

### 1. Layout: one public interface plus one package-private domain class per `bridge.ts` domain
- `TakxBridge` stays the one object WebKit sees as `window._takx`, and its public Java API (`new TakxBridge(env)`,
  `emit`, `isSubscribed`, `subscriptions`) is unchanged. It now `implements` one public Java interface per
  `NativeBridge` domain, named as in `bridge.ts`: `CoreBridge` (its own methods, #9), `LocationBridge`,
  `CoordsBridge`, `MarkersBridge`, `MapItemsBridge`, `MapGroupsBridge`, `PreferencesBridge`, `ShapesBridge`,
  `CotBridge`, `DropdownBridge`, `HostEventsBridge`.
- A domain's JS methods are **default methods** of its interface, each one line delegating to the package-private
  domain class (`default String getSelfLocation() { return Domains.of(this).location.getSelfLocation(); }`).
  `Domains` creates every domain object up front, so a feature ticket edits only its own interface, domain class and
  tests, and **no shared line**.
- Until a ticket adds a method, the interface is empty: the page sees nothing, the SDK reports the method missing,
  and the Test page keeps skipping with `bridge has no X`.
- The interfaces must be public: WebKit only calls methods declared in public types. Verified in a real WebView
  (`runtime/.../CustomBridgeFxTest.defaultInterfaceMethodsAreCallableFromThePage`). `Class.getMethods()`, which
  `HeadlessChecks.methodsOf` uses for the Test page verdict, includes default methods (`LayoutTest`).
- Every domain class holds its **pending lists** (`PENDING`: methods and events not implemented yet; `EVENTS`: the
  events it emits). `ContractTest` (lib) checks `TakxBridge` against `sdk/src/types/bridge.ts`, `types/events.ts` and
  `spec/`:
  - every method is implemented (with matching arity and wire types) or pending, never both;
  - every event is emitted or pending;
  - no public method is unknown to the SDK;
  - every fixture round-trips through the codec, and `encoding.json` matches exactly;
  - every implemented method's fixture is run by some lib test.

### 2. Shared plumbing: `BridgeContext`
One context per bridge, the only route a domain has to TAKX and the page:
- **`TakxServices`:** the program environment plus any TAKX service by type, resolved on the EDT and cached. In
  TAKX it uses `CDI.current()` (`CdiLookup`); tests use fakes. A one-time log line (`CdiProbe`) shows whether CDI
  resolves `IMapObjectManager` in a real session.
- **`BridgeCalls`:** the write contract (`0000-write-contract-sync.md`, BHV-TX-04/05).
  - `read`: `EdtCall.read`, with the failure value on a timeout or exception, never a Java null.
  - `write`: validate on the JavaFX thread, return, queue to the EDT.
  - `guardedWrite`: answer from a read hop, then the queued task **resolves, checks and acts again in one EDT task**.
  - `run`: `void` methods.
  - Everything is queued with `invokeLater`, FIFO with reads (read-your-writes), and nothing throws into the page.
- **`Ownership`** (BHV-TX-11 as merged in #56):
  - `StampingInitializer` is the owner stamp as TAKX's `MapObjectSpec.initializer`, which TAKX runs only for a newly
    built object. `createdNew(returned)` tells the domain whether the create call returned that new object; if not,
    the create is refused.
  - `stampCreated` tags an object the bridge built itself, in the same task.
  - Neither ever overwrites a tag. There is no "look up by uid and tag" helper on purpose.
  - `ownedBy` is the re-check for `guardedWrite`, and `isReservedKey` covers `takx-reactive.*`.
- **`JsonArgs`:** argument validation. JSON `null` options count as absent, wrong types and non-finite numbers are
  invalid, and coordinates are range-checked.
- **`EventSink`:** subscriptions and every event, see 4.
- **`EventStream` + `Batcher`:** see 5.

### 3. JSON: a small strict codec in the runtime (`dev.atakreactive.takx.runtime.Json`), shared with #51
- **Parse:** strict RFC 8259 (one value then whitespace; no NaN, comments or trailing commas; depth ≤ 64).
- **Encode:** canonical. Numbers are written as JavaScript's `String(n)` writes them, using shortest round-trip
  digits, since Java 17's `Double.toString` isn't always shortest. Strings use the runtime's existing `Js.string`
  escapes, which are exactly BHV-TX-03.
- **`Json.Obj`:** the BHV-TX-02 field rules: `T | null` always present, optional fields omitted, required numbers
  defaulted, non-finite numbers never written.
- **Why the runtime:** #51 needs exactly this parser, which re-serialises a page's payload into canonical text
  (`30-host-event-bus.md` step 2), and the runtime has no JSON library. One implementation serves both.
- **Dependency:** the bridge already requires the runtime at run time (app plugins depend on the runtime plugin, and
  `RuntimeCompatibility` matches versions).
- **Tests:** JUnit covers the grammar, numbers, hostile strings and round trips (`runtime/.../JsonTest`), and every
  fixture plus `encoding.json` (`lib/.../ContractTest`).

### 4. Every event's JSON is canonical and script-safe (the defect assigned to #44)
atak-reactive escaped U+2028/U+2029 only in `preferenceChanged` (defect 4 in `43-takx-spec.md`, BHV-HI-14/HO-05).
- Every event the bridge sends now goes through `EventSink`.
- Bridge-built payloads come from the codec.
- `TakxBridge.emit(event, json)` passes the plugin's JSON on as `Json.canonical(json)`: the same value, with every
  string escaped per BHV-TX-03. Text that isn't one JSON value is logged and dropped. The runtime already dropped such
  text in the page, so only the log line is new.

### 5. Streams: refcount, page generations, a gated emit, and dropping instead of buffering
- `EventStream` has two modes:
  - **refcounted** (`start…Stream`/`stop…Stream`);
  - **subscription** (runs while the page is subscribed, e.g. `selfLocationChanged`).
- **Listeners:** the domain's TAKX listeners attach and detach on the EDT. A queued sync follows the current state,
  so a start and stop before the EDT runs attach nothing.
- **`pageLoading`** resets every stream: count 0, pending batch dropped, listeners detached (BHV-TX-06). It also
  starts a new **page generation**, so an event queued for the old page never reaches the new one.
- **Gated emit (runtime API addition):** `ReactivePanel.emit(event, json, deliverIf)` asks `deliverIf` on the JavaFX
  thread just before the script runs. Streams and `emitIfSubscribed` gate on "same generation, still
  active/subscribed". A batch already queued when the page stops the stream, or unsubscribes, is dropped. This is the
  only way to keep "no event after the last stop" (BHV-CO-04), because `stop…Stream` itself runs on the JavaFX thread
  after the emit was queued.
- **Pre-panel events (BHV-TX-08), the written rule:** TAKX listener and CDI events that fire before a panel exists
  are **dropped, not buffered**.
  - `EventSink` drops any emit before `panelAttached`.
  - `EventStream.add` drops every event while the stream isn't active, which includes before any page started it.
  - A page learns that state from its first read after `takxready`.
  - Domains must not keep their own pre-panel buffers.
- **Paused panel (BHV-TX-07):** streams and listeners keep running.
  - A batch that flushes while the panel is paused is dropped without being serialized.
  - Pending batches are dropped when the panel pauses and when it resumes, since the page re-reads on
    `dropDownVisible true`.
  - The runtime still drops any other event on the JavaFX thread.
- **Batcher (BHV-TX-09):**
  - A debounce re-armed by every event, and a deadline armed once per batch.
  - Append, arm and swap under one lock; serialize and emit outside it.
  - Timers are one-shot `javax.swing.Timer`s, so flushes run on the EDT, where a serializer may read TAKX, and the
    bridge owns no thread.
  - JUnit uses a fake clock.

### 6. Batch timings
| Stream | Debounce | Deadline | Why |
|---|---|---|---|
| `mapItemsChanged` (#46) | 100 ms | 300 ms | atak-reactive's values, the spec's reference |
| `cotReceived` (#49) | 100 ms | 300 ms | Same rates as map items: a CoT track update is a map item update |
| `selfLocationChanged` (#45) | 250 ms | 1000 ms | A GPS fix is about 1 Hz; at most one event a second under a fast feed, without lagging a single fix by more than 250 ms |

These live in `BatchTiming`; a feature ticket that measures otherwise changes its own row and says why.

### 7. Every bridge class must index with TAKX's Jandex
- **What happened:** the first TAKX session of this branch hit the cap with no results. TAKX's Jandex (2.4.3) threw
  in `IndexWriterV2.writeByteTable` on `BatchTiming`, then an enum whose constructor took arguments, and TAKX refused
  the whole example jar.
- **Fix:** `BatchTiming` is now a class of constants.
- **Guard:** `JandexIndexTest` runs that Jandex version (a test dependency, `org.jboss:jandex:2.4.3.Final`) over
  every compiled bridge class, so this enum case fails in CI, not in TAKX.
- **Not covered by that test:** the spike's anonymous-class-in-lambda crash. Review round 1 found that Jandex alone
  indexes and writes those shapes cleanly, so that crash happens elsewhere in TAKX's scan. The only guard for it is
  `LayoutTest.namedClassesOnlyNoAnonymousClasses`, a source check: the bridge declares no anonymous classes at all.

### 8. Review round 1 on PR #58
- **Generations are bound to batches.**
  - Start, stop, reset and pause bump the generation inside `Batcher`'s lock, together with dropping the batch.
  - `add` appends only if the generation it checked is still current.
  - The swap hands the flush the generation it read under the lock, and the flush and the JavaFX-side gate drop on
    a mismatch.
  - Tests reproduce the three gaps (a reload and start, or a stop and start, between swap and flush; an add racing a
    reload) and fail on the previous code.
- **Pending creates.**
  - `PendingCreates` is the "accepted, not yet applied" set, one per bridge and shared by #46 and #48. It lives on
    the JavaFX thread; entries older than 30 s count as released.
  - `BridgeCalls.create` holds the uid, queues the create, and releases the uid from the EDT task, applied or refused,
    through `ReactivePanel.runOnFxLater`. That is a new runtime method that never waits, and the only JavaFX route
    besides `emit`; `lib/` still has no JavaFX.
  - The `guardedWrite(..., pending, uid, ...)` overload answers `'true'` for a pending uid and queues the
    re-checking change behind the create.
- **Panel access for #52:** `BridgeContext.panel()` gives an EDT-only `PanelAccess` view (`isDestroyed`, `isPaused`,
  `component`).
- **`TakxTruth`.**
  - It moved to its own package (`example.truth`), so the compiler keeps it from the example's package-private
    `ExamplePlugin.current*`.
  - The guard is now an allowlist: TAKX types and a short list of JDK packages (`java.util`, `java.util.function`,
    `java.util.stream`, `java.time`, `java.math`; round 2, because `java.beans.Expression` reflects by string). No
    reflection or class loading, and no qualified names.
- **Discrete events (round 2).** `emitIfSubscribed` reads the page generation and the event's subscription epoch
  before the subscription check, and delivers only if both are unchanged. So an old page's event can't reach a new
  page, and an event built before an unsubscribe isn't delivered after a re-subscribe (BHV-CO-04). The plugin's own
  `TakxBridge.emit` stays ungated by design.
- **Fixture execution is recorded.**
  - Domain fixture tests are named `<Domain>FixturesTest` and run cases through `Fixtures.run`/`runCase`, which
    record each completed case (or `notApplicable` with a reason).
  - `ContractTest` launches every `*FixturesTest` and requires every case of every implemented method to be
    recorded.

**Context:** #44, the first implementation ticket of Phase 3 (roadmap #1 "Events", "Tests"). Inputs:
- the spec (#43, PR #53), and #54/PR #56's BHV-TX-11 changes, relayed by the orchestrator;
- `0000-write-contract-sync.md`, `25-missing-bridge-methods.md`, `26-core-mapitems-port.md` (contracts),
  `27-shapes-and-cot-port.md`, `30-host-event-bus.md`;
- atak-reactive's `BridgeEventEmitter`/`PendingMapItemBatch`.

**Options considered:**
- *Public delegating methods on `TakxBridge` for every domain.* Rejected: each feature ticket would edit the same
  file in parallel, against the ticket's "at most one shared line".
- *One object per domain under its own JS name.* Rejected: the SDK reads only `window._takx`
  (`10-custom-bridge-names.md`).
- *Package-private interfaces.* Rejected: WebKit refuses methods whose declaring type isn't public.
- *Interface accessor methods (`LocationDomain location()`) for the delegation.* Rejected: an interface method is
  public, so the page would see it.
- *A JSON library (org.json, Jackson) in `lib/`.* Rejected:
  - a dependency compiled into every app plugin;
  - org.json drops null-valued keys and throws on NaN, the defects BHV-TX-02 replaces;
  - #51 needs a strict parser in the runtime anyway.
- *The codec in `lib/`, a second one in the runtime for #51.* Rejected: two copies of the escaping rules.
- *Checking a stream's "still running" only when the batch is serialized.* Rejected: a stop that runs on the JavaFX
  thread after the emit was queued would still see the event.
- *Buffering pre-panel events.* Rejected: as BHV-TX-08 says, the first read already returns that state.
- *A scheduler thread for batches.* Rejected: it needs lifecycle handling, and flushing off the EDT couldn't read
  TAKX.
- *Leaving `TakxBridge.emit` as is.* Rejected: plugin JSON would reach the page without the BHV-TX-03 escapes.

**Consequences:**

**File ownership for #45–#52.** Each ticket edits only these files, under
`lib/src/main/java/dev/atakreactive/takx/bridge/` plus its own tests:

| Ticket | Files |
|---|---|
| #45 | `LocationBridge`/`LocationDomain`, `CoordsBridge`/`CoordsDomain` |
| #46 | `MarkersBridge`/`MarkersDomain`, `MapItemsBridge`/`MapItemsDomain` |
| #47 | `MapGroupsBridge`/`MapGroupsDomain` |
| #48 | `ShapesBridge`/`ShapesDomain` |
| #49 | `CotBridge`/`CotDomain` |
| #50 | `PreferencesBridge`/`PreferencesDomain` |
| #51 | `HostEventsBridge`/`HostEventsDomain` |
| #52 | `DropdownBridge`/`DropdownDomain` |

- **Shared files.** `BridgeContext`, `BridgeCalls`, `EventSink`, `EventStream`, `Batcher`, `Ownership`, `JsonArgs`,
  `TakxServices` and runtime `Json` are shared. A change to one needs a reason in the PR. `BatchTiming`'s rows belong
  to #45, #46 and #49.
- **Fixtures.** Each domain's `<Domain>FixturesTest` runs its fixtures through `Fixtures.run` (lib test).
  `ContractTest` fails until every case is recorded.
- **Shared serializers.** A serializer used by more than one domain (#46's `MapItemSerializer`, which #48 reuses)
  lives in its own file owned by #46.
- **#51** reuses runtime `Json` for the strict whole-value parse, and adds the `__takx` refusal to `ReactivePanel.emit`
  and `BridgeInjector.emit`. Those methods gained the gated overload here, so expect a small merge.
- **Behaviour change:** `TakxBridge.emit` now re-encodes JSON canonically. The value is the same, and numbers are
  written as `JSON.stringify` writes them.
- **Not yet verified in TAKX:** a domain's TAKX listeners attached through `EventStream`; the first is #45/#46. The
  CDI lookup is logged in this ticket's session.
- Reversible: the layout is internal, apart from the public per-domain interfaces, which are an implementation detail
  of `TakxBridge`. Plugins don't implement them. `Json` and the gated `emit` are new public runtime API.

**Made by:** implementer agent, #44.
