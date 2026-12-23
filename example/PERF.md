# Performance harness

How the example measures a React panel against a native Swing panel in TAKX (#103; the numbers are #106's). After
atak-reactive's Perf tab and head-to-head (rixau/atak-reactive#36, #40). Decisions: #103.

## Pieces

| What | Where |
|---|---|
| Perf page: the scenario's phases, the map item list under test, bridge round trips | `web/src/pages/PerfPage.tsx`, `web/src/perf/scenario.ts`, `web/src/latencyProbe.ts` |
| Native control: the same list in a `JTable`, docked the same way, same listeners, same 100 ms / 300 ms batching | `src/main/java/.../perf/NativePerfPanel.java`, `NativeBatcher.java` |
| The common "painted" point for both panels | `perf/PaintClock.java` |
| Load generator: CoT into TAKX's receive path, items created and moved at a set rate, a `LAT-<ms>` probe | `perf/PerfLoad.java` |
| Sampler: TAKX's CPU, heap, RSS and EDT lag per phase; the EDT-never-waits-on-JavaFX watch | `perf/PerfSampler.java` |
| Bridge stress cases (#382): deadline sweep, saturation, soak, hidden panel, bulk removal, page reloads | `src/main/java/.../PerfStress.java`, `perf/DeadlineOverride.java`, `perf/SessionDeadline.java`, `perf/PingAccount.java`, `perf/StreamProbe.java`, the `perf-*` handlers at the end of `web/src/perf/scenario.ts` |
| Headless driver and the raw JSON | `src/main/java/.../PerfChecks.java` |
| JSON to Markdown tables | `web/scripts/perf-table.ts` |

**Only in a perf build.** `./gradlew :example:jar -PexamplePerf=true` (or `TAKX_REACTIVE_EXAMPLE_PERF=true`) puts the
harness in the example: the Perf page (`VITE_PERF`, the `@perf` alias), `window.examplePerf`, the native panel and the
`perf*` check sets. A plain build, the one published, has none of it; the dev server always has the page.

## Running it

```sh
./gradlew :javafx-host:jar :example:jar -PexamplePerf=true   # the example bundles the release runtime by default
TAKX_REACTIVE_PERF_ITEMS=250 example/scripts/perf-session.sh --checks perf-compare
```

`perf-session.sh` runs `scripts/takx-session.sh` (the lock, a throw-away ProjectData, the 10-minute cap) with
`--checks perf` (or `perf-scenario`, `perf-compare`, or one of the stress sets below) and prints the tables. Anything
after `--` goes to `takx-session.sh` (for example `-- --cap 900` for a longer session). Settings, as `TAKX_REACTIVE_PERF_<NAME>`:

| Name | Default | |
|---|---|---|
| `ITEMS` | 100 | load items (plus the probe) |
| `HZ` | 1 | moves per item per second during churn; 0 = probe pings only (a quiet map) |
| `PHASE_MS` | 5000 | each steady scenario phase |
| `CHURN_MS` | 10000 | `churn` and `unsubscribed` |
| `COMPARE_MS` | 15000 | each panel in the comparison, per repetition |
| `COMPARE_REPS` | 2 | comparison repetitions; the panel order alternates (none, react, native / native, react, none) |
| `SETTLE_MS` | 2000 | quiet time after the GC before each measured comparison phase and each leak reading |
| `PING_MS` | 1000 | probe interval |
| `SAMPLE_MS` | 1000 | sampler interval |
| `RUNS` | 3 | scenario runs in one TAKX process (leak check) |
| `LEAK_RSS_MB` | 128 | RSS growth in the last run that fails the leak check if it doesn't level off |
| `ROUND_TRIPS` | 50 | iterations of each bridge round trip |
| `SPREAD` | 0 | fraction of each move period the items' moves are spread over, in 20 ms slices (#382). 0 moves every item in one burst (0.1.0's load); 0.8 is atak-reactive's `cot-load.py`, a continuous feed that keeps the 100 ms debounce from firing, so the deadline paces the batches |
| `DEADLINE_MS` | 0 | the map item stream's batch deadline for the session (0: the library's, 300 ms; else 100–5000). Set by reflection on the bridge copy in the example jar, by the stress sets only, so only in a perf build; every stress set records the timing it ran with (`stress.batchTiming`) |
| `SOAK_MS` | 300000 | `perf-soak`'s length (at least 60000) |
| `SOAK_CHECK_MS` | 60000 | `perf-soak`'s checkpoints: a full GC, memory, the page's answer, pings painted since the last |
| `HIDDEN_EVENTS` | 200 | plugin events emitted to the collapsed panel in each `hidden-subscribed` phase (at most 250: below the runtime's default paused queue of 256, so none may be dropped) |
| `RELOADS` | 3 | `perf-reload`'s page reloads |
| `BULK_REPS` | 5 | `perf-bulk`'s create-then-remove-all repetitions |

The published 0.1.0 and 0.3.0 numbers are in `docs/perf.md`, with their raw JSON and `regen.sh` in `perf-results/` (`perf-results/regen.sh` for 0.1.0, `perf-results/0.3.0/regen.sh` for 0.3.0). A session needs `TAKX_REACTIVE_STEP_LIMIT_MS` above the comparison's length when `COMPARE_REPS` is over 4 (each repetition takes about 65 s; the default step limit is 300 s). One headline table across loads: `npm run perf-table -- --by-load 'quiet=<file>' '100 @ 1 Hz=<file>,<file>'`.

### The bridge stress sets (#382)

After atak-reactive's stress cases (rixau/atak-reactive#36, #39, #40, #41). Each is a check set of its own, run like the
others (`--checks <set>`); `COMPARE_REPS` and `COMPARE_MS` set the repetitions and phase length where there are phases.
Run them with `TAKX_REACTIVE_STEP_LIMIT_MS` above the set's length (one check runs the whole set; 560000 fits a
10-minute session).

