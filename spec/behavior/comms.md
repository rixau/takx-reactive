# Comms behaviour (BHV-CO)

Clause ids and titles are atak-reactive's (`behavior/comms.md` at 3fb707b); each **Rule** is the TAKX rule. In
0.1.0: CoT send and receive. Contacts and chat are deferred; intents are Android-only and replaced by the host event
bus (`behavior/hostevents.md`).

### BHV-CO-01 — Every method lives on `window._takx`
- **Rule:** The CoT methods (`startCotStream`, `stopCotStream`, `sendCot`, `sendCotToContacts`) are on the one bridge
  object, `window._takx`. No other global.
- **TAKX:** as atak-reactive, for the methods in 0.1.0.
- **Verify:** `typeof window._takx.sendCot === 'function'`.
- **Refs:** JM-sendCot, JM-sendCotToContacts, JM-startCotStream, JM-stopCotStream

### BHV-CO-31 — CoT events are gated by the stream, not the subscription set
- **Rule:** `cotReceived` flows while the page's CoT stream count is > 0, whatever `subscribe`/`unsubscribe` say. It
  goes through the same `__atakBridge.emit` path as every event, pause-gated (BHV-TX-07).
- **TAKX:** as atak-reactive.
- **Verify:** Start the stream, `unsubscribe('cotReceived')`: events still arrive.
- **Refs:** EV-cotReceived

### BHV-CO-02 — The CoT stream is reference-counted per page
- **Rule:** `startCotStream` increments and attaches TAKX's CoT listener on 0 → 1; `stopCotStream` decrements, never
  below 0, and detaches at 0. Extra stops are harmless. `pageLoading` and `destroy()` reset it to 0 (BHV-TX-06).
- **TAKX:** the reset fixes defect BHV-CO-30 (`27-shapes-and-cot-port.md`). TAKX's listener attaches synchronously on
  the EDT, so atak-reactive's service-connect races don't apply.
- **Verify:** start, start, stop → events; stop → none; stop → no error.
- **Refs:** JM-startCotStream, JM-stopCotStream

### BHV-CO-03 — cotReceived is a coalesced array with a deadline
- **Rule:** `cotReceived`'s payload is a JSON array of CotEventData, never a single object, never empty. Events are
  buffered by uid (a later one replaces an earlier one) and flushed on a debounce or a deadline, whichever first;
  the batch is swapped out atomically (BHV-TX-09). Order within a batch is unspecified.
- **TAKX:** atak-reactive had a debounce only (defect BHV-HI-15) and could lose an event during a flush (BHV-HI-02).
  Fixed by `27-shapes-and-cot-port.md`; #44 builds the batcher, #49 uses it.
- **Verify:** 3 events for uid A and 1 for B within 50 ms → one array of 2, A carrying the last values. 50 events/s
  for 5 s → at least one batch per deadline.
- **Refs:** EV-cotReceived

### BHV-CO-04 — Stopping detaches, then discards the pending batch
- **Rule:** When the count reaches 0 the listener is detached, then the pending batch dropped and its timers
  cancelled. No `cotReceived` after that.
- **TAKX:** detach first, as BHV-MI-21.
- **Verify:** Inject an event and stop within the debounce: nothing arrives.
- **Refs:** JM-stopCotStream, EV-cotReceived

### BHV-CO-05 — Received CoT serialization
- **Rule:** Each entry has `uid`, `type`, `how`, `time` and `stale` (epoch ms, 0 when absent), `callsign`
  (`detail/contact@callsign`, else `''`), `team` (`detail/__group@name`, else `''`), `detail` (BHV-CO-06, `{}` when
  none), `lat`, `lng` and `alt`. `lat`/`lng` are always present: an event without a valid point is dropped
  (BHV-CO-11). `alt` is `null` when the height is unknown: NaN or TAK's `9999999` sentinel.
- **TAKX:** atak-reactive omitted `lat`/`lng`/`alt` without a point and sent the sentinel as a number (its drift).
- **Verify:** `spec/fixtures/types/CotEventData.json`.
- **Refs:** EV-cotReceived, TY-CotEventData

### BHV-CO-06 — CoT detail tree encoding
- **Rule:** `detail` is built from the `<detail>` element: each attribute a string property; each child element a
  property named after it whose value is the child's object; non-empty inner text the property `_text`. Attributes
  first, then children in document order, then `_text`; for a repeated name the last one wins.
