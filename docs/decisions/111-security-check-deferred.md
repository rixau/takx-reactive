# 111: Defer the security stakeholder check to a future release

**Decision:** 0.1.0 ships without the security stakeholder check (#111). It is deferred to a future release.

**Context:** #111, roadmap #1 Phase 0 (the check was moved there so it could still change the design). 0.1.0 adds to TAKX:
- an embedded WebKit (OpenJFX WebView);
- a loopback HTTP server per plugin;
- web pages that can write to the map, send CoT and use the host event bus.

The hardening is recorded in:
- `7-navigation-lock.md`;
- `7-csp.md`, including its known `<link rel=preload as=fetch>` gap;
- `7-session-token-and-port.md` and `7-release-build.md`;
- `6-http2-loader-flag.md` and `6-asset-server-per-plugin.md`;
- `76-vite-from-the-project.md` (the dev server's Host/Origin checks).

No independent security review has been done.

**Options considered:**
- Hold 0.1.0 for the review.
- Defer it (chosen).

**Consequences:**
- 0.1.0's security posture rests on the loop's own hardening and its functionality reviews.
- #1's Phase 0 security box stays open.
- The review can still lead to design changes in a later release, and some of those changes could break the API.
- #111 no longer gates the merge to `main` (#114) or the publish (#115).

**Made by:** owner, 2026-12-13.
