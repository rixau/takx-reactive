# Sessions restart the owner's TAKX afterwards

**Decision:** after cleanup, `scripts/takx-session.sh` restarts TAKX on the baseline plugins and the owner's ProjectData if a TAKX it didn't start was running when the session began (`--restore auto`, the default; `always` and `never` are available). If other sessions are already waiting for the lock, the restart is left to the last of them. The duty is kept on disk: `/tmp/takx-reactive.state/owner-pending` is created before a session stops a TAKX it didn't start and removed only after the owner's TAKX is running again; every later session and `--hold` honours it, and a waiter that times out or is interrupted restarts it itself if the lock is free. So a SIGKILLed session or a dead waiter delays the restart to the next session instead of losing it (review round 1 on PR #13).

**Context:** #4 ("always puts TAKX back"), runbook #2 ("TAKX lock"): the owner uses this TAKX, and the loop runs sessions unattended. Seen while testing: back-to-back sessions restarted TAKX only for the next session to stop it seconds later. (Those stops also ended in SIGKILL, because the restarted JVM inherited SIGTERM as ignored from the cleanup trap; TAKX is now always started with default signal handling.)

**Options considered:** leave TAKX stopped after a session (the owner finds it gone); always restart (wasteful and risky between queued sessions).

**Consequences:** the owner's TAKX is back after a session or a queue of sessions, at the cost of a restart per queue. Each automated session still stops it, with a warning, and the owner's in-progress work in TAKX is lost to that stop as before.

**Made by:** implementer (#4).
