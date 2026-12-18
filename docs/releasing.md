# Releasing takx-reactive

`.github/workflows/publish.yml` publishes one version, in this order:

1. the jars to Maven Central: `dev.atakreactive:takx-bridge`, `takx-runtime`, `takx-runtime-dev`, and the Gradle plugin `dev.atakreactive:takx-gradle-plugin` with its plugin marker (see "The Gradle plugin");
2. then `@takx-reactive/sdk` and `@takx-reactive/cli` to npm, only once the jars are on Maven Central;
3. then the `v<version>` tag and a GitHub release at the commit they were built from.

npm waits for Maven because neither registry lets a version be reused. If npm went first and the jars then failed, the published CLI would scaffold plugins against jars that don't exist (rixau/atak-reactive PR #42). Jars on Central without npm can be recovered (see "Recovering from a partial publish").

Why it works this way is in #104.

## What can publish

Two things start a real run, and only when you (`rixau`) do them:
- **A push to `main` that changes `version.txt`** (#320), as in atak-reactive. Normally that is merging the PR (or the `release/*` branch) that bumps the version. "Changes" means `version.txt` differs from the push's base (`github.event.before`, which for a merge is `main`'s previous head), so a bump followed by other commits in the same push still counts, and a merge whose `version.txt` matches `main`'s is a dry run. The pusher must be you: whoever merges the PR, or pushes, is the run's `github.actor`. Anyone else's push is a dry run.
- **A `workflow_dispatch` of Publish with `dry-run` unticked**, fired by you from `main` or a `release/*` branch.

A re-run of a real run must also be started by you (`github.triggering_actor`), or it is refused. The jobs that hold a secret (`maven-publish`, `npm-publish`) run in the `release` environment, and each one waits for your approval, so **a real run still asks you twice**, whichever way it started: once before the upload to Central, and once before npm. Nothing is uploaded until you approve.

Everything else is a dry run, and a dry run can't publish:
- every pull request (forks included) and every other push that touches the publishing files, including pushes to `release/*` that change `version.txt`;
- any dispatch left on `dry-run`.

A real run of a version that is already on Maven Central or npm, or whose `v<version>` tag exists, stops in the `gates` job before anything is built (`check-release.sh unpublished`, the tag check). So does one with a `PENDING` licence. That is a failed run, and nothing was published.

A dry run builds, stages, signs (with a throwaway key generated in the job) and checks everything. It stops before the upload and runs `npm publish --dry-run`. Where a real run would stop (a licence in `license.txt` set back to `PENDING`, `"private": true`, a version already on Central or npm, an existing tag), it warns and carries on.

## One-time setup (#110)

The `release` environment already exists (Settings → Environments → `release`):
- **Required reviewer:** `rixau`. Self-review is allowed, since you are also the one who fires the run.
- **Deployment branches:** `main` and `release/*`. Pull-request refs can never use it.

Check that it still looks like that, then add these **environment secrets** to it (not repository secrets):

| Secret | What |
|---|---|
| `SONATYPE_USERNAME`, `SONATYPE_PASSWORD` | A Central Portal **user token** (central.sonatype.com → Account → Generate User Token), not your login, for the verified `dev.atakreactive` namespace. |
| `GPG_SIGNING_KEY` | The ASCII-armoured private key `7EC852574A5DA8D5` (`takx-reactive <ci@atakreactive.dev>`, fingerprint `E9D6293BFC85B91C5A79A4737EC852574A5DA8D5`; takx-reactive's own key, not atak-reactive's `300348D2F9D176C0`, see #110): `gpg --armor --export-secret-keys 7EC852574A5DA8D5`. Its public key must be on keys.openpgp.org or keyserver.ubuntu.com: `gpg --keyserver keyserver.ubuntu.com --send-keys 7EC852574A5DA8D5`. |
| `GPG_PASSPHRASE` | Its passphrase. |
| `NPM_TOKEN` | An npm **granular access token** with publish rights on `@takx-reactive/sdk` and `@takx-reactive/cli` (or the `@takx-reactive` scope). |

Then **delete the repository-level `NPM_TOKEN`**. A repository secret is available to any workflow job that names it, including jobs in a same-repo pull request. An environment secret is only available to jobs that pass the `release` environment's approval.

**npm trusted publishing (optional, instead of `NPM_TOKEN`).** Use this if npm refuses the token because of 2FA. It works only once each package exists on npm, so the first publish still needs the token.
1. On npmjs.com, open each package → Settings → Trusted publishing → GitHub Actions.
2. Fill in owner `rixau`, repository `takx-reactive`, workflow `publish.yml` and **environment `release`**. The environment matters: without it, any run of `publish.yml` could exchange its OIDC token.
3. Remove `NPM_TOKEN`.

`npm-publish` already has `id-token: write` and npm 11.6. It also publishes with `--provenance` either way.

## Before a release

1. Every component in `license.txt` must have a real licence. Today: `java=GPL-3.0-only` (the bridge and runtime jars, text in `LICENSE`), `sdk=MIT` and `cli=MIT` (texts in `sdk/LICENSE`, `cli/LICENSE`; `cli=` also covers the Gradle plugin); see #109. `scripts/check-license.sh` must pass (CI runs it strictly). To change one: `scripts/set-license.sh <component> <SPDX id>`, then put that licence's text in its file. If any component says `PENDING`, a real run fails at the `gates` job and nothing is built.
2. `version.txt`, both `package.json` and both lockfiles must agree; `scripts/check-release.sh` checks this, and CI runs it.
3. **README.md's status line** says the version is released: `> **Status: <version>, released.**` in place of
   `> **Status: <version> in development; <previous> is released.**`, with its bullets saying what is now on npm, Maven
   Central and the GitHub release (#183). `scripts/check-release.sh` checks the line names `version.txt` on every run
   (`readme-status`), and a publish run's registry checks fail while it still says "in development" (`readme-released`,
   so `gates` stops a real run and warns on a dry run).
4. **The Gradle plugin goes to Maven Central** (#267, decided 2026-12-18). `publish.yml` stages the plugin and its
   marker into the Central bundle (see "The Gradle plugin"); there is no Gradle Plugin Portal step. Nothing to do
   unless that changes.
5. Do a dry run first (next section) on the branch you'll merge, e.g. `gh workflow run publish.yml --ref release/0.3.0`. The PR's own CI also runs one whenever it touches `version.txt` or the publishing files.
6. Merge the version bump into `main`. That starts the real run (see "The real publish"). To publish from a `release/*` branch instead, dispatch by hand; merging that branch into `main` afterwards then starts a run that stops in `gates`, because the version is already out (see "Recovering").

## Dry run

- **Without approvals.** Actions → Publish → Run workflow, choose the branch, leave `dry-run` ticked. With the `gh` CLI:
  ```sh
  gh workflow run publish.yml --ref main
  ```
  Check that `maven-dry-run` lists the bundle (each artifact's POM, jar, sources, javadoc, the Gradle plugin's marker POM, and for every file its `.asc`, `.md5`, `.sha1`, `.sha256` and `.sha512`), that `build`'s "The runtime sha256 the CLI pins" step prints the staged runtime's sha256 and `check-release.sh` passes `cli-pin` (#182), that its "Release assets" step lists the five release assets and their `SHA256SUMS` (see "Release assets and checksums"), and that `npm-dry-run` shows both packages.
- **With the real key (#110's check).** Also tick `release-key`:
  ```sh
  gh workflow run publish.yml --ref main -f release-key=true
  ```
  Approve `maven-publish`. Its "Sign with the release key" step must print `signing with key 7EC852574A5DA8D5`, and the upload step must say `DRY RUN ... Nothing was uploaded`.
- **Locally**, without TAKX in the loop (the TAKX jars are needed to compile):
  ```sh
  ./gradlew assemble
  (cd sdk && npm ci && npm run build) && (cd cli && npm ci && npm run build)
  scripts/publish-maven.sh stage
  # install-runtime's pin (#182): the CLI is built with the staged runtime jar's sha256
  (cd cli && TAKX_REACTIVE_RUNTIME_SHA256=$(../scripts/publish-release-assets.sh runtime-sha256) npm run build)
  scripts/check-release.sh all cli-pin
  scripts/publish-maven.sh sign --throwaway
  scripts/publish-maven.sh upload --commit "$(git rev-parse HEAD)" --dry-run   # lists build/staging-deploy.bundle.zip
  scripts/publish-npm.sh pack && scripts/publish-npm.sh publish --dry-run      # tarballs in build/npm/
  ```
  `scripts/test/publish.test.sh` runs every publishing guard against fixtures, and the real upload and publish paths against a local fake Central and npm.

## The real publish (#115, #320)

**Automatic:** merge (or push) the commit that changes `version.txt` into `main`. Publish starts on that push and plans a real run; its summary says `REAL PUBLISH`.

**By hand** (from `main` or a `release/*` branch, or when the automatic run didn't start, e.g. a push whose base commit couldn't be read, which plans a dry run with a warning):
```sh
gh workflow run publish.yml --ref main -f dry-run=false
```

Either way, in the run:
1. `plan` → `gates` → `build` run on their own, then `maven-publish` waits. Approve it. It signs with your key, uploads the bundle to the Central Portal (publishing type `AUTOMATIC`), waits until the Portal reports `PUBLISHED`, and then waits until repo1.maven.org serves every POM (up to 60 minutes).
2. `npm-publish` waits. Approve it. It checks every jar is on Central, then publishes the SDK and then the CLI (dist-tag `latest`, or `next` for a pre-release such as `0.2.0-rc.1`).
3. `release` tags `v<version>` at the built commit and creates the GitHub release. It attaches the three jars under the names TAKX needs, the npm tarballs and `SHA256SUMS` (next section).

**If the bump's run was cancelled, failed before `plan`, or never started** (e.g. a push whose base couldn't be read, or a bump pushed by someone else), nothing publishes by itself later: the next push to `main` compares with a base that already has the bump and plans a dry run. Dispatch it by hand (`gh workflow run publish.yml --ref main -f dry-run=false`). Two real runs never publish at once: `maven-publish`, `npm-publish` and `release` share one concurrency group, so a second real run waits there.

**A version bump that landed on `main` by mistake:** reject the pending `maven-publish` deployment (the run's "Review deployments" → **Reject**, or just let it wait and cancel the run). Nothing is uploaded before that approval. Then revert or fix `version.txt` on `main`; a later push that changes `version.txt` again (also the revert) starts another real run, whose approval you reject the same way, or which stops in `gates` if that version is already out. If you approved `maven-publish` but not `npm-publish`, the jars are on Central: see "Recovering from a partial publish".

**To look at the jars in the Portal before they go public**, set `central-release: manual` (dispatch only; the automatic run always uses `automatic`):
```sh
gh workflow run publish.yml --ref main -f dry-run=false -f central-release=manual
```
`maven-publish` then stops once the deployment is `VALIDATED`, and npm doesn't run. Press **Publish** at central.sonatype.com → Publishing → Deployments. Once the jars show on repo1.maven.org, finish with resume-npm (below).

## The Gradle plugin (#262, #268)

The bundle carries the Gradle plugin `dev.atakreactive.takx-reactive` the same way as the bridge and the runtime, signed and checked by the same steps:

| Coordinate | What |
|---|---|
| `dev.atakreactive:takx-gradle-plugin:<v>` | The plugin: POM, jar, sources, javadoc. The same rules as the other jars: POM fields, the CLI's licence (`license.txt`'s `cli=`, MIT), `<scm><tag>` the built commit, no dependencies, no TAKX jar, no TAKX jar list, no nested jar and no JavaFX. |
| `dev.atakreactive.takx-reactive:dev.atakreactive.takx-reactive.gradle.plugin:<v>` | The plugin marker: a POM only, with exactly one dependency, on `dev.atakreactive:takx-gradle-plugin:<v>`. It is how `plugins { id 'dev.atakreactive.takx-reactive' version '<v>' }` finds the plugin in a Maven repository. Its group is under the verified `dev.atakreactive` namespace. |

`scripts/publish-coords.sh` lists what the build publishes (from the `artifactId = '...'` lines and the plugin's `id = '...'` in `*/build.gradle`); `publish-maven.sh stage`, `verify`, `sign`, `wait-central` and `published-commit`, and `check-release.sh`'s `unpublished-maven` and `published-maven`, all cover the plugin and its marker. `check-release.sh gradle-plugin-jar` checks the built plugin's version against `version.txt`. The plugin isn't a GitHub release asset: Gradle resolves it from a Maven repository by its id, never from a file.

From Maven Central, a consumer's `settings.gradle` needs `mavenCentral()` in `pluginManagement { repositories { ... } }`: Gradle looks for plugins only in the Gradle Plugin Portal unless told otherwise.

**The channel is Maven Central (#267, the owner's decision of 2026-12-18).** The plugin and its marker are published under `dev.atakreactive` with the other jars, from 0.2.0 on; there is no Gradle Plugin Portal publish. For the record, the alternative considered was the **Gradle Plugin Portal** (plugins.gradle.org), which Gradle searches by default, so consumers would need no `pluginManagement` repository. Switching to it later (the plugin id would stay the same) would change:
- the build: apply `com.gradle.plugin-publish` in `gradle-plugin/build.gradle` (with `website`, `vcsUrl` and `tags`), and publish with its `publishPlugins` task instead of staging the plugin into the Central bundle (`publish-coords.sh` would then leave it out);
- publishing: a Portal account and its API key and secret (`GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET`), owner-only secrets in the `release` environment like the Central token; the Portal reviews a new plugin id before it goes public;
- the Portal doesn't require a GPG signature, and serves the plugin from its own repository, not repo1.maven.org, so `wait-central` and `published-commit` would no longer cover it.

## Release assets and checksums (#148)

**On Maven Central**, every file of the bundle (POM, jar, sources, javadoc) carries a `.asc` signature and `.md5`, `.sha1`, `.sha256` and `.sha512` checksums (`publish-maven.sh sign` writes them, `verify` checks them, from 0.2.0 on; 0.1.0 and 0.1.1 have no `.sha256` or `.sha512`). Each checksum file is the bare lowercase hex digest. To pin the runtime by sha256:
```
https://repo1.maven.org/maven2/dev/atakreactive/takx-runtime/<v>/takx-runtime-<v>.jar.sha256
```

**On the GitHub release `v<version>`**, `scripts/publish-release-assets.sh collect` gathers:

| Asset | What |
|---|---|
| `plugin.takx-reactive-runtime-<v>.jar` | `dev.atakreactive:takx-runtime:<v>` (release build), the same bytes as on Central, renamed. TAKX resolves an app plugin's `@PluginDependency("plugin.takx-reactive-runtime")` by this file-name prefix, so this is the name to install it under, never `takx-runtime-<v>.jar`. |
| `plugin.takx-reactive-runtime-<v>-dev.jar` | `dev.atakreactive:takx-runtime-dev:<v>` (dev build), renamed. Installed, it replaces the release runtime under the release runtime's name (`plugin.takx-reactive-runtime-<v>.jar`): two runtime jars make every dependent plugin fail. |
| `takx-bridge-<v>.jar` | `dev.atakreactive:takx-bridge:<v>` (same name as on Central; app plugins compile it in). |
| `takx-reactive-sdk-<v>.tgz`, `takx-reactive-cli-<v>.tgz` | The npm tarballs as published. |
| `SHA256SUMS` | `sha256sum` output for all five, by their release names. `sha256sum -c SHA256SUMS` in a folder holding them checks them. |

The sha256 of a jar is the same under both names: the `plugin.takx-reactive-runtime-<v>.jar` line of `SHA256SUMS` equals Central's `takx-runtime-<v>.jar.sha256`. `scripts/publish-release-assets.sh names` prints the mapping (`<artifactId> <Maven file> <release asset>`).

On a fresh run the jars are the staged bytes `maven-publish` uploaded. On `resume-npm` the run rebuilt them (not byte-identical), so `release` downloads them from repo1.maven.org instead and checks each against Central's `.sha1` and `.sha256`. Every dry run shows the asset list and `SHA256SUMS` in `build`'s "Release assets" step (made from the staged jars, never uploaded).

## Recovering from a partial publish

| What happened | What to do |
|---|---|
| A real run failed in `gates` or `build` | Nothing was published. Fix the problem and fire again. |
| The automatic run after merging into `main` failed in `gates` with "already on Central/npm" or "Tag v<version> already exists" | Expected when the version was published from a `release/*` branch before the merge. Nothing to do. |
| `maven-publish` failed before the upload, or Central reported `FAILED` | Nothing went public. Check the Portal (Publishing → Deployments) and drop any deployment left there. Fix the problem and fire again with the same version. |
| Only some of the jars are on Central | The Portal publishes a bundle as a whole, so this shouldn't happen. If it does, it can't be resumed (#101): bump `version.txt` and publish fresh. |
| The jars are on Central and `npm-publish` failed, in a run younger than 30 days | **Re-run failed jobs** on that run. That reuses the same commit and the same tarballs. A package that already went out from those tarballs (e.g. the SDK, before the CLI failed) is recognised by its integrity and skipped. A token you fixed in the environment is picked up. |
| The jars are on Central, npm isn't, and re-running isn't an option (run too old, workflow needed a fix) | Fire `mode: resume-npm`: `gh workflow run publish.yml --ref main -f dry-run=false -f mode=resume-npm`. `plan` reads the commit the jars were built from out of their POMs on Central (`<scm><tag>`) and builds npm **from that commit**, never from the branch's newer HEAD. `gates` checks that every jar is on Central and npm is free (`check-release.sh … published-maven unpublished-npm`). If `version.txt` on the branch has moved on, add `-f version=<the version to finish>`. Only `npm-publish` asks for approval. |
| Only one npm package is out, and re-running isn't possible | resume-npm refuses this, because `unpublished-npm` needs both packages free. Publish the missing package by hand from the same commit (`scripts/publish-npm.sh pack`, then `npm publish build/npm/<tarball> --access public`), then run `release` by hand (below). |
| `release` failed | Re-run it. It is idempotent: an existing release at the same commit counts as done. Or by hand, from a checkout of that commit: `scripts/publish-release-assets.sh collect --mode resume-npm --npm <folder with both tarballs> --out <empty folder>`, then `gh release create v<version> --target <commit> --generate-notes <folder>/*`. |

Never unpublish from npm to "redo" a version: npm never lets that version be used again.
