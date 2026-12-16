# The example jar is published to Arsenal C2 from CI; the runtime upload is wired but off until AC2 hosts library jars (#402)

**Decision:**
- **`publish-example.yml` publishes the example plugin jar to Arsenal C2 (AC2)**, with atak-reactive's channels and
  release names, from a new `ac2` job that runs `scripts/publish-example-ac2.sh` on the jars the `build` job already
  checked:

  | Run | AC2 channel | Release name |
  |---|---|---|
  | Same-repo PR | `alpha` | `<example version>-alpha.<commit time>.pr.<N>` |
  | PR that bumps `example/version.txt` | `rc` | `<version>-rc.<commit time>.pr.<N>` |
  | Push to `main` that bumps `example/version.txt` | `release` | `<version>` |
  | Owner's `workflow_dispatch` on `main`, dry-run off | `release` | `<version>` (the same bytes already there: a notice; other bytes: fails, bump the version) |
  | `workflow_dispatch` dry run | `release`, as a dry run (`dryRun=1`) | `<version>` |

  `<commit time>` is the built commit's `git log -1 --format=%ct`, so later pushes sort higher across PRs as well as
  within one, and every push of one commit gets the same name.
- **The AC2 plugin is `dev.atakreactive.takx.example`** (the `@AppPlugin` family, which is a valid AC2 plugin name),
  in namespace `vars.ARSENAL_ORG`, default `user_rixau` as in atak-reactive. A TAKX jar's first push must name its
  plugin (AC2 #385); the script sends `plugin=` on every push, which AC2 accepts once the family is linked to it.
- **A real AC2 push needs what a GitHub pre-release needs:** `license.txt`'s `java=` set, on the PR's base too, so a PR
  can't turn publishing on for itself (`105-*`, `109-licenses.md`), and the strict `license-gate` job passing first.
  Otherwise the run is an AC2 dry run. A dry run needs a token too: AC2 has no anonymous dry run.
- **The token:** `ARSENAL_TOKEN` is an **environment secret of `arsenal-c2`**, and `ac2` is the only job that enters
  that environment. The `build` job, which runs the PR's Gradle and npm, never sees it. Fork PRs never reach `ac2`
  (`plan` doesn't run for them), and `pull_request` (never `pull_request_target`) gives a fork's run no secrets anyway.
  The environment has no required reviewer and no branch policy, so same-repo PRs reach it. This PR's author created
  it through the API, empty, as `104-*` did for `release`; the owner adds the secret. While `ARSENAL_TOKEN` is unset the
  job **skips with a notice**, and the sticky PR comment says so.
- **Least privilege and inputs:** `ac2` has `contents: read` only, runs no build, and passes every value through the
  environment, never into a script. `plan` checks both versions are `MAJOR.MINOR.PATCH` (or skips AC2 with a warning);
  the script checks every value again against a closed shape (channel set, `x.y.z`, digits for the time and PR,
  `[A-Za-z0-9_-]` for the org, AC2's package-name rule for the plugin, a plain URL) and refuses unknown options and any
  file name but `plugin.takx-reactive-{example,runtime}-<version>.jar`. Text fields go through `curl --form-string`, so
  a value starting with `@` or `<` is never read as a file; the token goes in a header file, not curl's argv.
- **The same leak guard as a GitHub release:** `ac2` re-runs `check-example-preview.sh` on the downloaded artifact
  (no TAKX jar, entry or token at any depth) before anything is sent to AC2.
- **The runtime upload is wired but off:** with `vars.AC2_PUBLISH_RUNTIME == 'true'`, the job first pushes
  `plugin.takx-reactive-runtime-<version.txt>.jar`, under exactly that file name, as AC2 plugin
  `dev.atakreactive.takx.runtime`, on the same channel with the same name scheme, then the example. Off by default
  because AC2 refuses it today (below). When AC2 #402 lands, setting the variable is meant to be all it takes; if AC2
  ends up wanting a different field (a library flag, another plugin name), it is a few lines in the script.
- **Until then the runtime comes from elsewhere** (README, "The example plugin"):
  - anyone with AC2's TAKX client already has `plugin.takx-reactive-runtime-0.1.0.jar`: the client runs on it;
  - AC2's public `https://arsenalc2.com/api/client/runtime` serves Maven Central's 0.1.0 bytes under that name
    (sha256 `b63bb1fe…ff01b`, checked);
  - or Maven Central's `takx-runtime-0.1.0.jar`, renamed (#148).

  **No GitHub release carries a correctly named runtime jar.** `v0.1.0` has only the npm tarballs and `SHA256SUMS`,
  and no `example-preview-pr<N>` pre-release exists right now (each is deleted when its PR closes). #148 tracks adding
  it to releases; this PR creates none.

**Context:** #156; rixau/atak-reactive `main`: `scripts/publish-example.sh`, `.github/workflows/publish-example.yml`;
`105-example-previews-on-github-releases.md`, `109-licenses.md`, `104-publish-workflow.md`,
`6-runtime-library-plugin.md`, `9-runtime-compatibility-rule.md`; #148. AC2 (JAMMS-US/arsenal-c2, read-only clone at
`67812fa`, 2026-12-15): `apps/api/src/routes/upload.ts`, `services/upload.ts`, `artifacts/jar.ts`, `artifacts/index.ts`,
`packages/shared/src/domain.ts` (`TAKX_RUNTIME`), `plugin-takx/…/PluginsDir.java`, `docs/design/takx-client.md`; issues
#382 (closed, and its decision log), #386, #399, #384 (closed), #402 (open). Owner decision relayed by the orchestrator:
#402 does not block #156; publish the example now, wire the runtime upload behind a switch.

## What was found (the ticket's investigation)

**1. Does AC2 accept the example jar as built?** Yes, by AC2's own code. No `ARSENAL_TOKEN` exists on this repo, so
no `dryRun=1` call was made against arsenalc2.com. Instead, `./gradlew :example:jar` on this branch's base was run
through AC2's upload extractor (`extractArtifact` in `apps/api/src/artifacts/index.ts`, the same code a dry run runs
first) from the read-only clone, with `npx tsx`:

```
platform takx, format jar, family dev.atakreactive.takx.example, type "takx-reactive Example",
label "takx-reactive Example", icon image/png, versionName 0.1.0, minTakx 5.8.0, flavor CIV, natives [],
one @AppPlugin (dev.atakreactive.takx.example.ExamplePlugin), signerId null (unsigned), loadability ok
```

None of AC2's TAKX lints apply (`wont_load_takx`: CIV loads unsigned; `takx_developer_key`, `takx_several_plugins`:
no; `takx_version_sorts_below`: only against an older release). The upload then asks for the plugin name
(`plugin_name_required`) on the first push, which the script sends. **Still to show:** the real `dryRun=1` against
arsenalc2.com, which the `ac2` job does on its first run after the owner adds the token.

