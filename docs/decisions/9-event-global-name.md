# Java → JS events keep the global `window.__atakBridge`; event data goes through `JSON.parse`

**Decision:**
- Java pushes events with `window.__atakBridge.emit(event, data)`, the same global as `@atak-reactive/sdk` and the spike. Not renamed.
- The runtime passes the event name and the JSON as JS string literals, for every Java → JS send (including #8's `dropDownVisible`), and the page parses the JSON (`emit("e", JSON.parse("…"))`), instead of splicing raw JSON into the script as atak-reactive does. Invalid JSON is logged and dropped; it can't run as script.
- `subscribe`/`unsubscribe` keep atak-reactive's names and semantics (first listener subscribes, last unsubscribes). The SDK replays its subscriptions on every `takxready`, and the bridge drops the previous page's subscriptions just before each injection (`PanelBridge.pageLoading`), so Java's set always matches the current page.

**Context:** #9; `6-runtime-library-plugin.md` left the name open (`BridgeInjector.EVENT_GLOBAL`); spike `web/src/bridge.ts`.

**Options considered:**
- Rename to a TAKX name (e.g. `__takxBridge`). Rejected: an SDK difference for no gain. There is no ATAK in TAKX to clash with, and keeping the name lets `events.ts` and test helpers (`emitFromNative`) port unchanged in Phase 2.
- Raw JSON splice (atak-reactive). Rejected: any caller passing unvalidated text would run script in the page. The parse costs microseconds.

**Consequences:** no parity-allowlist entry for the global. #10 reserves the runtime-owned globals as bridge names: `_takx`, `_takxPanel` (#8), `__atakBridge`, and `_atak`. `ReactivePanel.emit` now rejects an empty event name and needs valid JSON text (a JS expression is no longer accepted).

**Made by:** implementer agent, #9.
