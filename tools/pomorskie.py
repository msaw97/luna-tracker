# /// script
# requires-python = ">=3.11"
# dependencies = ["osmium==4.4.0", "shapely==2.2.0", "pyshp==3.2.0", "pmtiles==3.8.2", "mapbox-vector-tile==2.3.0"]
# ///
"""Build Luna's ODbL Pomorskie pack: nix shell nixpkgs#tilemaker -c uv run --script tools/pomorskie.py

Use --check to verify the installed archive without regenerating it. Keep the
pinned input cache: Geofabrik eventually expires old daily snapshots. Parallel
Tilemaker 3.2.0 can change feature ordering, so compare coverage, not digests.
"""

import argparse
import gzip
import hashlib
import json
import os
import resource
import shutil
import subprocess
import tempfile
from collections import Counter
from pathlib import Path

ANDROID = Path(__file__).resolve().parents[1] / "android"
WORK = ANDROID / "build/region-work"
TARGET = ANDROID / "build/bundled/maps/pomorskie.pmtiles"
STYLE = ANDROID / "app/src/main/assets/maps/shortbread.json"
GEOFABRIK = "https://download.geofabrik.de/europe/poland/"
SHORTBREAD = "https://raw.githubusercontent.com/shortbread-tiles/shortbread-tilemaker/67380ad1b437e60869a00a7da2270e8ea1bf687a/"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def fetch(url, digest):
    file = WORK / url.rsplit("/", 1)[1]
    if file.exists():
        with file.open("rb") as f:
            if hashlib.file_digest(f, "sha256").hexdigest() == digest:
                return file
    tmp = Path(file.name + ".part")
    subprocess.run(
        ["curl", "-fsSL", "--proto", "=https", "--max-filesize", "200000000", "-o", tmp, url],
        check=True,
    )
    with tmp.open("rb") as f:
        require(
            hashlib.file_digest(f, "sha256").hexdigest() == digest, f"unexpected SHA-256: {url}"
        )
    return tmp.replace(file)


def baltic(pbf, poly):
    # Close OSM coastlines against the exact extract polygon. The face that
    # contains offshore water also contains the lagoon, with islands as holes.
    import osmium
    import shapefile
    import shapely as s

    boundary = s.Polygon(
        [tuple(map(float, line.split())) for line in poly.read_text().splitlines()[2:-2]]
    )
    ways = (
        osmium.FileProcessor(pbf, osmium.osm.NODE | osmium.osm.WAY)
        .with_locations()
        .with_filter(osmium.filter.EntityFilter(osmium.osm.WAY))
        .with_filter(osmium.filter.TagFilter(("natural", "coastline")))
    )
    lines = s.MultiLineString([[(n.lon, n.lat) for n in way.nodes] for way in ways])
    coast = s.line_merge(lines, directed=True)
    faces = s.polygonize(s.get_parts(s.union_all([boundary.boundary, coast])))
    sea = next(p for p in faces.geoms if p.contains(s.Point(18.5, 55)))
    require(sea.is_valid and 1.2 < sea.area < 1.32 and len(sea.interiors) >= 7, "check coastline")
    with shapefile.Writer("baltic", shapeType=shapefile.POLYGON) as out:
        out.field("id", "N")
        out.shape(s.orient_polygons(sea, exterior_cw=True).__geo_interface__)
        out.record(1)


def generate():
    pbf = fetch(
        GEOFABRIK + "pomorskie/pomorskie-261223.osm.pbf",
        "f2cc17c707e3dd2ae1ce777019901d671f286ec7fe42f5ac5e32cf91d305089f",
    )
    poly = fetch(
        GEOFABRIK + "pomorskie.poly",
        "d8fcc27489d9fcbf74ba2e8ba5ba77b9edf7cac304885de0d7c39275c7e9bcdb",
    )
    lua = fetch(
        SHORTBREAD + "process.lua",
        "734ccf925cc0a697bf148632c425c1d1deb1835aa039f8f71979ed95a4b68570",
    )
    config = json.loads(
        fetch(
            SHORTBREAD + "config.json",
            "9f44bb078015f203a74f01e71c3e0a673262ccb7403453a16e283d11ce724169",
        ).read_text()
    )
    baltic(pbf, poly)
    for key in ("ocean", "ocean-low"):
        config["layers"][key]["source"] = "baltic.shp"
    settings = config["settings"]
    settings.pop("filemetadata")
    settings.pop("metadata")
    settings.update(
        name="Pomorskie · Shortbread",
        version="1.1",
        description="Województwo pomorskie, Polska · OpenStreetMap via Geofabrik 2026-12-23",
    )
    Path("settings.json").write_text(json.dumps(config))
    Path("languages.lua").write_text("return {}\n")
    subprocess.run(
        [
            "tilemaker",
            "--threads",
            "5",
            "--input",
            pbf,
            "--output",
            "raw.pmtiles",
            "--config",
            "settings.json",
            "--process",
            lua,
        ],
        check=True,
    )
    pack(Path("raw.pmtiles"), Path("stage.pmtiles"))


