# Locked TAKX sessions run on a private X display, not the owner's desktop

**Decision:**
- `scripts/takx-session.sh` starts its own X server after taking the lock and runs everything the session starts on it: every TAKX run, `--cmd`, and the `--hand-over` command (with any TAKX that command starts). `DISPLAY` and `XAUTHORITY` point at it. The session owns the server and stops it on every exit path.
- The backend is set by `TAKX_SESSION_DISPLAY`. The default is `auto`:
  1. **Xvfb** if it's on `PATH`. No window appears anywhere, and the server doesn't depend on the desktop.
  2. Otherwise **Xephyr** with `-no-host-grab -parent <window> -screen 1920x1080`. The parent is a window on the owner's display that is never mapped, kept open by `scripts/x-host-window.py` (python3 and libX11 through ctypes, nothing to install). Mutter never manages, shows or focuses it.
  3. Otherwise the owner's display, with a loud `NO PRIVATE DISPLAY ... sudo apt install xvfb` warning and `backend=real(NO-PRIVATE-DISPLAY)` on the summary line.

  `xvfb` and `xephyr` force a backend, and fall back the same way. `real` is the documented opt-out for debugging.
- The server runs on the first display number from `:100` up with neither a lock file nor a socket, never `:0` or another number the desktop uses (review round 1 on PR #130: Xvfb's `-displayfd` alone took `:0` while the desktop was down). It gets its own cookie, no TCP, `-noreset`, and its own process session, so a Ctrl-C reaches the script but not the server, and cleanup stops TAKX before the display.
- A watchdog in its own process session (so a SIGKILL of the script's whole process group doesn't reach it) stops the server and Xephyr's host-window keeper within about 2 s of the script dying. If the watchdog dies too, the next session reaps the leftovers recorded in the state directory. It signals a process only if its pid, start time and command line all match the record, so a reused pid is never signalled (review round 1 on PR #130). The watchdog starts before the first fork, and each child records itself before it execs, so a SIGKILL during the display's startup can't orphan the server either. Every signal the session sends to its server, keeper or watchdog re-checks the pid's start time and command line immediately before it (#134, after review round 2).
- **The owner's TAKX always runs on the owner's real display with the owner's environment.** That covers the restart after a session, `--hold` and a waiter giving up, and `launch_takx owner` resets `DISPLAY`/`XAUTHORITY` itself. `--hold` never starts a private display.
- Lost-display detection (#59) watches the session's display, which is now the private one. A private server that dies counts as a lost display, and the one retry starts a new private server.
- The owner's display is watched separately: its X socket, `_NET_SUPPORTING_WM_CHECK` and gnome-shell processes, every 5 s while the session waits. A change is logged as a warning, the journal's desktop-crash lines go to `<out>/owner-display.txt`, and the change is counted in `summary.json` (`display.ownerDesktopChanges`). It never fails the session.
- `summary.json` gains `display: {backend, sessionDisplays, ownerDisplay, ownerDesktopChanges}`, and the summary line gains `backend=<backend>`.

**Owner action:** install Xvfb on the TAKX machine with **`sudo apt install xvfb`**. It isn't installed now, and there's no passwordless sudo, so sessions use the Xephyr fallback until it is. That's also in `docs/building.md` ("Testing in TAKX", moved from `README.md` by #108) and `scripts/README.md` ("The private display").

**Context:** #126. The owner's GNOME Shell crashed twice on 2026-11-30 during locked sessions: at about 11:30 during the Phase 4 verifier, and at 14:22 during PR #124's review. The 14:22 crash is a mutter abort when a window was unmanaged while it had the focus (`meta_window_unmanage: assertion failed: (window->display->focus_window != window)`, signal 6). The same assertion appears in the 2026-11-28 crash noted in `59-lost-display-retry.md`. Sessions map and destroy TAKX windows on the owner's `$DISPLAY` many times an hour: the splash, the main window, dialogs and panels, across several runs, the selftest and other agents' sessions. That is the likely trigger, though it isn't proven. Each crash killed the owner's TAKX and ended their desktop session.

**Risk this fixes:** automated sessions destabilising the owner's desktop. With Xvfb, a session no longer maps any window on the desktop. With Xephyr, it creates one window that is never mapped, so the window manager has nothing to manage. The session's TAKX also no longer dies with the owner's desktop when Xvfb is used.

**What remains:**
- Each session still stops the owner's TAKX at the start and restarts it at the end. That's two window lifecycles on the desktop per session instead of dozens, and stopping a focused TAKX window is exactly the unmanage-while-focused case. It's unavoidable while the session must have the install to itself.
- **The Xephyr limit.** With Xephyr, the private server is a client of the owner's X server. A gnome-shell or window manager restart doesn't affect it. If the owner's X server itself goes away (as in #59's crash, where `gnome-session-failed` tore down the X session), Xephyr goes too. The retry waits `TAKX_DISPLAY_WAIT` (120 s) for the desktop, but after such a crash it only comes back when the owner logs in again, so in practice the session ends `DISPLAY-LOST` (exit 6). So on Xephyr, #126's "an owner desktop crash doesn't fail the session" holds for a shell or window manager restart but not for a lost X session.
  - Chosen (review round 1 on PR #130, the simpler and safe option): document this as the Xephyr limit rather than add a separate verdict. Exit 6 already means "environment, not the code under test" (`59-lost-display-retry.md`). The log says so and names the fix, and `summary.json` marks it with `display.ownerDisplayLost: true`.
  - **The fix is Xvfb (`sudo apt install xvfb`),** which has no such dependency. That's why it comes first.
- The #59 selftest scenarios still run a throw-away X server, but it now draws into a never-mapped window as well. They run with `TAKX_SESSION_DISPLAY=real`, since they kill the display TAKX is on.
- Outside the sessions, other JVMs still map windows on the desktop, for example Gradle test workers when `:runtime:test` runs locally without `xvfb-run`. That is outside #126.

**Options considered:**
- **Xvfb only, as the ticket says.** It isn't installed and can't be installed without the owner, so the loop would be blocked or keep using the desktop until then. Xephyr is installed and covers the gap.
- **Xephyr with its own top-level window** (`Xephyr :N -screen ... -no-host-grab`). Mutter would manage one window per session instead of every TAKX window, but it would still be mapped, take focus on map (GNOME's focus-stealing prevention doesn't apply to a window that has no user time), and be unmapped later, possibly while focused. It is minimised or off-screen at best. `-parent` with a never-mapped parent removes the window from mutter entirely. In testing, `_NET_ACTIVE_WINDOW` didn't change and no Xephyr window was viewable. Gotcha: `-parent` must come before `-screen`. After it, Xephyr adds a second, mapped screen.
- **A fixed display number** (`:99`). It would collide with another session's server, the selftest's (`:90+`) or a leftover. `-displayfd` lets the server choose.
- **Fail the session when no private display can be started.** That would block the loop on an owner action. Falling back with a loud warning keeps the loop running, and the warning shows in every session's log and summary line.
- **Stop the private server only in cleanup.** A SIGKILLed session would leave it running. The watchdog and the state file cover that.
- **Treat a change of the owner's desktop as a lost display.** The session's TAKX doesn't depend on it with Xvfb, and with Xephyr only through the X server, which the private display's own lost-display check already catches. So a desktop change is logged, not acted on.

**Consequences:**
- Sessions no longer start or stop TAKX windows on the owner's desktop, apart from the owner's own TAKX, which is stopped and restarted once per session as before.
- Screenshots taken by a session's plugins or `--cmd` show the private display, not the desktop. To watch a session on the desktop, use `TAKX_SESSION_DISPLAY=real`.
- WebView rendering works on Xephyr: the full Test page with `--runs 2` passed 167/167, the same as the baseline on the desktop. CI's runtime tests already use Xvfb (`6-ci-xvfb-runtime-tests.md`).
- Session start takes under a second longer, to start the server.
- New runtime dependencies on the TAKX machine are `xauth` and, for the Xephyr fallback, `python3`. Both are present on Ubuntu desktops. Without python3, Xephyr uses its own mapped window and the session logs a warning.

**Made by:** implementer agent, #126 (backend order and the Xephyr fallback set by the orchestrator, because Xvfb isn't installed on the machine).
