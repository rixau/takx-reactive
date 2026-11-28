import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, it, expect } from 'vitest';
import { formatAs, formatMgrs, formatUtm, inverse, parseMgrs, parseUtm, utmZoneOf } from '../geo';
import { toUtmPoint } from '../geo/utm';

/**
 * Reference values from ATAK's own formatter, TAKX's native geodesics, GeographicLib, NGA GeoTrans and PROJ
 * (see `_about` in the fixture and docs/decisions/28-coordinates-in-typescript.md).
 */
interface RefPoint {
  lat: number;
  lng: number;
  tag: string;
  atak: {
    mgrs: string;
    utm: string;
    dd: string;
    dm: string;
    dms: string;
    fromMgrs: [number, number] | null;
    fromUtm: [number, number] | null;
  };
  geotransMgrs: string | null;
  exactUtm: { zone: number; easting: number; northing: number };
}
interface RefParse {
  kind: 'mgrs' | 'utm';
  input: string;
  atak: [number, number] | null | string;
  geotrans?: [number, number] | null;
}
interface RefDistance {
  from: [number, number];
  to: [number, number];
  tag: string;
  karney: { distance: number; bearing: number };
  takx: { distance: number; bearing: number };
}
const ref = JSON.parse(readFileSync(join(__dirname, 'fixtures', 'geo-reference.json'), 'utf8')) as {
  points: RefPoint[];
  parse: RefParse[];
  distances: RefDistance[];
};

const inUtm = (p: { lat: number }) => p.lat >= -80 && p.lat <= 84;
const metres = (a: [number, number], b: [number, number]) => inverse(a[0], a[1], b[0], b[1]).distance;
const LRM = '\u200e';
/** Longitudes compared modulo 360: ATAK's decoder can return -180.0000x where this returns 179.9999x. */
const lngDiff = (a: number, b: number) => Math.abs(((a - b + 540) % 360) - 180);
const compact = (s: string) => s.split(`${LRM} `).join('');

describe('reference data', () => {
  it('covers the cases the tests rely on', () => {
    expect(ref.points.length).toBeGreaterThan(200);
    expect(ref.points.filter(inUtm)).toHaveLength(ref.points.length);
    expect(ref.distances.length).toBeGreaterThan(70);
  });
});

describe('toMGRS / toUTM match ATAK digit for digit', () => {
  it.each(ref.points.map((p) => [p.tag, p] as const))('%s', (_tag, p) => {
    expect(formatMgrs(p.lat, p.lng)).toBe(p.atak.mgrs);
    expect(formatUtm(p.lat, p.lng)).toBe(p.atak.utm);
  });

  it("use ATAK's separators: U+200E before each space", () => {
    expect(formatMgrs(38.8977, -77.0365)).toBe(`18S${LRM} UJ${LRM} 23394${LRM} 07395`);
    expect(formatUtm(38.8977, -77.0365)).toBe(`18S${LRM} 323394${LRM} 4307395`);
    expect(formatMgrs(-61.4750241, -132.8932199)).toBe(`08E${LRM} PS${LRM} 12227${LRM} 82487`); // zone padded
  });
});

describe('MGRS agrees with NGA GeoTrans', () => {
  it("in zone, band and 100 km square everywhere; digits differ only by ATAK's 1 cm round-up", () => {
    let roundedUp = 0;
    for (const p of ref.points) {
      const ours = compact(formatMgrs(p.lat, p.lng));
      const nga = p.geotransMgrs!;
      expect(ours.slice(0, 5), p.tag).toBe(nga.slice(0, 5));
      const de = Number(ours.slice(5, 10)) - Number(nga.slice(5, 10));
      const dn = Number(ours.slice(10)) - Number(nga.slice(10));
      expect([0, 1], p.tag).toContain(de);
      expect([0, 1], p.tag).toContain(dn);
      if (de || dn) roundedUp++;
    }
    expect(roundedUp).toBeGreaterThan(0);
    expect(roundedUp).toBeLessThan(10);
  });
});

