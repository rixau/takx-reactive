# One loopback asset server per app plugin, http mode only

**Decision:**
- The runtime serves each app plugin's bundled `web/` folder with the JDK's `com.sun.net.httpserver`, bound to `127.0.0.1` on an **ephemeral port**. Panels load `http://127.0.0.1:<port>/`.
- **One server per app plugin bundle** (class loader + web root), shared by that plugin's panels and stopped when its last panel is disposed. Each plugin therefore has its own origin: `localStorage`, cookies and #7's navigation lock are per plugin, and a plugin's server can only read its own class loader's `web/` files.
- Only the spike's `http` mode is carried over. The `jar:`, `jar-classic` and `file` modes are dropped, as are the spike's source selector and `TAKX_SPIKE_URL`. The dev-server path is Phase 4 (CLI) and #7 (release builds).
- GET/HEAD only; `.`/`..`/empty segments, backslashes and control characters are refused before any read; directories are 404. Responses carry `Cache-Control: no-cache` and `X-Content-Type-Options: nosniff`.

**Context:** #6; spike FINDINGS gotcha 4 (module scripts are CORS-blocked from a `jar:` origin; `localStorage` and `crypto.randomUUID` need a secure context, which `http://127.0.0.1` is).

**Options considered:**
- One shared server for all plugins, a path prefix per plugin. Rejected: every plugin would share one origin, so their `localStorage` and navigation scope would mix.
- `file` mode (extract to a temp dir). Works, but leaves files on disk and `file:` origins are opaque.
- `jar-classic`. Breaks with code splitting; no `localStorage`.

**Consequences:**
- The port, and so the origin, changes every TAKX session, so `localStorage` is empty after each restart. #7 owns the fixed-vs-ephemeral port trade-off.
- No token, CSP or navigation lock yet: any local process can read a plugin's assets while TAKX runs. #7 adds them.

**Made by:** implementer agent, #6.
