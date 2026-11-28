// UTM on WGS84, matching ATAK's formatter (com.atakmap.coremap.maps.coords.UTMPoint) digit for digit.
//
// The projection is the USGS series for the transverse Mercator (Snyder, "Map Projections: A Working Manual",
// USGS Professional Paper 1395, 1987, eqs. 8-9 to 8-25), which is what ATAK uses. Inside a UTM zone it agrees
// with an exact transverse Mercator to well under a millimetre at the central meridian and a few centimetres at
// the edge of the widest (Svalbard) zones; the tests check it against PROJ. ATAK's ellipsoid constants are used
// (a = 6378137, b = 6356752.3142) so floor() lands on the same metre as ATAK's.
//
// Outside UTM's latitude range (80°S to 84°N) there is no UTM coordinate (that is UPS, which ATAK doesn't do
// either); utmZoneOf returns null there (docs/decisions/28-coordinates-in-typescript.md).

/** ATAK's WGS 84 ellipsoid (Ellipsoid.WGS_84): semi-major axis and the semi-minor axis as ATAK rounds it. */
const A = 6378137.0;
const B = 6356752.3142;
const E2 = (A * A - B * B) / (A * A); // first eccentricity squared
const EP2 = E2 / (1 - E2); // second eccentricity squared
const K0 = 0.9996;
const RAD = Math.PI / 180;
const DEG = 180 / Math.PI;
const FALSE_EASTING = 500000;
const FALSE_NORTHING_SOUTH = 10000000;

/** Latitude bands C..X (no I, O), 8° each from 80°S; X is 12° (72°N to 84°N). */
export const LAT_BANDS = 'CDEFGHJKLMNPQRSTUVWX';

/** Left-to-right mark: ATAK puts one before every space in its coordinate strings (CHAR_LRM_SPACE). */
export const LRM = '\u200e';
/** ATAK's separator between the parts of a coordinate: a left-to-right mark, then a space. */
export const SEP = `${LRM} `;

export interface UtmPoint {
  /** 1..60 */
  zone: number;
  /** Index into LAT_BANDS (0 = C, 19 = X). Bands below N (index 10) are in the southern hemisphere. */
  band: number;
  easting: number;
  northing: number;
}

/** True for a finite WGS84 latitude/longitude in [-90, 90] x [-180, 180]. */
export function isValidLatLng(lat: unknown, lng: unknown): boolean {
  return (
    typeof lat === 'number' &&
    typeof lng === 'number' &&
    Number.isFinite(lat) &&
    Number.isFinite(lng) &&
    lat >= -90 &&
    lat <= 90 &&
    lng >= -180 &&
    lng <= 180
  );
}

/** 180° is the same meridian as -180°: zone 1, as in NGA's GeoTrans (ATAK would compute a zone 61). */
function normalizeLng(lng: number): number {
  return lng >= 180 ? lng - 360 : lng;
}

/**
 * The UTM zone and latitude band for a point, with the Norway (32V) and Svalbard (31X, 33X, 35X, 37X) exceptions.
 * Null outside 80°S..84°N (the UPS regions) or for invalid input.
 */
export function utmZoneOf(lat: number, lng: number): { zone: number; band: number } | null {
  if (!isValidLatLng(lat, lng) || lat < -80 || lat > 84) return null;
  lng = normalizeLng(lng);
  const band = Math.min(19, Math.trunc((80 + lat) / 8));
  let zone = Math.trunc((180 + lng) / 6) + 1;
  if (band === 17 && lng >= 3 && lng < 12) {
    zone = 32; // V: 32V is widened west to 3°E
  } else if (band === 19 && lng >= 0 && lng < 42) {
    // X: Svalbard, zones 32, 34 and 36 aren't used
    zone = lng < 9 ? 31 : lng < 21 ? 33 : lng < 33 ? 35 : 37;
  }
  return { zone, band };
}

