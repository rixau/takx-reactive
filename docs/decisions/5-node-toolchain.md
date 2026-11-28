# Node 22, vitest 4, no jsdom yet

**Decision:** Node 22 (`.nvmrc`, used by every CI job through `node-version-file`), matching atak-reactive's CI. `sdk/` and `cli/` use tsup 8, TypeScript 5.8 and vitest 4, as atak-reactive does, so Phase 2's port carries over. Both read `version.txt` in their tsup and vitest configs, and their tests fail when `package.json`'s version differs from it. The SDK's tests run in vitest's `node` environment for now; jsdom comes with the Phase 2 port.

**Context:** #5.

**Options considered:** Node 20 (enough for vitest 4, but atak-reactive and the example build use 22); adding jsdom 29 now (npm 10.9, which ships with Node 22, fails to resolve it with "Cannot read properties of null (reading 'edgesOut')", and the placeholder has no DOM code). Lockfiles were generated with npm 11 and install cleanly with `npm ci` on npm 10.

**Consequences:** Phase 2 adds jsdom and may need a lockfile generated with npm 11 again.

**Made by:** implementer agent, #5.
