"""Lightweight pre-render contract checks. Does not replace Android UI tests."""
import json,xml.etree.ElementTree as ET
from pathlib import Path
R=Path(__file__).resolve().parents[2]
cat=json.loads((R/'app/src/main/assets/engine-data/profile_catalog.json').read_text())['profiles']
expected={p['id'] for p in cat if p['kind'] in ['paper','cine_print']}
models=json.loads((R/'tools/paper-artwork/models.json').read_text())
assert len(expected)==10 and {x['id'] for x in models}==expected
assert len({x['id'] for x in models})==len(models)
from PIL import Image, ImageChops, ImageStat

# Match PrintMediumArtwork.visibleBounds. A story draws the whole HD bitmap.
def visible(image):
    return image.getchannel('A').point(lambda alpha: 255 if alpha > 8 else 0).getbbox()

def preview(image):
    # Compare premultiplied colors so invisible RGB data cannot affect the result.
    return image.convert('RGBa').resize((32, 32))

for x in models:
    name = x['id'] + '.webp'
    assets = R / 'app/src/main/assets'
    with Image.open(assets/'print-media'/name) as tile, Image.open(assets/'print-media-hd'/name) as detail:
        assert tile.size == (240, 240) and tile.mode == 'RGBA', name
        assert max(detail.size) == 480 and detail.mode == 'RGBA', name
        bounds = visible(tile)
        assert bounds and visible(detail) == (0, 0, *detail.size), name
        left, top, right, bottom = bounds
        assert abs(left + right - 240) <= 2 and abs(top + bottom - 240) <= 2, name
        product = tile.crop(bounds)
        scale = max(product.size) / 480
        assert all(abs(s - d * scale) <= 1 for s, d in zip(product.size, detail.size)), name
        diff = ImageChops.difference(preview(product), preview(detail))
        assert max(ImageStat.Stat(diff).mean) < 2, name
for x in models:assert (R/'tools/paper-artwork/labels'/f"{x['id']}.png").exists()
source=(R/'app/src/main/java/dev/filmroom/ui/PrintMediumArtwork.kt').read_text()
for id in expected:assert '"'+id+'"' in source
activity=(R/'app/src/main/java/dev/filmroom/MainActivity.kt').read_text()
paper=activity[activity.index('    private fun paperChoices'):activity.index('    private val imprintPreviewSession')]
assert 'AlertDialog' not in paper and 'retainStrip' in paper
assert 'current.parameters.paperStock!=id' in paper
assert 'current.parameters.outputRoute=="print"' in paper
assert 'PrintMediumLabels.label' in paper
stories=R/'app/src/main/assets/print-stories'
records=json.loads((stories/'catalog.json').read_text())
assert set(records)==expected
for profile in cat:
 if profile['id'] not in records: continue
 record=records[profile['id']]
 assert record['type']==profile['kind']
 assert record['brand']+' '+record['model']==profile['name']
 assert record['url'].startswith('https://') and record['doc']
for locale in ['en','zh','ja','ko']:
 entries=json.loads((stories/f'{locale}.json').read_text())
 assert set(entries)==expected|{'none'}
 for key,fields in entries.items():
  assert len(fields)==(2 if key=='none' else 3) and all(s.strip() for s in fields)
for language in ['values','values-en','values-zh','values-ja','values-ko']:
 res=R/f'app/src/main/res/{language}'
 for path,key in [('paper_carousel.xml','paper_none'),('strings.xml','film_none')]:
  assert ET.parse(res/path).find(f"./string[@name='{key}']") is not None
print('PASS: 10 print media, picker and detail artwork, four story locales and both empty slots')
