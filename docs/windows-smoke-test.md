# Windows smoke test

The Windows smoke test runs the example plugin's Test page in TAKX on Windows, headlessly, and gives a verdict. It is an
exit criterion of #1 and the owner's ticket #113. The loop has no Windows TAKX, so this kit (#107) is everything needed
to run it in one sitting:

- `scripts/windows-smoke.ps1` does the run;
- this page covers the prerequisites, the commands, what to send back, and a short manual checklist for what the
  headless run can't see.

The `windows-smoke-kit` CI job has already run the script on `windows-latest` against a fake TAKX folder, for every
outcome and with the jars from the same commit. What only a real Windows TAKX can show is listed in "What CI proved and
what it didn't".

## Prerequisites

- **Windows 10 or 11, x64**, with **TAKX 5.8.x** installed. Windows on ARM isn't supported: the bundled JavaFX is x64.
- **Windows PowerShell 5.1**, which comes with Windows. PowerShell 7 works too. Nothing else needs installing.
- **Permission to write `<TAKX>\plugins`.** If TAKX is under `C:\Program Files`, run PowerShell **as administrator**.
  The script checks this first and stops if it can't write there.
- **About 1 GB free.** The JavaFX host jar is about 86 MB, and JavaFX unpacks about 108 MB of native libraries into
  `%USERPROFILE%\.openjfx\cache` on first start. That cache is kept, as on Linux. TAKX also expands the plugin jars into
  its temp folder at every start.
- **TAKX closed, with your work saved.** The script won't start while TAKX is running, and it never stops your TAKX.
- **The script.** Either a checkout of this repo, or just `scripts\windows-smoke.ps1` saved anywhere.
- **The two jars**: the JavaFX host and the example. See the next section.

## Get the jars

