# Re-running `init` upgrades a project in place: a committed manifest, hash-based ownership, `.takx-reactive-new` for edited files

**Decision:**

1. **Manifest.** `init` writes `.takx-reactive/manifest.json` and the author commits it. It is separate from the marker (`70-project-marker.md`: the marker holds settings the build reads, and the manifest holds bookkeeping). Format (`schemaVersion` 1, the same "newer than this CLI understands" refusal as the marker):

   ```json
   {
     "schemaVersion": 1,
     "cliVersion": "0.1.0",
     "options": { "name": "Acme Map", "package": "com.acme.map", "id": "com.acme.map", "local": false, "selfCheck": false },
     "files": { "takx-reactive.gradle": { "template": "plugin/takx-reactive.gradle", "owner": "cli", "sha256": "…" } }
   }
   ```

   - `files` lists **every template file**, each with the hash of the template content as of `cliVersion`. That is what `init` wrote, or would have written where the file already existed (`--force`) or was edited. A file whose hash matches its entry is the CLI's, unedited.
   - Hashes read CRLF as LF in text files (anything without a NUL byte), so a Windows checkout with `core.autocrlf` doesn't make every file look edited.
   - `options` are the scaffold's names and flags, so a re-run renders the templates the same way. They are validated with `init`'s own name rules, because they become paths and Java source.
   - The output is deterministic (sorted, no timestamps), and it is rewritten only when its content changes, compared with CRLF read as LF like every other file. A `core.autocrlf` checkout of an unchanged manifest therefore stays unchanged (review round 1).
   - A manifest whose `cliVersion` is newer than the CLI is refused, and nothing is changed. Otherwise an old cached `npx` CLI would "upgrade" files to its older templates.