describe('UTM accuracy against an exact transverse Mercator (PROJ)', () => {
  it('is within 1 mm in standard zones and 5 cm in the widened Norway/Svalbard zones', () => {
    for (const p of ref.points) {
      const u = toUtmPoint(p.lat, p.lng)!;
      expect(u.zone, p.tag).toBe(p.exactUtm.zone);
      const lng0 = (u.zone - 1) * 6 - 177;
      const offCentre = Math.abs(((p.lng - lng0 + 540) % 360) - 180);
      const tol = offCentre > 3.0001 ? 0.05 : 0.001;
      expect(Math.abs(u.easting - p.exactUtm.easting), p.tag).toBeLessThan(tol);
      expect(Math.abs(u.northing - p.exactUtm.northing), p.tag).toBeLessThan(tol);
    }
  });
});

describe('zones and bands', () => {
  const zoneBand = (lat: number, lng: number) => formatUtm(lat, lng).slice(0, 3);

  it('Norway: 32V is widened west to 3°E, 31V ends at 3°E; zone 31 is normal in W', () => {
    expect(zoneBand(56.5, 3.5)).toBe('32V');
    expect(zoneBand(56.5, 2.999999)).toBe('31V');
    expect(zoneBand(63.999999, 3.5)).toBe('32V');
    expect(zoneBand(64, 3.5)).toBe('31W');
    expect(zoneBand(55.999999, 3.5)).toBe('31U');
    expect(zoneBand(60, 11.999999)).toBe('32V');
    expect(zoneBand(60, 12)).toBe('33V');
  });

  it('Svalbard: 31X, 33X, 35X, 37X only between 0°E and 42°E', () => {
    expect(zoneBand(79, 8.999999)).toBe('31X');
    expect(zoneBand(79, 9)).toBe('33X');
    expect(zoneBand(79, 20.999999)).toBe('33X');
    expect(zoneBand(79, 21)).toBe('35X');
    expect(zoneBand(79, 32.999999)).toBe('35X');
    expect(zoneBand(79, 33)).toBe('37X');
    expect(zoneBand(79, 41.999999)).toBe('37X');
    expect(zoneBand(79, 42)).toBe('38X');
    expect(zoneBand(79, -0.000001)).toBe('30X');
    expect(zoneBand(71.999999, 10)).toBe('32W');
    expect(zoneBand(72, 10)).toBe('33X');
  });

  it('every latitude band letter, C at 80°S to X up to and including 84°N', () => {
    const letters = 'CDEFGHJKLMNPQRSTUVWX';
    for (let i = 0; i < 20; i++) {
      const lat = -80 + i * 8 + 1;
      expect(formatUtm(lat, -75).charAt(2), `lat ${lat}`).toBe(letters[i]);
    }
    expect(zoneBand(-80, 20)).toBe('34C');
    expect(zoneBand(84, 20)).toBe('33X');
    expect(zoneBand(-0.000001, 33)).toBe('36M');
    expect(zoneBand(0, 33)).toBe('36N');
  });

  it('the antimeridian: 180° is zone 1 like -180° (as NGA GeoTrans), 179.999999° is zone 60', () => {
    expect(formatMgrs(45, 180)).toBe(formatMgrs(45, -180));
    expect(compact(formatMgrs(45, 180))).toBe('01TBK6355387329');
    expect(zoneBand(45, 179.999999)).toBe('60T');
    expect(zoneBand(-45, -179.999999)).toBe('01G');
  });

  it("the poles and UPS regions (beyond 84°N, 80°S) have no UTM/MGRS: '' and null", () => {
    for (const [lat, lng] of [
      [84.0000001, 20],
      [-80.0000001, 20],
      [90, 0],
      [-90, 0],
      [89.9, 135],
    ] as const) {
      expect(formatMgrs(lat, lng)).toBe('');
      expect(formatUtm(lat, lng)).toBe('');
      expect(utmZoneOf(lat, lng)).toBeNull();
      expect(formatAs(lat, lng, 'mgrs')).toBeNull();
    }
    // UPS strings (bands A, B, Y, Z) don't parse.
    expect(parseMgrs('ZCA2803073491')).toBeNull();
    expect(parseMgrs('BFY8064745821')).toBeNull();
  });

  it("invalid input: '' (ATAK's error value for toMGRS/toUTM)", () => {
    for (const [lat, lng] of [
      [NaN, 0],
      [0, NaN],
      [Infinity, 0],
      [91, 0],
      [0, 180.000001],
      [0, -181],
      ['38' as unknown as number, -77],
      [undefined as unknown as number, 0],
    ] as const) {
      expect(formatMgrs(lat, lng)).toBe('');
      expect(formatUtm(lat, lng)).toBe('');
      expect(formatAs(lat, lng, 'dd')).toBeNull();
    }
  });
});

