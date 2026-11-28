# A plugin's bridge must share the runtime's major.minor; a mismatch blocks the page with a visible error

**Decision:**
- **Lockstep inside the repo** (Phase 0 recommendation): `version.txt` stamps the SDK, the bridge (`lib/`), the runtime and the CLI. The SDK and the bridge ship inside the same app plugin, so they match exactly.
- **Bridge ↔ runtime:** an app plugin's bridge is accepted when its **major.minor equals the installed runtime's** (`0.1.x` bridges on any `0.1.x` runtime). Patch versions may differ in either direction, so patch releases must not change the runtime API that bridges use (`ReactivePanel`, `ReactiveDocking`, `PanelBridge`, `ReactiveRuntime.version()`).
- `unknown` on either side (a build from source with no stamped version) skips the check with a warning in the log. Any other version that isn't `major.minor[.patch]` is incompatible.
- **Who checks:** the runtime, when the panel is built (`ReactivePanel` → `RuntimeCompatibility.check`), reading the bridge's version through the `PanelBridge` interface. On a mismatch it logs an error naming both versions and the fix, and the panel shows an error page (`#takx-version-error`) instead of loading the plugin's page; the bridge is never injected. `ReactivePanel.compatibility()` exposes the result for checks.
- **SDK ↔ bridge** keeps `@atak-reactive/sdk`'s behaviour: a console warning once per page when they differ exactly, skipped for `unknown` and `mock`. `getVersionInfo()` returns the same text as `mismatch` so a page can show it.
- The rule is not semver's "same major": it stays major.minor after 1.0 unless a later decision changes it.

**Context:** #9; roadmap #1 Phase 0 ("which `runtime/` versions a plugin accepts, since several plugins share one runtime"); `6-runtime-library-plugin.md` (the runtime injects whatever object the plugin passes, so their versions can differ).

**Options considered:**
- Exact match. Rejected: every runtime patch would break every installed plugin until all are rebuilt, and plugins are released independently.
- Same major only (semver). Rejected for 0.x, where minors break; and the runtime API is young enough that minors will keep changing it.
- Runtime ≥ bridge (newer runtimes accept older bridges). Attractive later, but needs a backwards-compatibility promise for the runtime API that nobody can keep yet.
- Warn and load anyway. Rejected: a plugin built against another minor can fail with `NoSuchMethodError` deep in the page or Java code, which is the quiet failure the ticket rules out.
- Check in the bridge (`lib/`) instead of the runtime. Rejected: a newer bridge can't stop itself being loaded by an older runtime that lacks the check, while the runtime always runs its own check. (The bridge still reports `getRuntimeVersion()` for display.)

**Consequences:**
- Installing a runtime from another minor stops every plugin built for the old minor, loudly, until it is rebuilt. With several plugins in one TAKX, they must move minors together. `preflight` (Phase 4) should check this before install.
- A plain object passed to `ReactivePanel.Builder.bridge(...)` (not a `PanelBridge`) gets no check; only takx-reactive's bridge is versioned.
- Patch releases of the runtime must keep the runtime API bridges use; a change that can't must bump the minor.
- Reversible but costly: loosening the rule later is easy, tightening it after plugins ship is not.

**Made by:** implementer agent, #9.