2. **Ownership.**
   - **CLI-owned:** `takx-reactive.gradle` and the Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/*`). They hold no per-project values (`72-init-scaffold.md`).
   - **Author-owned:** everything else, including `web/vite.config.ts`, the marker, `build.gradle`, `gradle.properties`, `settings.gradle`, `.gitignore`, the plugin class, `web/**` and the self-check overlay.

3. **What a re-run does, file by file.**
   - **CLI-owned, missing:** recreated.
   - **CLI-owned, identical to the current template:** nothing. A leftover `<file>.takx-reactive-new` with exactly that content is removed, since it is now redundant.
   - **CLI-owned, hash matches the manifest entry (unedited older template):** replaced through a temp file and a rename.
   - **CLI-owned, anything else (edited, or no entry):** kept byte for byte. The current template is written to `<file>.takx-reactive-new`, only if that file is missing or different. A warning names both files and says how to resolve it: merge your edits into the new file and move it over the original. Once the file matches its entry again, later upgrades apply automatically. `--force` doesn't replace it; `--replace <file>[,<file>]` does, and only for CLI-owned paths. An upgrade or `--replace` removes the side file in the same run when it holds exactly the template (review round 1), so the next run is a no-op.
   - **Author-owned, existing:** never rewritten.
   - **Author-owned, missing:** created only when the manifest has no entry for it, which means the file is new in this template. A file the manifest lists that is gone was deleted by the author, and it stays deleted.
   - **No manifest** (hand-made, or older than this ticket): every existing file that differs from the current template is treated as customised, and no author file is created. The options are read from the marker (`pluginId`), `gradle.properties` (`javaPackage`, `mavenLocal`) and the directory name. They are checked with `init`'s name rules, the same ones the manifest uses, before anything is written. A `pluginId` that the marker's pattern allows but `init` rejects (a reserved id, the `takx-reactive` prefix) is refused with the reason, so `init` never writes a manifest it can't read back (review round 1). Otherwise the run writes a manifest.
   - **Nothing to change:** `Already up to date with the <version> template.` and not one byte is written (tests compare every file's hash, mode and mtime).

4. **Required settings in author files** are checked with regexes, but only to give advice, never to edit. This is the difference from atak-reactive's `applyAlwaysOnPatches`, whose substring match drove a rewrite (rixau/atak-reactive#5). Each missing setting gets a warning with the exact line to add:
   - `build.gradle`: `apply from: 'takx-reactive.gradle'`;
   - `gradle.properties`: `takxReactive.version` and `takxReactive.javaPackage` (the build fails without them). A `takxReactive.version` that differs from the CLI's version gets the line to change, plus a reminder about web/package.json's SDK;
   - `web/vite.config.ts`: `base: './'` and `strictPort: true`.

   The one edit allowed is an append, possible without parsing the author's code: a missing `takxReactive.buildWeb` (the switch) is appended to `gradle.properties` at its default `true`, with a comment. That changes no behaviour, because the CLI-owned file defaults it to `true`, and `~/.gradle` and `-P` still override it.

5. **Marker schema.** Re-run migrates an older `takx-reactive.json` step by step through `MARKER_MIGRATIONS[n]` (n → n+1). The table is empty: 1 is the first schema. A marker with no migration path, or a newer one, is refused. `parseProjectConfig` is unchanged, so other commands still refuse older markers and point to `init`.

6. **Safety.**
   - Writes go only to paths from the template list, plus their `.takx-reactive-new` siblings, the manifest and the marker, never to a path read from the manifest. So `web/node_modules`, `web/dist`, `build/` and anything outside the project are never touched.
   - A path is skipped, with a warning, when any component under the project root is a symlink or the file isn't regular.
   - The manifest is written last, so an interrupted run re-runs cleanly: an upgraded file matches the template.

7. **`--dry-run`** runs the same planner and prints the same report lines, then writes nothing. A test checks that the dry run's lines equal the real run's.

8. **Re-run flags.** `--name`, `--package`, `--id`, `--port`, `--local` and `--self-check` are refused on a re-run (change the marker or `gradle.properties` instead). `--force` has no effect and says so.

**Context:** #73 (Phase 4, #1); `72-init-scaffold.md` (CLI-owned file identical in every project; refused re-run), `70-project-marker.md`; rixau/atak-reactive#5 (substring heuristic replaced a customised `vite.config.ts`), PR rixau/atak-reactive#95 (re-run upgrades an earlier `init`'s file, and leaves an edited one alone with a warning), spike-h (idempotent `init`), rixau/atak-reactive PR #1 ("Already up to date with the <version> template").

**Options considered:**
- **A table of known shipped hashes per template, no manifest.** It works for project-value-free files, but it can't tell "new in the template" from "deleted by the author" for author files, or record the options. The manifest covers both. No pre-manifest release exists (the manifest ships with 0.1.0), so there are no older hashes to list.
- **Manifest in `.gitignore` / under `build/`.** Rejected: a fresh clone would lose it and fall back to "everything customised".
- **`vite.config.ts` as CLI-owned.** Rejected: authors routinely add aliases, proxies and plugins, so most projects would carry a permanent `.new` file. The few required settings are checked instead.
- **`--diff` instead of a side file.** Not done: the side file is something the author can diff, merge and move with their own tools, and the warning names it.
- **Updating a customised file's manifest entry only when it is replaced.** Rejected: recording the current template hash every run means that once the author takes the `.new` file, upgrades flow again without another flag.

**Consequences:**
- Authors commit `.takx-reactive/manifest.json`. Deleting it is the documented way to make `init` treat everything as customised.
- `.takx-reactive-new` files are not ignored by the scaffold's `.gitignore`, so they show up in `git status`, which is intended.
- #88 edits `takx-reactive.gradle` after this ticket. Projects scaffolded after #73 pick that up on their next `init`. Projects scaffolded in the loop before #73 have no manifest and keep their copy, with a `.new` file next to it.
- Template ids are `<layer>/<path in the layer>`. Renaming a template file only changes the id; matching is by the project path.

**Made by:** implementer agent, #73.
