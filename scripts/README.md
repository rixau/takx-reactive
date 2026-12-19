# scripts/

| File | What |
|---|---|
| `takx-session.sh` | The only way agents touch TAKX on this machine (runbook #2, "TAKX lock"). `--isolated` runs on a copy of the install beside the owner's TAKX, several at once (#150). Every session gives the dev runtime's panel test hook a private directory (`TAKX_REACTIVE_TEST_HOOK`, #150). |
| `takx-baseline.txt` | The stock plugins in `/opt/TAKX/plugins` (`sha256sum` format). A classic session runs its TAKX on exactly this set plus the jars under test, then puts `plugins/` back as it was (#244). |
| `generate-takx-jar-manifest.sh [TAKX install dir] [--out FILE] [--check]` | Writes the private TAKX jar list the scaffold's jar guard reads without a TAKX install (#88, #140) from a real install, read-only, into the gitignored `takx/` (or `--out FILE`). `--check` compares instead of writing, without printing the list. Run it after a TAKX upgrade, then upload the file to the `takx-<version>` release of the private `rixau/tak-ci-resources` and update its sha256 in `download-takx-jar.sh`. Never commit it (#112). |
| `download-takx-jar.sh [--repo OWNER/NAME] [--tag TAG] [--token-env VAR] [--list-only] [--help]` | Downloads the TAKX compile jars and the private TAKX jar list into the gitignored `takx/` from a private release, checking each file against the sha256 pinned in the script (`--list-only`: the list alone). `--repo OWNER/NAME`, `--tag TAG` and `--token-env VAR` (or `TAKX_RESOURCES_REPO`, `TAKX_RESOURCES_TAG`, `TAKX_RESOURCES_TOKEN_ENV`) point it at another organization's copy (#263); the defaults are `rixau/tak-ci-resources`, `takx-5.8.0`, and `GH_TOKEN`, then `GITHUB_TOKEN`, then `gh auth login`. Values are validated before any `gh` call; the token goes to `gh` in its environment only and is never printed. See `docs/building.md`. `test/download-takx-jar.test.sh` tests it on a stub `gh`. |
| `check-takx-leaks.sh [list]` | Fails if any tracked file names what the private TAKX jar list names (jars with or without version, package directories in slash or dotted form), apart from the compile jars, their packages and `build.gradle`'s Maven dependencies (#140). Prints files and counts only. CI runs it in `release-check` with the downloaded list. |
| `takx-list-tokens.sh <list> [build.gradle]` | Prints those forms of the list, one fixed string per line, for `grep -F -f` (used by the leak check and `check-release.sh pack`). Its output is the list: never print it anywhere public. |
| `build-example.sh <dir>` | Builds the example jar and the release runtime jar from the checkout, stages them with `SHA256SUMS` in `<dir>` and checks it (#105). `EXAMPLE_VERSION_SUFFIX` (e.g. `-pr12+0fd87e3`) goes into the example jar's manifest version. Used by `publish-example.yml`. |
| `check-example-preview.sh <dir>` | The guard before anything goes public (#105): exactly the example jar, the release runtime jar and `SHA256SUMS`; no TAKX jar (by sha256, by name) and no entry in a directory a TAKX jar has (the private TAKX jar list, `takx/` or `$TAKX_JAR_LIST`), in nested jars at any depth; with `FORBIDDEN_VALUE`, no file at any depth containing it. `--names` checks a release's asset names only. |
| `publish-example-release.sh` | Creates `publish-example.yml`'s pre-release or `example-v*` release from a checked folder. No arguments; the environment says what: `MODE` (`preview`, `rc`: a pre-release `TAG`, replaced; `release`: `example-v<version>`), `TAG`, `SHA`, `DIR` (the checked folder), `TITLE`, `NOTES` (a file), `GH_REPO`, and `GH_TOKEN` for `gh`. Refuses while `license.txt`'s `java=` is PENDING and never attaches to a tag on another commit. |
| `publish-example-ac2.sh <jar> --version <v> --channel <c>` | Pushes the example jar (or, once Arsenal C2 hosts library jars, the runtime jar) to Arsenal C2 for `publish-example.yml`'s `ac2` job (#156): atak-reactive's release names (`<v>` on `release`, `<v>-<channel>.<commit time>[.pr.<N>]` otherwise), `--dry-run` for AC2's `dryRun=1`, `--timestamp`, `--pr`. Refuses unknown options, any file name but `plugin.takx-reactive-{example,runtime}-<v>.jar`, and malformed values before any request. Env: `ARSENAL_TOKEN`, `ARSENAL_ORG`, optional `ARSENAL_PLUGIN`, `ARSENAL_NOTES`, `ARSENAL_URL`. The same bytes AC2 already holds (by sha256) are not an error; on `release`, other bytes already under `<v>` are, and so is an error-level lint. |
| `test-publish-example-ac2.sh` | Tests it against `test/fake-arsenal.py`, a local stand-in for AC2's upload API (CI: `publish-example-scripts`). |
| `test-publish-example.sh` | Tests the two scripts above on made-up jars and a stub `gh` (CI: `publish-example-scripts`). |
| `takx-ci-install.sh` | The TAKX install CI runs on (#150): `pack [--from DIR] [--drop FILE] --out FILE.tar.zst` (owner: a full install, read-only, into a reproducible `.tar.zst` without what is the owner's: logs, node identity, installer records, and at any depth heap dumps, core files, JVM crash and replay logs and recordings; `verify` also rejects a heap dump, recording or core file by its contents, whatever its name), `verify DIR`, `fetch --dest DIR [--sha256 HEX]` (CI: the pinned archive from the private release; `--sha256` overrides the pin; `pack --drop FILE` leaves out more paths, one per line, relative to the install), `status` (exit 3 while nothing is pinned). See "TAKX in CI". `test/takx-ci-install.test.sh` tests it on a made-up install and a stub `gh`. |
| `takx-ci-e2e.sh [--out DIR] [SUITE...]` | The `takx-e2e` CI job's suites (`hook`, `hook-release`, `example-all`, `arsenal-fixture`; by default `example-all` and `arsenal-fixture`, on the JavaFX host, #309; the hook suites wait for #306/#310), each an isolated session on the install at `$TAKX_HOME`, with output fit for a public log. `--out` keeps the sessions' output (default: a temp dir, removed; never upload it). See "TAKX in CI". |
| `x-host-window.py` | Keeps a never-mapped window open on the owner's display for the session's Xephyr to draw into (#126; needs only python3 and libX11). |
| `x-settings.py [--dpi 192] [--window-scale 2] [--font 'Ubuntu Sans 11']` | Serves GNOME's XSETTINGS (`Xft/DPI`, `Gdk/WindowScalingFactor`, `Gtk/FontName`) on a session's private display, for HiDPI checks (`--checks ui-scale`, #155; below). Only inside a session's `--hand-over` command, never on the owner's display. |
| `generate-icons.py` | No arguments. Draws the takx-reactive icon (the same mark as atak-reactive's) for the example plugin (`example/src/main/resources/icons/`) and the scaffold (`cli/src/templates/plugin/src/main/resources/icons/`): 128 px for `@PluginSpecification`, 32 px for the panel's tab. |
| `check-local-consumer.sh [--example] [--out DIR]` | Builds a plugin outside the repo against the artifacts `./gradlew publishToMavenLocal` installed (#71), with the Gradle plugin, which bundles and relocates the runtime and bridge (#308), and checks the jar; `$MAVEN_REPO_LOCAL` names another local repository. `--example` builds the example plugin that way (an installable jar in `DIR/build/libs`). `--out` is where the scratch project goes (new or empty; default a temp dir). |
| `check-license.sh [--warn]` | The license publish gate (#100, per component since #109): exits 1 while any component in `license.txt` (`java=`, `sdk=`, `cli=`) is `PENDING`, or the POMs, package.json, the licence texts (`LICENSE`, `sdk/LICENSE`, `cli/LICENSE`), npm tarballs or jars (bridge, runtime, example) disagree with it; `--warn` prints the problems and exits 0. CI runs it strictly. `test-check-license.sh` tests it, the Gradle publish guard and the npm hooks, on the checkout and on copies switched to `PENDING` or broken. |
| `set-license.sh` | `set-license.sh <java\|sdk\|cli> <id>`: checks the id (`license-ids.json`), rewrites that line of `license.txt` and, for `sdk`/`cli`, the `license` field of that package.json and lockfile, setting `"private": true` while `PENDING` (removed for a real id). Put the licence text in its file yourself. |
| `license-pack.mjs` | The licence rules: `valid` (`license.txt`: every component once, each `PENDING` or a key of `license-ids.json`), `valid-id`, `get <component>`, `text <id> <file>` (the file is that licence's text). Also the npm `prepack`/`prepublishOnly` hook for `sdk/` and `cli/`: checks the package's own `LICENSE`, and refuses `npm publish` unless its licence is real. |
| `license-ids.json` | The SPDX ids a component may use, each with the URL the POM carries and the phrases its text must contain; read by `build.gradle` and `license-pack.mjs`. |
| `check-release.sh [--root DIR] [CHECK\|GROUP ...]`, `--semver VALUE` | The release-readiness check (#101): `version.txt` against both packages and lockfiles, the built SDK/CLI/bridge/runtime/example stamps, a non-local `init` scaffold's coordinates against what the build publishes, and the npm tarballs' contents. `--root` checks another tree (the tests' fixture copies); `--semver VALUE` only checks VALUE against the version rule and exits (`publish.yml`'s `version` input). See below. `test/check-release.test.sh` makes every check fail on a fixture. |
| `publish-maven.sh` | The Maven Central half of `publish.yml` (#104): `stage [--dir DIR] [--commit SHA]` (publishToMavenLocal into `DIR`, default `build/staging-deploy`, POMs carrying the commit), `sign [--dir DIR] [--throwaway]` (gpg, `.asc`/`.md5`/`.sha1`/`.sha256`/`.sha512`; `--throwaway` for dry runs, else the key from `$SIGNING_KEY`/`$SIGNING_PASSWORD`), `verify [--dir DIR] [--unsigned] [--strict] [--commit SHA]` (Central's offline rules; `--unsigned` skips the signature and checksum checks, `--strict` makes a `PENDING` licence or a missing or other scm tag an error), `upload [--dir DIR] --commit SHA --dry-run\|--publish [--manual]` (Central Portal API; `--manual` stops at `VALIDATED` for the owner to press Publish), `wait-central [--timeout MINUTES]`, `published-commit [--version V]` (for resuming). The bundle holds the bridge, both runtimes, the Gradle plugin and its plugin marker (POM-only, one dependency on the plugin; #268). See `docs/releasing.md`. |
| `publish-coords.sh [--root DIR]` | The coordinates the build publishes, read from `*/build.gradle` (`artifactId = '<literal>'` lines, and a `gradlePlugin` `id = '<literal>'` for each plugin marker): `<kind> <groupId> <artifactId> [<plugin artifactId>]` per line, kind `jar`, `gradle-plugin` or `marker` (#268). `publish-maven.sh`, `check-release.sh` and `publish-release-assets.sh` all read it. |
| `publish-release-assets.sh` | The GitHub release's files (#148): `collect --out DIR [--mode fresh\|resume-npm] [--staging DIR] [--npm DIR] [--version V]` puts the jars under the names TAKX needs (`plugin.takx-reactive-runtime-<v>.jar`, `plugin.takx-reactive-runtime-<v>-dev.jar`, `takx-bridge-<v>.jar`) beside the npm tarballs and writes `SHA256SUMS`; fresh takes the staged bytes uploaded to Central (`--staging`, default `build/staging-deploy`; the tarballs from `--npm`, default `build/npm`), resume-npm downloads Central's jars and checks its checksums. `names` prints the Maven file → release asset mapping. `runtime-sha256 [--mode fresh\|resume-npm] [--staging DIR] [--version V]` prints the sha256 of `takx-runtime-<v>.jar` (the staged jar, or Central's in resume-npm, never a rebuild) (the 0.2 CLI's `install-runtime` pin, #182; since 0.3 the CLI pins the JavaFX host instead, #307). Tested in `test/publish.test.sh`. |
| `publish-plan.sh plan\|check` | `publish.yml`'s run plan (#104): `plan` validates every dispatch input and writes only safe outputs; `check` re-derives the plan in every later job and refuses outputs that differ. `test/publish-plan.test.sh` feeds it injection payloads. |
| `publish-npm.sh` | The npm half of `publish.yml` (#104): `pack [--out DIR]` both packages into `build/npm/` (or `DIR`), `publish --dry-run\|--publish [--out DIR]` those tarballs (SDK first; refuses PENDING/`private`/a reused version, skips a version npm already has from the same tarball). `test/publish.test.sh` tests both scripts against fixtures and a local fake registry (`test/fake-registry.mjs`). |
| `windows-smoke.ps1` | The Windows smoke test (#107, #113), for the owner on a Windows machine with TAKX: backs up `<TAKX>\plugins`, installs the runtime and example jars, runs the example's Test page headlessly on a throw-away ProjectData, puts `plugins\` back byte for byte, and gives a verdict with this script's results folder, `summary.json` fields and exit codes. Instructions: `docs/windows-smoke-test.md`. |
| `test/windows-smoke.test.ps1`, `test/fake-takx.cs`, `test/send-ctrl-c.cs` | Test `windows-smoke.ps1`: its verdict rules on made-up results (any OS), and on Windows every outcome end to end against a fake `TAKX.exe` (CI: `windows-smoke-kit`, Windows PowerShell 5.1 and PowerShell 7). |
| `probe/` | A tiny app plugin that implements the results channel, used to test `takx-session.sh` itself. `probe/build.sh` builds it with plain `javac`; `probe/selftest.sh [scenario...]` (default all) runs the scenarios below against the real TAKX. |
| `test/*.test.sh` | No-TAKX tests of the scripts, each run by CI and with no arguments: `check-release`, `check-fresh` (`fixtures/arsenal-shaped/check-fresh.sh` and `source-hash.sh`, #209), `download-takx-jar`, `publish`, `publish-plan`, `takx-ci-install`, `takx-session-display` (the private display stage, with a stub Xvfb, #126, #241), `takx-session-isolated`, `takx-session-owner-plugins`, `takx-session-owner-start`. |

## takx-session.sh

```sh
# Run the plugin under test headlessly and get a verdict:
scripts/takx-session.sh \
  --jar path/to/plugin.myplugin-0.1.0.jar \
  --app 'my.plugin.family/My App Plugin' \
  --expect my-plugin \
  [--checks all] [--cmd 'extra test command'] [--cap 600] [--runs 2]

# Hand TAKX to a command (the CLI under test), on a throw-away ProjectData (#78):
scripts/takx-session.sh --hand-over 'takx-reactive build --install --yes --start' [--expect my-plugin]

# Use TAKX by hand without agents interfering (owner):
scripts/takx-session.sh --hold

# Run beside the owner's TAKX, in parallel with other sessions, on a copy of the install (#150):
scripts/takx-session.sh --isolated --jar path/to/plugin.myplugin-0.1.0.jar --app 'my.plugin.family/My App Plugin' --expect my-plugin
```

Prefer `--isolated` (see "Isolated sessions" below): it doesn't stop the owner's TAKX and doesn't wait for the global lock. The steps below are a classic session's.

**Options** (`--help` prints them with their defaults):

| Option | What |
|---|---|
| `--jar PATH` | A jar under test, copied into `plugins/` (with `--isolated`, the copy's) for the session. Repeatable. |
| `--app KEY` | An app plugin to start without clicking, `<family>/<type>`. Repeatable. |
| `--app-mode start\|background` | How those apps start: `start` (default), or `background` (no Plugins panel entry). |
| `--expect ID` | Wait for `<out>/results/ID.json` (`[A-Za-z0-9._-]+`). Repeatable; at least one, unless the session is `--cmd`-only with no `--app` or a `--hand-over` with no `--app`. |
| `--checks NAME` | The check set, passed to plugins as `TAKX_REACTIVE_CHECKS` (default `all`). |
| `--cmd 'COMMAND'` | Run `COMMAND` (`bash -c`) once TAKX is ready; output in `<out>/cmd.out`. |
| `--cap SECONDS` | The session cap, lock acquired to cleanup start (default 600; `TAKX_SESSION_CAP`). |
| `--lock-wait SECONDS` | How long to wait for the lock, or with `--isolated` a slot and memory (default 1800; `TAKX_LOCK_WAIT`). |
| `--ready-pattern RE` | The `takx.log` line that means TAKX is ready (default `Loaded core services`). |
| `--out DIR` | The output directory, new or empty (default `/tmp/takx-reactive-sessions/<UTC time>-<pid>`). |
| `--keep-data` | Keep the throw-away ProjectData in `<out>/takx-data`. |
| `--runs N` | Start TAKX N times (1–5) on the same ProjectData ("Several TAKX runs"). |
| `--restore auto\|always\|never` | Restart the owner's TAKX afterwards: if one was running (default), always, or never. Classic sessions only. |
| `--hand-over 'CMD'` | Hand TAKX to `CMD` instead of starting it ("Handing TAKX to a command"). Not with `--cmd` or `--runs`. |
| `--isolated` | Run on a copy of the install beside the owner's TAKX ("Isolated sessions"). Not with `--hold` or `--restore`. |
| `--hold` | Owner only: take the lock and start the owner's TAKX for manual use ("--hold"). |

Environment knobs are named where they apply below (`TAKX_SESSION_SLOTS`, `TAKX_SESSION_DISPLAY`, `TAKX_DISPLAY_START_WAIT`, `TAKX_SYSTEMD_RUN`, ...). Exit codes: "Exit codes" below.

A session:

1. Takes `flock -w 1800 /tmp/takx-reactive.lock`. On timeout it exits 4 without touching TAKX. While waiting it prints who holds the lock (`/tmp/takx-reactive.state/holder`).
2. Stops any running TAKX (a JVM of the current user whose command line has `Main_TAKX`; one carrying the CLI test kit's marker `-Dtakx.reactive.fake=…` is skipped unless its executable is under `$TAKX_HOME`, so a fake TAKX from a CLI test running in parallel is never taken for, or stopped as, the real one, and anything running from the real install always counts; #78): SIGTERM, up to 30 s, then SIGKILL. Stopping a TAKX the session didn't start prints a warning, since it may be the owner's. (A clean stop takes 1–3 s. The script starts TAKX with SIGINT/SIGTERM/SIGHUP reset to their defaults: a JVM started with SIGTERM ignored never installs its SIGTERM handler and can then only be SIGKILLed.)
3. Records `/opt/TAKX/plugins` and sets the owner's own jars aside, so the session's TAKX runs on `takx-baseline.txt` plus the jars under test (#244):
   - First, what an earlier session that was killed (SIGKILL) set aside is put back (as in step 7). Then every jar in `plugins/` is recorded, with its name, size, mtime and sha256, in `~/.local/state/takx-reactive/owner-plugins/listing` (also `<out>/plugins-before.txt`). The record is written to a temp dir and renamed into place before anything moves. It is on disk next to the jars set aside, and so is the list of jars under test (`~/.local/state/takx-reactive/installed`). Neither is in `/tmp`, which a reboot empties. A session refuses to start (exit 5) while a `quarantine/*-owner-plugins-*` dir holds jars and has no record (see "Plugins not put back").
   - Every jar not in the baseline (the owner's own: other plugins, an installed runtime) is moved to `~/.local/state/takx-reactive/quarantine/<time>-owner-plugins-<pid>/`. It is never deleted, and it is put back in step 7.
   - A missing or changed stock jar is exit 5. A jar recorded in `installed` (a jar under test) that a session left without a record is removed.
4. Copies the `--jar`s in and starts `/opt/TAKX/TAKX` on the session's **private X display** (see "The private display"; not the owner's desktop), on a **fresh, throw-away ProjectData** in the output directory (`-J-Dprojectdata.dir=<out>/takx-data`), with the `--app`s set to auto-start (see below). The owner's ProjectData and preference files are not used; they are backed up anyway and put back if anything changed them.
5. Waits until `takx.log` shows `--ready-pattern` (default `Loaded core services`; app plugins start right after it), runs `--cmd` (`bash -c`, own process group), then waits for every `--expect`ed results file. Whatever `--cmd` leaves running in its process group after it exits is killed (SIGTERM, then SIGKILL after 5 s) and logged before the next run's TAKX restart, a retry, or cleanup (#121); the session's TAKX is never signalled by this.
6. With `--runs N`, repeats 4–5 N−1 more times on the same ProjectData (see "Several TAKX runs" below).
7. Stops TAKX, stops the private display, collects logs, and puts `plugins/` back as recorded in step 3. The jars under test are removed, any other jar that wasn't there is moved to `quarantine/<time>/`, and the owner's jars are moved back (the same files, so the same names, bytes and mtimes). Then the listing must equal the record (`<out>/plugins-after.txt`); only then is the record removed. If it doesn't match, the session warns `PLUGINS NOT RESTORED` with the difference, exits 5, keeps the record and what is still set aside, and doesn't restart the owner's TAKX (`ownerRestart: "pending"`). The next session, `--hold` or a waiter tries again, and none of them starts the owner's TAKX with a different plugin set (see "Plugins not put back" below). Then it deletes the throw-away ProjectData (`--keep-data` keeps it), and restarts the owner's TAKX if one was running when the session started (`--restore auto|always|never`). If another session is already waiting for the lock, the restart is left to the last waiting session, so TAKX isn't restarted only to be stopped again.

The "owner's TAKX must be restarted" fact is kept on disk, not only in the script's memory: `/tmp/takx-reactive.state/owner-pending` is created before a session stops a TAKX it didn't start, and removed only after the owner's TAKX has been restarted. Every later session (and `--hold`) honours it, so a session that is SIGKILLed, or a waiting session that dies, can't leave the owner without TAKX for good. A waiter that times out or is interrupted also restarts it itself if the lock happens to be free by then. `--restore never` leaves the marker for a later session. Every start of the owner's TAKX (this restart, `--hold`, a waiter giving up) first puts back what a session set aside (step 7) and is refused unless `plugins/` then matches its record from before the session, the stock jars are intact, and no TAKX is running. Without a record, the owner's own jars are left where they are; only jars under test recorded in `installed` are removed. A refused restart leaves the marker for the next session.

**A session killed mid-run** (SIGKILL) leaves the record and the jars it set aside. Its watchdog only stops the private display. The next classic session, `--hold`, or a waiter that restarts the owner's TAKX puts `plugins/` back from the record first, the same way as step 7, also after a reboot. The jars under test go, the owner's jars come back and the listing is checked. Only then does the owner's TAKX start.

One difference from step 7: a recovery finds jars that neither the record nor `installed` explains. Either the killed session's `--cmd` dropped them into `plugins/`, or the owner installed or upgraded a plugin by hand after the kill. The recovery tells them apart by **when the jar last changed** (#249):
- While a session has the owner's jars set aside, a heartbeat process (its own session, so a SIGKILL of the script's process group doesn't stop it) touches `owner-plugins/heartbeat` every 5 s (`TAKX_HEARTBEAT_SECS`, recorded in `owner-plugins/heartbeat-secs`). It checks that the script is still the same process right before each touch, so once the script is killed it touches nothing more and exits. While the session waits, it also touches the heartbeat itself and restarts the heartbeat process if that died early.
- In a recovery, a jar whose **ctime** is later than the last heartbeat plus two intervals plus a margin of 60 s (70 s in all; `TAKX_HEARTBEAT_MARGIN`, recorded in `owner-plugins/heartbeat-margin`) changed after the kill: it is the owner's. The margin is there because the likeliest cause of a SIGKILL is memory pressure, which can stall the heartbeat for a while before the kill; a `--cmd`'s jar written then must not pass for the owner's. A jar that wasn't there at the start is kept; an owner's jar whose bytes changed is taken as the owner's new version and kept, and the old copy goes to `quarantine/<time>/`. Both are warned about and count as expected in the check.
- Any other such jar changed while the killed session ran: it is taken as its `--cmd`'s doing and goes to `quarantine/<time>/`, as in step 7, and the owner's copy is put back. The warning names the quarantine dir; if it was in fact the owner's (installed within about 70 s of the kill), move it back by hand. The two mistakes don't cost the same: a late owner's jar is only quarantined, while a `--cmd`'s jar kept would be loaded by the owner's TAKX.
- ctime, not mtime: `cp -p`, `mv`, `rsync -t` and `unzip` keep an old mtime, but the kernel sets ctime on every write and rename, and nothing sets it back. A record without a heartbeat (taken by a script from before #249) keeps no unknown or changed jar.
- Nothing is deleted either way. Not covered: a `--cmd` that keeps running after its session was SIGKILLed (it runs in its own process group) and writes into `plugins/` after the window; its jar is taken as the owner's.

In a session's own cleanup, such a jar came from its run (a `--cmd`, a hand-over command). It goes to `quarantine/<time>/`, and the owner's copy is put back.

**Plugins not put back.** If `plugins/` can't be made to match its record (for example, a jar was changed while it was set aside), the log lists the difference (`< expected`, `> now`: sha256, size, mtime, name). Every later session and `--hold` exit 5, and the owner's TAKX stays stopped until it is fixed. To fix it:
1. Run `flock /tmp/takx-reactive.lock bash`. This holds the lock for as long as that shell runs.
2. In that shell, put the jars back as listed in `~/.local/state/takx-reactive/owner-plugins/listing`, from `quarantine/<time>-owner-plugins-<pid>/` (or from wherever you have them).
3. Run `rm -r ~/.local/state/takx-reactive/owner-plugins`, then `exit`.
4. Run `--hold` or any session.

The same refusal comes when a `quarantine/<time>-owner-plugins-<pid>/` dir still holds jars but its record is gone (deleted by hand). Then `plugins/` may still hold jars under test. Fix it the same way: in the `flock … bash` shell, remove any jar under test from `/opt/TAKX/plugins/`, move the jars from that dir back, `rmdir` it, then `exit`. Both warnings print the command.

**The owner's TAKX runs in a systemd user unit of its own (#233)**, never as a child of the session. Every start of it (this restart, `--hold`, a waiter giving up; all go through `launch_takx owner`) runs `systemd-run --user --collect --unit=takx-owner-<UTC time>-<pid>` with the install as the working directory and only the owner's `DISPLAY` and `XAUTHORITY` (and `GDK_SCALE`/`GDK_DPI_SCALE`, if set). A TAKX started as the session's child lived in the caller's cgroup (an agent's tmux scope, a terminal's), and systemd stops every process in a cgroup when it stops it: on 2026-12-17 an OOM kill in the agents' tmux scope took the owner's TAKX down with it. Where `systemd-run --user` can't be used (not installed, no user bus, or `TAKX_SYSTEMD_RUN=off`), the session warns (`Falling back to setsid: ...`) and starts it with `setsid` as before, which leaves it in the caller's cgroup. It falls back only on a quick, clear failure: systemd-run fails at once and the user manager has no such unit (`systemctl --user show -p LoadState`: `not-found`, or no bus to ask). A systemd-run that doesn't answer within `TAKX_SYSTEMD_RUN_TIMEOUT` (20) seconds, or a failure while the unit exists or can't be looked up, may still start TAKX late, so the session starts nothing else and waits for that unit's TAKX as for any start (30 s; if none appears, the restart fails and `owner-pending` stays): never two of the owner's TAKX. Stopping it is unchanged (SIGTERM to the recorded pid after the usual identity checks; the unit ends with it and is collected), and `/tmp/takx-reactive.state/takx` records its pid as `owner` as before. `summary.json`'s `ownerStart` names the unit (`takx-owner-….service`), `setsid`, or `null` when the session didn't start the owner's TAKX; `systemctl --user status 'takx-owner-*'` shows it. `TAKX_SYSTEMD_RUN` names another `systemd-run` (the tests use a stub). A session's own TAKX (classic or isolated) is still started as its child, so the session's cleanup and watchdogs own it. Tests: `scripts/test/takx-session-owner-start.test.sh` (CI).

A session needs at least one `--expect` (only a `--cmd`-only session with no `--app` may omit it), and `--out` must be a new or empty directory; `results/` is emptied before TAKX starts. Both rules stop an old or missing results file from turning into a pass.

Every session is capped at 10 minutes (`--cap`, env `TAKX_SESSION_CAP`), from taking the lock to the start of cleanup. On the cap, on any error, on Ctrl-C/SIGTERM/SIGHUP (trap) and on normal exit, step 7 runs. If the script itself is killed with SIGKILL, the kernel drops the lock (TAKX and the test command are started with the lock fd closed, so they can't keep it), and the next session stops the leftover TAKX and removes the leftover jars (it recognises them from `~/.local/state/takx-reactive/installed`) and puts the owner's jars back from the record (see "A session killed mid-run").

### Isolated sessions (`--isolated`, #150)

A classic session has the install to itself: it takes the global lock, stops the owner's TAKX and restarts it afterwards, so TAKX checks run one at a time. `--isolated` runs beside the owner's TAKX instead, on its own copy of the install, and up to `TAKX_SESSION_SLOTS` (default 3) isolated sessions run at once. Why, and how the slot count was measured: #150.

```sh
scripts/takx-session.sh --isolated --jar runtime.jar --jar example.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example [--runs 2] [--cmd '...']
scripts/takx-session.sh --isolated --hand-over 'cd my-plugin && npx takx-reactive build --install --yes --start' [--expect my-plugin]
```

1. **A slot, not the lock.** The session takes the first free slot (`flock` on `/tmp/takx-reactive.slots/<n>.lock`, `TAKX_SLOTS_DIR`), waiting up to `--lock-wait` (exit 4 on timeout, TAKX untouched). It never takes or waits for `/tmp/takx-reactive.lock`. Then it waits (also up to `--lock-wait`) for memory (below); the cap starts after that.
   **The memory gate**, checked here and again before every TAKX start (each `--runs` run, the retry after a lost display): `MemAvailable`, less what every isolated TAKX already running (any slot) may still grow by (`TAKX_ISOLATED_PEAK_MB`, 3584, the measured peak, less its current RSS), must cover a new TAKX's peak plus `TAKX_ISOLATED_HEADROOM_MB` (1024), and memory pressure (`/proc/pressure/memory`, `some avg10`) must be under `TAKX_ISOLATED_MAX_PSI` (10) %. So a TAKX that has just started counts at its peak, and the owner's TAKX isn't pushed into swap. Before a TAKX start the session holds `<slots dir>/start.lock` until the new JVM is up, so two sessions never count the same room. A `--hand-over` command starts its TAKX itself, so before it runs the session takes the same gate and reserves a TAKX's peak for its slot (`<slots dir>/<n>.reserved`) until the command ends: other sessions' gates count it in full while that slot has no TAKX running, and by its RSS once one runs. A start that waits past the cap ends the session with exit 4. When memory is short, fewer than three sessions run, and the rest wait. **What the gate doesn't cover (#233):** it is checked when an isolated TAKX starts, so it can't stop memory that other processes take afterwards. On 2026-12-17 the global OOM killer fired with no isolated TAKX running at all: a `:runtime:test` JVM (`-Xmx512m`) had grown to 12 GB of native memory, beside the agents, a browser and the owner's TAKX, with swap full. Run heavy jobs (Gradle, test suites) in a memory-capped scope of their own, `systemd-run --user --scope --collect -p MemoryMax=6G -p MemorySwapMax=0 -- ./gradlew --no-daemon ...`: a runaway is then killed inside its own scope, and nothing else on the machine is stopped with it.
2. **Leftovers.** A TAKX an earlier session in the slot left running (found by the slot's marker, below) is stopped, its private display reaped from the slot's record (with the usual identity checks), its work dir removed. Then every other slot whose lock is free right now (no session or watchdog holds it) is swept the same way, so a leftover in a slot nobody takes doesn't keep running beside the owner's TAKX.
3. **A slot watchdog** starts, in its own session, holding the slot's lock. If the script is SIGKILLed it stops the slot's TAKX (SIGTERM, SIGKILL after 30 s), removes the work dir and only then exits, freeing the slot. The private display has its own watchdog, as in a classic session.
4. **The private display**, as in a classic session, one per slot (Xvfb, else Xephyr in a never-mapped window).
5. **The owner's side is recorded** in `<out>/isolated/before/`: `/tmp/jcommoncommo` (every file's sha256 and mtime), the other native caches TAKX shares (`/tmp/takkernel`, `/tmp/jogamp_*`, `/tmp/jSerialComm`, `~/.javacpp`), the owner's preference files (sha256) and ProjectData (names, sizes, mtimes), `~/.java` and `~/.openjfx`, the install (sha256) and its `plugins/`, and the classic TAKX processes running.
6. **The copy**, in `/tmp/takx-reactive.slots/<n>/work/takx` (tar of the install, ~0.6 s): everything but the top-level logs and crash dumps, `nodeUUID.txt` (the owner's node identity) and `plugins/`, which gets only the baseline jars (sha256-checked against `takx-baseline.txt`; a missing or changed one is exit 5) and the `--jar`s. A classic session's jars under test in `/opt/TAKX/plugins` never get in. Its `*.vmoptions` set `-Xmx` (`TAKX_ISOLATED_XMX`, default `3g`), the session's throw-away ProjectData, `-Duser.home` and `-Djava.io.tmpdir` (in the work dir) and the marker `-Dtakx.reactive.isolated=<slot dir>`; never `-Dinstance`. Its `.install4j/pref_jre.cfg` names a JVM wrapper in the work dir instead of `/opt/TAKX/jre`.
7. **The runs**, `--cmd` and the results channel as in a classic session (`--runs`, retries after a lost display, thread dumps, the cap). The throw-away ProjectData (`<out>/takx-data`) is seeded with the `--app` auto-start entries as usual, and with every one of TAKX's default network inputs and outputs **disabled**: CoT on TCP/UDP 4242 and 8087, SA multicast 6969 and the rest are fixed ports the owner's TAKX listens on too. TAKX runs from the copy with `HOME`, `TMPDIR` and the XDG dirs in the work dir, `INSTALL4J_NO_DB=true`, `GSETTINGS_BACKEND=memory`, `NO_AT_BRIDGE=1`, `oom_score_adj` 1000 (the OOM killer takes it before the owner's TAKX), and an argv[0] of `.../jre/bin/java-takx-isolated`. `--cmd` also gets `TAKX_HOME` (the copy) and `TAKX_REACTIVE_ISOLATED=<slot>`; TAKX's log is the copy's `takx.log`.
8. **After each run**, while TAKX is still up, the session looks at the process itself (`<out>/isolated/takx-<pid>.txt`). Each of these is a **violation**: its last `-Dprojectdata.dir`, `-Duser.home` or `-Djava.io.tmpdir` not the session's, no slot marker, `HOME` or `TMPDIR` in its environment not the work dir's, its executable or working directory outside the copy (`checks.takx-settings`: `own` or `NOT-OWN`); a file it maps or holds open for writing in the install, the owner's ProjectData or home, or a shared temp dir (per-pid JVM files aside); a fixed TAKX port it listens on. These checks are what fails a session whose TAKX leaks onto the owner's side.
9. **Cleanup**, on every exit path: the command's leftovers killed, TAKX stopped, the display stopped, logs collected, then the owner's side compared with step 5 (`<out>/isolated/after/`, a `<name>.diff` for each change). The work dir (copy, home, tmpdir; listed in `<out>/isolated/private-dirs.txt`) and the throw-away ProjectData are removed, the slot watchdog stopped, the slot freed. Nothing of the owner's is restored or restarted, and `--restore` is refused.

**Classic and isolated sessions at the same time.** They don't wait for each other. A classic session's process pattern doesn't match an isolated TAKX (renamed argv[0]; the marker is skipped too), so it never stops one, takes it for the owner's, or SIGKILLs it in a hand-over, and that holds for older copies of this script as well. An isolated TAKX shares no file, port or lock with the owner's, so a classic session stopping and restarting the owner's TAKX doesn't touch it. While an isolated session runs, it notes every 5 s whether the global lock is held (from `/proc/locks`, without taking it) and which classic TAKX run. A change on the owner's side that this explains is logged and reported, not failed: a classic TAKX start rewrites `/tmp/jcommoncommo`; the owner's TAKX writes its ProjectData, preferences and WebView storage; a classic session installs jars in `plugins/`. Any other change is a violation. **While the owner's TAKX runs, the before/after checks of the owner's ProjectData, preferences, `~/.java`/`~/.openjfx` and the native caches can only report, never fail**: the owner's TAKX may be what changed them. They fail a session only when no classic TAKX ran during it. What fails a leaking session beside the owner's TAKX is step 8. `/tmp/jcommoncommo` is different: only a TAKX start rewrites it, so it fails unless a classic TAKX started during the session.

**Verdict.** As for a classic session, plus: every violation fails the session (exit 1), whatever the results said. The summary line adds `isolated=slot<n>/<N>` and, if any, `ISOLATION-VIOLATIONS=<k>` and `OWNER-TAKX-EXITED` (a classic TAKX that was running exited with no classic session to explain it: a warning, with its crash log if it left one). `summary.json` adds `isolated` (`null` for a classic session):

```json
{"slot": 2, "slots": 3, "slotDir": "/tmp/takx-reactive.slots/2", "takxHome": "/tmp/takx-reactive.slots/2/work/takx", "xmx": "3g", "copySeconds": 0.6,
 "classicTakx": {"atStart": [4022635], "atEnd": [4022635], "exitedUnexplained": []},
 "classicActivity": {"lockHeld": false, "takxRan": true, "takxStarted": false},
 "checks": {"jcommoncommo": "unchanged", "owner-natives": "unchanged", "owner-prefs": "unchanged", "owner-projectdata": "changed-while-a-classic-takx-ran",
            "owner-java": "unchanged", "install": "unchanged", "install-plugins": "unchanged"},
 "sharedFiles": [], "fixedPorts": [], "violations": []}
```

`takx-settings` is `own` or `NOT-OWN` (step 8). Every other check is `unchanged`, `changed-<what explains it>` (`by-a-classic-takx-start`, `while-a-classic-takx-ran`, `by-a-classic-session`) or `CHANGED` (a violation). `baselineRestored` is `true` (the install's `plugins/` is never touched) and the summary line says `baseline=untouched(isolated)`.

**`--isolated --hand-over`.** The command gets `TAKX_HOME` = the copy, `INSTALL4J_JAVA_HOME_OVERRIDE` (the JVM wrapper), `INSTALL4J_NO_DB=true`, `TAKX_REACTIVE_ISOLATED` and the rest of the contract below, with its own `HOME` and caches. A TAKX it starts from the copy runs isolated (the wrapper sets the environment again); the CLI (`build --install`, `dev`) recognises it by its renamed argv[0] under the `TAKX_HOME` it was given (`<copy>/jre/bin/java-takx-isolated`), never a TAKX of another install, so it stops and starts it as on a normal install. Checked for real with `build --install --yes --start`, then a second `build --install --yes --force` that stopped, reinstalled and restarted it (#150). One it starts from the copy on another ProjectData, or from anywhere but the copy (it carries this session's `TAKX_SESSION_DIR`, which the owner's TAKX never does), is SIGKILLed at once and fails the session. Nothing is snapshotted or put back: what the command changes is the copy. `summary.json`'s `handover.ownerProjectData` is the isolated check's value.

**Not covered:** in `--isolated --hand-over`, a command writing the owner's ProjectData while the owner's TAKX runs (reported as `changed-while-a-classic-takx-ran`, since the owner's TAKX writes there too; use the classic hand-over to prove a CLI never touches it); a classic hand-over that edits `/opt/TAKX` while an isolated session copies it (warned about), what a SIGKILLed session's `--cmd` left running (as in classic sessions), and the owner installing a plugin by hand during an isolated session (a violation: nothing classic explains it). An isolated TAKX has no network inputs or outputs; a test of CoT over the network needs a classic session.

| Variable | Default | |
|---|---|---|
| `TAKX_SESSION_SLOTS` | 3 | Slots (1-16), the most that run at once. Three isolated TAKX of ~3.5 GB each fit beside the owner's TAKX here; the memory gate lets fewer start when memory is short. |
| `TAKX_SLOTS_DIR` | `/tmp/takx-reactive.slots` | Slot locks and directories. Must belong to the current user and not be a symlink. Made canonical (`realpath -m`) when a slot is taken, so a relative path or a trailing slash works. |
| `TAKX_ISOLATED_XMX` | `3g` | The copy's `-Xmx` (the install's is 23 GB). |
| `TAKX_ISOLATED_PEAK_MB` | 3584 | The memory an isolated TAKX may grow to; reserved for each one running, and needed for a new one. |
| `TAKX_ISOLATED_HEADROOM_MB` | 1024 | Memory that must stay available on top, for the owner. |
| `TAKX_ISOLATED_MAX_PSI` | 10 | A TAKX starts only while memory pressure (PSI `some avg10`, %) is below this. |
| `TAKX_SYSTEMD_RUN` | `systemd-run` | What starts the owner's TAKX in its own user unit (#233); `off` uses `setsid` (with a warning). Classic sessions only. |
| `TAKX_SYSTEMD_RUN_TIMEOUT` | 20 | Seconds systemd-run may take; after that the unit is waited for, never started another way. |

### When TAKX is stuck: thread dumps, partial results, external stops (#41)

Before the script stops a TAKX that may be stuck, it saves a **thread dump** of it to `<out>/threads-<n>.txt`, with the last 300 lines of the session's `takx.log` next to it (`threads-<n>.takx-tail.log`, `TAKX_DUMP_LOG_LINES`), and logs where the EDT and the JavaFX thread are (state, what they wait on, top frames) in `session.log`. It does this when:

- results are missing at the cap (`--cap`), or the cap is hit while `--cmd` runs;
- TAKX doesn't show `--ready-pattern` within 180 s (or the cap) of starting, so a TAKX that hangs on startup leaves a dump too;
- a plugin asks for one by logging a line containing `[takx-session:thread-dump]` (the reason follows the marker). The example does when its panel doesn't dock within 30 s and when its watchdog finds a check stuck (below). The script answers within ~0.5 s, while TAKX still runs, including when the plugin writes its results right after asking.

At most 6 dumps per session (`TAKX_MAX_DUMPS`). TAKX's bundled JRE has no JDK tools, so the dump is taken with `jcmd <pid> Thread.print -l` from `TAKX_JDK_HOME/bin` or `PATH` (any JDK 17 or newer can attach to TAKX's JVM 17), else `jstack -l`, else by sending SIGQUIT and copying what the JVM prints to its stdout (`launcher.out`). `TAKX_DUMP_VIA=sigquit` forces the fallback (selftest). Unlike the JVM's own deadlock detection, these dumps show class initialisation waits (`waiting on the Class initialization monitor for ...`), which is what #41's hang was.

**Partial results.** A plugin may keep `<results dir>/<id>.json.partial` up to date with the checks it has finished (same shape as the results file). If `<id>.json` never arrives, the script evaluates the partial file instead of losing it: its checks are logged as `<id>(partial)` and counted (a `fail` in it gives exit 1), and the results still count as missing (exit 2 otherwise). The example rewrites its partial file after every check and removes it once its results are written.

**External stops.** The script only ever stops TAKX in `stop_takx`, which logs it. If the session's TAKX exits while the script waits for it and its log shows TAKX's `SIGTERM handler`, something else stopped it (a `kill`/`pkill` from a terminal, another tool): the session logs a warning saying so, and `summary.json` has `externalStop: true`. A TAKX started outside the session while it runs (for example from the desktop menu, which uses the same `plugins/` with the jars under test) is warned about too. The lock can't stop a person or another program from signalling TAKX; to use TAKX by hand, take the lock with `--hold`.

### The private display (#126)

**Install Xvfb on the TAKX machine: `sudo apt install xvfb`.**

Sessions used to start and stop TAKX on the owner's desktop (`$DISPLAY`) many times an hour. The owner's gnome-shell crashed during sessions (2026-11-30, twice: a mutter assertion when a window that had the focus was unmanaged, `meta_window_unmanage: assertion failed: (window->display->focus_window != window)`, signal 6), and each crash killed the owner's TAKX and ended their desktop session. So the session's own TAKX now runs on an X server the session starts, owns and stops:

| `TAKX_SESSION_DISPLAY` | Backend |
|---|---|
| `auto` (default) | **Xvfb** if it is on `PATH` (`Xvfb -displayfd … -screen 0 1920x1080x24`): no window anywhere, independent of the desktop. Else **Xephyr** (`-no-host-grab -parent <window> -screen 1920x1080`), nested in the owner's display but drawing into a window that is never mapped (`x-host-window.py`), so the window manager never manages, shows or focuses it. Else the owner's display, with a loud `NO PRIVATE DISPLAY` warning in `session.log` and `backend=real(NO-PRIVATE-DISPLAY)` on the summary line. With `DISPLAY` unset, see below. |
| `xvfb`, `xephyr` | That backend; the owner's display with the same warning if it isn't installed. |
| `real` | The owner's display, as before #126. For debugging; no warning. |

- The server gets the first display number from `:100` up with neither a lock file (`/tmp/.X<n>-lock`) nor a socket, never one the desktop uses (`:0` while it is down, for example), its own cookie (`<out>/private-display/xauthority`), no TCP, and its own process session (a Ctrl-C in the terminal reaches the script, not the server, so cleanup stops TAKX cleanly first). Its log is `<out>/private-display/server.log`.
- **Starting it is bounded** (#241): up to 3 tries, each waiting at most 15 s (`TAKX_DISPLAY_START_WAIT`) and never past the session cap. A try that fails is killed and reaped within seconds, whatever state it is in (only the session's own child is signalled: start time and parent, or start time and command line). If no try starts, the session ends with exit 6 before TAKX is touched, not on the owner's desktop; at the cap, exit 2. Cleanup stops whatever a try left, also with `DISPLAY` unset.
- **`DISPLAY` unset without Xvfb** (#253): Xephyr needs the owner's display as its host and there is no desktop to fall back to, so the session refuses with exit 6 before anything is started or touched: `NO DISPLAY: no private display and DISPLAY is not set (Xvfb is not on PATH, and Xephyr is installed but needs a host display). Install Xvfb (sudo apt install xvfb), or set DISPLAY to the owner's display so Xephyr can run in a never-mapped window.` The same for `TAKX_SESSION_DISPLAY=xephyr` or `real` with `DISPLAY` unset. The session doesn't go looking for the owner's desktop (`:0` and `XAUTHORITY` from gnome-shell's environment): an unset `DISPLAY` is how a caller keeps a session off the desktop, so only a `DISPLAY` set on purpose puts Xephyr's host window there. With Xvfb installed, `DISPLAY` unset works as usual.
- `DISPLAY` and `XAUTHORITY` point at it for everything the session starts: every TAKX run, `--cmd` and the `--hand-over` command (and any TAKX it starts).
- **The owner's TAKX** (the restart at the end of a session, `--hold`, a waiter giving up) always runs on the owner's real display with the owner's `DISPLAY` and `XAUTHORITY`. `--hold` never starts a private display. Every path that would stop the owner's TAKX meaning to start it again checks first that it can (#256): `DISPLAY` set and answering, as the restart needs. Without that, `--hold` (at once, before waiting for the lock, and again once it holds it) and a classic session that will restart the owner's TAKX (`--restore always`, or `auto` with it running or pending) refuse with exit 6 before anything is stopped, started or moved (checked again in the first stop, right before a TAKX the session didn't start is signalled, so one the owner starts after the first check isn't stopped either): `NO OWNER DISPLAY: DISPLAY is not set, so the owner's TAKX could not be started again by --hold. Nothing was stopped or changed; the owner's TAKX is left as it is (exit 6).` Set `DISPLAY` (and `XAUTHORITY`) to the owner's desktop, or use `--isolated`, which never stops the owner's TAKX. A waiter giving up (which stops nothing) logs the same refusal instead of starting it and leaves `owner-pending` for the next session. A classic session that won't restart the owner's TAKX (none running, `--restore never`) isn't affected.
- It is stopped on every exit path: in cleanup after the session's TAKX has stopped (normal end, failure, cap, Ctrl-C, SIGTERM, SIGHUP, lost display). If the script is SIGKILLed, even with its whole process group and even while the private display is still starting, a watchdog in its own process session stops the server and host-window keeper within ~3 s: it starts before the first of them is forked, and each of them records its pid, start time and command line before it execs. If the watchdog dies too, the next session stops the leftovers recorded in `/tmp/takx-reactive.state/private-display`, but only a process whose pid, start time and command line all still match the record: a reused pid is logged and left alone. The same identity check is made immediately before every signal the session sends to its X server, keeper or watchdog (cleanup, a lost-display restart, a failed start), so a pid freed by an exited server is never signalled.
- **Lost display (#59)** detection watches the session's display, i.e. the private one. A private server that dies is a lost display; the one retry starts a new private server (with Xephyr, after the owner's display is back).
- **The owner's desktop** is watched too (X socket, window manager, gnome-shell processes, every ~5 s while the session waits): a change is logged as a warning (`the owner's desktop display :0 changed during the session ...`), with the journal's desktop crash lines in `<out>/owner-display.txt`, and counted in `summary.json`, but it never fails the session. With Xvfb the session's TAKX doesn't notice. With Xephyr, a gnome-shell restart doesn't matter either, but if the owner's X server itself goes away, Xephyr goes with it and that is the session's lost display, retried once as above.
- **The Xephyr limit.** After a crash that tears down the owner's X session (as on 2026-11-30), the desktop comes back only when the owner logs in again, so a session on Xephyr waits `TAKX_DISPLAY_WAIT` (120 s) and ends `DISPLAY-LOST` (exit 6). Exit 6 is an environment failure, not one of the code under test (#59); the log says so, and `summary.json`'s `display.ownerDisplayLost` is `true` (summary line `owner-display-lost(xephyr-host)`). The fix is Xvfb, which doesn't depend on the desktop: `sudo apt install xvfb`.
- `summary.json`'s `display` is `{backend: "xvfb"|"xephyr"|"real", sessionDisplays: [":N", ...], ownerDisplay, ownerDesktopChanges, ownerDisplayLost}`; the summary line adds `backend=<backend>` and `owner-desktop-changed=<n>`.

What remains on the owner's desktop: the session still stops the owner's TAKX at the start and restarts it at the end, and with Xephyr one never-mapped window exists there for the session. Without Xvfb or Xephyr (or with `real`) the old risk is back, hence the warning.

### A lost display (#59)

TAKX needs the X display: the session's private display, or `$DISPLAY` with `TAKX_SESSION_DISPLAY=real` (#126; below, `$DISPLAY` means the display the session's TAKX runs on). If the X server or the desktop shell goes away under it (gnome-shell crashed during PR #58's review and took the X session down), TAKX exits at startup with nearly empty logs. That is not TAKX's failure, so the session reports it on its own and retries once:

- **Fingerprint.** Before every TAKX start the script records the display's state in `session.log`: `x` (`yes`: a client can connect, with `xdpyinfo`, else `xset q`; `no`: the connection fails; `slow`: no answer within 5 s, a stalled server, which never counts as gone), `sock` (inode and nanosecond ctime of `/tmp/.X11-unix/X<n>`: a new X server makes a new socket file; tmpfs reuses inode numbers, hence the ctime), `server` (the process listening on it, from `ss -xlp`), `wm` (the root window's `_NET_SUPPORTING_WM_CHECK` window: a restarted gnome-shell or other window manager makes a new one) and `procs` (the user's gnome-shell/Xwayland/mutter/kwin processes on this display).
- **While TAKX runs**, the X socket is checked every 2 s. Only a socket that vanished or was replaced (the server is really gone) ends the wait early, instead of at the cap. Even then a running `--cmd` is killed only once TAKX has exited. A failed or slow connection probe alone never ends a wait and never kills TAKX or the command: it is logged once (`display :0 probe: slow (same X socket); not acting on a probe alone`). TAKX then either rides out the stall or exits, and an exit is classified as below. A window manager restart alone only logs a warning, since X11 clients survive it.
- **When a run fails before its results** (no JVM, TAKX exits during startup or before its results, no `--ready-pattern`, TAKX exits between runs), the display is watched for up to `TAKX_DISPLAY_SETTLE` (5) seconds. If its socket or server process changed, the connection fails on two probes in a row, every probe times out for `TAKX_DISPLAY_FROZEN` (15) seconds in a row (a frozen or hung X server; a shorter stall doesn't count), or (still answering) its window manager or shell processes changed since the run started, it is a **lost display**: logged as `DISPLAY LOST (...)` with the reason, and the evidence goes to `<out>/display-lost-<n>.txt` (both fingerprints, `xdpyinfo`'s error, the X sockets, X server and shell processes with start times, the journal's desktop crash/restart lines since the run started, TAKX's `error.log` and `launcher.out`). Otherwise the display is logged as unchanged and the failure is TAKX's own, with the same exit code as before (3, or 2 for missing results). A cap hit is never reclassified, but the session records what the display was doing at the cap: `summary.json`'s `displayAtCap` is `ok`, `unresponsive` (a frozen X server) or `gone`, and the summary line adds `display=unresponsive|gone`. Without `xdpyinfo` and `xset` nothing is classified as a lost display.
- **Retry.** After a lost display the session waits up to `TAKX_DISPLAY_WAIT` (120) seconds, and never past the cap, for the display to accept connections 3 s in a row. Then it moves attempt 1's files to `<out>/attempt1/` (results, `cmd*.out`, `launcher.out`, `error.log`, `output.log`), seeds a fresh throw-away ProjectData and starts over from run 1. Plugins and `--cmd` see `TAKX_REACTIVE_ATTEMPT=2`. `plugins/` is not reset in between, the lock stays held, and the cap is the same: it covers both attempts.
- **No retry** (exit 6, `DISPLAY-LOST`) when the display is lost again in attempt 2, doesn't come back in time, or the cap leaves less than `TAKX_RETRY_MIN` (60) seconds. A check that already reported `fail` in attempt 1 (results or partial file) also stops the retry, and a failing check still wins (exit 1). A `--cmd` exit code from a lost attempt doesn't count; the command runs again in the retry.
- **Display gone at the start.** If the owner's `$DISPLAY` doesn't accept connections when the session gets the lock and the backend needs it (Xephyr or the real display; not Xvfb), it waits the same way before touching TAKX, and exits 6 with TAKX untouched if the display doesn't come back.
- **Owner's TAKX.** `launch_takx` refuses to start any TAKX on a display that refuses connections, so the owner's TAKX is never restarted into a dead X session. When the owner's TAKX is due a restart at the end of a session and the display isn't answering (typically after exit 6), cleanup first waits up to `TAKX_OWNER_DISPLAY_WAIT` (60) seconds for it, outside the cap and with the lock still held. Then it restarts the owner's TAKX through the same plugins-guarded `launch_takx owner` (#244). If the display still isn't back, `owner-pending` stays, the summary line says `owner-takx=PENDING`, and the owner's TAKX waits for the next session, a waiter giving up, or `--hold`. `summary.json`'s `ownerRestart` says what happened: `none` (no restart due), `restarted`, `left-to-waiter` or `pending`.

`summary.json` adds `displayLost` (lost displays seen, including one found gone at the start), `attempts` (1 or 2), `displayEvidence` (the `display-lost-<n>.txt` files), `ownerRestart` and `displayAtCap` (`null` unless the cap was hit). The summary line adds `display-lost=<n> attempts=<k>`.

### Several TAKX runs (`--runs N`)

For state that only shows across a TAKX restart (the saved docking layout, `localStorage`, the saved asset-server port), `--runs N` (1–5, default 1) starts TAKX N times in one session:

- Every run uses the session's own throw-away ProjectData (`<out>/takx-data`); TAKX reopens the project the previous run created. The owner's ProjectData is never used, as in a one-run session.
- Between runs the session's TAKX is stopped with SIGTERM, which TAKX handles as a normal exit and saves its project, `Docking.xml` and preferences (checked: a map marker and the docking layout from run 1 are there in run 2). If TAKX has already exited on its own by then, or this stop needs SIGKILL, later runs can't be trusted: the session stops there with exit 3 (a failing check from an earlier run still gives exit 1). Only the stop between runs counts; a SIGKILL in the session's first stop (of a leftover or the owner's TAKX) doesn't.
- `plugins/` is not reset between runs, the lock is held throughout, and `--cap` covers all runs together.
- Each run gets `TAKX_REACTIVE_RUN=<k>` and `TAKX_REACTIVE_RUNS=<N>` (TAKX and `--cmd`), writes its results to `<out>/results/run<k>/`, and runs `--cmd` again (output in `cmd.run<k>.out`).
- Every `--expect` must arrive in **every** run, judged by the same rules as one run; a run that is never reached counts its results as missing. The next run starts only after all of a run's results are in.
- `error.log`/`output.log` of earlier runs are kept as `error.run<k>.log`/`output.run<k>.log`; `takx.log` covers all runs. `summary.json` adds `runs` and `runsCompleted`.

```sh
scripts/takx-session.sh --jar runtime.jar --jar example.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --runs 2
```

A plugin with nothing to check after a restart should still write a results file with at least one passing check in every run.

### Handing TAKX to a command (`--hand-over`, #78)

The CLI's `takx-reactive build --install` and `dev` (#74, #76) install jars, stop and start TAKX themselves. To verify that against the real install without breaking the lock's guarantees, a session can hand TAKX to a command instead of starting it:

```sh
scripts/takx-session.sh --hand-over 'cd my-plugin && npx takx-reactive build --install --yes --start' \
  [--jar runtime.jar] [--app 'family/type' --expect my-plugin] [--checks all] [--cap 600]
```

1. Steps 1–3 as for any session: the lock, the owner's TAKX stopped (and `owner-pending` set), `plugins/` recorded and the owner's own jars set aside, the `--jar`s installed, a fresh throw-away ProjectData seeded (with the `--app` auto-start entries, if any).
2. **Snapshot**, to `~/.local/state/takx-reactive/handover/` (`TAKX_HANDOVER_DIR`; on disk, mode 700, since it holds a copy of the owner's data): a copy of the owner's ProjectData (`/usr/local/TAKX/ProjectData`, ~240 MB, about 1 s) and a manifest of it (every entry's path, type and mode, every file's sha256); a copy of `plugins/`; a manifest of the rest of the install (same form, without `plugins/` and the logs TAKX writes at its top level), and a copy of its files up to 1 MiB (~80 MB: the vmoptions, the launchers, `conf/`, ...). Then `/tmp/takx-reactive.state/handover` marks the hand-over as in progress.
3. **The command** runs (`bash -c`, own process group, stdin `/dev/null`, output in `<out>/handover.out`, the lock fd closed) with the contract's environment (below). Every 0.5 s the session checks every TAKX JVM: one on the throw-away ProjectData is the command's (logged, recorded as a session TAKX); one on **any other ProjectData** is SIGKILLed at once (a SIGTERM would let it save into that ProjectData), the command is killed, and the session fails. The cap covers the command and the results wait; at the cap the command is killed (exit 2).
4. **Results.** With `--expect`, the session then waits for every results file while a TAKX runs (a command like `dev` exits with TAKX still up), until the cap, or until no TAKX has been running for 2 s (missing, exit 2).
5. **Afterwards** (cleanup, also on Ctrl-C, errors and the cap): the command's process group is killed (SIGTERM, then SIGKILL after 5 s), whether the session killed the command or it exited on its own with any exit code. Whatever the command left running in its group (a `takx-reactive dev … &`, a listener, a `sleep`) is killed here, after the results wait, and logged (`killing what the hand-over command left running in its process group <pgid>: pid … (…)`), so nothing it started outlives the lock (#121). A TAKX in the group, and anything that TAKX started, is never signalled by this; it is left to the next step. Any TAKX it left running is stopped (SIGTERM, then SIGKILL after 30 s; logged as "the TAKX the hand-over command left running", never taken for the owner's); then, with no TAKX running:
   - `plugins/` is made exactly what it was before the command: entries it added (jars, backup folders, half-copied files) are moved to `<out>/handover/plugins-added/`, entries it changed or removed are put back from the copy (its versions kept in `plugins-changed/`). The normal reset then removes the `--jar`s.
   - Anything it added elsewhere in the install (a backup folder in `/opt/TAKX`, stray files) is moved to `<out>/handover/install-added/`. A changed or removed existing install file is a violation (`install-diff.txt`), and is put back from the copy (its version kept in `install-changed/`), with the modes of folders it removed. Ownership can't be put back without root: a restored file belongs to the session's user. A change to a larger file (no copy kept) can't be put back: the snapshot and marker stay, and the owner's TAKX isn't started (`ownerRestart: pending`), and every later session exits 5, until the install matches the snapshot again (then the next session, `--hold` or waiter finishes the hand-over). Contents are compared, not mtimes: TAKX rewrites some files under `resources/` on every start with the same bytes.
   - **The owner's ProjectData is compared with its manifest.** Byte-identical is the only pass. Any difference is a violation (`owner-projectdata-diff.txt`), and the ProjectData is put back from the copy (`rsync --delete --checksum`) and checked again. If it still differs, the snapshot and marker are kept, and the owner's TAKX is not started (below).
   - Then as any session: the throw-away ProjectData deleted, the owner's TAKX restarted through `launch_takx owner` (plugins-guarded: `plugins/` as before the session).

**Verdict.** As for `--cmd`: the command's exit code plus any results JSON, by the same rules (a failing check: 1; expected results missing or invalid, no passing check, or the cap: 2; the command's non-zero exit: 1; with no `--expect` and no results files, the command's exit code alone). On top of that, **every violation fails the session (exit 1)** whatever the command and results said: a TAKX on another ProjectData, a change to the owner's ProjectData (even one that was put back), a change to an existing install file (even one that was put back). A command that fails while the display goes away is exit 6, without a retry (the command may not be safe to run twice). `--expect` is optional unless `--app` is given; `--cmd`, `--runs` and `--hold` can't be combined with `--hand-over`.

**Clearing a blocked hand-over.** When the install or the owner's ProjectData can't be put back, the session's log says which paths differ and why (`could NOT be put back: <path> (no copy: over 1 MiB); <path> (d 777 now d 775); ...`; full diff in `<out>/handover/install-diff-after-restore.txt`), `summary.json` has `handover.installRestored: false` and `handover.installDiffers`, the summary line `install=NOT-RESTORED`, and the owner's TAKX stays stopped (`ownerRestart: "pending"`). Later sessions exit 5 until it's cleared, and each reports the block once: one `an earlier hand-over did not finish` warning, one `quarantine/<time>-handover/` folder, and (in hand-over mode) each path once in `installDiffers`; its owner restart doesn't try to undo the same hand-over again. To clear it:

1. Put the original back if you can: the file from a backup or another TAKX 5.8.0 install, or reinstall TAKX 5.8.0. Then the next session, `--hold`, or a waiter finds the install matches the snapshot, finishes the hand-over and starts the owner's TAKX. Nothing else is needed.
2. If the original can't be recovered (or the change is wanted, for example after a TAKX upgrade), accept the install as it is: check that the owner's ProjectData is right (the session's log says whether it was `byte-identical` or `put back from the snapshot`; if it says it could NOT be put back, copy what you need from `~/.local/state/takx-reactive/handover/owner-data/` first), then `rm -rf ~/.local/state/takx-reactive/handover /tmp/takx-reactive.state/handover` and run `scripts/takx-session.sh --hold` (or any session) to restart the owner's TAKX. If a stock plugin changed, update `takx-baseline.txt` too.

**A session killed mid-hand-over** (SIGKILL) leaves the marker. The next session (after stopping the leftover TAKX, which it recognises as a session one), `--hold`, and a waiter that restarts the owner's TAKX all undo the hand-over from the snapshot first, the same way (evidence in `~/.local/state/takx-reactive/quarantine/<time>-handover/`), and the owner's TAKX is never started while the owner's ProjectData differs from the snapshot. The recovering session's own verdict isn't affected; it logs what the earlier command did.

**Not covered:** processes the command detaches other than TAKX (a daemon in its own session) aren't stopped; files it writes outside the install, the owner's ProjectData and `XDG_STATE_HOME` (for example in `$HOME`) aren't checked. During a hand-over, a TAKX started by hand on the owner's ProjectData (for example from the desktop menu) is SIGKILLed like the command's: use `--hold` for manual use.

#### The contract the CLI follows (#74, #76)

The command gets these in its environment. `build --install`, `dev` and anything else in the CLI that touches TAKX must honour them, so the same code path that runs on an author's machine runs against the real install here:

| Variable | The CLI must |
|---|---|
| `TAKX_HOME` | Use it as the install (already the order in #70's `takxHome.ts`: `--takx`, then `TAKX_HOME`, then `/opt/TAKX`; the session's command doesn't pass `--takx`). Jars go into `$TAKX_HOME/plugins`. |
| `TAKX_PROJECTDATA_DIR` | When set, use it as the `-Dprojectdata.dir` instead of the one in `common.vmoptions`/`TAKX.vmoptions`: read and write ProjectData only under `$TAKX_PROJECTDATA_DIR/ProjectData` (#76's auto-start entry goes in its `ProgramProperties.xml`), and pass `-J-Dprojectdata.dir=$TAKX_PROJECTDATA_DIR` as the **last** `-J` argument of every TAKX start (the launcher puts the installed vmoptions first; the last one wins). Never touch the vmoptions' ProjectData while it is set. Not set: the author's own ProjectData, as #74/#76 decide. |
| `XDG_STATE_HOME` | Keep the CLI's own state under `${XDG_STATE_HOME:-$HOME/.local/state}/takx-reactive/`, including #74's backups of replaced jars (`…/replaced/<UTC time>/`). The session points it at `<out>/handover/state`, so backups land in the session's output and never in the author's real state dir. |
| `TAKX_REACTIVE_NO_UPDATE_CHECK=1` | Skip the npm update check (#70). |
| `TAKX_REACTIVE_HANDOVER=1` | Informational: the command runs inside a hand-over session. It must not change behaviour (the point is to test the real path). |
| `TAKX_REACTIVE_RESULTS_DIR`, `TAKX_REACTIVE_CHECKS`, `TAKX_SESSION_DIR`, `TAKX_SESSION_DEADLINE`, `TAKX_REACTIVE_RUN`/`_RUNS`/`_ATTEMPT` | The results channel (below). Start TAKX **with these passed through** (the CLI passes every `TAKX_*` variable, also into a unit, #233), so the plugins in it see them and write their results. |
| `TAKX_REACTIVE_TEST_HOOK` | The panel test hook's directory (below). Passed through like the rest, so a dev runtime in the TAKX the command starts opens its hook there, and the command can drive panels with `takx-reactive hook`. |

And:

- **No prompts.** stdin is `/dev/null`: a prompt must read end-of-file as "no". The command passes `--yes` (and `--start`, `--force` as it needs) explicitly.
- **Stop TAKX with SIGTERM**, as #74 says (SIGKILL only with `--force`). A TAKX the command leaves running is fine (the session stops it), as long as it runs on `$TAKX_PROJECTDATA_DIR`.
- **Exit code** 0 for success, non-zero for failure. Write what you did to stdout/stderr; it's kept in `handover.out`.
- **Only `plugins/` changes in the install.** Backups go under `XDG_STATE_HOME`, never inside `$TAKX_HOME` (the session moves such folders out and lists them under `removed`, but doesn't fail on them; it does fail on a changed or removed existing install file).

For #76's `dev`, the session also passes through any `TAKX_REACTIVE_DEV_URL_<ID>` the caller exports (the whole environment is inherited, and the CLI passes every `TAKX_*` variable on to TAKX).

**The CLI starts TAKX in a unit of its own too (#233).** On Linux, `build --install`, `install-runtime` and `dev` start TAKX with `systemd-run --user --collect --unit=takx-<UTC time>-<pid>.service`, so it runs outside the command's process tree and cgroup and survives the terminal or session scope that ran the command. A unit starts from the user manager's environment, so the CLI passes, by name (`-E NAME`, no values on a command line), `DISPLAY`, `XAUTHORITY`, `WAYLAND_DISPLAY`, `GDK_SCALE`, `GDK_DPI_SCALE`, the JVM options (`JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`; an isolated copy's JVM wrapper removes them again), `LD_LIBRARY_PATH`, the locale and time zone (`LANG`, `LANGUAGE`, `LC_*`, `TZ`) and every `TAKX_*` and `INSTALL4J_*` variable it has; anything else comes from the user manager's environment: the whole contract above, the results channel, the hook, `TAKX_REACTIVE_DEV_URL_<ID>` and an isolated copy's `INSTALL4J_JAVA_HOME_OVERRIDE`. Its own `oom_score_adj` goes with it (`-p OOMScoreAdjust=`), so an isolated hand-over's TAKX stays first in line for the OOM killer: an isolated session runs its hand-over command with `oom_score_adj` 1000. Where `systemd-run` is missing, or fails at once while the manager has no such unit, the CLI warns and starts TAKX as a detached child, as before, with its whole environment; one that times out (`TAKX_REACTIVE_SYSTEMD_RUN_TIMEOUT`, 20 s) or fails while the unit exists is waited for instead, never started twice; `TAKX_REACTIVE_SYSTEMD_RUN=off` skips the unit, and `TAKX_REACTIVE_SYSTEMD_RUN=<path>` names another `systemd-run`. If a unit's TAKX never shows up, the error names the unit for `journalctl --user -u`. Checked for real in an `--isolated --hand-over` with `install-runtime --start` (#233): the copy's TAKX ran in `app.slice/takx-<…>.service` with the user manager as its parent, `oom_score_adj` 1000, the session's variables, and the session stopped it as usual.

A scaffold made with `takx-reactive init --self-check` (results id = its plugin id) reports `panel-docked`, `takxready-received`, `page-origin` and `versions-compatible`. With `--checks dev-hmr` (#76) it adds `vite-connected` (Vite's client got `connected` over the CLI's long-poll HMR channel) and `hmr-update`: after it logs `self-check: waiting for a hot update` to `takx.log`, the session's command edits the page's `<h1>` (in `web/src/App.tsx`), and the check passes when the heading changes with the same page load and the App's React state kept. Example (TAKX started by the session with the dev runtime, the dev jar and the dev URL in the environment):

```sh
export TAKX_REACTIVE_DEV_URL_<ID>=http://127.0.0.1:<devPort>/   # with `takx-reactive dev serve` running in the scaffold
scripts/takx-session.sh --jar runtime/build/libs/plugin.takx-reactive-runtime-<v>-dev.jar --jar <dev jar> \
  --app '<family>/<type>' --expect <id> --checks dev-hmr --cmd '<wait for the log line, then edit web/src/App.tsx>'
```

With `--checks dev-reconnect` (#77) it adds `dev-first-load`, `dev-reload-after-restart` and `dev-reload-after-outage`. The session's command keeps Vite (`takx-reactive dev serve`) down until the dev runtime logs that it shows its waiting page (`the dev server … is not answering; showing the waiting page`), then starts it: `dev-first-load` passes when the page loads from the dev server. After each of `self-check: waiting for a dev server restart` and `… outage` in `takx.log`, the command stops Vite and starts it again (at once, then after a pause longer than the reconnect backoff's 5 s cap); each check passes when a new page load (a new load id) comes from the dev server.

`summary.json` gains `handover` (`null` for other sessions): `{commandExit, projectDataDir, takxStarts, takxLeftRunning, ownerProjectData: "identical" | "restored" | "NOT-restored" | "not-checked", installRestored, installDiffers: [...], violations: [...], removed: [...], putBack: [...]}`. The summary line adds `owner-data=<…> takx-starts=<n>`, `takx-left-running`, `VIOLATIONS=<n>` and `install=NOT-RESTORED`.

### Output directory

Default `/tmp/takx-reactive-sessions/<UTC time>-<pid>/` (or `--out`). The path and a one-line summary are printed as the last line on stdout:

```
takx-session: PASS (exit 0) checks pass=3 fail=0 skip=0 missing=0 plugins=restored 24s out=/tmp/takx-reactive-sessions/20261128T143009Z-1234
```

| File | What |
|---|---|
| `summary.json` | `{verdict, exit, out, seconds, checks: {pass, fail, skip}, results: {missing, invalid, partial}, capHit, cmdExit, baselineRestored, runs, runsCompleted, threadDumps, externalStop, displayLost, attempts, displayEvidence, ownerRestart, displayAtCap, ownerStart, handover, isolated, display, ownerPlugins}`. In a classic session, `baselineRestored` is `true` once `plugins/` matches its listing from before the session (#244). `ownerPlugins` is `{jars, setAside, dir, restored}`: the jars in `plugins/` at the start, how many of them were the owner's own and set aside in `dir`, and whether they were put back (`null` if the session ended first). It is `null` if no record was taken. |
| `results/<id>.json` | What the plugins wrote (see below). With `--runs N`: `results/run<k>/<id>.json`. |
| `takx.log` | The part of `/opt/TAKX/takx.log` written during the session (follows log4j's 5 MB rotation by inode). |
| `project-takx.log` | The session project's own `takx.log`. |
| `error.log`, `output.log` | TAKX's stderr/stdout files from `/opt/TAKX` (TAKX rewrites them on every start). |
| `cmd.out` | Output of `--cmd`. |
| `session.log` | What the script did, including each check's status. |
| `threads-<n>.txt`, `threads-<n>.takx-tail.log` | Thread dumps of a stuck TAKX and the `takx.log` lines before each (see "When TAKX is stuck"). |
| `threads-example-*.txt` | The example's own in-process thread dumps (its watchdog, a panel that never docked). |
| `plugins-before.txt`, `plugins-after.txt` | `plugins/` at the start and after the restore, one jar per line: `sha256 size mtime name`. They are identical when the plugins were put back. |
| `display-lost-<n>.txt` | Evidence for each lost display (see "A lost display"). |
| `attempt1/` | Attempt 1's results and logs, when a lost display was retried. |
| `private-display/` | The private X server's log, cookie and display number (see "The private display"). |
| `owner-display.txt` | Each change of the owner's desktop seen during the session, with the journal's desktop crash lines. |
| `handover.out`, `handover/` | `--hand-over`: the command's output; what it added (`plugins-added/`, `install-added/`) or changed (`plugins-changed/`), `owner-projectdata-diff.txt`/`install-diff.txt` on a violation, and its `XDG_STATE_HOME` (`handover/state/`). |
| `owner-prefs-backup/` | The owner's `ProgramProperties.xml` and `LocalProgramProperties.xml` as they were before the session. |
| `isolated/`, `plugins-isolated.txt` | `--isolated`: the owner's side before and after (`before/`, `after/`, a `<name>.diff` per change), each TAKX's mapped files, open files and listening sockets (`takx-<pid>.txt`), what landed in the private home, tmpdir and XDG dirs (`private-dirs.txt`), and the copy's `plugins/`. `takx.log`, `error.log` and `output.log` come from the copy. |

### Exit codes

| Code | Meaning |
|---|---|
| 0 | Every expected results file is valid, at least one check passed, none failed (and `--cmd`, if given, exited 0). |
| 1 | A check reported `fail`, `--cmd` or the `--hand-over` command exited non-zero, a hand-over violation (see "Handing TAKX to a command"), or an isolation violation (see "Isolated sessions"). |
| 2 | Results missing or invalid, no check passed (for example all `skip`), or the session cap was hit. |
| 3 | TAKX failed to start (no JVM, it exited, no `--ready-pattern` within 180 s, or no `$DISPLAY`) while the display stayed up, or, with `--runs`, needed SIGKILL to stop between runs. |
| 4 | Timed out waiting for the lock (an isolated session: for a slot, or for enough free memory). TAKX was not touched. |
| 5 | The TAKX install isn't in a state the script can reset (stock jar missing or changed, can't write). |
| 6 | `DISPLAY-LOST`: the X display went away before the results, and the one retry also lost it, or it didn't come back in time (see "A lost display"); or the session's private display didn't start in 3 tries (#241), or there is no display at all (`DISPLAY` unset without Xvfb, #253); or `--hold`, or a classic session that would restart the owner's TAKX, has no owner's display to restart it on (`NO OWNER DISPLAY`, nothing stopped, #256). |
| 64 | Usage error, including a missing `--expect` or a non-empty `--out`. |
| 130 | Interrupted (Ctrl-C, SIGTERM, SIGHUP); cleanup still ran. |

A failing check wins over missing results: if one plugin reports `fail` and another never reports, the exit is 1.

### --hold

Checks that the owner's display is set and answering (else exit 6 at once, nothing stopped, #256), takes the lock (waiting like a session), stops TAKX, puts back any plugins a killed session set aside (#244), and starts TAKX on the owner's own plugins and ProjectData, with no cap. It prints how to end it: close TAKX, press Enter or Ctrl-C in its terminal (TAKX keeps running), or `kill <pid>`. Then the lock is released. `--hold` takes no `--jar`/`--app`/`--cmd`.

### Starting app plugins without clicking

App plugins don't auto-start after a TAKX restart (spike FINDINGS, gotcha 10). TAKX 5.8's `CoreAppManager` reads the preference node `rx/program/apps/configuration` at startup: entry key `<family>/<type>` (the app's unique key), value `start`, `background` (started with no Plugins panel entry) or `install`. TAKX builds its preferences from two files in `ProjectData/`:

- `LocalProgramProperties.xml`, copied from `/opt/TAKX/conf/DefaultProgramProperties.xml` ("do not edit") into node `rx/program`;
- `ProgramProperties.xml`, the user-changes file, node `rx/program_user_changes`, merged over it. This is the file TAKX itself writes.

Both work (checked in TAKX); the script writes the entries into the session's `ProgramProperties.xml`. It also writes `LocalProgramProperties.xml` up front, because when TAKX has to create that file it deletes every `ProgramProperties*` file first.

### TAKX in CI (#150)

The `takx-e2e` job in `.github/workflows/test.yml` loads the runtime in a real TAKX on a GitHub-hosted `ubuntu-latest`
runner, through `--isolated` sessions on Xvfb, from the install pinned in `scripts/takx-ci-install.sh` (`SHA256`). With
the pin emptied it reports `TAKX e2e skipped` as a notice and passes.

```sh
TAKX_HOME=/path/to/install scripts/takx-ci-e2e.sh [--out DIR] [hook] [hook-release] [example-all] [arsenal-fixture]
```

| Suite | What | Session time (4 vCPUs) |
|---|---|---|
| `hook` | `example/e2e/run-hook-e2e.sh --no-build`: the example driven only through the dev runtime's panel test hook (16 checks) | ~31 s |
| `hook-release` | `run-hook-e2e.sh --release --no-build`: the release runtime refuses the hook | ~29 s |
| `example-all` | the example's own checks, `--checks all` (Test page, stub-bridge rerun, demo pages, panel lifecycle; 155 checks): the JavaFX host and the example's release jar, which bundles its runtime (#309) | ~320 s, of which `test-page-stub-bridge` takes ~230 s |
| `arsenal-fixture` | `fixtures/arsenal-shaped/e2e/run.sh --no-build`: the Arsenal-shaped fixture (#184; custom bridges only, no SDK, network I/O on loopback; its dev jar on the JavaFX host, #309) driven only through the hook, plus a store that installs plugins through `TakxPlugins` with TAKX's dialog answered through the hook (#231), its TAKX logs checked for ERROR after exit and the owner's side checked unchanged (26 checks; [fixtures/arsenal-shaped/README.md](../fixtures/arsenal-shaped/README.md)) | ~30 s |

The whole job is about 10-11 minutes (the build, ~1-2 min; the install download, ~360 MB; the three sessions, ~6.5 min),
in parallel with the other jobs. Measured in a container like the runner (Ubuntu 24.04, 4 CPUs, 6 GB, no TAKX
installed, no TAKX running, no desktop): all three suites pass, the isolated checks report nothing shared and no
violation, and the container's peak memory was 2.5 GB.

**What a runner needs.**
- **The install**, anywhere (`TAKX_HOME`; it is only read, a read-only mount works): a TAKX 5.8.0 Linux install
  without what is the owner's (`takx-ci-install.sh pack`). No `/opt/TAKX`, no owner TAKX and no owner display are
  assumed: with none running, the session's owner-side checks record empty manifests and report `unchanged`.
  It can't be cut much: TAKX's module loader refuses to start when a jar a module names is missing, so even another
  platform's natives must stay, and leaving out the install's map resources still passes every check but makes TAKX
  log dozens of missing-file errors (a different TAKX than users run). `pack --drop FILE` exists for leaving out what
  has no runtime role (the measured list for 5.8.0 is in #150's decision record, kept private like the jar list).
- **An X server and libraries** on top of Ubuntu 24.04: `xvfb xauth x11-utils jq` for the session, GTK 3
  (`libgtk-3-0t64`) for JavaFX's glass, `libasound2t64`, Mesa's software GL (`libgl1 libglx-mesa0 libgl1-mesa-dri`) for
  TAKX's globe, `fontconfig fonts-dejavu-core`, and `libxtst6 libxi6 libxrender1 libxxf86vm1`. The job installs
  whichever the runner lacks. Under Mesa TAKX logs one shader error from its offscreen render service; TAKX logs the
  same on a desktop GPU, and no check depends on it.
- **Memory and disk:** ~2.5 GB per TAKX (`-Xmx3g`), ~0.6 GB of disk per session's copy plus the install. Java 17 and
  Node 22 only to build the jars and the CLI; TAKX runs on its own JRE.

**Public logs.** CI logs of this repo are public, and TAKX's own logs name its internals (#140). `takx-ci-e2e.sh` prints
the sessions' console lines with every line naming something on the private TAKX jar list removed (and only the verdict
lines without the list), the failed checks and the test command's output the same way, and TAKX's `takx.log`,
`error.log` and `output.log` only as line and error counts. To read them, rerun the suite locally. **Never** cache the
install or upload it, or a session's output folder, as an artifact: a public repo's artifacts are public, and its
caches can be restored by fork PRs' workflows.

**Fork PRs** never run the job (it needs `CI_SDK_TOKEN`, and the install must not sit next to unreviewed code);
`jar-jobs-deferred` mentions it.

**Turning it on (owner).** The install is TAKX's and not public, so these steps are the owner's: whether TAKX's terms
allow storing an install in a private GitHub release and running it on GitHub's runners is the owner's call (#150).
1. On the TAKX machine, from a clean checkout of this repo:
   `scripts/takx-ci-install.sh pack --from /opt/TAKX --out /tmp/takx-install-5.8.0-linux-x64.tar.zst`
   (~30 s; it reads `/opt/TAKX` only and prints the archive's sha256 and the upload command).
2. `gh release upload takx-5.8.0 /tmp/takx-install-5.8.0-linux-x64.tar.zst -R rixau/tak-ci-resources`
3. Optionally try it before pinning: `scripts/takx-ci-install.sh fetch --dest /tmp/takx-ci --sha256 <sha256>`, then
   `TAKX_HOME=/tmp/takx-ci scripts/takx-ci-e2e.sh hook`.
4. Pin it: set `SHA256="<sha256>"` in `scripts/takx-ci-install.sh` in a PR. That PR's own `takx-e2e` run is the first
   real one. No new secret: `CI_SDK_TOKEN` already reads that release.

A TAKX upgrade repeats the steps with the new version's names (`TAG`, `ASSET` and the platform jar in the script, and
`takx-baseline.txt`).

## Headless results channel

How a plugin reports checks when a session runs it. The JSON is the result; screenshots are evidence only.

**Input (environment variables).** TAKX's launcher passes its environment to the JVM, so a plugin reads these with `System.getenv`:

| Variable | Meaning |
|---|---|
| `TAKX_REACTIVE_RESULTS_DIR` | Directory to write results into. **Not set means a normal interactive run: run no checks, write nothing.** |
| `TAKX_REACTIVE_CHECKS` | Name of the check set to run (`--checks`, default `all`). A plugin may ignore names it doesn't know or treat them as `all`. |
| `TAKX_SESSION_DIR` | The session's output directory. |
| `TAKX_REACTIVE_RUN`, `TAKX_REACTIVE_RUNS` | Which TAKX start of the session this is (1-based) and how many there are (`--runs`; 1 and 1 by default). |
| `TAKX_REACTIVE_ATTEMPT` | 1, or 2 in the retry after a lost display. |
| `TAKX_SESSION_DEADLINE` | When the session's cap is hit, in epoch seconds. A plugin should have written its results before then. |
| `TAKX_REACTIVE_TEST_HOOK` | The session's panel test hook directory (see "The panel test hook" below). Read by the runtime, not by plugins. |

**Output.** One file per plugin, `<results dir>/<id>.json`, where `<id>` is the plugin's results id (`[A-Za-z0-9._-]+`) and is what the session's `--expect` names. Write it to a temporary file in the same directory and rename it into place, so the script never reads a partial file. Shape:

```json
{
  "plugin": "takx-probe",
  "version": "0.1.0",
  "takxVersion": "5.8.0",
  "startedAt": "2026-11-28T14:24:53.656Z",
  "finishedAt": "2026-11-28T14:24:54.056Z",
  "checks": [
    { "id": "map-starts-clean", "status": "pass", "detail": "no leftover markers", "ms": 12 }
  ]
}
```

Optionally, keep `<results dir>/<id>.json.partial` (same shape) up to date as checks finish, so a hang or crash doesn't lose them (see "When TAKX is stuck"). To ask the session for a thread dump of TAKX, log a line containing `[takx-session:thread-dump]` and the reason.

`status` is `pass`, `fail` or `skip`; any other value counts as `fail`. The file must hold exactly one JSON object with a `checks` array of at least one check; anything else (including two JSON documents in one file) is invalid (exit 2).

**Verdict.** The session waits until every expected file exists, or the cap is hit. It fails if any check is `fail` (exit 1), or if an expected file is missing or invalid, or no check at all passed while there were expected or present results files (exit 2). The same rule applies to a `--cmd`-only session: if any results file exists, at least one check must pass; with no results files at all, it is judged by the command's exit code alone.

### The example plugin's Test page (`--checks test-page`)

A session with `--checks none` runs none of the example's checks and gets no results file from it, as in an interactive run: for a test that drives it from outside through the panel test hook (`example/e2e/`, see "The panel test hook").

The example plugin (results id `takx-reactive-example`) runs its Test page headlessly (#32, `example/web/src/checks/testPage.ts`) in the set `test-page` and as part of `all`. Each Test page check is reported on its own as `test-page:<id>`, with the page's status: `pass`, `fail`, or `skip` with its reason. Until Phase 3 adds a bridge method, the checks that need it skip with `bridge has no <method> (Phase 3)`, and checks that depend on them with `needs <id>, which skipped: <reason>`; they start running as soon as the method exists, with no edit to the page.

Skips don't count as passes here either. The extra check `test-page-ran` fails unless the page reported every planned check, the checks that work on any TAKX (coordinates, distance, events, versions, `useDropdownVisible`, host-event topic rules, the hook probe and cleanup) passed, every skip has a reason, and no skip names a method the bridge (or `window.exampleChecks`) actually has. `test-page-stub-bridge` runs the page again against a do-nothing bridge (`StubFeatureBridge`) and requires the stubbed features' checks to fail, so a check can only pass on ground truth (a value written and read back, or Java's own reading of TAKX sent in `run-checks`). A Phase 2 run reports 15 pass (13 page checks plus those two), 61 skip, 0 fail.

```sh
scripts/takx-session.sh --jar runtime/build/libs/plugin.takx-reactive-runtime-0.3.0.jar \
  --jar example/build/libs/plugin.takx-reactive-example-0.2.0.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --checks test-page
```

### The example plugin's demo pages (`--checks demo`)

The set `demo` (#137, `example/web/src/checks/demo.ts`) drives the example's Home, Map, Settings and Events pages the
way a person would: it clicks the nav, types into the pages' inputs and presses their buttons. Each check is reported
as `demo:<id>` and compares the result with TAKX's own state, read by `TakxTruth` through `window.exampleChecks`
(`cotTrack`, `shapeTruth`, `demoTruth`), never with what the bridge reports. The host event's other end is the
example's Java listener on `takx-reactive-example/inbox/demo`, not the page. `demo-ran` fails unless every check
passed. With `--runs 2`, run 1 leaves a marker, a circle, the page's map group and a preference behind, and run 2's
`demo-nothing-persisted` requires that TAKX holds nothing owned by the example and no such group, and that the
preference kept its value. A two-run session reports 25 passing checks.

```sh
scripts/takx-session.sh --jar runtime/build/libs/plugin.takx-reactive-runtime-0.3.0.jar \
  --jar example/build/libs/plugin.takx-reactive-example-0.2.0.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --checks demo --runs 2
```

### HiDPI sessions (`--checks ui-scale`, #155)

The Test page's `ui-scale` check (also a set of its own) requires the page's CSS px to be TAKX's UI scale in Swing px
(#155). A session's private display has no XSETTINGS, so its
TAKX is at 1x whatever the desktop says. To run it as on GNOME/X11 at 200%, hand TAKX to a command that publishes
GNOME's settings on the session's display with `x-settings.py` (`--dpi 192 --window-scale 2`, the default; `--dpi 96
--window-scale 1` for 100%) and starts TAKX itself. For FlatLaf or Java2D scaling alone, pass
`-J-Dflatlaf.uiScale=2` or `-J-Dsun.java2d.uiScale=2` (or `env GDK_SCALE=2`) to `./TAKX` instead. Never pass these to
the owner's TAKX.

```sh
scripts/takx-session.sh --jar runtime/build/libs/plugin.takx-reactive-runtime-0.3.0.jar \
  --jar example/build/libs/plugin.takx-reactive-example-0.2.0.jar \
  --app 'dev.atakreactive.takx.example/takx-reactive Example' --expect takx-reactive-example --checks ui-scale \
  --hand-over 'echo "Xft.dpi: 192" | xrdb -merge; python3 scripts/x-settings.py & sleep 1;
    cd "$TAKX_HOME" && ./TAKX "-J-Dprojectdata.dir=$TAKX_PROJECTDATA_DIR" &'
```

### The example's watchdog

The example's checks (`HeadlessChecks`) always end in a results file, so a hang shows as `FAIL (exit 1)` with a reason, not `NO-RESULTS`:

- A watchdog thread writes the results with every check so far plus a failing `checks-ran` if one step runs longer than 300 s (`TAKX_REACTIVE_STEP_LIMIT_MS`; the slowest check, `test-page-stub-bridge`, takes ~190 s), or when the session's cap is less than 45 s away (`TAKX_SESSION_DEADLINE`, `TAKX_REACTIVE_DEADLINE_MARGIN_MS`). `checks-ran` names the stuck step and where the EDT, the JavaFX thread and the check thread are; the watchdog also saves `threads-example-run<k>.txt` and asks the session for a `jcmd` dump. Both variables are read from the environment TAKX inherits from the session script.
- If the panel doesn't dock within 30 s, `runtime-initialised-once` fails with the same diagnosis and a dump, and the checks that need a panel (plugin stop/start, lifecycle, the TAKX restart) are skipped instead of stopping the app through a stuck EDT.
- `IImmutableAppInstance.stop()`/`start()` (which wait for TAKX's EDT) are given 20 s each.
- `<id>.json.partial` is rewritten after every check.

## The panel test hook (#150)

A test that drives a plugin's panel from outside, with no test code in the plugin under test, uses the **panel test hook** of the dev runtime (`takx-runtime-dev`). Every session (classic and `--isolated`, `--cmd` and `--hand-over`) creates a private directory for it and sets `TAKX_REACTIVE_TEST_HOOK=<dir>` for its TAKX, its `--cmd` and its hand-over command (never for the owner's TAKX): an isolated session's is `<slot>/work/hook` (removed with the work dir, also by the slot watchdog), a classic session's `<out>/hook` (a short temp dir if `--out` is too long for a socket path; removed in cleanup). The session log names it (`panel test hook: TAKX_REACTIVE_TEST_HOOK=...`).

**What the runtime does with it.** Each plugin bundles its own runtime copy (#304), and each dev copy opens its own hook, in `<dir>/plugins/<plugin id>/` (#306), named for the plugin of the copy's first panel; it serves that copy's panels only. A dev runtime, at its first panel, on a thread of its own: creates `<dir>`, `<dir>/plugins` and `<dir>/plugins/<id>` (mode 700) if they don't exist, refuses them (one log line, nothing opened) if one is a symlink, isn't the user's (by uid) or has any group or other permission, binds `<dir>/plugins/<id>/hook.sock` (mode 600) and writes `hook.json` next to it (mode 600, written to a temporary file and renamed): `{version: 1, pid, runtime, build: "dev", plugin, socket, token, startedAt}`. The token is 32 random bytes, new at each TAKX start. A later TAKX start in the same session (`--runs 2`) replaces the socket and the token; a socket something still listens on is never removed (two copies for one plugin id: the second opens nothing). The hook holds an exclusive lock on `hook.lock` in its directory while it is open, so a second hook for the same directory is refused before it looks at anything there, and a socket that fails to bind is never removed (it isn't that hook's). A copy starts its hook only once its panel's plugin id is claimed from the JavaFX host. On exit it removes both. A runtime before #306 used `<dir>` itself; the client and the session still read that layout. **A long directory** (#172): a Unix socket's path is limited to 107 bytes, so when `<dir>/hook.sock` is longer (a long `TAKX_SLOTS_DIR`) the socket goes in a new directory `takx-hook-<n>` (mode 700, the user's by uid, not a symlink) under `$XDG_RUNTIME_DIR` or `/tmp` (a base must be the user's and closed to others' writes, or sticky), `hook.json` stays in the hook's directory and names it, and the runtime removes it on exit; the session's cleanup removes it too if TAKX was killed. The CLI checks that directory as it checks `<dir>` before it sends the token. If no short directory can be made, nothing is opened and `hook.json` is `{version, pid, runtime, build, error, startedAt}`: `takx-reactive hook` exits 2 at once with the error, and the session logs a warning and puts it in `summary.json` (`hookError`; with several plugins, `<plugin>: <why>` for each, joined with `; `). **A release runtime** logs `TAKX_REACTIVE_TEST_HOOK is set but this runtime is a release build: the panel test hook exists only in takx-runtime-dev, so nothing is opened` and has no hook code at all (`checkBuildStamps` fails a release jar that contains `PanelTestHook`). `-Dtakx.reactive.testHook=<dir>` works too and wins over the variable.

**Why a Unix socket**, not a loopback TCP port: only the session's user can reach it (the directory is 700, the socket 600), a web page can't reach it at all, and there is no port to find or to collide with (an isolated TAKX has no network inputs or outputs, #165; the hook needs none). The token is checked as well, so a process given only the socket path can't drive it. Linux and other POSIX systems only.

**The client.** `takx-reactive hook <op>` (the CLI, `cli/src/commands/hook.ts`, `cli/src/hook/client.ts`) reads `TAKX_REACTIVE_TEST_HOOK` (or `--hook <dir>`), finds every hook in it (`<dir>/plugins/*/hook.json`, and `<dir>/hook.json` from a runtime before #306), refuses a directory that isn't the user's or is open to others, waits (up to `--timeout`, default 30 s) until the hook it needs names a live TAKX and answers, sends the request and prints the answer's value as JSON (`--raw`: a string as is; `--json`: the whole answer). **Routing (#306):** a request for a panel goes to the hook named for its plugin, else to the one hook whose copy has a panel of that plugin (`ping`'s `plugins`; two such hooks: `ambiguous-hook`, pick one with `--hook <dir>/plugins/<id>`), else, if the only hook is a pre-#306 shared one, to it; a plugin no hook has by the deadline is `no-panel`. `panels` joins every hook's list; `ping` prints a list of every hook's answer (`ping <plugin>`: that plugin's hook's); `dialogs` and `answer` go through any one hook, since TAKX's dialogs aren't a plugin's. Exit 0; 1 when the operation fails (`hook <op>: <error>: <message>` on stderr, including `no-panel` and `ambiguous-hook`); 2 when no hook answers, or the plugin's hook could not open.

```sh
takx-reactive hook ping [<plugin>]
takx-reactive hook panels
takx-reactive hook wait <plugin>[/<panel>] [--selector <css> | --until <js function body>]
takx-reactive hook eval <plugin>[/<panel>] <js function body>
takx-reactive hook click | text <plugin>[/<panel>] <css selector>
takx-reactive hook fill <plugin>[/<panel>] <css selector> <value>
takx-reactive hook screenshot <plugin>[/<panel>] <file.png>
takx-reactive hook hide | show <plugin>[/<panel>]
takx-reactive hook dialogs [--wait] [--dialog <id>] [--title <text>] [--text <text>]
takx-reactive hook answer <button label> [--dialog <id>] [--title <text>] [--text <text>] [--allow-open]
```

**The protocol**, for a client in another language: connect to `socket` from `hook.json`; send one JSON object per line, get one per line, in order, any number per connection (at most 8 connections at once). Request: `{"token", "op", "id"?, "plugin"?, "panel"?, "timeoutMs"?, ...}`; answer: `{"id"?, "ok": true, "value"?}` or `{"id"?, "ok": false, "error", "message"}`. A wrong or missing token gets `unauthorized`, is logged, and the connection is closed. A connection that sends no authenticated request within 10 s, sits idle over 60 s between requests, or doesn't read an answer within 30 s is closed, so a hung or leaking client can't hold the 8 slots. With all 8 taken, a new connection is answered `busy` at once; its request line is then read and dropped (for up to 2 s) before it is closed, so a client that writes its request before reading gets `busy` rather than a broken pipe. A request line over 4 MB is answered `too-large` (the CLI exits 1).

| op | Fields | Value |
|---|---|---|
| `ping` | | `{version, runtime, build, pid, plugin, panels, plugins}`: `plugin` the hook is named for, `plugins` those its copy's panels belong to (#306) |
| `panels` | | `[{plugin, panel, loaded, location, origin, paused, pauses, resumes, injections, bridges, compatible, zoom}]`, every live panel of this hook's runtime copy (the CLI joins every hook's) (`paused`: off screen, or paused by its plugin; `pauses`/`resumes`: how many times so far) (`location` with the asset server's token shortened; `zoom`: the WebView's UI scale, #155, so a screenshot is CSS px × zoom) |
| `wait` | `plugin`, `panel`?, `selector`? or `until`? | Waits until the panel exists and its page has loaded with its bridges injected (`takxready` sent): the panel's entry. Then, if given, until `document.querySelector(selector)` finds an element (no value) or the function body `until` returns a truthy value (that value). |
| `eval` | `plugin`, `panel`?, `script` | `script` runs as a function body in the page (`return ...`); a promise is awaited. The value as `JSON.stringify` makes it; `undefined` gives no `value`. |
| `click` | `plugin`, `panel`?, `selector` | `element.click()` (the handlers a person's click reaches), after scrolling it into view: `true`. |
| `text` | `plugin`, `panel`?, `selector` | The element's `innerText`. |
| `fill` | `plugin`, `panel`?, `selector`, `value` | Sets an input's, textarea's or select's value through the native setter, then `input` and `change`, as typing does (React's controlled inputs see it): the new value. |
| `screenshot` | `plugin`, `panel`? | `{width, height, png: <base64>}` of the panel's WebView. |
| `hide`, `show` | `plugin`, `panel`? | #205: collapses the panel to its dock button, or shows it again, as a person's click on TAKX's dock does: `IUISpaceManager.hideComponent` / `showComponent` on the EDT, for a panel docked with `ReactiveDocking.dock` (`not-docked` otherwise). Answers once the panel reports hidden and paused (or never shown yet), or shown and resumed (still paused if its plugin paused it), and has stayed so with no further pause or resume for 750 ms (TAKX's `showComponent` attaches a collapsed panel twice, a transient window and then the main frame; the transient attach lasted 12 ms on a `show` and 400 ms during TAKX's startup). The value: the panel's `panels` entry plus `showing`, `changed` (false: it already was, and the dock wasn't asked) and `settled` (#213): `false` when the deadline came, or the EDT was busy at it, while the panel was in the wanted state but hadn't held it for 750 ms yet, so it may still be in the transient attach. The CLI prints such an answer but exits 1 unless `--allow-unsettled`. |
| `dialogs` | `dialog`?, `title`?, `text`?, `wait`? | #228: the open modal Swing/AWT dialogs (TAKX's own, such as its "start these plugins?" dialog, or a plugin's), in the order the hook first saw them: `[{id, title, text, buttons: [{label, enabled}], optionPane}]`. `id` (`dialog-<n>`) stays the same while that dialog is open and is never reused. `text` is a `JOptionPane`'s message as given (a string exactly, newlines included), else the dialog's labels and text fields, one per line, HTML tags removed; a password field is never read (it reads as `[password field: masked]`). `dialog` picks one id; `title` and `text` keep the dialogs whose title or text contains them. With `wait: true`, waits until at least one matches (`timeout` otherwise). No panel is needed. |
| `answer` | `button`, `dialog`?, `title`?, `text`? | #228: waits until exactly one open modal dialog matches and has an enabled button labelled exactly `button`, presses it (`doClick`, as a person's click: its listeners run, and the code that showed the dialog gets that answer), then waits for the dialog to close. The value: the dialog as `dialogs` lists it, plus `button` and `closed` (false: still open at the deadline, for instance a dialog that refused the answer; the CLI prints it but exits 1 unless `--allow-open`, as for #213's `settled`). Errors: `no-dialog` (none matched by the deadline, or the `dialog` id is not open), `no-button` (a matching dialog has no such button; at once when `dialog` names it), `button-disabled`, `ambiguous-dialog` (more than one matches: name it with `dialog`, or narrow `title`/`text`), `edt-timeout`. |

`panel` may be left out when the plugin has exactly one panel (`ambiguous-panel` otherwise). `click`, `text` and `fill` wait for the element. Errors: `unauthorized`, `bad-request`, `no-panel`, `ambiguous-panel`, `not-loaded`, `no-element`, `element-disabled`, `not-an-input`, `js-error` (with the exception's name and message), `not-json` (a value `JSON.stringify` can't write), `page-changed` (the page reloaded before a promise settled), `too-large` (a request line over 4 MB), `timeout` (a condition or promise not met in time, or a panel that didn't report hidden or shown in time), `fx-thread-timeout` (the JavaFX thread didn't run the request in time: blocked or busy), `edt-timeout` (`hide`/`show`: the EDT didn't run the dock call or the state read in time), `not-docked` (`hide`/`show` on a panel not docked with `ReactiveDocking`), `busy`, `internal`.

**Threads and timeouts.** The hook's own threads accept and serve connections. The EDT gets only `hide`'s and `show`'s short tasks (the dock call, then reading the panel's state every 25 ms) and the dialog operations' (reading the open dialogs every 50 ms; pressing a button, as a task of its own that the hook's thread queues only after the read returned in time, so the hook never waits on what the button's listeners do, such as showing the next dialog, and a read it gave up on never presses), queued with `invokeLater`; they never wait on anything, the JavaFX thread included, and a task the EDT hasn't run by the deadline is skipped if it runs later: a press the EDT hasn't run by the deadline is cancelled and answered `edt-timeout`, and never happens later. The hook never answers a dialog by itself, and only presses buttons of dialogs already open. JavaFX dialogs are not seen. Page work is a short task on the JavaFX thread (`Platform.runLater`), one at a time: a promise or a condition is polled (every 25-50 ms), never waited for on the JavaFX thread. Each request has a deadline, `timeoutMs` (default 30000, at most 120000); a task the JavaFX thread hasn't run by then is skipped if it runs later. The client waits for the answer up to the timeout plus 5 s.

**TAKX's "start these plugins?" dialog** (TAKX 5.8.0, seen through `hook dialogs` in an isolated session, #228). When a plugin hot-loads a jar holding a new app plugin through TAKX's own load path (`loadPluginJars`, run on the EDT, #153), TAKX shows a modal `JOptionPane` and `loadPluginJars` returns only once it is answered:

| | TAKX 5.8.0 |
|---|---|
| Kind | a modal `JDialog` holding a `JOptionPane` (`optionPane: true`), YES_NO, always on top on Linux |
| `title` | `Input` (TAKX passes no title; that is Swing's default for it) |
| `text` | `New App Plugin(s) added - Do you want to start these plugin(s):\n\n<name>`, one app's descriptor name per line (e.g. `takx-reactive session probe`) |
| `buttons` | `Yes`, `No`, `Close` (all enabled; `Close` is most likely the title bar's close button of TAKX's look and feel, a `JButton`: it closes the dialog unanswered, which TAKX treats as not Yes) |

It lists the app plugins in the jars just loaded. `loadPluginJars` returns only after it is answered; while it is open the EDT runs the dialog's modal loop, so other EDT events, the hook's included, still run. Measured in an isolated session: `Yes` started the app at once (on the EDT) and `loadPluginJars` returned; `No` left the app installed and not started.

`Yes` starts the listed apps (TAKX does not remember that across a restart, #153); `No` leaves them installed and not started. A test answers it with `takx-reactive hook answer Yes --text 'Do you want to start these plugin(s)'`, started before or after the install: `answer` waits for the dialog.

**The example, driven only through the hook** (`example/e2e/`): `run-hook-e2e.sh` builds the dev runtime, the example and the CLI, and runs an isolated session with `--checks none` (the example runs none of its own checks) and `hook-e2e.mjs` as `--cmd`: the panel waited for and listed, the hook directory's modes, `eval` (a value, an object, a promise), a nav click and the page it shows, `text`, `fill` into a React input, a screenshot, a JavaScript error, a never-settling promise answered `timeout` in bounded time, an unknown panel, a raw request with a wrong token refused, the panel hidden and shown again (#205: paused, the page told, `hide` again changes nothing, resumed with its state kept), no modal dialog open and an `answer` with none to answer failing `no-dialog` in bounded time (#228), back to Home. It writes `hook-e2e.json` to the results channel. `run-hook-e2e.sh --release` installs the release runtime instead and checks that TAKX's log has the refusal, the directory stays empty and the client exits 2.

## Probe plugin

`probe/` is an app plugin (`dev.atakreactive.takx.probe/Session Probe`, results id `takx-probe`), built with `probe/build.sh` (`javac --release 17 -proc:none` against `/opt/TAKX`, like the spike). Check sets:

- `all` (any name except the two below): `edt-round-trip`; `map-starts-clean` (no marker named `takx-probe-marker` exists, so map state didn't leak from an earlier session); `map-drop-marker` (drops one).
- `fail`: the same plus `deliberate-failure`.
- `hang`: writes nothing, to test the cap.
- `fail-run2`, `hang-run2`: like `fail` and `hang`, but only in run 2 and later of a `--runs` session.
- `hang-edt`: writes one passing check to `takx-probe.json.partial`, blocks TAKX's EDT for 25 s in `blockEdtForSelftest`, logs the thread dump marker, and never writes results.

Every set reports `session-run` (run number and ProjectData). In run 2 and later, `map-starts-clean` is replaced by `map-kept-across-restart`: the marker run 1 dropped must still be on the map, which shows the run reused the ProjectData and TAKX saved it on the clean stop.

`probe/selftest.sh` runs the scenarios against the real TAKX through `takx-session.sh`: pass, fail, cap, two concurrent sessions, lock timeout, SIGKILL mid-session, Ctrl-C mid-session, a reused `--out`, a missing `--expect`, skip-only results, two JSON documents in one file, SIGKILL of a session that stopped the owner's TAKX, `--hold`, and for `--runs 2`: a pass (two TAKX processes on the session's ProjectData, lock held in run 2, nothing under the owner's ProjectData written since run 1 started), a failure only in run 2, the cap hit in run 2, Ctrl-C in run 2, out-of-range `--runs`, a first stop that needs SIGKILL (still passes), and TAKX dying after run 1's results (exit 3); and for #41: a plugin blocking the EDT and asking for a dump (dumps on the request and at the cap, the EDT's frame named in `session.log`, the partial results counted), the same with the SIGQUIT fallback, an external SIGTERM reported as such, and (no TAKX needed) the session's `takx.log` slice across log4j rotations: exactly the session's lines, never an older file's dump marker; and for #59, on a throw-away X server (`Xvfb`, else `Xephyr`; `SELFTEST_XSERVER` picks one) that the selftest kills, never the desktop: the server dying during TAKX's startup and coming back (lost display reported, retried, passes on a fresh ProjectData), dying in both attempts (exit 6; the display is back seconds later and the owner's TAKX is restarted on it), dying for good (waits `TAKX_DISPLAY_WAIT`, exit 6; the owner's TAKX isn't started on the dead display and `owner-pending` is kept), gone before the session (exit 6, TAKX untouched), TAKX killed during startup with the display up (still exit 3, no retry), the server stalled (SIGSTOP for 7 s) during startup and during `--cmd` (a normal PASS, the command not killed), the server frozen for good during startup (exit 6, a lost display), and frozen until the cap (exit 2 with `displayAtCap: unresponsive`). The owner's TAKX is never left on the throw-away display: the selftest moves it back to the real one with `--hold` before killing that server. For #78's `--hand-over`, with a stand-in for the CLI that follows the contract (installs the probe, backs up into `XDG_STATE_HOME` and, carelessly, into folders inside the install, writes the probe's auto-start entry into the throw-away ProjectData, starts and stops TAKX): a normal hand-over (PASS, one TAKX on the throw-away ProjectData, backup folders moved out, owner's ProjectData identical, owner's TAKX restarted), the command SIGKILLing itself halfway through copying the jar (exit 1, half jar moved out, baseline back), the command leaving TAKX running like `dev` (PASS once the results arrive; the session stops that TAKX with SIGTERM), the command writing into the owner's ProjectData and starting TAKX on it (that TAKX SIGKILLed, exit 1 with two violations, owner's ProjectData put back byte-identical), the session SIGKILLed mid-hand-over (the next session undoes it from the snapshot, including the owner's ProjectData, and passes), and the usage rules. `handover-install-edit` (the command edits both vmoptions, moving `-Dprojectdata.dir`, and deletes a file: FAIL, all three put back byte-identical, the owner's TAKX restarted without the edits), `handover-install-stuck` (a change to an 18 MB file: FAIL, reported once and named, `installRestored: false`, owner's TAKX not started, the next session exits 5, and once the file is fixed `--hold` finishes the hand-over), `handover-after-blocked` (after a blocked hand-over, a `--hand-over true` session and a normal session each exit 5 and report the block once: one quarantine folder, one warning, the path once in `installDiffers`; #92), `handover-install-dir` (the command deletes `conf/`: FAIL, files and folder modes put back, owner's TAKX restarted), `handover-marked` (the real TAKX started with the fake marker still counts: watched, results awaited, stopped). For #121: `handover-leftovers` (the command starts a `sleep` and a listener in the background and exits 0, then 1: both are killed and logged, the port is free, PASS and FAIL by the exit code), `handover-leftovers-takx` (the command leaves TAKX and a `sleep` in its own process group and exits 0: only the `sleep` is killed from the group, `stop_takx` stops that TAKX with SIGTERM after the results, PASS), `cmd-leftovers` (`--runs 2`, each run's `--cmd` leaves a `sleep`: run 1's is killed before run 2, run 2's in cleanup, PASS). `fake-takx`: a process whose command line matches TAKX's but carries `-Dtakx.reactive.fake=1` stays up through a session and a hand-over, unsignalled and unmentioned. For #126 (the #59 scenarios above run with `TAKX_SESSION_DISPLAY=real`, since they kill the display TAKX is on; the throw-away Xephyr draws into a never-mapped window too): `pass`, `cap`, `interrupt`, `crash` and `handover` also check that TAKX started only on the private display and that the private server is gone afterwards (after a SIGKILL of the session: within 5 s, by its watchdog), and the hand-over command got the private `DISPLAY`; `private-display` (TAKX and `--cmd` see the private `DISPLAY`, one screen, no TAKX or Xephyr window mapped on the desktop, the desktop's focus unchanged, the owner's TAKX back on the real display), `private-display-lost` (the private server SIGKILLed during startup: a lost display, a new private server, PASS on attempt 2), `private-owner-wm` (a window manager restart on the owner's display, here the throw-away server: logged, PASS, no lost display), `private-owner-crash` (the owner's X server dies and comes back during `--cmd`: logged, PASS; with Xephyr via the retry), `private-real` (the opt-out runs on `$DISPLAY`; with Xvfb or Xephyr missing, forcing it falls back with the loud warning), `private-usage`, `private-group-kill` (a SIGKILL of the session's whole process group: the watchdog stops the private server; with the watchdog SIGKILLed too, the next session reaps the server and keeper), `private-leftover-mismatch` (a leftover record whose pids now belong to other processes named `python3`, like the keeper, by start time and by command line: nothing is signalled, both are logged; a display number with a lock file is skipped), `private-startup-kill` (a SIGKILL after the private server is forked and before the session logs it: the watchdog stops the server and keeper; with the watchdog and the whole group SIGKILLed, the next session reaps both from the record), and every private display is `:100` or higher. For #150's `--isolated` (run beside the owner's TAKX when it is running; they never start it): `isolated` (a probe session on the copy: PASS, the owner's TAKX left exactly as it was, `--cmd` gets the copy as `TAKX_HOME`, the classic process pattern doesn't match its TAKX, renamed argv[0] and `oom_score_adj` 1000, jcommoncommo extracted into and mapped from the slot's tmpdir, never `/tmp/jcommoncommo`), `isolated-parallel` (two sessions started together run their TAKX at the same time in different slots and displays, both PASS), `isolated-beside-classic` (a classic session stops and restarts the owner's TAKX while an isolated session runs: both PASS, the isolated TAKX survives, the classic session never mentions it, the isolated one saw the lock held), `isolated-kill` (the session's process group SIGKILLed: the slot watchdog stops its TAKX, removes the work dir and frees the slot within seconds; the next session in the slot finds nothing left and passes), `isolated-kill-all` (the session and both watchdogs SIGKILLed: the next session in the slot stops the leftover TAKX, reaps the display and removes the work dir, then passes), `isolated-handover` (the fake CLI installs into and starts the copy: PASS, nothing lands in `/opt/TAKX`), `isolated-handover-foreign` (a TAKX the command starts outside its copy is SIGKILLed: exit 1 with a violation), `isolated-slots` (every slot busy, or too little memory: exit 4 after `--lock-wait`, no TAKX started), `isolated-runs` (`--runs 2`: the memory gate before each start), `isolated-sweep` (a dead session's TAKX left in slot 2 is stopped by the next session, which takes slot 1), `isolated-usage`; every isolated scenario also checks that its TAKX ran with its own settings, no violation, no shared file or fixed port, the owner's side unchanged or explained, the install's `plugins/` untouched, the copy's TAKX stopped, the work dir removed, the slot free, and the private display as above. `scripts/test/takx-session-isolated.test.sh` (CI) covers what needs no TAKX. After every classic scenario, `plugins/` must equal its listing from when the selftest started (names, sizes, mtimes and sha256s, the owner's own jars included; #244), and the display scenarios compare each session's `plugins-before.txt` with its `plugins-after.txt`. `scripts/test/takx-session-owner-plugins.test.sh` (CI) drives a classic session through every exit path on a fake install with a fake TAKX: pass, fail, cap, SIGTERM, a SIGKILL recovered by the next session or by `--hold`, an owner's jar changed while set aside (exit 5, the owner's TAKX not restarted), and in a recovery, jars the killed session's `--cmd` dropped into `plugins/` (quarantined) next to jars the owner added or upgraded after the kill (kept, #249), and with no owner's display (`DISPLAY` unset, or not answering) `--hold`, a classic session due to restart the owner's TAKX and a waiter giving up refusing before anything is stopped (#256).

## check-release.sh

```sh
scripts/check-release.sh                 # all: source + jars (build everything first)
scripts/check-release.sh source          # no TAKX jars: versions example-version readme-status sdk-dist cli-dist scaffold pack
scripts/check-release.sh jars            # bridge-jar runtime-jars example-jar gradle-plugin-jar
scripts/check-release.sh all unpublished # publish.yml: also refuse a version already on npm or Maven Central
scripts/check-release.sh all published-maven unpublished-npm  # publish.yml resuming npm after the jars went out
scripts/check-release.sh cli-pin         # a release build of the CLI pins the JavaFX host jar's sha256 (publish.yml's build job)
scripts/test/check-release.test.sh       # each check made to fail on a fixture (needs the SDK and CLI built, and a JDK)
```

Full run, as the ticket verifies it (needs the TAKX jars for the Gradle build):

```sh
./gradlew build && (cd sdk && npm ci && npm run build) && (cd cli && npm ci && npm run build) && scripts/check-release.sh
```

Each problem is one line (an `::error::` annotation in GitHub Actions), and the script exits 1 if there were any.

- **versions:** `version.txt` is canonical `major.minor.patch` or a pre-release like `0.2.0-rc.1` (no leading zeros, also not in a numeric pre-release identifier like `rc.01`; no build metadata; no SNAPSHOT), and equals `sdk/` and `cli/` `package.json` and both lockfiles' root versions.
- **example-version:** `example/version.txt` is valid semver.
- **readme-status / readme-released (#183):** `README.md`'s status line (the first `> **Status:` line) names `version.txt` as a whole version (not `1<v>`, `<v>.1` or `<v>-rc.1`) and doesn't say "not released", "unreleased" or "not published". `readme-released`, added to every run with a registry check (like `publishable`), also fails while the line says "in development" or "in progress"; other runs print a notice. The release edit is in [docs/releasing.md](../docs/releasing.md#before-a-release).
- **sdk-dist / cli-dist:** `SDK_VERSION` in `sdk/dist` (ESM and CJS), and the built CLI's `--version`, banner and `npx <package>@latest` hint.
- **scaffold:** `takx-reactive init` without `--local` (and with `TAKX_REACTIVE_LOCAL` unset). Every `dev.atakreactive:<artifact>` the scaffold or the CLI references, in string or Gradle map notation (`group: 'dev.atakreactive', name: …, version: …`; any other use of the group in the scaffold's Gradle files fails as unreadable, and so does any resolution override: `useVersion`, `useTarget`, substitutions, `force`, `strictly`/`require`/`prefer`), (the CLI's `dev` resolves `takx-runtime-dev`) must be one the Gradle build publishes (the `artifactId`s in `*/build.gradle`), at `takxReactive.version` = `version.txt`. The scaffold builds with the takx-reactive Gradle plugin (#265): it has no `takx-reactive.gradle`; `build.gradle` applies `dev.atakreactive.takx-reactive` by id; `settings.gradle` resolves it at `takxReactiveVersion`, read from `takxReactive.version`; every `dev.atakreactive` plugin id it names is one the build publishes (a plugin marker in `publish-coords.sh`, from `id = '…'` in `gradle-plugin/build.gradle`) at that version. Dev's init script reads the plugin's `takxReactive.version`. The plugin's source references only published `dev.atakreactive` artifacts, `takx-bridge` and `takx-runtime` among them, and the plugin's version is `version.txt`. The scaffold sets no `takxReactive.mavenLocal`, and pins `@takx-reactive/sdk` to exactly `version.txt`.
- **pack:** `npm pack --dry-run --json` (lifecycle scripts run, as at publish). Must ship: the SDK's `dist/index.{js,cjs,d.ts,d.cts}`; the CLI's `THIRD-PARTY-NOTICES` (the Gradle wrapper's Apache-2.0 licence), `dist/index.cjs`, every file under `cli/src/templates` and the Gradle wrapper; each package's own `LICENSE` once its `license.txt` line (#100, #109) is a real licence, with that licence's text and a `"license"` field equal to the line. Must not ship, anywhere including `dist/`: tests, `src/`, keys and credentials (`.env*`, `.npmrc`, `.netrc`, `id_rsa*`/`id_ed25519*`…, `*.pem`, `*.key`, `*.p12`, `*.pfx`, `*.jks`, `*credential*`, `*secret*`, `.git-credentials`, `.ssh/`, `.aws/` and similar), `takx/`, `node_modules/`, or any archive (`tgz`, `zip`, `jar`, …) but the Gradle wrapper jar. Nor TAKX's internals (#140): no TAKX jar list (by name, or a file with a `takx-version` line), and, when the private list is at hand (`$TAKX_JAR_LIST` or `takx/takx-jars-<v>.txt`; CI downloads it except on fork PRs), none of what it names (`takx-list-tokens.sh`'s forms) but the three compile jars' and the Maven dependencies'. Failures name the file, never the match.
- **bridge-jar / runtime-jars / example-jar:** `BridgeInfo` from the built bridge jar and from the copy inside the example jar (`bridge=` and `takx=`), and `RuntimeBuildInfo.VERSION` in the release and dev runtime jars.
- **gradle-plugin-jar** (#268): `PluginBuildInfo.VERSION` in `gradle-plugin/build/libs/gradle-plugin-<v>.jar` (the takx-reactive line the plugin applies by default, and the version it is published under) equals `version.txt`, and its `META-INF/LICENSE` is `cli/LICENSE` once `license.txt`'s `cli=` is real (the plugin carries the CLI's licence, #262).
- **cli-pin** (never in a group: a dev build has no pin): the built CLI's `install-runtime --help` names a sha256 for `plugin.takx-reactive-javafx-<hv>.jar` (#182, #307; `hv` from `javafx-host/version.txt`), equal to the built `javafx-host/build/libs/plugin.takx-reactive-javafx-<hv>.jar` (reproducible), or to `$CLI_PIN_EXPECTED` when set. The CLI is built with the pin from `TAKX_REACTIVE_JAVAFX_HOST_SHA256` (`cli/pins.ts`, read by `cli/tsup.config.ts`; a malformed value, or the 0.2 `TAKX_REACTIVE_RUNTIME_SHA256`, fails the build).
- **Registry checks** (network, never in a group). A version can never be published twice, not even after it was unpublished (rixau/atak-reactive PR #42):
  - `unpublished-maven`: no published coordinate (`publish-coords.sh`: the jars, the Gradle plugin and its marker) has a POM on Maven Central at `version.txt`.
  - `unpublished-npm`: neither npm package has `version.txt` in its packument's `time` map (an unpublished version leaves `versions` but stays in `time`, and npm refuses to reuse it).
  - `published-maven`: every published coordinate, the plugin marker included, *is* on Central at `version.txt`.
  - `publishable`: every component in `license.txt` has a real licence (not `PENDING`) and neither `package.json` has `"private": true` (#100, #109). Every run with a registry check includes it, so a publish or resume run fails while the license is unpicked. Plain local runs only print a notice (in `pack`). `check-license.sh` stays the full license gate.
  - `unpublished` = `unpublished-maven unpublished-npm`. Anything the registries don't answer clearly (timeouts, 429s, 5xx) fails.

### How publish.yml (#104) calls it

Maven Central goes first, npm only after it (rixau/atak-reactive PR #42: npm must never advertise coordinates that aren't published). The owner's steps are in `docs/releasing.md`; the reasoning in #104.

- **Fresh release:** the `gates` job runs `scripts/check-release.sh versions example-version unpublished` before anything is built, and `build` stages the bundle, sets the CLI's runtime pin from the staged jar (`publish-release-assets.sh runtime-sha256`), builds the CLI and runs `scripts/check-release.sh all cli-pin` on what it built; `npm-publish` runs `published-maven` again right before npm.
- **Finishing a half-done release** (the jars reached Central and the npm half failed): don't run the Maven job again. Dispatch `mode: resume-npm`: it checks out **the commit the jars were built from** (read from their POMs' `<scm><tag>` on Central by `publish-maven.sh published-commit`), `gates` runs `versions example-version published-maven unpublished-npm` and `build` runs `all cli-pin` on that commit (the CLI's pin from the runtime jar on Central, since the rebuilt jars aren't byte-identical), then npm only is published. `published-maven` makes sure every jar really is on Central first. If only some jars reached Central, Central needs a new version: there is no partial-Maven resume. Within 30 days, "Re-run failed jobs" on the original run is simpler: same commit, same tarballs.
- **Dry runs** (PRs, pushes, dispatches with `dry-run`) run the same checks but turn registry and license failures into warnings.
