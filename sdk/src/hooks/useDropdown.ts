// useDropdownVisible, seeded from window._takxPanel.isVisible() (#29). useDropdownSize (deferred), useNavVisible
// and useBackHandler (Android-only) are not ported (docs/decisions/25-sdk-port-scope.md).
import { useEffect, useState } from 'react';
import { on, off } from '../events';
import { onBridgeReady } from '../bridge/native';

/**
 * The panel's visibility from the runtime's `window._takxPanel` (docs/decisions/8-panel-lifecycle.md), or
 * `undefined` when there is none: outside TAKX, or inside it before the runtime injects it with `window._takx`.
 */
function readPanelVisible(): boolean | undefined {
  const panel = window._takxPanel;
  if (!panel) return undefined;
  try {
    return Boolean(panel.isVisible());
  } catch (e) {
    // Never throw from render or an effect: that would unmount the whole panel (docs/decisions/25-missing-bridge-methods.md).
    console.warn('[takx-reactive] window._takxPanel.isVisible() failed:', e);
    return undefined;
  }
}

/**
 * Returns whether the panel is currently visible (running and on screen).
 * Use to pause expensive work when the panel is hidden.
 *
 * TAKX difference: the initial value is the panel's real state, `window._takxPanel.isVisible()`, not always
 * `true`; it is re-read after subscribing to `dropDownVisible` and on every `takxready`, so a panel that loads while
 * hidden reports `false`. Without `window._takxPanel` (a browser, tests) it is `true` (docs/decisions/29-panel-hooks.md).
 */
export function useDropdownVisible(): boolean {
  const [visible, setVisible] = useState(() => readPanelVisible() ?? true);

  useEffect(() => {
    const sync = () => {
      const now = readPanelVisible();
      if (now !== undefined) setVisible(now);
    };
    const handler = (v: boolean) => setVisible(v);
    on('dropDownVisible', handler);
    // The first read ran during render; an effect can run in a later task, so an event sent in between was missed.
    // Read again now that the listener is in place: from here on every change arrives as an event.
    sync();
    // window._takxPanel is injected with window._takx after the load event, often after the first render.
    const stopReady = onBridgeReady(sync);
    return () => {
      stopReady();
      off('dropDownVisible', handler);
    };
  }, []);

  return visible;
}
