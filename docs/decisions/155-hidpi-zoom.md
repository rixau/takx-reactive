# HiDPI: the runtime zooms each WebView by TAKX's UI scale (FlatLaf's user scale)

**Decision:**
- **Root cause.** On GNOME/X11 at 200% TAKX is scaled by its look and feel, not by Java2D. FlatLaf 3.6.1 derives its
  *user scale factor* from the desktop font (`Gtk/FontName` "Ubuntu Sans 11" at `Xft/DPI` 192 is a 29 px default font,
  29 / 15 rounded to a quarter = 2.0) and scales every Swing font and size by it. Java2D stays at 1x: GNOME doesn't
  export `GDK_SCALE`, and `org.gnome.desktop.interface scaling-factor` is 0 ("auto"), which the JDK ignores. The
  `JFXPanel` only knows Java2D's scale, so the page laid out one CSS px per Swing px, at half TAKX's size.
- **Fix: `WebView.setZoom(zoom)`, per panel**, where zoom = FlatLaf's user scale, read reflectively: FlatLaf's
  `UIScale.getUserScaleFactor()`, found in the `util` subpackage of the look and feel's `FlatLaf` superclass, through
  its class loader. The package name isn't written in the source: FlatLaf ships in TAKX, and names from TAKX's jar
  list stay out of public files (`112-takx-jar-list-private.md`, `check-takx-leaks.sh`). No FlatLaf dependency:
  another look and feel gives zoom 1. A Java2D scale is
  never in the zoom: it is already in every Swing px, and the `JFXPanel` renders at it.
- **Override:** `-Dtakx.reactive.zoom.<plugin id>=<factor>` (`1.5`, `1.5x` or `150%`, 0.25 to 8) replaces the zoom for
  that plugin's panels. An invalid value is logged and ignored.
- **When:** `ReactivePanel` reads the zoom on the EDT in its constructor, and the WebView gets it on the JavaFX thread
  before the first load (so the first paint is already scaled). It re-reads it on FlatLaf's `userScaleFactor` change,
  `UIManager`'s `lookAndFeel` change and the panel's `graphicsConfiguration` change (another screen), always on the EDT
  through `invokeLater`; a change is handed to the WebView with `Platform.runLater`. The EDT never waits on the JavaFX
  thread (`0000-write-contract-sync.md`); `UiZoomFxTest` changes the scale with the JavaFX thread stalled.
  `destroy()` removes the listeners. Each change is logged: `page zoom 2.0 (FlatLaf user scale; ...)`.
- **What follows the zoom** (public behaviour):
  - `Builder.preferredSize` is in CSS px: the Swing preferred size is it times the zoom, so a docked panel takes the
    same share of a scaled TAKX (at 2x the example docks 914 Swing px wide, 457 CSS px, instead of 454 Swing px, 227 CSS
    px).
  - `--takx-font-size` (#52) is in CSS px: `defaultFont`'s Swing px over the zoom, with up to two decimals (29 px at
    2x is `14.5px`). `ThemeTokens.Snapshot.atZoom`; the SDK's doc comment says so.
  - New `ReactivePanel.uiZoom()` and `uiZoomSource()` (any thread).
- **Java2D-only scale (`-Dsun.java2d.uiScale=2`, `J2D_UISCALE`)**: the page had the right size but was blurry
  (rendered at 1x and stretched, `devicePixelRatio` 1), because JavaFX takes its render scale from GTK (`GDK_SCALE` or
  XSETTINGS), not from Java2D. On Linux, `ReactiveRuntime.ensureInitialized` now sets `-Dglass.gtk.uiScale` to Java2D's
  scale before the toolkit starts, unless `glass.gtk.uiScale` or `GDK_SCALE` is already set. Like the HTTP/2 flag
  (`6-http2-loader-flag.md`) it is process-wide, and only works if the runtime starts the JavaFX toolkit.
