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
./gradlew build                  # lib, runtime and example jars (example runs npm ci + the web build)
./gradlew :lib:build             # one project
(cd sdk && npm ci && npm run typecheck && npm run build && npm test)
(cd cli && npm ci && npm run typecheck && npm test)
(cd example/web && npm ci && npm run build)
```

`./gradlew :runtime:build` runs the runtime's tests, which start real JavaFX and need a display (`$DISPLAY`, or `xvfb-run -a ./gradlew :runtime:build`).

Jars land in `lib/build/libs/`, `runtime/build/libs/` and `example/build/libs/`. The TAKX jars are compile-only and never bundled; the build fails if one ends up in a jar.

**Licences** (#109): `license.txt` has one line per component: `java=GPL-3.0-only` for every jar, and `sdk=MIT`, `cli=MIT` for the npm packages. Every jar the build makes (including sources, javadoc and the example plugin) carries the root `LICENSE` as `META-INF/LICENSE`; the runtime jars also carry `META-INF/THIRD-PARTY-NOTICES` for the bundled OpenJFX. The npm packages ship their own `sdk/LICENSE` and `cli/LICENSE`. After a build, `scripts/check-license.sh` checks all of it.

### Testing in TAKX

`scripts/takx-session.sh` is the only way to run TAKX for tests on a machine with a TAKX install ([`scripts/README.md`](../scripts/README.md)). With `--isolated` ([#150](https://github.com/rixau/takx-reactive/issues/150)) it runs on its own copy of the install, beside your TAKX, which it never stops, and up to three sessions run at once. Without it, a session takes a lock, stops your TAKX and restarts it afterwards, one session at a time. It runs the session's TAKX on a private X server, not on your desktop ([#126](https://github.com/rixau/takx-reactive/issues/126)). **Install Xvfb there: `sudo apt install xvfb`.** Without it, sessions fall back to Xephyr in a never-mapped window, and without that to your desktop, with a loud warning. `TAKX_SESSION_DISPLAY=real` runs a session on your desktop on purpose, for debugging.

The example's Test page, headless, with the jars built above:

```sh
scripts/takx-session.sh --isolated --jar runtime/build/libs/plugin.takx-reactive-runtime-0.2.0.jar \
  --jar example/build/libs/plugin.takx-reactive-example-0.2.0.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --checks test-page
```

Driving a panel from outside, with no test code in the plugin, goes through the dev runtime's panel test hook
([#150](https://github.com/rixau/takx-reactive/issues/150); README, "End-to-end tests: the panel test hook"). The
example, driven only through the hook in an isolated session:

```sh
example/e2e/run-hook-e2e.sh             # dev runtime: 14 checks through `takx-reactive hook`
example/e2e/run-hook-e2e.sh --release   # release runtime: the hook is refused, nothing is opened
```

Both, and the example's `--checks all`, also run on an install at any path (`TAKX_HOME`), with no TAKX of your own
installed or running, which is how CI runs them: `TAKX_HOME=/path/to/install scripts/takx-ci-e2e.sh`
([`scripts/README.md`](../scripts/README.md), "TAKX in CI").


## Using the artifacts from a plugin outside this repo

Nothing is on Maven Central or npm yet. Until then, install them from a checkout (#71):

| Artifact | Coordinates | Use in an app plugin |
|---|---|---|
| Bridge (`lib/`) | `dev.atakreactive:takx-bridge:<v>` | `implementation`, merged into the plugin jar |
| Runtime, release build | `dev.atakreactive:takx-runtime:<v>` | `compileOnly`; installed in TAKX |
| Runtime, dev build | `dev.atakreactive:takx-runtime-dev:<v>` | installed in TAKX instead of the release one, for `dev` only |
| SDK | `@takx-reactive/sdk` | `npm pack` tarball as a `file:` dependency |

```sh
./gradlew publishToMavenLocal          # all three jars into ~/.m2 (sources, javadoc and POMs included)
(cd sdk && npm ci && npm pack)         # sdk/takx-reactive-sdk-<v>.tgz (prepack builds dist/)
./scripts/check-local-consumer.sh      # optional: builds a scratch plugin against ~/.m2 and the packed SDK, and checks its jar
```

The plugin's `build.gradle`:

```groovy
repositories {
    mavenLocal { content { includeGroup 'dev.atakreactive' } }
    mavenCentral()
}
dependencies {
    implementation 'dev.atakreactive:takx-bridge:0.2.0'
    compileOnly 'dev.atakreactive:takx-runtime:0.2.0'
    compileOnly files(/* platform-5.8.0.jar, takkernel-engine/shared-9.11.5.jar from /opt/TAKX */)
}
jar { from({ configurations.runtimeClasspath.collect { zipTree(it) } }) { exclude 'META-INF/**' } }
```

and its web app's `package.json`: `"@takx-reactive/sdk": "file:<checkout>/sdk/takx-reactive-sdk-0.2.0.tgz"`.

In TAKX, install either runtime jar from `~/.m2` as `plugins/plugin.takx-reactive-runtime-<v>.jar`, never both: the dev build replaces the release one. Its manifest says `TAKX-Reactive-Build: dev` and TAKX logs it as a dev build at start.

## CI

`.github/workflows/test.yml` runs on every pull request and on pushes to `main` and every `release/**` branch. The SDK, CLI and example web jobs need nothing private. `runtime-compile` runs the runtime's JavaFX tests under `xvfb-run`. `lib-compile`, `runtime-compile` and `example-build` download the TAKX jars with the `CI_SDK_TOKEN` secret, so they skip on fork PRs; `jar-jobs-deferred` reports the skip there. `takx-e2e` loads the runtime in a real TAKX (the panel test hook end to end and the example's own checks, in isolated sessions on Xvfb, [#150](https://github.com/rixau/takx-reactive/issues/150)); it needs a TAKX install the owner uploads to the same private release, and until one is pinned in `scripts/takx-ci-install.sh` it is skipped with a notice ([`scripts/README.md`](../scripts/README.md), "TAKX in CI").

`sdk-tests` also runs the **SDK API parity check** (`cd sdk && npm run build && npm run parity`). It compares the built `sdk/dist/index.d.ts` with the `dist/index.d.ts` of `@atak-reactive/sdk`, pinned to an exact version in `sdk/package.json` (its tarball's integrity is in `sdk/package-lock.json`): every export's name, kind and signature, and the members of interfaces, object types and stores. It fails on any difference that `sdk/parity-allowlist.json` doesn't explain, and on any allowlist entry that no longer matches a difference. Each entry names a category (`android-only`, `deferred`, `takx-only`, `signature`, `behaviour`), a reason and the issue that decided it (`"decision": "#<number>"`); `npm run parity -- --list` prints every difference. To bump the reference, `npm install --save-dev --save-exact @atak-reactive/sdk@<version>` in `sdk/`, run the check, then port or allowlist each new difference and remove the stale entries (#31).
