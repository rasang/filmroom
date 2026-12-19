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
