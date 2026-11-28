# The runtime sets `com.sun.webkit.useHTTP2Loader=false` for the whole TAKX process

**Decision:** `ReactiveRuntime` sets `com.sun.webkit.useHTTP2Loader=false` once, before the first `JFXPanel` and WebView, and overrides any other value (logging a warning). App plugins never set it.

**Context:** #6; spike FINDINGS gotcha 2. JavaFX 18+ loads http through `java.net.http.HttpClient`, which sends an h2c `Upgrade` on plain http; Vite's dev server never answers it and the page hangs.

**Options considered:**
- Scope it per plugin or per WebView. Not possible: it is a `static final` read once when `com.sun.webkit.network.NetworkContext` initialises.
- Leave it to app plugins. Rejected: the first plugin to load a page would decide for all.
- Keep HTTP/2 for the bundled asset server and only turn it off in dev. Not possible for the same reason, and the loopback server is HTTP/1.1 anyway.

**Consequences:** every JavaFX WebView in the TAKX process uses the HTTP/1.1 loader, including any other plugin's WebView that doesn't use this runtime. It only affects JavaFX WebKit's networking, not other HTTP in TAKX. Pages fetching remote HTTP/2-only resources would not get HTTP/2 (none in scope for 0.1.0).

**Made by:** implementer agent, #6.
