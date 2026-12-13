# The scaffold's TAKX-jar guard always reads a committed TAKX jar manifest, and reads the install's own jar for each jar it has

> **Amended by [`112-takx-jar-list-private.md`](112-takx-jar-list-private.md) (#140).** The owner answered decision 6's
> review "no" (#112): the manifest, now called the TAKX jar list, is no longer committed, shipped in the npm package or
> written by `init`. It lives on the private `takx-5.8.0` release of `rixau/tak-ci-resources`, and the guard reads it
> only where it is given (`takxReactive.takxJarList` / `TAKX_JAR_LIST`). Decisions 1, 3 and 4's "no manifest: the jar
> fails" and decision 5's cases are replaced there; the format (1), the generator (2, now writing to `takx/`), the
> per-jar combination (4) and the minimisation (6) still hold. Concrete TAKX jar names and directories that were given
> here as examples were removed by #140.

**Decision:**

1. **A committed manifest of what TAKX ships.** `cli/src/templates/plugin/gradle/takx-reactive/takx-jars-5.8.0.txt` holds:
   - the TAKX version (`takx-version 5.8.0`), which is also in the file name. The guard reads only the file for the version it compiles against;
   - every jar under TAKX 5.8.0's `load/` and `modules/`, by file name (169 jars);
   - for each jar, **directory prefixes** of its entries: the package directory of every class (`com/acme/`), and the directory of every other file that is two or more levels deep (`com/acme/data/`).

   Nothing else is recorded (see decision 6). It is plain text (108 KB, 3,356 lines), so a TAKX upgrade shows up as a readable diff.

2. **Generated, never hand-edited.** `scripts/generate-takx-jar-manifest.sh [install] [--check]` reads a real install (`$TAKX_HOME`, `/opt/TAKX`, `/usr/local/TAKX`) read-only with `unzip -Z1`. It takes the version from `load/platform-<v>.jar`'s manifest and writes the file deterministically (`LC_ALL=C`, sorted). `--check` compares instead of writing.

3. **Shipped in every scaffold, CLI-owned.** `init` writes it to `gradle/takx-reactive/takx-jars-5.8.0.txt`. Every file under `gradle/takx-reactive/` is CLI-owned (`CLI_OWNED_DIRS`), so #73's upgrade replaces an unedited copy and records it in `.takx-reactive/manifest.json`.

4. **The guard combines the install and the manifest jar by jar** (`takx-reactive.gradle`, at jar time):
   - **The manifest is always read.** TAKX's jar names are refused on the runtime classpath and as nested jars.
   - **A jar this machine has is read entry by entry.** That covers a jar under `load/` or `modules/` of a TAKX install found (`$TAKX_HOME` or `/opt/TAKX` with `load/platform-5.8.0.jar`), and the compile jars. Every entry of such a jar is refused (except `META-INF/**` and `module-info.class`), as before.
   - **Each jar of the manifest that no file here has, by name, is matched by its directories.** Any entry directly in one of them is refused.
   - Review round 1 on PR #96 changed this. The first version treated any `TAKX_HOME` with `load/platform-5.8.0.jar` as a complete install and ignored the manifest, so with only that jar, a plugin bundling one of TAKX's real third-party kernel jars built. With a per-jar fallback, an install that lacks jars still gets the whole guard, and no "is this install complete?" test is needed.
   - **No manifest: the jar fails**, install or not, before anything is packed: "Can't tell which jars TAKX 5.8.0 ships … `gradle/takx-reactive/takx-jars-5.8.0.txt` is missing. A TAKX install alone isn't enough, as nothing tells whether it is complete. Re-run `takx-reactive init` …". A manifest for another version, or with a line that isn't a version, jar or directory, also fails. This is stricter than the ticket ("neither install nor manifest"). Without the manifest, a partial install can't be told from a full one, and the file is CLI-owned and always shipped.
   - The jar task prints the source it used, for example `TAKX jar guard: the TAKX 5.8.0 install at /opt/TAKX, and the jar manifest … for the 0 of its 169 jars the install lacks`, or `… the TAKX 5.8.0 jar manifest … (169 jars; no TAKX 5.8.0 install found)`. The setting and the manifest are task inputs, so a jar built before either changed is checked again.
   - `takxReactive.takxJarGuard=auto|manifest` (default `auto`). `manifest` ignores the install, to test the guard and to reproduce CI on a machine with TAKX installed.

5. **CI exercises the non-compile jars without having them.** `cli/test/scaffold-build.sh` step 8:
   - **[manifest]** (always, so in CI): takkernel-shared as a dependency, renamed and whole in resources; a third-party kernel jar as is and renamed; a data-only jar renamed; a `load/` jar as is. Without an install, the non-compile jars are **made from the manifest** (a placeholder class in each of their directories).
   - **[install]** (only where one is present, the default `auto`): the same cases with TAKX's real jars, plus three of TAKX's real non-compile jars, renamed, against the manifest alone.
   - **[partial TAKX_HOME]** (always): a `TAKX_HOME` holding only `load/platform-5.8.0.jar`. A third-party kernel jar, renamed and as is, is refused. Without `/opt/TAKX` (CI), the log must show the fallback for the jars the home lacks.
   - Without the manifest, the jar fails with the message, install or not.

   A case that can't run prints `skip: …`, never `ok:`.

6. **The manifest discloses as little as possible.** Made by: orchestrator (public repo; minimise TAKX details).
   - This repo is public, and the CLI's npm package ships the file. It keeps only what the guard needs: the TAKX version, the jar file names, and directory prefixes.
   - The first version also recorded TAKX's build commit and flavor (`CIV`), each jar's path in the install, and about 2,500 exact file paths. They were removed. The jar lines are bare file names, and no file name inside a jar appears.
   - **Prefixes are enough; no finer matching is needed.** Without an install, the guard matches by directory: an entry directly in a directory TAKX's jar has is refused. On TAKX 5.8.0, those prefixes cover 64,631 of the 65,185 non-`META-INF` entries of its 169 jars. The 554 they don't cover are:
     - 35 top-level files, such as `LICENSE.txt`, `log4j.properties` and `.xsd` schemas;
     - 519 files in single-level directories, such as `icons/`, `images/`, `assets/`, `data/` and `conf/`.

     Those names are generic: any library may have them, and refusing them would break unrelated dependencies. So the gap costs no protection worth having. A TAKX jar can't be bundled through them alone: its classes and its deeper resources are always covered.
   - Wherever the install has a jar, it is still matched entry by entry, which is finer.
   - **The owner reviews whether even the jar names and directory prefixes may be published, before the npm publish (Phase 5).** If not, the fallback is to download the manifest like the compile jars (private release, CI token). That would bring back the gap for authors who have no install and no token.

**Context:** #88, the follow-up to PR #87's review round 3 (`72-review-escalation.md`). Without an install, the guard was the three compile jars only, and TAKX's other jars (third-party kernel jars, `load/` jars, data jars and natives) got into a plugin jar silently. Step 8's cases for them were skipped in CI and still reported `ok`. See also `72-init-scaffold.md` (the guard derived from the install) and `73-init-upgrade.md` (CLI-owned files upgraded by hash). PR #96 review round 1 found the partial `TAKX_HOME` gap, and the orchestrator decided the disclosure minimisation.

**Options considered:**
- **Upload the third-party kernel jar (or every kernel jar) to the `rixau/tak-ci-resources` release and download it in CI** (PR #87 round 3's option a). Rejected:
  - it changes another repository (the runbook allows only `rixau/takx-reactive`);
  - it puts more proprietary jars in a release;
  - it still leaves author machines that have only the compile jars unguarded.
- **A warning when no install is found** (round 3's option b). Rejected: the ticket asks that the guard never pass silently.
- **"Full install" = every manifest jar present, else the manifest alone.** Rejected for the per-jar combination: it reads the install's real jars wherever they exist, and needs no all-or-nothing threshold.
- **Exact file paths for non-class files, or exact entry names for everything** (3 MB). Rejected: more disclosure (decision 6) and more size, for no protection that matters.
- **The directory of every file, top-level ones included.** Rejected: `icons/`, `images/`, `data/` and `conf/` would refuse unrelated libraries.
- **The manifest inside the bridge or runtime artifact.** Rejected: it would tie a TAKX fact to the takx-reactive release, and the bridge is merged into every plugin jar.
- **gzip.** Rejected: an unreadable diff on a TAKX upgrade, and no less disclosure.

**Consequences:**
- **Upgrade path.** A project scaffolded before #88 with an unedited `takx-reactive.gradle` (sha256 `e0fad907…`, kept as `cli/test/fixtures/takx-reactive.gradle.pre-88`) is upgraded on the next `init`. The jar manifest is created as a missing CLI-owned file (tested in `init-upgrade.test.ts`). A pre-#73 project without `.takx-reactive/manifest.json` keeps its `takx-reactive.gradle`, with a `.takx-reactive-new` next to it, and gets the jar manifest, which its old build file ignores.
- **Deleting the jar manifest breaks the jar build** until `init` restores it. The message says so.
- **A TAKX upgrade means:**
  - install it and run `scripts/generate-takx-jar-manifest.sh`;
  - bump `takxVersion` in the template (the new file's name carries the new version);
  - update the snapshot.

  The old version's file stays in projects unused, because re-running `init` never deletes.
- **Directory matching is stricter than exact names.** Where the install lacks a jar, a library with a class in one of TAKX's packages, or a file in one of its deeper resource directories, is refused even if TAKX has no file of that name. For classes, that is a split package, which clashes in TAKX's module system anyway. The error names the entries, and the author can exclude them in `build.gradle`.
- **An install only counts as TAKX 5.8.0** if it has `load/platform-5.8.0.jar`.

**Made by:** implementer agent, #88 (decisions 1–5). Decision 6: orchestrator (public repo; minimise TAKX details).