describe('fromMGRS / fromUTM', () => {
  // ATAK decodes these to the wrong place (its parser re-zones 31V's centre into 32V, and splits a UTM
  // string's digits in half, so a northing shorter than the easting is misread).
  const atakWrong = (from: [number, number] | null, p: RefPoint) => !from || metres(from, [p.lat, p.lng]) > 2;

  it("round-trip ATAK's own strings to the south-west corner of the metre, as ATAK does", () => {
    let atakWrongMgrs = 0;
    let atakWrongUtm = 0;
    for (const p of ref.points) {
      const m = parseMgrs(p.atak.mgrs)!;
      const u = parseUtm(p.atak.utm)!;
      expect(m, p.tag).not.toBeNull();
      expect(u, p.tag).not.toBeNull();
      expect(metres(m, [p.lat, p.lng]), p.tag).toBeLessThan(1.5);
      expect(metres(u, [p.lat, p.lng]), p.tag).toBeLessThan(1.5);
      if (atakWrong(p.atak.fromMgrs, p)) atakWrongMgrs++;
      else {
        expect(m[0], p.tag).toBeCloseTo(p.atak.fromMgrs![0], 9);
        expect(lngDiff(m[1], p.atak.fromMgrs![1]), p.tag).toBeLessThan(5e-10);
      }
      if (atakWrong(p.atak.fromUtm, p)) atakWrongUtm++;
      else {
        expect(u[0], p.tag).toBeCloseTo(p.atak.fromUtm![0], 9);
        expect(lngDiff(u[1], p.atak.fromUtm![1]), p.tag).toBeLessThan(5e-10);
      }
    }
    // The ATAK bugs this fixes are in the data (31V narrowed; UTM near the equator).
    expect(atakWrongMgrs).toBe(1);
    expect(atakWrongUtm).toBeGreaterThan(0);
  });

  it('decode every precision like NGA GeoTrans (to 10 cm)', () => {
    const cases = ref.parse.filter((c) => c.kind === 'mgrs' && c.geotrans && /^\d{1,2}[A-Z]{3}(\d\d)*$/.test(c.input));
    expect(cases.length).toBeGreaterThan(200);
    const precisions = new Set<number>();
    for (const c of cases) {
      const ll = parseMgrs(c.input);
      expect(ll, c.input).not.toBeNull();
      // GeoTrans (through the Python mgrs package) returns the centre of the square; ATAK and this return its
      // south-west corner. Compare the centre: the same reference with 5 then 0s appended to each number.
      const head = c.input.match(/^\d+[A-Z]{3}/)![0];
      const nums = c.input.slice(head.length);
      const k = nums.length / 2;
      const centre = (d: string) => (d + '5').padEnd(5, '0').slice(0, 5);
      // Grid metres vs ground metres: UTM scale is 0.9996 to about 1.001 inside a zone.
      const halfDiagonal = ((Math.pow(10, 5 - k) * Math.SQRT2) / 2) * 1.002;
      if (k === 5) {
        expect(metres(ll!, c.geotrans!), c.input).toBeLessThan(halfDiagonal + 0.1);
      } else {
        // A square at a band edge can have its centre in the next band (then the centred reference is invalid).
        const centred = parseMgrs(head + centre(nums.slice(0, k)) + centre(nums.slice(k)));
        if (centred) expect(metres(centred, c.geotrans!), c.input).toBeLessThan(0.1);
        else expect(metres(ll!, c.geotrans!), c.input).toBeLessThan(halfDiagonal + 0.1);
      }
      precisions.add(c.input.replace(/^\d+[A-Z]{3}/, '').length / 2);
    }
    expect([...precisions].sort()).toEqual([0, 1, 2, 3, 4, 5]);
  });

  it('accept spacing, U+200E marks and lower case', () => {
    const expected = parseMgrs('18SUJ2339407395')!;
    for (const s of [
      '18S UJ 23394 07395',
      ' 18S UJ 23394 07395 ',
      `18S${LRM} UJ${LRM} 23394${LRM} 07395`,
      '18suj2339407395',
      '18SUJ 2339407395',
    ]) {
      expect(parseMgrs(s), s).toEqual(expected);
    }
    expect(parseMgrs('8SUJ2339407395')).toEqual(parseMgrs('08SUJ2339407395'));
    const utm = parseUtm('18S 323394 4307395')!;
    for (const s of [`18S${LRM} 323394${LRM} 4307395`, '18S 323394mE 4307395mN', '18S3233944307395', '18s 323394 4307395']) {
      expect(parseUtm(s), s).toEqual(utm);
    }
    expect(utm[0]).toBeCloseTo(38.897694232488504, 9);
    expect(utm[1]).toBeCloseTo(-77.03650325314258, 9);
  });

  it('return null for anything that is not a valid grid reference (where ATAK returns a wrong point or throws)', () => {
    const invalidMgrs = [
      'garbage',
      '',
      '18',
      '18S',
      '18SU',
      '18SUJ123', // odd number of digits
      '18SUJ2339407395X',
      '00SUJ2339407395', // zone 0
      '61SUJ2339407395', // zone 61
      '18IUJ2339407395', // band I
      '18SIJ2339407395', // column I
      '18SUO2339407395', // row O
      '18SUW2339407395', // row W doesn't exist
      '18SAJ2339407395', // column A belongs to zones 1, 4, 7, ...
      '32XNM0000000000', // 32X isn't used
      '18SUJ2339a07395',
      '18SUJ233940739512', // more than 1 m precision
      '18SUA0000000000', // row A is 1000+ km outside band S
      null as unknown as string,
      42 as unknown as string,
    ];
    for (const s of invalidMgrs) expect(parseMgrs(s), String(s)).toBeNull();
    const invalidUtm = [
      'garbage',
      '',
      '18S',
      '18S 323394',
      '61S 323394 4307395',
      '00S 323394 4307395',
      '18I 323394 4307395',
      '18S -323394 4307395',
      '18S 323394 4307395 1',
      '18S 1323394 4307395',
      '18S 323394 10000001',
      null as unknown as string,
    ];
    for (const s of invalidUtm) expect(parseUtm(s), String(s)).toBeNull();
    // ATAK reads these as points (wrongly); the fixture records what it returned.
    for (const s of ['18SUJ123', '00SUJ2339407395', '61SUJ2339407395', '18SAJ2339407395', '32XNM0000000000']) {
      expect(Array.isArray(ref.parse.find((c) => c.input === s)?.atak), s).toBe(true);
    }
  });

  it('decode 31V correctly (ATAK puts it 600 km away) and the squares at band edges', () => {
    const p = parseMgrs('31VDC9999961730')!;
    expect(metres(p, [56.5, 2.999999])).toBeLessThan(1.5);
    // A square straddling the S/T band edge, given with band S and with band T.
    const edge = compact(formatMgrs(40.0000001, -77));
    expect(edge.slice(0, 3)).toBe('18T');
    expect(metres(parseMgrs(edge)!, [40.0000001, -77])).toBeLessThan(1.5);
    const below = compact(formatMgrs(39.9999999, -77));
    expect(below.slice(0, 3)).toBe('18S');
    expect(metres(parseMgrs(below)!, [39.9999999, -77])).toBeLessThan(1.5);
  });

  it('return longitudes in [-180, 180] near the antimeridian (ATAK returns values past ±180)', () => {
    const near = parseMgrs(formatMgrs(0, -179.999999))!;
    expect(near[1]).toBeGreaterThanOrEqual(-180);
    expect(near[1]).toBeLessThanOrEqual(180);
    expect(metres(near, [0, -179.999999])).toBeLessThan(1.5);
    expect(formatMgrs(near[0], near[1])).not.toBe(''); // the SDK accepts its own output
    const nearUtm = parseUtm(formatUtm(0, -179.999999))!;
    expect(Math.abs(nearUtm[1])).toBeLessThanOrEqual(180);
    expect(formatUtm(nearUtm[0], nearUtm[1])).not.toBe('');
    // Whole squares of zone 1 west of -180 and of zone 60 east of 180.
    const far = parseMgrs('01CAN')!;
    expect(far[1]).toBeCloseTo(-195.5799 + 360, 3);
    expect(parseMgrs('01NAA')![1]).toBeCloseTo(-180.5923 + 360, 3);
    expect(parseUtm('60N 900000 0')![1]).toBeCloseTo(180.5923 - 360, 3);
    // ATAK's own decode of this fixture string is past -180 too; the place is the same.
    const atak = ref.parse.find((c) => c.input.startsWith('01TBK68'));
    expect(Array.isArray(atak?.atak) && (atak!.atak as number[])[1]! < -180).toBe(true);
    const ours = parseMgrs(atak!.input)!;
    expect(lngDiff(ours[1], (atak!.atak as number[])[1]!)).toBeLessThan(1e-9);
    expect(ours[1]).toBeGreaterThan(0);
  });

  it('round-trip across the whole UTM area', () => {
    for (let lat = -80; lat <= 84; lat += 3.7) {
      for (let lng = -180; lng < 180; lng += 7.3) {
        const m = parseMgrs(formatMgrs(lat, lng));
        const u = parseUtm(formatUtm(lat, lng));
        expect(metres(m!, [lat, lng]), `${lat},${lng}`).toBeLessThan(1.5);
        expect(metres(u!, [lat, lng]), `${lat},${lng}`).toBeLessThan(1.5);
      }
    }
  });
});

