# TAKX sessions run on a fresh, throw-away ProjectData

**Decision:** every `scripts/takx-session.sh` session starts TAKX with `-J-Dprojectdata.dir=<session out>/takx-data`, a ProjectData directory created for that session and deleted at the end. TAKX creates a new project in it on startup. The owner's ProjectData (`/usr/local/TAKX/ProjectData`, its project and its preference files) is never used by a session; `--hold` and the post-session restart use it as normal.

**Context:** #4 ("Map state doesn't leak between sessions", "Likely major decisions"). The launcher's `-J` arguments are appended after `TAKX.vmoptions`, so this `projectdata.dir` wins over the installed one (checked: TAKX logs `ProjectData directory: <session dir>` and `Creating new project`, and nothing under `/usr/local/TAKX` changes while the session's TAKX runs). The session also seeds `LocalProgramProperties.xml` and the app auto-start entries in `ProgramProperties.xml` there.

**Options considered:**
- Snapshot and restore the owner's project directory (~24 MB) around each session: tests would run in the owner's project and preferences, and a crash mid-session leaves the owner's project dirty until the next session.
- A dedicated test project inside the owner's ProjectData: still shares program preferences and needs switching projects through TAKX's UI or `RecentProjects`.
- Tests that clean up after themselves: a failing or killed test leaks, which is the case that matters.

**Consequences:**
- Map state can't leak between sessions; the probe's `map-starts-clean` check verifies it (and fails when a ProjectData is reused).
- Sessions start from TAKX defaults (window size, docking layout, no owner settings). Anything a test needs must be set up by the test or the session.
- Session startup includes creating a project (~20 s to ready); the throw-away data is a few MB per session and is deleted unless `--keep-data`.
- The owner's preference files never need editing; they are still backed up and checked as a guard.

**Made by:** implementer (#4).
