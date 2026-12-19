# Performance: React panel vs a native Swing panel in TAKX (measured on 0.1.0)

Measured for #106 with the #103 harness (`example/PERF.md`, #103). Every number here is
in `perf-results/0.1.0/tables.md`, which `perf-results/regen.sh` regenerates from the committed raw JSON next to it.

## Summary (for the README)

On a Linux desktop, a React panel shows a map change **about 75–100 ms later than a native Swing `JTable` does**: 178 ms
against 105 ms on a quiet map, and 205 ms against 106 ms with 500 items moving at 1 Hz (mean, send to painted on
screen). Both panels wait the same ~103 ms for the bridge's batching. The rest of React's figure is WebKit (React's
commit, then the page's next frames) and the JavaFX-to-Swing hop. React's figure may be up to one JavaFX pulse
(~17 ms) too high.

**CPU.** Showing the React panel costs TAKX about **3, 14, 26 and 64 points of one core** with 0, 100, 250 and 500
moving items. The native panel costs about **0, 7, 7 and 14**. These are means of per-repetition differences, with a
spread of 2–16 points.

**Memory.** Showing either panel adds about **2 MB of Java heap** (React) or less than 1 MB (native). The extra RSS is
too noisy to measure at these sizes.

**Leaks.** Over 5 runs in one TAKX process, the Java heap grew a steady **~0.7 MB per run** and didn't level off.
RSS outside the heap grew unevenly (+91, +11, +37, +5 MB per run). No growth above the harness's thresholds was found, but 5 runs can't rule out a
slow one, and no longer soak test was run.

**Startup.** The runtime jar is **86 MB** (since 0.3 the JavaFX host jar holds the same OpenJFX instead, see "What
changed in 0.3.0"). JavaFX copies **108 MiB** of native libraries into `~/.openjfx/cache`.
Loading them takes **about 0.5 s the first time TAKX opens a React panel, and about 0.9 s on every later start**: the
cache makes later starts slower, because OpenJFX hashes the cached copy to check it.

## What changed in 0.2.0

These figures are 0.1.0's; 0.2.0 hasn't been measured again. What 0.2.0 changed on the paths measured here, and why
the figures should still hold (expected, not verified):

- **Event delivery** (#185): every event is now a `takx:<name>` `CustomEvent` on `window` instead of a call to
  `window.__atakBridge.emit`. One more DOM dispatch per event; a batched stream sends one event per batch (about
  one per 100 ms), next to the ~103 ms batching and WebKit's frames that make up the latency above.
- **Bridge calls** (#187, #190): the page calls frozen JS functions that forward to the marked Java methods, and every
  synchronous call is timed by the slow-call watchdog (about 40 ns on a call of about 5 µs). The bridge round trips
  below took 1 to 20 ms, so neither should show.
- **While the panel is hidden** (#186), events are queued instead of dropped. These measurements are of a panel on
  screen, where nothing is queued; the built-in streams this harness drives still skip delivery while hidden.
- **The runtime jar** is 86.2 MB (`plugin.takx-reactive-runtime-0.2.0.jar` from `release/0.2.0`, 86 199 579 bytes),
  against 0.1.0's 86.1 MB; the bundled OpenJFX is the same, so the native libraries and startup figures are too.

Re-running the harness (`example/PERF.md`) on 0.2.0 would replace this section with numbers.

## What changed in 0.3.0

0.3.0 hasn't been measured again either. It moves JavaFX out of the runtime into the JavaFX host and has each plugin
bundle its own runtime (#298). On the paths measured here (expected, not verified):

- **The same OpenJFX, from another jar.** The JavaFX host (`plugin.takx-reactive-javafx-1.0.0.jar`, 85 960 605 bytes
  in a build of `release/0.3.0`) carries the same OpenJFX 21.0.5 for Linux and the Windows overlay that the runtime jar
  did, so the native libraries, their 108 MiB cache and the startup figures above are unchanged. The runtime jar is a
  library of about 0.3 MB now, with no OpenJFX.
- **Each plugin carries its own runtime and bridge.** A plugin jar grows by them, relocated: the scaffold's release jar
  is 582 KB with 289 entries (four under `web/`), most of them the runtime's and the bridge's classes. Each plugin's copy is loaded by
  that plugin's class loader, so N takx-reactive plugins load N copies of the runtime's classes; the JavaFX classes
  and WebKit are still loaded once.
- **Bridge calls, event delivery and painting** run in the plugin's own runtime copy, with the same code paths as 0.2;
  the host only adds per-WebView console routing and the cross-plugin host event table, neither on a measured path.

## Setup

| | |
|---|---|
| Commit | `release/0.1.0` at `c7a0d3b` (PR #127 merged) |
| Runtime | `plugin.takx-reactive-runtime-0.1.0.jar`, release build (manifest `TAKX-Reactive-Build: release`), sha256 `b8240c50…` |
| Example | `plugin.takx-reactive-example-0.1.0.jar` built with `-PexamplePerf=true` (the published build has no harness), sha256 `3b4facf6…` |
| TAKX | 5.8.0, on a throw-away ProjectData, through `scripts/takx-session.sh` |
| JVM | TAKX's bundled Eclipse Adoptium (Temurin) 17.0.17+10, `-Xmx23654m` (TAKX's launcher default) |
| Machine | Intel Core Ultra 7 255H (16 threads), 30 GB RAM, Ubuntu 24.04.4, Linux 7.0.0-38-generic |
| Display | **The real desktop**: X11 (Xorg) display `:0`, GNOME Shell 46.0, 5120×1440. This is not a private Xephyr or Xvfb display (#126): see "What these numbers don't cover" |
| Date | 2026-11-30, 21:25–22:14 UTC; the 5-run leak session 22:38–22:43 UTC |
| Load | CoT into TAKX's receive path, every item moved once a second (`HZ=1`), with a `LAT-<ms>` probe item retitled every 1 s. "Quiet" = no items and only the probe (`ITEMS=0 HZ=0`) |
| Comparison | 15 s per panel per repetition. The order alternates (none, React, native, then native, React, none). 6 repetitions (500 items: 4, to fit the 10-minute session cap). The 100-item cell is pooled from two sessions (2 + 6 repetitions). **CPU leaves out repetition 1 as warm-up** (see "Outliers") |
| Sampling | TAKX's own CPU time, every 1 s, in TAKX's process (WebKit renders in-process, so it is included). Only full samples inside a measured phase are used |

Sessions (raw JSON in `perf-results/0.1.0/real/`):
- `perf-100.json`: the scenario, round trips, the leak check and a 2-repetition comparison at 100 items.
- `scenario-100-5runs.json`: the scenario 5 times in one process, for the leak trend.
- `compare-{quiet,100,250,500}.json`.

All of them passed the harness's checks. In every session the EDT never waited on the JavaFX thread. Each file's
`provenance` records the commit, the example's build, the display, and the sha256 of both installed jars, all taken
from the session log.

## Send → painted (ms)

Both panels end at the same point: the end of the Swing paint pass on the EDT that put the new title into TAKX's
window (`PaintClock`).

| load | React mean | median | p95 | sd | native mean | median | p95 | sd | React − native (mean) | n per panel |
|---|---|---|---|---|---|---|---|---|---|---|
| quiet | 178.3 | 178 | 188 | 6.3 | 105.1 | 105 | 106 | 1.5 | 73 | 90 |
| 100 @ 1 Hz | 190.7 | 192 | 206 | 11.3 | 105.3 | 105 | 109 | 1.9 | 85 | 120 |
| 250 @ 1 Hz | 200.6 | 200 | 213 | 7.4 | 106.6 | 105 | 117 | 4.2 | 94 | 90 |
| 500 @ 1 Hz | 205.4 | 205 | 218 | 7.4 | 106.4 | 105 | 110 | 4.1 | 99 | 60 |

Every ping was painted by both panels (painted/sent = n/n in every cell).

**Where React's time goes** (100 @ 1 Hz, means; `stage` columns in the tables):
- The batch reaches the page at 104 ms. The native batch flushes at 103 ms: both use the bridge's 100 ms debounce.
- React commits at 131 ms.
- The page's second animation frame comes at 173 ms.
- The `JFXPanel` paint on the EDT ends at 191 ms.

**React's bias.** React's sample ends at the first `JFXPanel` paint after the page reports, which is two animation
frames after the commit. The commit's own frame most likely reached the EDT up to one JavaFX pulse earlier (~17 ms at
60 Hz). So React's figures may be up to ~17 ms too high. Native's figures have no such bias. Even with this bias
removed, React is 56–82 ms slower than native at these loads.

## TAKX CPU (% of one core)

**Each panel's cost.** For each repetition, I took the panel phase's mean CPU less the no-panel phase's mean in the
same repetition. The table gives the mean and spread of those differences. Repetition 1 is left out as warm-up. "None"
means the React panel is collapsed and paused and no native panel exists, under the same load.

| load | React cost: mean ± sd (min–max) | native cost: mean ± sd (min–max) | reps | phase means none / React / native |
|---|---|---|---|---|
| quiet | +3.4 ± 2.2 (0.4–6.4) | −0.1 ± 1.4 (−1.5–1.5) | 5 | 10.6 / 14.0 / 10.5 |
| 100 @ 1 Hz | +14.1 ± 4.6 (7.4–19.5) | +7.1 ± 4.6 (0.9–13.4) | 6 | 37.2 / 51.3 / 44.2 |
| 250 @ 1 Hz | +25.6 ± 5.0 (21.5–32.8) | +7.2 ± 5.6 (0.3–14.5) | 5 | 72.9 / 98.5 / 80.2 |
| 500 @ 1 Hz | +64.1 ± 11.3 (52.9–75.5) | +14.0 ± 16.2 (−4.0–27.4) | 3 | 117.8 / 181.9 / 131.7 |

React's cost grows with the load. The Perf page renders one DOM row for every item, and every batch (about 2 per
second, each carrying every moved item) re-renders the whole list in WebKit. The `JTable` paints only its visible rows.
A virtualized list would probably narrow this gap, but it was not measured. At 500 items the native figure rests on 3
repetitions that disagree (−4 to +27), so treat it as rough.

**Scenario, 100 items** (`perf-100.json`, 3 runs): with the list mounted, `churn` averages 78.6 % (sd 28.4, n=30),
against 47.0 % (sd 15.8, n=30) in `unsubscribed`, which has the same load and no hook. So the library and the list
cost about 32 points on a busy map. The 5-run session gives 64.4 % against 42.9 % (n=50 each), or about 22 points. The idle phases (closed, idle, subscribed, loaded, cleaned, closed-after) are
7.5–16 %. `load` and `cleanup` are shorter than one sample, so they are left blank (see "Outliers").

## Memory

Every reading was taken after full GCs and a 2 s settle.

**Each panel's own footprint**: the panel's settled reading after its setup (shown, subscribed, every item listed),
less the no-panel reading in the same repetition. Mean ± sd over repetitions:

| load | React heap MB | native heap MB | React RSS outside heap MB | native RSS outside heap MB |
|---|---|---|---|---|
| quiet | 2.3 ± 0.3 | 0.1 ± 0.2 | −7 ± 7 | 1 ± 14 |
| 100 @ 1 Hz (6 reps) | 2.3 ± 0.1 | 0.1 ± 0.2 | 7 ± 31 | 5 ± 23 |
| 250 @ 1 Hz | 2.3 ± 0.1 | 0.1 ± 0.2 | 46 ± 177 | 60 ± 220 |
| 500 @ 1 Hz (4 reps) | 3.0 ± 1.5 | 0.8 ± 1.5 | 157 ± 262 | 158 ± 366 |

- **Heap is the reliable number.** Showing the React panel holds 2–3 MB more Java heap. Native holds less than 1 MB.
- **RSS is not.** Its spread is larger than any difference between the panels, and under load TAKX's RSS grows by
  itself even in the no-panel phase. These RSS figures say nothing about which panel uses more native memory.
- **What the React footprint leaves out.** The React panel's WebView stays loaded, collapsed and paused, in the other
  phases. So its footprint is the cost of showing and subscribing the page. It is not the one-off cost of loading
  JavaFX and WebKit into TAKX, which the harness doesn't isolate. For scale: TAKX with the example loaded has
  2.4–2.8 GB RSS, of which 1.3–1.5 GB is outside the Java heap.

**Leak check.** Each reading was taken after `closed-after`, following full GCs and a settle:

| run | heap after GC MB (3 runs, `perf-100`) | RSS outside heap MB (3 runs) | heap after GC MB (5 runs, `scenario-100-5runs`) | RSS outside heap MB (5 runs) |
|---|---|---|---|---|
| 1 | 334.7 | 1343.2 | 336.6 | 1328.8 |
| 2 | 335.5 | 1450.1 | 337.4 | 1420.2 |
| 3 | 336.2 | 1489.0 | 338.1 | 1431.6 |
| 4 | | | 338.9 | 1468.3 |
| 5 | | | 339.6 | 1473.3 |

- **The Java heap grows about 0.7–0.8 MB per run, steadily, and doesn't level off over 5 runs.** The 5-run steps are
  +0.73, +0.74, +0.75 and +0.70 MB. The heap at `closed`, before each run, grows the same way. Each run creates and
  removes 101 map items. The growth could be in the library, in the example page or in TAKX: I didn't take a heap
  histogram, so the source isn't identified.
- **RSS outside the heap** grows unevenly: +91, +11, +37, then +5 MB. That may be warm-up and allocator retention,
  but it is noisy and 5 runs can't separate it from a slow leak.
- **The harness's verdict** is "levels off" for both. That only means the growth stayed under its thresholds of
  32 MB heap and 128 MB RSS per run.
- **What this shows:** no leak large enough to see in 5 runs. A slow heap growth is real, and a longer soak test
  wasn't run.

## Bridge round trips (ms, 50 each, `perf-100.json`)

| round trip | mean | median | p95 | sd |
|---|---|---|---|---|
| `syncRead` (`getMapCenter`) | 19.2 | 18 | 50 | 19.0 |
| `queuedWrite` (`updateMarker` returns) | 16.8 | 17 | 23 | 5.8 |
| `queuedWriteApplied` (write, then read back) | 22.6 | 20 | 50 | 13.3 |
| `eventDelivery` (Java `emit` → page listener) | 0.7 | 1 | 1 | 0.6 |

## Jars and the OpenJFX native libraries

| | |
|---|---|
| Runtime jar | 86.1 MB on disk. It holds OpenJFX for Linux (52.7 MB uncompressed) and the Windows overlay (34.8 MB) |
| Example jar (plain, as published) | 0.5 MB |
| Native libraries unpacked | 108 MiB (`du`), written to `~/.openjfx/cache/<version>/`, of which `libjfxwebkit.so` is 107 MiB |
| Loading them, no cache yet | 503 ms mean (median 482, p95 606, sd 53, n=10) |
| Loading them, cache present | 888 ms mean (median 924, p95 1091, sd 135, n=10) |

**Later starts are slower than the first.** The first time TAKX opens a React panel, OpenJFX's `NativeLibLoader`
only copies each library out of its jar (`Files.copy`): about 0.5 s. On every later start, the cached copy exists, so it
checks it. It reads the jar entry through an MD5 digest and computes the MD5 of the cached file (`calculateCheckSum`).
That costs about 0.9 s. The bytecode (`javap`) shows these calls. Two MD5 passes over the 112 MB `libjfxwebkit.so`
take about 330 ms (`md5sum`, PR #133 review), which accounts for most of the gap. So the 0.9 s is paid on every start
after the first, and the 108 MiB stays on disk. These timings come from a standalone JVM (`perf-results/openjfx-unpack/run.sh`), not from inside TAKX.

## Outliers and checks

- **Warm-up in the first repetition** (PR #133 review round 1). In every compare-only session, repetition 1 starts a few
  seconds after TAKX does, and its no-panel phase reads 2–3 times the later repetitions. Examples: quiet 32.5 against
  9.6–11.7; 500 items 176.0 against 114.7–120.6. That understated both panels' cost. The alternating order can't cancel
  a one-off. `perf-table.ts` now leaves repetition 1 out of every CPU figure, and reports each panel's cost as the paired
  per-repetition difference. An earlier version of this page, which didn't do this, said +12/+54 for React and "at
  most 5 points" for native. Latency and memory still use all repetitions: repetition 1's latency is within 5 ms of the later repetitions' means, and memory is read
  after GCs.
- **The 732 % `load` sample** (PR #127 review round 2): `load` and `cleanup` are shorter than one 1 s sample.
  `perf-table.ts` now leaves any scenario phase with fewer than 2 full samples blank, and names the samples it left
  out. Only the 5-run session got one: a single full `load` sample (808.5 %), which the table leaves blank.
- **The native panel's footprint.** At 2 repetitions (`perf-100.json`), native showed +48 MB of RSS outside the heap
  against React's +21 MB. The 6-repetition session at the same load didn't reproduce it (5 ± 23 against 7 ± 31). So it
  was noise, and the table above uses the 6-repetition figures.
- **Re-running a cell stays within noise.** I ran the 100-item cell twice, in separate sessions:

  | | `perf-100.json` (2 reps) | `compare-100.json` (6 reps) |
  |---|---|---|
  | React send → painted | 188.4 ± 9.8 | 191.4 ± 11.7 |
  | native send → painted | 105.2 ± 1.3 | 105.4 ± 2.0 |
  | CPU cost React (paired, rep 1 left out) | +15.8 (n=1) | +13.8 ± 5.0 (n=5) |
  | CPU cost native (paired, rep 1 left out) | +9.8 (n=1) | +6.5 ± 4.9 (n=5) |

  The PR #127 author's and reviewer's runs gave React 193.9 and 191.5, and native 105.3 and 106.2. The PR #133
  reviewer re-ran the quiet cell and got React 180.6, native 105.6 and React heap footprint 2.3 MB, against 178.3, 105.1
  and 2.3 here.
- **The batching is the same on both sides** (rixau/atak-reactive#40). The native batch flushes at 102–104 ms and the
  React page receives its batch at 104–106 ms in every cell. Neither panel is starved, and no deadline is missing.

## What these numbers don't cover

- **The private display (#126).** These numbers are from the real desktop, which is what users see. #126's private
  Xephyr/Xvfb display was not merged while this was measured, and this machine has no Xvfb. So there is no
  private-display comparison yet. Rendering on a private X server would change the EDT and JavaFX paint costs, so the
  numbers above shouldn't be compared with numbers from #126's display.
- **Windows and macOS** (Phase 5's Windows smoke test is owner-only).
- The one-off cost of loading JavaFX and WebKit into TAKX (see "Memory").
- A virtualized React list.
