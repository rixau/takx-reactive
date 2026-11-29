# CLI conventions: banner, update check, output streams, no runtime dependencies

**Decision:**

1. **Version banner.** Every invocation except `--version`/`-v` prints `takx-reactive v<version>` (from `version.txt`, injected at build time) as its first line: commands, `--help`, `help <command>`, unknown commands and flags, and usage errors. `--version` prints the bare version, for scripts. This carries over rixau/atak-reactive PR #1, where a stale `npx` cache went unnoticed. atak-reactive printed its banner only for `init`/`dev`/`build`, and here every path prints it.
2. **Output streams.** The banner, progress (`step`/`done`/`warn`/`error`), the update warning and errors go to **stderr**. stdout carries only what was asked for: help text, the version, and later `--json` results or a jar path. Then `preflight --json | jq` and `$(takx-reactive build …)` work without filtering out the banner. Colour only when stderr is a TTY, `NO_COLOR` turns it off.
3. **Update check (stale `npx` warning).** After the arguments parse and before the command runs, the CLI asks the npm registry for `@takx-reactive/cli`'s `latest` dist-tag and, if it's newer, prints `Newer version available: X (running Y)` and `npx @takx-reactive/cli@latest <command>`.
   - **Bounded and silent on failure:** a 1.5 s cap on the whole lookup, body included. Offline, DNS failures, timeouts, non-2xx (including the 404 before Phase 5's first publish) and bad JSON all print nothing.
   - **Never delays exit:** the request uses `node:http(s)` rather than global `fetch`. When the cap is hit the socket is destroyed at once, and it is unref'd. With `fetch`, an aborted connect stayed pending until undici's 10 s connect timeout. On a network that drops packets (air-gapped or firewalled TAK setups), every command then took ~10.5 s to exit (review round 1 on PR #84). Measured now with `https://10.255.255.1/`: exit at 1.54 s. Tests assert it two ways:
     - against a local server that accepts and never answers, exit at ≥ 1.4 s and < 2.6 s;
     - against the non-routable address, the same bounds. The lower bound applies only when a probe shows the connect really stays pending on that runner.
   - **Registry:** `npm_config_registry` when set (as `npx` sets it, so mirrors and private registries work), else `https://registry.npmjs.org/`.
   - **Compare:** numeric semver (0.1.13 > 0.1.2), and a release beats its own prereleases. Anything that isn't a version is never "newer".
   - **Skipped:**
     - for `--help`, `--version` and usage errors (no network for those);
     - with `TAKX_REACTIVE_NO_UPDATE_CHECK` set to anything but `""`/`0`/`false` (the test kit and `test/setup.ts` set it);
     - in npm's offline mode (`npm_config_offline`, which `npx --offline` sets);
     - with `CI` set;
     - when stdout isn't a terminal (scripts, pipes, `$(…)`): the warning is for a person, and a script shouldn't pay the latency.
     - `TAKX_REACTIVE_FORCE_UPDATE_CHECK=1` overrides only the CI and terminal rules, for tests.
   - **No cache on disk:** each run asks again. A cache could hide a release published since the cached answer, which is the staleness this check exists to catch.
4. **No runtime dependencies.** The CLI keeps an empty `dependencies` for now: a ~100-line typed flag parser (`cli/src/lib/args.ts`) instead of commander/yargs, and Node's own `fetch` and `child_process`. Commands declare the flags they accept, and anything else fails with the command's usage. #76 decides separately about Vite.
5. **Node 22.** `cli/package.json` gets `"engines": { "node": ">=22" }` and tsup targets `node22`, matching `.nvmrc` and `5-node-toolchain.md`. Node 20 went end-of-life in April 2026.
6. **Test guard for TAKX.** The guard is on when `TAKX_REACTIVE_TEST_TAKX_ROOT` is set in the process environment, or in an `env` passed to a function. The process-level value wins, so a test that injects its own `env` object is still guarded. While it's on:
   - `resolveTakxHome()` and `inspectTakxInstall()` refuse a TAKX home outside that directory, and always refuse `/opt/TAKX` and `/usr/local/TAKX`;
   - `inspectTakxInstall()` refuses ProjectData under those locations or outside the directory.

   Where it's set:
   - the test kit's `cleanEnv` sets it for spawned CLIs;
   - `cli/test/setup.ts` (vitest `setupFiles`) sets it in `process.env` for every in-process test, together with `TAKX_HOME` pointing at a missing temp path and the update-check opt-out.

   So no call path in a test, including later tickets' tests, can resolve the real `/opt/TAKX` or the owner's ProjectData. #74 asked for this guard.
7. **Finding a running TAKX** goes through one API, `findTakxJvms(home)`:
   - It returns PIDs from `/proc` whose argv[0] is `<home>/jre/bin/java`, that run TAKX's main class, and that are owned by the current user (`Uid:` in `/proc/<pid>/status`). Another account's TAKX from a shared install is never returned, so the CLI never tries to stop it, even under `sudo`. The command-line matcher is internal.
   - The test kit's fake JVM carries `-Dtakx.reactive.fake=1` (`FAKE_TAKX_MARKER`). With the test guard on, only processes with the marker count as TAKX, so code under test can't see or stop the owner's TAKX. With it off, a process with the marker never counts, so a real run never touches a test's fake.
   - **Follow-up (tracked by the coordinator):** `scripts/takx-session.sh`'s `TAKX_PATTERN` is unscoped (`^[^ ]*/java .*Main_TAKX`). It should be scoped to its `TAKX_HOME` (`^$TAKX_HOME/jre/bin/java …`) and exclude `-Dtakx.reactive.fake=1`. Until then, the fake's home path contains a space, which keeps the session's pattern from matching a fake JVM. A test reads the pattern from the script and checks with a live fake and `pgrep`, including a positive control showing that pgrep sees the fake.
   - **Session lock:** a TAKX that `takx-session.sh` runs for another agent is the same user and install, so `findTakxJvms` returns it by design. #74 and #76 must respect the lock (`/tmp/takx-reactive.lock`) before they stop or start TAKX.
8. **Exit codes:** 0 for success and help, 1 for any failure, including usage errors.

**Context:** #70; rixau/atak-reactive PR #1 (banner and stale `npx`); atak-reactive `cli/src/index.ts` `warnIfOutdated` and `utils.ts` `fetchLatestVersion`/`isNewerVersion`.

**Options considered:**
- Banner on stdout (as in atak-reactive): it breaks machine-readable output, or forces `--json` to suppress the banner, which the ticket rules out.
- Running the update check in parallel with the command and printing when it answers: no delay, but the warning would land in the middle of Gradle or Vite output, or never, for a long-running `dev`. Up to 1.5 s once per command is the cost. Offline failures are usually immediate (DNS), and a measured run against the live registry (404 today) took 0.27 s in all.
- A daily cache of the registry answer (`update-notifier` style): fewer requests, but staler. It also needs a state file, which no command has yet.
- An argument-parser dependency: more weight in every `npx` download for something the CLI's small flag set doesn't need. `node:util` `parseArgs` has no typed values (ports, paths) and no per-command usage errors.

**Consequences:**
- Commands must write data with `log.out` and everything human with the other logger methods.
- A command that wants no network at all (if one ever does) still pays the check unless the env var is set.
- The test guard is a test hook in shipped code. Outside tests it's inert, since nothing else sets the variable.
- Piped and CI runs never see the stale-version warning. The banner still shows the running version on every run.
- A TAKX installed under a path with a space isn't recognised by `takx-session.sh` (its pattern stops at the first space) until the follow-up in §7. The CLI's own matcher handles it.

**Made by:** implementer agent, #70.
