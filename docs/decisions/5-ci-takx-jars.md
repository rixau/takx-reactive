# CI compiles against platform-5.8.0.jar only, for now; bridge code will need two TAKX kernel jars

**Decision:** #5's placeholders compile against `platform-5.8.0.jar` plus Maven Central only, which is all CI has. The spike's code does not: it also needs two jars from `/opt/TAKX/modules/gov/tak/kernel/main/`. Uploading them to release `takx-5.8.0` in `rixau/atak-ci-resources` is an owner step; when they are there, `scripts/download-takx-jar.sh` and the root `build.gradle` add them (same lookup order: env var, `takx/`, the `/opt/TAKX` path).

| Jar | sha256 | Needed for |
|---|---|---|
| `takkernel-engine-9.11.5.jar` (8.7 MB) | `694a3eced63c837db3ee8da70f55932cc0710f9efb30bfd300b10bda80c781f4` | `gov.tak.api.engine.map.coords.IGeoPoint`, a supertype of `RaptorLocation`/`ILocation` (`getLatitude()`, `getLongitude()`) |
| `takkernel-shared-9.11.5.jar` (0.9 MB) | `6d26bdeefcb2109f7d3b7e8178d446b637a9d3c7343db4038ff4deb10d0e2387` | `gov.takx.api.persist.IPersistable`, a supertype of `IMapObject` (`getName()`) |

Neither is on Maven Central (`gov/tak` returns 404 there).

**Context:** #5, "Risk to check early". Checked by compiling the spike's sources (`takx-spike/plugin/src/main/java`) with `javac --release 17 -proc:none` against platform-5.8.0.jar, the three Maven Central jars and OpenJFX 21.0.5: 7 errors, all from the two missing supertypes. Adding exactly these two jars compiles it cleanly. `ComponentDescriptorBuilder`, `IUISpaceManager`, `@AppPlugin`/`AAppPlugin`, `@InvokeOnEDT` and the CDI event types resolve from the platform jar alone.

**Options considered:** compiling against every jar in `/opt/TAKX/modules` as the spike did (CI would need all of them); reflection to avoid the kernel types (fragile, and the map-object and location APIs are core to Phase 3).

**Consequences:** Phase 1 code that only docks panels (#6, #9–#11) compiles in CI today. The first code that calls `IMapObject` or location methods (the spike's `TakxApi`, Phase 3 markers and location) fails to compile in CI until the owner uploads the two jars.

**Made by:** implementer agent, #5 (finding). The upload is the owner's.
