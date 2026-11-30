# `dev` runs the project's own Vite in-process, through Vite's JS API, with the CLI's long-poll HMR plugin

**Decision:**
- **Whose Vite.** The project's: `dev` resolves `vite` from `web/` (`createRequire(web/package.json)`), checks it is Vite 5 or newer, and imports its ESM entry. The CLI has no Vite dependency at runtime (`dependencies` stays empty, `70-cli-conventions.md` §4). `vite` (and `jsdom`, for the shim test) are `devDependencies` of the CLI, for its tests only.
- **How it starts.** In the CLI's process: `createServer({ root: web, configFile: web/vite.config.*, plugins: [hmrOverHttp()], server: { host: '127.0.0.1', port, strictPort: true } })`. The author's config (React plugin, aliases) applies unchanged and needs no line for the HMR plugin; the inline `server` settings win over the config's, so `--port` works. The port is held by `dev` from the start and released right before `server.listen` (`cli/src/dev/port.ts`).
- **Stopping.** Ctrl-C, SIGTERM or SIGHUP close the server object (`server.close()`), print how to restore the runtime, and leave TAKX running (it was started detached, in its own session, by #74's `start`). Nothing is killed by port (rixau/atak-reactive PR #4). Vite's own `SIGTERM` and stdin-`end` exit handlers, which it adds for its CLI, are taken off again: `dev` owns the process, and a hand-over session runs it with stdin at `/dev/null`.
- **The HMR channel** (`cli/src/dev/hmrPoll.ts`) is the spike's `hmr-poll.ts`, ported. Changes from the spike: a non-OK ping now fails the `vite-ping` socket (the spike threw inside `then(onOk, onFail)`, an unhandled rejection that left Vite's reconnect probe hanging); `onopen`/`onmessage`/`onclose` handler properties work as well as listeners; a `WebSocket` with a protocol list is passed to the native constructor unchanged; requests carrying another origin (`Origin`, `Sec-Fetch-Site: cross-site`) get 403, so a web page in a browser on the same machine can't read HMR payloads or post to the channel; the page keeps counts in `window.__takxHmrPoll` (read by the scaffold's self-check). The rest (20 s hold, `since`, boot token and 410, the last 200 messages, ping 204) is as in the spike, now with unit tests.

**Context:** #76 ("Vite as a CLI dependency vs the project's own Vite"); spike FINDINGS gotchas 2 and 3, `web/hmr-poll.ts`; rixau/atak-reactive `cli/src/commands/dev.ts` (spawned `npx vite`, killed as a process tree) and PR #4.

**Options considered:**
- **Vite as a dependency of the CLI.** Rejected: the author's `vite.config.ts` imports `@vitejs/plugin-react` (and `defineConfig`) from `web/node_modules`, built against the project's Vite. Running the config in another Vite version mixes two Vites in one server, and every `npx @takx-reactive/cli` download would carry Vite, Rollup and esbuild (~30 MB).
- **Vite as a peer dependency.** Not applicable: the CLI runs from `npx`, not from `web/node_modules`, so a peer would never be installed next to it.
- **Spawning `npx vite` as atak-reactive does,** with the plugin added through a config wrapper file. Rejected: the HMR plugin would have to reach the author's config through a generated file, and stopping Vite means signalling a process tree, which is where atak-reactive's `kill $(lsof …)` came from. In-process, closing the server is enough.
- **Adding `hmrOverHttp()` to the scaffold's `vite.config.ts`.** Rejected by the ticket: fixes to the HMR channel would need an edit to an author-owned file (`73-init-upgrade.md`); from the CLI they ride with an upgrade of the CLI.

**Consequences:**
- `web/node_modules` must be installed before `dev`/`dev serve` (they say so). `npm run dev` in `web/` still starts a plain Vite, without the HMR channel: fine in a browser, no hot reload inside TAKX.
- A Vite major that changes `server.ws.send` or `transformIndexHtml` tags would break the channel; Vite 5 is the floor, and the tests run against the Vite 6 the scaffold uses.
- Long-polling keeps one request open per page; page-to-server messages are only logged (spike limit: Vite's `vite:invalidate` fallback doesn't fire).

**Made by:** implementer agent, #76.
