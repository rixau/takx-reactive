# "Release build" is a stamp in the runtime jar; release is the default; dev features exist only in dev builds

**Decision:**
- **Definition.** A release build is a runtime jar built without `-PtakxReactiveDevBuild=true`. `runtime/build.gradle` stamps the mode into the compile-time constant `RuntimeBuildInfo.RELEASE` and into the jar manifest as `TAKX-Reactive-Build: release|dev`. `ReactiveRuntime.isReleaseBuild()` reports it, and the runtime logs it at start. **Release is the default**, so a jar is only a dev build if someone asked for one.
- **The only debug feature is the dev-server override** (the spike's `TAKX_SPIKE_URL`; Phase 4's `dev` command will use it): a plugin's panel loads a dev server instead of its bundle. In a dev build it is read from the system property `takx.reactive.devUrl.<plugin id>` or the environment variable `TAKX_REACTIVE_DEV_URL_<PLUGIN_ID>` (upper case, other characters as `_`). Even a dev build accepts only `http` on `127.0.0.1`, `localhost` or `[::1]` with a port. The navigation lock then locks the panel to the dev server's origin.
- **A release build ignores it**, logs a warning that it was set and ignored, and serves the bundle with its token.
- **The test-only data folder override (`takx.reactive.data.dir`) is removed.** Tests now set TAKX's own `projectdata.dir`, the same path the runtime uses in TAKX, so the runtime has no test-only setting left.
- CI tests the runtime twice: as a dev build (the override works) and as the release build it ships (the override is ignored); then it checks that the shipped jar's manifest says `release`.

**Context:** #7 ("dev features off in release builds ... define in the code what release build means"); rixau/atak-reactive#94 (release bundle check); spike `ReactWebPanel` source modes and `TAKX_SPIKE_URL`.

**Options considered:**
- **Per app plugin** (the plugin tells the runtime it's a dev build, as atak-reactive does with the plugin's `BuildConfig.DEBUG`). Rejected for now: the dev path would be in every released runtime, and any plugin could point its panel at an arbitrary URL with the bridge attached. The ticket asks for the runtime's own release build.
- Dev as the default, with release set by `publish.yml`. Rejected: forgetting the flag would ship the dev path.
- A runtime system property switching dev mode on. Rejected: anything that can set JVM options for TAKX could turn it on in the field.

**Consequences:**
- **Phase 4's `dev` command needs a dev build of the runtime installed in TAKX**, since the published runtime ignores the override. Options for Phase 4: publish a dev variant next to the release jar, or have the CLI build or download one. This is the main cost of this decision.
- Environment variable names can collide for ids that differ only in `.`/`-`/`_` (`a.b` and `a-b`). Dev only; the system property is exact.
- A dev-build panel has no session token or CSP from the runtime (the dev server serves the page), but keeps the navigation lock.
- **Amended by `77-dev-server-reconnect.md`:** a dev build with a dev URL also shows a waiting page (from the asset server, with its token and CSP) while the dev server doesn't answer, with a navigation-lock exception for exactly the move from that page to the dev URL. Dev builds only; the release jar is checked not to contain or serve it.

**Made by:** implementer agent, #7.