def pack(source, target):
    from pmtiles.reader import MmapSource, Reader, all_tiles
    from pmtiles.tile import zxy_to_tileid
    from pmtiles.writer import write

    # Cluster in Hilbert order, skip empty edge tiles and include local-only metadata.
    with source.open("rb") as f, write(target) as writer:
        src = MmapSource(f)
        reader = Reader(src)
        layers = reader.metadata()["vector_layers"]
        for layer in layers:
            if layer["id"] == "ocean":
                layer["minzoom"] = 0  # ocean-low is written into ocean at z0–7
        metadata = {
            "name": "Pomorskie · Shortbread",
            "version": "1.1",
            "format": "pbf",
            "type": "baselayer",
            "description": reader.metadata()["description"],
            "vector_layers": layers,
            "attribution": "© OpenStreetMap contributors · ODbL 1.0 · https://www.openstreetmap.org/copyright · Geofabrik",
        }
        for coords, blob in all_tiles(src):
            if gzip.decompress(blob):
                writer.write_tile(zxy_to_tileid(*coords), blob)
        writer.finalize(reader.header(), metadata)


def verify(path, style):
    from mapbox_vector_tile.Mapbox.vector_tile_pb2 import tile
    from pmtiles.reader import MmapSource, Reader, all_tiles

    required = {
        layer["source-layer"]
        for layer in json.loads(style.read_text())["layers"]
        if "source-layer" in layer
    }
    towns = {
        "Bytów",
        "Chojnice",
        "Człuchów",
        "Gdańsk",
        "Gdynia",
        "Kartuzy",
        "Kościerzyna",
        "Kwidzyn",
        "Lębork",
        "Malbork",
        "Nowy Dwór Gdański",
        "Pruszcz Gdański",
        "Puck",
        "Słupsk",
        "Sopot",
        "Starogard Gdański",
        "Sztum",
        "Tczew",
        "Wejherowo",
        "Hel",
        "Krynica Morska",
        "Łeba",
        "Ustka",
        "Miastko",
    }
    with path.open("rb") as f:
        src = MmapSource(f)
        r = Reader(src)
        h, m = r.header(), r.metadata()
        require(
            src(0, 8) == b"PMTiles\x03" and src(97, 5) == bytes([2, 2, 1, 0, 14]),
            "not gzip MVT z0–14",
        )
        end = 127
        for key in ("root", "metadata", "leaf_directory", "tile_data"):
            length = h[key + "_length"]
            require(h[key + "_offset"] == end and length > 0, "bad section: " + key)
            end += length
            if key == "root":
                require(end <= 16384, "oversize root")
        require(end == path.stat().st_size, "archive length")
        require(
            max(
                h["metadata_length"],
                len(gzip.decompress(src(h["metadata_offset"], h["metadata_length"]))),
            )
            <= 2**20,
            "metadata size",
        )
        require(
            set(m)
            == {"name", "description", "version", "format", "type", "attribution", "vector_layers"},
            "metadata keys",
        )
        extent = [h[key + "_e7"] / 1e7 for key in ("min_lon", "min_lat", "max_lon", "max_lat")]
        require(extent == [16.68672, 53.48060, 19.66069, 55.08543], "region bounds")
        declared = {layer["id"] for layer in m["vector_layers"]}
        zooms, counts, names = Counter(), Counter(), set()
        for (z, x, y), blob in all_tiles(src):
            decoded = tile.FromString(gzip.decompress(blob))
            require(decoded.IsInitialized() and decoded.layers, f"invalid tile: {z}/{x}/{y}")
            zooms[z] += 1
            for layer in decoded.layers:
                counts[layer.name] += len(layer.features)
                if layer.name == "place_labels" and z == 14:
                    names.update(v.string_value for v in layer.values)
        require(
            sum(zooms.values()) == h["addressed_tiles_count"] and set(zooms) == set(range(15)),
            "tile count",
        )
        require(required <= declared and all(counts[k] for k in required), "missing style layers")
        require(not towns - names, f"missing towns {towns - names}")
        print(extent, "zoom counts", sorted(zooms.items()), "town labels checked", len(towns))
        print("features across tiles:", counts)
        f.seek(0)
        print(path.stat().st_size, "bytes SHA-256:", hashlib.file_digest(f, "sha256").hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    os.environ.update(OPENBLAS_NUM_THREADS="1", OMP_NUM_THREADS="1", OSMIUM_POOL_THREADS="1")
    soft, hard = resource.getrlimit(resource.RLIMIT_AS)
    resource.setrlimit(resource.RLIMIT_AS, (min(i for i in [soft, 16_000_000_000] if i > 0), hard))
    # NixOS: binary wheels need the same shared libraries as Python and Tilemaker.
    if Path("/nix/store").exists():
        import ctypes
        import pyexpat
        import zlib

        paths = [pyexpat.__file__, zlib.__file__]
        if exe := shutil.which("tilemaker"):
            paths.append(exe)
        for line in subprocess.check_output(["ldd", *paths], text=True).splitlines():
            if line.strip().startswith(("libstdc++.so.6 => /", "libgcc_s.so.1 => /")):
                ctypes.CDLL(line.split()[2])
    if args.check:
        verify(TARGET, STYLE)
        return
    WORK.mkdir(parents=True, exist_ok=True)
    tempfile.tempdir = str(WORK)
    with tempfile.TemporaryDirectory(dir=WORK) as tmp:
        os.chdir(tmp)
        generate()
        stage = Path(tmp) / "stage.pmtiles"
        verify(stage, STYLE)
        TARGET.parent.mkdir(parents=True, exist_ok=True)
        stage.replace(TARGET)
        print(TARGET)
        os.chdir(WORK)


if __name__ == "__main__":
    main()