/** Forward transverse Mercator into a given zone (no range checks). Snyder eqs. 8-9 to 8-10, as ATAK evaluates them. */
export function project(lat: number, lng: number, zone: number, band: number): UtmPoint {
  const phi = lat * RAD;
  const lam0 = (zone - 1) * 6 - 177;
  const t = Math.tan(phi);
  const sinPhi = Math.sin(phi);
  const cosPhi = Math.cos(phi);
  const n = A / Math.sqrt(1 - E2 * sinPhi * sinPhi);
  const t2 = t * t;
  const c = EP2 * cosPhi * cosPhi;
  const a = cosPhi * (lng * RAD - lam0 * RAD);
  const e4 = 3 * E2 * E2;
  const m =
    A *
    ((1 - E2 / 4 - e4 / 64 - (E2 * 5 * E2 * E2) / 256) * phi -
      ((3 * E2) / 8 + e4 / 32 + (45 * E2 * E2 * E2) / 1024) * Math.sin(phi * 2) +
      ((15 * E2 * E2) / 256 + (45 * E2 * E2 * E2) / 1024) * Math.sin(phi * 4) -
      35 * E2 * E2 * E2 * (1 / 3072) * Math.sin(phi * 6));
  let northing =
    (m +
      n *
        t *
        ((a * a) / 2 +
          (5 - t2 + 9 * c + 4 * c * c) * a * a * a * a * (1 / 24) +
          (61 - t2 * 58 + t2 * t2 + c * 600 - EP2 * 330) * a * a * a * a * a * a * (1 / 720))) *
    K0;
  if (band < 10) northing += FALSE_NORTHING_SOUTH;
  const easting =
    n *
      K0 *
      (a +
        (1 - t2 + c) * a * a * a * (1 / 6) +
        (5 - 18 * t2 + t2 * t2 + 72 * c - EP2 * 58) * a * a * a * a * a * (1 / 120)) +
    FALSE_EASTING;
  return { zone, band, easting, northing };
}

/** Inverse transverse Mercator (Snyder eqs. 8-12 to 8-25). Returns [lat, lng] in degrees. */
export function unproject(p: UtmPoint): [number, number] {
  const sqrt1e2 = Math.sqrt(1 - E2);
  const e1 = (1 - sqrt1e2) / (1 + sqrt1e2);
  const northing = p.band < 10 ? p.northing - FALSE_NORTHING_SOUTH : p.northing;
  const lam0 = (p.zone - 1) * 6 - 177;
  const mu = northing / K0 / ((1 - E2 / 4 - (E2 * 3 * E2) / 64 - (E2 * 5 * E2 * E2) / 256) * A);
  const phi1 =
    mu +
    ((e1 * 3) / 2 - (27 * e1 * e1 * e1) / 32) * Math.sin(mu * 2) +
    ((21 * e1 * e1) / 16 - (55 * e1 * e1 * e1 * e1) / 32) * Math.sin(mu * 4) +
    ((151 * e1 * e1 * e1) / 96) * Math.sin(mu * 6);
  const sin1 = Math.sin(phi1);
  const cos1 = Math.cos(phi1);
  const tan1 = Math.tan(phi1);
  const w = 1 - E2 * sin1 * sin1;
  const n1 = A / Math.sqrt(w);
  const t1 = tan1 * tan1;
  const c1 = EP2 * cos1 * cos1;
  const r1 = (A * (1 - E2)) / Math.pow(w, 1.5);
  const d = (p.easting - FALSE_EASTING) / (K0 * n1);
  const lat =
    (phi1 -
      ((n1 * tan1) / r1) *
        ((d * d) / 2 -
          ((5 + 3 * t1 + 10 * c1 - 4 * c1 * c1 - 9 * EP2) * d * d * d * d) / 24 +
          ((61 + 90 * t1 + 298 * c1 + 45 * t1 * t1 - 252 * EP2 - 3 * c1 * c1) * d * d * d * d * d * d) / 720)) *
    DEG;
  const lng =
    lam0 +
    ((d -
      ((1 + 2 * t1 + c1) * d * d * d) / 6 +
      ((5 - 2 * c1 + 28 * t1 - 3 * c1 * c1 + 8 * EP2 + 24 * t1 * t1) * d * d * d * d * d) / 120) /
      cos1) *
      DEG;
  return [lat, lng];
}