| Set | Item | What it does | Phases |
|---|---|---|---|
| `perf-deadline` | 4 | The React panel against no panel, order alternating, under `ITEMS` at `HZ` spread over `SPREAD`, with `DEADLINE_MS` for the session. The page counts every `mapItemsChanged` batch in the React phase (`batches` rows), and every probe ping sent in it must be painted (while `DEADLINE_MS` is below `PING_MS`; at a longer deadline, none may be lost). One session per cell; `--deadline` makes the sweep's table | `deadline-none`, `deadline-react` |
| `perf-saturation` | 5 | The same, at a load TAKX can't keep up with (500 @ 1 Hz). Every probe ping sent in a React phase is delivered to the page once or coalesced away, and the set fails on any lost one (`pingsLost`); each ping's due time and each move period's lateness (`ticks` rows) show a backlog forming upstream of the bridge | `saturation-none`, `saturation-react` |
| `perf-soak` | 6 | The React panel open and subscribed under churn for `SOAK_MS`; every `SOAK_CHECK_MS` a checkpoint (full GC, heap, RSS outside the heap, the page answering, pings painted since the last) | `soak` |
| `perf-hidden` | 7 | The panel collapsed under load, with the hook unmounted (`hidden-none`) and mounted (`hidden-subscribed`, the stream keeps collecting and dropping batches), order alternating. While hidden, Java emits `HIDDEN_EVENTS` plugin events; on reopen (load stopped first, so the map holds still) every one must arrive in order with none dropped, and the list's store must equal TAKX's map | `hidden-none`, `hidden-subscribed` |
| `perf-bulk` | 8 | `BULK_REPS` times: create `ITEMS` (+ the probe), list them all, then delete every one in one EDT task; the list must empty, TAKX must hold none, and the page's whole store must equal the map | `bulk-remove` |
| `perf-reload` | 10 | The page reloaded `RELOADS` times while subscribed under load: the map item stream's start count (read from the bridge) must be the same with the hook mounted after every reload, and back to the unsubscribed count after the last unmount | none (transitions only) |

