# Performance: React panel vs a native Swing panel in TAKX (0.1.0)

Measured for #106 with the #103 harness (`example/PERF.md`, `docs/decisions/103-perf-harness.md`). Every number here is
in `perf-results/0.1.0/tables.md`, which `perf-results/regen.sh` regenerates from the committed raw JSON next to it.

## Summary (for the README)

On a Linux desktop, a React panel shows a map change **about 75–100 ms later than a native Swing `JTable` does**: 178 ms
against 105 ms on a quiet map, and 205 ms against 106 ms with 500 items moving at 1 Hz (mean, send to painted on
screen). Both panels wait the same ~103 ms for the bridge's batching. The rest of React's figure is WebKit (React's
commit, then the page's next frames) and the JavaFX-to-Swing hop. React's figure may be up to one JavaFX pulse
(~17 ms) too high. Showing the React panel costs TAKX **12 points of one core with 100 moving items, and 54 points with
500**. The native panel costs at most 5 points. Showing either panel adds about **2 MB of Java heap** (React) or less
than 1 MB (native). The extra RSS is too noisy to measure at these sizes. Three runs in one TAKX process show **no
leak**. The runtime jar is **86 MB**. JavaFX copies **108 MiB** of native libraries into `~/.openjfx/cache` and spends
**0.5–0.9 s** loading them each time TAKX starts.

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
| Date | 2026-11-30, 21:25–22:14 UTC |
| Load | CoT into TAKX's receive path, every item moved once a second (`HZ=1`), with a `LAT-<ms>` probe item retitled every 1 s. "Quiet" = no items and only the probe (`ITEMS=0 HZ=0`) |
| Comparison | 15 s per panel per repetition. The order alternates (none, React, native, then native, React, none). 6 repetitions (500 items: 4, to fit the 10-minute session cap). The 100-item cell is pooled from two sessions (2 + 6 repetitions) |
| Sampling | TAKX's own CPU time, every 1 s, in TAKX's process (WebKit renders in-process, so it is included). Only full samples inside a measured phase are used |

Sessions (raw JSON in `perf-results/0.1.0/real/`): `perf-100.json` (scenario, round trips, leak check and a
2-repetition comparison at 100 items) and `compare-{quiet,100,250,500}.json`. All of them passed the harness's checks.
In every session the EDT never waited on the JavaFX thread.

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

The mean of the 1 s samples in each comparison phase. "none" means the React panel is collapsed and paused and no
native panel exists, under the same load.

| load | none | React shown | native shown | React − none | native − none | sd (none / React / native) |
|---|---|---|---|---|---|---|
| quiet | 14.2 | 14.7 | 11.0 | +0.5 | −3.2 | 11.5 / 4.9 / 4.2 |
| 100 @ 1 Hz | 42.6 | 54.8 | 47.1 | +12.2 | +4.5 | 15.4 / 10.4 / 9.7 |
| 250 @ 1 Hz | 81.0 | 101.5 | 82.6 | +20.5 | +1.6 | 21.3 / 15.2 / 12.6 |
| 500 @ 1 Hz | 132.3 | 186.0 | 134.9 | +53.7 | +2.6 | 32.7 / 20.3 / 19.3 |

React's cost grows with the load. The Perf page renders one DOM row for every item, and every batch (about 2 per
second, each carrying every moved item) re-renders the whole list in WebKit. The `JTable` paints only its visible rows.
A virtualized list would probably narrow this gap, but it was not measured. The "none" phase is the noisiest: it
holds TAKX's own spikes, up to 266 % in one sample at 500 items.

**Scenario, 100 items** (`perf-100.json`, 3 runs): with the list mounted, `churn` averages 78.6 % (sd 28.4, n=30),
against 47.0 % (sd 15.8, n=30) in `unsubscribed`, which has the same load and no hook. So the library and the list
cost about 32 points on a busy map. The idle phases (closed, idle, subscribed, loaded, cleaned, closed-after) are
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

**Leak check** (`perf-100.json`, 3 scenario runs in one TAKX process, read after `closed-after`):

| run | Java heap after GC MB | RSS outside the heap MB |
|---|---|---|
| 1 | 334.7 | 1343.2 |
| 2 | 335.5 | 1450.1 |
| 3 | 336.2 | 1489.0 |

Both level off: the Java heap grows by under 1 MB per run, and RSS outside the heap grows by 107 MB, then 39 MB (the
threshold is 128 MB). The verdict is no leak.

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

**The cache doesn't make later starts faster.** OpenJFX's `NativeLibLoader` inflates and hashes each library from its
jar on every start, and when a cached copy exists it hashes that copy too, so it can compare the two. The bytecode
shows this: `cacheLibrary` digests the jar entry, and `calculateCheckSum` digests the cached file. So every TAKX start
that opens a React panel pays about 0.5–0.9 s on this machine, mostly for `libjfxwebkit.so`, and the 108 MiB stays on
disk. These timings come from a standalone JVM (`perf-results/openjfx-unpack/run.sh`), not from inside TAKX.

## Outliers and checks

- **The 732 % `load` sample** (PR #127 review round 2): `load` and `cleanup` are shorter than one 1 s sample.
  `perf-table.ts` now leaves any scenario phase with fewer than 2 full samples blank, and names the samples it left
  out. These sessions got no full sample in either phase.
- **The native panel's footprint.** At 2 repetitions (`perf-100.json`), native showed +48 MB of RSS outside the heap
  against React's +21 MB. The 6-repetition session at the same load didn't reproduce it (5 ± 23 against 7 ± 31). So it
  was noise, and the table above uses the 6-repetition figures.
- **Re-running a cell stays within noise.** I ran the 100-item cell twice, in separate sessions:

  | | `perf-100.json` (2 reps) | `compare-100.json` (6 reps) |
  |---|---|---|
  | React send → painted | 188.4 ± 9.8 | 191.4 ± 11.7 |
  | native send → painted | 105.2 ± 1.3 | 105.4 ± 2.0 |
  | CPU none | 37.4 ± 7.3 | 44.3 ± 17.0 |
  | CPU React | 55.8 ± 10.6 | 54.4 ± 10.4 |
  | CPU native | 47.7 ± 9.1 | 46.9 ± 9.9 |

  The PR #127 author's and reviewer's runs gave React 193.9 and 191.5, and native 105.3 and 106.2.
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
