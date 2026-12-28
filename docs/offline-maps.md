# Offline maps · Poland, Ukraine and other European countries

The app reads a local **Shortbread vector PMTiles v3** archive using [MapLibre Native](https://maplibre.org/maplibre-native/android/examples/data/PMTiles/) (`org.maplibre.gl:android-sdk:12.3.1`). No tile service, location lookup, API key, browser or local HTTP server is needed. With no archive, supplied fixes still appear against a blank background. The center of a region is never a position marker.

## Language

**Map → Settings → App → App language** (**Mapa → Ustawienia → Aplikacja → Język aplikacji**) follows the system by default. Choose **Polski** or **English** to change only Luna Tracker. On Android 13 and later, Android’s per-app language setting controls the same preference.

## Luna’s trail

Open **Map → Settings → App** (**Mapa → Ustawienia → Aplikacja**) to hide the trail or switch between **Dots** and **Path**. Enter the **Maximum number of positions** (2–16,384, including the latest marker) and tap **Done** or close the panel. The default is 10 positions shown as dots. Each new GPS fix fades the older dots or line segments and drops the oldest one once the limit is reached. Status packets and repeated timestamps do not advance the trail. The path joins successive fixes with straight lines, not a reconstruction of the route.

These preferences take effect immediately, even offline, without sending a command to the tracker. The live trail only saves its display preferences. The live trail keeps recent fixes in memory up to the selected limit. Increasing the limit adds room for future fixes; it does not load points from History. A new USB session starts empty. The phone marker and camera framing are independent of the trail.

## Route history

**History → Save routes** (**Historia → Zapisuj trasy**) is off by default. When enabled, the receiver service saves new, mappable GPS measurements from Luna to a private SQLite database in Android’s no-backup directory. It does not backfill the live trail or record the phone’s location. Leaving the tab or hiding the trail does not stop recording. No new permissions or radio commands are required.

A route starts at the first saved point. Reconnecting, toggling saving off and back on, deleting the current route or a gap of at least 15 minutes between GPS timestamps starts a new route at the next fix. The app also splits at the antimeridian or an unprojectable measurement rather than drawing across the map. Times are local; duration spans the first and last fix. Distance sums straight-line legs between measurements and can include GPS drift or miss turns.

Tap a route to see its start and last point on the active offline map. With no coverage the line is still visible. A single fix shows one marker and its time, not a distance or duration. The detail map shows every fix up to 16,384 points. For longer walks the display is simplified in chronological order, preserving both endpoints and the route bounds. Storage and distance always include every saved point. Return with **All routes** or Android Back.

Turning saving off keeps existing routes. **Delete route** removes just the selected route and its points after confirmation. The switch is stored separately from SQLite in the same no-backup directory, so saving can be disabled even if the route list is unreadable. A failed write ends the current route; live reception continues and the next successful fix starts another route.

## Choose a map on Android

Open **Mapy offline** (Offline maps) on the map screen or in a saved route. The catalog is part of the app, not an online search. **Polska** and **Ukraina** each have their own section. **Pozostałe** (Other) lists the remaining 43 [European country packages](https://data.bbbike.org/osm/region/europe/) alphabetically. These are BBBike extracts, not a guarantee of complete coverage or a statement about borders. Poland also has 16 voivodeships and smaller city extracts. For Ukraine choose the country (~916 MB) or just Kyiv (~15 MB). Country sizes vary; Poland is about 1.57 GB.

- **Pobierz** (Download) fetches one Shortbread ZIP over HTTPS from `data.bbbike.org` (country or voivodeship) or `download.bbbike.org` (city). The provider sees the IP address and chosen pack, not GPS fixes, map viewport or radio data. Tracking and map display do not require connectivity. The Android INTERNET permission covers these optional downloads, [app updates](installation.md#in-app-updates) and the [local Wi-Fi firmware transfer](ota.md).
- Keep the map screen open during download and verification. Allow roughly twice the indicated size plus a 16 MiB reserve. The temporary ZIP is removed after extraction. Downloads are cancellable, not resumable. The app checks lengths, the exact member, CRC and the archive format before switching. Size limits are 64 MiB per city, 512 MiB per province and 4 GiB per country. No redirects, server-provided paths or styles are used.
- The new map opens automatically and stays in app-private storage after restart. **Użyj** (Use) switches without downloading. **Usuń** (Remove) deletes an inactive download. Switch first to remove the current download. **Z pliku** (From file) keeps a separate local import slot. A bundled Pomorskie map appears in the saved list instead of the downloads list. Clearing app data removes downloaded and imported files.

## Include Pomorskie in a local APK

Prepare the data once from the repository root, before running `luna apk` or `luna deploy`:

```sh
nix shell nixpkgs#tilemaker -c uv run --script tools/pomorskie.py
nix shell nixpkgs#tilemaker -c uv run --script tools/pomorskie.py --check
```

The first command needs network access or cached inputs and a recent tilemaker (tested with 3.2.0). It uses pinned [Geofabrik](https://download.geofabrik.de/europe/poland.html) OSM data from 2026-12-23 and a Shortbread profile. Keep the ignored `android/build/region-work` input cache; daily snapshots expire. The second command checks the resulting tiles, layers and representative town labels. Only `android/build/bundled/maps/pomorskie.pmtiles` is copied into the APK, never arbitrary local packs. The APK and its seekable private copy each take about 88 MB extra. The generated data is not in Git. A clean checkout or CI build without this step offers Pomorskie for download instead.

## Get a public test map for local import

Use Python 3 on the setup machine, from the repository root:

```sh
python3 tools/map_pack.py "$HOME/Downloads"
```

The destination directory must exist. This requests **one public city archive** from [BBBike Łódź](https://download.bbbike.org/osm/bbbike/Lodz/), not tiles. There are no coordinate parameters, accounts or tracking inputs. The script checks ZIP integrity, vector format and required layer IDs and writes `Lodz-<sha256>.pmtiles` without overwriting an existing file. The city extract changes over time. Alternatively, download the **PMTiles Shortbread** ZIP there and extract the `.pmtiles` file before selecting it. Do not select the ZIP, a PBF or a raster archive.

Transfer the file to local storage, e.g. Downloads on the Android emulator. For a test pack built locally in `android/build/maps/`, first confirm the Luna guest with `luna emulator install`, then run `adb -s emulator-5560 push android/build/maps/Lodz-*.pmtiles /sdcard/Download/`. This copies public data, not a radio configuration. In **Offline maps → From file** (**Mapy offline → Z pliku**), choose it in the document picker. The same button is available when no map is installed. The original copy is no longer needed after a successful import. Check the stored size, **import** date (not data vintage), bounding box and available space under **Offline maps**.

## Behavior and limits

- The renderer uses only `pmtiles://file:///…` and packaged `asset://` glyphs. It accepts BBBike-style metadata including `vector_layers` with `streets`, `land`, `water_polygons` and `buildings`; compression must be none or gzip. It rejects TileJSON URL templates in the archive. Protomaps, OpenMapTiles and raster styles are not interchangeable with Shortbread.
- The picker requests local documents only. Import streams a new private file on a worker thread, checks reported length when available, leaves a 16 MiB reserve, checks the SHA-256 filename suffix if present, validates the header and bounded metadata, then requires a rendered basemap feature before atomically switching the active file. A failed or interrupted preview leaves the previous selection in place. The suffix detects accidental changes; it is **not** a signed manifest. Only load trusted files. The preview does not validate every tile.
- Pan/zoom to pause following. Recenter to fit the provided positions again. **Show entire region** returns to the coverage overview. A brown Luna marker indicates an old fix. Blue denotes the walker. A position outside the bounding box is reported; there is no fallback to online tiles.
- To check on the emulator, disable networking, leave both positions unavailable, import the archive, check Łódź street labels and paths at walking zoom, restart, and attempt to replace it with a truncated file. The previous map should still open. No GPS, sample route or radio hardware is required.

## Credits

Map data © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright), ODbL 1.0. Shortbread downloads by [BBBike](https://extract.bbbike.org/); bundled pack derived from Geofabrik using tilemaker. The map databases are available under ODbL 1.0, separately from application code. Retain the attribution and comply with the ODbL share-alike and database access requirements when redistributing data. The APK contains the unencrypted database at `assets/maps/pomorskie.pmtiles` when bundled. The local style is authored for this app. No sprite sheet is needed. The packaged Noto Sans Regular glyph ranges come from [Protomaps basemaps-assets](https://github.com/protomaps/basemaps-assets/tree/028c18f713baecad011301ff7a69acc39bcc2ae7/fonts); see the bundled [SIL Open Font License](../android/app/src/main/assets/maps/glyphs/OFL.txt). They include the Polish alphabet, not every world script.