Each set's check proves its data is whole (see the checks in `PerfStress.java`). A probe ping that didn't reach the page counts as coalesced only on evidence (#390): the delivered pings just before and after it came in consecutive page batches, so it sat in the later one's batch and was replaced there; any other is lost (`PingAccount.java`). Item 9 of #382, concurrent
mutation, is a unit test (`lib/src/test/.../MapItemsConcurrencyTest.java`), not a session.

```sh
TAKX_REACTIVE_STEP_LIMIT_MS=560000 TAKX_REACTIVE_PERF_ITEMS=100 TAKX_REACTIVE_PERF_SPREAD=0.8 TAKX_REACTIVE_PERF_PING_MS=1300 \
  TAKX_REACTIVE_PERF_COMPARE_REPS=6 TAKX_REACTIVE_PERF_DEADLINE_MS=150 example/scripts/perf-session.sh --checks perf-deadline
cd example/web && npm run perf-table -- --deadline '150 ms, 100 @ 1 Hz=<file>' '300 ms, 100 @ 1 Hz=<file>' ...
```

A ping interval that is a multiple of the move period puts every ping at the same point of the flush cycle; 1300 ms
(atak-reactive's) doesn't. The soak needs a cap above 600 s: `-- --cap 900` and a step limit above `SOAK_MS`.

Split larger loads into several sessions. To pool repeated sessions of one cell into one table (mean, median, p95, sd
over all of them): `cd example/web && npm run perf-table -- <out1>/perf/perf-run1.json <out2>/perf/perf-run1.json`.

## What a run measures, and how

- **Round trips** (page, `performance.now()`, 1 ms resolution in WebKit): `syncRead` (`getMapCenter`), `queuedWrite`
  (`updateMarker` returning), `queuedWriteApplied` (the write read back with `getMapItem`, which queues behind it),
  `eventDelivery` (`examplePerf.echo` -> Java's `emit` -> the page's listener).
- **Scenario** (`perf-scenario`): `closed` (panel collapsed, paused) -> `idle` -> `subscribed` (`useMapItems`
  mounted) -> `load` (items created; time until the list shows them all) -> `loaded` -> `churn` (items moving, list
  mounted) -> `unsubscribed` (same load, no hook: the page must receive 0 batches) -> `cleanup` -> `cleaned` ->
  `closed-after`, run `RUNS` times in one process. `churn` minus `unsubscribed` is what the library costs on a busy map.
- **Leak check**: after `closed` and `closed-after` of each run, full GCs and `SETTLE_MS` of quiet, then Java heap after
  the GC and **RSS outside the Java heap** (RSS less the heap's resident pages, from `/proc/self/smaps`: WebKit, JavaFX, native; total RSS is reported
  too). A leak keeps growing: it fails when the last run's growth is over the
  threshold (RSS `LEAK_RSS_MB`, heap a quarter of it) and at least half the run before's. Warm-up and allocator
  retention level off. With fewer than three runs it is inconclusive.
- **Comparison** (`perf-compare`): the same CoT load with no panel showing, only the React panel, only the native panel,
  `COMPARE_REPS` times with the order alternated. Before each measured phase: the panel's setup (not measured), a GC
  and `SETTLE_MS`; memory is reported as each panel's change in heap after a GC and in RSS across its phase, per
  repetition (heap after full GCs, RSS outside the Java heap, and total RSS), each end read after full GCs and
  `SETTLE_MS`, never as a mean of heap in use (that is GC noise and depends on order). The `none` row is the baseline:
  what TAKX's own memory does under the load with no panel.
- **Send -> painted**: the probe's title carries its send time (one clock). Both panels end at the same point, **the
  end of the Swing paint pass on the EDT that put the new title into TAKX's window** (`PaintClock`): for native, the pass
  in which the table's renderer drew it; for React, the first pass that paints the panel's `JFXPanel` after a repaint it
  requested after the page reported its second animation frame after the commit. So the desktop WebView's hop (JavaFX
  pulse -> JFXPanel image -> EDT paint) is counted; the React figure can be late by at most one JavaFX pulse. A sample
  belongs to the phase its ping was sent in. If TAKX had its own `RepaintManager` the clock can't install, and the JSON's
  `paintPoint` says `fallback` (native: the renderer call; React: the second animation frame).

**Sampling rules.** Every sample lies wholly inside one phase: the sampler closes its interval at each phase change.
Transitions (opening and closing a panel, GC and settle, a panel's setup, draining the last batch) are phases named
`~...`, which no table includes. CPU and EDT lag statistics use samples at least half an interval long. A phase shorter
than `SAMPLE_MS` gets few or no full samples (often `load` and `cleanup`): lower `SAMPLE_MS` to see it. Every statistic
is given with n, mean, median, p95 and standard deviation.

The checks in the results file (`perf-*`) prove the harness ran and its data is whole (every phase reported in order,
the list saw every item, 0 batches unsubscribed, both panels painted pings, the EDT never waited on JavaFX, memory growth under the leak thresholds).
The numbers live in `<session out>/perf/perf-run<k>.json` (schema `takx-reactive-perf/3`: raw samples, latency
samples, pings with their due time, the page's batches, the load's move periods, round-trip samples, settled memory
readings, and what the stress sets recorded under `stress`) and every table is derived from those rows. `perf-table.ts`
also reads 0.1.0's `takx-reactive-perf/2` files.

**Stack frames are redacted when written** (#389). The EDT stacks under `threading` (`firstEdtFxWait`,
`firstEdtFxInternalWait`) and the watchdog's thread summary in the results file keep only JDK, JavaFX/WebKit and
takx-reactive frames (`FrameRedaction`, an allow-list); any other frame reads `[a TAKX frame, redacted by #140]`, and a
class loader or module name in front of a kept frame that isn't the JDK's or this repo's reads `[a TAKX loader, ...]`
or `[a TAKX module, ...]`. So a session's JSON passes `scripts/check-takx-leaks.sh` as written, with no hand edits.
`javax.*`, `sun.*` and `com.sun.*` frames count as the JDK's only inside a JDK module. The full thread dumps the
watchdog writes to the session directory (`threads-*.txt`) are not redacted: keep them out of `perf-results/`.
