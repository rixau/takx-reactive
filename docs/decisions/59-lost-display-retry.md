# TAKX sessions report a lost display on its own (exit 6) and retry once

**Decision:**
- `scripts/takx-session.sh` fingerprints `$DISPLAY` before every TAKX start: whether a client can connect (`xdpyinfo`, else `xset q`), the X socket's inode and nanosecond ctime, the process listening on it, the root window's `_NET_SUPPORTING_WM_CHECK` window, and the user's gnome-shell/Xwayland/mutter/kwin processes on that display.
- A run that fails before its results (no JVM, TAKX exits, no ready line, TAKX exits between runs) is a **lost display** only if, within 5 s of the failure, the display stops accepting connections, its socket or server process changes, or its window manager or shell processes change since the run started. Otherwise it's TAKX's own failure, with the same exit code as before (3, or 2 for missing results). A cap hit is never reclassified. While TAKX runs, the X server (not the window manager) is checked every 2 s, so a dead server ends the wait at once.
- A lost display waits (bounded: `TAKX_DISPLAY_WAIT`, 120 s, and the cap) for the display to come back, then retries the whole session once from run 1, on a fresh throw-away ProjectData, inside the same lock and cap. Attempt 1's files are kept in `<out>/attempt1/`.
- If the display is lost again, doesn't come back, or the cap leaves less than 60 s, the session ends with a new exit code, **6 (`DISPLAY-LOST`)**. `summary.json` gains `displayLost`, `attempts` and `displayEvidence`, and each loss's evidence goes in `display-lost-<n>.txt`.
- A failing check reported before the loss stops the retry and still wins (exit 1). A `--cmd` exit code from a lost attempt doesn't count, since the command runs again.
- `launch_takx` refuses to start any TAKX, the owner's included, on a display that refuses connections. A session that finds the display gone when it gets the lock waits the same way before touching TAKX.
- An X server that doesn't answer at all (every probe times out) for 15 s in a row after a failed run is a lost display too: frozen or hung (`TAKX_DISPLAY_FROZEN`, review round 2 on PR #66). A 7 s stall stays a stall. A cap hit stays exit 2, and `summary.json`'s `displayAtCap` says whether the display was `ok`, `unresponsive` or `gone` then.
- A connection probe alone never ends a run (review round 1 on PR #66). A probe that times out (`slow`, a stalled server) never counts as gone. One that fails counts only on two probes in a row after TAKX has already exited. While TAKX runs, only a vanished or replaced X socket ends the wait early, and `--cmd` is killed only once TAKX has also exited.
- When the owner's TAKX is due a restart after a session and the display isn't answering, cleanup waits up to `TAKX_OWNER_DISPLAY_WAIT` (60 s, outside the cap, lock held), then restarts it through the baseline-guarded `launch_takx owner`. Otherwise `owner-pending` stays and `summary.json` says `ownerRestart: "pending"` (review round 1 on PR #66).

**Context:** #59, from PR #58's review round 3. A session's TAKX died at startup with empty logs and was reported as exit 3. A retry with byte-identical jars passed.

The journal shows where the crash came from:
- gnome-shell aborted in mutter at 13:30:57 UTC (`libmutter:ERROR:../src/core/window.c:5532:meta_window_get_workspaces: code should not be reached`). The top of the JS stack was in the `tiling-assistant@ubuntu.com` extension (`moveHandler.js` → `tilingWindowManager.js:157`), after 2 s of `MetaWindowActorX11 ... already disposed` warnings.
- That was 6 s **before** the session took the lock (13:31:03) and 7 s before it stopped the owner's TAKX (13:31:04). The `org.gnome.Shell@x11.service: Main process exited, code=dumped` line at 13:31:05 marks the end of the core dump, not the crash.
- systemd restarted gnome-shell at 13:31:05 and `gnome-session-failed.target` tore the X11 session down at 13:31:08. TAKX exited at 13:31:12, and a new Xorg started at 13:31:19.
- The journal goes back to 2026-08-31 and holds only one other gnome-shell crash: 2026-11-28 18:39:57 UTC, a different mutter assertion (`meta_window_unmanage: ... focus_window != window`). The nearest session ended 5½ minutes earlier (owner's TAKX restarted at 18:34:23).

Neither crash coincides with a TAKX stop or start, so the journal gives no sign that stopping TAKX triggers them. They are mutter aborts, and the one on 11-29 came from a window move in the tiling extension. Still, both crashes in three months fall in the two days of heavy TAKX session churn (many TAKX windows mapped and destroyed), so that churn may make mutter's window-lifecycle bugs more likely. That is not shown. Desktop configuration was not changed.

**Options considered:**
- Compare only the Xorg/gnome-shell PIDs, as the review suggested. That misses an X server owned by another user (no PID visible) and doesn't fit Xvfb or Xephyr. The socket identity and `_NET_SUPPORTING_WM_CHECK` work on any X server. PIDs are still part of the fingerprint where visible.
- Socket inode alone. tmpfs gave a restarted Xvfb the same inode number in testing, so the ctime is included.
- Retry only the failed run of a `--runs` session. A TAKX that died with its display may have left the ProjectData half-saved, so the retry starts over from run 1 on a fresh one.
- Retry even when attempt 1 already reported a failing check. That could hide a real failure behind a passing retry, so it isn't done.
- Treat any window manager restart as fatal while TAKX runs. X11 clients survive a gnome-shell restart, so a restart only counts if TAKX then fails.
- End the wait on one failed probe (the first version). A 7 s X stall then failed a healthy run as exit 3 and killed its `--cmd` (review round 1 on PR #66). The probe is now evidence, not a trigger.
- Leave the owner's restart to the next session after a lost display. The owner's TAKX could then stay down indefinitely if no session follows. A bounded wait in cleanup costs at most 60 s with the lock held.

**Consequences:**
- A desktop crash shows up as `DISPLAY-LOST` (exit 6), or as a pass after one retry with `displayLost: 1` in `summary.json`, instead of `TAKX-START-FAILED`. Agents should treat exit 6 as an environment problem, not a code problem.
- Every genuine TAKX start failure takes up to 5 s longer, because the display is watched before the failure is called TAKX's own.
- If a desktop crash coincides with a real TAKX bug, one extra attempt runs. The bug then fails again in attempt 2 and is reported as before.
- A session can now take up to `TAKX_DISPLAY_WAIT` plus a second attempt, all within the cap, and its cleanup can add up to `TAKX_OWNER_DISPLAY_WAIT` (60 s) when the display is down and the owner's TAKX is due a restart.
- The selftest simulates a lost display on a throw-away Xvfb or Xephyr server that it kills, never the desktop. Those sessions use `--restore never`, so the owner's TAKX is never started on the throw-away display.

**Made by:** implementer agent, #59.
