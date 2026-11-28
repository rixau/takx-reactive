# Bridge version API: atak-reactive's names, plus TAKX-specific version methods and `getVersionInfo()`

**Decision:**
- `TakxBridge` (`lib/`) is the core bridge app plugins pass to `ReactivePanel`. JS-facing: `getBridgeVersion()` (same as atak-reactive), `getBridgeTakxVersion()` (TAKX version compiled against; renamed counterpart of `getBridgeAtakVersion`), `getRuntimeVersion()` and `getTakxVersion()` (new: the shared runtime and the running TAKX), `subscribe`, `unsubscribe`.
- The version is stamped from `version.txt` into a generated class that `BridgeInfo` reads reflectively; sources built without it report `unknown`, as atak-reactive does. CI runs `BridgeInfo` from the built bridge jar and from the example jar, and reads the runtime jar's constant, and fails on anything but `version.txt`.
- SDK core exports `SDK_VERSION`, `isNative`, `on`, `off` (atak-reactive names) and adds `getVersionInfo()` / `VersionInfo` (TAKX-only, for Home in #11). `SDK_VERSION` falls back to `unknown` rather than atak-reactive's `0.0.0`.
- The runtime gains a `PanelBridge` interface (version, `panelAttached`, `pageLoading`) so it can check the bridge without depending on `lib/`.
- Reads of TAKX state hop to the EDT through `EdtCall.read` (default 2 s timeout); on the EDT it runs inline, so the EDT never waits on the JavaFX thread.

**Context:** #9; `0000-sdk-lives-in-takx-reactive.md` (same export names); atak-reactive `BridgeInfo.java`, `core.ts`, PR rixau/atak-reactive#9/#10.

**Options considered:** one `getHostInfo()` JSON method instead of separate getters (rejected: atak-reactive uses separate string getters); a `getBridgeAtakVersion` alias (rejected: it would report a TAKX version under an ATAK name).

**Consequences:** parity allowlist (Phase 2) records `getBridgeTakxVersion`, `getRuntimeVersion`, `getTakxVersion`, `getVersionInfo`, `VersionInfo`, and the `unknown` fallback. Until #10, app plugins add their own JS methods by subclassing `TakxBridge`.

**Made by:** implementer agent, #9.
