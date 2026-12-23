# Performance: React panel vs a native Swing panel in TAKX, and the bridge under stress (measured on 0.1.0 and 0.3.0)

0.1.0 was measured for #106 with the #103 harness (`example/PERF.md`), on the real desktop. 0.3.0 was measured again
for #382 with the same harness plus atak-reactive's remaining bridge stress cases, on a private Xvfb display. Every
number here is in `perf-results/<version>/tables.md`, which that folder's `regen.sh` (0.1.0: `perf-results/regen.sh`)
regenerates from the committed raw JSON next to it.

## Summary (for the README)

On a Linux desktop (0.1.0), a React panel shows a map change **about 75–100 ms later than a native Swing `JTable` does**: 178 ms
against 105 ms on a quiet map, and 205 ms against 106 ms with 500 items moving at 1 Hz (mean, send to painted on
screen). Both panels wait the same ~103 ms for the bridge's batching. The rest of React's figure is WebKit (React's
commit, then the page's next frames) and the JavaFX-to-Swing hop. React's figure may be up to one JavaFX pulse
(~17 ms) too high. 0.3.0 on a private display gives the same picture by median (164–191 ms against 103–118 ms), with a
longer React tail under load (see "0.3.0, measured").

**CPU.** Showing the React panel costs TAKX about **3, 14, 26 and 64 points of one core** with 0, 100, 250 and 500
moving items. The native panel costs about **0, 7, 7 and 14**. These are means of per-repetition differences, with a
spread of 2–16 points (0.1.0, desktop). On the private display TAKX renders its map in software and its own CPU
swings by 30–60 points, so the 0.3.0 sessions can't resolve a panel's cost below about 30 points.

**Memory.** Showing either panel adds about **2–3 MB of Java heap** (React) or less than 1 MB (native), in both
versions. The extra RSS is too noisy to measure at these sizes.

**Leaks.** Over 5 runs in one TAKX process, the Java heap grew a steady **~0.7 MB per run** and didn't level off, in
0.1.0 and again in 0.3.0. A 6-minute soak at 500 moving items (0.3.0) kept the heap after a GC flat (+0.3 MB per
minute) with every probe painted and the page answering throughout.

**Under stress (0.3.0, #382).** The batch deadline sets the pace exactly as in atak-reactive: under a continuous feed
the page gets a batch every 205, 332 and 498 ms at a 150, 300 and 500 ms deadline, and a map change takes 216, 290 and
367 ms to paint (100 items @ 1 Hz). 300 ms stays the default. TAKX's own CoT ingest kept up with 500 and 2000 items
moving at 1 Hz: no backlog formed and no probe was coalesced away, where atak-reactive's emulator saturated at 500.
Removing 500 items at once reaches the page as one batch; a page reload never moves the stream's subscriber count; a
collapsed panel gets every event emitted while hidden, in order, and its list equals TAKX's map within 0.6 s of
showing. A unit test drives 500 items from four threads at once and checks the page's store against a fresh snapshot.

**Startup.** The runtime jar is **86 MB** (since 0.3 the JavaFX host jar holds the same OpenJFX instead, see "What
changed in 0.2.0 and 0.3.0"). JavaFX copies **108 MiB** of native libraries into `~/.openjfx/cache`.
Loading them takes **about 0.5 s the first time TAKX opens a React panel, and about 0.9 s on every later start**: the
cache makes later starts slower, because OpenJFX hashes the cached copy to check it.

## What changed in 0.2.0 and 0.3.0

0.2.0 wasn't measured on its own; 0.3.0 contains its changes and is measured below. What the two versions changed on
the paths measured here:

- **Event delivery** (#185): every event is a `takx:<name>` `CustomEvent` on `window` instead of a call to
  `window.__atakBridge.emit`: one more DOM dispatch per event, one event per batch.
- **Bridge calls** (#187, #190): the page calls frozen JS functions that forward to the marked Java methods, and every
  synchronous call is timed by the slow-call watchdog (about 40 ns on a call of about 5 µs).
- **While the panel is hidden** (#186), plugin events are queued instead of dropped; the map item stream keeps
  collecting, drops its batches while the panel is paused, and the page re-reads the map on show. "Hidden panel"
  below measures both.
- **The JavaFX host** (#298): JavaFX moved out of the runtime into `plugin.takx-reactive-javafx-1.0.0.jar`
  (85 960 605 bytes), which carries the same OpenJFX 21.0.5, so the native libraries, their 108 MiB cache and the
  startup figures are unchanged. The runtime is a library of about 0.3 MB.
- **Each plugin carries its own runtime and bridge**, relocated: the scaffold's release jar is 582 KB with 289
  entries. N takx-reactive plugins load N copies of the runtime's classes; JavaFX and WebKit are loaded once. Bridge
  calls, event delivery and painting run in the plugin's own copy with the same code paths as 0.2.

## 0.3.0, measured (#382)

### Setup

| | |
|---|---|
| Code | `takx-reactive` 0.3.0 (`version.txt`); branch `perf/bridge-stress-382` at `bc6ef99` (main at `6d09be9` plus the harness; the library and runtime are 0.3.0's) |
| Jars | `plugin.takx-reactive-javafx-1.0.0.jar` and `plugin.takx-reactive-example-0.2.0.jar` built with `-PexamplePerf=true`, bundling the **release** runtime 0.3.0 (the JSON's `versions.runtimeBuild`); sha256 in each file's `provenance` |
| TAKX | 5.8.0, on a throw-away ProjectData, through `scripts/takx-session.sh` (the owner's TAKX stopped, then restarted after each session) |
| JVM | TAKX's bundled Temurin 17.0.17+10, `-Xmx23654m` |
| Machine | Intel Core Ultra 7 255H (16 threads), 30 GB RAM, Ubuntu 24.04, Linux 7.0.0-38-generic (as 0.1.0) |
| Display | **A private Xvfb display** (`TAKX_SESSION_DISPLAY=xvfb`, 1920×1080×24, no window manager), not the desktop. TAKX's map and WebKit render through Mesa's llvmpipe on the CPU, in TAKX's process |
| Date | 2026-12-22, 20:00–21:41 UTC, 17 sessions, one at a time |
| Load | CoT into TAKX's receive path. Items 1–3 and the hidden, bulk and reload cases as 0.1.0 (each period's moves in one burst) except where `SPREAD=0.8` is given: then each period's moves are spread over 80 % of it in 20 ms slices, a continuous feed like atak-reactive's `cot-load.py`. Probe every 1 s (items 1–3, as 0.1.0) or every 1.3 s (the stress cases, as atak-reactive: not a multiple of the move period) |
| Repetitions | Comparison: 6 per load (90 pings per panel per cell). Deadline sweep: 8 per cell (≥ 90 pings; 7 paired CPU differences after the warm-up). Saturation: 4 × 30 s. Hidden: 6. Bulk: 10. Reloads: 5. Scenario: 5 runs in one process |

**Why Xvfb, and what it changes.** Sessions run on a private display so they never touch the owner's desktop (#126).
There is no GPU behind it, so TAKX draws its globe in software: with items moving, TAKX's own CPU is 170–270 % of one
core with the moves in bursts and 330–620 % with a continuous feed (the globe redraws on every change), against
37–118 % on the 0.1.0 desktop, and it swings by 30–60 points from one second to the next. Latency carries the same
noise as a longer tail. So:
- **Compare 0.3.0 with 0.1.0 by shapes and medians, not by CPU.** A difference between the two may be the display.
- **CPU differences below about 30 points are not resolved** in these sessions (the paired standard deviations are
  given with every figure). Latencies, batch counts, cadences, ping accounting, memory after a GC and every
  pass/fail check are unaffected by the noise in any way that matters to the conclusions.

All 17 sessions passed every check; the EDT never waited on the JavaFX thread in any of them.

### Items 1–3: the scenario, React vs native, send → painted

| load | React mean | median | p95 | native mean | median | p95 | React − native (median) | 0.1.0 React / native mean |
|---|---|---|---|---|---|---|---|---|
| quiet | 164.1 | 164 | 179 | 110.8 | 107 | 136 | 57 | 178.3 / 105.1 |
| 100 @ 1 Hz | 221.5 | 186 | 478 | 140.6 | 118 | 370 | 68 | 190.7 / 105.3 |
| 250 @ 1 Hz | 228.8 | 191 | 544 | 117.0 | 108 | 153 | 83 | 200.6 / 106.6 |
| 500 @ 1 Hz | 220.3 | 187 | 339 | 104.3 | 103 | 109 | 84 | 205.4 / 106.4 |

90 of 90 pings painted by each panel in every cell. Medians match 0.1.0's (React 164–191 against 178–205; native
103–118 against 105–106), and the React − native gap grows with the load as it did (57 → 84 ms by median, 0.1.0 73 →
99 by mean). What is new is React's tail: a p95 of 340–540 ms under load where 0.1.0's was 206–218. The batch reaches
the page at the same point as before (stage 1, 111–134 ms mean); the extra time is after it, in WebKit's commit and
frames and the JavaFX → Swing hop, all of which run on a CPU that also draws the globe in software here. I read the
tail as the display, not 0.3.0: the native panel shows a smaller tail at 100 items too (p95 370).

**CPU per panel** (paired by repetition, repetition 1 left out, n=5): React +1.2 ± 4.7 (quiet), −12.2 ± 13.4, +10.1 ±
13.8, +4.4 ± 26.1 (100, 250, 500 @ 1 Hz); native +0.2 ± 8.8, −10.9 ± 14.3, −6.6 ± 43.8, −24.6 ± 24.2. None of these
is distinguishable from 0 on this display (0.1.0 on the desktop: React +3, +14, +26, +64; native 0, +7, +7, +14).

**Footprint** (settled heap after the panel's setup, less no panel's): React 2.9–3.0 MB, native 0.0 ± 0.2 MB at every
load (0.1.0: 2.3–3.0 and 0.1–0.8).

**Scenario** (`scenario-100-5runs`, 100 items, bursts): `churn` 197.4 % (sd 36.6, n=50) against `unsubscribed`
179.8 % (sd 35.4, n=50): **the library and the list cost about 18 points on a busy map** (0.1.0: 22 and 32 points).
`unsubscribed` received 0 batches in every run; the idle phases are 23–57 %.

**Leak check**, 5 runs in one process: heap after GC 342.4 → 345.3 MB (+0.77, +0.75, +0.67, +0.69 per run: the same
steady ~0.7 MB per run as 0.1.0); RSS outside the heap 1620 → 2025 MB (+172, +73, +114, +46). Both under the
harness's thresholds; the heap growth is still unexplained (no heap histogram taken), and RSS outside the heap grows
faster than on the desktop, where llvmpipe's buffers don't exist.

**Round trips** (ms, 50 each): `syncRead` median 1 (mean 28, p95 85), `queuedWrite` 43.9 (median 43),
`queuedWriteApplied` 79.6, `eventDelivery` 0.5. Writes are 2–3× 0.1.0's (16.8, 22.6): they wait for the EDT, which is
busier on this display; I can't separate that from 0.2's bridge changes with these sessions.

### Item 4: the batch deadline sweep

`DEADLINE_MS` set for the session (perf build only), `SPREAD=0.8`, probe every 1.3 s, 8 repetitions of 15 s per
panel per cell:

| load | deadline | cadence (mean gap) | send → painted mean | median | p95 | batches / 90 s | items / batch | TAKX CPU, React − none |
|---|---|---|---|---|---|---|---|---|
| 100 @ 1 Hz | 150 | 205 ms | 216 | 213 | 323 | 436 | 21 | −10.2 ± 42.9 |
| 100 @ 1 Hz | **300** | 332 ms | **290** | 279 | 461 | 271 | 34 | +9.9 ± 16.6 |
| 100 @ 1 Hz | 500 | 498 ms | 367 | 316 | 662 | 180 | 50 | +26.6 ± 26.8 |
| 500 @ 0.5 Hz | 150 | 202 ms | 222 | 222 | 323 | 443 | 51 | +19.0 ± 15.8 |
| 500 @ 0.5 Hz | **300** | 369 ms | **293** | 281 | 453 | 246 | 93 | +14.1 ± 6.8 |
| 500 @ 0.5 Hz | 500 | 517 ms | 384 | 345 | 651 | 172 | 132 | −0.5 ± 39.5 |

Every ping was painted in every cell (91–94 per cell).
- **The deadline paces delivery.** Cadence tracks it (at 150 ms it is 205: each period's last fifth has no moves, so
  the debounce adds one longer gap per period), and latency falls with it: 367 → 290 → 216 ms at 100 items. 150 ms
  buys 71–74 ms over 300 ms at both loads; 300 ms buys 77–91 ms over 500 ms.
- **The cost can't be read on this display.** Every CPU difference is within about one standard deviation of 0. The
  batches the page handles go up 1.6–1.8× from 300 to 150 ms, which is what would cost WebKit time on a quiet machine.
- **300 ms holds for TAKX**, on the same reasoning atak-reactive used (#41 there): 150 ms would cut the batch size by
  38–45 % and raise the batch rate 1.6–1.8× for a quarter less latency, and nothing measured here argues for changing
  it.

### Item 5: saturation

500 items @ 1 Hz and 2000 items @ 1 Hz (the harness's maximum), `SPREAD=0.8`, library deadline (300 ms), 4 × 30 s per
panel:

| load | pings sent / delivered / coalesced / painted | send → painted mean | p95 | max | slope within a phase (ms per s) | load period start, late mean / max | items / batch | cadence | React − none CPU |
|---|---|---|---|---|---|---|---|---|---|
| 500 @ 1 Hz | 93 / 93 / 0 / 93 | 290 | 457 | 571 | −2.5 to +2.6 | 4 / 302 ms | 168 | 335 ms | +65 ± 34 (n=3) |
| 2000 @ 1 Hz | 92 / 92 / 0 / 92 | 311 | 462 | 497 | −1.8 to +0.8 | 3 / 140 ms | 669 | 333 ms | +128 ± 28 (n=3) |

**No backlog formed.** Move periods started on time on average (4 and 3 ms late at 500 and 2000 items, p95 12 and
7 ms), though the latest started 302 ms late at 500 items and 140 ms late at 2000; they finished within 790 ms of their
start on average (the moves take 800 ms by design), every ping reached the page and was painted, and latency was flat within each phase:
not "seconds and falling", which is what a queue upstream looks like. Feeding CoT into TAKX's receive entry in
process, TAKX ingests 2000 position updates a second on this machine. The cost that does scale is the React panel's:
its batches carry every moved item and the page re-renders the whole unvirtualized list, +65 points at 500 items and
+128 at 2000, the only CPU difference in these sessions clearly above the noise.

### Item 6: soak

500 items @ 1 Hz (`SPREAD=0.8`), the React panel open and subscribed for 362 s, a checkpoint every minute:

| at s | 0 | 61 | 123 | 184 | 246 | 308 | 360 |
|---|---|---|---|---|---|---|---|
| heap after GC, MB | 350.9 | 352.5 | 352.3 | 352.1 | 352.1 | 354.2 | 352.8 |
| RSS outside the heap, MB | 1425 | 1610 | 1890 | 1442 | (no reading) | 3446 | 1672 |
| pings painted since the last | | 47 | 47 | 47 | 48 | 47 | 41 |

- **The heap stays flat**: +0.3 MB per minute by least squares, within a 3 MB band.
- **RSS outside the heap is noisy, and not shown flat**: it went up and back down twice; one reading failed (left
  out, never counted as 0). The least-squares slope over the six readings is +168 MB per minute, driven by a single
  3446 MB reading at 308 s; without that reading it is +21 MB per minute. Six minutes can't tell a slow growth from
  noise. Total RSS grew 2.7 → 9.4 GB, which is the Java heap's committed size growing under allocation (`-Xmx` is
  23 GB), not live data: the heap after a GC didn't move.
- **No hang**: the page answered at every checkpoint, 271 of 271 pings were painted (mean 296 ms, max 542), 1084
  batches arrived at 334 ms cadence, and the EDT lagged at most 46 ms.

### Item 7: hidden panel under load

500 items @ 1 Hz (`SPREAD=0.8`), the panel collapsed for 15 s, 6 repetitions, with the hook unmounted
(`hidden-none`) and mounted (`hidden-subscribed`: the stream keeps collecting and drops its batches while paused):

- **CPU**: 388.2 % against 395.5 %, a paired difference of +7.3 ± 46.7 points (n=5): below the noise, as in
  atak-reactive (248 % vs 250 %).
- **The backlog on reopen is whole.** 199 plugin events were emitted while hidden in each repetition; all 199
  arrived, in order, none dropped (`eventsDroppedWhilePaused` 0), the first 104–147 ms and the last 109–159 ms after
  the panel was shown. The list's store equalled TAKX's map (every uid, position, title and type) 395–613 ms after
  showing, in all 6.

### Item 8: bulk removal

10 times: 501 items listed, then all deleted in one EDT task. TAKX's deletion took 499–1183 ms; the removal reached
the page **as one batch of 501 uids** every time, 37–83 ms after the deletion returned, and the list was empty
589–1312 ms (mean 765) after it started. None were left on the map, and the page's whole store equalled TAKX's map
after each.

### Item 9: concurrent mutation (unit test)

`lib/src/test/.../MapItemsConcurrencyTest.java`, 5 repetitions in CI: 500 items changed, added and removed from four
background threads (as TAKX's CoT threads) while the EDT removes items too and batches flush and are delivered; after
quiescence the store the page builds from the batches (applied as `MapItemStore` does) must equal a fresh
`getMapItemsSnapshot`, and no batch may carry a uid in both `removed` and `updated` (atak-reactive's BHV-MI-26 and
BHV-MI-41). It fails, 5 of 5 repetitions, without the on-map check that drops an update of a removed item, and
without the locks that serialize appends (the change lock and the batcher's). Narrower races (one lock of the two
removed) are covered by the deterministic tests in `MapItemsReviewRound1Test` and `EventStreamTest`, not by this one.

### Item 10: the page rebuilt while subscribed

atak-reactive's case is the Android WebView renderer process dying: the host destroys the WebView and builds a new
one with a fresh bridge. TAKX has no renderer process (WebKit runs inside TAKX; a crash there takes TAKX down) and no
code path that rebuilds a panel's WebView or `JFXPanel` while its plugin runs; stopping and starting the plugin builds
a new panel and a new bridge, which the regular headless checks already cover (`fx-runtime-survived-restart`). The
nearest equivalent that keeps the bridge is **a page reload**, where the subscriber count could drift. Measured
(`perf-reload`, 100 items @ 1 Hz, 5 reloads): the map item stream's start count was 0 unsubscribed and 1 with the
hook mounted, dropped to 0 at each reload (`pageLoading` resets it), was 1 again with the hook remounted every time,
and 0 after the last unmount; batches flowed after every reload.

## TAKX against atak-reactive

atak-reactive's figures are from an x86_64 Android emulator (ATAK 5.6, WebView 113, software GL), `example/PERF.md`
there. TAKX's are from a desktop JVM on a private Xvfb display (software GL too). The absolutes don't transfer: the
platforms, the renderer (a separate Chromium process there, WebKit inside TAKX here) and the native controls differ.
What can be compared is how each figure moves with the load and the settings.

| | atak-reactive | TAKX 0.3.0 | Same shape? |
|---|---|---|---|
| Send → painted, quiet (React vs native) | 146 vs 128 ms (+18) | 164 vs 111 ms (+53; desktop 0.1.0 +73) | Both pay the 100 ms debounce; TAKX's WebView hop (WebKit → JavaFX → Swing paint) costs 50–70 ms more than Android's compositor |
| Latency vs load, React − native | mean +12, +35, −28 ms; median +11, +36, −3 ms at 100, 250, 500 | mean +81, +112, +116 ms; median +68, +83, +84 ms at 100, 250, 500 | No. On Android the gap stays small and React wins at 500 (rebinding a `ListView` on the main thread costs more); in TAKX React stays at ~220 ms (mean 222, 229, 220) while the `JTable`, which paints only its visible rows, gets faster (mean 141, 117, 104 ms), so the gap widens. Different native controls, different loads (atak-reactive's continuous at a 500 ms deadline, TAKX's in bursts) |
| Deadline sweep, latency at 500 / 300 / 150 ms (100 @ 1 Hz) | 337 / 225 / 144 | 367 / 290 / 216 | Yes: the same fall, 193 ms there and 151 ms here over the sweep. TAKX is 30, 65 and 72 ms higher at 500, 300 and 150 ms: the gap is not constant, and widens as the deadline shrinks |
| Deadline sweep, cadence | 0.48 / 0.32 / 0.16 s | 0.50 / 0.33 / 0.21 s | Yes: the timer paces delivery in both. TAKX's 150 ms cell is slower because each period's last fifth is quiet |
| Deadline sweep, CPU | ATAK +3.3, +8.8, +10.7; renderer 4.0, 5.0, 8.3 % | +26.6, +9.9, −10.2 ± 17–43 | Not comparable: TAKX's figure includes WebKit and can't be resolved on Xvfb. atak-reactive resolved the renderer's share because it is a separate process |
| Saturation, 500 items @ 1 Hz | Emulator ingest fell behind: 21–30 s latencies, falling; ~¼ of pings coalesced away | No backlog at 500 or 2000 @ 1 Hz; 0 coalesced; flat latency | No: this is the host's ingest, not the bridge. Both bridges flushed on schedule (0.66 s there, 0.33 s here) |
| Soak at 500 items | 5.5 min: renderer 57–69 MB, no trend, no ANR | 6 min: heap after GC flat (+0.3 MB/min), RSS outside the heap noisy (+168 MB/min by least squares, +21 without its one 3446 MB reading), no hang, every ping painted | Heap and hang: yes. RSS outside the heap: not shown flat (see item 6) |
| Hidden panel, 500 items | 248 % vs 250 % (below noise) | +7 ± 47 points (below noise); backlog whole on reopen | Yes; TAKX also checks the backlog (atak-reactive didn't measure it) |
| Churn − unsubscribed (the library's cost on a busy map) | ATAK +24.5 / +7.7 points (two runs; "under ~25"); renderer +1.4 / +1.5 | +18 points (0.3.0, Xvfb); +22 / +32 (0.1.0, desktop) | Same order: under ~30 points of one core at 100–200 items. TAKX's figure includes WebKit's share, which atak-reactive's ATAK figure doesn't |
| Bulk removal | rows disappear | 501 uids in one batch, list empty in ~0.8 s | Yes |
| Renderer / page rebuilt while subscribed | fresh bridge, no refcount drift | page reload: count 1 after every remount, 0 after the last unmount | Equivalent case only (see item 10) |

**Where they differ, and why.** (1) TAKX's React panel is slower than its native control by 57–84 ms by median (53–116
by mean) where atak-reactive's is at parity: the desktop WebView reaches the screen through JavaFX and a Swing paint,
Android's through its own compositor, and TAKX's native control is a cheaper `JTable`. (2) TAKX's ingest didn't saturate where the
emulator's did: the load enters in process and the desktop is faster. (3) CPU: atak-reactive could separate the
renderer's cost because it runs in its own process; TAKX's includes WebKit and, on Xvfb, sits on top of a software-
rendered globe, so only large costs (the React list at 500–2000 items) show.

## 0.1.0, measured (#106, the real desktop)

### Setup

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

### Send → painted (ms)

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

### TAKX CPU (% of one core)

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

### Memory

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

### Bridge round trips (ms, 50 each, `perf-100.json`)

| round trip | mean | median | p95 | sd |
|---|---|---|---|---|
| `syncRead` (`getMapCenter`) | 19.2 | 18 | 50 | 19.0 |
| `queuedWrite` (`updateMarker` returns) | 16.8 | 17 | 23 | 5.8 |
| `queuedWriteApplied` (write, then read back) | 22.6 | 20 | 50 | 13.3 |
| `eventDelivery` (Java `emit` → page listener) | 0.7 | 1 | 1 | 0.6 |

### Jars and the OpenJFX native libraries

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

### Outliers and checks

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

### What these numbers don't cover

- **The private display (#126).** These 0.1.0 numbers are from the real desktop, which is what users see; no private
  display existed then. 0.3.0's (above) are from a private Xvfb display, where TAKX renders in software: compare the
  two by shape and median, not by CPU.
- **Windows and macOS** (Phase 5's Windows smoke test is owner-only).
- The one-off cost of loading JavaFX and WebKit into TAKX (see "Memory").
- A virtualized React list.
