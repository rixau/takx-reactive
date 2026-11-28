// Internal (not in hooks/index.ts): when a hook's bridge read may be stale.
import { onBridgeReady } from '../bridge/native';
import { on, off } from '../events';

/**
 * Runs `fn` whenever a hook should re-read from the bridge: on `takxready` (the bridge was injected, or re-injected
 * after a reload), and when the panel comes back on screen (`dropDownVisible` true), because the runtime drops
 * events while the panel is off screen (docs/decisions/8-panel-lifecycle.md). Returns the unsubscribe function.
 */
export function onResync(fn: () => void): () => void {
  const onVisible = (visible: boolean) => {
    if (visible) fn();
  };
  const stopReady = onBridgeReady(fn);
  on('dropDownVisible', onVisible);
  return () => {
    stopReady();
    off('dropDownVisible', onVisible);
  };
}
