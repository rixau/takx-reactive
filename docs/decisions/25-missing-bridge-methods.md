# A bridge method the injected bridge lacks fails with `BridgeMethodMissingError`

**Decision:**
- Every SDK wrapper calls the bridge through one helper, `callBridge(method, ...args)` in `sdk/src/bridge/native.ts`, next to `getBridge()` (moved there from `core.ts`, see below), instead of `getBridge().method(...)`. When the bridge in use doesn't have `method` as a function, it throws `BridgeMethodMissingError` with `method`, `bridgeVersion` and the message `[takx-reactive] bridge has no <method> (bridge version <v>, SDK <v>). ...`, instead of `TypeError: getBridge(...).addMarker is not a function`. `hasBridgeMethod(method)` lets a wrapper with an optional method (e.g. `closeDropdown`, which atak-reactive calls as `closeDropdown?.()`) choose a no-op.
- `BridgeMethodMissingError` is exported (TAKX-only addition, for the parity allowlist), so a page or the Test page (#32) can tell "not implemented on this bridge" from a real failure: `e instanceof BridgeMethodMissingError`, then `e.method`. `callBridge`, `hasBridgeMethod` and `getBridge` stay internal.
- Without `window._takx` the mock answers, and it implements every `NativeBridge` method, so browser development is unaffected.
- `getBridge()`, the version check and the helper live in `bridge/native.ts`, which the barrel doesn't re-export; `core.ts` keeps `SDK_VERSION`, `isNative`, `getVersionInfo` and re-exports the error. The ticket asked for the helper in `core.ts`, but `core.ts` is re-exported with `export *` (`bridge/index.ts`), which would have made `getBridge`/`callBridge` public.

**How Phase 3 retires it:** each Phase 3 feature adds its methods to the Java `TakxBridge`, and its wrappers stop throwing on a matching bridge. When the last feature lands, Phase 3's method/event contract test (#1 Phase 3 "Tests") checks that `TakxBridge` has every `NativeBridge` method, so on a matching bridge the error can't happen. The helper stays: after Phase 3 it only fires for a plugin whose bridge is older than its SDK (which the version check already warns about), and it reports that clearly instead of a `TypeError`. The message says "this TAKX bridge doesn't implement it", which reads correctly in both cases.

**Context:** #25; Phase 2 ports the SDK before Phase 3 adds the bridge methods (#1); #32 needs checks that skip with `bridge has no <method>` rather than fail.

**Options considered:**
- *Optional methods in `NativeBridge`* (`addMarker?(...)`) and `?.` at each call. Rejected: every wrapper would silently return `undefined`/`false` on a real TAKX, which looks like a failed write rather than a missing feature, and #32 couldn't tell the difference.
- *A Proxy around `window._takx`* that throws on unknown properties. Rejected: JavaFX's `JSObject` bridge objects can't be wrapped reliably, and it would hide the check from the type system.
- *Fall back to the mock per method* on a real TAKX. Rejected: a plugin would show fake data in TAKX without any error.
- *Plain `Error`*. Rejected: callers would have to match message text.

**Consequences:** domain tickets (#26–#30) call `callBridge`; the parity allowlist lists `BridgeMethodMissingError` as `takx-only`. atak-reactive's behaviour on a missing method (a `TypeError`) differs, but only on bridges older than their SDK.

**Made by:** implementer agent, #25.
