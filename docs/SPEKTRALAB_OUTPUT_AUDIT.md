# SpektraLab 2.5 export audit

Reference source: [SpektraLab `8c8a8802`](https://github.com/JamesQiu2005/SpektraLab/tree/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2),
built with the Linux Vulkan backend (Mesa lavapipe). Filmroom `479ec7b` was the baseline,
using the production `mobile::export` f64 CPU path, followed by its stock-grain calibration
change. Both renderers received the same decoded linear sRGB bytes, rendered to SDR sRGB,
and used the catalog's matched film, print medium and route. This tests the native renderers,
not file decoding, the Mac UI's ProPhoto output transform, Metal on a Mac or GPU output on a phone.
Filmroom float output was converted using the sRGB transfer function; Lab output was encoded RGBA16.
The chart contains synthetic neutral/color patches. The representative photo is
[scikit-image's NASA astronaut sample](https://scikit-image.org/docs/stable/api/skimage.data.html#skimage.data.astronaut).
Stock effects for the representative default comparisons were retained; Lab's stochastic print
glare makes repeats non-bit-exact, so the reference records repeatability but saves the first render.

## Results

All 96 imported profiles exported nonempty images in both engines. Quiet charts use 8 flat-patch
centers, with grain, halation/scatter, DIR, glare and automatic exposure disabled. Lab's default
Negative Hue stage remained active on color negatives. Values are CIEDE2000, not percentages:

| Route | Profiles | Mean difference | Largest measured patch |
| --- | ---: | ---: | ---: |
| B&W / silver print | 14 | 0.0024 | 0.005 |
| Reversal / direct scan | 25 | 0.0020 | 0.008 |
| Color negative / color print | 57 | 2.251 | 10.133 |

With only Lab Negative Hue disabled, 5 representative color-negative 24-patch charts
(Portra 400NC, Eterna 250D, Royal Supra 200, Superia 100 and Vision2 500T) each averaged
**0.002**, versus **2.34–3.38** with the stage enabled. This isolates the missing stage;
it does not imply byte-equivalent default exports. Four default-effect photo tests on the baseline
averaged about **2.20** (Portra 400NC), **2.52** (Eterna 250D), **0.98** (Velvia 50), and **1.38**
(Delta 100). Texture/edge sharpness is not adequately described by a single color metric.

Raw [96-profile chart results](evidence/spektralab-25/chart-all96.json),
[representative baseline](evidence/spektralab-25/representative-479ec7b.json) and
[stock-grain follow-up](evidence/spektralab-25/representative-stock-grain.json).
The Filmroom test driver is `native/crates/film-engine/examples/paired_export_probe.rs`.

## What changed and what remains

- The originating 96 profile files remain byte-identical. The 470 active print filter packs
  match the pinned source, including inherited alias packs. Print filters for forced-direct
  reversals are not used. No imported profile depends on the old Portra 400/Portra Endura
  minilab pair.
- Filmroom now applies Lab's per-stock grain multiplier (bounded like Lab), and uses one
  grain layer on the imported B&W stocks. Existing Filmroom stock defaults are unchanged.
- Default Lab [Negative Hue](https://github.com/JamesQiu2005/SpektraLab/blob/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2/engine/src/pipeline/pipeline.cpp#L442-L467)
  is **not wired into the production renderer**. The [isolated Rust scalar and C++/Vulkan oracle](../tools/spektralab-negative-hue) verify 92,179 pre-gamut pixels; this is not end-to-end parity. It uses developed negative densities and optical scanner XYZ, before
  the target color transform, so it cannot be replaced faithfully with a fixed final RGB tint.
  A follow-up must key the inverse/color tables to actual film curve gamma, DIR, input
  transform/TC LUT and the print medium; regenerate or bypass explicitly outside its verified
  contract. Moving it into Filmroom requires preserving the matched negative sample through
  CPU preview, streamed export (including print diffusion), detail tiles and GPU scan. Keep
  border/gate geometry separate and maintain explicit CPU fallback until the GPU route is
  validated.
- Other differences include Lab’s per-image physical film pitch, print glare, scan sharpening,
  macOS file decoding/ProPhoto transforms, and highlight handling. They were not silently
  substituted into Filmroom defaults to erase one test chart difference.
