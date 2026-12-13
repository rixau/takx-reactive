# Releasing takx-reactive

`.github/workflows/publish.yml` publishes one version, in this order:

1. the jars to Maven Central: `dev.atakreactive:takx-bridge`, `takx-runtime`, `takx-runtime-dev`;
2. then `@takx-reactive/sdk` and `@takx-reactive/cli` to npm, only once the jars are on Maven Central;
3. then the `v<version>` tag and a GitHub release at the commit they were built from.

npm waits for Maven because neither registry lets a version be reused. If npm went first and the jars then failed, the published CLI would scaffold plugins against jars that don't exist (rixau/atak-reactive PR #42). Jars on Central without npm can be recovered (see "Recovering from a partial publish").

Why it works this way is in `docs/decisions/104-publish-workflow.md`.

## What can publish

Only one thing publishes: **a `workflow_dispatch` of Publish with `dry-run` unticked, fired by you (`rixau`) from `main` or a `release/*` branch.** A re-run of a real run must also be started by you (`github.triggering_actor`). The jobs that hold a secret (`maven-publish`, `npm-publish`) also run in the `release` environment. Each one waits for your approval, so a real run asks you twice: once before the upload to Central, and once before npm.

Everything else is a dry run, and a dry run can't publish:
- every pull request and push that touches the publishing files;
- any dispatch left on `dry-run`.

A dry run builds, stages, signs (with a throwaway key generated in the job) and checks everything. It stops before the upload and runs `npm publish --dry-run`. Where a real run would stop (a licence in `license.txt` set back to `PENDING`, `"private": true`, a version already on Central or npm, an existing tag), it warns and carries on.

## One-time setup (#110)

The `release` environment already exists (Settings → Environments → `release`):
- **Required reviewer:** `rixau`. Self-review is allowed, since you are also the one who fires the run.
- **Deployment branches:** `main` and `release/*`. Pull-request refs can never use it.

Check that it still looks like that, then add these **environment secrets** to it (not repository secrets):

| Secret | What |
|---|---|
| `SONATYPE_USERNAME`, `SONATYPE_PASSWORD` | A Central Portal **user token** (central.sonatype.com → Account → Generate User Token), not your login, for the verified `dev.atakreactive` namespace. |
| `GPG_SIGNING_KEY` | The ASCII-armoured private key `7EC852574A5DA8D5` (`takx-reactive <ci@atakreactive.dev>`, fingerprint `E9D6293BFC85B91C5A79A4737EC852574A5DA8D5`; takx-reactive's own key, not atak-reactive's `300348D2F9D176C0`, see `docs/decisions/110-signing-key.md`): `gpg --armor --export-secret-keys 7EC852574A5DA8D5`. Its public key must be on keys.openpgp.org or keyserver.ubuntu.com: `gpg --keyserver keyserver.ubuntu.com --send-keys 7EC852574A5DA8D5`. |
| `GPG_PASSPHRASE` | Its passphrase. |
| `NPM_TOKEN` | An npm **granular access token** with publish rights on `@takx-reactive/sdk` and `@takx-reactive/cli` (or the `@takx-reactive` scope). |

Then **delete the repository-level `NPM_TOKEN`**. A repository secret is available to any workflow job that names it, including jobs in a same-repo pull request. An environment secret is only available to jobs that pass the `release` environment's approval.

**npm trusted publishing (optional, instead of `NPM_TOKEN`).** Use this if npm refuses the token because of 2FA. It works only once each package exists on npm, so the first publish still needs the token.
1. On npmjs.com, open each package → Settings → Trusted publishing → GitHub Actions.
2. Fill in owner `rixau`, repository `takx-reactive`, workflow `publish.yml` and **environment `release`**. The environment matters: without it, any run of `publish.yml` could exchange its OIDC token.
3. Remove `NPM_TOKEN`.

`npm-publish` already has `id-token: write` and npm 11.6. It also publishes with `--provenance` either way.

## Before a release

1. Every component in `license.txt` must have a real licence. Today: `java=GPL-3.0-only` (the jars, text in `LICENSE`), `sdk=MIT` and `cli=MIT` (texts in `sdk/LICENSE`, `cli/LICENSE`); see `docs/decisions/109-licenses.md`. `scripts/check-license.sh` must pass (CI runs it strictly). To change one: `scripts/set-license.sh <component> <SPDX id>`, then put that licence's text in its file. If any component says `PENDING`, a real run fails at the `gates` job and nothing is built.
2. `version.txt`, both `package.json` and both lockfiles must agree; `scripts/check-release.sh` checks this, and CI runs it.
3. Merge to the branch you will publish from (normally `main`).

