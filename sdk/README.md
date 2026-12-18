# @takx-reactive/sdk

React hooks and functions for TAKX plugin UIs built with [takx-reactive](https://github.com/rixau/takx-reactive): map
items, markers, shapes, map groups, CoT, location and camera, preferences, TAKX's theme and a host event bus between
plugins, over the core bridge the takx-reactive runtime injects as `window._takx`.

It is a port of [`@atak-reactive/sdk`](https://github.com/rixau/atak-reactive) with the same export names and
signatures wherever TAKX supports the feature. The intentional differences are listed in `parity-allowlist.json` in
the repository.

```tsx
import { useMapItems, panTo } from '@takx-reactive/sdk';
```

- **Events** arrive on the runtime's event channel, `takx:<name>` DOM events on `window`; `on`/`off` listen there, for
  TAKX's events and your plugin's own (`ReactivePanel.emit`). Events emitted while the panel is hidden are queued and
  delivered when it is shown again.
- **Custom bridges** are your plugin's own Java objects; the page calls their `@BridgeMethod` methods.
  `AsyncBridgeMethod` types an async one (`@BridgeMethod(async = true)`), which returns a `Promise`.
- **The core bridge is optional.** In a panel that registers only custom bridges there is no `window._takx`: the
  host functions throw `NoCoreBridgeError` and the hooks return their empty values.

Requires a TAKX 5.8.x plugin built with the takx-reactive release of the same major.minor as this SDK (the bridge in
the plugin, and the shared runtime plugin in TAKX), and React 18 or newer. Outside TAKX, in a plain browser, a mock bridge answers.
Moving from 0.1: [the migration guide](https://github.com/rixau/takx-reactive/blob/main/docs/migrating-0.1-to-0.2.md).

Documentation, the full API tables and the differences from atak-reactive:
[the takx-reactive README](https://github.com/rixau/takx-reactive#readme).

**License:** MIT (see [LICENSE](LICENSE)). The Java side of takx-reactive (the bridge and runtime) is GPLv3; see the [repository README](https://github.com/rixau/takx-reactive#license).
