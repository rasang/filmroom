#!/usr/bin/env python3
"""Stage licensed calibration data and its stock/output inventory for the APK."""

import argparse
import json
import struct
import zipfile
from pathlib import Path, PurePosixPath

BASE = "assets/fotufilm/"
CONFIG_BYTES = 18281 * 4


def push_stops(data):
    if not data.startswith(b"PCH1"):
        raise ValueError("unsupported push calibration")
    count, = struct.unpack_from("<I", data, 4)
    offset = 8
    stocks = {}
    for _ in range(count):
        length, = struct.unpack_from("<I", data, offset)
        offset += 4
        name = data[offset:offset + length].decode("ascii")
        offset += length
        conditions, = struct.unpack_from("<I", data, offset)
        offset += 4
        values = [0.0]
        for _ in range(conditions):
            stops, blocks = struct.unpack_from("<fI", data, offset)
            offset += 8
            values.append(stops)
            for _ in range(blocks):
                _, size = struct.unpack_from("<II", data, offset)
                offset += 8 + size * 4
        stocks[name] = sorted(set(values))
    if offset != len(data):
        raise ValueError("invalid push calibration size")
    return stocks


def stage(archive, target):
    media = {}
    with zipfile.ZipFile(archive) as apk:
        for entry in apk.infolist():
            if entry.is_dir() or not entry.filename.startswith(BASE):
                continue
            name = PurePosixPath(entry.filename[len(BASE):])
            if any(p in ("", ".", "..") for p in name.parts) or name.is_absolute():
                raise ValueError("invalid Fotufilm asset name")
            if name.name == "config.f32":
                group, stock, paper, _ = name.parts
                if group != "cfg" or entry.file_size != CONFIG_BYTES:
                    raise ValueError(f"invalid Fotufilm v1.16 calibration {name}")
                meta = dict(
                    row.split("=", 1) for row in apk.read(BASE + str(name.parent / "meta.txt"))
                    .decode("ascii").splitlines() if "=" in row
                )
                if meta.get("config_count", "18281") != "18281" or meta.get("layout", "planar") != "planar":
                    raise ValueError(f"invalid Fotufilm metadata {name}")
                media.setdefault(stock, []).append(paper)
            output = target / "fotufilm" / Path(*name.parts)
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(apk.read(entry))
        calibration = push_stops(apk.read(BASE + "push.bin"))
        stocks = []
        for row in apk.read(BASE + "catalog.txt").decode("utf-8").splitlines():
            if not row:
                continue
            stock, name, subtitle, bw, slide, instant = row.split("|")
            supported = sorted(media[stock])
            if "screen" not in supported:
                raise ValueError(f"missing digital reference for {stock}")
            stocks.append({
                "id": stock, "name": name, "subtitle": subtitle,
                "monochrome": bw == "1", "reversal": slide == "1", "instant": instant == "1",
                "media": supported, "push": calibration.get(stock, [0.0]),
            })
        if len(stocks) != 47 or len(media) != 47:
            raise ValueError("incomplete Fotufilm catalogue")
        (target / "fotufilm" / "catalog.json").write_text(
            json.dumps(stocks, ensure_ascii=False, separators=(",", ":")), encoding="utf-8"
        )
        print(f"Staged {len(stocks)} Fotufilm stocks and {sum(map(len, media.values()))} calibrations")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("archive", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    stage(args.archive, args.destination)