describe('DD, DM and DMS match ATAK', () => {
  it.each(ref.points.map((p) => [p.tag, p] as const))('%s', (_tag, p) => {
    expect(formatAs(p.lat, p.lng, 'dd')).toBe(p.atak.dd);
    expect(formatAs(p.lat, p.lng, 'dm')).toBe(p.atak.dm);
    expect(formatAs(p.lat, p.lng, 'dms')).toBe(p.atak.dms);
  });

  it('write the hemisphere for values between -1 and 0 (older ATAK wrote W 0° 27\' as E in DMS)', () => {
    expect(formatAs(51.47, -0.4543, 'dms')).toBe(
      `N${LRM} 51\u00b0${LRM} 28'${LRM} 12.00"${LRM} ${LRM} W${LRM} 0\u00b0${LRM} 27'${LRM} 15.48"`,
    );
    expect(formatAs(-0.0001, -0.0001, 'dms')!.startsWith(`S${LRM} 0\u00b0`)).toBe(true);
  });

  it('round half up on the exact binary value, keep 60.00 seconds as ATAK does, sign -0', () => {
    expect(formatAs(12.5, -45.125, 'dd')).toBe(`N${LRM} 12.50000°${LRM} ${LRM} W${LRM} 45.12500°`);
    expect(formatAs(-12.345675, 98.765435, 'dd')).toBe(`S${LRM} 12.34567°${LRM} ${LRM} E${LRM} 98.76543°`);
    expect(formatAs(38.99999999, 0, 'dms')!.startsWith(`N${LRM} 38°${LRM} 59'${LRM} 60.00"`)).toBe(true);
    expect(formatAs(-0, 0, 'dd')!.startsWith(`S${LRM} 0.00000`)).toBe(true);
    expect(formatAs(0.000004, -0.000004, 'dd')).toBe(`N${LRM} 0.00000°${LRM} ${LRM} W${LRM} 0.00000°`);
  });
});

