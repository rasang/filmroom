"""Rebuild the offline edge-print fonts. Run from the repository root with fontTools.

The source revision retains the full fonts and original license notices. Never use
these subsets for general UI, dates or EXIF. The two marks and frame counter are
limited to printable ASCII and the Roman numeral III by IndependentBorderSelection.
"""
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import subprocess
from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.pens.recordingPen import DecomposingRecordingPen

BASE = "2042060ee62b2e5b428820e9b651c46de44795ad"
ROOT = Path("app/src/main/assets/independent-border/v1")
ALLOWED = set(range(0x20, 0x7f)) | {0x2162}


def source(path):
    return subprocess.check_output(["git", "show", f"{BASE}:{path.as_posix()}"])


def signature(font):
    glyphs = font.getGlyphSet()
    cmap = font.getBestCmap()
    sig = {}
    for code in sorted(ALLOWED.intersection(cmap)):
        name = cmap[code]
        pen = DecomposingRecordingPen(glyphs)
        glyphs[name].draw(pen)
        sig[code] = (font["hmtx"][name], pen.value)
    return sig


def reduce_font(data, family):
    font = TTFont(BytesIO(data), recalcTimestamp=False, recalcBBoxes=False)
    expected = signature(font)
    opts = subset.Options()
    opts.name_IDs = ["*"]
    opts.name_languages = ["*"]
    opts.name_legacy = True
    opts.layout_features = ["*"]
    opts.notdef_outline = True
    opts.hinting = True
    opts.retain_gids = True
    sub = subset.Subsetter(options=opts)
    sub.populate(unicodes=ALLOWED)
    sub.subset(font)
    # Never publish modified fonts under a reserved name. Keep author and license records.
    names = font["name"]
    for rec in names.names:
        if rec.nameID in (1, 3, 4, 6, 16, 18, 20, 21, 25):
            name = family.replace(" ", "") if rec.nameID in (6, 20, 25) else family
            rec.string = name.encode(rec.getEncoding())
    out = BytesIO()
    font.save(out)
    rebuilt = TTFont(BytesIO(out.getvalue()))
    assert signature(rebuilt) == expected, family
    return out.getvalue()


def main():
    manifest_path = ROOT / "manifest.json"
    manifest = source(manifest_path).decode()
    for i, path in enumerate(sorted((ROOT / "fonts").glob("*/*.ttf")), 1):
        original = source(path)
        digest = sha256(original).hexdigest()
        assert digest in manifest, path
        result = reduce_font(original, f"Filmroom Edge {i:02}")
        manifest = manifest.replace(digest, sha256(result).hexdigest())
        path.write_bytes(result)
        print(path.name, len(original), len(result))
    # Keep family/face fields as provenance. Android resolves each face from its file path.
    json.loads(manifest)
    manifest_path.write_text(manifest)


if __name__ == "__main__":
    main()
