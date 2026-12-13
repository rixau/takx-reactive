# `closeDropdown` minimises through `toggleComponent`; TAKX's theme reaches the page as `--takx-*` CSS custom properties

**Decision:**

### 1. `closeDropdown()` (BHV-HO-21, `29-panel-hooks.md` item 2)
- **Shape as decided in #29:** called on the JavaFX thread, it queues one EDT task and returns
  (`BridgeCalls.queue`); the EDT never waits on the JavaFX thread. The task checks **when it runs**: nothing unless
  the bridge is bound to a panel that isn't destroyed (`BridgeContext.isDestroyed()`, `PanelAccess.isDestroyed()`) and
  whose component `isShowing()`. Nothing is thrown into the page; exceptions on the EDT are logged.
- **TAKX call: `IUISpaceManager.toggleComponent(panel)`, not `hideComponent`.** Read from TAKX 5.8's
  `UISpaceManager` (in TAKX's main `load/` jar) and confirmed in TAKX:
  - `hideComponent` sets the dockable's mode to `MINIMIZED` **unless it is already `EXTERNALIZED` or `MINIMIZED`**. An
    open auto-hide flap is a `MINIMIZED` dockable shown in its flap window, so `hideComponent` leaves it open (session
    1: "open flap, two calls: pauses+0, showing").
  - `toggleComponent` on a dockable that is showing sets `MINIMIZED` unless it is `EXTERNALIZED`. On a pinned panel
    that is exactly `hideComponent`; on an open flap it closes the flap. On a hidden dockable it would **show** it,
    which can't happen here: the task only calls it after `isShowing()` in the same EDT task.
- **Behaviour per dock state** (example `LifecycleChecks.closeDropdownChecks`, TAKX 5.8, two sessions):

  | Dock state | Result |
  |---|---|
  | Pinned, showing; the page calls `closeDropdown()` twice in one task | Collapsed to its flap button once: 1 pause, the page gets `dropDownVisible false`. The second task sees it hidden and does nothing. |
  | Pinned, collapsed; two calls | Nothing: 0 pauses, 0 resumes, no hierarchy change. |
  | Auto-hide flap, open; two calls | The flap closes once (1 pause); `showComponent` opens it again. |
  | Popped out | **Nothing: the window stays.** TAKX's hide and toggle both skip an `EXTERNALIZED` dockable, and TAKX 5.8 has no public call that hides an externalized window without re-docking every pop-out (`reDockAllExternalizedComponents`). |
  | Removed from the UI space, then destroyed | Nothing, no exception; the docked panel is unaffected. |

- **Popped-out panels differ from #29's intent** ("hide the externalized window"). TAKX neither hides nor re-docks
  it; it ignores the call, so the user closes the window themselves. Recorded here instead of worked around.

### 2. Theme tokens (TAKX-only)
- **Tokens** (runtime `ThemeTokens.TOKENS`; the SDK's `THEME_TOKENS` lists the same names, `ThemeTokensTest` compares
  them). Read on the EDT from `UIManager`, with TAKX 5.8's FlatLaf keys:

  | CSS custom property | `UIManager` key | TAKX 5.8 (TAK Dark) |
  |---|---|---|
  | `--takx-color-background` | `Panel.background` | `#252526` |
  | `--takx-color-foreground` | `Label.foreground` | `#ffffff` |
  | `--takx-color-foreground-muted` | `Label.disabledForeground` | `#bfbfbf` |
  | `--takx-color-accent` | `Component.accentColor` | `#dad4bc` |
  | `--takx-color-on-accent` | `Button.default.foreground` | `#252526` |
  | `--takx-color-border` | `Component.borderColor` | `#4e4e4f` |
  | `--takx-color-separator` | `Separator.foreground` | `#464647` |
  | `--takx-color-input-background` / `-foreground` | `TextField.background` / `.foreground` | `#303031` / `#ffffff` |
  | `--takx-color-button-background` / `-foreground` | `Button.background` / `.foreground` | `#39393a` / `#ffffff` |
  | `--takx-color-selection-background` / `-foreground` | `List.selectionBackground` / `.selectionForeground` | `#dad4bc` / `#131313` |
  | `--takx-font-family` | `defaultFont` (`Font.getFamily()`) | `"<family>", sans-serif` |
  | `--takx-font-size` | `defaultFont` (`getSize()`) | `<n>px` |

  - **Formats:** colours `#rrggbb` lower case (`#rrggbbaa` if not opaque); the family is a CSS string with `"`, `\` and
    control characters escaped, then `, sans-serif`; the size in px.
  - **Missing keys:** a key the look and feel lacks leaves its property unset, so the page's `var(--x, fallback)`
    applies. Nothing is invented.
  - **Dark or light:** FlatLaf's `laf.dark`, else `Panel.background`'s luminance. It shows as class `takx-dark` or
    `takx-light` on `<html>`. There is no `color-scheme`: OpenJFX 21's WebKit ignores the property (tested).
- **Delivery: no page content, so the CSP (`7-csp.md`) is untouched.**
  - **Before the first paint:** the tokens go in as a WebKit **user style sheet**
    (`WebEngine.setUserStyleSheetLocation`, a `data:text/css` URL holding `:root{...}`). It is set on the JavaFX thread
    before the first load and applies from the document's first style calculation. `ThemeFxTest` shows a classic
    `<head>` script already reading the token.
  - **At every injection, before `takxready`:** a script run with `WebEngine.executeScript` (which the CSP doesn't
    govern, as for the bridge) sets the same tokens on `<html>`'s style through the CSSOM, removes stale `--takx-*`
    properties, sets the class and dispatches `takxthemechange` on `window`. Inline values win over the page's own
    `:root` rules, so what the page computes is always TAKX's value.
- **Updates:** `ThemeWatcher` listens for `UIManager`'s `lookAndFeel` property.
  - On a change it re-reads the tokens in a later EDT task, whatever thread changed it, after the look and feel has
    installed its defaults.
  - If anything changed, it posts the new user style sheet and script to every open panel's JavaFX thread with
    `Platform.runLater` and never waits. This isn't pause-gated, so a hidden panel comes back with the right colours.
  - TAKX 5.8 installs its one theme (`TakDarkTheme`) at startup and has no runtime switch, so the update path is
    covered by `ThemeFxTest` (a real WebView and a real `UIManager.setLookAndFeel`), not by a TAKX session.
- **SDK export (TAKX-only, in the parity allowlist):** `THEME_TOKENS`, `ThemeToken`, `TakxTheme`, `THEME_CHANGE_EVENT`,
  `getTheme()` (reads `:root`'s computed values and the class; `{ dark: null, tokens: {} }` outside TAKX) and
  `useTheme()` (re-reads on `takxthemechange` and `takxready`, and keeps the same object while nothing changes). Most
  pages need only the CSS: `background: var(--takx-color-background, #1e1e1e)`.
- **Ground truth:** the example's `TakxTruth` reads `UIManager` itself on the EDT, with its own copy of the table and
  the formats. The Test page's `theme-tokens` compares every token in the page's computed style and in `getTheme()`
  against it, and checks that no token is set that `UIManager` lacks. `theme-used-by-page` checks that the example's
  body really is TAKX's background. `TakxTruthSourceGuardTest` now allows four JDK types (`UIManager`,
  `SwingUtilities`, `Color`, `Font`) and refuses the `UIManager` calls that load a look and feel by name.

**Context:** #52 (Phase 3). Planner note: theme tokens had no decision file, SDK export or Test page check, so this
ticket defines all three. The ticket asked for `hideComponent`; atak-reactive has no theming.

**Options considered:**
- *`closeDropdown` through `hideComponent`, as the ticket and spec said.* Rejected: it leaves an open auto-hide flap
  open (verified), so "Close" would do nothing on flap-docked panels.
- *Popped out: hide the externalized window directly (`Window.setVisible(false)`).* Rejected: docking-frames would
  still record the dockable as externalized and showing, and a later `showComponent` has no reason to show the window
  again. Same for `reDockAllExternalizedComponents`, which would also re-dock other plugins' windows.
- *Theme through a `<style>` element added to the page.* Rejected: it relies on `'unsafe-inline'` in `style-src`,
  which a stricter CSP could drop, and it doesn't paint first.
- *A `theme.css` served by the asset server, linked from the page.* Rejected: every app would have to link it, and
  updates would need a reload or a re-fetch. The user style sheet needs no page change.
- *Only the user style sheet, no CSSOM.* Rejected: a page's own `:root { --takx-…: … }` (its fallback) would beat a user
  style sheet, so the page could compute a value other than TAKX's.
- *A bridge method (`getTheme()` on `window._takx`) plus an event.* Rejected: theming is the runtime's, not a domain's,
  so it works without a `TakxBridge` and before injection; CSS variables need no JS at all.
- *CSS variables only, no SDK export.* Rejected: canvas and chart code needs the values in JS, and the token names
  belong in a typed list.

**Consequences:**
- `JM-closeDropdown`'s `takx_api` is now `toggleComponent`, guarded by `isShowing()` in the same EDT task
  (`spec/contract/dropdown.yaml`).
- **A gap against #29:** a popped-out panel stays on screen when the page calls `closeDropdown()`. If TAKX later hides
  externalized dockables in `hideComponent`/`toggleComponent`, `close-dropdown-popped-out` fails and this entry
  changes.
- `toggleComponent` would show a hidden panel, so the `isShowing()` check in the same task is load-bearing.
  `DropdownFixturesTest.checksWhenTheTaskRunsNotWhenCalled` covers it.
- **New public SDK API, TAKX-only:** `THEME_TOKENS`, `ThemeToken`, `TakxTheme`, `THEME_CHANGE_EVENT`, `getTheme`,
  `useTheme`. Token names are API, so renaming one is a breaking change.
- **New DOM event:** `takxthemechange`, alongside `takxready`. **New runtime behaviour:** every panel's WebView has a
  user style sheet; plugins can't set their own (JavaFX allows one per engine).
- Font size is Swing's integer size taken as CSS px. Under HiDPI scaling FlatLaf and JavaFX may scale differently;
  unverified beyond TAKX's default scale on Linux.
- Reversible: the delivery is internal, but the names and the SDK API are not.

**Made by:** implementer agent, #52.
