# Example previews and releases live on this repo's GitHub releases; previews are per-PR pre-releases deleted at close

**Decision:**
- **Where.** `publish-example.yml` publishes to this repo's GitHub releases (and workflow artifacts). TAKX has no Arsenal C2, the channel atak-reactive's example uses.
  - **PR preview:** one pre-release per PR, tag `example-preview-pr<N>`, pointing at the PR head. Each push deletes it and creates it again at the new head, so the link stays the same. A sticky PR comment (`<!-- publish-example -->`) links the release and the run's artifact.
  - **Release candidate:** a PR that changes `example/version.txt` from its base gets the same pre-release, titled as a release candidate.
  - **Release:** `example-v<version>`, a full release, created when a push to `main` changes `example/version.txt` from the push's base. `workflow_dispatch` on `main` re-publishes it. A release whose tag is already on another commit is refused: bump the version instead.
  - Every example release and pre-release is `--latest=false`. The repo's "Latest" is left to the library releases.
- **Versions.** The example jar's manifest `Implementation-Version` is `<example version>-pr<N>+<short sha>` for a preview, `<example version>-rc+<short sha>` for a release candidate, and the bare version for a release. The suffix comes from `-PexampleVersionSuffix`.
  - The jar's file name and `@AppPlugin` version (`ExampleBuildInfo.VERSION`) stay `example/version.txt`. A preview then installs over the example, under the same name, and nothing TAKX parses carries a `+`.
  - The runtime jar is the release build of `version.txt` from the same commit, unsuffixed. Its version is half of the bridge/runtime compatibility check (`9-runtime-compatibility-rule.md`).
- **What is published:** exactly the example jar, the release runtime jar (~86 MB, Linux and Windows, `102-one-runtime-jar-for-linux-and-windows.md`) and `SHA256SUMS`.
  - `scripts/check-example-preview.sh` checks the files before the artifact upload, again in the publish job, and the release's asset names afterwards.
  - It refuses any other file, any file or nested jar whose sha256 is a TAKX jar's, any nested jar named like one TAKX ships, and any entry, nested jars included, in a directory a TAKX 5.8.0 jar has. That is #88's committed jar manifest, the same data as the scaffold's jar guard.
  - It also refuses a jar with an entry containing the TAKX download token.
- **Retention.**
  - Preview pre-release: deleted with its tag when the PR closes, merged or not. The sticky comment then says it was removed.
  - Workflow artifacts: 14 days, previews and releases alike.
  - `example-v*` releases: kept.
- **Secrets and forks.**
  - The trigger is `pull_request`, never `pull_request_target`. Fork PRs are skipped with a notice: no secrets, and the build needs the private TAKX jars. A run without `CI_SDK_TOKEN` (Dependabot) is skipped with a notice too.
  - The build job runs the PR's Gradle and npm with the TAKX token and a read-only `GITHUB_TOKEN`.
  - Only the publish and cleanup jobs get `contents: write` and `pull-requests: write`. They run no build: they handle the checked artifact, the check script and `gh`.
  - Checkouts don't persist credentials.

**Context:** #105 (Phase 5). atak-reactive's `publish-example.yml` and rixau/atak-reactive#62, #68 and #79 are the model. Their lessons are kept here:
- build the PR head SHA, not the merge commit (#68);
- detect a bump against the PR's or push's base, never `HEAD~1`;
- one concurrency group per PR, never cancelled mid-publish;
- skip forks;
- a PR that bumps the version is a release candidate;
- the example builds the bridge and the SDK from source, so a preview carries the PR's library code.

**Options considered:**
- **Workflow artifacts only.** Rejected as the only home: downloading one needs a GitHub login, it comes as a zip, and it expires. It is kept as the second link.
- **A new pre-release per push** (`example-preview-pr<N>-<sha>`). Rejected: about 86 MB of runtime per push, piling up on a public repo, and no stable link.
- **Marking previews stale at close instead of deleting them.** Rejected: a stale pre-release of unmerged code is still downloadable and looks official. The merged code ships in the next `example-v*` release.
- **Ship only the example jar and link the runtime elsewhere.** Rejected: there is no published runtime yet (Maven Central is owner-gated, see runbook #2 "Stops"), and the preview should install as one set from one commit.
- **The suffix in the jar file name or `@AppPlugin` version too.** Rejected: an installed preview would sit next to the released example instead of replacing it, and TAKX's handling of `+` in a plugin version is untested.
- **`pull_request_target`, so fork PRs get previews.** Rejected: it runs with secrets and a write token. Building a fork's code there would hand both, and the private TAKX jars, to unreviewed code.

**Consequences:**
- Each preview push stores about 86.5 MB as a release asset and again as a 14-day artifact. Only one preview release per open PR exists at a time.
- The tag `example-preview-pr<N>` moves on every push. Don't build on it.
- `workflow_dispatch` only exists once this workflow is on the default branch (`main`). Until `release/0.1.0` merges, the dispatch and `dry-run` paths can't be run. The PR path, which runs the same build and check, can.
- A main release needs the owner's merge to `main`. Nothing here publishes to npm or Maven.
- A PR that edits this workflow or the scripts can change what its own run does. That is the same trust as `test.yml`: only collaborators can push same-repo branches, and fork PRs never reach these jobs.

**Made by:** implementer agent, #105.
