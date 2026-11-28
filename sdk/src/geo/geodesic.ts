// Geodesic distance and initial azimuth on the WGS84 ellipsoid: the inverse problem by Karney's method,
// "Algorithms for geodesics", J. Geodesy 87, 43-55 (2013), https://doi.org/10.1007/s00190-012-0578-z.
// Accurate to about 15 nm everywhere, including nearly antipodal points (where Vincenty's method, which TAKX's
// native GeoCalculations uses, fails to converge and returns wrong values).
//
// A trimmed TypeScript port of the inverse solution in GeographicLib's geodesic.js (series order 6; only what
// distance and azimuth need: no area, no direct problem).
//
//   (Licence notice below, kept in the built bundle as a legal comment.)

/*!
 * @takx-reactive/sdk geodesic inverse: a port of part of GeographicLib's geodesic.js.
 * Copyright (c) Charles Karney (2011-2022) <karney@alum.mit.edu> and licensed under the MIT/X11 License.
 * https://geographiclib.sourceforge.io/
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without
 * limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the
 * Software, and to permit persons to whom the Software is furnished to do so, subject to the following
 * conditions: The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software. THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS
 * OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE
 * AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR
 * OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

const WGS84_A = 6378137;
const WGS84_F = 1 / 298.257223563;

const ORDER = 6;
const DIGITS = 53;
const EPSILON = Math.pow(0.5, DIGITS - 1);
const DEGREE = Math.PI / 180;
const TINY = Math.sqrt(Number.MIN_VALUE / Number.EPSILON);
const MAXIT1 = 20;
const MAXIT2 = MAXIT1 + DIGITS + 10;
const TOL0 = EPSILON;
const TOL1 = 200 * TOL0;
const TOL2 = Math.sqrt(TOL0);
const TOLB = TOL0;
const XTHRESH = 1000 * TOL2;

const sq = (x: number) => x * x;
// Math.hypot gives slightly different (worse) results here; GeographicLib uses the plain formula.
const hypot = (x: number, y: number) => Math.sqrt(x * x + y * y);

function copysign(x: number, y: number): number {
  return Math.abs(x) * (y < 0 || (y === 0 && 1 / y < 0) ? -1 : 1);
}

function polyval(n: number, p: readonly number[], s: number, x: number): number {
  let y = n < 0 ? 0 : p[s++]!;
  while (--n >= 0) y = y * x + p[s++]!;
  return y;
}

function sum(u: number, v: number): { s: number; t: number } {
  const s = u + v;
  let up = s - v;
  let vpp = s - up;
  up -= u;
  vpp -= v;
  const t = s ? 0 - (up + vpp) : s;
  return { s, t };
}

function angRound(x: number): number {
  const z = 1 / 16;
  let y = Math.abs(x);
  y = y < z ? z - (z - y) : y;
  return copysign(y, x);
}

function remainder(x: number, y: number): number {
  x %= y;
  return x < -y / 2 ? x + y : x < y / 2 ? x : x - y;
}

function angDiff(x: number, y: number): { d: number; e: number } {
  let r = sum(remainder(-x, 360), remainder(y, 360));
  r = sum(remainder(r.s, 360), r.t);
  let d = r.s;
  const e = r.t;
  if (d === 0 || Math.abs(d) === 180) d = copysign(d, e === 0 ? y - x : -e);
  return { d, e };
}

function sincosReduced(d: number, q: number, x: number): { s: number; c: number } {
  const r = d * DEGREE;
  let s = Math.sin(r);
  let c = Math.cos(r);
  if (Math.abs(d) === 45) {
    c = Math.sqrt(0.5);
    s = copysign(c, r);
  } else if (Math.abs(d) === 30) {
    c = Math.sqrt(0.75);
    s = copysign(0.5, r);
  }
  let sinx: number;
  let cosx: number;
  switch (q & 3) {
    case 0:
      sinx = s;
      cosx = c;
      break;
    case 1:
      sinx = c;
      cosx = -s;
      break;
    case 2:
      sinx = -s;
      cosx = -c;
      break;
    default:
      sinx = -c;
      cosx = s;
      break;
  }
  cosx += 0;
  if (sinx === 0) sinx = copysign(sinx, x);
  return { s: sinx, c: cosx };
}

/** sin and cos of an angle in degrees, reducing the argument exactly first. */
function sincosd(x: number): { s: number; c: number } {
  let d = x % 360;
  const q = Math.round(d / 90);
  d -= 90 * q;
  return sincosReduced(d, q, x);
}