**2. What AC2 reads from the jar:** the `@AppPlugin` `family` (the identity, #401), `@PluginSpecification.version`
(versionName; no versionCode), `minimumSupportedVersion` (`V5_8` → minimum TAKX 5.8.0), `@PluginDescriptor.name`
(the label, held from then on: a rename is refused), the icon at `iconPath`, the manifest's `TAKX-Flavor` (none, so
CIV), `lib/<os-arch>/` natives (none) and the signer (none). Platform comes from the contents. Nothing else is
declared except `channel`, `releaseName`, `releaseNotes` and, once, `plugin`.

**3. The runtime dependency.** The same extractor on Maven Central's `takx-runtime-0.1.0.jar` (renamed, sha256
`b63bb1fe…ff01b`): `no_plugin_class`, which the upload answers with **422 `not_a_takx_plugin`** ("Push the plugin jar
itself, not a library it uses"). So: not two AC2 packages today; not bundled either (`6-runtime-library-plugin.md`:
one shared runtime per TAKX, since two OpenJFX copies in one JVM fail, #148's comment); **the runtime is blocked on
AC2 #402**, and the example on AC2 relies on a runtime installed another way. Even once AC2 accepts it, two of
AC2's current choices still stop it working:
- AC2's TAKX client installs a registry jar as `plugin.<AC2 plugin name>-<version>.jar`
  (`PluginsDir.java`), and a registry name can't contain `-`, so it can never be `plugin.takx-reactive-runtime-…`,
  the prefix TAKX resolves `@PluginDependency` by. The client also refuses outright to install or replace a jar
  with that base name (`RUNTIME_BASE`).
- A second runtime jar beside the first makes the dependency ambiguous, and every plugin on the runtime fails, the
  AC2 client included (it runs on runtime 0.1.0 itself, `TAKX_RUNTIME`).

**Also learnt:** AC2 now refuses the `promote` field (`promote_renamed`, #349) and has no `head_is_newer` refusal (a
backfill is stored below the head instead). atak-reactive's script still retries a `409 head_is_newer` with
`promote=false`; that branch can no longer trigger. Noted here per the runbook; not reported there.

## What takx-reactive needs from AC2 (#402): requirements to hand over

Draft, for the owner to pass to AC2 (a comment on JAMMS-US/arsenal-c2#402 or a new issue). Not filed.

> **takx-reactive: what a TAKX plugin on a shared library plugin needs from AC2**
>
> takx-reactive's example plugin (`dev.atakreactive.takx.example`, CIV, unsigned, `@AppPlugin`) is published to AC2
> from rixau/takx-reactive's CI. It declares `@PluginDependency("plugin.takx-reactive-runtime")`: it runs only with
> the takx-reactive runtime jar, a library deployment with no plugin class (OpenJFX for Linux and Windows, ~86 MB),
> installed beside it. AC2's own TAKX client has the same dependency (`TAKX_RUNTIME`). Today that runtime can't come
> from the registry. What we need, in order:
>
> 1. **Host library jars.** Accept a jar with no `@AppPlugin`/`@DevicePlugin`/`@ConnectionPlugin`/
>    `@ImportExportPlugin` class as a TAKX library plugin instead of refusing it as `not_a_takx_plugin`. It has no
>    annotation identity, so identify it by its **file name stem**, the module name TAKX derives from the file name
>    (`plugin.takx-reactive-runtime` from `plugin.takx-reactive-runtime-0.1.1.jar`), per namespace like a family
>    (#409); its version from the file name, or `Implementation-Version` in the manifest (ours carries both). Our CI
>    will push `plugin.takx-reactive-runtime-<version>.jar`, multipart filename exactly that, with `plugin=
>    dev.atakreactive.takx.runtime` on the first push, the same `channel`/`releaseName` scheme as the example, and
>    accepts any other field you need.
> 2. **Install under the uploaded file name stem.** Serve and install a library jar as `<stem>-<version>.jar`
>    (`plugin.takx-reactive-runtime-0.1.1.jar`), not `<package>-<release>-<artifactId>.jar` (download) or
>    `plugin.<package>-<version>.jar` (the TAKX client's install name). TAKX resolves `@PluginDependency("plugin.x")`
>    as a prefix of that name, and nothing else satisfies it. The client's `RUNTIME_BASE` refusal has to allow the
>    runtime package to be installed and updated under that base.
> 3. **Replace, never add.** At most one jar with a library's stem in `plugins/`. Two versions side by side make
>    every dependent's dependency ambiguous and none of them loads (`PluginModuleManager`, `startsWith`, >1 match).
>    An update writes the new jar, removes the old, and needs a TAKX restart (no unload). A runtime the user or
>    `/client/runtime` put there (same stem, not installed by the client) must count as the installed copy, not a
>    conflict.
> 4. **Runtime compatibility.** Every plugin on the runtime, the AC2 client included, needs a runtime of its own
>    `major.minor` (takx-reactive `9-runtime-compatibility-rule.md`; a mismatch shows an error page instead of the
>    plugin). Don't offer a runtime update of another minor while installed plugins (or the client) are on the old
>    one; patch updates within a minor are safe.
> 5. **Optional: read `@PluginDependency`.** It is `RetentionPolicy.RUNTIME`, in the same `RuntimeVisibleAnnotations`
>    `classfile.ts` already parses (`value="plugin.takx-reactive-runtime"`). Recording it would let the client install
>    the runtime with the example (or say it's missing), and the portal lint "depends on `plugin.x`, which this
>    namespace doesn't publish".
> 6. **One runtime source.** `TAKX_RUNTIME` (Maven Central, served by `/client/runtime`) and a registry-hosted runtime
>    should not disagree: either the client's runtime offer points at the registry package, or the registry package is
>    recognised as the same runtime, so a host never gets two.
>
> Until then takx-reactive's README points users at `/api/client/runtime` or a renamed Maven Central jar.

**Options considered:**
- **Bundle the runtime into the example jar** (under `lib/`), so AC2 has one plugin jar. Rejected: the runtime is a
  shared library plugin by design (`6-*`); a second JavaFX in one TAKX fails (#148's comment), so an example carrying
  its own would break AC2's client, which already runs on the shared one.
- **Wait for #402 before publishing anything.** Rejected by the owner: the example is accepted today, and users with
  AC2's client already have a runtime.
- **A repository secret guarded only by the fork check** (as `CI_SDK_TOKEN` is). Not chosen: the environment secret
  keeps the token out of every job but `ac2`, notably `build`, which runs the PR's Gradle and npm.
- **Required reviewer on `arsenal-c2`.** Not chosen: every PR push would wait for an approval. A real `release` push
  already needs a version bump merged to `main`, or the owner's own dispatch.
- **AC2 `release` only by the owner's hand, like the GitHub release.** Not chosen: the ticket asks for atak-reactive's
  scheme, where merging the bump publishes; an AC2 release can be yanked, and it carries no runtime, so none of #109's
  redistribution questions about the ~86 MB runtime apply to it. The hand-run's `ac2` job fails if AC2 already
  has other bytes under `<v>` (see Consequences).
- **The suffix in `@PluginSpecification.version`**, so AC2 shows `0.1.0-pr12` for a preview. Not done here: it is
  `example/` code (#155 works there in parallel), and `105-*` kept it out of what TAKX parses. See Consequences.
- **The `arsenal` CLI.** Not used, as in atak-reactive: it is one HTTP call, and the script is testable against a
  stand-in (`scripts/test/fake-arsenal.py`).

**Consequences:**
- **Nothing reaches AC2 until the owner adds `ARSENAL_TOKEN`** to the `arsenal-c2` environment (publish scope for
  the org). Then every same-repo PR touching the example publishes an `alpha` release (or dry-runs it while the
  licence gate says no). Optionally `vars.ARSENAL_ORG`. Users outside the namespace see the plugin only once the owner
  shares it or makes a CIV channel public in AC2.
- **Previews look like 0.1.0 in TAKX and the AC2 client:** the jar's `@PluginSpecification` version is
  `example/version.txt` for every preview (`105-*`, decision 3). The AC2 client compares that version, so it won't
  offer an alpha of 0.1.0 as an update over an installed 0.1.0. The release name (`0.1.0-alpha.<t>.pr.<N>`) is what
  tells them apart in AC2. A follow-up could put the suffix into the annotation.
- **A hand-installed example blocks the client's install:** a `plugin.takx-reactive-example-*.jar` (GitHub preview,
  CLI) holds the same family, and the AC2 client refuses with `family_conflict` until it is removed. The README says
  so.
- **What AC2 already holds** (review round 1): `artifact_already_exists` means AC2 matched these exact bytes by
  sha256, so it exits 0 on every channel. `release_variant_taken` means the release already has a jar of this
  flavor and minimum TAKX with *other* bytes (AC2 checks the sha256 first; its refusal carries no digest). On
  `alpha`/`rc` the release name carries the commit time, so that is a rebuild of the same commit, and it exits 0
  with a notice. On `release` the name is the bare version, so it may be another commit's build (a bump pushed to
  `main`, then the owner's run from a later `main`), and AC2 `<v>` would differ from GitHub's `example-v<v>`: it
  **fails**, asking for a version bump. So the owner's hand-run after a bump push fails its `ac2` job unless the
  jar is byte-identical (Gradle jars aren't reproducible today); the GitHub release job is unaffected.
- **Turning the runtime on:** set `vars.AC2_PUBLISH_RUNTIME=true` once AC2 hosts library jars (#402, items 1–3
  above). Before that, it fails the `ac2` job with AC2's `not_a_takx_plugin`.
- Each AC2 push of an alpha is ~0.5 MB (the example only).
- A PR that edits this workflow or the script runs its own version with the token, the same trust as `105-*`'s
  release job: only collaborators push same-repo branches.

**Made by:** implementer agent, #156; "publish the example now, runtime upload off behind a switch, #402 doesn't
block" by the owner.
