# CI compiles against three TAKX jars: the platform jar and two kernel jars

**Decision:** the Java builds compile against `platform-5.8.0.jar` and two jars from TAKX's kernel module, all compile-only. All three are on release `takx-5.8.0` in private `rixau/atak-ci-resources`. `scripts/download-takx-jar.sh` fetches whichever are missing or fail their sha256, and the root `build.gradle` looks each one up by its env var, then `takx/`, then its `/opt/TAKX` path.

| Jar | sha256 | TAKX install path | Why |
|---|---|---|---|
| `platform-5.8.0.jar` | `24454baa99018ef08cc63b1129f0365025bf47231185a205acacb8b71ea0b242` | `/opt/TAKX/load/` | The `gov.takx.api.*` plugin API |
| `takkernel-engine-9.11.5.jar` (8.7 MB) | `694a3eced63c837db3ee8da70f55932cc0710f9efb30bfd300b10bda80c781f4` | `/opt/TAKX/modules/gov/tak/kernel/main/` | `gov.tak.api.engine.map.coords.IGeoPoint`, a supertype of `RaptorLocation`/`ILocation` (`getLatitude()`, `getLongitude()`) |
| `takkernel-shared-9.11.5.jar` (0.9 MB) | `6d26bdeefcb2109f7d3b7e8178d446b637a9d3c7343db4038ff4deb10d0e2387` | `/opt/TAKX/modules/gov/tak/kernel/main/` | `gov.takx.api.persist.IPersistable`, a supertype of `IMapObject` (`getName()`) |

None of them is on Maven Central (`gov/tak` returns 404 there).

**Context:** #5, "Risk to check early". Compiling the spike's sources (`takx-spike/plugin/src/main/java`) with `javac --release 17 -proc:none` against the platform jar, the three Maven Central jars and OpenJFX 21.0.5 gave 7 errors, all from the two missing supertypes. Adding exactly these two jars compiles it cleanly. The owner uploaded them to `takx-5.8.0` during review of PR #12. `lib/`'s placeholder calls `IMapObject.getName()` and `ILocation.getLatitude()`, so CI fails if either kernel jar drops off the classpath.

**Options considered:**
- Platform jar only. Rejected: map-object and location calls, which Phase 3 depends on, don't compile.
- Every jar in `/opt/TAKX/modules`, as the spike did. Rejected: CI would need all of them, and only two are needed.
- Reflection to avoid the kernel types. Rejected as fragile.

**Consequences:** a TAKX version change means uploading three jars, not one. If a later API needs another kernel jar, add it to both lists (`build.gradle` `takxJars`, the script's `JARS`) and to the release. The guard against bundling TAKX jars covers `platform-*` and `takkernel-*`.

**Made by:** implementer agent, #5 (finding and wiring); owner (upload).
