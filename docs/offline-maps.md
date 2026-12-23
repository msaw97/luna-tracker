# Offline maps · first Polish region

The app reads a local **Shortbread vector PMTiles v3** archive using [MapLibre Native](https://maplibre.org/maplibre-native/android/examples/data/PMTiles/) (`org.maplibre.gl:android-sdk:12.3.1`). No tile service, location lookup, API key, browser or local HTTP server is needed. The map is separate from the APK. Without one, supplied fixes still appear against a blank background; with no fixes, an installed map opens on its own coverage. The center of a region is never a position marker.

## Get a public test map

Use Python 3 on the setup machine, from the repository root:

```sh
python3 tools/map_pack.py "$HOME/Downloads"
```

The destination directory must exist. This requests **one public city archive** from [BBBike Łódź](https://download.bbbike.org/osm/bbbike/Lodz/), not tiles. There are no coordinate parameters, accounts or tracking inputs. The script checks ZIP integrity, vector format and required layer IDs and writes `Lodz-<sha256>.pmtiles` without overwriting an existing file. The city extract changes over time. Alternatively, download the **PMTiles Shortbread** ZIP there and extract the `.pmtiles` file before selecting it. Do not select the ZIP, a PBF or a raster archive.

Transfer the file to local storage, e.g. Downloads on the Android emulator. For a test pack built locally in `android/build/maps/`, first confirm the Luna guest with `luna emulator install`, then run `adb -s emulator-5560 push android/build/maps/Lodz-*.pmtiles /sdcard/Download/`. This copies public data, not a radio configuration. In **Offline maps → Import PMTiles** (**Mapy offline → Importuj PMTiles**), choose it in the document picker. For the first install use the import button on the empty map. The original copy is no longer needed after a successful import. Check the stored size, **import** date (not data vintage), bounding box and available space under **Offline maps**.

## Behavior and limits

- The renderer uses only `pmtiles://file:///…` and packaged `asset://` glyphs. It accepts BBBike-style metadata including `vector_layers` with `streets`, `land`, `water_polygons` and `buildings`; compression must be none or gzip. It rejects TileJSON URL templates in the archive. Protomaps, OpenMapTiles and raster styles are not interchangeable with Shortbread.
- The picker requests local documents only. Import streams a new private file on a worker thread, checks reported length when available, leaves a 16 MiB reserve, checks the SHA-256 filename suffix if present, validates the header and bounded metadata, then requires a rendered basemap feature before atomically switching the active file. A failed or interrupted preview leaves the previous selection in place. The suffix detects accidental changes; it is **not** a signed manifest. Only load trusted files. The preview does not validate every tile.
- Pan/zoom to pause following. Recenter to fit the provided positions again. **Show entire region** returns to the coverage overview. A brown Luna marker indicates an old fix. Blue denotes the walker. A position outside the bounding box is reported; there is no fallback to online tiles.
- To check on the emulator, disable networking, leave both positions unavailable, import the archive, check Łódź street labels and paths at walking zoom, restart, and attempt to replace it with a truncated file. The previous map should still open. No GPS, sample route or radio hardware is required.

## Credits

Map data © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright), ODbL 1.0. Shortbread city extracts by [BBBike](https://extract.bbbike.org/) using tilemaker. Retain the attribution and comply with the ODbL when redistributing data. The local style is authored for this app. No sprite sheet is needed. The packaged Noto Sans Regular glyph ranges come from [Protomaps basemaps-assets](https://github.com/protomaps/basemaps-assets/tree/028c18f713baecad011301ff7a69acc39bcc2ae7/fonts); see the bundled [SIL Open Font License](../android/app/src/main/assets/maps/glyphs/OFL.txt). They include the Polish alphabet, not every world script.
