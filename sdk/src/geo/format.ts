// Latitude/longitude display strings, matching ATAK's CoordinateFormatUtilities.formatToString: hemisphere letter,
// U+200E before every space, half-up rounding (DD 5 decimals, DM 4 decimal minutes, DMS 2 decimal seconds).
// The reference is ATAK CIV 5.5.1.13 (older ATAK wrote N/E in DMS for values between -1° and 0°).
import type { CoordinateFormat } from '../types/coords';
import { formatMgrs } from './mgrs';
import { LRM, SEP, formatUtm, isValidLatLng } from './utm';

const DEGREE = '\u00b0';

/** Negative, including -0 (ATAK writes S/W for -0.0). */
function isNegative(x: number): boolean {
  return x < 0 || Object.is(x, -0);
}

/**
 * Half-up to `places` decimals with at least `intDigits` integer digits, as java.text.DecimalFormat with
 * RoundingMode.HALF_UP. Both decide on the exact binary value of the double, and toFixed on a non-negative
 * number rounds a tie up, so they agree digit for digit.
 */
function fixed(x: number, places: number, intDigits: number): string {
  const s = x.toFixed(places);
  const dot = places ? s.indexOf('.') : s.length;
  return dot < intDigits ? '0'.repeat(intDigits - dot) + s : s;
}

function hemisphere(x: number, isLat: boolean): string {
  return (isLat ? (isNegative(x) ? 'S' : 'N') : isNegative(x) ? 'W' : 'E') + SEP;
}

function dd(x: number, isLat: boolean): string {
  return `${hemisphere(x, isLat)}${fixed(Math.abs(x), 5, 1)}${DEGREE}`;
}

function dm(x: number, isLat: boolean): string {
  const a = Math.abs(x);
  const d = Math.floor(a);
  return `${hemisphere(x, isLat)}${d}${DEGREE}${SEP}${fixed((a - d) * 60, 4, 2)}'`;
}

function dms(x: number, isLat: boolean): string {
  const a = Math.abs(x);
  const d = Math.floor(a);
  const m = (a - d) * 60;
  const mi = Math.floor(m);
  return `${hemisphere(x, isLat)}${d}${DEGREE}${SEP}${fixed(mi, 0, 2)}'${SEP}${fixed((m - mi) * 60, 2, 2)}"`;
}

const BETWEEN = `${SEP}${LRM} `;

/**
 * A point in one display format, exactly as ATAK writes it, or null where the format has no value (MGRS/UTM in
 * the UPS regions) or the input is invalid.
 */
export function formatAs(lat: number, lng: number, format: CoordinateFormat): string | null {
  if (!isValidLatLng(lat, lng)) return null;
  switch (format) {
    case 'mgrs':
      return formatMgrs(lat, lng) || null;
    case 'utm':
      return formatUtm(lat, lng) || null;
    case 'dm':
      return `${dm(lat, true)}${BETWEEN}${dm(lng, false)}`;
    case 'dms':
      return `${dms(lat, true)}${BETWEEN}${dms(lng, false)}`;
    default:
      return `${dd(lat, true)}${BETWEEN}${dd(lng, false)}`;
  }
}
