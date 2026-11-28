# Navigation lock: WebKit's policy hook, external links blocked, no popups

**Decision:**
- A panel's WebView may navigate only within the origin its page came from (scheme, host and port; any path). This covers top-level and frame navigations, redirects and form submits. `about:blank`/`about:srcdoc` are allowed (empty frames). New windows (`window.open`, `target=_blank`) are always blocked, even same-origin ones. Everything else is blocked: other ports (other plugins), `localhost` instead of `127.0.0.1`, `data:`, `file:`, `jar:`, URLs with user info. The decision is one pure function, `NavigationPolicy.allows`.
- **External links are blocked, not opened in the system browser.** No allowlist in 0.1.0. A plugin that needs to open a link outside TAKX can add a bridge call later; that becomes a deliberate API with its own review, not a side effect of a click.
- **How it's enforced.** JavaFX has no public equivalent of Android's `shouldOverrideUrlLoading`. Its internal `com.sun.webkit.WebPage` asks a `PolicyClient` before every navigation, redirect, form submit and new window, in every frame, before any request is sent; `WebEngine` leaves that client null (allow all). `NavigationLock` sets it reflectively on the FX thread before the first load. Two more layers: the popup handler returns no window, and a location guard cancels any load whose location leaves the origin anyway and reloads the panel's page.
- Every block is counted (`ReactivePanel.blockedNavigations()`) and logged as a warning with the URL shortened, control characters escaped and session tokens redacted. Logging is rate-limited (first 20, then 1 in 100) so a page can't flood the TAKX log.
- `WebEngine.loadContent` pages (the runtime's own error page, #9) still load, and can't navigate out either (tested).

**Context:** #7; roadmap #1 Phase 1 "Runtime hardening"; rixau/atak-reactive#94 item 3 (atak-reactive's WebViews don't override `shouldOverrideUrlLoading`, so a link loads in the panel with the bridge attached).

**Options considered:**
- Location listener only (cancel and reload when `WebEngine.location` changes). Public API, but the location changes only after WebKit has started the load, so the request (and anything in its URL) has already reached the other host. Kept as the fallback layer.
- A JVM-wide `URLStreamHandlerFactory` or proxy that refuses other hosts. Rejected: it would affect every HTTP client in TAKX.
- CSP alone. CSP has no working directive for top-level navigation (`navigate-to` was never shipped), so it can't stop `location.href`. It does cover form posts (`form-action`), frames and subresources; see 7-csp.md.
- External links opened in the system browser with an allowlist. Deferred: no plugin needs it yet, and it would need a per-plugin allowlist API.

**Consequences:**
- The main layer depends on an OpenJFX internal (`WebPage.policyClient`, a private final field). The runtime bundles its own OpenJFX (21.0.5), so the field can only change when the runtime upgrades OpenJFX, and `HardeningFxTest.panelsUseWebKitsPolicyHook` fails if it does. If it can't be set (for example JavaFX on the module path without `--add-opens`), the runtime logs an error and the guard still stops the page leaving, but only after the request went out (`locationGuardBringsThePageBackWithoutThePolicyHook`).
- A redirect to another origin is stopped after the same-origin request that answered with it. Then `WebEngine.location` shows the redirecting URL while the old document stays. The asset server never redirects, so a panel can't get into that state; a dev server (dev builds only) could.
- Single-page routing (`history.pushState`, hash routes) is unaffected. A same-origin navigation without the session token loads the server's 403 page (nothing leaves); bundles use relative URLs, so they don't do that (7-session-token-and-port.md).
- Verified in TAKX 5.8 (`scripts/takx-session.sh`, example plugin): `location.href`, a link click, `target=_blank`, `window.open` and a form post to another origin were blocked, the page stayed and kept answering, and the other origin got 0 connections.

**Made by:** implementer agent, #7.
