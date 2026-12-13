# 113: Defer the Windows smoke test past 0.1.0

**Decision:** 0.1.0 ships without the Windows smoke test (#113). It is verified on Linux only.

**Context:** #113, roadmap #1 Phase 5 and its exit criteria. The Windows-capable runtime (`102-one-runtime-jar-for-linux-and-windows.md`) and the smoke-test kit (`107-windows-cli-scope.md`, `scripts/windows-smoke.ps1`, `docs/windows-smoke-test.md`) are merged. CI proves that the jars build on Windows and that JavaFX loads outside TAKX. Nobody has run it in a real Windows TAKX.

**Options considered:**
- Run the smoke test before 0.1.0, as planned.
- Defer it (chosen).

**Consequences:**
- The README's statement that Windows is unverified stays. The one runtime jar still carries the Windows natives (about 35 MB of the 86 MB).
- #1's "Windows smoke test" box and the exit criterion "The Windows smoke test passes" stay open.
- #113 no longer gates the merge to `main` (#114) or the publish (#115).

**Made by:** owner, 2026-12-13.
