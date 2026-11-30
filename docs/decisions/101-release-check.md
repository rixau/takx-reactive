# One release-readiness script, run per PR and first in publish.yml

**Decision:**
- `scripts/check-release.sh` is the single place that checks a release is consistent: versions (`version.txt`, both `package.json`s and lockfiles), the built stamps (SDK `SDK_VERSION`, the CLI's `--version` and banner, the bridge jar's and the example jar's `BridgeInfo`, the release and dev runtime jars' `RuntimeBuildInfo.VERSION`), a non-local `init` scaffold's coordinates, and both npm tarballs' contents.
- **The published coordinates come from the Gradle build** (`artifactId`s in `*/build.gradle`, group from the root `build.gradle`), not a list in the script. Every `dev.atakreactive:<artifact>` that the scaffold or the CLI references must be one of them, so a renamed or added artifact (e.g. #102's Windows runtime) can't leave the CLI pointing at coordinates that never publish (rixau/atak-reactive#7).
- **CI:** a new `release-check` job runs the checks that need no TAKX jar (`source`) and the failure tests, on every PR including forks. The jar-stamp checks moved out of `test.yml` into the script and are called from the jobs that already build those jars (`lib-compile`, `runtime-compile`, `example-build`), so they stay gated on same-repo PRs. The dev runtime jar's version is now checked too (only the release jar was). `jar-jobs-deferred` warns when a fork PR changes the script.
- **Accepted versions:** `major.minor.patch` with an optional pre-release (`0.2.0-rc.1`). Build metadata is refused (npm drops it, so two versions collide) and so is SNAPSHOT (Maven Central refuses it). A pre-release must be published to npm with a dist-tag other than `latest` (#104).
- **`unpublished`** (opt-in, needs the network) refuses a version already on npm or Maven Central: neither can be republished (rixau/atak-reactive PR #42). It is not in any group, so PR CI stays offline-safe; **publish.yml (#104) must run `scripts/check-release.sh all unpublished` before publishing anything.**
- **License:** read from #100's `license.txt`. While it is `PENDING` (or missing) the `pack` check prints a notice and doesn't require `LICENSE`; once it holds a real id, both tarballs must contain `LICENSE`. #100 owns the field values and the publish gate.

**Context:** #101; rixau/atak-reactive#7 and PR #42 (npm advertising coordinates that never published; versions can't be reused), PR #1 (a stale CLI from npx: hence the banner check), #9/#10 (a hard-coded bridge version); `71-local-publishing.md`, `72-init-scaffold.md`, `88-takx-jar-manifest.md`, `9-bridge-host-versions.md`, `9-runtime-compatibility-rule.md`.

**Options considered:**
- **Keep the jar checks inline in `test.yml`** and add the rest beside them. Rejected: publish.yml would duplicate them, and the two copies would drift.
- **One CI job that builds everything and runs `all`.** Rejected: it would rebuild the jars the gated jobs already build and need the TAKX jars, so fork PRs would get no version check at all.
- **A fixed list of coordinates in the script.** Rejected: it is a third copy next to the build and the CLI.
- **Check `unpublished` on every PR.** Rejected: it needs the network, and right after a release every PR would fail until `version.txt` is bumped.

**Consequences:**
- A PR that bumps one version but not the others, or edits a template so the scaffold references an unpublished artifact, fails `release-check`.
- The failure tests use stand-in jars compiled with `javac`, so they need a JDK but no TAKX jar or Gradle build; the real jars are checked in the gated jobs.
- `npm pack --dry-run` runs `prepack`, so the SDK's `dist/` is rebuilt during the check, as at publish.

**Made by:** implementer agent, #101.
