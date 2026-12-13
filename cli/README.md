# @takx-reactive/cli

The command-line tool for [takx-reactive](https://github.com/rixau/takx-reactive): React UIs in TAKX 5.8.x plugins.

```sh
npx @takx-reactive/cli init my-plugin --package com.acme.myplugin   # scaffold a TAKX plugin with a React UI
cd my-plugin
npx @takx-reactive/cli build                                         # the plugin jar, web bundle inside
npx @takx-reactive/cli preflight                                     # check TAKX, JDK, Node and the runtime plugin
npx @takx-reactive/cli dev                                           # run it in TAKX with hot reload (Linux only)
```

Until 0.1.0 is on npm these `npx` commands fail; the README's quick start runs the CLI from a checkout instead.

Needs Node.js 22+, JDK 17+ and a TAKX 5.8.x install. `dev` and `build --install` are Linux only in 0.1.0; `init`,
`build` and `preflight` also run on Windows. `takx-reactive <command> --help` describes every option.

Documentation: [the takx-reactive README](https://github.com/rixau/takx-reactive#readme).

**License:** MIT (see [LICENSE](LICENSE)). The Java side of takx-reactive (the bridge and runtime) is GPLv3; see the [repository README](https://github.com/rixau/takx-reactive#license).
