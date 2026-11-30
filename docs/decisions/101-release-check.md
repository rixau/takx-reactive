# One release-readiness script, run per PR and first in publish.yml

**Decision:**
- `scripts/check-release.sh` is the single place that checks a release is consistent: versions (`version.txt`, both `package.json`s and lockfiles), the built stamps (SDK `SDK_VERSION`, the CLI's `--version` and banner, the bridge jar's and the example jar's `BridgeInfo`, the release and dev runtime jars' `RuntimeBuildInfo.VERSION`), a non-local `init` scaffold's coordinates, and both npm tarballs' contents.
- **The published coordinates come from the Gradle build** (`artifactId`s in `*/build.gradle`, group from the root `build.gradle`), not a list in the script. Every `dev.atakreactive:<artifact>` that the scaffold or the CLI references must be one of them, so a renamed or added artifact (e.g. #102's Windows runtime) can't leave the CLI pointing at coordinates that never publish (rixau/atak-reactive#7).
- **CI:** a new `release-check` job runs the checks that need no TAKX jar (`source`) and the failure tests, on every PR including forks. The jar-stamp checks moved out of `test.yml` into the script and are called from the jobs that already build those jars (`lib-compile`, `runtime-compile`, `example-build`), so they stay gated on same-repo PRs. The dev runtime jar's version is now checked too (only the release jar was). `jar-jobs-deferred` warns when a fork PR changes the script.
- **Accepted versions:** canonical `major.minor.patch` with an optional pre-release (`0.2.0-rc.1`); a numeric identifier never has a leading zero (npm would normalise `rc.01` to `rc.1` while Maven and the stamps keep `rc.01`). Build metadata is refused (npm drops it, so two versions collide) and so is SNAPSHOT (Maven Central refuses it). A pre-release must be published to npm with a dist-tag other than `latest` (#104).
- **Registry checks** (opt-in, network, per target): `unpublished-maven`, `unpublished-npm` (reads the packument's `time`, so an unpublished version still counts as used) and `published-maven`; `unpublished` is both `unpublished-*`. None is in a group, so PR CI stays offline. **publish.yml (#104)** runs `all unpublished` before a fresh release, and `all published-maven unpublished-npm` to finish a release whose jars reached Central but whose npm half failed (it then publishes npm only). This keeps rixau/atak-reactive PR #42's order (Maven, then npm) resumable without bumping the version and orphaning the jars on Central. A release where only some jars reached Central can't be resumed: it needs a new version.
- **Publish runs need a license** (#100/#125): every run with a registry check also runs `publishable`, which fails while `license.txt` is `PENDING` or either package is `"private": true`; other runs only report it.
- **License:** read from #100's `license.txt`. While it is `PENDING` (or missing) the `pack` check prints a notice and doesn't require `LICENSE`; once it holds a real id, both tarballs must contain `LICENSE`. #100 owns the field values and the publish gate.

**Context:** #101; rixau/atak-reactive#7 and PR #42 (npm advertising coordinates that never published; versions can't be reused), PR #1 (a stale CLI from npx: hence the banner check), #9/#10 (a hard-coded bridge version); `71-local-publishing.md`, `72-init-scaffold.md`, `88-takx-jar-manifest.md`, `9-bridge-host-versions.md`, `9-runtime-compatibility-rule.md`.

**Options considered:**
- **Keep the jar checks inline in `test.yml`** and add the rest beside them. Rejected: publish.yml would duplicate them, and the two copies would drift.
- **One CI job that builds everything and runs `all`.** Rejected: it would rebuild the jars the gated jobs already build and need the TAKX jars, so fork PRs would get no version check at all.
- **A fixed list of coordinates in the script.** Rejected: it is a third copy next to the build and the CLI.
- **Skipping registries that already hold "the same" artifact** (comparing checksums) to resume. Rejected: the jars aren't reproducible byte for byte, so it can't tell a resume from a reuse; an explicit resume mode is clearer.
- **Check `unpublished` on every PR.** Rejected: it needs the network, and right after a release every PR would fail until `version.txt` is bumped.

**Consequences:**
- A PR that bumps one version but not the others, or edits a template so the scaffold references an unpublished artifact, fails `release-check`.
- The failure tests use stand-in jars compiled with `javac`, so they need a JDK but no TAKX jar or Gradle build; the real jars are checked in the gated jobs.
- `npm pack --dry-run` runs `prepack`, so the SDK's `dist/` is rebuilt during the check, as at publish.

**Made by:** implementer agent, #101.