/** sin and cos of x + t (degrees; t a small correction). */
function sincosde(x: number, t: number): { s: number; c: number } {
  let d = x % 360;
  const q = Math.round(d / 90);
  d = angRound(d - 90 * q + t);
  return sincosReduced(d, q, x + t);
}

function atan2d(y: number, x: number): number {
  let q = 0;
  if (Math.abs(y) > Math.abs(x)) {
    [y, x] = [x, y];
    q = 2;
  }
  if (copysign(1, x) < 0) {
    x = -x;
    ++q;
  }
  let ang = Math.atan2(y, x) / DEGREE;
  switch (q) {
    case 1:
      ang = copysign(180, y) - ang;
      break;
    case 2:
      ang = 90 - ang;
      break;
    case 3:
      ang = -90 + ang;
      break;
  }
  return ang;
}

/** Clenshaw summation of a sine series sum(c[i] * sin(2 i x), i = 1..n). c[0] is unused. */
function sinSeries(sinx: number, cosx: number, c: readonly number[]): number {
  let k = c.length;
  let n = k - 1;
  const ar = 2 * (cosx - sinx) * (cosx + sinx);
  let y0 = n & 1 ? c[--k]! : 0;
  let y1 = 0;
  n = Math.floor(n / 2);
  while (n--) {
    y1 = ar * y0 - y1 + c[--k]!;
    y0 = ar * y1 - y0 + c[--k]!;
  }
  return 2 * sinx * cosx * y0;
}

function astroid(x: number, y: number): number {
  const p = sq(x);
  const q = sq(y);
  const r = (p + q - 1) / 6;
  if (q === 0 && r <= 0) return 0;
  const S = (p * q) / 4;
  const r2 = sq(r);
  const r3 = r * r2;
  const disc = S * (S + 2 * r3);
  let u = r;
  if (disc >= 0) {
    let T3 = S + r3;
    T3 += T3 < 0 ? -Math.sqrt(disc) : Math.sqrt(disc);
    const T = Math.cbrt(T3);
    u += T + (T !== 0 ? r2 / T : 0);
  } else {
    const ang = Math.atan2(Math.sqrt(-disc), -(S + r3));
    u += 2 * r * Math.cos(ang / 3);
  }
  const v = Math.sqrt(sq(u) + q);
  const uv = u < 0 ? q / (v - u) : u + v;
  const w = (uv - q) / (2 * v);
  return uv / (Math.sqrt(uv + sq(w)) + w);
}

const A1M1F_COEFF = [1, 4, 64, 0, 256];
const C1F_COEFF = [-1, 6, -16, 32, -9, 64, -128, 2048, 9, -16, 768, 3, -5, 512, -7, 1280, -7, 2048];
const A2M1F_COEFF = [-11, -28, -192, 0, 256];
const C2F_COEFF = [1, 2, 16, 32, 35, 64, 384, 2048, 15, 80, 768, 7, 35, 512, 63, 1280, 77, 2048];
const A3_COEFF = [-3, 128, -2, -3, 64, -1, -3, -1, 16, 3, -1, -2, 8, 1, -1, 2, 1, 1];
const C3_COEFF = [
  3, 128, 2, 5, 128, -1, 3, 3, 64, -1, 0, 1, 8, -1, 1, 4, 5, 256, 1, 3, 128, -3, -2, 3, 64, 1, -3, 2, 32, 7, 512, -10, 9,
  384, 5, -9, 5, 192, 7, 512, -14, 7, 512, 21, 2560,
];

/** (1 - eps) A1 - 1 */
function a1m1f(eps: number): number {
  const p = Math.floor(ORDER / 2);
  const t = polyval(p, A1M1F_COEFF, 0, sq(eps)) / A1M1F_COEFF[p + 1]!;
  return (t + eps) / (1 - eps);
}

/** (1 + eps) A2 - 1 */
function a2m1f(eps: number): number {
  const p = Math.floor(ORDER / 2);
  const t = polyval(p, A2M1F_COEFF, 0, sq(eps)) / A2M1F_COEFF[p + 1]!;
  return (t - eps) / (1 + eps);
}

