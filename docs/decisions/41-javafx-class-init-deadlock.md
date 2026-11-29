# The runtime initialises JavaFX's Node/NodeHelper itself; stuck TAKX sessions report themselves

**Decision:**
- **Root cause (from a thread dump of a reproduced hang):** a JavaFX class initialisation deadlock between TAKX's EDT and the JavaFX thread, on the first panel of the JVM.
  - EDT: `ExamplePlugin.showPanel` → `ReactiveDocking.dock` → `IUISpaceManager.showComponent` → docking-frames shows the flap window → `JFXPanel.addNotify` → `SwingNodeHelper.runOnFxThread` → `NodeHelper.<clinit>` → `Utils.forceInit(Node.class)`: *waiting on the class initialization monitor for `javafx.scene.Node`*.
  - JavaFX thread: `ReactivePanel.createWebView` (queued by the panel's constructor a few ms earlier) → `new WebView()` → `Node.<clinit>` → `NodeHelper.setNodeAccessor`: *waiting on the class initialization monitor for `com.sun.javafx.scene.NodeHelper`*.
  - Each thread holds one class's initialisation and needs the other's. The JVM's deadlock detection doesn't see class-init waits, so nothing reports it; the EDT is stuck for good, TAKX's UI freezes, and every later EDT user (including `IImmutableAppInstance.stop()`, and TAKX's own shutdown) waits forever. It only happens when both threads reach those initialisers within the same ~millisecond, i.e. only for the first panel of a TAKX process (later panels find both classes initialised). Rate seen: 1 in 12 back-to-back `--checks phase1` sessions here, 1 in 9 in the Phase 2 verification.
  - It's not our threading rule being broken (our EDT code never waits on the JavaFX thread): the wait is inside the JVM's class initialisation, triggered by JavaFX's own `JFXPanel.addNotify` on the EDT. OpenJFX's `Node`/`NodeHelper` accessor pattern makes `NodeHelper` force-initialise `Node`, and `Node` initialise `NodeHelper`, so initialising them from two threads at once can deadlock (plain OpenJFX 21.0.5 outside TAKX hung the same way twice in a two-thread harness, see the draft report below).
- **Fix, in the runtime:** every `ReactivePanel` constructor (EDT) calls `ReactiveRuntime.initializeSceneGraphClasses()` right after creating its `JFXPanel` and before it queues `createWebView` to the JavaFX thread or can be docked. That initialises `javafx.scene.Node` (and through it `com.sun.javafx.scene.NodeHelper`) on the EDT, once per JVM, so neither thread can later enter the cycle through the other class. Entering through `Node` is safe even if the JavaFX thread enters `Node` at the same moment: the cycle needs one thread to come in through `NodeHelper`.
  - **Why after the `JFXPanel`, not before (review round 1):** `Node.<clinit>` calls `PerformanceTracker.logEvent`, which calls `Toolkit.getToolkit()`. Before the toolkit exists, that creates `QuantumToolkit` on the calling thread and waits for the `QuantumRenderer-0` thread to set up Prism (~150 ms). The first version did the pre-init before the first `JFXPanel`, so the EDT did that and waited on the render thread (not the JavaFX Application Thread, so not strictly against `0000-write-contract-sync.md`, but blocking, and contrary to what this file then claimed). `JFXPanel` starts the toolkit on a helper thread and keeps the EDT pumping, so once it exists `Node`/`NodeHelper` initialisation only sets static fields and reads the existing toolkit: no thread is started or waited for. The runtime logs the EDT time (`scene graph classes initialised on AWT-EventQueue-0 in <n> us`).
  - Covered by `SceneGraphInitTest`: a fresh JVM starts the toolkit with a plain `JFXPanel`, stalls the JavaFX thread (so only the EDT can initialise anything), checks both classes are still uninitialised, builds a `ReactivePanel` in the same EDT task, and checks both are initialised before the panel could be docked. It fails with the call removed.
