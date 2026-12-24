# Asset provenance / attribution boundary

## Studio v1

The 119 current picker and detail pairs were rendered offline from matched
procedural scenes. The new artwork uses the earlier Filmroom label archive
and new original typesetting. The records below describe prior revisions.
Historical model names, camera notes and reference digests identify sources.
The current WebP digests and bounds are in the adjacent picker manifests.
See docs/film-story-artwork.md for the scope and evidence limits.

- Original deliverables: procedural Blender mesh geometry, lights, camera, UV layout, materials, simplified retypeset labels, renders, metadata and build scripts were authored in this task for the user's Darkroom project. No third-party model, icon bitmap or reference photograph is embedded in them.
- Art direction reference only: Rudy Pratama Agnel, “Roll Film Icon Set”, https://dribbble.com/shots/27435568-Roll-Film-Icon-Set . Its bitmap/mesh was not reused. No reuse license was obtained or assumed.
- Product appearance evidence: exact per-stock URLs are retained in the separately delivered model-source pack (`references.json` / `catalog.json`); this APK also retains per-stock URLs in `manifest.json`. These are provenance references, not a grant to redistribute the source photographs. The source photos are deliberately excluded from the asset deliverable.
- Typography: original typesetting with the environment's DejaVu Sans font, plus Noto Sans CJK for preview headings. No font binaries are bundled. Brand names are plain text identifiers, not traced proprietary logotypes. Font families may be acknowledged in project credits if desired.
- Brand boundary: Kodak, Fujifilm and film-stock names remain their respective owners' marks. The assets do not claim endorsement or official packaging-art status. Labels are intentionally simplified interpretations, not exact packaging reproductions.
- Existing film simulation profiles: those are separate third-party data in the application repository, credited there to Andrea Volpato / spektrafilm under CC BY-SA 4.0. This asset set uses only catalog identifiers/names to map images; it does not distribute or alter the simulation profile data. Preserve the application's existing profile attribution and licensing independently.
- This document records provenance; it does not purport to license third-party trademarks or photographs. No standalone third-party artwork license file is needed because those files are not incorporated.

## 135 + 120 artwork update

The approved no-carton model set replaces the 13 ordinary cartridge artworks (15 profiles including identical Portra 800 Push aliases). Nine physical stocks show a smaller 135 cartridge beside a bare 120 roll; four remain 135 only. Motion-picture cans are unchanged. All retain the same common camera/lighting and nominal physical scale: 135 height 47.5 mm, diameter 25.1 mm; 120 spool height 65.75 mm, flange diameter 25.15 mm. Packaging lettering and fine geometry are simplified reconstructions, not scans or calibrated reproductions. No manufacturer endorsement is implied. `medium-format-manifest.json` pins exact thumbnail bytes and aliases. The source model pack is maintained separately.

## Five reviewed still-film pairs, approved 2026-11-06

The selector now includes original 135 + bare 120 pairs for Kodak Tri-X 400TX,
Kodak T-MAX 100, Fujifilm NEOPAN ACROS II, Ilford HP5 PLUS and CineStill 800T.
They retain the previously approved procedural geometry, UVs, physical scale,
camera and lighting. The ten labels are original simplified typesetting based
on inspected visible product faces, not scans or traced proprietary logotypes.
No third-party photograph, model, font software or review-board image is shipped.
Labels are typeset with DejaVu Sans; no font binaries are bundled. DejaVu's
font software is based on the Bitstream Vera license, with DejaVu changes in the
public domain; it is not SIL OFL. This does not apply a new license to the renders.
Brand names and packaging marks remain their owners' rights, without endorsement.
Existing GPL project licensing and scientific profile-data attribution remain
separate; the profile data's CC BY-SA license is not assigned to these original
packaging illustrations.

The five accepted thumbnails are copied without resizing or re-encoding.
`manifest.json` pins their exact bytes, current complete selector coverage and
product-page references. The separate editable source deliverable is
`Filmroom-five-roll-models-review.zip`, SHA-256
`19bfc4c70d4177f67f869eb2894ece877fb49c85d1933b00586850f2f49621c4`.
It retains original labels, Blender models, provenance, and geometry/image QA.
The source pack's review-only status records its state before user approval;
these five thumbnails were subsequently approved for application integration.

The illustrations show physical packaging forms, not available output borders.
No approved 135 strip exists for these five profiles. Only 400TX, T-MAX 100 and
HP5 PLUS currently have approved 120 strips; ACROS II and 800T do not. Roll art
must never enable a frame format or borrow another film's strip. 400TX is not
7266, and 800T does not borrow a Vision3 5219 motion-picture can.

Packaging is a reference-informed simplification of the observed versions, not
a manufacturer-certified reconstruction. The 120 top disc and narrow slot retain
the shared model's simplification. The inspected CineStill 120 face shows a red
CineStill seal; no unobserved 800T lettering is added to that face. Product-page
references in the manifest document appearance only and grant no right to
redistribute the original photographs.

## SpektraLab expansion: original 135 scene renders

`spektralab-expansion.json` records seven new 135 illustrations, with visible physical packaging
references, exact bytes and the editable Blender source's hash. These are original simplified
renderings using Filmroom's approved 135 cartridge geometry, camera and lighting; no reference
photographs are bundled. The older RVP cassette is mapped to the older Velvia profile, not the
later RVP50 packaging. The two separately identified model variants use existing physical art.