function cSeries(coeff: readonly number[], eps: number, c: number[]): void {
  const eps2 = sq(eps);
  let d = eps;
  let o = 0;
  for (let l = 1; l <= ORDER; ++l) {
    const p = Math.floor((ORDER - l) / 2);
    c[l] = (d * polyval(p, coeff, o, eps2)) / coeff[o + p + 1]!;
    o += p + 2;
    d *= eps;
  }
}

class Geodesic {
  private readonly f: number;
  private readonly f1: number;
  private readonly ep2: number;
  private readonly n: number;
  private readonly b: number;
  private readonly a: number;
  private readonly etol2: number;
  private readonly a3x: number[] = [];
  private readonly c3x: number[] = [];

  constructor(a: number, f: number) {
    this.a = a;
    this.f = f;
    this.f1 = 1 - f;
    const e2 = f * (2 - f);
    this.ep2 = e2 / sq(this.f1);
    this.n = f / (2 - f);
    this.b = a * this.f1;
    this.etol2 = (0.1 * TOL2) / Math.sqrt((Math.max(0.001, Math.abs(f)) * Math.min(1, 1 - f / 2)) / 2);
    let o = 0;
    for (let j = ORDER - 1; j >= 0; --j) {
      const p = Math.min(ORDER - j - 1, j);
      this.a3x.push(polyval(p, A3_COEFF, o, this.n) / A3_COEFF[o + p + 1]!);
      o += p + 2;
    }
    o = 0;
    for (let l = 1; l < ORDER; ++l) {
      for (let j = ORDER - 1; j >= l; --j) {
        const p = Math.min(ORDER - j - 1, j);
        this.c3x.push(polyval(p, C3_COEFF, o, this.n) / C3_COEFF[o + p + 1]!);
        o += p + 2;
      }
    }
  }

  private a3f(eps: number): number {
    return polyval(this.a3x.length - 1, this.a3x, 0, eps);
  }

  private c3f(eps: number, c: number[]): void {
    let mult = 1;
    let o = 0;
    for (let l = 1; l < ORDER; ++l) {
      const p = ORDER - l - 1;
      mult *= eps;
      c[l] = mult * polyval(p, this.c3x, o, eps);
      o += p + 1;
    }
  }

  /** s12b = distance / b; m12b = reduced length / b; m0. */
  private lengths(
    eps: number,
    sig12: number,
    ssig1: number,
    csig1: number,
    dn1: number,
    ssig2: number,
    csig2: number,
    dn2: number,
    withDistance: boolean,
  ): { s12b: number; m12b: number; m0: number } {
    const C1a: number[] = new Array(ORDER + 1).fill(0);
    const C2a: number[] = new Array(ORDER + 1).fill(0);
    let A1 = a1m1f(eps);
    cSeries(C1F_COEFF, eps, C1a);
    let A2 = a2m1f(eps);
    cSeries(C2F_COEFF, eps, C2a);
    const m0x = A1 - A2;
    A2 = 1 + A2;
    A1 = 1 + A1;
    let s12b = NaN;
    let J12: number;
    if (withDistance) {
      const B1 = sinSeries(ssig2, csig2, C1a) - sinSeries(ssig1, csig1, C1a);
      s12b = A1 * (sig12 + B1);
      const B2 = sinSeries(ssig2, csig2, C2a) - sinSeries(ssig1, csig1, C2a);
      J12 = m0x * sig12 + (A1 * B1 - A2 * B2);
    } else {
      for (let l = 1; l <= ORDER; ++l) C2a[l] = A1 * C1a[l]! - A2 * C2a[l]!;
      J12 = m0x * sig12 + (sinSeries(ssig2, csig2, C2a) - sinSeries(ssig1, csig1, C2a));
    }
    const m12b = dn2 * (csig1 * ssig2) - dn1 * (ssig1 * csig2) - csig1 * csig2 * J12;
    return { s12b, m12b, m0: m0x };
  }

