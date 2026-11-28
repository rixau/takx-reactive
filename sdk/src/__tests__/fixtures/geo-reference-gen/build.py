# Combines the generator outputs into ../geo-reference.json. Run by generate.sh.
import json, sys
import mgrs
from pyproj import Transformer
from geographiclib.geodesic import Geodesic

G = Geodesic.WGS84
M = mgrs.MGRS()
work = sys.argv[1]
pts = json.load(open(f'{work}/points.json'))
rows = [l.rstrip('\n').split('\t') for l in open(f'{work}/atak.tsv')]
u = lambda s: s.encode().decode('unicode_escape')

def ll(s):
    if s.startswith('ERR') or s == 'null':
        return None
    a, b = s.split(',')
    return [float(a), float(b)]

P = []
for p, r in zip(pts, rows):
    lat, lng = float(p['lat']), float(p['lng'])
    e = {'lat': lat, 'lng': lng, 'tag': p['tag'],
         'atak': {'mgrs': u(r[0]), 'utm': u(r[1]), 'dd': u(r[2]), 'dm': u(r[3]), 'dms': u(r[4]),
                  'fromMgrs': ll(r[5]), 'fromUtm': ll(r[6])}}
    try:
        e['geotransMgrs'] = M.toMGRS(lat, lng, MGRSPrecision=5)
    except Exception:
        e['geotransMgrs'] = None
    z = u(r[1]).replace('\u200e', '').split(' ')[0]
    zone, south = int(z[:2]), z[2] < 'N'
    t = Transformer.from_crs('EPSG:4326', f'+proj=utm +zone={zone} {"+south" if south else ""} +ellps=WGS84',
                             always_xy=True)
    x, y = t.transform(lng, lat)
    e['exactUtm'] = {'zone': zone, 'easting': x, 'northing': y}
    P.append(e)

parse = []
cases = [l.rstrip('\n').split('\t', 1) for l in open(f'{work}/parse.tsv')]
for (kind, s), r in zip(cases, [l.strip() for l in open(f'{work}/parse_atak.txt')]):
    d = {'kind': kind, 'input': s, 'atak': ll(r) if not r.startswith('ERR') else r}
    if kind == 'mgrs':
        try:
            d['geotrans'] = list(M.toLatLon(s.replace(' ', '')))
        except Exception:
            d['geotrans'] = None
    parse.append(d)

pairs = json.load(open(f'{work}/pairs.json'))
tk = [l.split() for l in open(f'{work}/takx.txt')]
D = []
for p, t in zip(pairs, tk):
    g = G.Inverse(*p[:4])
    D.append({'from': p[0:2], 'to': p[2:4], 'tag': p[4],
              'karney': {'distance': g['s12'], 'bearing': g['azi1'] % 360},
              'takx': {'distance': float(t[0]), 'bearing': float(t[1])}})

about = ("Reference values for src/geo. points[].atak and parse[].atak: ATAK CIV 5.5.1.13's own "
         "CoordinateFormatUtilities (formatToString / convert), run on a JVM. distances[].takx: TAKX 5.8's native "
         "gov.tak.api.engine.map.coords.GeoCalculations (takkernel 9.11.5). distances[].karney: GeographicLib 2.1 "
         "(Python). points[].geotransMgrs: NGA GeoTrans via the Python mgrs package. points[].exactUtm: PROJ 9 "
         "(pyproj 3.8) utm. Generator: fixtures/geo-reference-gen/ (docs/decisions/28-coordinates-in-typescript.md).")
json.dump({'_about': about, 'points': P, 'parse': parse, 'distances': D},
          open(f"{work}/../geo-reference.json", "w"), separators=(',', ':'))
