# Maven coordinates, a separate `takx-runtime-dev` artifact, and a local install path before anything is published

**Decision:**
- **Coordinates** (pulled forward from Phase 5, `0000-package-names.md`), version from `version.txt`:
  - `dev.atakreactive:takx-bridge`: the bridge (`lib/`). App plugins use it with `implementation` and merge it into their jar.
  - `dev.atakreactive:takx-runtime`: the runtime plugin, **release build**. App plugins use it with `compileOnly`.
  - `dev.atakreactive:takx-runtime-dev`: the same runtime as a **dev build** (honours the dev-server override, `7-release-build.md`). Asked for by name only.
- **The dev runtime is a separate artifact, not a classifier.** `runtime/build.gradle` compiles the runtime's sources twice, once per build mode (a `dev` source set with its own generated `RuntimeBuildInfo`, since `RELEASE` is a compile-time constant inlined into callers), so every `./gradlew build` produces both `plugin.takx-reactive-runtime-<v>.jar` (release) and `plugin.takx-reactive-runtime-<v>-dev.jar`, and one `publishToMavenLocal` installs both. `checkBuildStamps` (part of `check`) asserts their manifests say `release` and `dev`. Publishing with `-PtakxReactiveDevBuild=true` fails, so a dev build can never go out as `takx-runtime`.
- **Install name in TAKX:** both builds are installed as `plugin.takx-reactive-runtime-<v>.jar`. The dev jar replaces the release jar rather than sitting next to it: two runtime jars in one `plugins/` folder would load OpenJFX twice. TAKX also resolves `@PluginDependency("plugin.takx-reactive-runtime")` to a jar named `plugin.takx-reactive-runtime-<v>-dev.jar` (checked in TAKX, below), but the CLI uses the plain name so that installing one build always replaces the other.
- **POMs** carry name, description, URL, SCM, developer and a **license placeholder** (`PENDING: license not chosen yet`) until the owner picks a license, plus sources and javadoc jars (Central requires all of these). They declare **no dependencies**: the TAKX jars are compileOnly, OpenJFX is bundled inside the runtime jar under `lib/`, and the bridge's compileOnly runtime is declared by the consumer. No remote repository and no signing are configured.
- **Local install path, before Phase 5:**
  - Jars: `./gradlew publishToMavenLocal` in a checkout, then `mavenLocal()` in the plugin's `repositories` (scoped with `content { includeGroup 'dev.atakreactive' }`). `scripts/check-local-consumer.sh` builds such a plugin outside the repo's build and checks its jar; `--example` builds the example plugin that way.
  - SDK: `npm pack` in `sdk/` (a `prepack` script builds `dist/` first) gives `takx-reactive-sdk-<v>.tgz`, used as `"@takx-reactive/sdk": "file:<path>/takx-reactive-sdk-<v>.tgz"`. `init` (#72) uses both when told to use a local checkout. `scripts/check-local-consumer.sh` (run in CI) packs the SDK and builds a scratch web app against the tarball, so a broken `files`, `exports`, `types` or `prepack` fails CI.

**Context:** #71; `7-release-build.md` (Consequences: `dev` needs a dev runtime); `6-runtime-library-plugin.md` (jar-name prefix matching, compileOnly runtime, bridge merged into the plugin); `0000-package-names.md`.

**Options considered:**
- **Classifier `dev` on `takx-runtime`.** Rejected: a classifier shares the release artifact's POM and Gradle module metadata, and Gradle resolves classifiers inconsistently once module metadata is present. A separate artifact ID has its own POM and description, is unambiguous on Central, and can't be picked up by accident.
- **The CLI builds the dev runtime from a checkout, or downloads it from GitHub releases.** Rejected: plugin authors would need a checkout and the TAKX jars, or a second distribution channel next to Central.
- **A second Gradle invocation with `-PtakxReactiveDevBuild=true`.** Rejected: the ticket asks for both in one invocation, and two invocations make it easy to publish a mismatched pair.
- **Repo-local file repository** instead of `~/.m2`. Not needed: `mavenLocal()` is what Gradle and Maven plugins already understand, and `init` can scope it to `dev.atakreactive`.
- **`npm link` / workspace links for the SDK.** Rejected as the documented path: a link follows the checkout's working tree and needs `dist/` built; a tarball is what npm will serve after Phase 5.

**Consequences:**
- **Phase 5's `publish.yml` must publish `takx-runtime-dev` as well**, and replace the license placeholder before the first publish (the orchestrator added both to #1's Phase 5 during review). The install-name rule is noted on #74 and #76.
- Every runtime build compiles the sources twice (a few seconds).
- `takx-runtime-dev` must never be installed in a fielded TAKX; its POM description says so. `preflight` (Phase 4) can read `TAKX-Reactive-Build` from the installed jar's manifest to warn.
- `~/.m2` artifacts are whatever the checkout last built; a plugin built against them carries that checkout's bridge.

**TAKX check (TAKX 5.8.0, Linux, 2026-11-29):** `takx-runtime-dev-0.1.0.jar` from `~/.m2` installed as `plugin.takx-reactive-runtime-0.1.0-dev.jar`, plus the example plugin built outside the repo's Gradle build against `~/.m2` (`scripts/check-local-consumer.sh --example`), `scripts/takx-session.sh --checks phase1`: PASS, 22 checks, 0 failed. TAKX loaded the example's module with the runtime resolved from the `-dev`-named jar, and the runtime logged `runtime 0.1.0 (DEV build) initialised`. The release name is the one every earlier session used.

**Made by:** implementer agent, #71.
