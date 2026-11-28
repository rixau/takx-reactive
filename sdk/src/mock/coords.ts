import type { CoordsBridge } from '../types';

/** Fixed answers, as in atak-reactive's mock. #28 moves the maths to TypeScript; #31 then trims this to getCoordinateFormat. */
export const coordsMock: CoordsBridge = {
  toMGRS(_lat: number, _lng: number) {
    return '18SUJ2337106519';
  },
  toUTM(_lat: number, _lng: number) {
    return '18S 323371 4306519';
  },
  fromMGRS(_mgrs: string) {
    return JSON.stringify({ lat: 38.8977, lng: -77.0365 });
  },
  fromUTM(_utm: string) {
    return JSON.stringify({ lat: 38.8977, lng: -77.0365 });
  },
  getCoordinateFormat() {
    return 'dd';
  },
  formatCoordinate(lat: number, lng: number) {
    return `${lat.toFixed(6)}, ${lng.toFixed(6)}`;
  },
  distanceTo(_lat1: number, _lng1: number, _lat2: number, _lng2: number) {
    return JSON.stringify({ distance: 0, bearing: 0 });
  },
};
