# Shapes and CoT port: `sendCotToContacts` stays, behaviour fixes, and the Phase 3 host contract

**Decision:**

Shapes (`addShape`, `addCircle`, `addEllipse`, `addRectangle`, `updateShape`, `removeShape`, `getManagedShapeUids`, `getPluginShapes`), CoT send (`sendCot`, `sendCotToContacts`), `cotStore` and the CoT hooks (`useCotStream`, `useCotEvent`) are ported with `@atak-reactive/sdk@0.5.1`'s names and signatures. `cotStore`'s public methods are unchanged (`subscribe`, `subscribeRaw`, `reset`). Plain functions use `callBridge` and throw; `cotStore` and the hooks use `callBridgeOr` and restart on `takxready` (`25-missing-bridge-methods.md`).

1. **`sendCotToContacts` stays.** It takes contact uids as plain strings and needs no contacts store, so the deferred contacts feature (`25-sdk-port-scope.md`) doesn't block it. A page gets the uids from a contact's own CoT: a `cotReceived` event's `uid` or a map item's `uid`. Its JSDoc says so.

2. **Outbound `stale` keeps atak-reactive's meaning, with a warning.** atak-reactive uses one type, `CotEventData`, for both directions (BHV-CO-07). On a received event, `stale` is epoch ms. On send, the host reads it as whole seconds from now (default 300). atak-reactive's own test helper and IntegrationTest page send `Date.now()+300000`, which gives a meaningless stale time. The spec says not to change this silently. So:
   - The value is sent unchanged, and the host reads seconds from now. Behaviour and type are unchanged.
   - `sendCot`/`sendCotToContacts` log one `console.warn` per function when `stale` is above 1e9. That's over 30 years in seconds, so the value is almost certainly an epoch time, for example a received event being re-sent.
   - The JSDoc documents the outbound fields (BHV-CO-07): required `uid`/`type`/`lat`/`lng`; `how` and `alt` defaults; `time` set by the host; only `detail.contact` and `detail.__group` are sent; top-level `callsign`/`team` are ignored.
   - The ported tests send `stale: 300`, not atak-reactive's `Date.now()+300000`.

3. **`removeShape` calls the host first, then drops the uid from the managed set.** atak-reactive drops it before calling. When the call throws (`BridgeNotReadyError`, `BridgeMethodMissingError`), nothing was removed, so the uid stays in `getManagedShapeUids()`. Whatever the host answers, the uid is then dropped, as in atak-reactive: `'false'` usually means the user already deleted the shape in TAKX.

4. **`cotStore` starts the native stream again on every `takxready`, and stops it only if it started it.**
   - atak-reactive called `window._atak?.startCotStream()`. In TAKX before Phase 3 that would be a `TypeError` from a hook's effect. Before injection it would do nothing and never retry.
   - The runtime reuses **one** bridge object per panel (`BridgeInjector.inject`). It calls `PanelBridge.pageLoading` before every injection, and WebKit hands the same object back each time, so `window._takx` keeps its identity. As with #9's event subscriptions, the host resets the page's CoT stream in `pageLoading`. While the store has subscribers, it calls `startCotStream` on every `takxready`. That keeps the host count at 1 per page with no identity check, and a re-injection into the same document doesn't silently stop the stream.
   - `stopCotStream` is called only after a start reached a bridge that has the method. A page that never started the stream therefore doesn't decrement the host's count.
   - The last subscriber leaving also drops the `cotReceived` listener, so `unsubscribe('cotReceived')` reaches the host.
   - atak-reactive's write-only `refCount` field is dropped. It was private.

5. **`useCotEvent` calls the latest render's callback** through a ref. atak-reactive's `useCallback(callback, [])` kept the first render's callback, which then saw stale props and state (the drift spec host.md notes for `useAtakEvent`). The signature and the single subscription are unchanged.

Kept as in atak-reactive:
- the cache is never evicted (`stale` is not honoured, BHV-CO-12);
- filtered subscribers are notified on every batch (BHV-CO-13);
- `getManagedShapeUids()` returns the live set (BHV-GE-15).

**Phase 3 plan: the `NativeBridge` methods these exports need** (`ShapesBridge` and `CotBridge` in `sdk/src/types/bridge.ts`; also listed at the top of `bridge/shapes.ts` and `bridge/cot.ts`):

