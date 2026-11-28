# The SDK lives in takx-reactive

**Decision:** `sdk/` in this repo, published as `@takx-reactive/sdk`, ported from `@atak-reactive/sdk` with the same export names and signatures wherever TAKX supports the feature. Android-only exports are removed, not stubbed. The bridge global is `window._takx`.

**Context:** Roadmap #1, Phase 0.

**Options considered:**
- Shared `@atak-reactive/sdk`, made host-neutral. Rejected: every TAKX change would need an atak-reactive release, gated on its ATAK bridge builds, and the version handshake would break across repos.
- Separate SDK (chosen).

**Consequences:** the two SDKs can drift. Phase 2 adds a CI parity check against `@atak-reactive/sdk`'s exports, with an allowlist for intentional differences. The Test page is ported, not shared. No atak-reactive changes are needed for the MVP.

**Made by:** owner.
