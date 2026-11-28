# CI gets the TAKX platform jar from a private release

**Decision:** `platform-5.8.0.jar` (from the TAKX 5.8.0 Linux installer) is stored on release `takx-5.8.0` in private `rixau/atak-ci-resources`, read in CI with the `CI_SDK_TOKEN` secret. Jobs that need it skip on fork PRs.

**Context:** Roadmap #1, Phase 0. Same pattern as atak-reactive's ATAK SDK jars (spike-k).

**Options considered:** building TAKX from source in CI (needs TAK.gov Artifactory access); committing the jar (redistribution in a public repo).

**Consequences:** fork PRs don't build jar-dependent jobs. A new TAKX version means uploading a new release.

**Made by:** owner.
