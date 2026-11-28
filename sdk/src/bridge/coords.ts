// Coordinates and distance (#28). The conversions and distance are pure TypeScript (src/geo), so they work the
// same in TAKX, in a browser and in tests, with no bridge round trip. Only getCoordinateFormat asks the bridge:
// it reads TAKX's coordinate display preference (a Phase 3 bridge method).
// docs/decisions/28-coordinates-in-typescript.md
import type { GeoPoint } from '../types';
import type { CoordinateFormat } from '../types/coords';
import {
  asFormat,
  formatAs,
  formatMgrs,
  formatUtm,
  inverse,
  isValidLatLng,
  parseMgrs,
  parseUtm,
  readCoordinateFormat,
} from '../geo';
import { callBridge } from './native';

/**
 * MGRS for a WGS84 point, exactly as ATAK writes it: `18S\u200e UJ\u200e 23394\u200e 07395` (1 m precision; ATAK puts
 * a U+200E left-to-right mark before every space). `''` for invalid input and in the polar (UPS) regions north of
 * 84°N and south of 80°S, which ATAK doesn't convert correctly either.
 */
export function toMGRS(lat: number, lng: number): string {
  return formatMgrs(lat, lng);
}

/**
 * UTM for a WGS84 point, exactly as ATAK writes it: `18S\u200e 323394\u200e 4307395` (zone and latitude band, easting,
 * northing, whole metres). `''` for invalid input and outside 80°S..84°N.
 */
export function toUTM(lat: number, lng: number): string {
  return formatUtm(lat, lng);
}

function point(ll: [number, number] | null): GeoPoint | null {
  return ll ? { lat: ll[0], lng: ll[1] } : null;
}

/**
 * Parses MGRS at any precision (`18SUJ2339407395`, `18S UJ 23394 07395`, ATAK's own output, `18SUJ23`) to the
 * south-west corner of the square it names. `null` if it isn't valid MGRS.
 */
export function fromMGRS(mgrs: string): GeoPoint | null {
  return point(parseMgrs(mgrs));
}

/** Parses UTM (`18S 323394 4307395`, ATAK's own output). `null` if it isn't valid UTM. */
export function fromUTM(utm: string): GeoPoint | null {
  return point(parseUtm(utm));
}

/**
 * TAKX's coordinate display preference. Reads it from the bridge, so it throws a `BridgeUnavailableError` where
 * the bridge can't answer (until Phase 3 adds the method, or inside TAKX before `takxready`); use
 * `useCoordinateFormat` in components. An unknown value reads as `'dd'`.
 */
export function getCoordinateFormat(): CoordinateFormat {
  return asFormat(callBridge('getCoordinateFormat'));
}

/**
 * A point in the user's coordinate display format (`getCoordinateFormat`), exactly as ATAK writes it, e.g.
 * `N\u200e 38.89770°\u200e \u200e W\u200e 77.03650°`. Uses `'dd'` when the bridge can't report the preference. Where
 * the format has no value (MGRS/UTM in the polar regions) or the input is invalid, returns ATAK's fallback,
 * `lat, lng` with 6 decimals.
 */
export function formatCoordinate(lat: number, lng: number): string {
  return formatAs(lat, lng, readCoordinateFormat()) ?? `${Number(lat).toFixed(6)}, ${Number(lng).toFixed(6)}`;
}

/**
 * Geodesic distance in metres and initial bearing in degrees (0 to 360, clockwise from true north) from `p1` to
 * `p2` on the WGS84 ellipsoid (Karney's method; `alt` is ignored). `null` for invalid points.
 */
export function distanceTo(p1: GeoPoint, p2: GeoPoint): { distance: number; bearing: number } | null {
  if (!p1 || !p2 || !isValidLatLng(p1.lat, p1.lng) || !isValidLatLng(p2.lat, p2.lng)) return null;
  return inverse(p1.lat, p1.lng, p2.lat, p2.lng);
}
