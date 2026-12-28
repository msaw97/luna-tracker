#!/usr/bin/env bash
# Run inside the pinned ESP-IDF environment, never with owner credentials.
set -euo pipefail
cd "$(dirname "$0")"
[[ $(idf.py --version) == 'ESP-IDF v5.5.2' ]] || { echo 'Expected ESP-IDF v5.5.2' >&2; exit 1; }
export IDF_TARGET=esp32s3 IDF_COMPONENT_MANAGER=0 IDF_CCACHE_ENABLE=0
export PYTHONDONTWRITEBYTECODE=1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
build="$work/build"
if [[ -n ${RADIOLIB_ARCHIVE:-} ]]; then
    # Offline test station. CMake verifies the same pinned digest as for a fresh download.
    mkdir -p "$build/deps"
    cp "$RADIOLIB_ARCHIVE" "$build/deps/RadioLib.tar.gz"
fi
public=''
case "$1" in
    plain) ;;
    ota) public="$work/radio.pub"; python ci_radio.py public "$public" ;;
    *) exit 2 ;;
esac
idf.py -B "$build" -DLUNA_BUILD="${RADIO_BUILD:?}" -DLUNA_OTA_PUBLIC_KEY="$public" build
test -s "$build/luna-link.bin"
if [[ $1 == ota ]]; then
    # Check all five files, including rollback configuration, before offering a candidate.
    python factory_package.py --build-dir "$build" --public "$public" --out "$work/checked.lunafactory"
    if [[ ${CANDIDATE:-false} == true ]]; then
        out="${CANDIDATE_DIR:?}"
        mkdir "$out"
        cd "$build"
        cp --parents sdkconfig bootloader/bootloader.bin partition_table/partition-table.bin \
            ota_data_initial.bin luna-link.bin "$out/"
    fi
fi
