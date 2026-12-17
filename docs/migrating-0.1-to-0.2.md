# Migrating from 0.1 to 0.2

What changes for a plugin built on takx-reactive 0.1 when it moves to 0.2: the breaking changes first, each with what
to do. Every section names the issue that made the change.

## Events come on the runtime's own channel, not `window.__atakBridge` (#185)

**What changed.** In 0.1 the runtime delivered `ReactivePanel.emit(name, json)` by calling
`window.__atakBridge.emit(name, data)`, a global only the SDK defined, so a page without the SDK lost every event with
no trace (#146). In 0.2 the runtime dispatches every event as a DOM `CustomEvent` named `takx:<name>` on `window`, with
the data as `detail`. The page doesn't need to define anything for it, and a listener works whether it was added by the
page's first script or by a bundle that starts after `takxready`. An event emitted while no page holds the bridge
(before the first load, between loads) is still dropped, and the runtime now logs the first such drop of each panel.

**Pages that use `@takx-reactive/sdk`:** nothing to do. `on`/`off` and every hook listen on the channel.
`window.__atakBridge.emit(name, data)` still exists as a shim that re-dispatches on the channel, so code that calls it
to simulate an event keeps working.

**Pages that defined `window.__atakBridge` themselves** (the 0.1 workaround for pages without the SDK):

- It keeps working: the runtime still calls a page's own `window.__atakBridge.emit` for every event, once, after the
  channel's dispatch. Nothing is delivered twice to it.
- To move to the supported channel, delete the global and listen on `window` instead:

  ```js
  // 0.1
  window.__atakBridge = window.__atakBridge || {
    emit: (name, data) => window.dispatchEvent(new CustomEvent(name, { detail: data })),
  };
  window.addEventListener('sign-in', (e) => show(e.detail));

  // 0.2
  window.addEventListener('takx:sign-in', (e) => show(e.detail));
  ```

  It no longer has to run before anything else: the channel exists without it.
- Don't keep both a page-defined `__atakBridge` that re-dispatches and a `takx:` listener for the same event: the page
  would get the event once from each.
- A page-defined `__atakBridge` that re-dispatches on the channel itself must set `_takxShim: true` on the object, or
  the runtime calls it as well as dispatching, and channel listeners get the event twice.
- **A page or library that wraps the SDK's `__atakBridge`** (`const prev = window.__atakBridge; window.__atakBridge =
  { emit(n, d) { prev.emit(n, d); /* own handling */ } }`, the shape of #146's workaround when it ran after the SDK)
  works: its own handling gets each event once, and the SDK's listeners get it once. The runtime sets
  `window.__takxDelivering` to the event's name while it calls the wrapper, and the SDK's shim ignores a call for that
  same event then, since the runtime has already dispatched it on the channel. A call for another event goes through,
  so a wrapper that maps `a` to `b` (`if (n === 'a') prev.emit('b', d)`) still delivers `b` once. A shim of your own
  that re-dispatches on the channel should do the same (or carry `_takxShim: true`). The wrapper can simply be deleted
  once the page listens on `takx:` events.
- **Delayed forwarding is not covered.** A wrapper that forwards later (`setTimeout(() => prev.emit(n, d))`, or after
  an `await`) calls the shim after the runtime's call has returned and the guard is cleared, so the SDK's listeners get
  that event twice: once from the runtime, once from the wrapper. Forward synchronously, or drop the forwarding (the
  SDK already gets every event on the channel) and keep only the wrapper's own handling.

**Telling that the page runs inside TAKX.** Synchronously, from the page's first script:
`navigator.userAgent.includes('TakxReactive/')`. Use it instead of a build-time flag per host. The bridges themselves
still arrive after the page's load event: wait for `takxready`, or find them already there (README, "Pages without the
SDK").

**Panel visibility.** `visibilitychange` never fires in a TAKX panel: listen for `takx:dropDownVisible` and read
`window._takxPanel.isVisible()`.