## Dry run

- **Without approvals.** Actions → Publish → Run workflow, choose the branch, leave `dry-run` ticked. With the `gh` CLI:
  ```sh
  gh workflow run publish.yml --ref main
  ```
  Check that `maven-dry-run` lists the bundle (each artifact's POM, jar, sources, javadoc, and for every file its `.asc`, `.md5` and `.sha1`), and that `npm-dry-run` shows both packages.
- **With the real key (#110's check).** Also tick `release-key`:
  ```sh
  gh workflow run publish.yml --ref main -f release-key=true
  ```
  Approve `maven-publish`. Its "Sign with the release key" step must print `signing with key 7EC852574A5DA8D5`, and the upload step must say `DRY RUN ... Nothing was uploaded`.
- **Locally**, without TAKX in the loop (the TAKX jars are needed to compile):
  ```sh
  ./gradlew assemble
  (cd sdk && npm ci && npm run build) && (cd cli && npm ci && npm run build)
  scripts/check-release.sh all
  scripts/publish-maven.sh stage && scripts/publish-maven.sh sign --throwaway
  scripts/publish-maven.sh upload --commit "$(git rev-parse HEAD)" --dry-run   # lists build/staging-deploy.bundle.zip
  scripts/publish-npm.sh pack && scripts/publish-npm.sh publish --dry-run      # tarballs in build/npm/
  ```
  `scripts/test/publish.test.sh` runs every publishing guard against fixtures, and the real upload and publish paths against a local fake Central and npm.

## The real publish (#115)

```sh
gh workflow run publish.yml --ref main -f dry-run=false
```

Then, in the run:
1. `plan` → `gates` → `build` run on their own, then `maven-publish` waits. Approve it. It signs with your key, uploads the bundle to the Central Portal (publishing type `AUTOMATIC`), waits until the Portal reports `PUBLISHED`, and then waits until repo1.maven.org serves every POM (up to 60 minutes).
2. `npm-publish` waits. Approve it. It checks every jar is on Central, then publishes the SDK and then the CLI (dist-tag `latest`, or `next` for a pre-release such as `0.2.0-rc.1`).
3. `release` tags `v<version>` at the built commit and creates the GitHub release. It attaches the npm tarballs, the three jars and `SHA256SUMS`.

**To look at the jars in the Portal before they go public**, set `central-release: manual`:
```sh
gh workflow run publish.yml --ref main -f dry-run=false -f central-release=manual
```
`maven-publish` then stops once the deployment is `VALIDATED`, and npm doesn't run. Press **Publish** at central.sonatype.com → Publishing → Deployments. Once the jars show on repo1.maven.org, finish with resume-npm (below).

## Recovering from a partial publish

| What happened | What to do |
|---|---|
| A real run failed in `gates` or `build` | Nothing was published. Fix the problem and fire again. |
| `maven-publish` failed before the upload, or Central reported `FAILED` | Nothing went public. Check the Portal (Publishing → Deployments) and drop any deployment left there. Fix the problem and fire again with the same version. |
| Only some of the jars are on Central | The Portal publishes a bundle as a whole, so this shouldn't happen. If it does, it can't be resumed (`docs/decisions/101-release-check.md`): bump `version.txt` and publish fresh. |
| The jars are on Central and `npm-publish` failed, in a run younger than 30 days | **Re-run failed jobs** on that run. That reuses the same commit and the same tarballs. A package that already went out from those tarballs (e.g. the SDK, before the CLI failed) is recognised by its integrity and skipped. A token you fixed in the environment is picked up. |
| The jars are on Central, npm isn't, and re-running isn't an option (run too old, workflow needed a fix) | Fire `mode: resume-npm`: `gh workflow run publish.yml --ref main -f dry-run=false -f mode=resume-npm`. `plan` reads the commit the jars were built from out of their POMs on Central (`<scm><tag>`) and builds npm **from that commit**, never from the branch's newer HEAD. `gates` checks that every jar is on Central and npm is free (`check-release.sh … published-maven unpublished-npm`). If `version.txt` on the branch has moved on, add `-f version=<the version to finish>`. Only `npm-publish` asks for approval. |
| Only one npm package is out, and re-running isn't possible | resume-npm refuses this, because `unpublished-npm` needs both packages free. Publish the missing package by hand from the same commit (`scripts/publish-npm.sh pack`, then `npm publish build/npm/<tarball> --access public`), then run `release` by hand (below). |
| `release` failed | Re-run it. It is idempotent: an existing release at the same commit counts as done. Or by hand: `gh release create v<version> --target <commit> --generate-notes`. |

Never unpublish from npm to "redo" a version: npm never lets that version be used again.