describe('distance and bearing (Karney on WGS84)', () => {
  it.each(ref.distances.map((d) => [`${d.tag} ${d.from} -> ${d.to}`, d] as const))('%s', (_name, d) => {
    const r = inverse(d.from[0], d.from[1], d.to[0], d.to[1]);
    expect(Math.abs(r.distance - d.karney.distance)).toBeLessThan(1e-6);
    if (d.karney.distance > 0) {
      const db = Math.abs(((r.bearing - d.karney.bearing + 540) % 360) - 180);
      expect(db).toBeLessThan(1e-9);
    }
    expect(r.bearing).toBeGreaterThanOrEqual(0);
    expect(r.bearing).toBeLessThan(360);
  });

  it("matches TAKX's native GeoCalculations to 1 mm except near antipodes, where TAKX (Vincenty) is wrong", () => {
    let takxWrong = 0;
    for (const d of ref.distances) {
      const r = inverse(d.from[0], d.from[1], d.to[0], d.to[1]);
      const dist = Math.abs(r.distance - d.takx.distance);
      if (dist > 1e-3) {
        takxWrong++;
        // Only for (nearly) antipodal pairs, and there Karney is the reference.
        expect(d.karney.distance, d.tag).toBeGreaterThan(19_900_000);
        expect(Math.abs(d.takx.distance - d.karney.distance), d.tag).toBeGreaterThan(1);
        continue;
      }
      if (d.karney.distance > 0) {
        const db = Math.abs(((r.bearing - d.takx.bearing + 540) % 360) - 180);
        expect(db, d.tag).toBeLessThan(1e-6);
      }
    }
    expect(takxWrong).toBeGreaterThan(0);
    expect(takxWrong).toBeLessThan(6);
  });

  it('known values', () => {
    // BHV-GE-31: about 111 km due north.
    const north = inverse(38, -77, 39, -77);
    expect(north.distance).toBeCloseTo(111005.9656, 3);
    expect(north.bearing).toBe(0);
    expect(inverse(0, 0, 0, 1)).toEqual({ distance: expect.closeTo(111319.4908, 3), bearing: 90 });
    expect(inverse(0, 0, 0, -1).bearing).toBe(270);
    expect(inverse(1, 0, 0, 0).bearing).toBe(180);
    // Across the antimeridian, eastward.
    const am = inverse(0, 179.5, 0, -179.5);
    expect(am.distance).toBeCloseTo(111319.4908, 3);
    expect(am.bearing).toBe(90);
    // Half the meridian ellipse, pole to pole.
    expect(inverse(90, 0, -90, 0).distance).toBeCloseTo(20003931.4586, 3);
    // Equatorial antipodes: the shortest path goes over a pole.
    expect(inverse(0, 0, 0, 180).distance).toBeCloseTo(20003931.4586, 3);
    // Coincident points: 0 m, bearing 0 (as TAKX).
    expect(inverse(52.2, 0.12, 52.2, 0.12)).toEqual({ distance: 0, bearing: 0 });
  });
});
