# Write contract: sync API, async variants later (option C)

**Decision:**
- All bridge functions are synchronous, matching `@atak-reactive/sdk`'s 71 sync functions.
- Reads run on TAKX's UI thread (EDT); the JavaFX thread waits with a timeout (about 3 ms per round trip in the spike).
- Writes are queued to the EDT and return immediately; a return value means "accepted", not "applied", as in ATAK today (rixau/atak-reactive#13).
- Threading rule: EDT code never waits on the JavaFX thread. Enforced in review and by a test.
- `…Async` variants that confirm a write was applied come after the MVP, recorded in the SDK parity allowlist.

**Context:** Roadmap #1, Phase 0; spike `FINDINGS.md`, "Threading and deadlocks".

**Options considered:**
- A: sync only. Same as C without a fix path for #13.
- B: promise-based everything. Rejected: changes every signature, so React code doesn't port between hosts.
- C (chosen).

**Consequences:** keeps SDK parity; keeps #13's weakness for now; deadlock-safe only while the threading rule holds.

**Made by:** owner.
