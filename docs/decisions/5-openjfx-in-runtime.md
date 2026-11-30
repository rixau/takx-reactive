# The runtime jar bundles six OpenJFX 21.0.5 Linux modules under lib/

**Decision:** `runtime/` bundles `javafx-{base,graphics,controls,media,web,swing}-21.0.5-linux.jar` from Maven Central under `lib/` in its plugin jar, the layout the spike used and TAKX loads. Resolved non-transitively with an explicit `linux` classifier (OpenJFX's POMs pick the platform jar with Maven profiles that Gradle ignores). `lib/` and `example/` do not bundle JavaFX.

**Context:** #5 (the runtime skeleton), ahead of #6, which fills the runtime in. Roadmap #1: JavaFX loads once per JVM, so it lives in one shared runtime plugin.

**Options considered:**
- Dropping `javafx-media` (1.5 MB). Untested whether `javafx-web` runs without it, so it stays until someone tests it in TAKX.
- Leaving packaging to #6. Packaging now lets CI check the jar layout from the first PR.

**Consequences:** the runtime jar is about 51 MB. It is Linux-only: the Windows smoke test (Phase 5) needs `win` classifier jars, either a second runtime jar per OS or both sets in one jar. **Amended by `102-one-runtime-jar-for-linux-and-windows.md`:** one jar for both, `lib/` adding Windows overlays of `graphics`, `media` and `web` next to the unchanged `linux` jars (about 86 MB).

**Made by:** implementer agent, #5.
