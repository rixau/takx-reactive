# Multi-version fixture

Two TAKX app plugins on **different takx-reactive runtime versions in one TAKX** (#312), the point of 0.3.0's split
model (#298): JavaFX comes once per process from the JavaFX host (`plugin.takx-reactive-javafx`), and each plugin
bundles its own runtime and bridge, relocated into its own package, so plugins built on different takx-reactive
versions load side by side.

| | Plugin A | Plugin B |
|---|---|---|
| Jar | `plugin.multi-version-a-0.1.0.jar` | `plugin.multi-version-b-0.1.0.jar` |
| takx-reactive line | this checkout's (`version.txt`) | `0.3.0-compat.<short sha>`: the pinned earlier commit in `compat-commit` |
| Runtime and bridge | relocated into `takxr.multi_version_a` | relocated into `takxr.multi_version_b` |
| Docked | right | left (TAKX may still stack both in one dock station, below) |

Both are one source (`plugin/src/template`, generated per variant into its own Java package) and one static page
(`web/`, no SDK, no npm). Both are dev jars: the e2e drives them only through each runtime copy's own panel test hook
(#306). There is no release jar.

## Plugin B's runtime: the pinned commit

`compat-commit` pins `release/0.3.0` at **be88e4f** ("Test hook: a copy refused in-JVM keeps its channel open so the
live lock holds", #346). Why that commit:

- It is after #304 (PR #335, the runtime as a library on the JavaFX host), with the host API already at level 2
  (#302), so B runs on the same JavaFX host as A.
- It has the two features the checks exercise in B: host events across runtime copies (#305) and one test hook per
  runtime copy (#306, with #346's fix).
- Its runtime is **different code** from HEAD's, not only a different version: it predates the startup dock guard
  (#333, #351, #357), so B's runtime has no `DockGuard` and its hook reports no `dockGuarded`. From #357 on, the
  runtime sources are this branch's.

`build.sh` checks that the difference is real: `runtime-differs.py` compares the two relocated runtimes class by class
(package names normalised, the classes that carry the version left out) and the build fails when they are the same
code. With `compat-commit` at #357's merge it fails; at be88e4f it reports `DockGuard` and two other classes only in A
and four classes changed.

`compat-runtime.sh` checks that commit out in a temporary git worktree (fetching it by id if the clone doesn't have
it), writes `0.3.0-compat.be88e4f` into that worktree's `version.txt`, and publishes its Gradle plugin, bridge,
runtime and dev runtime into a Maven repository of its own (`MV_COMPAT_REPO`, default `build/multi-version-compat-m2`).
The Gradle plugin's guard requires runtime == bridge == `takxReactive.version`, so B is built with that line's own
Gradle plugin at that version, and all three agree. A repository already holding that build is reused.

**Follow-up after 0.3.0 is published:** move B to the 0.3.0 runtime from Maven Central (`takxReactive.version` 0.3.0 from
Central, no compat build) and A stays on the checkout, so the suite keeps proving "the released line next to the one in
development". Until then A and B are both 0.3 pre-releases.

## Opening order

TAKX starts both plugins (`--app`), but each creates and docks its panel only once a file named after its plugin id
exists in `$TAKX_MV_GATE_DIR` (unset: at once). The e2e writes those files, so it decides which runtime copy uses
JavaFX first: A first, B first, or both at once. The gates also keep both docks clear of TAKX's startup layout load
(#333), which B's runtime has no guard for.

A docks right and B left, so that usually both show at once. TAKX doesn't always keep them apart: when both dock in
the same moment (`both`), it can put them in one dock station, one tab over the other, and the covered panel is
paused (seen in 1 of 3 local `both` sessions). So every check that needs a panel showing shows it first (`hook show`),
after the docks have settled (#353), and a host event is checked with its receiver shown (an event for a paused panel
is queued for its show, #186, which is another check's subject).

## Running it

Java 17+, Node 22, `xwd` (Debian/Ubuntu: `x11-apps`), the TAKX compile jars as for the Arsenal-shaped fixture, and a TAKX install (`$TAKX_HOME`, default
`/opt/TAKX`, only read: every session runs its own copy).

```sh
fixtures/multi-version/build.sh               # publishes this checkout into build/fixture-m2, builds B's line, both jars
fixtures/multi-version/e2e/run.sh             # builds (as above), then the four scenarios, one isolated session each
fixtures/multi-version/e2e/run.sh --no-build [--out DIR] [a-first|b-first|both|hidpi ...]
```

`run.sh` runs `scripts/takx-session.sh --isolated --checks none` with `e2e/mv-e2e.mjs` as the session's `--cmd`
(for `hidpi`, inside a `--hand-over` that starts the copy's TAKX with `-J-Dsun.java2d.uiScale=2`). It prints one line
per check and exits 0 only if every scenario passed and the owner's side is unchanged. CI runs it as the
`multi-version` suite of `scripts/takx-ci-e2e.sh` in the `takx-e2e` job.

## Checks

Every scenario (`a-first`, `b-first`, `both`, `hidpi`) runs these, in this order:

| Id | What |
|---|---|
| `plugins-started` | Both plugins' `start()` lines in takx.log, each naming its own runtime version and relocated runtime class; no panel before its gate |
| `open-order` | The scenario's order: for `a-first`/`b-first`, the first plugin's page loads while the second has no panel (in `hook panels` and takx.log), then the second's loads; for `both`/`hidpi`, both gates at once |
| `each-copy-its-own-version` | Each page's `_mv.info()`: its own plugin id, runtime and bridge on its own line, runtime class in its own relocated package; an echo through each bridge |
| `hook-lists-both` | `hook ping` answers from two hooks in one TAKX process, one per plugin, each reporting its runtime's version; `hook panels` lists both pages loaded |
| `docks-settled-each-shows` | #353: no panel `dockGuarded` (A; B's runtime has no guard, its "panel docked" line stands in) and nothing moved for 2 s; then each panel shows on `hook show`. Reports whether they ended up side by side or stacked in one dock station (below) |
| `console-attribution` | A `console.log` from each page (through the hook) and each page's own load line are in takx.log tagged `[console:<its plugin>/<its panel>]`; no `console:unknown` anywhere |
| `a-to-b-inbox` | With B shown, A publishes on `multi-version-b/inbox/mv` and B's page receives it with `from: multi-version-a`, `self: false`; B to A likewise; A on `multi-version-b/other` is refused (`namespace`) |
| `swatches-render-at-scale` | Each panel in turn, shown: its page's 40 CSS px swatch, found by its colour in an `xwd` dump of the session's display, is a solid 40x40 device px square (80x80 for `hidpi`); `devicePixelRatio` and the `resolution` media query agree; a hook screenshot of each panel is saved to the results |
| `glass-scale-set-once` | (`hidpi` only) takx.log has exactly one line naming `glass.gtk.uiScale`: the JavaFX host setting it to 2, once for the process |
| `restart-a-while-b-stays` | TAKX stops plugin A and starts it again through its app instance (`_mv.restartPlugin()`, 4 s down). The plugin instance and its class loader stay, so A's runtime copy is not unloaded or reloaded: what goes and comes back is everything a stop releases, A's only panel destroyed, then a new panel with its asset server, executors, console registration and host event subscription set up again in the same copy; B's bridge answers every call meanwhile, including while A is absent from `hook panels`; B's page is neither reloaded nor re-injected (whether A's new dock went over it is reported, not required) |
| `after-restart` | A's new panel's page (`start()` #2, same runtime copy) answers; A to B and B to A events again; `hook ping` still lists both; A's new console lines tagged as A's |
| `takx-log-no-error` | No ERROR line from the runtimes, the host or the plugins in takx.log |

Then, once per run, `owner-side-unchanged` (`run.sh`): the install's `plugins/` listing, the owner's TAKX (pid and start
time) and `/tmp/jcommoncommo` are identical before and after, no fixture jar is in the install, and no session reports an
isolation violation.
