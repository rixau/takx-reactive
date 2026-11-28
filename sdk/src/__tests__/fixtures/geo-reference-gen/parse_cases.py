# MGRS/UTM strings to parse: ATAK's own output at a random precision, plus malformed and variant inputs.
# Run by generate.sh after AtakGen has formatted the points.
import json, random, sys
work = sys.argv[1]
random.seed(281)
pts = json.load(open(f'{work}/points.json'))
rows = [l.rstrip('\n').split('\t') for l in open(f'{work}/atak.tsv')]
out = []
for p, r in zip(pts, rows):
    parts = r[0].encode().decode('unicode_escape').replace('\u200e', '').split(' ')
    k = random.randint(0, 5)
    out.append(('mgrs', parts[0] + parts[1] + parts[2][:k] + parts[3][:k]))
    out.append(('utm', r[1].encode().decode('unicode_escape').replace('\u200e', '')))
for s in ['garbage', '', '18', '18S', '18SU', '18SUJ123', '18SUJ2339407395X', '00SUJ2339407395', '61SUJ2339407395',
          '18IUJ2339407395', '18SIJ2339407395', '18SUO2339407395', '18sUJ2339407395', '18suj2339407395',
          '18S UJ 23394 07395', ' 18S UJ 23394 07395 ', '8SUJ2339407395', '31XDC0000000000', '32XNM0000000000',
          '18SAJ2339407395', '18SUJ2339a07395', '18SUJ233940739512']:
    out.append(('mgrs', s))
for s in ['garbage', '', '18S', '18S 323394', '18S 323394 4307395', '18S 323394mE 4307395mN', '18S323394 4307395',
          '61S 323394 4307395', '18I 323394 4307395', '18N 500000 0', '18M 500000 9999999', '31N 166021 0',
          '18S -323394 4307395', '18S 323394.5 4307395.25']:
    out.append(('utm', s))
open(f'{work}/parse.tsv', 'w').write(''.join(f'{a}\t{b}\n' for a, b in out))