  private inverseStart(
    sbet1: number,
    cbet1: number,
    sbet2: number,
    cbet2: number,
    lam12: number,
    slam12: number,
    clam12: number,
  ): { sig12: number; salp1: number; calp1: number; salp2: number; calp2: number; dnm: number } {
    let sig12 = -1;
    let salp2 = NaN;
    let calp2 = NaN;
    let dnm = NaN;
    const sbet12 = sbet2 * cbet1 - cbet2 * sbet1;
    const cbet12 = cbet2 * cbet1 + sbet2 * sbet1;
    let sbet12a = sbet2 * cbet1;
    sbet12a += cbet2 * sbet1;
    const shortline = cbet12 >= 0 && sbet12 < 0.5 && cbet2 * lam12 < 0.5;
    let somg12: number;
    let comg12: number;
    if (shortline) {
      let sbetm2 = sq(sbet1 + sbet2);
      sbetm2 /= sbetm2 + sq(cbet1 + cbet2);
      dnm = Math.sqrt(1 + this.ep2 * sbetm2);
      const omg12 = lam12 / (this.f1 * dnm);
      somg12 = Math.sin(omg12);
      comg12 = Math.cos(omg12);
    } else {
      somg12 = slam12;
      comg12 = clam12;
    }
    let salp1 = cbet2 * somg12;
    let calp1 =
      comg12 >= 0
        ? sbet12 + (cbet2 * sbet1 * sq(somg12)) / (1 + comg12)
        : sbet12a - (cbet2 * sbet1 * sq(somg12)) / (1 - comg12);
    const ssig12 = hypot(salp1, calp1);
    const csig12 = sbet1 * sbet2 + cbet1 * cbet2 * comg12;
    if (shortline && ssig12 < this.etol2) {
      salp2 = cbet1 * somg12;
      calp2 = sbet12 - cbet1 * sbet2 * (comg12 >= 0 ? sq(somg12) / (1 + comg12) : 1 - comg12);
      const t = hypot(salp2, calp2);
      salp2 /= t;
      calp2 /= t;
      sig12 = Math.atan2(ssig12, csig12);
    } else if (Math.abs(this.n) > 0.1 || csig12 >= 0 || ssig12 >= 6 * Math.abs(this.n) * Math.PI * sq(cbet1)) {
      // zeroth-order spherical approximation is OK
    } else {
      // Nearly antipodal: scale to the astroid problem (f > 0 for WGS84).
      const lam12x = Math.atan2(-slam12, -clam12);
      const k2 = sq(sbet1) * this.ep2;
      const eps = k2 / (2 * (1 + Math.sqrt(1 + k2)) + k2);
      const lamscale = this.f * cbet1 * this.a3f(eps) * Math.PI;
      const betscale = lamscale * cbet1;
      const x = lam12x / lamscale;
      const y = sbet12a / betscale;
      if (y > -TOL1 && x > -1 - XTHRESH) {
        salp1 = Math.min(1, -x);
        calp1 = -Math.sqrt(1 - sq(salp1));
      } else {
        const k = astroid(x, y);
        const omg12a = lamscale * ((-x * k) / (1 + k));
        somg12 = Math.sin(omg12a);
        comg12 = -Math.cos(omg12a);
        salp1 = cbet2 * somg12;
        calp1 = sbet12a - (cbet2 * sbet1 * sq(somg12)) / (1 - comg12);
      }
    }
    if (!(salp1 <= 0)) {
      const t = hypot(salp1, calp1);
      salp1 /= t;
      calp1 /= t;
    } else {
      salp1 = 1;
      calp1 = 0;
    }
    return { sig12, salp1, calp1, salp2, calp2, dnm };
  }

