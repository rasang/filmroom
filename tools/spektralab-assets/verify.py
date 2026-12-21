#!/usr/bin/env python3
"""Independent byte/geometry verification of the bundled expansion art (Pillow + NumPy)."""
from pathlib import Path
from hashlib import sha256
from io import BytesIO
import json
import numpy as np
from PIL import Image

ROOT=Path(__file__).resolve().parents[2]/'app/src/main/assets'
ROLL=ROOT/'film-rolls'
EDGE=ROOT/'fixed135'

def read(p): return json.loads(p.read_text())
def open_exact(p, row, size):
    b=p.read_bytes()
    assert len(b)==row['bytes'] and sha256(b).hexdigest()==row['sha256'],p
    im=Image.open(BytesIO(b))
    assert im.format=='WEBP' and im.mode=='RGBA' and im.size==size,p
    assert b'VP8L' in b and b'VP8 ' not in b[:32],p
    return im

rolls=read(ROLL/'spektralab-expansion.json')
for row in rolls['assets']:
    im=open_exact(ROLL/row['path'],row,(240,240))
    assert list(im.getchannel('A').getbbox())==row['alpha_bbox'],row['path']

borders=read(EDGE/'spektralab-expansion.json')
assert borders['physicalAliases']==rolls['legacyPhysicalAliases']
alphas={}
for row in borders['assets']:
    im=open_exact(ROOT/row['path'],row,(1520,1400))
    a=np.array(im.getchannel('A'))
    if row['stock']=='fujifilm_200':
        # The 25A arrow tip ends at x1286 and the nearest decorative bar starts at x1308.
        rgb=np.asarray(im)[..., :3]
        assert rgb[1388, 1285].max()>180 and rgb[1388, 1308].max()>180, row['path']
        assert rgb[1355:1400, 1287:1308].max()<80, row['path']
    assert not a[220:1180,40:1480].any(),row['path']
    for y in (100,130,1270,1300):
        holes=np.flatnonzero(a[y]==0)
        spans=np.split(holes,np.where(np.diff(holes)!=1)[0]+1)
        assert len(spans)==8 and all(66<=len(s)<=84 for s in spans),(row['path'],y,[len(s) for s in spans])
        center=[(int(s[0])+int(s[-1])+1)/2 for s in spans]
        assert all(abs(p-190.)<=1 for p in np.diff(center)),(row['path'],y,center)
        if y==100:
            mid=(center[3]+center[4])/80
            assert abs(row['gapMm']-mid)<=.04,(row['path'], row['gapMm'],mid)
    if row['stock'] in alphas:
        assert np.array_equal(alphas[row['stock']],a),row['stock']
    alphas[row['stock']]=a

print(f"Verified {len(rolls['assets'])} roll and cinema can renders, {len(alphas)} physical 135 borders "
      f"({len(borders['assets'])} route assets), and {len(borders['physicalAliases'])} explicit physical aliases")
