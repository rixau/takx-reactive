# The event map keeps the name `AtakEventMap`; `on`/`off` are typed by it and also take custom names

**Decision:**
- `sdk/src/types/events.ts` keeps atak-reactive's names `AtakEventMap` and `AtakEventName`, with no TAKX aliases. Its 0.1.0 members: `selfLocationChanged`, `mapClick`, `mapLongPress`, `itemSelected`, `mapItemsChanged`, `cotReceived`, `dropDownVisible` (#8), `preferenceChanged`. Android-only and deferred events are left out (`25-sdk-port-scope.md`).
- `on`/`off` have two overloads: `on<E extends AtakEventName>(event: E, fn: (data: AtakEventMap[E]) => void)`, as in atak-reactive, and `on<T = unknown>(event, fn: (data: T) => void)` for any name **not** in the map (a plugin's own events, e.g. the example's `on<{...}>('run-checks', ...)`). A map name with the wrong listener type doesn't compile (unless the caller passes an explicit type argument, which selects the second overload). Same for `off`.
- #9's `takxready` replay is unchanged.
- The host event bus (#30) can deliver over `on`/`off` with its own names through the second overload, so it needs no change here; if it adds a host event to the map, that's a one-line edit to `types/events.ts`.

**Context:** #25; `9-event-global-name.md` (events arrive on `window.__atakBridge`, JSON parsed); #9's `on`/`off` took any string, and the example relies on that.

**Options considered:**
- *Rename to `TakxEventMap`/`TakxEventName`*, or add them as aliases. Rejected: code that imports `AtakEventMap` would stop compiling for a name change, and aliases are two more TAKX-only exports for no behaviour. The "Atak" prefix is already accepted for `useAtakEvent` and `__atakBridge`.
- *atak-reactive's signature only* (`E extends AtakEventName`). Rejected: breaks the example's `run-checks` and any plugin's own Java events, which TAKX plugins send through `ReactivePanel.emit`.
- *Keep #9's untyped `on(event: string)`.* Rejected: loses the typing atak-reactive code relies on.

**Consequences:** `on`, `off` and `AtakEventMap` differ from atak-reactive's in the parity check: `on`/`off` as a `signature` entry (accepts more), `AtakEventMap` as a `signature` entry (fewer members). Code written for atak-reactive that listens to a dropped event (e.g. `backPressed`) compiles through the custom-name overload but never fires; the allowlist's `android-only` entries list them.

**Made by:** implementer agent, #25.
