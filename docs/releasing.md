# Releasing takx-reactive

`.github/workflows/publish.yml` publishes one version, in this order:

1. the jars to Maven Central: `dev.atakreactive:takx-bridge`, `takx-runtime`, `takx-runtime-dev`, the Gradle plugin `dev.atakreactive:takx-gradle-plugin` with its plugin marker (see "The Gradle plugin"), and the JavaFX host `dev.atakreactive:takx-javafx` at its own version when Central doesn't have that version yet (see "The JavaFX host");
2. then `@takx-reactive/sdk` and `@takx-reactive/cli` to npm, only once the jars are on Maven Central;
3. then the `v<version>` tag and a GitHub release at the commit they were built from.

npm waits for Maven because neither registry lets a version be reused. If npm went first and the jars then failed, the published CLI would scaffold plugins against jars that don't exist (rixau/atak-reactive PR #42). Jars on Central without npm can be recovered (see "Recovering from a partial publish").

Why it works this way is in #104.

## What can publish

Two things start a real run, and only when you (`rixau`) do them:
- **A push to `main` that changes `version.txt`** (#320), as in atak-reactive. Normally that is merging the PR (or the `release/*` branch) that bumps the version. "Changes" means `version.txt` differs from the push's base (`github.event.before`, which for a merge is `main`'s previous head), so a bump followed by other commits in the same push still counts, and a merge whose `version.txt` matches `main`'s is a dry run. The pusher must be you: whoever merges the PR, or pushes, is the run's `github.actor`. Anyone else's push is a dry run.
- **A `workflow_dispatch` of Publish with `dry-run` unticked**, fired by you from `main` or a `release/*` branch.

A re-run of a real run must also be started by you (`github.triggering_actor`), or it is refused.

**A real run publishes without stopping.** The jobs that hold a secret (`maven-publish`, `npm-publish`) run in the `release` environment, which has no required reviewer: once `plan` decides a run is real, it goes on to Central, npm and the GitHub release without asking you. What stops a run that shouldn't publish is:
- `scripts/publish-plan.sh` (`plan`, and `check` again in every later job): only you, as `github.actor` and `github.triggering_actor`; only from `main` or a `release/*` branch; a push only when it changes `version.txt`. Anything else is a dry run, or refused.
- `gates`, before anything is built: every licence real (not `PENDING`), no `v<version>` tag yet, the version not yet on Central or npm, README's status line saying the version is released (`readme-released`), and, on a real fresh run, the Test workflow green on the commit being published (below).

So check a release with a dry run first (see "Before a release"): nothing after `gates` waits for you.

Everything else is a dry run, and a dry run can't publish:
- every pull request (forks included) and every other push that touches the publishing files, including pushes to `release/*` that change `version.txt`;
- any dispatch left on `dry-run`.

A real run of a version that is already on Maven Central or npm, or whose `v<version>` tag exists, stops in the `gates` job before anything is built (`check-release.sh unpublished`, the tag check). So does one with a `PENDING` licence, or with README's status line still "in development". That is a failed run, and nothing was published.

**A real run waits for Test.** A push to `main` starts Test and Publish together, and no reviewer waits for Test any more, so a real fresh run's `gates` waits for the Test workflow's newest run on the commit it publishes (`scripts/ci-wait.sh --run`, up to 60 minutes) and stops unless it is green. It also stops when no Test run for that commit appears within 5 minutes. If Test failed on a flake, re-run Test, then **Re-run failed jobs** on the Publish run. A `resume-npm` run doesn't wait: its jars are already on Central.

A dry run builds, stages, signs (with a throwaway key generated in the job) and checks everything. It stops before the upload and runs `npm publish --dry-run`. Where a real run would stop (a licence in `license.txt` set back to `PENDING`, `"private": true`, a version already on Central or npm, an existing tag), it warns and carries on.

## One-time setup (#110)

The `release` environment already exists (Settings → Environments → `release`):
- **Required reviewers:** none. Publishing is automatic; the checks in "What can publish" stop a bad run.
- **Deployment branches:** `main` and `release/*`. Pull-request refs and other branches can never use it.

With no reviewer, the environment's secrets reach any workflow run on `main` or a `release/*` branch, whatever its files say. Today you are the only collaborator, so only you can push those branches. Before you give anyone else write access, protect them (a ruleset that lets only you create, update or push `main` and `release/*`), or add a required reviewer back: `publish-plan.sh` can't stop someone who can change it on a branch the environment admits.

Check that it still looks like that, then add these **environment secrets** to it (not repository secrets):

| Secret | What |
|---|---|
| `SONATYPE_USERNAME`, `SONATYPE_PASSWORD` | A Central Portal **user token** (central.sonatype.com → Account → Generate User Token), not your login, for the verified `dev.atakreactive` namespace. |
| `GPG_SIGNING_KEY` | The ASCII-armoured private key `7EC852574A5DA8D5` (`takx-reactive <ci@atakreactive.dev>`, fingerprint `E9D6293BFC85B91C5A79A4737EC852574A5DA8D5`; takx-reactive's own key, not atak-reactive's `300348D2F9D176C0`, see #110): `gpg --armor --export-secret-keys 7EC852574A5DA8D5`. Its public key must be on keys.openpgp.org or keyserver.ubuntu.com: `gpg --keyserver keyserver.ubuntu.com --send-keys 7EC852574A5DA8D5`. |
| `GPG_PASSPHRASE` | Its passphrase. |
| `NPM_TOKEN` | An npm **granular access token** with publish rights on `@takx-reactive/sdk` and `@takx-reactive/cli` (or the `@takx-reactive` scope). |

Then **delete the repository-level `NPM_TOKEN`**. A repository secret is available to any workflow job that names it, including jobs in a same-repo pull request. An environment secret is only available to jobs in the `release` environment, which only `main` and `release/*` can use.

**npm trusted publishing (optional, instead of `NPM_TOKEN`).** Use this if npm refuses the token because of 2FA. It works only once each package exists on npm, so the first publish still needs the token.
1. On npmjs.com, open each package → Settings → Trusted publishing → GitHub Actions.
2. Fill in owner `rixau`, repository `takx-reactive`, workflow `publish.yml` and **environment `release`**. The environment matters: without it, any run of `publish.yml` could exchange its OIDC token.
3. Remove `NPM_TOKEN`.

`npm-publish` already has `id-token: write` and npm 11.6. It also publishes with `--provenance` either way.

## Before a release

1. Every component in `license.txt` must have a real licence. Today: `java=GPL-3.0-only` (the bridge, runtime and JavaFX host jars, text in `LICENSE`), `sdk=MIT` and `cli=MIT` (texts in `sdk/LICENSE`, `cli/LICENSE`; `cli=` also covers the Gradle plugin); see #109. `scripts/check-license.sh` must pass (CI runs it strictly). To change one: `scripts/set-license.sh <component> <SPDX id>`, then put that licence's text in its file. If any component says `PENDING`, a real run fails at the `gates` job and nothing is built.
2. `version.txt`, both `package.json` and both lockfiles must agree; `scripts/check-release.sh` checks this, and CI runs it.
3. **README.md's status line** says the version is released: `> **Status: <version>, released.**` in place of
   `> **Status: <version> in development; <previous> is the latest release.**`, with its bullets saying what is now on
   npm, Maven Central (the JavaFX host with its version, if this release carries a new one) and the GitHub release
   (#183). `scripts/check-release.sh` checks the line names `version.txt` on every run
   (`readme-status`), and a publish run's registry checks fail while it still says "in development" (`readme-released`,
   so `gates` stops a real run and warns on a dry run).
4. **The Gradle plugin goes to Maven Central** (#267, decided 2026-12-18). `publish.yml` stages the plugin and its
   marker into the Central bundle (see "The Gradle plugin"); there is no Gradle Plugin Portal step. Nothing to do
   unless that changes.
5. **The JavaFX host's version.** If the host jar's bytes changed since its version went to Central, bump
   `javafx-host/version.txt`; if they didn't, leave it. See "When the JavaFX host needs a version bump".
6. Do a dry run first (next section) on the branch you'll merge, e.g. `gh workflow run publish.yml --ref release/0.3.0`, and check it before you merge: the real run won't stop for you to look. The PR's own CI also runs one whenever it touches `version.txt` or the publishing files.
7. Merge the version bump into `main`. That starts the real run, which publishes without asking (see "The real publish"). To publish from a `release/*` branch instead, dispatch by hand; merging that branch into `main` afterwards then starts a run that stops in `gates`, because the version is already out (see "Recovering").

## Dry run

- **With a throwaway key.** Actions → Publish → Run workflow, choose the branch, leave `dry-run` ticked. With the `gh` CLI:
  ```sh
  gh workflow run publish.yml --ref main
  ```
  Check that `maven-dry-run` lists the bundle (each artifact's POM, jar, sources, javadoc, the Gradle plugin's marker POM, the JavaFX host at `javafx-host/version.txt` unless Central already holds that version byte-identical, and for every file its `.asc`, `.md5`, `.sha1`, `.sha256` and `.sha512`), that `build`'s "The JavaFX host against Maven Central" step says whether the bundle carries the host or skips it (see "The JavaFX host"), that its "The JavaFX host sha256 the CLI pins" step prints the host's sha256 and `check-release.sh` passes `cli-pin` (#182, #307, #311), that its "Release assets" step lists the three release assets and their `SHA256SUMS` (see "Release assets and checksums"), and that `npm-dry-run` shows both packages.
- **With the real key (#110's check).** Also tick `release-key`:
  ```sh
  gh workflow run publish.yml --ref main -f release-key=true
  ```
  `maven-publish` runs without waiting. Its "Sign with the release key" step must print `signing with key 7EC852574A5DA8D5`, and the upload step must say `DRY RUN ... Nothing was uploaded`. Since no reviewer guards the key any more, `publish-plan.sh` refuses `release-key` unless you started the run (`github.actor` and `github.triggering_actor`) from `main` or a `release/*` branch.
- **Locally**, without TAKX in the loop (the TAKX jars are needed to compile):
  ```sh
  ./gradlew assemble
  (cd sdk && npm ci && npm run build) && (cd cli && npm ci && npm run build)
  scripts/publish-maven.sh stage                       # the JavaFX host too, at javafx-host/version.txt
  scripts/publish-maven.sh own-versions --dry-run      # the host: carried, or skipped when Central holds it byte-identical
  # install-runtime's pin (#182, #307): the CLI is built with the staged host jar's sha256 (#311)
  (cd cli && TAKX_REACTIVE_JAVAFX_HOST_SHA256=$(../scripts/publish-release-assets.sh host-sha256 2>/dev/null) npm run build)
  scripts/check-release.sh all cli-pin                 # compares with the staged host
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

Either way, the run goes from start to finish without stopping for you:
1. `plan` → `gates` → `build`. `gates` stops the run on a licence, tag, version or README problem, and (fresh runs) waits for Test to pass on the commit (see "What can publish").
2. `maven-publish` signs with your key, uploads the bundle to the Central Portal (publishing type `AUTOMATIC`), waits until the Portal reports `PUBLISHED`, and then waits until repo1.maven.org serves every POM (up to 60 minutes).
3. `npm-publish` checks every jar is on Central, then publishes the SDK and then the CLI (dist-tag `latest`, or `next` for a pre-release such as `0.2.0-rc.1`).
4. `release` tags `v<version>` at the built commit and creates the GitHub release. It attaches the JavaFX host under the name TAKX needs, the npm tarballs and `SHA256SUMS` (see "Release assets and checksums").

**If the bump's run was cancelled, failed before `plan`, or never started** (e.g. a push whose base couldn't be read, or a bump pushed by someone else), nothing publishes by itself later: the next push to `main` compares with a base that already has the bump and plans a dry run. Dispatch it by hand (`gh workflow run publish.yml --ref main -f dry-run=false`). Two real runs never publish at once: `maven-publish`, `npm-publish` and `release` share one concurrency group, so a second real run waits there.

**A version bump that landed on `main` by mistake:** there is no approval to reject, so **cancel the Publish run at once** (`gh run cancel <id>`, or the run's **Cancel workflow**). Until `maven-publish` starts its upload, nothing is public; `gates` waiting for Test gives you that long at least. Then revert or fix `version.txt` on `main`; a later push that changes `version.txt` again (also the revert) starts another real run, which publishes the version it finds unless `gates` stops it (e.g. that version is already out), so cancel that one too if you don't want it. If the run got past `maven-publish`, the jars are on Central: see "Recovering from a partial publish". To look at the jars before they go public, use `central-release: manual` (below) instead of relying on a stop.

**To look at the jars in the Portal before they go public**, set `central-release: manual` (dispatch only; the automatic run always uses `automatic`):
```sh
gh workflow run publish.yml --ref main -f dry-run=false -f central-release=manual
```
`maven-publish` then stops once the deployment is `VALIDATED`, and npm doesn't run. Press **Publish** at central.sonatype.com → Publishing → Deployments. Once the jars show on repo1.maven.org, finish with resume-npm (below).

## The JavaFX host (#298, #311)

Since 0.3 the one jar a TAKX user installs is the JavaFX host, `dev.atakreactive:takx-javafx`, installed as `plugin.takx-reactive-javafx-<hv>.jar`. It has its own version line, `javafx-host/version.txt` (1.0.0 first), not `version.txt`: it changes when OpenJFX or the host API does, and every takx-reactive plugin on a machine shares the one installed. The runtime and the bridge are libraries each plugin bundles; they go to Central at `version.txt` as before, but are no longer GitHub release assets.

`scripts/publish-coords.sh` lists the host as kind `own-jar` at `javafx-host/version.txt`, and the pipeline treats it like this:

| Host version on Central | What a run does |
|---|---|
| Not there yet | The bundle carries it with the other jars (POM, jar, sources, javadoc, signed). |
| There, and Central's `.sha1` (and `.sha256`) equal this build's jar | Skipped: the upload leaves it out of the bundle. The host build is reproducible (#301), so an unchanged host gives the same bytes; this is the normal case for a takx-reactive release that doesn't touch the host. |
| There with other bytes | The run stops, dry runs included (`publish-maven.sh own-versions` in `build`, and again in `upload`): Central never replaces a version, so bump `javafx-host/version.txt`. A PR that changes the host without a bump goes red in its publish dry run. Only a Central that doesn't answer clearly (a 5xx, a timeout) is a warning in a dry run. |

The host's bytes include its manifest's source hash (`takxHostSources` in `javafx-host/build.gradle`), so a change to what it covers after a host version is published needs a host version bump; the publish dry run fails until it has one. Since #356 the hash covers `javafx-host/` (its sources, `api/`, `build.gradle`, `version.txt`, `openjfx.properties`) and the root `LICENSE`, so unrelated root changes don't affect the host, while an OpenJFX bump (`javafx-host/openjfx.properties`) does.

The example kit (`build-example.sh`) and the Arsenal C2 host upload apply the same rule with `scripts/check-host-on-central.sh`: a host labelled with a version Central holds with other bytes never goes out. The Arsenal C2 host upload (once `vars.AC2_PUBLISH_HOST` is `true`) goes further, with `--require-on-central` (#360): only a host version Central already holds, byte-identical, is uploaded. Before then "not on Central" would let any bytes into Arsenal C2 under a version Central may later publish with others. A preview (`alpha`, `rc`) of a host Central doesn't have yet, such as a PR that bumps `javafx-host/version.txt`, becomes an Arsenal C2 dry run for the host and the example; a `release`-channel run stops. So publish the host to Central (`publish.yml`) before an example release that needs it.

The CLI's `install-runtime` pins the host's sha256 (#307). `build` takes it from `scripts/publish-release-assets.sh host-sha256`: on a fresh run the staged jar (the bytes the upload carries, or that Central already holds), on `resume-npm` Central's own jar, downloaded and checked; never a jar a build left in `javafx-host/build/libs`. `check-release.sh cli-pin` compares the built CLI with that same value (`CLI_PIN_EXPECTED`). `published-maven` (before npm) requires the host at its version on Central too, so npm never ships a CLI pinning a host Central doesn't serve. `published-commit` (resume-npm) ignores the host, which an earlier release may have published from an earlier commit.

## The Gradle plugin (#262, #268)

The bundle carries the Gradle plugin `dev.atakreactive.takx-reactive` the same way as the bridge and the runtime, signed and checked by the same steps:

| Coordinate | What |
|---|---|
| `dev.atakreactive:takx-gradle-plugin:<v>` | The plugin: POM, jar, sources, javadoc. The same rules as the other jars: POM fields, the CLI's licence (`license.txt`'s `cli=`, MIT), `<scm><tag>` the built commit, no dependencies, no TAKX jar, no TAKX jar list, no nested jar and no JavaFX. |
| `dev.atakreactive.takx-reactive:dev.atakreactive.takx-reactive.gradle.plugin:<v>` | The plugin marker: a POM only, with exactly one dependency, on `dev.atakreactive:takx-gradle-plugin:<v>`. It is how `plugins { id 'dev.atakreactive.takx-reactive' version '<v>' }` finds the plugin in a Maven repository. Its group is under the verified `dev.atakreactive` namespace. |

`scripts/publish-coords.sh` lists what the build publishes (from the `artifactId = '...'` lines and the plugin's `id = '...'` in `*/build.gradle`); `publish-maven.sh stage`, `verify`, `sign`, `wait-central` and `published-commit`, and `check-release.sh`'s `unpublished-maven` and `published-maven`, all cover the plugin and its marker. `check-release.sh gradle-plugin-jar` checks the built plugin's version against `version.txt`. The plugin isn't a GitHub release asset: Gradle resolves it from a Maven repository by its id, never from a file.

From Maven Central, a consumer's `settings.gradle` needs `mavenCentral()` in `pluginManagement { repositories { ... } }`: Gradle looks for plugins only in the Gradle Plugin Portal unless told otherwise.

**The channel is Maven Central (#267, the owner's decision of 2026-12-18).** The plugin and its marker are published under `dev.atakreactive` with the other jars, from 0.3.0 on (the first release that carries them; 0.2.0 was skipped, #273); there is no Gradle Plugin Portal publish. For the record, the alternative considered was the **Gradle Plugin Portal** (plugins.gradle.org), which Gradle searches by default, so consumers would need no `pluginManagement` repository. Switching to it later (the plugin id would stay the same) would change:
- the build: apply `com.gradle.plugin-publish` in `gradle-plugin/build.gradle` (with `website`, `vcsUrl` and `tags`), and publish with its `publishPlugins` task instead of staging the plugin into the Central bundle (`publish-coords.sh` would then leave it out);
- publishing: a Portal account and its API key and secret (`GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET`), owner-only secrets in the `release` environment like the Central token; the Portal reviews a new plugin id before it goes public;
- the Portal doesn't require a GPG signature, and serves the plugin from its own repository, not repo1.maven.org, so `wait-central` and `published-commit` would no longer cover it.

## Release assets and checksums (#148)

**On Maven Central**, every file of the bundle (POM, jar, sources, javadoc) carries a `.asc` signature and `.md5`, `.sha1`, `.sha256` and `.sha512` checksums (`publish-maven.sh sign` writes them, `verify` checks them, from 0.3.0 on; 0.1.0 and 0.1.1 have no `.sha256` or `.sha512`). Each checksum file is the bare lowercase hex digest. To pin the JavaFX host by sha256:
```
https://repo1.maven.org/maven2/dev/atakreactive/takx-javafx/<hv>/takx-javafx-<hv>.jar.sha256
```

**On the GitHub release `v<version>`**, `scripts/publish-release-assets.sh collect` gathers:

| Asset | What |
|---|---|
| `plugin.takx-reactive-javafx-<hv>.jar` | `dev.atakreactive:takx-javafx:<hv>` (`hv` from `javafx-host/version.txt`), the same bytes as on Central, renamed. TAKX resolves a plugin's `@PluginDependency("plugin.takx-reactive-javafx")` by this file-name prefix, so this is the name to install it under, never `takx-javafx-<hv>.jar`. Every release carries the host its plugins run on, also when this release skipped uploading it (Central already had it). |
| `takx-reactive-sdk-<v>.tgz`, `takx-reactive-cli-<v>.tgz` | The npm tarballs as published. |
| `SHA256SUMS` | `sha256sum` output for all three, by their release names. `sha256sum -c SHA256SUMS` in a folder holding them checks them. |

From 0.3 on the runtime (`plugin.takx-reactive-runtime-<v>.jar` and its `-dev` jar) and the bridge (`takx-bridge-<v>.jar`) are no longer assets: each plugin bundles them, relocated, through the Gradle plugin, which resolves them from Central (#298, #311). The 0.1.1 release keeps its runtime jar (under its Maven name); 0.1.0 has none.

The host's sha256 is the same under both names: the `plugin.takx-reactive-javafx-<hv>.jar` line of `SHA256SUMS` equals Central's `takx-javafx-<hv>.jar.sha256` and the CLI's pin. `scripts/publish-release-assets.sh names` prints the mapping (`<artifactId> <Maven file> <release asset>`); a jar the build publishes that is neither an asset nor a known library there fails it.

On a fresh run the host is the staged bytes, which Central serves (uploaded by `maven-publish`, or already there byte-identical). On `resume-npm` `release` downloads it from repo1.maven.org instead and checks it against Central's `.sha1` and `.sha256`. Every dry run shows the asset list and `SHA256SUMS` in `build`'s "Release assets" step (made from the staged jar, never uploaded).

## Recovering from a partial publish

| What happened | What to do |
|---|---|
| A real run failed in `gates` or `build` | Nothing was published. Fix the problem and fire again. |
| The automatic run after merging into `main` failed in `gates` with "already on Central/npm" or "Tag v<version> already exists" | Expected when the version was published from a `release/*` branch before the merge. Nothing to do. |
| `maven-publish` failed before the upload, or Central reported `FAILED` | Nothing went public. Check the Portal (Publishing → Deployments) and drop any deployment left there. Fix the problem and fire again with the same version. |
| Only some of the jars are on Central | The Portal publishes a bundle as a whole, so this shouldn't happen. If it does, it can't be resumed (#101): bump `version.txt` and publish fresh. |
| The jars are on Central and `npm-publish` failed, in a run younger than 30 days | **Re-run failed jobs** on that run. That reuses the same commit and the same tarballs. A package that already went out from those tarballs (e.g. the SDK, before the CLI failed) is recognised by its integrity and skipped. A token you fixed in the environment is picked up. |
| The jars are on Central, npm isn't, and re-running isn't an option (run too old, workflow needed a fix) | Fire `mode: resume-npm`: `gh workflow run publish.yml --ref main -f dry-run=false -f mode=resume-npm`. `plan` reads the commit the jars were built from out of their POMs on Central (`<scm><tag>`) and builds npm **from that commit**, never from the branch's newer HEAD. `gates` checks that every jar is on Central and npm is free (`check-release.sh … published-maven unpublished-npm`). If `version.txt` on the branch has moved on, add `-f version=<the version to finish>`. It publishes npm without stopping. |
| Only one npm package is out, and re-running isn't possible | resume-npm refuses this, because `unpublished-npm` needs both packages free. Publish the missing package by hand from the same commit (`scripts/publish-npm.sh pack`, then `npm publish build/npm/<tarball> --access public`), then run `release` by hand (below). |
| `release` failed | Re-run it. It is idempotent: an existing release at the same commit counts as done. Or by hand, from a checkout of that commit: `scripts/publish-release-assets.sh collect --mode resume-npm --npm <folder with both tarballs> --out <empty folder>`, then `gh release create v<version> --target <commit> --generate-notes <folder>/*`. |

Never unpublish from npm to "redo" a version: npm never lets that version be used again.

## When the JavaFX host needs a version bump (#356)

The JavaFX host (`dev.atakreactive:takx-javafx`, installed as `plugin.takx-reactive-javafx-<hv>.jar`) has its own version, `javafx-host/version.txt`, and a release carries it only when Central doesn't hold that version with the same bytes yet (#311). Central never replaces a version, so: **bump `javafx-host/version.txt` when the host jar's bytes change, and only then.** A takx-reactive release that doesn't touch the host leaves it alone, and the host rebuilds byte-identical.

What goes into the host jar's bytes (also listed in `javafx-host/build.gradle`, "What goes into the host jar"):

| In the jar | Comes from |
|---|---|
| `dev/atakreactive/takx/javafx/*.class` | `javafx-host/src/main`, plus `HostBuildInfo` generated from `javafx-host/version.txt` and the OpenJFX version |
| `lib/javafx-*-linux.jar`, `lib/javafx-*-win-overlay.jar` | OpenJFX from Maven Central at `javafx-host/openjfx.properties` (version and modules), the overlays made by `javafx-host/build.gradle` |
| `META-INF/THIRD-PARTY-NOTICES`, `META-INF/legal/openjfx/` | `javafx-host/src/legal` |
| `META-INF/LICENSE` | the root `LICENSE`, the Java side's licence text (`license.txt`'s `java=` line) |
| `META-INF/MANIFEST.MF` | the host version, the OpenJFX version, the API level (`javafx-host/api/host-api.txt`), and `TAKX-Reactive-Source-Hash` over `TAKX-Reactive-Sources`: `javafx-host/src/main`, `src/legal`, `api`, `build.gradle`, `version.txt`, `openjfx.properties` and the root `LICENSE` |
| entry times, order and Unix modes | fixed (1980-02-01, sorted, `644`/`755`), whatever the checkout's file times or umask |

Not in it: `version.txt` (takx-reactive's version), the root `build.gradle`'s text, `license.txt`'s other lines, other projects, and the commit. (The POM's `<scm><tag>` names the commit, but the release compares the jar, and a skipped host's POM isn't uploaded.) The OpenJFX version moved from the root `build.gradle` to `javafx-host/openjfx.properties` for this reason: it is the host's.

**A bump is needed after:**
- any change to `javafx-host/src/main`, `src/legal`, `api`, `build.gradle` (even a comment: the source hash covers it) or `openjfx.properties`;
- a change to the root `LICENSE`, or to `license.txt`'s `java=` line;
- a change of build environment that changes the compiled classes or the jar: the JDK the release builds with (`javafx-host/jdk-version.txt`, below), the Gradle version (`gradle/wrapper`), or the root `build.gradle`'s settings every project shares (the `javac` options, the `META-INF/LICENSE` rule). These don't change the source hash, so the release finds them by comparing bytes with Central (#311): the publish dry run and a real run both stop on other bytes and ask for the bump.

**No bump** for a takx-reactive version change, edits to the root `build.gradle` that don't reach the host's build, `javafx-host/src/test`, docs, or any other project.

CI checks this rule in the `javafx-host` job with `scripts/check-host-bytes.sh`: it builds the host's jar, sources and javadoc jars in copies of the checkout, once as is and once with `version.txt` bumped and unrelated edits to the root `build.gradle`, `license.txt` and `README.md` (and another umask), and fails unless all three have the same sha256. A third copy with a host change must give other bytes, so the check can tell them apart. Run it locally the same way (no TAKX, no display; it needs the TAKX compile jars like any build).

### The JDK pin (#360)

The host jar's bytes depend on the JDK that compiles and zips it (17 and 21 give different jars, and so can two patches of 17). So every CI job builds on one exact Eclipse Temurin build, pinned in `javafx-host/jdk-version.txt`: each `actions/setup-java` step in `test.yml`, `publish.yml` and `publish-example.yml` reads it with `java-version-file`, never `java-version: '17'` (whatever patch the runner image has). The file has two lines for the same build:
1. the version setup-java matches exactly, Adoptium's semver for the build (`version_data.semver` in `https://api.adoptium.net/v3/info/release_versions?release_type=ga&version=[17,18)`), e.g. `17.0.21+100000002`. setup-java reads only this line.
2. the `java.runtime.version` that build reports, e.g. `17.0.21.1+2`, which `check-jdk-pin.sh` compares.

The two can't be derived from each other (`17.0.20.1+1` is `17.0.20+101`), so both are written down. setup-java downloads the build from Adoptium when the runner's tool cache doesn't hold exactly it. `scripts/check-jdk-pin.sh` fails a job whose JDK isn't that build from Temurin; `publish.yml`'s `build`, `publish-example.yml`'s `build` and `test.yml`'s `javafx-host` and `runtime-compile` run it before they build. `scripts/test/check-jdk-pin.test.sh` (in `test.yml`) checks that every workflow's `setup-java` uses the file.

**Bumping the pin is a deliberate step, never a side effect of a runner update.** A new patch may change `javac`'s or the zip's output, and then the host Central holds no longer rebuilds byte-identical. Change both lines together. To tell whether the host needs a bump, look at the PR that changes `javafx-host/jdk-version.txt`:
1. The publish dry run starts (its paths include `javafx-host/**`) and compares the new build's host with Central's (`publish-maven.sh own-versions` in `build`). "Skipped ... byte-identical" means the new JDK gives the same bytes: no host bump. "Already on Maven Central with other bytes" means the bytes changed: bump `javafx-host/version.txt` in the same PR (the dry run goes green with the bump), or keep the old pin.
2. Before that host version is on Central, the dry run says "not on Central yet": nothing is published under it, so no bump is needed. To see whether the bytes changed anyway, compare the `javafx-host` job's sha256 lines (`The host jar is reproducible`) with a run on the old pin.

`check-host-bytes.sh` can't see a JDK change (all its copies build on one JDK), which is why the pin exists. Locally, build on that Temurin patch to reproduce CI's host bytes; `scripts/check-jdk-pin.sh` says whether `JAVA_HOME` (or `java` on `PATH`) is it.
