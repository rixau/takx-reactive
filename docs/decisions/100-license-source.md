# One license value in `license.txt`, mirrored as a literal in package.json, and a gate that refuses to publish while it is `PENDING`

**Decision:**
- **The single value** is the root `license.txt`: `PENDING` until the owner picks a license (#109), then an SPDX id. The root `build.gradle` reads it and fails the build on an id that isn't in its `takxLicenses` map (`GPL-3.0-only`, `GPL-3.0-or-later`, `Apache-2.0`, `MIT`, each with the URL the POM carries).
- **POMs** (`takx-bridge`, `takx-runtime`, `takx-runtime-dev`): `PENDING` keeps the placeholder from `71-local-publishing.md` (`PENDING: license not chosen yet`). A real id gives `<name>` = the SPDX id (as the Maven POM reference recommends), `<url>` from the map, `<distribution>repo`.
- **package.json** (`sdk/`, `cli/`, and their lockfiles' root entry) carries `"license"` as the **literal value**, so `"PENDING"` today. Not `UNLICENSED` (that says "proprietary, no rights granted", which isn't what PENDING means), and not `SEE LICENSE IN LICENSE` (there is no LICENSE yet, and once there is, the SPDX id is what npm should show). Their tests (`sdk/src/__tests__/version.test.ts`, `cli/test/cli.test.ts`) fail when the field differs from `license.txt`, as they do for `version.txt`. `scripts/set-license.sh <id>` writes `license.txt` and the four mirrors, so the owner's change is that one command plus the LICENSE text.
- **LICENSE text**, once the value is a real id: the build fails without a root `LICENSE`; every jar of the published projects (main, dev, sources, javadoc) carries it as `META-INF/LICENSE`; npm `prepack` (`scripts/license-pack.mjs prepack`) copies it into `sdk/` and `cli/` (gitignored copies), which npm always packs. While `PENDING` the copy is removed and npm pack prints a notice.
- **Publishing is refused while `PENDING`**, three ways:
  - `scripts/check-license.sh` exits 1 while the value is `PENDING`, or when the generated POMs, package.json/lockfiles, `LICENSE`, the npm pack file lists or built jars disagree with it. `--warn` (alias `--dry-run`) prints the same problems and exits 0; CI's `license` job runs that until #109.
  - Gradle: any `PublishToMavenRepository` task (any repository other than Maven local) in the task graph fails the build before anything runs. `publishToMavenLocal` still works.
  - npm: `prepublishOnly` (`scripts/license-pack.mjs publish`) refuses while `PENDING`, or when package.json differs from `license.txt`.
- `scripts/test-check-license.sh` tests all of the above on the checkout (PENDING) and on a temporary copy switched to a real id with a fixture LICENSE (POMs, both `npm pack --dry-run` manifests, the jars' `META-INF/LICENSE`, the strict gate passing, and drift failing). It runs in CI's `license` job (no TAKX jars, jar checks skipped with a notice) and in `runtime-compile` (with the jars).

**Context:** #100; #109 (owner picks the license; the bundled Karney geodesic code in `sdk/src/geo/geodesic.ts` is MIT/X11, so the choice must be compatible with it); `71-local-publishing.md` ("a POM that still says PENDING must not leave this machine"); #1 Phase 5.

**Options considered:**
- **Value in `gradle.properties` or `build.gradle`.** Rejected: the npm side and shell scripts would have to parse Gradle files; a one-line text file next to `version.txt` reads the same everywhere.
- **package.json `SEE LICENSE IN LICENSE`** (a constant, so changing the license would touch only `license.txt`). Rejected: the ticket asks for the field to equal the value, and npm then shows no SPDX id.
- **Rewriting package.json's `license` at prepack.** Rejected: which manifest npm publishes from (read before or after prepack) is an npm internal, and it dirties the working tree.
- **The gate as a mode of the release check (#101).** Not done: #101 hadn't landed; it can call `scripts/check-license.sh` (or `--warn`).
- **Refusing at the Gradle task's `doFirst`** instead of the task graph. Rejected: the jars would be built first; checking the graph stops before any work.

**Consequences:**
- The owner's #109 change: `scripts/set-license.sh <SPDX id>`, add `LICENSE`, then `scripts/check-license.sh` passes in strict mode. An id outside the map needs one line in `takxLicenses`. The id must be compatible with the bundled MIT code (its notice stays in the SDK's `dist/`).
- `publish.yml` (Phase 5) must run `scripts/check-license.sh` without `--warn` before publishing; the Gradle and npm refusals back it up.
- CI's `license` step stays green while `PENDING`; it turns into the strict gate only in `publish.yml`.
- `cli`'s `prepack` only copies the LICENSE; it doesn't build `dist/` (unchanged from before).

**Made by:** implementer agent, #100.
