# Coordinates and distance in pure TypeScript, matching ATAK's strings; only `getCoordinateFormat` stays a bridge method

**Decision:**

**1. No bridge round trip and no new dependency.** `toMGRS`, `toUTM`, `fromMGRS`, `fromUTM`, `formatCoordinate` and `distanceTo` keep atak-reactive's signatures and are computed in `sdk/src/geo/` (about 11 KB minified, 5.4 KB gzipped):
- **UTM/MGRS:** the USGS transverse Mercator series (Snyder 1987, PP 1395), which is what ATAK's `UTMPoint` uses, with ATAK's ellipsoid constants, zone rules (Norway 32V, Svalbard 31X/33X/35X/37X), AA lettering (NGA.SIG.0012) and rounding. Inside a zone it is within 1 mm of an exact transverse Mercator (PROJ), within 5 cm in the widened Norway/Svalbard zones.
- **Distance and bearing:** Karney's geodesic inverse on WGS84 ("Algorithms for geodesics", 2013), a trimmed TypeScript port of GeographicLib's MIT-licensed `geodesic.js`. Its licence notice is a `/*! */` legal comment in `geo/geodesic.ts`, which the bundler keeps, so it ships in `dist/index.js` and `dist/index.cjs`; `__tests__/licenseNotice.test.ts` builds with the package's tsup config and fails if either bundle lacks it.

**2. Strings are ATAK's real output, byte for byte**, not atak-reactive's mock strings. Reference: ATAK CIV 5.5.1.13's own `CoordinateFormatUtilities`, run on a JVM over 235 points (zone and band edges, Norway, Svalbard, 80°S/84°N, the antimeridian, the equator, rounding ties) and stored in `sdk/src/__tests__/fixtures/geo-reference.json`. All 235 match exactly in all five formats. What that means:
- A U+200E left-to-right mark before every space: `18S\u200e UJ\u200e 23394\u200e 07395` (MGRS), `18S\u200e 323394\u200e 4307395` (UTM), `N\u200e 38.89770°\u200e \u200e W\u200e 77.03650°` (DD; DM and DMS alike).
- MGRS 1 m digits are `floor(x + 0.01)`. UTM is floored. DD/DM/DMS round half up (5 decimals, 4 decimal minutes, 2 decimal seconds) and keep ATAK's `59' 60.00"`.
- atak-reactive's mocks and tests (`'18SUJ2337106519'`, `'18S 323371 4306519'`) were neither ATAK's format nor the right digits for that point. Its spec left the real format open (geometry.md, open question 2). This settles it.

**3. Where ATAK's result is a wrong place or garbage, the SDK returns `''`/`null` or the right answer.** These are the only intentional differences from ATAK:
- **UPS regions (north of 84°N, south of 80°S): not supported.** `toMGRS`/`toUTM` return `''`, ATAK's error value (BHV-GE-27). ATAK has no UPS: it clamps the band to X/C and prints an invalid reference. UPS strings (bands A, B, Y, Z) don't parse (`null`). `formatCoordinate` falls back to ATAK's `lat, lng` with 6 decimals there.
- **180°E is zone 1**, the same meridian as -180°, as in NGA GeoTrans. ATAK computes a zone 61.
- **`fromMGRS`/`fromUTM` return `null` for anything that isn't a valid grid reference.** ATAK returns an arbitrary point for odd digit counts, zones 0 or 61, letters I/O, column letters from another zone's set, 32X/34X/36X, and rows outside the band; the fixture records what it returned. The SDK also accepts lower case and `mE`/`mN` suffixes.
- **ATAK decodes some valid strings to the wrong place; the SDK doesn't.** In 31V, ATAK's decoder re-zones the band centre into 32V and lands about 600 km away. For UTM, ATAK splits the digits in half, so `31N 166021 0` (a northing shorter than the easting) decodes about 165 km off. The SDK splits on spaces, and an unspaced string only when it is unambiguous (6 + 6 or 6 + 7 digits).
- **Decoded longitudes are wrapped into [-180, 180].** Squares and points west of zone 1's central meridian or east of zone 60's can unproject past ±180°. That is the same place on the other side of the antimeridian, but the SDK's own functions (and TAKX's `GeoPoint.isValid`) reject such a value. ATAK returns it unwrapped (e.g. `fromMGRS(toMGRS(0, -179.999999))` gives -180.000004, `01CAN` gives -195.58); the SDK returns 179.999996 and 164.42. Found in review round 1 of PR #38.
- **Invalid input:** non-finite, |lat| > 90 or |lng| > 180 gives `''` from `toMGRS`/`toUTM`, `null` from `distanceTo`, and ATAK's `lat, lng` fallback from `formatCoordinate`.
- **`distanceTo`** returns the bearing in [0, 360) (TAKX can return `360.0`), and 0 for coincident points, as TAKX does.

**4. `distanceTo` is ellipsoidal (Karney), not spherical.** It matches TAKX 5.8's native `GeoCalculations` (takkernel 9.11.5, which is Vincenty) to under 1 mm and 1e-6°, except for nearly antipodal pairs, where Vincenty doesn't converge and TAKX is off by up to 100 km (e.g. (0,0)→(0,180): TAKX 19,903,593 m, true 20,003,931 m). There the SDK gives the right answer, checked against GeographicLib to 1e-6 m. This answers atak-reactive's open question 4: metres on the ellipsoid, true bearing, 0–360.

