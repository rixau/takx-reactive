// useCotStream, useCotEvent (#27), ported from @atak-reactive/sdk@0.5.1 with the same signatures. They go through
// cotStore, which never throws a bridge error and starts the stream on takxready
// (docs/decisions/25-missing-bridge-methods.md). Phase 3 bridge methods: startCotStream, stopCotStream, `cotReceived`.
import { useEffect, useRef, useState } from 'react';
import type { CotEventData } from '../types';
import { cotStore } from '../stores/CotStore';

/**
 * Hook that subscribes to inbound CoT events and returns the latest state per UID.
 * Optional type filter with wildcard prefix support (e.g. 'a-f-*').
 */
export function useCotStream(filter?: { type?: string }): CotEventData[] {
  const [items, setItems] = useState<CotEventData[]>([]);

  useEffect(() => {
    return cotStore.subscribe(filter, setItems);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [JSON.stringify(filter)]);

  return items;
}

/**
 * Hook that fires a callback for every inbound CoT event. No state, no dedup. Calls the callback from the latest
 * render (TAKX difference: atak-reactive keeps the first render's callback, so it saw stale props and state).
 */
export function useCotEvent(callback: (event: CotEventData) => void): void {
  const ref = useRef(callback);
  ref.current = callback;

  useEffect(() => {
    return cotStore.subscribeRaw((event) => ref.current(event));
  }, []);
}