  private lambda12(
    sbet1: number,
    cbet1: number,
    dn1: number,
    sbet2: number,
    cbet2: number,
    dn2: number,
    salp1: number,
    calp1: number,
    slam120: number,
    clam120: number,
    diffp: boolean,
  ) {
    if (sbet1 === 0 && calp1 === 0) calp1 = -TINY;
    const salp0 = salp1 * cbet1;
    const calp0 = hypot(calp1, salp1 * sbet1);
    let ssig1 = sbet1;
    const somg1 = salp0 * sbet1;
    let csig1 = calp1 * cbet1;
    const comg1 = csig1;
    let t = hypot(ssig1, csig1);
    ssig1 /= t;
    csig1 /= t;
    const salp2 = cbet2 !== cbet1 ? salp0 / cbet2 : salp1;
    const calp2 =
      cbet2 !== cbet1 || Math.abs(sbet2) !== -sbet1
        ? Math.sqrt(
            sq(calp1 * cbet1) + (cbet1 < -sbet1 ? (cbet2 - cbet1) * (cbet1 + cbet2) : (sbet1 - sbet2) * (sbet1 + sbet2)),
          ) / cbet2
        : Math.abs(calp1);
    let ssig2 = sbet2;
    const somg2 = salp0 * sbet2;
    let csig2 = calp2 * cbet2;
    const comg2 = csig2;
    t = hypot(ssig2, csig2);
    ssig2 /= t;
    csig2 /= t;
    const sig12 = Math.atan2(Math.max(0, csig1 * ssig2 - ssig1 * csig2), csig1 * csig2 + ssig1 * ssig2);
    const somg12 = Math.max(0, comg1 * somg2 - somg1 * comg2);
    const comg12 = comg1 * comg2 + somg1 * somg2;
    const eta = Math.atan2(somg12 * clam120 - comg12 * slam120, comg12 * clam120 + somg12 * slam120);
    const k2 = sq(calp0) * this.ep2;
    const eps = k2 / (2 * (1 + Math.sqrt(1 + k2)) + k2);
    const C3a: number[] = new Array(ORDER).fill(0);
    this.c3f(eps, C3a);
    const B312 = sinSeries(ssig2, csig2, C3a) - sinSeries(ssig1, csig1, C3a);
    const domg12 = -this.f * this.a3f(eps) * salp0 * (sig12 + B312);
    const lam12 = eta + domg12;
    let dlam12 = NaN;
    if (diffp) {
      if (calp2 === 0) dlam12 = (-2 * this.f1 * dn1) / sbet1;
      else {
        dlam12 = this.lengths(eps, sig12, ssig1, csig1, dn1, ssig2, csig2, dn2, false).m12b;
        dlam12 *= this.f1 / (calp2 * cbet2);
      }
    }
    return { lam12, salp2, calp2, sig12, ssig1, csig1, ssig2, csig2, eps, dlam12 };
  }

