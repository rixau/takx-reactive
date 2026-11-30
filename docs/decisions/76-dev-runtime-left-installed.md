# `dev` installs the dev runtime and leaves it installed; `--restore-runtime` puts the release runtime back; `preflight` warns

**Decision:**
- **Which runtime.** `dev` needs a dev build of the runtime (`7-release-build.md`: a release build ignores the dev URL). It resolves `dev.atakreactive:takx-runtime-dev` at the project's `takxReactive.version` with Gradle and the project's own repositories (a throw-away init script adds a `takxReactiveDevRuntime` task to the same Gradle run as the dev jar; `mavenLocal` in local mode, Maven Central once Phase 5 publishes it). So the dev runtime always has the bridge's exact version, and `dev` checks its manifest says `TAKX-Reactive-Build: dev` and that it shares major.minor with the bridge before installing it.
- **When.** Only when the installed runtime isn't a compatible dev build. A compatible dev runtime already installed is kept (no Gradle run, no restart).
- **How.** Through #74's install model: `install(…, { id: 'takx-reactive-runtime', as: 'plugin.takx-reactive-runtime-<v>.jar' })`, the plain name (71-local-publishing.md, comment on #76), so it replaces the release runtime instead of sitting next to it. The runtime it replaces is moved, never deleted, to `${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/`, and `dev` records that folder in its state file when it held a release runtime.
- **Left installed, on purpose.** On exit (Ctrl-C, or the end of `dev install`) `dev` leaves the dev runtime in TAKX and prints how to undo it: `takx-reactive dev --restore-runtime`, and the backup folder. `--restore-runtime` stops TAKX (asking, as #74), restores the recorded backup (or else the newest backup of that install holding a single non-dev runtime) with #74's all-or-nothing `restoreBackup`, moves the dev runtime to a new backup, and starts TAKX again without the dev URL if it was running.
- **What `preflight` says.** Without `--dev`, a dev runtime is a **warning**, not a failure: "Dev build installed: fine for development, never for a fielded TAKX", with the fix `takx-reactive dev --restore-runtime`. `preflight --dev` reports it as ok. `build --install` installs a plugin next to a dev runtime with the same warning (its compatibility check is by version, not build).

**Context:** #76 ("The decision file says whether leaving a dev runtime installed is acceptable and what `preflight` reports about it"); `7-release-build.md` (the cost of a release default), `71-local-publishing.md` (separate `takx-runtime-dev` artifact, one install name), `74-install-model.md` (backups, restore).

**Options considered:**
- **Restore the release runtime on every exit.** Rejected: it means a TAKX restart on every Ctrl-C and another on the next `dev`, and a Ctrl-C during the restore would leave TAKX stopped. A dev machine's TAKX is usually a dev TAKX for as long as the author works on the plugin.
- **Fail `preflight` (and `build --install`) while a dev runtime is installed.** Rejected: the author's normal loop alternates `dev` and `build --install`. A dev runtime is harmless on a dev machine (it only honours loopback `http` URLs that someone set on purpose) and wrong only in the field, which a warning with the fix covers.
- **Download the dev runtime from somewhere other than the project's repositories, or build it from a checkout.** Rejected in `71-local-publishing.md`; using the project's repositories also means `--local` scaffolds get the checkout's dev runtime.
- **Pick the dev runtime matching the installed release runtime's version.** Rejected: the project's bridge version is what the panel's compatibility check compares against.

**Consequences:**
- A TAKX a plugin author used `dev` with runs a dev runtime until they restore it. The runtime logs `DEV build` at start, `preflight` warns, and `dev` says so on every exit.
- Any plugin in that TAKX could point its panel at a loopback dev server through `takx.reactive.devUrl.<id>`, which needs someone to set a JVM property or environment variable for TAKX.
- `--restore-runtime` only knows backups made on this machine under the same `XDG_STATE_HOME`. Without one it says how to install the release runtime by hand.

**Made by:** implementer agent, #76.
