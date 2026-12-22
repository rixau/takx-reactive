# Building takx-reactive from source

How to build, test and consume this repo's jars and packages from a checkout. The project overview is in the
[README](../README.md); releasing is in [releasing.md](releasing.md).

## Building locally

Needs JDK 17 or newer (bytecode targets Java 17), Node 22 (`.nvmrc`), and three jars from TAKX 5.8.0: `platform-5.8.0.jar`, `takkernel-engine-9.11.5.jar` and `takkernel-shared-9.11.5.jar`.

The Java builds look for each jar in this order:
1. its env var: `TAKX_PLATFORM_JAR`, `TAKX_KERNEL_ENGINE_JAR`, `TAKX_KERNEL_SHARED_JAR`
2. `takx/<name>` in the repo (gitignored)
3. a local TAKX install: `/opt/TAKX/load/platform-5.8.0.jar`, `/opt/TAKX/modules/gov/tak/kernel/main/takkernel-engine-9.11.5.jar` and `/opt/TAKX/modules/gov/tak/kernel/main/takkernel-shared-9.11.5.jar`

Without a TAKX install, download them (needs read access to the private `rixau/tak-ci-resources`; each file's sha256 is checked):

```sh
GH_TOKEN=... ./scripts/download-takx-jar.sh   # or after `gh auth login`
```

This also downloads the **TAKX jar list** (`takx/takx-jars-5.8.0.txt`): every jar TAKX 5.8.0 ships, with the directories
of its entries. A scaffolded plugin's jar guard reads it where there is no TAKX install (`TAKX_JAR_LIST`, or
`takxReactive.takxJarList`), and so do `cli/test/scaffold-build.sh`, `scripts/check-release.sh pack` and
`scripts/check-example-preview.sh`. It describes TAKX's internals, so it is private
(#112): never commit it, print it or
upload it anywhere public. `--list-only` fetches just the list. After a TAKX upgrade, regenerate it from a real
install with `scripts/generate-takx-jar-manifest.sh` (it writes to `takx/`), upload it to the private release, and
update its sha256 in `scripts/download-takx-jar.sh`.

### From another organization's copy of the release

A CI token from another organization cannot read `rixau/tak-ci-resources`. Copy the release into a private repo of
your own instead and point the script at it (#263); no fork of the script is needed:

```sh
ACME_TAKX_TOKEN=... ./scripts/download-takx-jar.sh --repo acme/takx-resources --tag takx-5.8.0 --token-env ACME_TAKX_TOKEN
# or: TAKX_RESOURCES_REPO=acme/takx-resources TAKX_RESOURCES_TAG=takx-5.8.0 TAKX_RESOURCES_TOKEN_ENV=ACME_TAKX_TOKEN ./scripts/download-takx-jar.sh
```

- `--repo OWNER/NAME` (`TAKX_RESOURCES_REPO`, default `rixau/tak-ci-resources`) and `--tag TAG`
  (`TAKX_RESOURCES_TAG`, default `takx-5.8.0`): the release to download from. Options win over the variables.
- `--token-env VAR` (`TAKX_RESOURCES_TOKEN_ENV`): the environment variable that holds a token able to read that repo.
  It is handed to `gh` as `GH_TOKEN` in its environment only, and never printed. Without it, the script uses
  `GH_TOKEN`, then `GITHUB_TOKEN`, then `gh auth login`, as before. An empty variable name (`--token-env ""`, or
  `TAKX_RESOURCES_TOKEN_ENV` set but empty) is a usage error (exit 64), not a fall-back to those (#283).
- `--list-only` combines with all of them; `--help` lists them.

The repo, tag and variable name are validated, ASCII-only whatever the locale, before anything reaches `gh`, and
errors name them (never the token).
The sha256s stay pinned in the script whatever the repo, so the copy's release must hold these four assets,
byte-identical to TAKX 5.8.0's, under these names:

| Asset | sha256 |
|---|---|
| `platform-5.8.0.jar` | `24454baa99018ef08cc63b1129f0365025bf47231185a205acacb8b71ea0b242` |
| `takkernel-engine-9.11.5.jar` | `694a3eced63c837db3ee8da70f55932cc0710f9efb30bfd300b10bda80c781f4` |
| `takkernel-shared-9.11.5.jar` | `6d26bdeefcb2109f7d3b7e8178d446b637a9d3c7343db4038ff4deb10d0e2387` |
| `takx-jars-5.8.0.txt` | `c1185a217fb4892d57e94fa81cb1cdfb0ada7678977c0c82fdce463533cd68cd` |

The three jars come from a TAKX 5.8.0 install (`load/` and `modules/gov/tak/kernel/main/`, as above). The list is
generated from one with `scripts/generate-takx-jar-manifest.sh`; it is private like the original (#112), so keep the
copy's repo private and never upload the list anywhere public. A job that builds no Java needs only the list
(`--list-only`).

Then:

```sh
./gradlew build                  # javafx-host, lib, runtime, gradle-plugin and example jars (example runs npm ci + the web build)
./gradlew :lib:build             # one project
(cd sdk && npm ci && npm run typecheck && npm run build && npm test)
(cd cli && npm ci && npm run typecheck && npm test)
(cd example/web && npm ci && npm run build)
```

`./gradlew :runtime:build` and `./gradlew :javafx-host:build` run tests that start real JavaFX and need a display (`$DISPLAY`, or `xvfb-run -a ./gradlew :runtime:build`).

Jars land in `javafx-host/build/libs/` (`plugin.takx-reactive-javafx-<hv>.jar`, the JavaFX host under the name TAKX
needs; `hv` is `javafx-host/version.txt`), `lib/build/libs/`, `runtime/build/libs/` (the runtime library, still named
`plugin.takx-reactive-runtime-<v>[-dev].jar` there although it is never installed in TAKX), `gradle-plugin/build/libs/`
and `example/build/libs/`
(`./gradlew :gradle-plugin:check` runs the Gradle plugin's TestKit tests, which need no TAKX install). The TAKX jars are compile-only and never bundled; the build fails if one ends up in a jar.

**Licences** (#109): `license.txt` has one line per component: `java=GPL-3.0-only` for the bridge, runtime, JavaFX host and example jars, and `sdk=MIT`, `cli=MIT` for the npm packages and the Gradle plugin (build tooling, like the CLI; #268). Every bridge, runtime, host and example jar (including sources and javadoc) carries the root `LICENSE` as `META-INF/LICENSE`, and the Gradle plugin's jars carry `cli/LICENSE`; the JavaFX host jar also carries `META-INF/THIRD-PARTY-NOTICES` and `META-INF/legal/openjfx/` for the bundled OpenJFX (the runtime has none since 0.3: it no longer bundles OpenJFX). The npm packages ship their own `sdk/LICENSE` and `cli/LICENSE`. After a build, `scripts/check-license.sh` checks all of it.

### Testing in TAKX

`scripts/takx-session.sh` is the only way to run TAKX for tests on a machine with a TAKX install ([`scripts/README.md`](../scripts/README.md)). With `--isolated` ([#150](https://github.com/rixau/takx-reactive/issues/150)) it runs on its own copy of the install, beside your TAKX, which it never stops, and up to three sessions run at once. Without it, a session takes a lock, stops your TAKX and restarts it afterwards, one session at a time. It runs the session's TAKX on a private X server, not on your desktop ([#126](https://github.com/rixau/takx-reactive/issues/126)). **Install Xvfb there: `sudo apt install xvfb`.** Without it, sessions fall back to Xephyr in a never-mapped window, and without that to your desktop, with a loud warning. `TAKX_SESSION_DISPLAY=real` runs a session on your desktop on purpose, for debugging.

The example's Test page, headless, with the jars built above:

```sh
scripts/takx-session.sh --isolated --jar javafx-host/build/libs/plugin.takx-reactive-javafx-1.0.0.jar \
  --jar example/build/libs/plugin.takx-reactive-example-0.3.0.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --checks test-page
```

The example jar bundles its own runtime (#309), so the session needs only the JavaFX host beside it, never a runtime
jar.

Driving a panel from outside, with no test code in the plugin, goes through the panel test hook of the dev runtime a
plugin's dev jar bundles ([#150](https://github.com/rixau/takx-reactive/issues/150), one hook per plugin since
[#306](https://github.com/rixau/takx-reactive/issues/306); README, "End-to-end tests: the panel test hook"). The
example, driven only through the hook in an isolated session with the JavaFX host:

```sh
example/e2e/run-hook-e2e.sh             # the example's dev jar: 16 checks through `takx-reactive hook`
example/e2e/run-hook-e2e.sh --release   # the release jar: its runtime refuses the hook, nothing is opened
```

Both, the example's `--checks all`, the Arsenal-shaped fixture's e2e and the multi-version suite (two plugins on
different runtime versions in one TAKX, [fixtures/multi-version](../fixtures/multi-version/README.md), #312) also run
on an install at any path (`TAKX_HOME`), with no TAKX of your own installed or running, which is how CI runs them:
`TAKX_HOME=/path/to/install scripts/takx-ci-e2e.sh` ([`scripts/README.md`](../scripts/README.md), "TAKX in CI").


## Using the artifacts from a plugin outside this repo

0.1.0, 0.1.1 and 0.3.0 are on Maven Central and npm; 0.2.0 was skipped and never published (#273). From 0.3.0 the Gradle
plugin is on Maven Central too, with its plugin marker under `dev.atakreactive` (not the Gradle Plugin Portal,
[#267](https://github.com/rixau/takx-reactive/issues/267)), so a build adds `mavenCentral()` under
`pluginManagement`, and so is the JavaFX host, `dev.atakreactive:takx-javafx`, at its own version. To build against an
unreleased branch, install the artifacts from a checkout (#71):

| Artifact | Coordinates | Use in an app plugin |
|---|---|---|
| Bridge (`lib/`) | `dev.atakreactive:takx-bridge:<v>` | bundled into the plugin jar and relocated by the Gradle plugin |
| Runtime, release build | `dev.atakreactive:takx-runtime:<v>` | bundled into the plugin jar and relocated by the Gradle plugin |
| Runtime, dev build | `dev.atakreactive:takx-runtime-dev:<v>` | bundled instead of the release one in a dev jar (`-PtakxReactiveDevJar=true`, what `dev` builds) |
| JavaFX host (`javafx-host/`) | `dev.atakreactive:takx-javafx:<host version>` | installed in TAKX once, as `plugin.takx-reactive-javafx-<host version>.jar` (`install-runtime`) |
| Gradle plugin (`gradle-plugin/`) | `dev.atakreactive:takx-gradle-plugin:<v>`, id `dev.atakreactive.takx-reactive` | `plugins { }`: the build logic below (#262) |
| SDK | `@takx-reactive/sdk` | `npm pack` tarball as a `file:` dependency |

```sh
./gradlew publishToMavenLocal          # the bridge, both runtimes, the JavaFX host and the Gradle plugin (and its marker) into ~/.m2
(cd sdk && npm ci && npm pack)         # sdk/takx-reactive-sdk-<v>.tgz (prepack builds dist/)
./scripts/check-local-consumer.sh      # optional: builds a scratch plugin with the Gradle plugin against ~/.m2 and the packed SDK, and checks its jar
```

With the Gradle plugin, the plugin's `settings.gradle` and `build.gradle`:

```groovy
// settings.gradle
pluginManagement {
    repositories {
        mavenLocal { content { includeGroupByRegex 'dev\\.atakreactive(\\..*)?' } }   // the plugin and its marker
        mavenCentral()
    }
}

// build.gradle
plugins { id 'dev.atakreactive.takx-reactive' version '0.3.0' }
version = '1.0.0'
takxReactive { pluginId = 'com.acme.app' }
```

plus `takxReactive.mavenLocal=true` in `gradle.properties`, so the plugin takes the bridge and the runtime from `~/.m2`
too, and its web app's `package.json`: `"@takx-reactive/sdk": "file:<checkout>/sdk/takx-reactive-sdk-0.3.0.tgz"`.
[The takx-reactive Gradle plugin](#the-takx-reactive-gradle-plugin) below has every setting; a layout other than the
scaffold's (a monorepo, a web app elsewhere) is a `takxReactive { }` block, as the
[Arsenal-shaped fixture](../fixtures/arsenal-shaped/README.md) shows.

**Without the Gradle plugin** (a plain `implementation` of the bridge and `compileOnly` of the runtime, as 0.2 plugins
outside the scaffold did) a plugin no longer works from 0.3 on: the runtime isn't installed in TAKX any more, so the
plugin has to bundle it, with the runtime and the bridge relocated into a package of the plugin's own (#298, #300).
The Gradle plugin does that (#303), with the checks that go with it
(no unrelocated reference left, one version, no test hook in a release jar, the right `@PluginDependency`). Doing it
by hand isn't supported; use the Gradle plugin in any build layout.

In TAKX, install the JavaFX host you built, `javafx-host/build/libs/plugin.takx-reactive-javafx-<hv>.jar` (or
`takx-javafx-<hv>.jar` from `~/.m2`, renamed to that name), as the only host, and your plugin's jar beside it; never
a runtime jar. A dev jar (`-PtakxReactiveDevJar=true`) bundles the dev runtime in place of the release one; its
manifest says `TAKX-Reactive-Runtime-Build: dev`.

## The takx-reactive Gradle plugin

`dev.atakreactive.takx-reactive` (`gradle-plugin/`, #262) is the build logic of a TAKX app plugin on takx-reactive. A
project made by `takx-reactive init` applies it (#265); so can any other build. It is published with the bridge and the
runtime, at the same version. Applied, it:

- applies `java` and compiles for Java 17 (`-proc:none`, UTF-8);
- adds TAKX's jars as `compileOnly` (never bundled): `platform-5.8.0.jar` and `takkernel-engine/shared-9.11.5.jar`,
  each from `TAKX_PLATFORM_JAR`, `TAKX_KERNEL_ENGINE_JAR`, `TAKX_KERNEL_SHARED_JAR`, else `$TAKX_HOME`, else
  `/opt/TAKX`, plus what TAKX ships under `modules/` (jakarta.inject, CDI, SLF4J);
- adds `dev.atakreactive:takx-runtime` (`takx-runtime-dev` for a dev jar) and `dev.atakreactive:takx-bridge` at
  `version` (0.3.0 or later; an older one fails the build), in its own `takxReactiveBundle` configuration, which
  `compileOnly` and `testImplementation` extend, and Maven Central as a repository. Both are **bundled into the plugin
  jar** and relocated into the plugin's own package, `takxr.<pluginId with . and - as _>.runtime` and `.bridge`
  (#298, #303), so plugins on different takx-reactive versions share one TAKX. Your code imports
  `dev.atakreactive.takx.runtime.*` as before; the jar task rewrites the references, string constants naming those
  classes, their resources and `META-INF/services` files, and leaves `web/` alone. The runtime's `lib/` (OpenJFX) is
  not bundled: JavaFX comes from the JavaFX host plugin, `plugin.takx-reactive-javafx`. The runtime, the bridge or the
  host as an `implementation` or `runtimeOnly` dependency fails the build;
- builds the web app: `webInstall` (`npm ci`, or `npm install` without a lockfile, only when `node_modules` is missing)
  and `webBuild` (`npm run build`, up to date when nothing in the web app changed), then packs `webDist` under `web/`
  in the jar;
- `checkWebBundle`: fails the jar without `webDist/index.html`, or when `index.html` loads root-absolute URLs
  (`/assets/...`), which the runtime's asset server refuses behind its session token;
- `generateTakxReactiveBuildInfo`: a `TakxReactiveBuildInfo` class in `javaPackage` with `VERSION` (the project's
  version), `PLUGIN_ID` and `TAKX_REACTIVE_VERSION`, when `javaPackage` is set;
- names the jar `plugin.<pluginId>-<version>.jar` and stamps its manifest: `Implementation-Title`,
  `Implementation-Version`, `TAKX-Reactive-Version`, `TAKX-Reactive-Model: bundled`, `TAKX-Reactive-Runtime-Build`
  (`release`, or `dev` for a dev jar), `TAKX-Reactive-Package` (the relocated package) and `TAKX-Reactive-JavaFX-Api`
  (the lowest JavaFX host API level the bundled runtime needs: the runtime's own `TAKX-Reactive-JavaFX-Api`, else 1);
- fails the jar (and deletes it) when: the runtime and the bridge resolve to different versions, or not to
  `version`; the runtime's `TAKX-Reactive-Build` is not the jar's kind; a release jar contains the panel test hook;
  anything outside `web/` still names `dev.atakreactive.takx.runtime` or `.bridge` after relocation, including inside
  a jar nested in the plugin jar (a helper under `lib/`, say): nested jars are copied as they are, never relocated,
  so the scan opens every entry that `java.util.zip` takes for a zip, whatever its name (`.jar`, `.zip`, `.war`,
  none; a jar with a launcher script prepended or bytes appended too, #342), four levels deep, and names the jar and the entry,
  `lib/helper.jar!/com/acme/Helper.class` (#331). What it can't check fails the jar too: a zip nested deeper, a zip
  that can't be opened, a nested entry that can't be read (a directory entry's data is read too). The one exception
  is a data asset that no `java.util.zip` reader can read a byte from (#336): a nested zip in which **every** entry
  header, in the central directory and in front of each entry's data, is encrypted (a password-protected zip,
  ZipCrypto or AES), or compressed with a method `java.util.zip` can't read (Deflate64, which Windows Explorer writes
  for large archives and 7-Zip on request), or holds no data (a directory or an empty file, stored with both sizes 0).
  `ZipFile`, `JarFile` and so the class loaders refuse to open such a zip, and `ZipInputStream` stops at its first
  entry. It is packed as it is, what its bytes say in the clear (entry names included) is still scanned, and the jar
  task logs `takx-reactive: <entry> not checked for the runtime's or the bridge's package: …` on every build. A zip
  with even one entry a `java.util.zip` reader can read (one file left unencrypted, say) is refused, and the message
  names that entry. This guards against accidental leftovers, not code hidden on purpose: a plugin that reads such a
  zip with its own code (Commons Compress reads Deflate64, say) is not covered. There is no setting to skip the scan
  for a path. The scan reads nested zips through temp files under `build/tmp/jar`, wherever the jar is written.
  Further failures: a plugin class (`@AppPlugin` and the like) lacks `@PluginDependency("plugin.takx-reactive-javafx")`, or any class keeps
  `@PluginDependency("plugin.takx-reactive-runtime")`; the runtime or the bridge is missing; or it bundles JavaFX,
  the JavaFX host, or any jar TAKX ships, whole or unpacked. What TAKX ships comes from the TAKX install's own jars,
  and from a TAKX jar list where one is given; with neither, only the compile jars are checked and the build prints a
  `TAKX jar guard: NOT CHECKED` warning (#88, #112).

### Settings

Each setting is read from the `takxReactive { }` block in `build.gradle`, then from the `takxReactive.<name>` Gradle
property (`gradle.properties` or `-P`), then its default, which is the scaffold's layout:

| Setting | Default | What |
|---|---|---|
| `pluginId` | `takx-reactive.json`'s `"pluginId"` | `[a-z0-9._-]{1,64}`: the jar's name and the panel's asset-server owner id. Required without `takx-reactive.json` |
| `webDir` | `web` | the web app, where `npm` runs |
| `webDist` | `<webDir>/dist` | the built bundle packed under `web/`; may lie outside the project |
| `buildWeb` | `true` | `false`: no Node needed, `webDist` is packed as it is (commit it, or build it elsewhere first) |
| `javaPackage` | none | the package of `TakxReactiveBuildInfo`; none, no class. Required in a project with `takx-reactive.json` |
| `version` | the Gradle plugin's own version | the takx-reactive line of the runtime and bridge bundled in; 0.3.0 or later |
| `takxJarList` | `TAKX_JAR_LIST` | a TAKX jar list for the jar guard, for machines without a TAKX install (relative to the project) |

Gradle properties only: `-PtakxReactiveDevJar=true` builds a dev jar (the dev runtime bundled, with its test hook;
no web build, no bundle check; what `takx-reactive dev` builds), `takxReactive.mavenLocal=true` takes `dev.atakreactive` from `~/.m2` and the rest from
Maven Central, and `takxReactive.repositories=false` adds no repository at all (the build declares its own).

A scaffold keeps its settings in `gradle.properties`, and its `settings.gradle` resolves the plugin at
`takxReactive.version`, so one line sets the plugin's version, the bridge's and the runtime's. It resolves it from
Maven Central (`init --local`: from `~/.m2`), where the plugin is published with its marker (#267). Gradle looks for
plugins only in the Gradle Plugin Portal unless told otherwise, so the `mavenCentral()` line under `pluginManagement`
is needed:

```groovy
// settings.gradle (init)
pluginManagement {
    def takxReactiveVersion = settings.providers.gradleProperty('takxReactive.version').orNull?.trim()
    repositories { mavenCentral() }
    plugins { id 'dev.atakreactive.takx-reactive' version takxReactiveVersion }
}
// build.gradle (init)
plugins { id 'dev.atakreactive.takx-reactive' }
```

A plugin with another layout, here a monorepo whose web app is built by its own task:

```groovy
plugins { id 'dev.atakreactive.takx-reactive' version '0.3.0' }
version = '1.4.0'
takxReactive {
    pluginId = 'com.acme.store'
    webDir = file('../web')
    webDist = file('../web/dist')
    buildWeb = false
    javaPackage = 'com.acme.store'
}
```

0.1 projects built with `takx-reactive.gradle` instead: see the 0.1 → 0.2 migration guide's
[Build](migrating-0.1-to-0.2.md#build-the-takx-reactive-gradle-plugin-replaces-takx-reactivegradle-152) section, then the
[Build](migrating-to-0.3.md#build-the-runtime-and-the-bridge-are-bundled-and-relocated-303) section of "Moving to
0.3" for what bundling changes.

## CI

`.github/workflows/test.yml` runs on every pull request and on pushes to `main` and every `release/**` branch. The SDK, CLI and example web jobs need nothing private. `runtime-compile` runs the runtime's JavaFX tests under `xvfb-run`. `javafx-host` builds and tests the JavaFX host jar (`plugin.takx-reactive-javafx`, [#301](https://github.com/rixau/takx-reactive/issues/301)) under `xvfb-run`, including its API signature test, and checks that a second clean build gives the same bytes; `runtime-windows` runs the host's tests on Windows too. `lib-compile`, `runtime-compile` and `example-build` download the TAKX jars with the `CI_SDK_TOKEN` secret, so they skip on fork PRs; `jar-jobs-deferred` reports the skip there. `takx-e2e` runs the JavaFX host and plugins in a real TAKX, in isolated sessions on Xvfb ([#150](https://github.com/rixau/takx-reactive/issues/150)): the panel test hook end to end (dev and release), the example's own checks, the Arsenal-shaped fixture and the multi-version suite (two plugins on different runtime versions in one TAKX, #312). It needs a TAKX install the owner uploads to the same private release and pins in `scripts/takx-ci-install.sh`; without a pin it is skipped with a notice ([`scripts/README.md`](../scripts/README.md), "TAKX in CI").

`gradle-plugin` runs the Gradle plugin's TestKit tests (no TAKX jars needed) and checks that it and its marker install
into a scratch Maven repository; `runtime-compile` also builds a scaffold against them (`cli/test/scaffold-build.sh`),
and `arsenal-fixture-build` builds the Arsenal-shaped fixture with the plugin, outside the scaffold (#266).

`sdk-tests` also runs the **SDK API parity check** (`cd sdk && npm run build && npm run parity`). It compares the built `sdk/dist/index.d.ts` with the `dist/index.d.ts` of `@atak-reactive/sdk`, pinned to an exact version in `sdk/package.json` (its tarball's integrity is in `sdk/package-lock.json`): every export's name, kind and signature, and the members of interfaces, object types and stores. It fails on any difference that `sdk/parity-allowlist.json` doesn't explain, and on any allowlist entry that no longer matches a difference. Each entry names a category (`android-only`, `deferred`, `takx-only`, `signature`, `behaviour`), a reason and the issue that decided it (`"decision": "#<number>"`); `npm run parity -- --list` prints every difference. To bump the reference, `npm install --save-dev --save-exact @atak-reactive/sdk@<version>` in `sdk/`, run the check, then port or allowlist each new difference and remove the stale entries (#31).
