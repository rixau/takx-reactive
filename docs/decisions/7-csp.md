# Content Security Policy on every asset server response

**Decision:** every response from the asset server (HTML, scripts, errors) carries:

```
default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self';
img-src 'self' data: blob:; font-src 'self' data:; media-src 'self' data: blob:; worker-src 'self';
manifest-src 'self'; frame-src 'self'; child-src 'self'; frame-ancestors 'self'; form-action 'self';
base-uri 'self'; object-src 'none'
```

- Scripts, fetch/XHR, frames, workers and form posts: the asset origin only.
- **No inline or eval'd script.** The ticket allows only the inline script the runtime injects, and it injects none: the bridge goes in through `WebEngine.executeScript`, which CSP doesn't apply to (tested: injection, `takxready` and `emit` all work under this policy). So no hash or nonce.
- **Inline styles are allowed** (`'unsafe-inline'` in `style-src` only). React `style` attributes set through markup, and CSS-in-JS libraries (emotion/MUI, styled-components), insert inline styles. Inline styles can't load anything: images, fonts and fetches still need the asset origin or `data:`/`blob:`.
- `data:` and `blob:` are allowed for images, fonts and media, because Vite inlines small assets as `data:` URLs.
- Sent on every response rather than only HTML, so nothing served (a worker script, an error page) is ever without it.

**Context:** #7 ("CSP on every HTML response ... check that a stock Vite + React build still runs under it").

**Options considered:**
- `style-src 'self'` (no inline styles). Stricter, but breaks common React component libraries. CSS injection risk is limited by the other directives.
- Remote images allowed (`img-src *`), e.g. for map tiles. Rejected: an image URL is an easy way to send data out. A plugin that needs remote content should get it through its Java bridge.
- A `<meta>` CSP written into `index.html` at build time. Rejected: the server header can't be left out by a plugin's build and covers every response.

**Consequences:**
- Libraries that need `eval`/`new Function` (some template engines, older Ajv) fail in panels. The refusal shows in the TAKX log as a `[console:<plugin>] Refused to ...` line, and the page gets a `securitypolicyviolation` event.
- Verified: the stock `npm create vite@6 -- --template react-ts` app (built with `--base ./`) renders, handles a click, and loads its CSS and both images with no refusals (JUnit, real WebView). In TAKX, fetch, XHR and a `<script>` from another origin and a form post to one were refused, and the other origin got no connections.
- The dev server (dev builds only, 7-release-build.md) serves its own pages without this CSP. Vite's dev client needs inline scripts.

**Made by:** implementer agent, #7.
