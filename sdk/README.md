# @takx-reactive/sdk

React hooks and functions for TAKX plugin UIs built with [takx-reactive](https://github.com/rixau/takx-reactive): map
items, markers, shapes, map groups, CoT, location and camera, preferences, TAKX's theme and a host event bus between
plugins, over the bridge the takx-reactive runtime injects as `window._takx`.

It is a port of [`@atak-reactive/sdk`](https://github.com/rixau/atak-reactive) with the same export names and
signatures wherever TAKX supports the feature. The intentional differences are listed in `parity-allowlist.json` in
the repository.

```tsx
import { useMapItems, panTo } from '@takx-reactive/sdk';
```

Requires a TAKX 5.8.x plugin built with takx-reactive (the bridge and the shared runtime plugin), and React 18 or newer.
Outside TAKX, in a plain browser, a mock bridge answers.

Documentation, the full API tables and the differences from atak-reactive:
[the takx-reactive README](https://github.com/rixau/takx-reactive#readme).

**License:** MIT (see [LICENSE](LICENSE)). The Java side of takx-reactive (the bridge and runtime) is GPLv3; see the [repository README](https://github.com/rixau/takx-reactive#license).
