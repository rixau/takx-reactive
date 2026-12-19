# @takx-reactive/cli

The command-line tool for [takx-reactive](https://github.com/rixau/takx-reactive): React UIs in TAKX 5.8.x plugins.

```sh
npx @takx-reactive/cli init my-plugin --package com.acme.myplugin   # scaffold a TAKX plugin with a React UI
cd my-plugin
npx @takx-reactive/cli build                                         # the plugin jar, web bundle inside
npx @takx-reactive/cli preflight                                     # check TAKX, JDK, Node, the JavaFX host and installed plugins
npx @takx-reactive/cli install-runtime                               # download, check and install the JavaFX host plugin (Linux)
npx @takx-reactive/cli build --install                               # install the plugin into TAKX (Linux)
npx @takx-reactive/cli dev                                           # run it in TAKX with hot reload (Linux)
npx @takx-reactive/cli hook panels                                   # drive a panel from a test, through a dev jar's test hook (Linux)
```

A scaffolded project builds with the takx-reactive Gradle plugin (`dev.atakreactive.takx-reactive`), at the same
version as this CLI; it bundles the runtime and the bridge into the plugin jar, relocated into the plugin's own
package, so plugins built on different takx-reactive versions share one TAKX. In TAKX, every plugin needs only the
JavaFX host, which `install-runtime` installs (the command kept its 0.2 name; a 0.1/0.2 shared runtime is moved aside).
Re-running `init` in a 0.1 project upgrades it from `takx-reactive.gradle` to the plugin, and prints what to change by
hand; the migration guides
[0.1 → 0.2](https://github.com/rixau/takx-reactive/blob/main/docs/migrating-0.1-to-0.2.md) and
[0.2 → 0.3](https://github.com/rixau/takx-reactive/blob/main/docs/migrating-0.2-to-0.3.md) have the rest (0.2.0 was
never published).

Needs Node.js 22+, JDK 17+ and a TAKX 5.8.x install. `dev`, `build --install`, `install-runtime` and `hook` are Linux
only; `init`, `build` and `preflight` also run on Windows. `takx-reactive <command> --help` describes every option.

Documentation: [the takx-reactive README](https://github.com/rixau/takx-reactive#readme).

**License:** MIT (see [LICENSE](LICENSE)). The Java side of takx-reactive (the bridge, the runtime and the JavaFX host) is GPLv3; see the [repository README](https://github.com/rixau/takx-reactive#license).
