# Offline maps · Poland, Ukraine and other European countries

[Documentation](../README.md#documentation) · [Android installation](installation.md#android-apk) · [Contact and fix age](architecture.md#contact-and-fix-age) · [Validation plan](plan.md#offline-maps)

**A map adds background detail, not a position.** Tracking works offline. Without a map, fixes still appear on a blank background. The center of a region is never a position marker.

## Choose a map on Android

Open **Offline maps** (**Mapy offline**) on the map screen or in a saved route. The catalog is built into the app. Browsing it does not send a search request.

| Section | Available maps |
|---|---|
| Poland (**Polska**) | Whole country (about 1.57 GB), 16 voivodeships and smaller city extracts |
| Ukraine (**Ukraina**) | Whole country (about 916 MB) or Kyiv (about 15 MB) |
| Other (**Pozostałe**) | 43 more [European country packages](https://data.bbbike.org/osm/region/europe/), listed alphabetically |

Sizes vary. BBBike extracts do not guarantee complete coverage or define borders.

### Download a region

1. Allow roughly **twice the indicated size plus a 16 MiB reserve**. Size limits are 64 MiB per city, 512 MiB per province and 4 GiB per country.
2. Tap **Download** (**Pobierz**). Keep the map screen open during download and verification. You can cancel a download, but you cannot resume it.
3. The app checks lengths, the exact ZIP member, CRC and archive format, then removes the temporary ZIP. The verified map opens automatically and stays in app-private storage after restart.

Each download requests one Shortbread ZIP over HTTPS from `data.bbbike.org` (country or voivodeship) or `download.bbbike.org` (city). The app accepts no redirects, server-provided paths or styles. The provider sees the IP address and chosen pack, not GPS fixes, the map viewport or radio data.

Android’s `INTERNET` permission covers these optional downloads, [app updates](installation.md#in-app-updates) and [local Wi-Fi firmware transfers](ota.md). Neither tracking nor map display needs internet access.

### Manage saved maps

| Action | Result |
|---|---|
| **Use** (**Użyj**) | Switch to a saved map without downloading. A bundled Pomorskie map appears here instead of in the download list. |
| **Remove** (**Usuń**) | Delete an inactive download. To remove the current download, switch to another map first. |
| **From file** (**Z pliku**) | Import a [trusted local file](#get-a-public-test-map-for-local-import). A successful import replaces only the previous local import, not downloaded regions. |

Clearing app data removes downloaded and imported files.

### Navigate the map

Pan or zoom to pause following. Recenter to fit the available positions again. **Show entire region** returns to the coverage overview. Brown marks Luna’s last known position when the fix is no longer current. Blue marks the walker. The app warns when a position is outside the bounding box and never falls back to online tiles.

## Language

Open **Map → Settings → App → App language** (**Mapa → Ustawienia → Aplikacja → Język aplikacji**). The default follows the system. Choose **Polski** or **English** to change only Luna Tracker. On Android 13 and later, Android’s per-app language setting controls the same preference.

## Luna’s trail

1. Open **Map → Settings → App** (**Mapa → Ustawienia → Aplikacja**).
2. Hide the trail or choose **Dots** or **Path**. The default is **10 positions shown as dots**.
3. With the trail enabled, enter the **Maximum number of positions** (2–16,384, including the latest marker). Tap **Done** or close the panel.

Each new GPS fix fades older dots or segments and drops the oldest point once the limit is reached. Status packets and repeated timestamps do not advance the trail. **Path** draws straight lines between fixes. It does not reconstruct the route.

Changes take effect immediately, even offline, without a radio command. Only display preferences persist. Recent fixes stay in memory up to the selected limit, and each new USB session starts empty. Raising the limit makes room for future fixes without loading points from History. The trail does not affect the phone marker or camera framing.

## Route history

**History → Save routes** (**Historia → Zapisuj trasy**) is **off by default**. Enable it to save new, mappable fixes from Luna, starting with the next fix. The receiver service never records phone locations or copies earlier points from the live trail. No new permissions or radio commands are required.

```mermaid
flowchart LR
    Fix["New Luna fix"] --> Live["Live trail in memory"]
    Live --> View["Dots, path or hidden"]
    Fix --> Save{"Save routes on?"}
    Save -->|"Yes"| Route["Store mappable fixes on this phone"]
    Save -->|"No"| Skip["No history write"]
```

Leaving the tab or hiding the trail does not stop recording. The app stores routes in a private SQLite database in Android’s no-backup directory. It stores the switch separately in the same directory so you can turn saving off even if the route list is unreadable.

### When a new route starts

The first saved point starts a route. The next saved fix starts a new one after any of these events:

- You reconnect, turn saving off and back on, or delete the current route.
- GPS timestamps are **at least 15 minutes apart**.
- The route crosses the antimeridian or a measurement cannot be projected onto the map. The app avoids drawing a line across the map.
- A write fails. Live reception continues, and the next successful write starts another route.

### Review or delete a route

Tap a route to see its start and last point on the active offline map. The line remains visible without map coverage. Return with **All routes** or Android Back.

| Detail | How to read it |
|---|---|
| One fix | One marker and its time, without distance or duration. |
| Time | Times are local. Duration spans the first and last fix. |
| Distance | The sum of straight-line legs between fixes can include GPS drift or miss turns. |
| Long walks | The detail map shows every fix up to 16,384 points. Beyond that, it simplifies the display in chronological order, preserving both endpoints and the route bounds. Storage and distance still include every saved point. |

Turning saving off keeps existing routes. **Delete route** removes only the selected route and its points after confirmation.

## Include Pomorskie in a local APK

Prepare the data once from the repository root, before running `luna apk` or `luna deploy`:

```sh
nix shell nixpkgs#tilemaker -c uv run --script tools/pomorskie.py
nix shell nixpkgs#tilemaker -c uv run --script tools/pomorskie.py --check
```

1. **Build.** The first command needs network access or cached inputs and a recent tilemaker (tested with 3.2.0). It uses pinned [Geofabrik](https://download.geofabrik.de/europe/poland.html) OSM data from 2026-12-23 and a Shortbread profile. Keep the ignored `android/build/region-work` input cache because daily snapshots expire.
2. **Verify.** The second command checks the tiles, layers and representative town labels.

Only `android/build/bundled/maps/pomorskie.pmtiles` goes into the APK, never arbitrary local packs. The APK and its seekable private copy each take about 88 MB extra. The generated data is not in Git. A clean checkout or CI build without this step offers Pomorskie for download instead.

## Get a public test map for local import

### Prepare the Łódź file

Use Python 3 on the setup machine, from the repository root. The destination directory must exist.

```sh
python3 tools/map_pack.py "$HOME/Downloads"
```

The script requests **one public city archive** from [BBBike Łódź](https://download.bbbike.org/osm/bbbike/Lodz/), not individual tiles. It uses no coordinate parameters, accounts or tracking inputs. It checks ZIP integrity, vector format and required layer IDs, then writes `Lodz-<sha256>.pmtiles` without overwriting an existing file. The city extract changes over time.

Alternatively, download the **PMTiles Shortbread** ZIP there and extract the `.pmtiles` file. **Do not select the ZIP, a PBF or a raster archive.**

### Transfer and import

1. Transfer the file to local storage, for example Downloads on the Android emulator. For a test pack built locally in `android/build/maps/`, first confirm the Luna guest with `luna emulator install`, then run `adb -s emulator-5560 push android/build/maps/Lodz-*.pmtiles /sdcard/Download/`. This copies public data, not a radio configuration.
2. Open **Offline maps → From file** (**Mapy offline → Z pliku**) and choose the extracted file in the document picker. The same button is available when no map is installed.
3. Under **Offline maps**, check the stored size, **import** date (not data vintage), bounding box and available space. After a successful import, the original copy is no longer needed.

## Behavior and limits

### Supported archives

[MapLibre Native](https://maplibre.org/maplibre-native/android/examples/data/PMTiles/) (`org.maplibre.gl:android-sdk:12.3.1`) reads local **Shortbread vector PMTiles v3** archives. The renderer uses only `pmtiles://file:///…` and packaged `asset://` glyphs. It needs no tile service, location lookup, API key, browser or local HTTP server.

- BBBike-style metadata must include `vector_layers` with `streets`, `land`, `water_polygons` and `buildings`. Compression must be none or gzip.
- The app rejects TileJSON URL templates in the archive. Protomaps, OpenMapTiles and raster styles are not interchangeable with Shortbread.

### Import checks

**Only load trusted files.** A SHA-256 filename suffix detects accidental changes. It is **not** a signed manifest. The preview does not validate every tile.

```mermaid
flowchart TD
    File["Local .pmtiles file"] --> Copy["Copy to private storage"]
    Copy --> Check{"File checks pass?"}
    Check -->|"Yes"| Preview{"Basemap feature renders?"}
    Preview -->|"Yes"| Switch["Switch to the new map atomically"]
    Check -->|"No"| Keep["Keep the previous selection"]
    Preview -->|"No or interrupted"| Keep
```

The picker requests local documents only. A worker thread streams the file, checks the reported length when available and leaves a 16 MiB reserve. It verifies the SHA-256 suffix if present and validates the header and bounded metadata. The app switches maps only after rendering a basemap feature. A failed or interrupted preview leaves the previous selection in place.

### Offline emulator check

1. Disable networking and leave both positions unavailable. No GPS, sample route or radio hardware is required.
2. Import the archive and check Łódź street labels and paths at walking zoom.
3. Restart, then try to replace the map with a truncated file. The previous map should still open.

## Credits

**Map data** © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright), ODbL 1.0. [BBBike](https://extract.bbbike.org/) supplies the Shortbread downloads. The bundled pack derives from Geofabrik using tilemaker. When bundled, the APK contains the unencrypted database at `assets/maps/pomorskie.pmtiles`.

The map databases are available under ODbL 1.0, separately from application code. Retain the attribution and comply with the ODbL share-alike and database access requirements when redistributing data.

**Style and fonts.** The local style was written for this app and needs no sprite sheet. The packaged Noto Sans Regular glyph ranges come from [Protomaps basemaps-assets](https://github.com/protomaps/basemaps-assets/tree/028c18f713baecad011301ff7a69acc39bcc2ae7/fonts). See the bundled [SIL Open Font License](../android/app/src/main/assets/maps/glyphs/OFL.txt). They include the Polish alphabet, not every world script.
