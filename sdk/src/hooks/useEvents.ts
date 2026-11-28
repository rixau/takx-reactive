// useSelfLocation, useMapEvent, useAtakEvent (#26), ported from @atak-reactive/sdk@0.5.1.
// Rule (docs/decisions/25-missing-bridge-methods.md): never throw a bridge error from render or an effect; reads go
// through callBridgeOr and are repeated on takxready and dropDownVisible true (hooks/resync.ts).
import { useEffect, useState, useCallback } from 'react';
import type { AtakEventMap, AtakEventName, SelfLocation } from '../types';
import { callBridgeOr } from '../bridge/native';
import { onResync } from './resync';
import { on, off } from '../events';

function readSelfLocation(): SelfLocation | null {
  const raw = callBridgeOr('null', 'getSelfLocation');
  if (raw === 'null') return null;
  return JSON.parse(raw) as SelfLocation;
}

/**
 * The current self location: read on mount (and again on `takxready` and when the panel comes back on screen), then updated by `selfLocationChanged`.
 * Null when TAKX has no fix, or when the bridge can't answer (probe with `isSupported('getSelfLocation')`).
 */
export function useSelfLocation(): SelfLocation | null {
  const [location, setLocation] = useState<SelfLocation | null>(null);

  useEffect(() => {
    setLocation(readSelfLocation());

    const handler = (data: SelfLocation) => setLocation(data);
    on('selfLocationChanged', handler);
    const stopResync = onResync(() => setLocation(readSelfLocation()));
    return () => {
      off('selfLocationChanged', handler);
      stopResync();
    };
  }, []);

  return location;
}

/**
 * Hook that subscribes to a TAKX map event and returns the last received payload.
 */
export function useMapEvent<E extends AtakEventName>(event: E): AtakEventMap[E] | null {
  const [data, setData] = useState<AtakEventMap[E] | null>(null);

  useEffect(() => {
    const handler = (payload: AtakEventMap[E]) => setData(payload);
    on(event, handler);
    return () => off(event, handler);
  }, [event]);

  return data;
}

/**
 * Hook that subscribes to a TAKX map event and calls the provided callback. As in `@atak-reactive/sdk`, the callback
 * from the first render is the one kept.
 */
export function useAtakEvent<E extends AtakEventName>(event: E, callback: (data: AtakEventMap[E]) => void): void {
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const stableCallback = useCallback(callback, []);

  useEffect(() => {
    on(event, stableCallback);
    return () => off(event, stableCallback);
  }, [event, stableCallback]);
}