/** A longitude in [-180, 180]: decoding near the antimeridian can land past ±180 (the same place). */
export function wrapLng(lng: number): number {
  if (lng >= -180 && lng <= 180) return lng;
  const w = ((((lng + 180) % 360) + 360) % 360) - 180;
  return w === -180 && lng > 0 ? 180 : w;
}

/** The UTM coordinate of a point, or null outside 80°S..84°N or for invalid input. */
export function toUtmPoint(lat: number, lng: number): UtmPoint | null {
  const z = utmZoneOf(lat, lng);
  return z ? project(lat, normalizeLng(lng), z.zone, z.band) : null;
}

/** `18S` */
export function zoneDescriptor(zone: number, band: number): string {
  return `${zone < 10 ? '0' : ''}${zone}${LAT_BANDS.charAt(band)}`;
}

/**
 * ATAK's UTM string: zone and band, easting, northing, whole metres (floored), each space preceded by U+200E,
 * e.g. `18S\u200e 323394\u200e 4307395`. Empty string where there is no UTM coordinate.
 */
export function formatUtm(lat: number, lng: number): string {
  const p = toUtmPoint(lat, lng);
  if (!p) return '';
  return `${zoneDescriptor(p.zone, p.band)}${SEP}${Math.floor(p.easting)}${SEP}${Math.floor(p.northing)}`;
}

/** Removes ATAK's direction marks and surrounding space, upper-cases. */
export function normalizeInput(s: string): string {
  return s.replace(/[\u200e\u200f]/g, '').trim().toUpperCase();
}

const UTM_SPACED = /^(\d{1,2})\s*([A-Z])\s*(\d+(?:\.\d+)?)\s*(?:M?E)?\s+(\d+(?:\.\d+)?)\s*(?:M?N)?$/;
const UTM_COMPACT = /^(\d{1,2})([A-Z])(\d{12,13})$/;

/**
 * Parses a UTM string in ATAK's form (`18S 323394 4307395`, with or without U+200E marks) or close variants
 * (`18S 323394mE 4307395mN`, `18S3233944307395`). Returns [lat, lng] or null.
 */
export function parseUtm(input: string): [number, number] | null {
  if (typeof input !== 'string') return null;
  const s = normalizeInput(input);
  let zoneStr: string, bandStr: string, eStr: string, nStr: string;
  const spaced = UTM_SPACED.exec(s);
  if (spaced) {
    [, zoneStr, bandStr, eStr, nStr] = spaced as unknown as [string, string, string, string, string];
  } else {
    // No space between easting and northing: ATAK's own parser splits the digits in half; only a 6-digit
    // easting with a 6- or 7-digit northing is unambiguous.
    const compact = UTM_COMPACT.exec(s);
    if (!compact) return null;
    const digits = compact[3]!;
    [zoneStr, bandStr, eStr, nStr] = [compact[1]!, compact[2]!, digits.slice(0, 6), digits.slice(6)];
  }
  const zone = Number(zoneStr);
  const band = LAT_BANDS.indexOf(bandStr);
  const easting = Number(eStr);
  const northing = Number(nStr);
  if (zone < 1 || zone > 60 || band < 0) return null;
  if (!(easting > 0 && easting < 1000000 && northing >= 0 && northing <= FALSE_NORTHING_SOUTH)) return null;
  const ll = unproject({ zone, band, easting, northing });
  return Number.isFinite(ll[0]) && Number.isFinite(ll[1]) && Math.abs(ll[0]) <= 90 ? [ll[0], wrapLng(ll[1])] : null;
}
