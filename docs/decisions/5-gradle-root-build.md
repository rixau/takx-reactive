# One root Gradle build for the Java projects

**Decision:** `lib/`, `runtime/` and `example/` are subprojects of one Gradle build at the repo root (wrapper 8.14.3, the version atak-reactive uses). Shared settings live in the root `build.gradle`: `--release 17`, `-proc:none`, Maven Central, and compile-only dependencies on the TAKX platform jar plus `jakarta.inject-api` 2.0.1, `jakarta.enterprise.cdi-api` 4.0.1 and `slf4j-api` 2.0.17 (the versions TAKX 5.8.0 ships in `/opt/TAKX/modules`). The platform jar is found lazily in this order: `$TAKX_PLATFORM_JAR`, `takx/platform-5.8.0.jar`, `/opt/TAKX/load/platform-5.8.0.jar`. Every jar task fails if a TAKX jar ends up inside it. `example`'s jar task runs `npm ci` (when `node_modules` is missing) and `npm run build` in `example/web`, and fails if `web/index.html` or the plugin class is missing. The example's version reaches `@PluginSpecification(version = …)` through a class generated from `example/version.txt`.

**Context:** #5.

**Options considered:**
- Plain shell scripts with `javac` and `jar`, like the spike's `build.sh`. Simple, but no dependency resolution for OpenJFX and the Maven Central jars, and Phase 5 publishes to Maven Central, where Gradle's publishing plugins help.
- Separate Gradle builds per directory, like atak-reactive's `lib/` and `example/` (each with its own wrapper). Not needed here: there is no Android Gradle plugin, and one build lets `example` depend on `lib` and `runtime` from source.
- Maven. No advantage over Gradle, and the sister project uses Gradle.

**Consequences:** one `./gradlew build` builds every jar. A Gradle build at the root sits next to the npm packages, which stay plain npm projects. Later TAKX jars (see `5-ci-takx-jars.md`) are one more lookup in the root `build.gradle`.

**Made by:** implementer agent, #5.