**5. `getCoordinateFormat` stays a Phase 3 bridge method** (it reads TAKX's coordinate display preference):
- `getCoordinateFormat()` calls it with `callBridge` and **throws** `BridgeUnavailableError` where the bridge can't answer (rules 1 and 5 of `25-missing-bridge-methods.md`).
- **`formatCoordinate` and `useCoordinateFormat` fall back to `'dd'`** (one console warning) and never throw. `'dd'` is atak-reactive's and ATAK's own default.
- Any value that isn't one of `'dd' | 'dm' | 'dms' | 'mgrs' | 'utm'` (unset, unknown, `'MGRS'`) reads as `'dd'`, which is how ATAK's formatter treats it. atak-reactive cast the raw value unchecked.
- `useCoordinateFormat` reads once on mount, as in atak-reactive (BHV-GE-32), and again on `takxready`. A check that needs to know whether the preference is real probes `isSupported('getCoordinateFormat')`.

**6. Phase 3 drops six bridge methods.** `toMGRS`, `toUTM`, `fromMGRS`, `fromUTM`, `formatCoordinate` and `distanceTo` come off the Phase 3 list: TAKX's Java bridge must not implement them. #31 removes them from `sdk/src/types/bridge.ts`, from the mock (`mock/coords.ts`) and from `createMockBridge` in `__tests__/setup.ts`. Phase 3 implements only `getCoordinateFormat(): string`, returning one of the five lower-case names.

**Context:** #28; roadmap #1 Phase 2 ("UTM and distance in pure TypeScript"); `25-sdk-port-scope.md` (group 2); `25-missing-bridge-methods.md`; atak-reactive `AtakBridge.java` (`CoordinateFormatUtilities.formatToString`, `GeoPoint.distanceTo`/`bearingTo`) and spec `geometry.md` BHV-GE-27 to 32.

**Evidence:**
- `sdk/src/__tests__/geo.test.ts` checks everything above against the fixture: ATAK strings, ATAK decodes, NGA GeoTrans MGRS (same zone, band and square everywhere; digits differ only by ATAK's 1 cm round-up), PROJ UTM, GeographicLib and TAKX distances, plus hand-written edge cases.
- Mutating the maths fails the suite: the scale factor, the Norway or Svalbard rule, the row offset, the MGRS rounding, the flattening, a series coefficient, the DMS digits, the -0 hemisphere.
- `fixtures/geo-reference-gen/generate.sh` regenerates the fixture. It needs the ATAK SDK `main.jar`, `android.jar`, a TAKX install and Python's `geographiclib`/`pyproj`/`mgrs`. None of these are needed to run the tests.

**Options considered:**
- *Keep the conversions as bridge methods* (Java formats with TAKX's `MGRSPoint`), as in atak-reactive. Rejected: a round trip for maths, six more Phase 3 methods, and nothing works before Phase 3 or outside TAKX.
- *npm `mgrs`* (MIT). Rejected: GeoTrans-style truncation, no U+200E, no UTM string or DD/DM/DMS, so ATAK's output would still need its own code.
- *npm `geographiclib-geodesic`* (MIT, 32 KB minified, 9.3 KB gzipped). Rejected for a runtime dependency three times the size of the trimmed inverse port. Its results are the test reference.
- *`proj4`.* Rejected: a much larger dependency, and still not ATAK's formatting.
- *Krüger/Karney series for UTM* (nm-accurate everywhere). Rejected: the floored metre would differ from ATAK's now and then. The USGS series is ATAK's, and accurate to 1 mm inside standard zones.
- *Vincenty for distance* (what TAKX uses). Rejected: wrong near antipodes. Karney matches it to 1 mm everywhere else.
- *Copy ATAK's bugs* (decode garbage, 31V, the UTM split, zone 61, invalid polar references). Rejected: ported code that parses or plots these would get wrong places. Everything that names a correct place is copied, quirks included (`60.00"`, the 1 cm round-up).
- *Support UPS.* Deferred: ATAK doesn't, nothing in 0.1.0 needs it, and it can be added without breaking anything (`''`/`null` would become a value).
- *Drop the U+200E marks.* Rejected: the ticket asks for ATAK's exact strings for code that parses them. Every parser in the SDK accepts strings with or without them.

**Consequences:**
- Coordinate strings contain invisible U+200E characters. Code that compares them to literals or splits on `' '` gets ATAK's behaviour, not atak-reactive's mock behaviour. The parity allowlist (#31) should record a `behaviour` entry for the string format (ATAK's real output instead of atak-reactive's mock), the polar `''`/`null`, the stricter parsing, and the Karney distance near antipodes.
- Conversions work in TAKX today (Phase 2), in a browser and in tests, with no bridge.
- Phase 3 has six fewer methods to implement (see 6).
- A later UPS addition is additive. Changing the string format would not be.

**Made by:** implementer agent, #28.
