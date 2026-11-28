import type { CoordsBridge } from '../types';

/** The display preference, as in atak-reactive's mock. Conversions and distance don't use the bridge (#28). */
export const coordsMock: CoordsBridge = {
  getCoordinateFormat() {
    return 'dd';
  },
};
