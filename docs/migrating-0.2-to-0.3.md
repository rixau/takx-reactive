# Migrating from 0.2 to 0.3

What changes for a plugin built on takx-reactive 0.2 when it moves to 0.3. In 0.3 JavaFX moves out of the runtime into
one shared JavaFX host plugin, and each plugin carries its own copy of the runtime and the bridge, so plugins built on
different takx-reactive versions can run in the same TAKX (#298). 0.1 and 0.2 plugins are not compatible with it:
rebuild them on 0.3. Every section names the issue that made the change.

## Build: the Gradle plugin bundles the runtime and the bridge (#303)

With `dev.atakreactive.takx-reactive` 0.3 (see [building.md](building.md#the-takx-reactive-gradle-plugin)):

- **Depend on the JavaFX host, not the runtime.** Your plugin class (`@AppPlugin`) needs
  `@PluginDependency("plugin.takx-reactive-javafx")` instead of `@PluginDependency("plugin.takx-reactive-runtime")`.
  The jar task fails while any class still names `plugin.takx-reactive-runtime`, or a plugin class lacks the host.
- **`takxReactive.version` must be 0.3.0 or later**; an older one fails the build. Use the Gradle plugin of the older
  line to build an older plugin.
- **Remove any dependency of your own on `dev.atakreactive:takx-bridge` or `takx-runtime`** (0.2 plugins outside the
  scaffold declared the bridge as `implementation`). The Gradle plugin adds both at `takxReactive.version`; declaring
  them as `implementation` or `runtimeOnly` fails the build. Keep importing `dev.atakreactive.takx.runtime.*` and
  `dev.atakreactive.takx.bridge.*`: the jar task relocates them, and your references to them, into
  `takxr.<plugin id, with . and - as _>`.
- **A dev jar (`-PtakxReactiveDevJar=true`) bundles the dev runtime**, with its panel test hook; a release jar bundles
  the release runtime and never the hook.
- **Code that finds runtime or bridge classes by name still works** when the name is a string constant in your code
  (`Class.forName("dev.atakreactive.takx.runtime.X")`): string constants are relocated too. Names built at run time
  from pieces, or written in your own resource files, are not; the jar task fails on a resource that still names the
  old packages, so move such a name into code.
- **A jar nested in your plugin jar is not relocated.** A helper jar under `lib/` compiled against the runtime or the
  bridge would reach classes that no longer exist under those names, so the jar task fails and names the nested jar
  and its entry (`lib/helper.jar!/com/acme/Helper.class`). That goes for any zip in the jar, whatever its name, and a
  nested zip the jar task can't read fails it too. Build that code as part of the plugin (its own sources or
  a dependency, which are unpacked and relocated) instead of nesting it as a jar.
- **The Gradle plugin has a dependency now**, ASM (`org.ow2.asm:asm` and `asm-commons`, for its relocator), from
  Maven Central. A build whose `pluginManagement { repositories { } }` takes the plugin from a local or private
  repository only must reach Central (or a mirror of it) there too, for `org.ow2.asm`.
- **New manifest entries:** `TAKX-Reactive-Model: bundled`, `TAKX-Reactive-Runtime-Build`, `TAKX-Reactive-Package`
  and `TAKX-Reactive-JavaFX-Api` (the lowest JavaFX host API level the plugin needs).
