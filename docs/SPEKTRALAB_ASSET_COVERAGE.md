# Filmroom: SpektraLab expansion asset coverage

The [96-profile ledger](evidence/spektralab-assets/coverage.json) tracks roll art and 135 rebate
work independently. A film's data can render even when corresponding artwork is unverified.

- **Nine new 135 models:** Kodak Pro Image 100 and Portra 160NC; Fujicolor Superia 200 and
  first-generation Fujichrome Velvia RVP; Ilford FP4 Plus, Delta 100 and Delta 400; Kodak Ektachrome E100G and E100VS. Reused the
  scene's actual geometry, camera and light arrangement, then compared with the shipped single
  C200 illustration at the same thumbnail scale. These are real 3D scene renders, not flat
  retailer photos. The 135 format is an illustration, not an automatic edge entitlement. E100G and E100VS have distinct historical cartridge labels rather than the modern E100 logo. Their borders remain unavailable.
- **Four newly authored 135 rebates:** FP4 Plus, Superia 200, initial RVP and Kodak VISION 500T 5279 KU. Ship both print and
  modeled direct display for the negatives; the reversal ships its positive direct display.
  Aperture, alpha and physical 4.75 mm pitch are verified. The designation and layout are
  reference-informed; the alternate transmission display is not a measured density and the
  decorative code is not a scanner-readable identifier. No new 120 rebates in this batch.
- Two color-model variants (still Ektachrome 100 #2 and Double-X D-96) use the same physical
  packaging and border as their existing originals, but keep their separate native rendering ID.
- Other entries remain without new visuals. Do not turn catalogue photographs into fake rebate
  references, mistake 24 mm APS Nexia for 135, use the later RVP50 label for original RVP, or
  substitute one generation's 135 geometry/edge coding for another film. A source lookup is
  not a completed atlas.

Sources: [still reference sweep](evidence/spektralab-assets/still-reference-sweep.md),
[cinema/reversal reference sweep](evidence/spektralab-assets/cine-reversal-reference-sweep.md),
and packaged provenance in `film-rolls/spektralab-expansion.json` and `fixed135/spektralab-expansion.json`.
Run `python3 tools/spektralab-assets/verify.py` for byte/alpha/phase checks and
`SpektraLabExpansionArtHostTest` for Android decode and routing.
