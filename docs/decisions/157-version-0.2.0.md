# The Arsenal C2 findings (#157) ship as 0.2.0, on release/0.2.0

**Decision:** the fixes for #146–#154 go into **0.2.0**, not 0.1.1. Work merges into `release/0.2.0`, branched from `main` at `v0.1.0` (`fd04a26`). It merges to `main` when 0.2.0 ships, by the owner. Roadmap and runbook are issues on this repo (see #157).

**Context:** #157, which collects what building Arsenal C2's TAKX client on 0.1.0 turned up (JAMMS-US/arsenal-c2#389). Two of its fixes change the API a plugin's page and bridges see: #147 (custom bridge calls off the JavaFX thread, returning promises) and #151 (bridge methods exposed only on opt-in, core bridge optional).

**Options considered:**
- 0.1.1 for everything. Rejected: `9-runtime-compatibility-rule.md` says patch releases must not change the runtime API bridges use, and #147 and #151 do.
- 0.1.1 for the non-breaking fixes (#148, #154, docs), then 0.2.0 for the rest. The orchestrator's recommendation; the owner chose one minor release instead.
- 0.2.0 for everything (chosen).

**Consequences:**
- Under the compatibility rule, a 0.2 runtime refuses every 0.1 plugin with the version error page, so every installed plugin (Arsenal's client included) has to be rebuilt on 0.2 before the runtime is replaced. 0.2.0 ships a migration guide, and `preflight` / `install-runtime` say which plugins the swap will stop.
- Breaking changes are allowed within 0.2.0 but each is logged here with its migration path.
- `release/0.1.1` and its milestone (#155, #156, open PR #158) are left as they are; the owner decides whether they move to 0.2.0.

**Made by:** owner (version and branch), 2026-12-16.