| Phase 3 section | Methods | Exports that need them |
|---|---|---|
| Shapes | `addShape`, `addCircle`, `addEllipse`, `addRectangle`, `updateShape`, `removeShape`, `getPluginShapes` | the shape functions (`getManagedShapeUids` needs none) |
| CoT send and receive | `sendCot`, `sendCotToContacts` | `sendCot`, `sendCotToContacts` |
| CoT send and receive | `startCotStream`, `stopCotStream`, event `cotReceived` (a JSON array of `CotEventData`) | `cotStore`, `useCotStream`, `useCotEvent` |

Host contract for the Java side, so atak-reactive's known host defects aren't ported:
- **`removeShape` removes shapes only** (as `updateShape` does), and only this bridge's shapes. It returns `'false'` for a marker, route or unknown uid. atak-reactive's host removes any map item with that uid (BHV-GE-13).
- **CoT stream refcount resets in `pageLoading`.** That happens before every injection, the same place #9 drops event subscriptions, and also drops any pending `cotReceived` batch. In atak-reactive the count only grows across reloads, so the stream never stops (BHV-CO-30a). The SDK starts the stream again on every `takxready` (rule 4), so the count is at most 1 per page.
- **`cotReceived` batching has a maximum wait**, as map items do. Swap the batch out atomically (BHV-CO-03, BHV-HI-15). No event after `stopCotStream` reaches 0 (BHV-CO-04).
- **`sendCot` and `sendCotToContacts` return exactly `'true'` on success**, and an error string otherwise (BHV-CO-08/10).
- **Outbound `stale` is seconds from now, bounded.** The host rejects `stale` above 1e9 seconds, the SDK's warning threshold, with an error string such as `invalid stale: <v>` and sends nothing, so the SDK functions return `false`. That covers an epoch time, for example a received event being re-sent with its epoch-ms `stale`. Without the bound, a `long` would send a CoT that never goes stale on the network, and the reference's 32-bit `optInt` would wrap the value instead. The SDK's warning is only the page-side hint. Missing `stale` defaults to 300.
- **Sending to contacts:** Phase 3 maps `sendCotToContacts` onto TAKX's addressed send. If TAKX 5.8 has none, the method returns an error string and the export moves to the parity allowlist then.

**Context:** #27 (this ticket), PR for #27. atak-reactive spec: `comms.md` BHV-CO-02..13 and -30; `geometry.md` BHV-GE-13..15; `host.md` (useAtakEvent drift).

**Options considered:**
- *Drop `sendCotToContacts` with the contacts feature.* Rejected: it doesn't use the contacts store, and dropping it would cut an export that works without one.
- *Convert or reinterpret outbound `stale` in the SDK* (treat large values as epoch ms). Rejected: that is a silent semantic change the spec warns against, and it would make the same value mean different things depending on its size. Changing `CotEventData` into separate inbound/outbound types is a type change outside this ticket. It can be done later as a versioned change.
- *No warning for stale.* Rejected: the mistake is easy (re-sending a received event) and fails silently.
- *Guard `removeShape` in the SDK to managed uids only.* Rejected: the set empties on reload, so a plugin couldn't remove its own shapes after one. The guard belongs on the host, which knows which shapes it created.
- *Start the CoT stream once per bridge object* (this PR's first version). Rejected in review round 1: the runtime reuses one bridge object and resets the stream in `pageLoading`, so a re-injection into the same document would leave subscribers with no stream. A host that does *not* reset on re-injection can't tell a new document from a re-injection in `pageLoading`.
- *Only warn about an epoch `stale` in JS.* Rejected in review round 1: the CoT would still go out to every TAK client with a stale time millennia ahead. The host rejects it.

**Consequences:**
- The parity allowlist (#31) gets `behaviour` entries for: the `stale` warning and the host's rejection of `stale` above 1e9 (`sendCot` returns `false`); `removeShape` keeping the uid when the call throws; `useCotEvent` using the latest callback; `removeShape` being shapes-only on the host.
- Signatures are unchanged, so no `signature` entries.
- Phase 3's Shapes and CoT tickets implement the contract above.

**Made by:** implementer agent, #27.