- **Diagnostics, in `scripts/takx-session.sh`:** a thread dump (`jcmd Thread.print -l`, else `jstack -l`, else SIGQUIT into `launcher.out`; TAKX's bundled JRE has no JDK tools, so they come from `TAKX_JDK_HOME` or `PATH`) plus the `takx.log` tail, before stopping a TAKX whose results are missing at the cap, that isn't ready within `START_TIMEOUT`, or when a plugin logs `[takx-session:thread-dump]`. The script also evaluates `<id>.json.partial` when `<id>.json` is missing, reports a SIGTERM it didn't send (`externalStop`), and warns about a TAKX started outside the session. `TAKX_SESSION_DEADLINE` is now passed to TAKX too.
- **`log_slice` follows TAKX's real rotation order** (found in review round 1's re-run): TAKX's log4j numbers rotated files oldest-first (`.1` oldest, `.3` newest), but the script read them as `.3 .2 .1`, so a session spanning a rotation collected hours of older log and answered old `[takx-session:thread-dump]` markers with spurious dumps. Files are now taken oldest-first by modification time.
- **The example's checks always end in a results file:** a watchdog writes the results (with a failing `checks-ran` that names the stuck step and where the EDT, the JavaFX thread and the check thread are) if a step outlasts 300 s or the cap is 45 s away; a panel that never docks fails `runtime-initialised-once` with that diagnosis and a dump and skips the panel-dependent checks; `IImmutableAppInstance.stop()/start()` get 20 s each; `<id>.json.partial` is rewritten after every check.
- **The external SIGTERM in the failed session came from the owner, not from the loop.** No agent ran a `kill` between 22:52 and 22:55 UTC (all agent transcripts checked; the verifier's sessions ran one after another in one command), and no other session held the lock. The system journal shows a terminal opened by keyboard shortcut at 22:54:50, TAKX's `SIGTERM handler` at 22:55:12, and TAKX launched from the GNOME menu at 22:55:27 (pid 559181, which the verifier's retry session then stopped at 22:55:48 with its "TAKX this session did not start" warning). That is someone stopping the frozen TAKX by hand and starting it again. **No lock guard is added:** agents can only reach TAKX through the lock, and a session never stops TAKX while another holds the lock; nothing in the script can stop a person or another program from signalling a process. Instead the session now says so (`externalStop: true`, a warning pointing to `--hold`), and warns when a TAKX it didn't start appears during the session.

**Context:** #41, found by the Phase 2 verifier on `release/0.1.0` @ `af60a6b` (evidence `~/dev/phase2-verify-evidence/sess-all/`). Reproduced on this branch's base with back-to-back `--checks phase1` sessions (the third of twelve hung); the dump is in `~/dev/phase2-verify-evidence/repro-p1-3-hang/`. The owner also reported TAKX "sometimes hangs on startup" outside the loop: this deadlock freezes TAKX right at startup whenever a takx-reactive panel is docked at startup (an auto-started example, or the spike plugin), so that may be the same bug. No hang of a baseline TAKX (no takx-reactive plugins) was seen in the ~45 sessions run for this ticket (every TAKX reached "Loaded core services"); if one happens in a session, the new not-ready dump will capture it.

**Options considered:**
- *Dock later (e.g. only after `createWebView` has run on the FX thread):* would need the EDT to learn about FX progress (a callback), delays every panel, and leaves the race to any other code that initialises `Node` from the EDT. Rejected.
- *Create the first WebView synchronously from the EDT:* the EDT would wait on the JavaFX thread, which our threading rule forbids (`0000-write-contract-sync.md`).
- *Initialise the classes on the JavaFX thread instead:* the EDT would still race it unless it waited, same problem.
- *Pre-initialise before the first `JFXPanel` (first version of this PR):* makes the EDT create the toolkit and wait ~150 ms for the render thread. Replaced (review round 1).
- *Initialise only `com.sun.javafx.embed.swing.SwingNodeHelper`:* equivalent (it initialises `NodeHelper`, which initialises `Node`), but names an internal Swing-interop class; `Node` and `NodeHelper` are the classes in the cycle.
- *A lock-script guard against external signals:* not possible for a person or another program; detection and a clear message instead.
- *Only a script-side cap dump (no plugin watchdog):* a hang would still cost the whole 10-minute cap and show as `NO-RESULTS`; the ticket asks for `FAIL` with a reason.

**Consequences:**
- The first panel no longer depends on thread timing for these two classes. Other JavaFX `X`/`XHelper` accessor pairs (`Scene`, `Window`, `Parent`, ...) are only ever initialised on the JavaFX thread by our code and by `JFXPanel`, so they can't race the same way today; if a future change makes the EDT touch them first, the same fix applies (add them to `ReactiveRuntime.SCENE_GRAPH_CLASSES`).
- A stuck session leaves a thread dump that shows class-init waits, and ends in `FAIL` with the stuck step named instead of `NO-RESULTS` at the cap. A step that legitimately takes more than 300 s (today's slowest, `test-page-stub-bridge`, takes ~190 s) would be cut off by the watchdog; `TAKX_REACTIVE_STEP_LIMIT_MS` raises the limit.
- If TAKX itself is wedged (as in #41), the stop between runs still needs SIGKILL and the session ends after run 1 (exit 1 when a check failed, as before).
- Results-channel addition (backwards compatible): `<id>.json.partial`, the `[takx-session:thread-dump]` log marker and `TAKX_SESSION_DEADLINE` for plugins (scripts/README.md).

**Draft upstream report (OpenJFX; not posted, the owner decides).** Search JBS for an existing report first ("NodeHelper deadlock", "JFXPanel addNotify deadlock"); none was checked from here.

> **Title:** Class initialization deadlock between `javafx.scene.Node` and `com.sun.javafx.scene.NodeHelper` when `JFXPanel.addNotify` runs on the EDT while the FX thread creates the first Node
>
> **Version:** OpenJFX 21.0.5 (linux), JDK 17.0.17, embedded in a Swing application with `JFXPanel`.
>
> **Description:** `NodeHelper.<clinit>` calls `Utils.forceInit(Node.class)`, and `Node.<clinit>` calls `NodeHelper.setNodeAccessor(...)`, which needs `NodeHelper` initialized. If one thread starts initializing `Node` while another starts initializing `NodeHelper`, each waits for the other's class initialization lock forever. A Swing application reaches this on its first `JFXPanel`: `JFXPanel.addNotify()` (EDT) calls `SwingNodeHelper.runOnFxThread(...)`; `SwingNodeHelper extends NodeHelper`, so the EDT initializes `NodeHelper`, while a task the application queued with `Platform.runLater` creates the first `Node` (e.g. `new WebView()`) on the FX thread. The EDT then hangs for good; thread dumps show:
>
> ```
> "AWT-EventQueue-0" RUNNABLE
>   at java.lang.Class.forName0(Native Method)
>   - waiting on the Class initialization monitor for javafx.scene.Node
>   at com.sun.javafx.util.Utils.forceInit(Utils.java:866)
>   at com.sun.javafx.scene.NodeHelper.<clinit>(NodeHelper.java:59)
>   at javafx.embed.swing.JFXPanel.addNotify(JFXPanel.java:941)
> "JavaFX Application Thread" RUNNABLE
>   at javafx.scene.Node.<clinit>(Node.java:421)
>   - waiting on the Class initialization monitor for com.sun.javafx.scene.NodeHelper
> ```
>
> **Steps to reproduce:** on the EDT, create a `JFXPanel` (starting the toolkit), `Platform.runLater(() -> new javafx.scene.Group())`, then add the `JFXPanel` to a showing `JFrame`. The window is narrow (the FX thread must be between the start of `Node.<clinit>` and its `setNodeAccessor` call when the EDT enters `NodeHelper.<clinit>`); in a test harness that starts both together with a jitter of up to 20 ms it hung 2 times in 230 fresh JVMs, and in a real application (docking a panel at startup) about 1 in 10 starts.
>
> **Expected:** no deadlock; `JFXPanel` usable from the EDT while the FX thread builds a scene.
>
> **Workaround:** initialize `javafx.scene.Node` (which also initializes `NodeHelper`) on one thread before the first `JFXPanel` is added to a showing hierarchy and before any Node is created on the FX thread, e.g. `Class.forName("javafx.scene.Node", true, Platform.class.getClassLoader())`.
>
> **Possible fix:** have `JFXPanel` avoid initializing `NodeHelper` on the EDT (e.g. a separate, Node-free helper for `runOnFxThread`), or make the `Node`/`NodeHelper` accessor initialization one-directional.

**Made by:** implementer agent, #41.
