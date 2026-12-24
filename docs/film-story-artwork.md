# Story artwork

Every numbered story resolves through the same physical stock map as the film picker. The
123 film profiles use 119 WebP renders in `assets/film-rolls-hd`. The extra unnumbered
choice uses the existing dashed vector outline and keeps the printed number 000.
The picker still uses its original 240-square art. No new image is used by the photo engine.

The 480-pixel dimension is the long side of the visible product. Keep the aspect ratio and
crop transparent margins before encoding because the detail drawable maps the whole file
to the same centered slot as the visible bounds of the picker drawable. Leave the device
rotation of 8 degrees to the sleeve. The three attached cards can fetch artwork off the UI
thread. Evicting an entry from the 4 MiB LRU does not recycle pixels held by another card.

## Source and review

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
