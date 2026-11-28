// usePreference (#26), ported from @atak-reactive/sdk@0.5.1.
// Rule (docs/decisions/25-missing-bridge-methods.md): never throw a bridge error from render, an effect or the
// setter; reads go through callBridgeOr and are repeated on takxready and dropDownVisible true (hooks/resync.ts).
import { useEffect, useState, useCallback } from 'react';
import { on, off } from '../events';
import { callBridgeOr, hasBridgeMethod } from '../bridge/native';
import { onResync } from './resync';

function readPreference(key: string): string | null {
  const raw = callBridgeOr('null', 'getPreference', key);
  if (raw === 'null') return null;
  return raw;
}

/**
 * Read/write a single TAKX preference by key.
 * Reactive: updates on changes from any source (this plugin, other plugins, TAKX settings).
 *
 * The setter updates the value optimistically and sends the write, which means "accepted", not "applied"
 * (docs/decisions/0000-write-contract-sync.md). When the bridge can't take the write (no `setPreference`, or not
 * injected yet) it logs a warning and leaves the value unchanged instead of throwing. The value is null when the
 * bridge can't answer (probe with `isSupported('getPreference')`).
 */
export function usePreference(key: string): [string | null, (value: string) => void] {
  const [value, setValue] = useState<string | null>(() => readPreference(key));

  useEffect(() => {
    // Re-read if key changes
    setValue(readPreference(key));

    const handler = (data: { key: string; value: string | null }) => {
      if (data.key === key) {
        setValue(data.value);
      }
    };
    on('preferenceChanged', handler);
    // preferenceChanged events dropped while the panel was off screen: re-read.
    const stopResync = onResync(() => setValue(readPreference(key)));
    return () => {
      off('preferenceChanged', handler);
      stopResync();
    };
  }, [key]);

  const setter = useCallback(
    (newValue: string) => {
      // Optimistic only when the write can reach a bridge; otherwise the panel would show a value nothing stored.
      if (hasBridgeMethod('setPreference')) setValue(newValue);
      callBridgeOr('false', 'setPreference', key, newValue);
    },
    [key],
  );

  return [value, setter];
}
