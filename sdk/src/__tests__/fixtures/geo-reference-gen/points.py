# Points, distance pairs and parse cases for the reference fixture. Run by generate.sh.
import random, json, sys
work = sys.argv[1]
random.seed(28)
pts = []
def add(lat, lng, tag): pts.append({"lat": lat, "lng": lng, "tag": tag})
# Named and edge points
add(38.8977, -77.0365, "white-house")
add(-33.8688, 151.2093, "sydney")
add(51.4700, -0.4543, "heathrow")
add(0.0, 0.0, "origin")
add(-0.0001, -0.0001, "just-south-west-of-origin")
add(0.0001, 0.0001, "just-north-east-of-origin")
add(59.9139, 10.7522, "oslo-32V")
add(60.3913, 5.3221, "bergen-32V")
add(56.5, 3.5, "32V-widened")
add(56.5, 2.999999, "31V-narrowed")
add(56.0, 3.0, "32V-south-edge-lng3")
add(55.999999, 3.5, "31U-below-V")
add(64.0, 3.5, "W-band-normal-zone31")
add(63.999999, 3.5, "V-band-top")
add(78.2232, 15.6267, "longyearbyen-33X")
add(79.0, 8.999999, "31X-east-edge")
add(79.0, 9.0, "33X-west-edge")
add(79.0, 20.999999, "33X-east-edge")
add(79.0, 21.0, "35X-west-edge")
add(79.0, 32.999999, "35X-east-edge")
add(79.0, 33.0, "37X-west-edge")
add(79.0, 41.999999, "37X-east-edge")
add(79.0, 42.0, "38X")
add(72.0, 10.0, "X-band-bottom")
add(71.999999, 10.0, "W-band-top")
add(83.999999, 20.0, "near-84N")
add(84.0, 20.0, "84N")
add(-80.0, 20.0, "80S")
add(-79.999999, -150.0, "near-80S")
add(-45.0, -179.999999, "antimeridian-west")
add(45.0, 179.999999, "antimeridian-east")
add(45.0, -180.0, "lng-minus-180")
add(10.0, 6.0, "zone-boundary-6E")
add(10.0, 5.999999, "zone-boundary-just-west-6E")
add(-8.0, 25.0, "band-boundary-8S")
add(-8.000001, 25.0, "band-boundary-just-south-8S")
add(8.0, -100.0, "band-boundary-8N")
add(0.000001, 33.0, "just-north-of-equator")
add(-0.000001, 33.0, "just-south-of-equator")
add(38.89999999, -77.0, "dm-minutes-rounding")
add(38.99999999, -77.99999999, "dm-rounds-to-60")
add(12.5, -45.125, "half-values")
add(-12.345675, 98.765435, "dd-rounding-ties")
add(0.000004, -0.000004, "tiny-dd")
add(-0.0, 0.0, "negative-zero-lat")
# Random points in the UTM area
for i in range(160):
    add(round(random.uniform(-80, 84), 7), round(random.uniform(-180, 180), 7), "random")
# Random points near zone edges
for i in range(30):
    z = random.randint(1, 60); lng = -180 + 6*z + random.choice([-1,1])*random.uniform(0, 0.0005)
    add(round(random.uniform(-79, 83), 7), round(lng, 7), "zone-edge")
json.dump(pts, open(f"{work}/points.json", "w"))
pairs = [
 [38,-77,39,-77,"BHV-GE-31 verify"],[0,0,0,0,"coincident"],[0,0,0,1,"equator 1 deg"],[0,0,1,0,"meridian 1 deg"],
 [40,-74,40,-73,"parallel"],[0,179.5,0,-179.5,"across antimeridian"],[-30,170,30,-170,"across antimeridian diagonal"],
 [-33.8688,151.2093,51.47,-0.4543,"Sydney-Heathrow"],[90,0,-90,0,"pole to pole"],[89,0,-89,180,"near-pole antipodal"],
 [0,0,0.5,179.7,"near antipodal"],[0,0,0,180,"equatorial antipodal"],[0,0,0.5,179.5,"near antipodal 2"],
 [45,0,45,180,"over the pole"],[60,0,60,0.00001,"very short"],[10,10,10.0000001,10,"1 cm"],
 [90,0,80,45,"from north pole"],[-90,0,-80,-120,"from south pole"],[52.2,0.12,52.2,0.12000001,"sub-millimetre"],
 [38.8977,-77.0365,38.8895,-77.0353,"White House to Washington Monument"],
]
for i in range(60):
    pairs.append([round(random.uniform(-90,90),6), round(random.uniform(-180,180),6), round(random.uniform(-90,90),6), round(random.uniform(-180,180),6), "random"])
json.dump(pairs, open(f"{work}/pairs.json", "w"))
open(f"{work}/points.txt", "w").write("".join(f"{float(p['lat'])!r} {float(p['lng'])!r}\n" for p in pts))
open(f"{work}/pairs.txt", "w").write("".join(" ".join(repr(float(x)) for x in p[:4]) + "\n" for p in pairs))
