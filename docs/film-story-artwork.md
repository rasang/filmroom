# Story artwork

Every numbered story resolves through the same physical stock map as the film picker. The
123 film profiles use 119 WebP renders in `assets/film-rolls-hd`. The extra unnumbered
choice uses the existing dashed vector outline and keeps the printed number 000.
The picker uses a lossless 240-square derivative of each master. The story and picker
must show identical artwork during the asynchronous resolution switch. No new image
is used by the photo engine.

The 480-pixel dimension is the long side of the visible product. Keep the aspect ratio and
crop transparent margins before encoding because the detail drawable maps the whole file
to the same centered slot as the visible bounds of the picker drawable. Leave the device
rotation of 8 degrees to the sleeve. The three attached cards can fetch artwork off the UI
thread. Evicting an entry from the 4 MiB LRU does not recycle pixels held by another card.

## Studio v1 (December 2026)

The offline scene pack is `Filmroom-Roll-Studio-v1.1.zip`. The source lists use stable
physical stock IDs. Its indices are internal, independent of story numbers or language.
The Java 17 renderer uses analytic geometry, supersampled lighting and typeset or
archived UV artwork. It runs offline. Only WebP files ship in the app. Rebuild both
sizes from the same transparent master, update all three manifests in `film-rolls`
and run `python3 tools/spektralab-assets/verify.py` from the repository root.

| Form | Distinct scenes | Review points |
| --- | ---: | --- |
| 135 only | 68 | Rolled dark end caps, spindle, light trap, curved perforated leader, face alignment |
| 135 and 120 | 15 | Bare spool, wound paper and band beside the corresponding cassette |
| 120 in foil | 5 | Folded ends, short seals, different label wraps for NPL, EPL, PRN, 100T, 100UC |
| Bare VPS 120 | 1 | Original paper design, separate axle and flanges |
| Cinema tins | 26 | Pressed lid, side seam, gauge and stock code, separate Fuji and Kodak families |
| APS IX240 | 3 | Offset axis, closed gate, colored speed band |
| Super 8 | 1 | 7266 cartridge, separate from the still-film 400TX |

Source URL, edition, camera, Blender name and model digest fields in the historical
records describe the original references. The current image hashes, byte counts
and alpha bounds refer to the Studio picker. Some of the historic listings have
expired. In particular the 100UC colors and wording come from the archived 120
reference record. Its end folds use a period Kodak 120 sleeve as an analogy. The
render is illustrative and does not authenticate a lot, an expiry or every side
of the package. Check the source pack's stock notes before revising an edition.

### Wrapped 120 stocks

In Studio v1.1 the nominal 25 mm flange and the foil seals are separate. Do not
use the full width across the flat seals as the diameter of the roll. The finished
illustrations are front projections: 198 x 480 for NPL and 188–190 x 480 for the
four Kodak wrappers. Those dimensions include both seams and do not specify a
manufacturer's packaging standard. The [NPL reference](https://assets.catawiki.com/image/cw_normal/plain/assets/catawiki/assets/2023/8/28/a/e/6/ae6c2fa2-08ba-43aa-ab02-14dc2c279494.jpg)
shows a folded end and FUJICOLOR over the silver field. The
[Portra 100T reference](https://www.victorycamera.com/products/3x-portra-100t-medium-format-120-film-exp-05-2002-as-is)
shows black laminate and a yellow label with short serrated edges. The 120 roll
in the Gold 200 pair has a separate overlapping tear band. No user photographs
are packaged. Compare the picker, story and reference image at the same height.

## Earlier sources and review

- The expansion uses 94 physical scenes from the editable Filmroom 135, E100G/E100VS
  and all-96 v53 model archives. 91 Blender files matched the original manifest hashes.
  For Astia 100F, Superia X-TRA 800 and Neopan 1600 the staging thumbnail hashes matched
  the shipped assets, but the available .blend file hashes differed. Check label and pose
  against the reviewed picker images when revising them.
- The earlier 20-stock archive supplied eight standalone cartridge or can renders and
  ten 135 scenes for the pairs. The 15 two-roll illustrations use rebuilt bare spools
  and newly typeset paper bands. Five pairs also have re-typeset 135 labels. Double-X
  uses a reconstructed cinema can and Tri-X 7266 a modeled Super 8 cartridge.
- As with the picker, packaging is a simplified illustration. It does not identify a batch,
  imply format availability, or enable any film border. See the reference records under
  `assets/film-rolls`. No product photography or font binaries are embedded in the renders.
- The asset test checks all four aliases, all filenames and the decoded dimensions. Compare
  the 135 leader, spool flanges, printed speed, and top and bottom of the tall 120 wrappers
  against the picker. The latter need extra camera clearance.

## Keeping the Android package small

The build archives native libraries before stripping the two APK copies. For border fonts,
`tools/subset_border_fonts.py` regenerates the subsets using the original Git revision in
a full checkout with fontTools. It checks outlines and advances, keeps the original
copyright and license records, renames the font faces, and updates manifest digests.
The allowed characters match IndependentBorderSelection and IndependentBorderNativeMarks.
Keep the full character set for any new UI or metadata fields outside that contract.