You need the JavaFX host, `plugin.takx-reactive-javafx-<hv>.jar` (about 86 MB, OpenJFX for Linux and Windows, see
#102), and `plugin.takx-reactive-example-<v>.jar`, built on takx-reactive 0.3, which carries its own runtime (#298).
There is no runtime jar to install since 0.3: the script ignores one it finds among the jars, and sets aside any
`plugin.takx-reactive-runtime-*` jar in `<TAKX>\plugins` for the run, since it would put a second JavaFX into TAKX.

**There may be no GitHub release to download yet.** Previews became pre-releases (`example-preview-pr<N>`) only once
the licence was set (#141, #109); until then they were workflow artifacts only
(#105). If a PR's comment links a pre-release, download both
jars from it; otherwise use option A or option B.

### A. From a workflow run (recommended)

Every same-repo PR that touches the example, the libraries or the runtime builds the example jar, the JavaFX host jar
and a `SHA256SUMS` file (the preview ships the host from #311 on; an older preview's runtime jar can't be used). It uploads them as the workflow artifact `example-preview-pr<N>`, kept for 14 days.
The PR's "Example preview" comment links it. You need to be signed in to GitHub to download it.

To build them from any branch (for example `release/0.3.0`), use a dry run, which creates no release:

```sh
gh workflow run publish-example.yml -R rixau/takx-reactive --ref release/0.3.0 -f dry-run=true
gh run list -R rixau/takx-reactive -w publish-example.yml -b release/0.3.0 -L 1     # note the run id; wait for it to finish
gh run download <run id> -R rixau/takx-reactive -n example-v0.2.0 -D takx-jars
```

The artifact is named for the example's own version (`example/version.txt`, still 0.2.0 on `release/0.3.0`), not
takx-reactive's; `gh run view <run id>` lists it. Use a branch with `javafx-host/` (0.3 on): an older branch's kit has a
runtime jar and no host, which the script refuses.

In a browser, the same files are at Actions → **Publish example** → the run → **Artifacts**. Pass the downloaded
`.zip` as it is; the script unpacks it. When `SHA256SUMS` is there, the script checks both jars against it.

### B. A local build

On Linux, with the TAKX jars available (`/opt/TAKX`, or `scripts/download-takx-jar.sh`):

```sh
scripts/build-example.sh ~/takx-jars      # example + JavaFX host + SHA256SUMS, checked (#311)
```

Copy the folder to the Windows machine.

On Windows, you need JDK 17 and Node 22. Point the build at your TAKX install's jars (adjust the TAKX folder):

```powershell
$t = 'C:\Program Files\TAKX'
$env:TAKX_PLATFORM_JAR      = "$t\load\platform-5.8.0.jar"
$env:TAKX_KERNEL_ENGINE_JAR = "$t\modules\gov\tak\kernel\main\takkernel-engine-9.11.5.jar"
$env:TAKX_KERNEL_SHARED_JAR = "$t\modules\gov\tak\kernel\main\takkernel-shared-9.11.5.jar"
.\gradlew.bat :javafx-host:jar :example:jar
# then: -HostJar javafx-host\build\libs\plugin.takx-reactive-javafx-1.0.0.jar -ExampleJar example\build\libs\plugin.takx-reactive-example-<v>.jar
```

## Run it

From the folder that holds `scripts\` (or wherever you saved the script):

```powershell
# 1. See what it found and would do. Changes nothing in TAKX.
powershell -ExecutionPolicy Bypass -File scripts\windows-smoke.ps1 -JarDir C:\Users\me\Downloads\example-v0.2.0.zip -DryRun

# 2. The run (about 5 minutes; the cap is 15).
powershell -ExecutionPolicy Bypass -File scripts\windows-smoke.ps1 -JarDir C:\Users\me\Downloads\example-v0.2.0.zip
```

Check the dry run's lines for `TAKX:`, `your ProjectData:` and the two jars. If the TAKX folder or ProjectData is wrong
or wasn't found, pass `-TakxHome` and/or `-OwnerProjectDataDir` (see "Paths" below).

A TAKX window opens. Leave it alone: the example's panel docks, the Test page runs, and TAKX closes on its own. The last
line is the verdict, in the same form as a Linux session:

```
windows-smoke: PASS (exit 0) checks pass=… fail=0 skip=… missing=0 plugins=restored 212s out=C:\takx-reactive-smoke\20261201T101500Z
```

Exit codes, and `summary.json`, are those of `scripts/takx-session.sh` (`scripts/README.md`, "Exit codes"):

| Exit | Meaning |
|---|---|
| 0 | PASS |
| 1 | A check failed (the failing checks are printed above the last line), or a violation: TAKX used your ProjectData, or your ProjectData changed |
| 2 | Results missing or invalid, no check passed, or the cap was hit |
| 3 | TAKX didn't start, exited during startup, or didn't show within `-StartSeconds` that it runs on the throw-away ProjectData |
| 4 | Another run of the script is in progress |
| 5 | Environment: no TAKX install, TAKX running, `plugins\` not writable, or `plugins\` couldn't be put back |
| 64 | Bad input: jars missing or wrong, a non-empty `-OutDir` |

Useful options: `-CapSeconds` (900), `-StartSeconds` (180), `-StopSeconds` (20), `-OutDir`, `-KeepData` (keep the
throw-away ProjectData), `-Checks all` (every check set, not just the Test page). `Get-Help scripts\windows-smoke.ps1
-Detailed` lists them all.

## What it does to your machine

- **`<TAKX>\plugins`** is copied to `<out>\plugins-backup` and hashed. Any `plugin.takx-reactive-runtime-*`,
  `plugin.takx-reactive-javafx-*` or `plugin.takx-reactive-example-*` jar already there is set aside, and the two jars are copied in. Afterwards, in a
  `finally` block that also runs on Ctrl-C, `plugins\` is put back byte for byte: what the run added is removed, and
  what it set aside is copied back. Files Windows still holds open are retried for 30 s. The last line says
  `plugins=restored`, or `NOT-RESTORED` with the backup's path. Your other plugins stay in place for the run and are
  listed in `session.log`.
- **Ctrl-C** stops the run cleanly: TAKX is stopped, `plugins\` put back, and the run ends with `INTERRUPTED (exit
  130)` and a `summary.json` that says so.
- **If the window is closed or the script is killed** half way, it leaves `pending.json` in
  `%LOCALAPPDATA%\takx-reactive\windows-smoke`. The next run undoes it first. To only undo it:
  `powershell -ExecutionPolicy Bypass -File scripts\windows-smoke.ps1 -Restore`.
  - **Stopping TAKX.** It stops only that run's own TAKX, recognised by its process id, creation time and command line
    together. If any other TAKX is running (yours, for example), it stops nothing and asks you to close TAKX.
  - **Restoring `plugins\`.** It undoes only what that run changed. It removes the jars it installed, only if they
    are still the run's bytes, and puts back the jars it set aside, only where nothing has taken their place. Jars you
    added or replaced since are left, and reported.
  - **Your preference files** are never overwritten at this point, because they may hold settings you made since. A
    difference from the copy taken before the run is reported, with the copy's path.
- **Your ProjectData is never used.** As in a Linux session (#4),
  TAKX starts with `-J-Dprojectdata.dir=<out>\takx-data`, a fresh ProjectData that the script seeds with
  `LocalProgramProperties.xml` and the example's auto-start entry, and deletes at the end. Your `ProgramProperties.xml`
  and `LocalProgramProperties.xml` are backed up and put back if anything changed them. A list of every file in your
  ProjectData (size and time) is compared before and after, and any change fails the run (`owner-projectdata-diff.txt`).
  If TAKX logs any ProjectData other than the throw-away one, or your ProjectData changes before TAKX has shown it uses
  the throw-away one, TAKX is killed at once, without saving.
- **TAKX is started once and stopped once.** The script asks its window to close, then kills it after `-StopSeconds`. A
  "save the project?" prompt would be killed, which is fine: that project is the throw-away one. The script only ever
  stops a process that matches the one it started: the same process id, creation time and command line. A process
  that TAKX itself started counts too, and is recorded the same way.
- **Nothing else is written** outside `<out>` and the state folder, apart from what TAKX itself writes: its log, its
  temp folder and the JavaFX cache.

## Paths: found, not guessed, with overrides

| What | How the script finds it | Override |
|---|---|---|
| TAKX install | `$env:TAKX_HOME`, then a registry uninstall entry named `TAKX…` (`InstallLocation`), then a running TAKX's folder, then `%ProgramFiles%\TAKX`, `%LOCALAPPDATA%\Programs\TAKX`, `C:\TAKX` | `-TakxHome` |
| Launcher | `<TAKX>\TAKX.exe` | (none) |
| Your ProjectData | `-Dprojectdata.dir` in `TAKX.vmoptions` and the files it `-include-options`, the last one winning as Java reads them; then `<TAKX>\Where is my ProjectData dir.txt`. `ProjectData` is under that folder. | `-OwnerProjectDataDir` (the folder that holds `ProjectData`) |
| TAKX's log | `<TAKX>\takx.log` | `-TakxLog` |
| TAKX's process | any process whose executable is `<TAKX>\TAKX*.exe`, or `java(w).exe` under `<TAKX>\jre` running TAKX's main class | (none) |
| Output | `C:\takx-reactive-smoke\<UTC time>` | `-OutDir` (new or empty; no spaces) |

**Assumed, because no Windows TAKX was available to check.** Each one fails safe, and each is worth a line in your
report:

1. **`TAKX.exe` is an install4j launcher that runs the JVM in its own process and accepts `-J<vm option>`**, as the
   Linux launcher does, with `-J` options after the `.vmoptions` ones, so they win. If it ignores `-J`, TAKX starts on
   your ProjectData. The script sees that from the `ProjectData directory:` log line, or from your ProjectData
   changing, and kills TAKX. That is exit 1 with a violation; send the run's folder.
2. **TAKX logs to `<TAKX>\takx.log`**, as on Linux. If it logs elsewhere, the run still works: it confirms the
   throw-away ProjectData from the project TAKX creates in it. Pass `-TakxLog` to get the log in `<out>`.
3. **The install has `TAKX.vmoptions` with `-Dprojectdata.dir`, or `Where is my ProjectData dir.txt`**, as the Linux
   install does. Without either, your ProjectData isn't watched: the script says so, and you pass
   `-OwnerProjectDataDir`.
4. **App plugins are auto-started from `rx/program/apps/configuration` in `ProgramProperties.xml`**, as on Linux
   (`scripts/README.md`, "Starting app plugins without clicking"). If the example's panel never appears, this is the
   likely cause.
5. **TAKX closes on a window close request.** If not, it is killed after `-StopSeconds`. That is harmless, since its
   ProjectData is the throw-away one.
6. **The throw-away path has no spaces.** It goes on the launcher's command line, so `-OutDir` with a space is refused.

## What to send back

Attach to #113:

1. The console's last line, and the failing checks printed above it, if any.
2. **The whole `<out>` folder, zipped.** It holds:
   - `summary.json`: the verdict, in `takx-session.sh`'s format plus a `windows` section with the failing checks and
     violations;
   - `results\takx-reactive-example.json`: every check, with its status and detail;
   - `session.log`: what the script did and found;
   - `takx.log` (TAKX's log during the run) and `project-takx.log`;
   - `launcher.out` and `launcher.err`, plus `error.log` and `output.log` if TAKX writes them;
   - any `threads-example-*.txt`: the example's thread dump when a check hangs;
   - `owner-projectdata-diff.txt`, if there is one.

   The folder holds no credentials. It holds your Windows user name in paths, and `plugins-backup\`, a copy of your
   plugins. Delete `plugins-backup\` before you zip it if you'd rather not share those jars.
3. The manual checklist below, ticked or with notes.
4. Your Windows version and display scaling, from Settings → System → Display (for example 150%).

## Manual checklist (what the headless run can't see)

The headless run checks behaviour through the bridge and Java. These need eyes and hands (#1 exit criteria: "HiDPI and
Swing↔WebView keyboard focus are tested"). They run in your own TAKX, so do them after the scripted run:

1. Close TAKX. Copy the two jars into `<TAKX>\plugins`. If a `plugin.takx-reactive-runtime-*` (0.1/0.2), an older
   `plugin.takx-reactive-javafx-*` or `plugin.takx-reactive-example-*` jar is there, move it out first and note where
   it went.
2. Start TAKX normally, and start **TAKX Reactive Example** (app type `takx-reactive Example`) from **Plugins**.
3. Check each item below.
4. Close TAKX, remove the two jars, and move back anything you moved out.

- [ ] **Panel docks.** The example's panel docks in TAKX's main window. It shows the `Home` page, connected, with no
      blank or white panel.
- [ ] **Pin, auto-hide and pop-out.** Pin and unpin the panel, auto-hide it and bring it back. Pop it out into its own
      window, move that window, and dock it again. The page keeps its state, and doesn't reload or go blank. Note
      whether a popped-out window snaps back into the dock after about 100 ms, a known Linux issue (#1, "Known risks").
- [ ] **HiDPI.** At 150% or 200% display scaling, the page's text and controls are sharp and sized like TAKX's own
      (not tiny and not blurry). Clicks land where the pointer is (try the Test page's buttons near the panel's
      edges). If you have a second monitor with another scale, drag a popped-out panel onto it.
- [ ] **Keyboard focus, Swing to WebView.** Click into a text field on the page and type: the characters go into the
      page, not into TAKX's map or menus. Tab moves between the page's fields.
- [ ] **Keyboard focus, WebView to Swing.** Click the map or a TAKX menu, then type: TAKX gets the keys, and the page
      doesn't. Press a TAKX keyboard shortcut while the page has focus, and note what happens.
- [ ] **Copy and paste** between the page and another Windows application, both ways.
- [ ] **Closing TAKX** with the panel open: TAKX exits normally, with no error dialog, and no `TAKX.exe` is left in
      Task Manager.
- [ ] **Rendering.** Note whether the panel and TAKX look normal while the panel is resized. JavaFX picks Direct3D or
      software rendering on its own; the Test page's details say which pipeline it used.

## What CI proved and what it didn't

The `windows-smoke-kit` job (`.github/workflows/test.yml`) runs on `windows-latest`, without TAKX:

- **The jars build on Windows.** The example plugin jar (its runtime bundled) and the JavaFX host jar build there, and the example's
  results file is written and replaced in a folder whose path has spaces and non-ASCII characters (`ResultsFileTest`).
- **The script, on Windows PowerShell 5.1 and on PowerShell 7, against a fake `TAKX.exe`** that reports what it was
  given (`scripts/test/windows-smoke.test.ps1`):
  - every verdict: pass, a failing check, the cap, a start failure, an early exit, partial and invalid results;
  - a launcher that ignores `-J` (TAKX killed, your preference file put back, the other change reported);
  - a TAKX that writes into your ProjectData;
  - TAKX already running;
  - a run killed half way, then `-Restore`;
  - `-Restore` after you added or replaced jars and changed settings since the run;
  - a reused process id now belonging to your own TAKX, which is refused and never killed;
  - Ctrl-C (exit 130, `INTERRUPTED`);
  - the lock, a dry run, bad jars (a host without the Windows overlays, a 0.2 kit with a runtime jar and no host, a 0.2
    example without its own runtime, an example needing a newer host API), a `SHA256SUMS` mismatch, and the artifact
    zip as downloaded.

  After every outcome of a run, `plugins\` is byte-identical to before (after `-Restore`, except for what you changed since), your ProjectData is unchanged or reported, and no TAKX
  process is left. The jars the job just built pass the script's checks.
- **The CLI on Windows** (#107): `init --local`, `build` (real Gradle through
  `gradlew.bat`), and `preflight` against a stand-in install with the JavaFX host just built. `dev` and `build --install`
  refuse there.
- **The runtime's and the JavaFX host's tests** (`runtime-windows`, #102): JavaFX picks Windows glass, a Windows
  pipeline and WebKit's DLL from the host's overlays, every runtime and host test passes, and the host jar built there
  passes its checks.

Not proven until this smoke test runs:

- TAKX's own launcher, log and auto-start behaviour on Windows (assumptions 1–5 above);
- TAKX's module system loading the JavaFX host's Windows overlays and DLLs inside TAKX;
- the panel docking and the Test page passing in a real TAKX window;
- HiDPI, focus and rendering (the checklist).
