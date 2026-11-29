# CLI conventions: banner, update check, output streams, no runtime dependencies

**Decision:**

1. **Version banner.** Every invocation except `--version`/`-v` prints `takx-reactive v<version>` (from `version.txt`, injected at build time) as its first line: commands, `--help`, `help <command>`, unknown commands and flags, and usage errors. `--version` prints the bare version, for scripts. This carries over rixau/atak-reactive PR #1, where a stale `npx` cache went unnoticed. atak-reactive printed its banner only for `init`/`dev`/`build`, and here every path prints it.
2. **Output streams.** The banner, progress (`step`/`done`/`warn`/`error`), the update warning and errors go to **stderr**. stdout carries only what was asked for: help text, the version, and later `--json` results or a jar path. Then `preflight --json | jq` and `$(takx-reactive build …)` work without filtering out the banner. Colour only when stderr is a TTY, `NO_COLOR` turns it off.
3. **Update check (stale `npx` warning).** After the arguments parse and before the command runs, the CLI asks the npm registry for `@takx-reactive/cli`'s `latest` dist-tag and, if it's newer, prints `Newer version available: X (running Y)` and `npx @takx-reactive/cli@latest <command>`.
   - **Bounded and silent on failure:** a 1.5 s cap on the whole lookup, body included. Offline, DNS failures, timeouts, non-2xx (including the 404 before Phase 5's first publish) and bad JSON all print nothing.
   - **Registry:** `npm_config_registry` when set (as `npx` sets it, so mirrors and private registries work), else `https://registry.npmjs.org/`.
   - **Compare:** numeric semver (0.1.13 > 0.1.2), and a release beats its own prereleases. Anything that isn't a version is never "newer".
   - **Skipped:** for `--help`, `--version` and usage errors (no network for those), and with `TAKX_REACTIVE_NO_UPDATE_CHECK` set to anything but `""`/`0`. The test kit sets it.
   - **No cache on disk:** each run asks again. A cache could hide a release published since the cached answer, which is the staleness this check exists to catch.
4. **No runtime dependencies.** The CLI keeps an empty `dependencies` for now: a ~100-line typed flag parser (`cli/src/lib/args.ts`) instead of commander/yargs, and Node's own `fetch` and `child_process`. Commands declare the flags they accept, and anything else fails with the command's usage. #76 decides separately about Vite.
5. **Node 22.** `cli/package.json` gets `"engines": { "node": ">=22" }` and tsup targets `node22`, matching `.nvmrc` and `5-node-toolchain.md`. Node 20 went end-of-life in April 2026.
6. **Test guard for TAKX.** When `TAKX_REACTIVE_TEST_TAKX_ROOT` is set, `resolveTakxHome()` refuses any TAKX home outside that directory. The test kit sets it to the OS temp dir and always sets `TAKX_HOME` (to the fake install, or to a missing temp path), so no test, including later tickets' tests, can reach the real `/opt/TAKX`. #74 asked for this guard.
7. **Exit codes:** 0 for success and help, 1 for any failure, including usage errors.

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

**Made by:** implementer agent, #70.
