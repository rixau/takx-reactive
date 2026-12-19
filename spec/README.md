# takx-reactive bridge spec (0.3.0)

The contract between the takx-reactive Java bridge (`lib/`, `window._takx`), the runtime that carries it to the page
(`runtime/`) and the SDK (`sdk/`), for exactly the 0.3.0 scope (0.2.0's API, unchanged; 0.3.0 changes where the runtime
lives, not what the page sees: each plugin bundles its own runtime and bridge on a shared JavaFX host, #298, and the
host event bus spans those runtime copies, `behavior/hostevents.md`): every method of `NativeBridge`
(`sdk/src/types/bridge.ts`), every event of `AtakEventMap` (`sdk/src/types/events.ts`) and the host event channel
`__takxHostEvent`, plus the rules every bridge follows (`behavior/takx.md`). 0.1.0's Phase 3 tickets (#44–#52) built
the Java side against it; its JUnit reads the golden fixtures in `fixtures/`.

It is derived from atak-reactive's port spec (`~/dev/atak-reactive/spec/`, local only, at atak-reactive 3fb707b),
cut to 0.1.0's scope and adapted to TAKX: the write contract (BHV-TX-04) and the Phase 2 decisions (#25 to #32). The
17 library defects atak-reactive's spec found are triaged in #43, so none is ported.

