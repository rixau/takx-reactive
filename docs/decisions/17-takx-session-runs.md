# TAKX sessions can restart TAKX on the same throw-away ProjectData (`--runs N`)

**Decision:**
- `scripts/takx-session.sh --runs N` (1–5, default 1) starts TAKX N times inside one session, on the session's own throw-away ProjectData. Between runs it stops TAKX with SIGTERM (TAKX's normal exit, which saves the project, `Docking.xml` and preferences) and starts it again. Plugins and `--cmd` see `TAKX_REACTIVE_RUN`/`TAKX_REACTIVE_RUNS`; results go to `results/run<k>/`.
- The lock is held and the cap runs across all runs; `plugins/` is reset only before the first run and at cleanup, as before. Only session starts happen between runs; the owner's TAKX is only ever started by the baseline-guarded `launch_takx owner`, as before.
- Verdict rules are unchanged and applied per run: every `--expect` must arrive in every run (an unreached run's results count as missing), a failing check anywhere is exit 1. A TAKX that exited on its own before the stop between runs, or a stop between runs that needs SIGKILL, ends the session with exit 3, since TAKX may not have saved its state (review round 1 on PR #20).
- `--data DIR` (reusing a `--keep-data` folder in a later session), the ticket's alternative, is not added.

**Context:** #17, found in #8 (PR #18): a panel coming back pinned with a saved docking layout, and `localStorage` across a TAKX restart (docs/decisions/6-asset-server-per-plugin.md) couldn't be checked in TAKX because every session started on a fresh ProjectData (docs/decisions/4-takx-session-throwaway-projectdata.md). This narrows decision 4: a ProjectData is still per session and thrown away, but within a session it now outlives one TAKX run.

**Options considered:**
- `--data DIR` to start a later session on a kept folder: two sessions instead of one, and a path argument that could point at the owner's ProjectData or a folder from another session, which would need its own guards. Not needed for the acceptance checks.
- Restarting TAKX from `--cmd`: the test command would have to start TAKX itself, outside `launch_takx` and its guards.

**Consequences:**
- Restart checks run in TAKX: the example plugin (`--runs 2`) checks in run 2 that the saved `Docking.xml` lists its panel as pinned, that the panel comes back pinned and showing, and that a session-specific `localStorage` value written in run 1 is still there (same origin, so the saved port was reused). Run 1 waits until WebKit has the value on disk before reporting, because WebKit flushes on a ~1 s timer and not at exit.
- Plugins written for one run see run 1 in every run unless they read `TAKX_REACTIVE_RUN`; a plugin that runs its one-run checks again in run 2 may fail checks that assume a fresh ProjectData (the probe's `map-starts-clean`).
- A two-run session takes about twice as long (~45–55 s here).

**Made by:** implementer agent, #17.
