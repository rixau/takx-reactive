# Windows in 0.1.0: the CLI's `init`, `build` and `preflight` are supported; `dev` and `build --install` refuse

**Decision:**
- **Supported on Windows in 0.1.0**, and proven on `windows-latest` in CI (`windows-smoke-kit`, `cli-windows`):
  - `init`, including `--local` and re-running it to upgrade;
  - `build` without `--install` (the project's `gradlew.bat` with real Gradle, then the jar check);
  - `preflight`, which reads `<TAKX>\TAKX.exe`, `load\platform-*.jar`, `plugins\` and the `.vmoptions` files.
- **Not supported on Windows in 0.1.0:** `dev` (every subcommand, `--restore-runtime` included) and `build --install`,
  with its `--yes`, `--force` and `--start`. On `win32` they exit 1 before reading the project or touching TAKX
  (`refuseOnWindows`, `cli/src/lib/platform.ts`), and say how to install by hand: run `build`, close TAKX, copy the jar
  into `<TAKX>\plugins`. Their help says "Linux only".
- **Why they refuse rather than run:** both find a running TAKX by reading `/proc`, stop it with SIGTERM/SIGKILL, check
  `scripts/takx-session.sh`'s lock with `flock`, and keep backups under `XDG_STATE_HOME`. Windows has none of these.
  `findTakxJvms` returns nothing there, so `build --install` would think TAKX isn't running and replace jars under a
  running TAKX. `dev` would also start a second TAKX on the same ProjectData. Refusing is the safe failure.
- **Windows fixes this needed**, all small, found by the new CI jobs:
  - `build` runs `gradlew.bat` through `cmd.exe`, which gets one unquoted command line. A project or temp folder with
    a space (`C:\Users\Jane Doe\...`) broke it: it now runs `gradlew.bat` by name in the project folder and quotes
    arguments with spaces.
  - `init --local` runs `npm pack` through `cmd.exe` on Windows, where npm is `npm.cmd`. Node runs `.cmd` files only
    through a shell. Without this, `--local`, the only way to build against unpublished artifacts, failed on Windows.
  - In the example's own build (not the CLI): `npm.cmd` for its web build, as the scaffold's `takx-reactive.gradle`
    already does. Its jar check now reads zip entry names, because `zipTree` paths have backslashes on Windows.
- **The CLI's own test suite on Windows** (`cli-windows`) runs the test files of the supported commands. Tests that
  drive fake JDKs and Nodes made of POSIX shell scripts and symlinks are skipped there, with that reason in the test
  file. `windows-smoke-kit` runs preflight against the runner's real JDK and Node instead. Two expectations became
  platform-aware: an absolute path on Windows, and `dev`'s refusal. Windows checkouts in CI use LF
  (`core.autocrlf false`), as the npm package does. With CRLF, the templates `init` writes would differ from what any
  user gets.

**Context:** #107 (Phase 5, the Windows smoke test kit). Its acceptance criteria ask for the CLI's
`init`/`build`/`preflight` tests on Windows, "or a decision file records which CLI commands 0.1.0 supports on Windows
(`dev` reads `/proc`, so it likely doesn't)". This does both. The Windows smoke test itself (#113) needs no CLI: it
uses `scripts/windows-smoke.ps1`.

**Options considered:**
- **Port `dev` and `build --install` to Windows** (find TAKX with `Get-CimInstance`/WMI or `tasklist`, stop it with
  `WM_CLOSE` then `TerminateProcess`, keep backups under `%LOCALAPPDATA%`, replace the `flock` check). Rejected for
  0.1.0: it is a second implementation of the riskiest code in the CLI, the code that stops TAKX and writes to its
  install and ProjectData, and nothing can test it against a real Windows TAKX before #113. TAKX's own launcher
  behaviour on Windows is unconfirmed too (`docs/windows-smoke-test.md`, "Assumed"). Deferred: a follow-up after #113
  shows how TAKX behaves on Windows.
- **Leave them unguarded and document "Linux only".** Rejected: `build --install` would silently replace jars under a
  running TAKX, and `dev` would start a second one.
- **Refuse all of the CLI on Windows.** Rejected: `init`, `build` and `preflight` work there, and CI proves it.
  Authors on Windows can build their plugin and install it by hand.
- **Run the whole CLI suite on Windows**, porting the fake TAKX (a bash launcher found through `/proc`) and the
  fake toolchains to Windows. Not done: they test `dev` and `install`, which don't run there, and the code paths that
  do run on Windows are covered.

**Consequences:**
- An author on Windows can `init`, `build` and `preflight`, then installs by hand with TAKX closed. There is no hot
  reload against TAKX on Windows; `dev serve` (Vite only) also refuses, to keep the rule simple. That is a gap
  compared with Linux, listed for the owner.
- An intentional platform difference in the CLI. A later version that ports `dev`/`install` removes `refuseOnWindows`
  from those commands, and `cli/test/windows-scope.test.ts` tells it what to change.
- `ExecOptions` gained `shell`, for running a `.cmd` on Windows only. Its arguments must be quoted by the caller.
- Two more CI jobs on `windows-latest`. `windows-smoke-kit` needs the TAKX jars, so it is skipped on fork PRs
  (`jar-jobs-deferred` names it). `cli-windows` needs nothing private.

**Made by:** implementer agent, #107.