  /** Distance (m) and initial azimuth (degrees, -180..180] from point 1 to point 2. */
  inverse(lat1: number, lon1: number, lat2: number, lon2: number): { s12: number; azi1: number } {
    lat1 = angRound(lat1);
    lat2 = angRound(lat2);
    const diff = angDiff(lon1, lon2);
    let lon12 = diff.d;
    let lon12s = diff.e;
    let lonsign = copysign(1, lon12);
    lon12 *= lonsign;
    lon12s *= lonsign;
    const lam12 = lon12 * DEGREE;
    let t = sincosde(lon12, lon12s);
    const slam12 = t.s;
    const clam12 = t.c;
    lon12s = 180 - lon12 - lon12s;

    const swapp = Math.abs(lat1) < Math.abs(lat2) || isNaN(lat2) ? -1 : 1;
    if (swapp < 0) {
      lonsign *= -1;
      [lat2, lat1] = [lat1, lat2];
    }
    const latsign = copysign(1, -lat1);
    lat1 *= latsign;
    lat2 *= latsign;

    t = sincosd(lat1);
    let sbet1 = this.f1 * t.s;
    let cbet1 = t.c;
    let h = hypot(sbet1, cbet1);
    sbet1 /= h;
    cbet1 /= h;
    cbet1 = Math.max(TINY, cbet1);

    t = sincosd(lat2);
    let sbet2 = this.f1 * t.s;
    let cbet2 = t.c;
    h = hypot(sbet2, cbet2);
    sbet2 /= h;
    cbet2 /= h;
    cbet2 = Math.max(TINY, cbet2);

    if (cbet1 < -sbet1) {
      if (cbet2 === cbet1) sbet2 = copysign(sbet1, sbet2);
    } else if (Math.abs(sbet2) === -sbet1) {
      cbet2 = cbet1;
    }

    const dn1 = Math.sqrt(1 + this.ep2 * sq(sbet1));
    const dn2 = Math.sqrt(1 + this.ep2 * sq(sbet2));

    let s12x = NaN;
    let sig12: number;
    let salp1 = NaN;
    let calp1 = NaN;
    let salp2 = NaN;
    let calp2 = NaN;

    let meridian = lat1 === -90 || slam12 === 0;
    if (meridian) {
      calp1 = clam12;
      salp1 = slam12;
      calp2 = 1;
      salp2 = 0;
      const ssig1 = sbet1;
      const csig1 = calp1 * cbet1;
      const ssig2 = sbet2;
      const csig2 = calp2 * cbet2;
      sig12 = Math.atan2(Math.max(0, csig1 * ssig2 - ssig1 * csig2), csig1 * csig2 + ssig1 * ssig2);
      const v = this.lengths(this.n, sig12, ssig1, csig1, dn1, ssig2, csig2, dn2, true);
      s12x = v.s12b;
      let m12x = v.m12b;
      if (sig12 < TOL2 || m12x >= 0) {
        if (sig12 < 3 * TINY || (sig12 < TOL0 && (s12x < 0 || m12x < 0))) sig12 = m12x = s12x = 0;
        s12x *= this.b;
      } else {
        meridian = false;
      }
    }

    if (!meridian && sbet1 === 0 && (this.f <= 0 || lon12s >= this.f * 180)) {
      // along the equator
      calp1 = calp2 = 0;
      salp1 = salp2 = 1;
      s12x = this.a * lam12;
    } else if (!meridian) {
      const start = this.inverseStart(sbet1, cbet1, sbet2, cbet2, lam12, slam12, clam12);
      sig12 = start.sig12;
      salp1 = start.salp1;
      calp1 = start.calp1;
      if (sig12 >= 0) {
        // short line
        salp2 = start.salp2;
        calp2 = start.calp2;
        s12x = sig12 * this.b * start.dnm;
      } else {
        // Newton's method on lambda12(alp1) - lam12 = 0, bracketed.
        let numit = 0;
        let salp1a = TINY;
        let calp1a = 1;
        let salp1b = TINY;
        let calp1b = -1;
        let tripn = false;
        let tripb = false;
        let r: ReturnType<Geodesic['lambda12']>;
        for (; ; ++numit) {
          r = this.lambda12(sbet1, cbet1, dn1, sbet2, cbet2, dn2, salp1, calp1, slam12, clam12, numit < MAXIT1);
          const v = r.lam12;
          salp2 = r.salp2;
          calp2 = r.calp2;
          const dv = r.dlam12;
          if (tripb || !(Math.abs(v) >= (tripn ? 8 : 1) * TOL0) || numit === MAXIT2) break;
          if (v > 0 && (numit < MAXIT1 || calp1 / salp1 > calp1b / salp1b)) {
            salp1b = salp1;
            calp1b = calp1;
          } else if (v < 0 && (numit < MAXIT1 || calp1 / salp1 < calp1a / salp1a)) {
            salp1a = salp1;
            calp1a = calp1;
          }
          if (numit < MAXIT1 && dv > 0) {
            const dalp1 = -v / dv;
            if (Math.abs(dalp1) < Math.PI) {
              const sdalp1 = Math.sin(dalp1);
              const cdalp1 = Math.cos(dalp1);
              const nsalp1 = salp1 * cdalp1 + calp1 * sdalp1;
              if (nsalp1 > 0) {
                calp1 = calp1 * cdalp1 - salp1 * sdalp1;
                salp1 = nsalp1;
                const n = hypot(salp1, calp1);
                salp1 /= n;
                calp1 /= n;
                tripn = Math.abs(v) <= 16 * TOL0;
                continue;
              }
            }
          }
          salp1 = (salp1a + salp1b) / 2;
          calp1 = (calp1a + calp1b) / 2;
          const n = hypot(salp1, calp1);
          salp1 /= n;
          calp1 /= n;
          tripn = false;
          tripb =
            Math.abs(salp1a - salp1) + (calp1a - calp1) < TOLB || Math.abs(salp1 - salp1b) + (calp1 - calp1b) < TOLB;
        }
        const len = this.lengths(r.eps, r.sig12, r.ssig1, r.csig1, dn1, r.ssig2, r.csig2, dn2, true);
        s12x = len.s12b * this.b;
      }
    }

    if (swapp < 0) {
      [salp2, salp1] = [salp1, salp2];
      [calp2, calp1] = [calp1, calp2];
    }
    salp1 *= swapp * lonsign;
    calp1 *= swapp * latsign;
    return { s12: 0 + s12x, azi1: atan2d(salp1, calp1) };
  }
}

const WGS84 = new Geodesic(WGS84_A, WGS84_F);

/**
 * Geodesic distance in metres and initial bearing in degrees [0, 360), clockwise from true north, from point 1
 * to point 2 on WGS84. Inputs are assumed valid (latitudes in [-90, 90]). For coincident points the bearing is 0.
 */
export function inverse(lat1: number, lng1: number, lat2: number, lng2: number): { distance: number; bearing: number } {
  const r = WGS84.inverse(lat1, lng1, lat2, lng2);
  if (r.s12 === 0) return { distance: 0, bearing: 0 };
  let bearing = r.azi1 < 0 ? r.azi1 + 360 : r.azi1;
  if (bearing >= 360) bearing = 0;
  return { distance: r.s12, bearing: bearing + 0 };
}