- **TAKX:** as atak-reactive, from TAKX's `CotDetail` (#49). Repeated elements (several `<link>`) still lose all but
  the last; changing that is a type change for a later release.
- **Verify:** `<detail><contact callsign="A"/><remarks>hi</remarks></detail>` → `{contact:{callsign:"A"}, remarks:{_text:"hi"}}`.
- **Refs:** TY-CotEventData

### BHV-CO-07 — Outbound CoT construction
- **Rule:** From the JSON: `uid`, `type`, `lat`, `lng` required (missing or invalid → an error string, nothing sent);
  `how` default `'h-g-i-g-o'`; `alt` default 0 (null/NaN → 0); CE/LE unknown; `time` and `start` are now; `stale` is
  **whole seconds from now**, default 300, and must be > 0 and ≤ 1e9, else `'invalid stale: <value>'` and nothing
  is sent; of `detail` only `contact` and `__group` are read, each key an attribute with the value stringified.
  `time`, top-level `callsign`/`team` and other detail children are ignored. Version `'2.0'`.
- **TAKX:** atak-reactive read `stale` as a 32-bit int, so an epoch value (its own test page's `Date.now()+300000`)
  wrapped into garbage (defect BHV-CO-07). Fixed by `27-shapes-and-cot-port.md`: the SDK warns above 1e9 and the host
  refuses. #49 implements, and fixes the Test page's `send-cot-internal` to send seconds.
- **Verify:** `spec/fixtures/methods/sendCot.json`: `stale: 300` → `'true'`; `stale: 1767225600000` → `'invalid stale: 1767225600000'`.
- **Refs:** JM-sendCot, JM-sendCotToContacts, TY-CotEventData

### BHV-CO-08 — sendCot dispatch targets and result encoding
- **Rule:** `dispatch` is exactly `'external'` (network only), `'internal'` (processed locally as if received) or
  `'both'` (external, then internal). The result is exactly `'true'`, or an error string and nothing dispatched:
  `'invalid CoT event: <reason>'`, `'invalid stale: <value>'`, `'invalid dispatch target: <value>'`,
  `'uid not owned: <uid>'` (`internal`/`both` with the uid of an existing item that lacks this plugin's owner tag,
  BHV-TX-11), `'CoT sending not available'`, checked in that order. `internal`/`both` take atom types only
  (`a-…`); others are `'invalid CoT event: …'`. An internal track the plugin sends for a new uid is its own: the
  bridge creates and stamps it, a re-send moves it in place, and the bridge applies both itself, at once, never
  through TAKX's later import (BHV-TX-11, #49). The plugin's own internal sends never appear in `cotReceived` (#49).
- **TAKX:** error strings reworded for TAKX; atak-reactive's open question on a null dispatch is answered by
  BHV-TX-05 (invalid input, an error string). atak-reactive dispatched any type internally; TAKX takes atoms only
  (#49). Two more `'invalid CoT event: …'` cases come from TAKX: an event its
  parser refuses, and, for `internal`/`both`, a uid with characters TAKX's CoT receiver strips (`/ \ : * ? " < > |`,
  `..`), which would otherwise be applied to another uid.
- **Verify:** `sendCot(valid,'bogus')` → `'invalid dispatch target: bogus'`.
- **Refs:** JM-sendCot, TY-CotDispatchTarget

### BHV-CO-09 — sendCotToContacts is external-only and addressed
- **Rule:** The event goes only to the network, addressed to the uids in the JSON array, and is never processed
  locally. An empty array or a non-array → `'invalid contact uids'`. Otherwise the result encoding of BHV-CO-08.
- **TAKX:** `ICotEventSender.sendEvent(CotEvent, Collection<String>)`. If #49 can't make it work, the method returns
  `'contact sending not available'` and the export moves to the parity allowlist (`27-shapes-and-cot-port.md`).
- **Verify:** `sendCotToContacts(valid,'["a"]')` → `'true'`; `'[]'` → `'invalid contact uids'`.
- **Refs:** JM-sendCotToContacts

### BHV-CO-10 — SDK send wrappers collapse results to boolean
- **Rule:** The SDK's `sendCot`/`sendCotToContacts` return `result === 'true'`; any error string is `false`. Both warn
  once when `stale` > 1e9.
- **TAKX:** the warning is `27-shapes-and-cot-port.md`'s.
- **Verify:** `spec/fixtures/methods/sendCot.json`.
- **Refs:** JM-sendCot, JM-sendCotToContacts

### BHV-CO-11 — Invalid received CoT is dropped
- **Rule:** Events TAKX considers invalid, and events without a valid point, never appear in `cotReceived`. One that
  fails to serialize doesn't affect the others in its batch.
- **TAKX:** as atak-reactive, plus the point rule (BHV-CO-05).
- **Verify:** Inject an event with NaN lat: no entry.
- **Refs:** EV-cotReceived

### BHV-CO-12 — cotStore shares one host stream and caches by uid
- **Rule:** `cotStore` starts the stream once with its first subscriber (filtered or raw), again on every
  `takxready` while it has subscribers, and stops it once when the last leaves, only if a start reached a bridge. The
  cache keeps the latest event per uid and is never evicted. `subscribe` calls back synchronously.
- **TAKX:** `27-shapes-and-cot-port.md` item 4.
- **Verify:** `__tests__/cot.test.ts`.
- **Refs:** JM-startCotStream, JM-stopCotStream

### BHV-CO-13 — cotStore notification order and type filter
- **Rule:** For each batch: update the cache and call every raw callback once per entry in array order, then each
  filtered subscriber once. `type` ending in `*` is a prefix match, else exact; none matches all.
- **TAKX:** as atak-reactive.
- **Verify:** `__tests__/cot.test.ts`.
- **Refs:** EV-cotReceived

### BHV-CO-28 — useCotEvent calls the latest callback
- **Rule:** `useCotEvent(cb)` calls the latest render's callback, once per entry, with one subscription for its life.
- **TAKX:** atak-reactive kept the first render's callback; fixed by `27-shapes-and-cot-port.md` item 5. Its intent
  half is Android-only.
- **Verify:** `__tests__/cot.test.ts`.
- **Refs:** EV-cotReceived

### BHV-CO-29 — The CoT stream survives pause; destroy() tears it down
- **Rule:** Pausing the panel doesn't stop the CoT stream; only delivery is dropped (BHV-TX-07). `destroy()` resets
  the count, detaches and drops the pending batch.
- **TAKX:** atak-reactive queued the events into the detached view instead.
- **Verify:** Start, collapse the panel, inject CoT, show: the host stream was never stopped, the events sent while
  hidden don't arrive.
- **Refs:** JM-startCotStream, EV-cotReceived

### BHV-CO-30 — Host CoT state resets on page load
- **Rule:** `pageLoading` resets the CoT stream count and drops the pending batch (BHV-TX-06), so a reload can't leak
  the old page's start.
- **TAKX:** atak-reactive defect (the count only grew across reloads). Fixed by `26-core-mapitems-port.md` and
  `27-shapes-and-cot-port.md`; #44 builds the reset, #49 relies on it. Its contacts and chat halves are deferred.
- **Verify:** Start the stream, reload twice, stop once from the new page: no more events.
- **Refs:** JM-startCotStream

## Not in 0.1.0

| Clause | Title | Status |
|---|---|---|
| BHV-CO-14 | subscribeContacts snapshot only on first start | Deferred: contacts (its defect is not ported) |
| BHV-CO-15 | contactsChanged is a debounced full snapshot | Deferred: contacts |
| BHV-CO-16 | Contact serialization defaults | Deferred: contacts |
| BHV-CO-17 | contactStore replace semantics | Deferred: contacts |
| BHV-CO-18 | useContact re-render rule | Deferred: contacts |
| BHV-CO-19 | Chat live stream lifecycle | Deferred: chat |
| BHV-CO-20 | Chat message serialization | Deferred: chat |
| BHV-CO-21 | Conversation-id conventions | Deferred: chat |
| BHV-CO-22 | sendChatMessage is fire-and-forget | Deferred: chat |
| BHV-CO-23 | History and conversation reads | Deferred: chat |
| BHV-CO-24 | chatStore loads history once | Deferred: chat (its defect is not ported) |
| BHV-CO-25 | registerAction | Android-only: intents, replaced by the host event bus (`30-host-event-bus.md`) |
| BHV-CO-26 | intentReceived payload | Android-only: intents, replaced by `__takxHostEvent` |
| BHV-CO-27 | sendBroadcast extras encoding | Android-only: intents, replaced by `publishHostEvent` |
