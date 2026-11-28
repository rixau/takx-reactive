// MGRS on WGS84 (UTM regions only), matching ATAK's formatter (com.atakmap.coremap.maps.coords.MGRSPoint) digit
// for digit: the AA lettering scheme of NGA.SIG.0012, 1 m precision, and ATAK's rounding (the 1 m digits are
// floor(x + 0.01), so a value a centimetre short of the next metre reads as that metre).
import {
  LAT_BANDS,
  SEP,
  normalizeInput,
  project,
  toUtmPoint,
  unproject,
  wrapLng,
  zoneDescriptor,
  type UtmPoint,
} from './utm';

/** 100 km column letters (24, no I or O); each zone uses a set of 8 depending on (zone - 1) % 3. */
const COLUMNS = 'ABCDEFGHJKLMNPQRSTUVWXYZ';
/** 100 km row letters (20, no I or O); even zones start 5 letters later (F). */
const ROWS = 'ABCDEFGHJKLMNPQRSTUV';
const GRID = 100000;

interface MgrsParts {
  column: number;
  row: number;
  easting: number;
  northing: number;
}

/** The 100 km square and the offsets inside it, as ATAK's MGRSPoint.calcMGRSFromUTM computes them. */
function gridOf(p: UtmPoint): MgrsParts {
  const rowOffset = p.zone % 2 === 0 ? 5 : 0;
  let row: number;
  let northing: number;
  if (p.band < 10) {
    const n = p.northing - 10000000;
    const q = Math.floor(n / GRID);
    row = (rowOffset + q) % 20;
    if (row < 0) row += 20;
    northing = n - q * GRID;
  } else {
    row = (Math.trunc(p.northing / GRID) + rowOffset) % 20;
    northing = p.northing % GRID;
  }
  const set = (p.zone - 1) % 3;
  const columnBase = set === 1 ? 12 : set === 2 ? 20 : 4;
  const e = p.easting - 500000;
  const q = Math.floor(e / GRID);
  let column = columnBase + q;
  if (row < 0 || row > 19) row = 0;
  if (column < 0 || column > 23) column = 0;
  return { column, row, easting: e - q * GRID, northing };
}

function digits(v: number): string {
  const m = Math.floor(v + 0.01);
  return m >= GRID ? '99999' : String(m).padStart(5, '0');
}

/**
 * ATAK's MGRS string: zone and band, 100 km square, easting, northing (1 m), each space preceded by U+200E,
 * e.g. `18S\u200e UJ\u200e 23394\u200e 07395`. Empty string where there is no MGRS-in-UTM coordinate (the UPS
 * regions north of 84°N and south of 80°S) or for invalid input.
 */
export function formatMgrs(lat: number, lng: number): string {
  const p = toUtmPoint(lat, lng);
  if (!p) return '';
  const g = gridOf(p);
  return (
    `${zoneDescriptor(p.zone, p.band)}${SEP}${COLUMNS.charAt(g.column)}${ROWS.charAt(g.row)}` +
    `${SEP}${digits(g.easting)}${SEP}${digits(g.northing)}`
  );
}

const MGRS = /^(\d{1,2})([A-Z])([A-Z])([A-Z])(\d{0,10})$/;

/**
 * Parses an MGRS string (any precision from 100 km to 1 m, with or without spaces and ATAK's U+200E marks,
 * any case) to the south-west corner of the square it names, as ATAK does. Returns [lat, lng], or null for a
 * malformed string, a zone, band or letter that doesn't exist, or a square outside its latitude band.
 */
export function parseMgrs(input: string): [number, number] | null {
  if (typeof input !== 'string') return null;
  const m = MGRS.exec(normalizeInput(input).replace(/\s+/g, ''));
  if (!m) return null;
  const zone = Number(m[1]);
  const band = LAT_BANDS.indexOf(m[2]!);
  const columnIndex = COLUMNS.indexOf(m[3]!);
  const rowIndex = ROWS.indexOf(m[4]!);
  const numbers = m[5]!;
  if (zone < 1 || zone > 60 || band < 0 || columnIndex < 0 || rowIndex < 0 || numbers.length % 2 !== 0) return null;
  if (band === 19 && (zone === 32 || zone === 34 || zone === 36)) return null; // not used in Svalbard

  const set = (zone - 1) % 3;
  const column = columnIndex - set * 8;
  if (column < 0 || column > 7) return null; // letter from another zone's column set

  const precision = numbers.length / 2;
  const scale = Math.pow(10, 5 - precision);
  const de = precision ? Number(numbers.slice(0, precision)) * scale : 0;
  const dn = precision ? Number(numbers.slice(precision)) * scale : 0;
  const easting = (column + 1) * GRID + de;

  // Pick the 100 km row nearest the band's centre, as ATAK does (the row letters repeat every 2000 km, and a
  // band is at most 1330 km tall). The centre is projected into the given zone, not re-zoned: ATAK re-zones
  // it, which puts 31V's centre in 32V and decodes 31V squares about 600 km away.
  const south = band * 8 - 80;
  const north = band === 19 ? 84 : south + 8;
  const centre = project((south + north) / 2, (zone - 1) * 6 - 180 + 3, zone, band);
  const centreRow = gridOf(centre).row;
  let dy = rowIndex - centreRow;
  if (dy < -9) dy += 20;
  else if (dy > 10) dy -= 20;
  const northing = Math.floor(centre.northing / GRID) * GRID + dy * GRID + dn;
  if (northing < 0 || northing > 10000000) return null;

  const [lat, lng] = unproject({ zone, band, easting, northing });
  // The square must overlap its band (a wrong row letter lands it in another band). Grid north isn't true north
  // away from the central meridian, so check the latitude of all four corners.
  const corners = [lat];
  for (const [de2, dn2] of [[scale, 0], [0, scale], [scale, scale]] as const) {
    corners.push(unproject({ zone, band, easting: easting + de2, northing: northing + dn2 })[0]);
  }
  if (!(Math.max(...corners) > south - 1e-9 && Math.min(...corners) < north + 1e-9)) return null;
  return [lat, wrapLng(lng)];
}
