# Session token as a path prefix; the asset server keeps its saved port

**Decision:**
- **Every asset server request needs a session token** as the first path segment: panels load `http://127.0.0.1:<port>/<token>/`. Anything else gets 403 before the path or method is looked at, so other local processes and pages in a browser (which can reach 127.0.0.1) can't read or probe a plugin's bundle.
- The token is 32 bytes from `SecureRandom`, base64url (43 characters), new each time a server starts, so for each TAKX run (and on a plugin reload), and separate per server, so one plugin's token doesn't open another's bundle. Compared in constant time.
- **Never logged in full.** Every token issued is remembered and redacted (first 4 characters and `…`) in everything the runtime logs: request paths, page locations, console messages and their script URLs, WebEngine errors. `ReactivePanel.pageUrl()` holds the token (its Javadoc says so); `ReactivePanel.origin()` is the token-free form for logs.
- Responses also send `Referrer-Policy: no-referrer`, so the token isn't sent onwards in a `Referer` header.
- **Port (the ticket's fixed-vs-ephemeral question): the saved port from 6-asset-server-per-plugin.md stays.** The token is what keeps the bundle private, so a predictable port no longer matters, and a stable origin keeps the page's `localStorage` across TAKX restarts. A new port on every start would empty `localStorage` on every TAKX restart.

**Context:** #7 (token transport and port were listed as likely decisions); 6-asset-server-per-plugin.md ("a stable port makes the origin predictable, which the token in #7 must account for").

**Options considered:**
- **Cookie set by the first request.** Rejected. JavaFX's WebView uses the JVM-wide `java.net.CookieHandler`, shared by every plugin's WebView and any HTTP client in TAKX, and cookies are scoped by host, not port, so every plugin's server (all on 127.0.0.1) would receive every other plugin's cookie. It also needs a redirect on first load and server-side session state. A path prefix is stateless and stays in one WebView.
- **Token in a query string.** Rejected: relative asset URLs don't carry the query, so only `index.html` would be protected.
- **Referer check** for absolute paths (to support Vite's default `base: '/'`). Rejected: fragile (a page can turn off referrers), and it complicates a simple check.
- **Ephemeral port per TAKX run.** Rejected: `localStorage` lost on every restart, and a fresh port adds nothing once requests need the token.
- **Host-header check against DNS rebinding.** Not needed: a rebinding page doesn't know the token.

**Consequences:**
- **Bundles must use relative URLs: Vite `base: './'`.** With Vite's default `base: '/'`, `/assets/...` resolves outside the token prefix and gets 403 (a blank panel). The example already uses `'./'`; the CLI's `init` (Phase 4) must set it, and `preflight` could check `dist/index.html` for root-absolute asset URLs. A stock `npm create vite` React app built with `--base ./` and nothing else changed runs (`HardeningFxTest.stockViteReactBuildRunsUnderTheCsp`).
- A page that builds same-origin URLs from `location.origin` (not relative ones) gets 403. The SDK must use relative URLs or `location.href`.
- The page's own JavaScript can read the token (it's in `location.href`). That is fine: it's the page the token is for. A plugin's Java code that logs the page's `href` must redact it itself; the runtime can't (the example plugin does).
- The URL changes every TAKX run, so nothing should persist `pageUrl()`. The origin, and so `localStorage`, stays the same.

**Made by:** implementer agent, #7.
