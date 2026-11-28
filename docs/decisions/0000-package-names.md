# Package names

**Decision:** npm packages `@takx-reactive/sdk` and `@takx-reactive/cli` (the `takx-reactive` npm org exists). Maven artifacts under the existing, verified `dev.atakreactive` namespace, e.g. `dev.atakreactive:takx-bridge`, `dev.atakreactive:takx-runtime`. Exact artifact IDs are settled in Phase 5.

**Context:** Roadmap #1, Phase 0.

**Options considered:** a new Maven namespace (`io.github.rixau`, or a new domain with DNS verification); publishing the CLI under `@atak-reactive`. Rejected for the MVP as unnecessary setup or naming confusion.

**Consequences:** npm and Maven names don't match; the README explains it. A separate namespace can come later.

**Made by:** owner.