- **Test page:** a check `ui-scale` (in `test-page` and in a set of its own, `--checks ui-scale`) requires the page's
  CSS px : Swing px ratio (the panel's Swing width, sent by `HeadlessChecks`, over `window.innerWidth`) to be TAKX's
  scale within 5%. Ground truth is `TakxTruth`'s `uiScale`: a `JScrollBar`'s preferred width over `UIManager`'s
  `ScrollBar.width`, i.e. how FlatLaf really sizes a Swing component, not FlatLaf's API (which the runtime uses).
  `JScrollBar` joins `TakxTruthSourceGuardTest`'s allowed JDK types. `theme-tokens` now compares `--takx-font-size` in
  CSS px (token x the measured ratio = `defaultFont`'s Swing px, within 1 px). `ui-scale` is in `STUB_MAY_PASS`: it
  checks the runtime, which a stub bridge doesn't change.

**Evidence** (headless, `scripts/takx-session.sh --hand-over` on the private Xephyr display, `--checks ui-scale`; the
hand-over command sets the display's XSETTINGS with `scripts/x-settings.py` and `Xft.dpi` with `xrdb`, then starts TAKX
with the case's flags). "Ratio" is Swing px per CSS px; "truth" is `TakxTruth`'s scale.

| Case | FlatLaf user scale | Java2D | `defaultFont` | Truth | Ratio before | Ratio after | `devicePixelRatio` before / after | Text |
|---|---|---|---|---|---|---|---|---|
| 1x (XSETTINGS `Xft/DPI` 96) | 1.0 | 1.0 | 15 px | 1.000 | 1.000 pass | 1.000 pass | 1 / 1 | crisp |
| **GNOME 200%** (`Xft/DPI` 192, `Gdk/WindowScalingFactor` 2, `Xft.dpi: 192`, no `GDK_SCALE`): the owner's laptop | 2.0 | 1.0 | 29 px | 2.000 | **1.000 fail** | **2.000 pass** | 2 / 2 | half size before; crisp after |
| (a) `-Dflatlaf.uiScale=2` | 2.0 | 1.0 | 30 px | 2.000 | **1.000 fail** | **2.000 pass** | 1 / 1 | half size before; crisp after |
| (b) `GDK_SCALE=2` | 1.0 | 2.0 | 15 px | 1.000 | 1.000 pass | 1.000 pass | 2 / 2 | crisp |
| (b) `-Dsun.java2d.uiScale=2` | 1.0 | 2.0 | 15 px | 1.000 | 1.000 pass | 1.000 pass | 1 / **2** | **blurry before**; crisp after |

The full Test page at GNOME 200% passed 93/93 (`theme-tokens`: `29px` Swing = `14.5px` CSS). `all` over two TAKX runs at
1x passed 159 + 9 = 168/168 (167 before, plus `ui-scale`). Truth by font size would have been 29 / 15 = 1.933 at GNOME
200%, 3.3% off FlatLaf's rounded 2.0, and up to 12.5% off in general; the scroll bar gives exactly 20 / 10.

**How TAKX picks its scale.** `/opt/TAKX/TAKX.vmoptions` only includes `common.vmoptions`, which sets no scaling flag;
the install4j launcher runs the bundled Temurin 17.0.17 with them. So Java2D's scale is the JDK's own detection
(`J2D_UISCALE`, then GNOME's `scaling-factor` through GSettings, then `GDK_SCALE`), and FlatLaf's comes from the
XSETTINGS font and DPI, or `-Dflatlaf.uiScale`. The owner's laptop (GNOME/X11, the display this machine's owner TAKX runs
on), read from `:0` and the running TAKX's `/proc` environment: 3200x2000, `xrdb` `Xft.dpi: 192`, XSETTINGS
`Xft/DPI` 196608 (192 x 1024), `Gdk/WindowScalingFactor` 2, `Gtk/FontName` "Ubuntu Sans 11", `scaling-factor` 0,
`text-scaling-factor` 1.0, no `GDK_SCALE`: the GNOME 200% row. To confirm on the laptop:
`xrdb -query | grep dpi` (192), `gsettings get org.gnome.desktop.interface scaling-factor` (0),
`echo $GDK_SCALE` (empty); TAKX then logs `page zoom 2.0 (FlatLaf user scale; ...)`.

**The private display (`126-private-session-display.md`) changes this.** A session's Xephyr (or Xvfb) has no XSETTINGS
manager and no `RESOURCE_MANAGER`, so a session's TAKX sees no `Xft/DPI` and FlatLaf stays at 1x whatever the desktop
says: a plain session can't show this bug. `scripts/x-settings.py` publishes GNOME's settings on the session's display
(it reproduces the owner's FlatLaf 2.0 and 29 px font exactly). JavaFX also reads `Gdk/WindowScalingFactor` from it,
which is why `devicePixelRatio` is 2 there. Xephyr's own DPI (75) isn't used by FlatLaf, Java2D or JavaFX on Linux, and
`GDK_SCALE`/`-D` flags are per process, so cases (a) and (b) need no emulation.

**Context:** #155; roadmap #1 ("HiDPI ... tested"); `52-close-dropdown-and-theme.md` (the theme tokens);
`8-panel-lifecycle.md`; `0000-write-contract-sync.md`; `6-http2-loader-flag.md`.

**Options considered:**
- *`WebView.setZoom`* (chosen): WebKit lays out and rasterises at the zoom, so text and vector content are crisp and
  CSS px, `rem` and `vw` all match TAKX. `devicePixelRatio` and `resolution` media queries don't include it (WebKit
  reports the page's device scale, which JavaFX takes from GTK).
- *`WebView.setFontScale`*: text only; padding, images and layout stay at 1x. Rejected.
- *A device pixel ratio or render scale for the page*: OpenJFX 21 has no public API for it (`WebPage` exposes only the
  zoom factor), and the `JFXPanel` takes its scale from AWT, so it would mean changing TAKX's Java2D scale for the whole
  process, which FlatLaf would then stop scaling by. Rejected.
- *`glass.gtk.uiScale` = FlatLaf's scale in case (a)*: makes `devicePixelRatio` 2 but leaves one CSS px per Swing px, so
  the page stays half size. Not a fix; it is only set to Java2D's scale, for the blur in case (b).
- *Truth from the font size over 15 px*: FlatLaf rounds its scale to quarters, so this is up to 12.5% off. Rejected for
  the `JScrollBar` measurement.
- *A global `-Dtakx.reactive.zoom`*: not added; the ticket asks for a per-plugin override.

**Consequences:**
- Pages that use CSS px, `rem` or the theme tokens are TAKX's size at any FlatLaf scale. With only `-Dflatlaf.uiScale`
  (no GTK scale) `devicePixelRatio` is 1, so `srcset`/`image-set` bitmaps come in at 1x and are upscaled (README known
  risks).
- `Builder.preferredSize` and `--takx-font-size` changed meaning (CSS px). Both equal the old values at 1x.
- `glass.gtk.uiScale` is set process-wide when Java2D is scaled and GTK isn't; any other JavaFX in TAKX then renders at
  Java2D's scale too, which is what it would need anyway.
- FlatLaf's user scale is one value for the JVM, so moving TAKX to another screen doesn't change it; a Java2D scale per
  screen is the `JFXPanel`'s own business. The panel re-reads on `graphicsConfiguration` changes anyway.
- **Windows** is untested (#113). There FlatLaf normally leaves scaling to Java2D's per-monitor scale (user scale 1, so
  zoom 1) and JavaFX follows Windows' own scale; the zoom only applies if FlatLaf has a user scale there
  (`-Dflatlaf.uiScale`). The `glass.gtk.uiScale` sync is Linux-only.
- #1's HiDPI item is covered on Linux (GNOME/X11 200%, FlatLaf-only, `GDK_SCALE`, `sun.java2d.uiScale`), not on
  Windows.

**Made by:** implementer agent, #155.