**What 0.2.0 changed** (the bridge methods, events and payloads are the same as 0.1.0's; how they reach the page
isn't; moving a 0.1 plugin: [`docs/migrating-0.1-to-0.2.md`](../docs/migrating-0.1-to-0.2.md)):
- **Event channel** (#185): every event is a `takx:<name>` `CustomEvent` on `window`, which needs no page code;
  `window.__atakBridge` is only the SDK's shim (BHV-HO-04, BHV-HO-08).
- **Events while paused are queued**, bounded, and delivered once on resume after `dropDownVisible true`, where 0.1
  dropped them (BHV-TX-07, BHV-HO-09, #186). The built-in streams still skip delivery and re-sync.
- **Opt-in methods** (#187): the page reaches only `@BridgeMethod` methods, through frozen JS objects, never the Java
  object. **Optional core bridge** (#188): a panel may have no `window._takx` (BHV-TX-13).
- **Async custom bridge methods** (#189): `@BridgeMethod(async = true)` returns a `Promise`, runs on the plugin's
  bridge threads and times out after 30 s by default (`timeoutMillis`, at most 10 min) (BHV-TX-12).

## Layout

| Layer | Files | What it answers |
|---|---|---|
| **Contract** | `contract/<domain>.yaml`, one per `bridge.ts` domain interface | Each method's signature, parameters, return encoding, errors, threading, the TAKX API it maps to, and the Phase 3 ticket; each event's payload, trigger, gating and delivery; each payload type field by field |
| **Behaviour** | `behavior/*.md` | Numbered MUST rules types can't express. `takx.md` (BHV-TX) and `hostevents.md` (BHV-HE) are new; `host.md` (HO), `mapitems.md` (MI), `geometry.md` (GE), `comms.md` (CO) and `history.md` (HI) keep atak-reactive's clause ids and titles with the TAKX rule, and list the clauses that aren't in 0.2.0 with the reason |
| **Fixtures** | `fixtures/methods/<method>.json`, `fixtures/events/<event>.json`, `fixtures/types/<Type>.json`, `fixtures/encoding.json` | Golden wire values: what the Java bridge must return and emit, and what the SDK must send and decode |

Read `behavior/takx.md` first (encoding, threading, page loads, pausing, batching, destroy), then `contract/core.yaml`,
then the domain your ticket implements.

| Contract file | Interface | Methods | Events | Ticket |
|---|---|---|---|---|
| `core.yaml` | `CoreBridge` | 6 | `dropDownVisible` | #9 (done) |
| `location.yaml` | `LocationBridge` | 3 | `selfLocationChanged` | #45 |
| `markers.yaml` | `MarkersBridge` | 4 | | #46 |
| `mapitems.yaml` | `MapItemsBridge` | 9 | `mapItemsChanged`, `itemSelected`, `mapClick`, `mapLongPress` | #46 |
| `mapgroups.yaml` | `MapGroupsBridge` | 4 | | #47 (partial mapping, #47) |
| `preferences.yaml` | `PreferencesBridge` | 3 | `preferenceChanged` | #50 |
| `shapes.yaml` | `ShapesBridge` | 7 | | #48 |
| `cot.yaml` | `CotBridge` | 4 | `cotReceived` | #49 |
| `coords.yaml` | `CoordsBridge` | 1 | | #45 |
| `dropdown.yaml` | `DropdownBridge` | 1 | | #52 |
| `hostevents.yaml` | `HostEventsBridge` | 3 | `__takxHostEvent` | #51 |
| **Total** | | **45** | **9** | |

**Size:** 45 methods, 9 events, 19 payload types; 149 behaviour clauses (130 of atak-reactive's 209 kept with a TAKX
rule, 19 new: 13 BHV-TX, 6 BHV-HE); 72 fixture files with 243 cases.

## Conventions

**Normative words:** MUST, MUST NOT, SHOULD, MAY as in RFC 2119. A clause's **Rule** is the TAKX rule; **TAKX** says
where and why it differs from atak-reactive (an issue, or "as atak-reactive"). Clause ids are never
renumbered.

**Contract YAML layout.** The coverage check reads these files without a YAML library, so keep this layout: top-level
keys at column 0; entries as `  - id: JM-<method>` / `EV-<event>` / `TY-<Type>`; each entry field on one line as
`    key: value`. Every method and event entry has `signature` (methods; must equal `bridge.ts` character for character,
whitespace aside), `takx_api`, `behaviors: [...]` (clauses in 0.2.0 only) and `fixture`. Each file's `interface:`
is the `bridge.ts` interface its methods belong to.

**What "TAKX API" means:** the class and method from `javap` on `/opt/TAKX/load/platform-5.8.0.jar` the
implementation is expected to use. Where none is known it says **OPEN** and names the ticket that decides
(`mapClick`/`mapLongPress`), and where an issue names a fallback it is in `fallback:` (`sendCotToContacts` → an error string).

## Golden fixtures

**Hand-written, not captured.** atak-reactive never captured golden payloads from ATAK (its spec's "next steps"),
and the TAKX bridge doesn't exist yet, so these fixtures are written by hand from the contract and the issues that decided it.
They are the expected output of the Java code, not a recording of it. #43 records this
scope change from #1's "golden fixtures".

**Wire values.** A plain string, number or boolean is the exact wire value. `{"json": V, "schema": "T"}` is a string
holding JSON text whose `JSON.parse` deep-equals `V`; `T` is the SDK type it must satisfy. Key order and whitespace
don't matter, except in `encoding.json`, which pins the exact escaped text (BHV-TX-03).

**`methods/<method>.json`:** `{ method, contract, cases: [...] }`. Each case:
- `args`: the wire arguments, in order. `returns`: the wire result (absent for `void` methods). `match: "prefix"`:
  the result only has to start with `returns` (free-form error detail).
- `given` (optional): the TAKX state the Java test sets up with its fakes, in words.
- `sdk` (optional): the SDK call that produces this traffic: `call` (an export, `cotStore.subscribeRaw`, or `$name`
  for a function saved by an earlier step's `as`), `args` (`{"$fn": "a"}` is a listener; equal names are the same
  function), optional `steps` run first, and the expected `result` (`partial: true` → a subset match) or `throws`.
  Cases without `sdk` are wire-only: input the SDK never sends, for the Java tests.

**`events/<event>.json`:** `{ event, contract, schema, cases }`; each case's `payload` is the JSON value Java emits
(encoded per BHV-TX-03 and passed to `JSON.parse` by the runtime), and `sdk.listen` is how the test listens (`on`, or
`subscribeHostEvent` with `topic`, or through `mapItemStore` (seeded with `seed`) / `cotStore`, whose items after
the event must equal `expect`).

**`types/<Type>.json`:** `{ type, cases: [{ name, given, value }] }`: canonical values for each payload type,
including the null and edge cases (unknown altitude, no group, untitled, circle centre, rectangle corners, hostile
strings). Serializer JUnit compares its output for `given` with `value`.

**Error strings.** `invalid stale: <value>` prints the number as JavaScript's `String(n)` would (an integer without
`.0` or an exponent). The text after `invalid CoT event: ` is informative only.

**For Java tests:** load a fixture with any JSON library; resolve a `{"json": …}` value by comparing parsed JSON, not
text. Every `json` value is type-checked against the SDK types in CI, so a fixture can't drift from `sdk/src/types`.

## Coverage check

`sdk/src/__tests__/spec.test.ts` runs in CI's `sdk-tests` (`npm test`) and fails when:
- a `NativeBridge` method or `AtakEventMap` event (or `__takxHostEvent`) has no contract entry, more than one, or an
  entry whose signature differs from `bridge.ts`, or the contract has an entry for something `bridge.ts` doesn't have;
- an entry lacks `takx_api`, `behaviors` or the right `fixture`, or cites a clause that isn't in 0.2.0;
- a clause or id referenced anywhere doesn't exist;
- one of atak-reactive's BHV-HO/MI/GE/CO/HI clauses isn't accounted for exactly once (kept, or a "Not in 0.2.0" row);
- a method or event has no fixture, or a fixture has no case decoded through the SDK;
- a fixture's `schema` isn't the one its method's contract param / `returns_schema`, its event (`AtakEventMap[…]`,
  `HostEvent`) or its file name implies;
- any fixture value doesn't type-check against the SDK's TypeScript types (one in-memory `tsc` program);
- `encoding.json` doesn't match the BHV-TX-03 encoder.

`sdk/src/__tests__/specFixtures.test.ts` decodes every case with an `sdk` step through the real SDK functions (a fresh
SDK per case), every event through `on`/`subscribeHostEvent`, and `mapItemsChanged`/`cotReceived` through the real
`mapItemStore`/`cotStore`; a store that applies `added` before `removed` fails it. #44's JUnit contract test checks `TakxBridge`
against `bridge.ts`; together they are the three-way check atak-reactive's spec asked for (BHV-HI-42).

## Not in 0.2.0

Listed in each behaviour file's last table, with the reason; not copied. 0.2.0 added none of these back.
- **Deferred** (31 clauses): map routes and navigation (not 0.2.0's plugin routes, which serve a panel's resources),
  geofences, contacts, chat, radial menu, drop-down sizing (#25).
- **Android-only** (15): back button, nav buttons, WebView history, `dropDownClose`, intents (replaced by the host
  event bus).
- **Replaced or moved** (17): container lifecycle, asset serving, WebView settings, console and bridge naming (all
  Phase 1 runtime decisions); coordinate conversion and distance (pure TypeScript, #28).
- **Not applicable** (5): renderer death and the separate embedded container.
- **Phase 4** (11 clauses, and all 84 tooling clauses BHV-TO-01..84): the CLI and dev mode, built in 0.1.0's Phase 4
  and specified by their tickets and `scripts/README.md`, not here.

## Decided on purpose

atak-reactive's spec listed what a port must decide rather than copy. The decisions:
- **Events while the panel is off screen:** 0.1.0 dropped them and the page re-synced on `dropDownVisible true`
  (#8, #26). 0.2.0 queues the plugin's own events and host events, bounded, and delivers them once on resume; the
  built-in streams still skip delivery and the SDK's hooks re-sync (BHV-TX-07, #186).
- **Batch latency:** a debounce plus a deadline on every batched stream (BHV-TX-09).
- **Page reload versus host state:** `pageLoading` resets subscriptions, host event topics, stream counts and pending
  batches; created items stay until `destroy()` (BHV-TX-06, BHV-TX-10).
- **Ownership:** by plugin id, stamped on the item, so it survives page loads, panels and restarts (BHV-TX-11).
- **Null encoding:** `'null'`/`'true'`/`'false'` strings, explicit `null` for `T | null` fields, omitted optional
  fields, never a dropped key or NaN (BHV-TX-01, BHV-TX-02, #43).
- **Synchronous calls:** reads wait for the EDT with a timeout; writes are validated, then queued (BHV-TX-04). A
  custom bridge's method may be async instead (BHV-TX-12, #189); the core bridge's never are.

## Left open for 0.1.0's Phase 3 tickets

Each was answered by its ticket, in the clause that names it: `panTo`'s zoom unit (#45); `mapClick`/`mapLongPress`'s TAKX source and gesture (try
the globe's select listener first, BHV-HO-42), icons (`asset://` and `iconColor`, BHV-MI-09), the default marker group,
which TAKX objects count as map items (#46); whether map groups map onto Explorer groups (#47: partially, #47);
ellipse axes and angle, `archive` in TAKX, and whether item meta (the owner tag) persists with an archived shape (#48); the CoT source and the loopback question (#49); where plugin
preferences live (#50); `closeDropdown` on a popped-out panel (#52); batch timings (#44). A ticket that changes one
updates the clause in this spec.
