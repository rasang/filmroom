#!/usr/bin/env python3
"""Check the imported profile inventory against authored assets without double-counting formats."""
from argparse import ArgumentParser
from hashlib import sha256
from pathlib import Path
import json

REPO = Path(__file__).resolve().parents[2]
ASSETS = REPO / "app/src/main/assets"

def read(path):
    return json.loads(path.read_text(encoding="utf-8"))

def require(result, msg):
    if not result:
        raise ValueError(msg)

def check():
    catalog = read(ASSETS / "engine-data/profile_catalog.json")["profiles"]
    all_ids = {r["id"] for r in catalog}
    ids = {r["id"] for r in catalog if r.get("source") == "spektralab-2.5"}
    ledger = read(REPO / "docs/evidence/spektralab-assets/coverage.json")
    keys = {r["id"] for r in ledger}
    require(len(ids) == len(ledger) == 96 and keys == ids, "Coverage must enumerate exactly 96 imported profile IDs")
    roll = read(ASSETS / "film-rolls/spektralab-expansion.json")
    still = read(ASSETS / "fixed135/spektralab-expansion.json")
    aliases = roll["legacyPhysicalAliases"]
    require(aliases == still["physicalAliases"], "Physical aliases are inconsistent")
    require(all(k in ids and target in all_ids - ids for k, target in aliases.items()), "Unknown or chained physical alias")
    physical_roll = {r["profile_id"]: r["physical_stock_id"] for r in roll["assets"]}
    require(len(physical_roll) == len(roll["assets"]), "Duplicate physical model entry")
    still_ids = {r["stock"] for r in still["assets"]}
    require(physical_roll.keys() <= ids and still_ids <= ids, "Unexpected expansion asset profile")
    models, edges, media_files, cinema_files, small_files = set(), set(), set(), set(), set()
    for row in ledger:
        stock = row["id"]
        model_state = "not_verified"
        still_state = row["edge_135"]
        has_edge = False
        if stock in aliases:
            target = aliases[stock]
            require(stock not in still_ids and stock not in physical_roll, f"{stock} aliases and duplicates artwork")
            model_state = "alias:" + target
            require(still_state == model_state, f"{stock} alias was marked as another edge")
            has_edge = True
        elif stock in still_ids:
            require(still_state == "atlas:" + stock, f"{stock} 135 ledger disagrees with asset manifest")
            has_edge = True
        else:
            require(still_state in ("not_verified", "non_135", "not_applicable"), f"Unsupported 135 coverage: {stock}")
        if stock in physical_roll:
            model_state = "asset:" + physical_roll[stock]
        require(row["roll"] == model_state, f"{stock} model ledger disagrees with asset manifest")
        if model_state != "not_verified":
            models.add(stock)
        for field, modes, evidence, folder, used in (
            ("edge_120", "edge_120_modes", "edge_120_evidence", "medium120", media_files),
            ("edge_cinema35", "edge_modes", "edge_evidence", "cinema35", cinema_files),
            ("edge_cinema8", "edge_cinema8_modes", "edge_cinema8_evidence", "cinema8", small_files),
        ):
            state = row.get(field, "not_verified")
            if state == "not_verified":
                require(evidence not in row and modes not in row, f"{stock} claims evidence without a route")
                continue
            require(state == "atlas:" + stock, f"{stock} carries an unknown {field} state")
            routes = set(row[modes])
            require(bool(routes) and routes <= {"direct", "print"}, f"{stock} has an invalid route")
            path = (REPO / row[evidence]).resolve()
            require(path.is_relative_to(ASSETS / folder) and path not in used, f"Bad or duplicate evidence path: {stock}")
            used.add(path)
            info = read(path)
            if folder == "medium120":
                require(info["stock"] == stock and routes == set(info.get("allowed_routes", routes)), f"{stock} route/evidence mismatch")
                art = (ASSETS / info["path"]).resolve()
            else:
                require(info["registered"] is True and info["asset"].startswith(stock + "-"), f"{stock} cinema evidence mismatch")
                if folder == "cinema8":
                    require(info["stock"] == stock and routes == set(info["allowed_routes"]), f"{stock} Super 8 route/evidence mismatch")
                art = (path.parent / info["asset"]).resolve()
            require(art.is_relative_to(ASSETS / folder) and sha256(art.read_bytes()).hexdigest() == info["sha256"], f"{stock} evidence/image digest mismatch")
            has_edge = True
        if has_edge:
            edges.add(stock)
    require(media_files == {p.resolve() for p in (ASSETS/"medium120").glob("v*/*-evidence.json")}, "An authored 120 edge is missing from the ledger")
    require(cinema_files == {p.resolve() for p in (ASSETS/"cinema35").glob("*-evidence.json")}, "An authored cinema edge is missing from the ledger")
    require(small_files == {p.resolve() for p in (ASSETS/"cinema8").glob("*-evidence.json")}, "An authored Super 8 edge is missing from the ledger")
    return ids, models, edges

if __name__ == "__main__":
    ap = ArgumentParser(description=__doc__)
    ap.add_argument("--require-all-profiles", action="store_true", help="Fail if any imported profile lacks model or any evidenced edge; this does not verify all format/route obligations")
    args = ap.parse_args()
    try:
        ids, models, edges = check()
        print(f"{len(ids)} selectable profiles: model {len(models)}, edge {len(edges)}, both {len(models & edges)}")
        if args.require_all_profiles:
            require(models == edges == ids, "Missing model: " + ", ".join(sorted(ids-models)) + "\nMissing edge: " + ", ".join(sorted(ids-edges)))
    except (ValueError, OSError, KeyError) as exc:
        ap.exit(1, f"{exc}\n")
