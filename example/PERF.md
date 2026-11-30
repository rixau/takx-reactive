# Performance harness

How the example measures a React panel against a native Swing panel in TAKX (#103; the numbers are #106's). After
atak-reactive's Perf tab and head-to-head (rixau/atak-reactive#36, #40). Decisions: `docs/decisions/103-perf-harness.md`.

## Pieces

| What | Where |
|---|---|
| Perf page: the scenario's phases, the map item list under test, bridge round trips | `web/src/pages/PerfPage.tsx`, `web/src/perf/scenario.ts`, `web/src/latencyProbe.ts` |
| Native control: the same list in a `JTable`, docked the same way, same listeners, same 100 ms / 300 ms batching | `src/main/java/.../perf/NativePerfPanel.java`, `NativeBatcher.java` |
| Load generator: CoT into TAKX's receive path, items created and moved at a set rate, a `LAT-<ms>` probe | `perf/PerfLoad.java` |
| Sampler: TAKX's CPU, heap, RSS and EDT lag per phase; the EDT-never-waits-on-JavaFX watch | `perf/PerfSampler.java` |
| Headless driver and the raw JSON | `src/main/java/.../PerfChecks.java` |
| JSON to Markdown tables | `web/scripts/perf-table.ts` |

## Running it

```sh
./gradlew :runtime:jar :example:jar          # the runtime jar is a release build by default
TAKX_REACTIVE_PERF_ITEMS=250 example/scripts/perf-session.sh --checks perf-compare
```

`perf-session.sh` runs `scripts/takx-session.sh` (the lock, a throw-away ProjectData, the 10-minute cap) with
`--checks perf` (or `perf-scenario`, `perf-compare`) and prints the tables. Settings, as `TAKX_REACTIVE_PERF_<NAME>`:

| Name | Default | |
|---|---|---|
| `ITEMS` | 100 | load items (plus the probe) |
| `HZ` | 1 | moves per item per second during churn; 0 = probe pings only (a quiet map) |
| `PHASE_MS` | 5000 | each steady scenario phase |
| `CHURN_MS` | 10000 | `churn` and `unsubscribed` |
| `COMPARE_MS` | 15000 | each panel in the comparison |
| `PING_MS` | 1000 | probe interval |
| `SAMPLE_MS` | 1000 | sampler interval |
| `RUNS` | 2 | scenario runs in one TAKX process (leak check) |
| `ROUND_TRIPS` | 50 | iterations of each bridge round trip |

The defaults take about 3 minutes (184 s for a whole `perf` session on the dev machine); split larger loads into several sessions. A phase shorter than `SAMPLE_MS` (often `cleanup`) gets no sample: lower `SAMPLE_MS` to see it. Tables from saved files:
`cd example/web && npm run perf-table -- <out>/perf/perf-run1.json`.

## What a run measures

- **Round trips** (page, `performance.now()`): `syncRead` (`getMapCenter`), `queuedWrite` (`updateMarker` returning),
  `queuedWriteApplied` (the write read back with `getMapItem`, which queues behind it), `eventDelivery`
  (`examplePerf.echo` -> Java's `emit` -> the page's listener).
- **Scenario** (`perf-scenario`): `closed` (panel collapsed, paused) -> `idle` -> `subscribed` (`useMapItems` mounted)
  -> `load` (items created; time until the list shows them all) -> `loaded` -> `churn` (items moving, list mounted)
  -> `unsubscribed` (same load, no hook: the page must receive 0 batches) -> `cleanup` (items deleted) -> `cleaned`
  -> `closed-after`, run `RUNS` times in one process. `churn` minus `unsubscribed` is what the library costs on a busy
  map; `closed-after` heap after a GC per run is the leak check (a leak grows again in run 2).
- **Comparison** (`perf-compare`): the same load with no panel showing, then only the React panel, then only the
  native panel. Each phase has TAKX's CPU/heap/RSS and the probe's "send -> painted" per panel: React reports the
  second animation frame after it commits the new title, the native table when its renderer paints it; both against
  the send time in the title (one clock).

The checks in the results file (`perf-*`) only prove the harness ran and its data is whole (every phase reported,
the list saw every item, 0 batches unsubscribed, both panels painted pings, the EDT never waited on JavaFX). The
numbers live in `<session out>/perf/perf-run<k>.json` (schema `takx-reactive-perf/1`: raw samples, latency samples,
pings, round-trip samples) and every table is derived from those rows.
