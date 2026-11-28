# Runtime tests run real JavaFX in CI under xvfb

**Decision:** `runtime/` has JUnit tests that start the real JavaFX toolkit and load pages in a real WebView from the asset server (bridge injection, `takxready`, `emit`, console routing, FX survival, and the EDT→FX threading test). The `runtime-compile` CI job runs `./gradlew :runtime:build` under `xvfb-run`, so the tests are part of the build.

**Context:** #6 asks for the test that `docs/decisions/0000-write-contract-sync.md` calls for ("a test that fails on an EDT→FX wait"). A meaningful version needs a running FX thread to stall.

**Options considered:**
- A fake FX executor with no toolkit. Rejected: it can't see a wait hidden inside JavaFX or Swing interop code, only in our own seams.
- Monocle headless glass (`org.testfx:openjfx-monocle`). An extra test dependency and a different glass than TAKX uses; `JFXPanel` under Monocle is less proven.
- Tests only in TAKX through `scripts/takx-session.sh`. Too slow for every PR, and needs the lock.

**Consequences:** the runtime job needs an X server (xvfb on GitHub's Ubuntu runners; any `$DISPLAY` locally). The test stalls the FX thread and requires panel creation, `emit` and `dispose` on the EDT to finish within 5 s; a companion test checks the harness itself catches an EDT that waits on FX. A mutation (making the constructor wait for the WebView) makes it fail.

**Made by:** implementer agent, #6.
