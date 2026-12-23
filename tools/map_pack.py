"""Download BBBike's ready-made public Łódź city extract, not individual tiles."""

import argparse
import gzip
import hashlib
import io
import json
import struct
import urllib.request
import zipfile
from pathlib import Path

URL = "https://download.bbbike.org/osm/bbbike/Lodz/Lodz.osm.pmtiles-shortbread.zip"
LIMIT = 64 * 1024 * 1024


def fetch() -> bytes:
    with urllib.request.urlopen(URL, timeout=90) as response:
        data = response.read(LIMIT + 1)
    if len(data) > LIMIT:
        raise ValueError("Oversize download")
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        member = archive.getinfo("Lodz-pmtiles-shortbread/Lodz.pmtiles")
        if member.file_size > LIMIT:
            raise ValueError("Oversize extract")
        pack = archive.read(member)  # checks ZIP CRC; never extract supplied paths
    if pack[:8] != b"PMTiles\x03" or pack[97:100] != bytes([2, 2, 1]):
        raise ValueError("Expected gzip vector PMTiles v3")
    start, size = struct.unpack_from("<QQ", pack, 24)
    with gzip.GzipFile(fileobj=io.BytesIO(pack[start : start + size])) as metadata:
        layers = json.loads(metadata.read(1024 * 1024))["vector_layers"]
    if not {"streets", "land", "water_polygons", "buildings"} <= {layer["id"] for layer in layers}:
        raise ValueError("Expected Shortbread layers")
    return pack


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="existing output directory outside the APK")
    args = parser.parse_args()
    pack = fetch()
    digest = hashlib.sha256(pack).hexdigest()
    target = args.directory / f"Lodz-{digest}.pmtiles"
    with target.open("xb") as output:
        output.write(pack)
    print(f"{target} ({len(pack):,} bytes)")
    print("Map data © OpenStreetMap contributors (ODbL): https://www.openstreetmap.org/copyright")
    print("Shortbread extract by BBBike: https://download.bbbike.org/osm/bbbike/Lodz/")


if __name__ == "__main__":
    main()
