// useCoordinateFormat (#28).
import { useEffect, useState } from 'react';
import type { CoordinateFormat } from '../types/coords';
import { onBridgeReady } from '../bridge/native';
import { DEFAULT_COORDINATE_FORMAT, readCoordinateFormat } from '../geo';

/**
 * The user's coordinate display format. `'dd'` on the first render, then TAKX's preference, read once on mount
 * (as in atak-reactive) and again whenever the bridge is (re)injected (`takxready`). Stays `'dd'` where the bridge
 * can't report it; never throws. To tell "not supported" from a real `'dd'`, probe `isSupported('getCoordinateFormat')`.
 */
export function useCoordinateFormat(): CoordinateFormat {
  const [format, setFormat] = useState<CoordinateFormat>(DEFAULT_COORDINATE_FORMAT);

  useEffect(() => {
    setFormat(readCoordinateFormat());
    return onBridgeReady(() => setFormat(readCoordinateFormat()));
  }, []);

  return format;
}
