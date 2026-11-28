# SDK test dependencies: jsdom 26, React Testing Library 16, react-dom 19

**Decision:** `sdk/` adds `@testing-library/react` ^16.3, `react-dom` ^19 and `@types/react-dom` ^19 as dev dependencies, for the hook tests #26–#30 port. jsdom stays at ^26.1 (already in `sdk/package.json` and `vitest.config.ts`'s `environment: 'jsdom'`), not atak-reactive's ^29. The lockfile is generated with npm 10.9 (Node 22) and `npm ci` installs it cleanly.

**Context:** #25; `5-node-toolchain.md` (npm 10.9, which CI's Node 22 ships, can't resolve jsdom 29: "Cannot read properties of null (reading 'edgesOut')"; jsdom was deferred to Phase 2); atak-reactive's `sdk/package.json`.

**Options considered:**
- *jsdom 29 with an npm 11 lockfile* (atak-reactive's version). Rejected: needs the lockfile regenerated with npm 11 every time it changes, while CI and contributors use npm 10; nothing in the SDK's tests needs jsdom 27+.
- *happy-dom.* Rejected: atak-reactive's tests are written against jsdom.

**Consequences:** jsdom can move to 29 when the toolchain moves to npm 11 (or Node 24). React Testing Library's `renderHook` needs `react-dom` at the same version as `react` (both 19.x here).

**Made by:** implementer agent, #25.
