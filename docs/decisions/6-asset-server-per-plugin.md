# One loopback asset server and one WebView data folder per app plugin; stable origin

**Decision:**
- The runtime serves each app plugin's bundled `web/` folder with the JDK's `com.sun.net.httpserver`, bound to `127.0.0.1`. Panels load `http://127.0.0.1:<port>/`.
- **One server per (plugin id, web root)**, shared by the panels showing that bundle. The id is the `owner` passed to `ReactivePanel.builder`, lowercase only (`[a-z0-9._-]{1,64}`), so two ids can never share a folder on a case-insensitive file system (Windows, macOS). Two ids get two origins, even from the same jar; two web roots of one plugin also get two origins, so they don't share `localStorage`.
- **A server is never replaced while a panel holds it.** An id held by panels of another class loader (another plugin, or a second copy of the jar) is refused with an `IllegalStateException` ("plugin id … is already in use by another plugin"). With no panels left, a new class loader is a reload: the server restarts on the same port with the new files.
- **The server lives for the TAKX run**, not for the plugin's panels. A plugin's stop/start keeps its origin, so its page's `localStorage` survives. It holds the plugin's class loader **weakly**, so a stopped or removed plugin's class loader (and jar) isn't kept alive by it; once collected, the server answers 404.
- **The port is saved** in `<ProjectData>/takx-reactive/<id>/port` (`port-<root>` for web roots other than `web`) and tried first on the next TAKX start, so the origin is also stable across TAKX restarts. If the port is taken, the runtime binds a new ephemeral port, saves it, and logs a warning that the origin (and the page's storage) changed.
- **Each plugin has its own WebView user data directory**, `<ProjectData>/takx-reactive/<id>/webview` (`WebEngine.setUserDataDirectory`), for `localStorage`, IndexedDB and cookies. Nothing goes into the user's shared `~/.java/webview/`. ProjectData comes from TAKX's `projectdata.dir` (as `IProgramEnvironment.getProjectDataDirectory()` reports; checked in TAKX).
- Only the spike's `http` mode is carried over. The `jar:`, `jar-classic` and `file` modes are dropped, as are the source selector and `TAKX_SPIKE_URL` (dev server: Phase 4 / #7).
- GET/HEAD only; `.`/`..`/empty segments, backslashes and control characters are refused before any read; directories are 404. Responses carry `Cache-Control: no-cache` and `X-Content-Type-Options: nosniff`.

**Context:** #6; review rounds 1 and 2 on PR #14; spike FINDINGS gotcha 4 (module scripts are CORS-blocked from `jar:`; `localStorage` and `crypto.randomUUID` need a secure context). Review round 1 on PR #14 found the first version lost `localStorage` on every plugin stop/start: a new ephemeral port per start, closing with the last panel, and no data directory, so WebKit wrote one store per port into `~/.java/webview/localstorage/`. Stores piled up there, and a plugin binding a port another plugin had used read that plugin's data.

**Options considered:**
- One shared server for all plugins, path prefix per plugin. Rejected: one origin for all, so storage and navigation scope would mix.
- Ephemeral port per plugin start (the first version). Rejected: see the review finding.
- Fixed, configured port per plugin. Rejected: collisions between plugins need a registry, and a taken port would break the plugin instead of falling back.
- Server per TAKX run only, no saved port. Simpler, but storage would reset on every TAKX restart. Saving the port costs one small file.

**Consequences:**
- **Writes in roughly the last second before TAKX exits can be lost.** WebKit writes `localStorage` to disk on a ~1 s timer, and JavaFX has no API to flush it; neither `dispose()` nor JVM exit flushes (measured in review round 2: a value written 3 s before exit survived, one written 100 ms before exit didn't). Pages should not rely on state saved during shutdown or on panel close (relevant to #8's pause/destroy and to the SDK).
- `localStorage` survives plugin stop/start (checked in TAKX), and TAKX restarts while the saved port is free (port reuse and storage are covered by JUnit; `scripts/takx-session.sh` always starts on a fresh ProjectData, so it can't run a cross-restart check in TAKX yet).
- If the saved port is taken at startup, that plugin's origin and storage change for good (the new port is saved). The old data stays in its folder, keyed by the old origin, but isn't reachable.
- The plugin id is part of the storage identity: renaming it starts with empty storage.
- A server keeps a loopback port and two daemon threads per bundle for the rest of the TAKX run, even after the plugin stops or is removed. It doesn't keep the plugin's class loader (weak reference), but until the loader is collected it still serves the stopped plugin's bundle on 127.0.0.1.
- Two plugins can't share an id: the second one's panel fails to build while the first has panels. Plugin authors must pick a unique id (the CLI's `init` should derive it from the plugin family).
- No token, CSP or navigation lock yet: any local process can read a plugin's assets while TAKX runs. #7 adds them. A stable port makes the origin predictable, which the token in #7 must account for.

**Made by:** implementer agent, #6; changed after review rounds 1 and 2 on PR #14.
