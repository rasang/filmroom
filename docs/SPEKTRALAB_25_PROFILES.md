# SpektraLab 2.5 film profiles

Source: [SpektraLab @ 8c8a8802](https://github.com/JamesQiu2005/SpektraLab/tree/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2)
([catalog](https://github.com/JamesQiu2005/SpektraLab/blob/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2/app/SpektraLab/Resources/StockCatalog.json),
[profile provenance](https://github.com/JamesQiu2005/SpektraLab/blob/8c8a8802ad4a09e55e679a3f1262ceec449f8ba2/engine/resources_product/NOTICE.md)).

Filmroom adds all 96 previously absent shooting-profile IDs: 38 colour negatives, 25 reversals,
19 colour cinema negatives and 14 B&W negatives. This is a profile count, not a count of unique
emulsions. It includes four intact upstream aliases and model variants such as Ektachrome 100 #2.
The new Double-X 5222 D-96 model is a separate choice; the existing Double-X ID and its adjustable
development and paper defaults are unchanged. No existing film or paper data is replaced.

- Profile JSON is byte-identical to the pinned source, in both native test data and APK assets.
- Reversals default to direct scan like existing Filmroom slides. New negatives use their
  upstream target print medium where specified. Existing paper files are reused.
- Neutral-filter entries are added for supported negative/medium/illuminant combinations only.
  The two negative aliases share their base's matching packs. Missing pairs use manual settings,
  and separate catalog categories retain upstream cinema usage (without rewriting profile metadata).
- Existing cartridge art and edge definitions are unchanged; imported IDs use the neutral
  cartridge placeholder and have no stock-specific edge. This is rendered by Filmroom's own
  pipeline, not the SpektraLab engine or a guarantee of pixel parity.

Re-run `python3 tools/generate-frame-profile-catalog.py` after changing the mirrored catalog or
neutral database. Validate Android selection, recipes, and asset fallback with
`SpektraLabCatalogExpansionHostTest`, and preview/export routes with
`cargo test --release -p film-engine --features precision-f64 --test profile_routes` from `native/`.

## Stock grain response

For only these 96 product catalog rows, Filmroom uses SpektraLab's pinned
`StockCatalog.json` grain response: the editor's retained grain amount is
multiplied by the row's `grainResponse` and clamped to 0–2 at runtime. The
14 imported monochrome rows use one grain layer; changing away from them
restores the current preset's stored layer controls. Original stock defaults
and the upstream emulsion data files remain unchanged. This aligns grain
controls, not random realizations, renderer implementations or output colors.

The runtime values feed both preview and full export. Export checkpoints
already hash the mirrored catalog and serialize the effective runtime grain
configuration; an old checkpoint on the previous data must restart rather
than reuse earlier pixels. The APK install manifest also covers the catalog,
and the encoded-payload cache is process-local. No preset/wire version or
film-log algorithm marker needs to change.
