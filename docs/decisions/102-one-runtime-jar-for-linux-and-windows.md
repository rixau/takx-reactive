# One runtime jar for Linux and Windows: the six `linux` OpenJFX jars plus a Windows overlay

**Decision:**
- **One runtime jar per build mode, for both OSes.** `takx-runtime` and `takx-runtime-dev` stay the only runtime artifacts, with the same names, coordinates and install name (`plugin.takx-reactive-runtime-<v>.jar`). There is no `-win` artifact and no OS classifier.
- **What `lib/` holds** (both jars):
  - the six `javafx-{base,graphics,controls,media,web,swing}-21.0.5-linux.jar`, byte-identical to Maven Central, as before (`5-openjfx-in-runtime.md`);
  - three **Windows overlays**, `javafx-{graphics,media,web}-21.0.5-win-overlay.jar`. Each holds exactly the entries of the Maven Central `win` jar that the `linux` jar doesn't have: `com.sun.glass.ui.win`, `com.sun.prism.d3d` and the D3D effect classes, their shaders and resources, and the DLLs (`glass.dll`, `prism_d3d.dll`, the MSVC runtime, `jfxmedia.dll`, `jfxwebkit.dll`, ...). `base`, `controls` and `swing` have no Windows-only entries.
- **Who picks the platform: JavaFX itself**, not runtime code. TAKX puts every `lib/*.jar` into the plugin's one JBoss module (`PluginDeployment.processNestedResources`), so the runtime can't choose jars at load. It doesn't need to: glass and prism choose their classes by `os.name` (`GtkApplication`/ES2 on Linux, `WinApplication`/D3D on Windows), and `NativeLibLoader` extracts `System.mapLibraryName(name)` from the module's resources (`libglass.so` or `glass.dll`) to `~/.openjfx/cache`. Linux never asks for a Windows class or DLL, and the other way round.
- **Why that is safe, checked at build time.** For OpenJFX 21.0.5, every entry the `linux` and `win` jars share is byte-identical, except build stamps and build paths: `VersionInfo.class` (build timestamp), the six `.bss` binary stylesheets (the source path of the CSS), and the nested `javafx-swt.jar`. `runtime/build.gradle`'s `openjfxWinOverlay` task compares every shared entry and fails the build on any other difference, so a future OpenJFX upgrade can't silently run Windows on Linux classes that differ. The overlay jars are reproducible (sorted entries, fixed times) and carry a manifest naming their source.
- **Checks:** `checkBuildStamps` (part of `check`, so `./gradlew build`) now also requires, in both jars, `lib/` to be exactly the six linux jars (CRC-equal to Maven Central's) plus the three overlays, with each OS's natives and glass/pipeline classes. CI's `runtime-compile` checks the same on the jars as shipped and in `~/.m2`, and that the overlays repeat no linux entry. The new `runtime-windows` job runs all runtime tests on `windows-latest` (dev, then release build) on that same `lib/` set: the test classpath is the linux jars plus the overlays on every OS, so the tests exercise what TAKX loads. `OpenJfxPlatformFxTest` checks that glass is this OS's (and came from the right jar), the pipeline is one this OS has, and WebKit's natives run script.

**Size impact** (release jar; the dev jar is the same within a few KB):

| | Size |
|---|---|
| Before (linux only) | 51.4 MB |
| **This decision** (linux + Windows overlay) | **85.9 MB** (+34.5 MB, +67%; `jfxwebkit.dll` alone is 32 MB) |
| Both full sets (12 Maven Central jars) | ~94.7 MB |
| Per-OS jars | 51.4 MB (Linux) / ~43.6 MB (Windows) |

TAKX expands the plugin jar into a temp folder at every start (`VFS.mountZipExpanded`), so each start writes ~34 MB more there. The native cache JavaFX extracts (`~/.openjfx/cache`, about 108 MB) is per platform and does not grow: each OS extracts only its own libraries.

**Context:** #102 (Phase 5, Windows). `5-openjfx-in-runtime.md` left the choice open ("either a second runtime jar per OS or both sets in one jar"); roadmap #1 Known risks: the 51 MB jar and 108 MB of unpacked natives.

**Options considered:**
- **Per-OS artifacts** (`takx-runtime-win`, `takx-runtime-dev-win`, or an OS classifier). Smallest jars. Rejected: four runtime artifacts to publish and keep in step; `init`'s scaffold and `preflight` would have to pick the right one per OS, and the install-name rule (`71-local-publishing.md`, `74-install-model.md`) would have to stop a Linux jar landing in a Windows TAKX (both match `plugin.takx-reactive-runtime-*`, so TAKX would load either and fail only at the first panel). A plugin author on Linux shipping to Windows users would need to hand out a second runtime. A classifier also has the module-metadata problems `71-local-publishing.md` rejected for `dev`.
- **Both full sets in `lib/`** (the ticket's "one jar carrying both"). Rejected for the overlay: ~9 MB bigger, and every shared class would exist twice in the module, with the copy that wins depending on the order of the expanded folder's directory listing. The overlay keeps one copy of every class and leaves the Linux jars exactly as before.
- **The runtime picks a set at load** (e.g. the sets stored outside `lib/` and a class loader built at first panel). Rejected: TAKX builds the module from `lib/` before any runtime code runs, and a second class loader for JavaFX inside a JBoss module is the kind of setup the spike warned about (`6-runtime-library-plugin.md`). Not needed, since JavaFX already picks.
- **JBoss's `lib/<platform>/` native folder** (TAKX adds a `NativeLibraryResourceLoader` for `lib/linux-x86_64/` etc.). Not used: JavaFX loads its natives from its own jars, not through `System.loadLibrary` on the module.

**Consequences:**
- The runtime jar is ~86 MB. Downloads, `~/.m2`, the TAKX temp folder and every install's backup copy (`74-install-model.md`) grow by ~34 MB. Central's size limit (well above this) is not a concern.
- **`init`, `preflight` and the CLI's install rules don't change:** the artifact set, names and install name are the same. `preflight` reads only the manifest and version, which are unchanged.
- **macOS is not covered** (no `mac` overlay); it isn't a TAKX platform. Windows on ARM isn't either (the `win` jars are x64).
- **An OpenJFX upgrade must re-check the shared entries**: the build fails if they differ beyond the known build-only list, and then this decision needs revisiting (for example per-OS jars).
- **Unproven without Windows** (owner's smoke test, #113): TAKX's JBoss module on Windows loading the overlays, `NativeLibLoader` extracting `glass.dll`, the MSVC runtime DLLs and `jfxwebkit.dll` from it inside TAKX, D3D versus software rendering in a real TAKX window, HiDPI, and Windows paths for ProjectData and the WebView data folder. CI proves the same `lib/` set runs JavaFX, WebKit and the runtime's tests on Windows outside TAKX.

**Made by:** implementer agent, #102.
