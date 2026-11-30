# What makes `dev` rebuild the plugin jar and restart TAKX: a fingerprint of the Java side, and a state file

**Decision:**
- **Fingerprint** (`cli/src/dev/fingerprint.ts`): sha256 over every file in `src/main/**`, `gradle/**`, `libs/**`, `build.gradle(.kts)`, `settings.gradle(.kts)`, `gradle.properties` and the CLI-owned `takx-reactive.gradle`, each by relative path, executable bit and bytes (a symlink by its target path), plus the plugin id from `takx-reactive.json`. Not in it: `web/**` (a dev jar has no bundle; the page comes from Vite), `src/test/**`, `build/`, `.gradle/`, the marker's `devPort` (it goes into the dev URL, not the jar), `.takx-reactive/`, `node_modules`.
- **Rebuild** with `-PtakxReactiveDevJar=true` (no web build, no bundle check) when the fingerprint differs from the one recorded for the jar `dev` last installed, when `plugins/` doesn't hold exactly that jar (by name and sha256), when there is no record, or with `--rebuild`.
- **Restart TAKX** only for a new plugin jar, a new runtime, or a running TAKX that wasn't given this plugin's dev URL. The dev URL is read from the running JVM's own command line (`/proc/<pid>/cmdline`, the last `-Dtakx.reactive.devUrl.<id>=`), not trusted from the state file. A TAKX that isn't running is started with the dev URL.
- **State file:** `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/dev/<hash of project and TAKX home>.json`: the fingerprint, the installed plugin jar and runtime (name, sha256), the runtime backup and the TAKX pid and dev URL. Machine-local, so a clone of the project on another machine starts fresh.

**Context:** #76 ("a fingerprint of `src/main/**`, the Gradle files, `gradle.properties` and the CLI-owned build file decides …"; "A web-only change never rebuilds the jar or restarts TAKX"); rixau/atak-reactive's `dev install` note (a reinstall resets state the author has to redo, so avoid it when nothing native changed).

**Options considered:**
- **Let Gradle decide (always run `./gradlew jar` and compare the jar).** Rejected: a Gradle run costs seconds even when up to date, and a jar rebuilt from the same inputs differs in timestamps, so comparing jars needs a content comparison anyway. The fingerprint costs milliseconds.
- **Modification times.** Rejected: `git checkout` and editors touch files without changing them, and a restored older file can have an older mtime.
- **Only `src/main/java/**`.** Rejected: resources (the icon, anything the plugin reads from its jar) and the Gradle files change the jar as much as Java does.
- **Everything outside `web/`.** Rejected: test sources, IDE files and notes would restart TAKX for nothing.
- **Keep the state in the project (`.takx-reactive/`).** Rejected: it describes this machine's TAKX, and that folder is committed.

**Consequences:**
- Build inputs outside the scope (a file `build.gradle` reads from elsewhere, a `mavenLocal` dependency that changed under the same version) don't trigger a rebuild: `dev --rebuild` does.
- A change to `takxReactive.version` (in `gradle.properties`) rebuilds the jar and, if the installed dev runtime no longer shares major.minor, installs the matching one.
- Installing something else over the plugin's jar (`build --install`) makes the next `dev` rebuild, since `plugins/` no longer holds the recorded jar.

**Made by:** implementer agent, #76.
