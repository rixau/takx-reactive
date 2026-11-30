# The scaffold's TAKX-jar guard reads a committed TAKX jar manifest when there is no TAKX install, and fails without either

**Decision:**

1. **A committed manifest of what TAKX ships.** `cli/src/templates/plugin/gradle/takx-reactive/takx-jars-5.8.0.txt` lists every jar under TAKX 5.8.0's `load/` and `modules/` (169 jars) and, for each, its **entry prefixes**:
   - the package directory of each class (`android/os/`): a class directly in that directory is the jar's;
   - the exact path of every other file (`gdal/data/gcs.csv`, natives, `LICENSE.txt`). Resource directories are too generic to own (`icons/`, `assets/`, `data/`), so they are not prefixes;
   - `META-INF/**` and `module-info.class` are left out, as the guard ignores them.

   It records the TAKX version and build (`takx-version 5.8.0`, `takx-build <Build-Number> CIV`, from `load/platform-<v>.jar`'s manifest). Its name carries the version, and the guard only reads the one for the version it compiles against. It is plain text (220 KB, about 5,700 lines) so that a TAKX upgrade shows up as a readable diff.

2. **Generated, never hand-edited.** `scripts/generate-takx-jar-manifest.sh [install] [--check]` reads a real install (`$TAKX_HOME`, `/opt/TAKX`, `/usr/local/TAKX`) read-only with `unzip -Z1` and writes the file deterministically (`LC_ALL=C`, sorted). `--check` compares instead of writing. It holds only names and paths, never TAKX's bytes.

3. **Shipped in every scaffold, CLI-owned.** `init` writes it to `gradle/takx-reactive/takx-jars-5.8.0.txt`. Every file under `gradle/takx-reactive/` is CLI-owned (`CLI_OWNED_DIRS`), so #73's upgrade replaces an unedited copy and records it in `.takx-reactive/manifest.json`.

4. **How the guard picks its source** (`takx-reactive.gradle`, at jar time):
   - **install**: a `$TAKX_HOME` or `/opt/TAKX` with `load/platform-5.8.0.jar`. Every jar under its `load/` and `modules/` is matched entry by entry, as before. An install of another TAKX version doesn't count.
   - **manifest**: otherwise. TAKX's jar names are refused on the runtime classpath and as nested jars, and an entry is refused when it is a class in one of the manifest's package directories, or exactly one of its other files.
   - The jars compiled against are always added, matched entry by entry.
   - **neither**: the jar fails before anything is packed: "Can't tell which jars TAKX 5.8.0 ships … `gradle/takx-reactive/takx-jars-5.8.0.txt` is missing. Re-run `takx-reactive init` to restore it, or set TAKX_HOME". A manifest for another version, or with an unknown line, fails too.
   - The jar task prints the source it used (`TAKX jar guard: the TAKX 5.8.0 install at /opt/TAKX`, or `… the TAKX 5.8.0 jar manifest …`). The setting and the manifest are task inputs, so a jar built before either changed is checked again.
   - `takxReactive.takxJarGuard=auto|install|manifest` (default `auto`) forces one source. It exists to test the guard (`scaffold-build.sh`) and to reproduce CI's behaviour on a machine with TAKX installed.

5. **CI exercises the non-compile jars without them.** `cli/test/scaffold-build.sh` step 8 runs its cases once per source:
   - **manifest** (always, so in CI): takkernel-shared as a dependency, renamed and whole in resources; `android-port` as is and renamed; `gdaldata` renamed (files only, matched by exact path); `client` as is. Without an install, the non-compile jars are **made from the manifest's entries** (a class in each package directory, each other file with placeholder bytes), so the guard sees the names it would see in TAKX's real jars;
   - **install** (only where one is present): the same cases with TAKX's real jars, plus TAKX's real `android-port`, `gdaldata` and `jassimp`, renamed, against the manifest;
   - then the jar fails, with the message, when neither an install (or not used) nor a manifest is there.

   A case that can't run prints `skip: …`, never `ok:`. CI's `runtime-compile` log shows `ok: [manifest] …` and `skip: [install] …`.

**Context:** #88, the follow-up to PR #87's review round 3 (`72-review-escalation.md`). Without an install, the guard was the three compile jars only, and `android-port`, `client`, `gdal`, `jassimp` and the natives got into a plugin jar without a word. Step 8's `android-port` cases were skipped in CI but reported `ok`. `72-init-scaffold.md` (guard derived from the install), `73-init-upgrade.md` (CLI-owned files upgraded by hash).

**Options considered:**
- **Upload `android-port` (or every kernel jar) to the `rixau/atak-ci-resources` release and download it in CI** (round 3's option a). Rejected: it changes another repository (the runbook allows changes to `rixau/takx-reactive` only), puts more proprietary TAKX jars in a release, and still leaves author machines with only the compile jars unguarded. The manifest covers both.
- **A warning only, when no install is found** (round 3's option b). Rejected: the ticket asks for a guard that never passes silently, and a warning in a Gradle log is easy to miss.
- **Exact entry names in the manifest** (about 65,000 lines, 3 MB). Rejected for size in every scaffold. Package directories for classes are stricter than exact names: a dependency's class in a package TAKX ships is refused even when TAKX has no class of that name. That is a split package, which clashes in TAKX's module system anyway.
- **Directories for every file.** Rejected: TAKX jars have files under `icons/`, `assets/`, `images/`, `data/`, `conf/`, which would refuse unrelated libraries.
- **The manifest inside the bridge or runtime artifact**, read from `~/.m2`. Rejected: it would tie a TAKX fact to the takx-reactive release and add 220 KB to the bridge, which is merged into every plugin jar unless excluded.
- **gzip.** Rejected: 33 KB instead of 220 KB, but an unreadable diff when TAKX is upgraded.
- **The manifest and the install together.** Not done: with an install, it is the more accurate source. The ticket asks for the manifest only when the install isn't present.

**Consequences:**
- Upgrade path: a project scaffolded before #88 with an unedited `takx-reactive.gradle` (sha256 `e0fad907…`, kept as `cli/test/fixtures/takx-reactive.gradle.pre-88`) is upgraded on the next `init`, and the manifest is created as a missing CLI-owned file (tested in `init-upgrade.test.ts`). A pre-#73 project without `.takx-reactive/manifest.json` keeps its `takx-reactive.gradle` with a `.takx-reactive-new` next to it, and gets the manifest file, which its old build file ignores.
- A TAKX upgrade means: install it, run `scripts/generate-takx-jar-manifest.sh`, bump `takxVersion` in the template (the new file has the new version in its name), and update the snapshot. The old version's file stays in projects (re-running `init` never deletes), unused.
- The manifest is public: this repo is, and the CLI's npm package ships it. It holds TAKX's jar names (already in `scripts/download-takx-jar.sh`), its package names and its file paths, none of TAKX's bytes. The owner may want to confirm that is acceptable before publishing to npm (Phase 5); if not, the fallback is to download it like the compile jars, which would bring back the download-only gap for authors.
- Authors commit a 220 KB generated text file. `takx-jars.test.ts` checks its shape and its link to the template and the generator.
- In manifest mode, a library that ships a class in one of TAKX's packages, or a file at the exact path of one of TAKX's, is refused even where the live check would let it through. The error names the entries, and the author can exclude them in `build.gradle`.
- The live-install path is unchanged, except that an install now has to be TAKX 5.8.0 (`load/platform-5.8.0.jar`) to count.

**Made by:** implementer agent, #88.
