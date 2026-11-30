# The Perf harness: Java drives a CoT load, the page drives the phases, TAKX samples itself, a Swing panel is the control

**Decision:**
- **Load is CoT into TAKX's receive path, generated in Java** (`PerfLoad`), not `addMarker`/`updateMarker` from the page as in atak-reactive's Perf tab. Items arrive and move through TAKX's commo receive entry and its own importer, on TAKX's CoT thread, as in the field, so the bridge's listeners and the native panel's fire on the same threads under the same load, and neither panel pays for JS -> Java writes it isn't being measured on. The page still drives the phases (`perf/scenario.ts`) and asks Java for the load (`window.examplePerf.load`). Without a load generator (an interactive run, where the page has no headless session) the page falls back to its own markers and the result says `load.driver: "page"`.
- **Sampling is in-process, from TAKX's own JVM** (`PerfSampler`: process CPU time, heap in use, VmRSS, EDT lag every `SAMPLE_MS`, heap after a GC at the end of `closed` and `closed-after`), not from a separate host process as atak-reactive's `perf-profile.sh` sampled ATAK over adb. On the desktop the WebView renders inside TAKX's process, so TAKX's own CPU and RSS already include it, and the in-process sampler can tag every sample with the exact phase the page entered. A sampler thread and a 50 ms EDT stack read cost far less than the effects being measured; #106 can cross-check with `top`/`pidstat` from outside if a number looks wrong.
- **The native control** (`NativePerfPanel`) lists every map item with the React list's fields (title, position, type) in a `JTable`, docked pinned on the right like the React panel, with the bridge's listener set (`IMapObjectManagerListener` plus a `PropertyChangeListener` per item) and the bridge's batching (100 ms debounce, 300 ms deadline, per-uid fold, read when seen). `NativeBatchTimingTest` fails if those values drift from `BatchTiming.MAP_ITEMS` (rixau/atak-reactive#40: a missing deadline was once charged to the WebView).
- **"Send -> painted"** uses one clock: the probe marker's title is `LAT-<send ms>`; the React list reports the second animation frame after it commits the new title, the native table reports when its renderer paints it.
- **Output** is `<session dir>/perf/perf-run<k>.json` (schema `takx-reactive-perf/1`) with raw rows (samples, latency samples, pings, round-trip samples), never in the results directory (the session reads every `*.json` there as a results file). `example/web/scripts/perf-table.ts` derives every table from the raw rows. The results file only carries `perf-*` checks proving the harness ran and its data is whole; they don't judge the numbers (#106 does).
- Example-visible additions: a third page, `Perf`; a custom bridge `window.examplePerf` on the main panel; the native panel, opened only by the harness or the page's "Native panel" button.

**Context:** #103 (harness for #106's release-build numbers), after rixau/atak-reactive#36 and #40.

**Options considered:**
- *Page-driven load as in atak-reactive:* rejected; atak-reactive's own PERF.md says a native panel can't be measured under it, and its lag figures were inflated by the page's writes.
- *A host-side sampler script reading `/proc/<pid>` of TAKX:* works on Linux only, can't see phase boundaries exactly, and adds a second process to keep in step with the session's cap. Kept possible for #106 as a cross-check.
- *Moving markers through TAKX's map object API on the EDT instead of CoT:* not how items arrive in the field, and it would put the load on the EDT both panels paint on.

**Consequences:**
- A headless `perf` session with the defaults (100 items, 1 Hz, 5 s phases, 10 s churn, 15 s per compared panel, 2 scenario runs) takes about 4 minutes, inside the 10-minute cap; #106 splits larger loads into `perf-scenario` and `perf-compare` sessions with `TAKX_REACTIVE_PERF_*` settings.
- The load generator reuses the Test page's `CotInjection` (TAKX's commo receive entry, called by name); a TAKX upgrade that renames it breaks both.

**Made by:** implementer agent, #103.
