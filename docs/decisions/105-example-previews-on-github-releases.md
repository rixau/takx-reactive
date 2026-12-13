# Example previews: workflow artifacts while the licence is PENDING, then per-PR pre-releases; `example-v*` releases only by the owner's hand

**Decision 1: nothing is released while `license.txt` is PENDING** (Made by: orchestrator, PR #128 review round 1).

> **Since `109-licenses.md` (#141):** the gate reads `license.txt`'s `java=` line, now `GPL-3.0-only`, so previews become pre-releases. A PR also needs a licensed base branch, so #141 itself got none; the PRs after it do.
- No GitHub release of any kind, PR preview or `example-v*`, is created while `license.txt` is `PENDING`.
  - The runtime bundles OpenJFX, WebKit, GStreamer and the MSVC/UCRT DLLs.
  - Whether we may redistribute them waits on the owner's licence decision (#109; `102-one-runtime-jar-for-linux-and-windows.md`, `100-license-source.md`).
  - Until then, a preview is a **workflow artifact only**, and the sticky PR comment links the artifact.
- Creating any GitHub release runs `scripts/check-license.sh` in strict mode first (the `license-gate` job), so a PENDING licence fails the run. `scripts/publish-example-release.sh` refuses PENDING a second time, before it calls `gh`.
- A real `example-v*` release needs an owner-only trigger. It runs only from `workflow_dispatch` on `main`, with `dry-run` off, and with `github.triggering_actor` equal to the repository owner. A push to `main` that bumps `example/version.txt` builds and checks the jars, then says to run the workflow by hand. It creates nothing.
- The pre-release that PR #128's first run created (`example-preview-pr128`) was deleted with its tag. No preview releases or tags remain. Scratch PR #129's was already deleted at close.
- **For the owner:** the workflow artifacts are public in effect: any signed-in GitHub user can download them from a public repo. They hold the same jars. Whether to keep them before #109 is the owner's call. To stop them, drop the upload step (the build and check still run), or make the repo private.

**Decision 2: where previews and releases live, once a licence is set.**
- **PR preview:** one pre-release per PR, tag `example-preview-pr<N>`, at the PR head. Each push deletes it and creates it again at the new head, so the link stays stable. It is deleted with its tag when the PR closes, merged or not.
- **Release candidate:** a PR that changes `example/version.txt` from its base gets the same pre-release, titled as a release candidate.
- **Release:** `example-v<version>`, created by the owner's hand-run (above). A re-run re-uploads the jars only when the tag is on the same commit.
- **Never attach to a tag on another commit.** `gh release create --target` is ignored for an existing tag. So `publish-example-release.sh` resolves the tag itself (`git/matching-refs`, peeling annotated tags) and fails if the tag is on another commit, with or without a release. It also checks afterwards that the tag is on the built commit.
- Every example release and pre-release is `--latest=false`. The repo's "Latest" is left to the library releases.

**Decision 3: versions.**
- The example jar's manifest `Implementation-Version` is:
  - `<example version>-pr<N>+<short sha>` for a preview;
  - `<example version>-rc+<short sha>` for a release candidate;
  - the bare version for a release.

  The suffix comes from `-PexampleVersionSuffix`.
- The jar's file name and `@AppPlugin` version (`ExampleBuildInfo.VERSION`) stay `example/version.txt`. A preview then installs over the example, under the same name, and nothing TAKX parses carries a `+`.
- The runtime jar is the release build of `version.txt` from the same commit, unsuffixed. Its version is half of the bridge/runtime compatibility check (`9-runtime-compatibility-rule.md`).

**Decision 4: what is published, and the guard.**
- Exactly three files: the example jar, the release runtime jar (~86 MB, Linux and Windows) and `SHA256SUMS`.
- `scripts/check-example-preview.sh` checks them before the artifact upload, again before any release, and the release's asset names afterwards. It refuses:
  - any other file;
  - any file or nested jar whose sha256 is a TAKX jar's;
  - any nested jar named like one TAKX ships;
  - any entry in a directory a TAKX 5.8.0 jar has (#88's TAKX jar list, the same data as the scaffold's jar guard; private since #140, `112-takx-jar-list-private.md`);
  - any file containing the TAKX download token.
- The rules apply to the top-level jars and to **every jar nested in them, at any depth**. The runtime ships `lib/javafx-graphics-*.jar!/javafx-swt.jar`. Each nested jar is unpacked and searched itself, never as compressed bytes (review round 1, finding 2).
- `scripts/test-publish-example.sh` (CI job `publish-example-scripts`, no secrets) proves each rule at each depth on made-up jars. It also proves the release script's rules against a stub `gh`.

**Retention:** workflow artifacts for 14 days. Preview pre-releases until the PR closes. `example-v*` releases are kept.

**Secrets and forks:**
- The trigger is `pull_request`, never `pull_request_target`. Fork PRs are skipped with a notice: no secrets, and the build needs the private TAKX jars. A run without `CI_SDK_TOKEN` (Dependabot) is skipped with a notice too.
- `build` (the PR's Gradle and npm, with the TAKX token) and `license-gate` (Gradle) have a read-only `GITHUB_TOKEN`.
- `release` has `contents: write`, `comment` has `pull-requests: write`, and `cleanup` has both. None of them runs a build.
- Checkouts don't persist credentials.

**Context:** #105 (Phase 5), PR #128 and its review round 1. The model is atak-reactive's `publish-example.yml` and rixau/atak-reactive#62, #68 and #79. Their lessons are kept:
- the PR head SHA, not the merge commit (#68);
- a bump detected against the PR's or push's base, never `HEAD~1`;
- one concurrency group per PR, never cancelled;
- forks skipped;
- a version bump is a release candidate;
- the example builds the bridge and the SDK from source, so a preview carries the PR's library code.

**Options considered:**
- **Previews as pre-releases now, licence or not** (the first version of this PR). Rejected by the orchestrator: it is redistribution before #109.
- **Workflow artifacts only, permanently.** Rejected once a licence is set: downloading one needs a GitHub login, it comes as a zip, and it expires.
- **A protected environment with the owner as required reviewer, instead of an owner-only `workflow_dispatch`.** Not chosen: it needs repository settings that only the owner should create. The dispatch check needs none. Either satisfies the orchestrator's rule.
- **A new pre-release per push.** Rejected: about 86 MB per push piling up, and no stable link.
- **Marking previews stale at close instead of deleting them.** Rejected: stale unmerged builds stay downloadable and look official.
- **The suffix in the jar file name or `@AppPlugin` version.** Rejected: a preview would sit next to the released example, and TAKX's handling of `+` is untested.
- **`pull_request_target`, so fork PRs get previews.** Rejected: a fork's code would run with secrets, a write token and the private TAKX jars.

**Consequences:**
- Until #109, reviewers download the zip artifact (signed in) from the PR comment. Each preview push stores about 86.5 MB of artifact for 14 days.
- When the licence is set (`scripts/set-license.sh`), previews become pre-releases on the next push with no workflow change. The tag `example-preview-pr<N>` moves on every push: don't build on it.
- Bumping `example/version.txt` on `main` no longer releases by itself. The owner runs the workflow by hand. A `dry-run` dispatch works on any branch, for anyone with write access.
- Nothing here publishes to npm or Maven.
- A PR that edits this workflow or its scripts can change what its own run does. That is the same trust as `test.yml`: only collaborators can push same-repo branches, and fork PRs never reach these jobs.

**Made by:** decision 1, orchestrator (PR #128 review round 1). Decisions 2–4, implementer agent, #105.
