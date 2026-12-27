#!/usr/bin/env bash
# Publisher convenience command for the local NixOS/ESP-IDF station. No USB, Git writes or publishing.
set -euo pipefail
umask 077
root=$(cd -- "$(dirname -- "$0")/.." && pwd -P)
cd "$root"
sdk="$HOME/.local/state/luna-tracker/esp-idf-5.5.2"
keys="$HOME/.local/share/luna-ota"
out="$root/android/radio"
fail() { printf '%s\n' "$*" >&2; exit 1; }
[[ $# == 1 ]] || fail 'Usage: bash firmware/prepare_android.sh first | BUILD | apk'

if [[ $1 != apk ]]; then
    [[ -t 0 && -t 1 ]] || fail 'Run privately in an interactive terminal.'
    [[ ! -e $out && ! -L $out ]] || fail 'Bundle already present. Use apk, or archive the previous bundle before a new firmware release.'
    [[ ! -L $keys ]] || fail 'Refusing a symlink for the key directory.'
    number=$1
    if [[ $1 == first ]]; then
        number=1
        [[ ! -e $keys/owner.pem && ! -e $keys/owner.pub ]] || fail 'Keys already exist. Never replace them. Use a numeric build with your existing keys.'
    fi
    [[ $number =~ ^[1-9][0-9]{0,9}$ && $number -le 2147483647 ]] || fail 'Expected a positive build number up to 2147483647.'
    if git cat-file -e HEAD:android/radio/release.properties 2>/dev/null; then
        previous=$(git show HEAD:android/radio/release.properties | sed -n 's/^build=//p')
        [[ $previous =~ ^[1-9][0-9]{0,9}$ && $number -gt $previous ]] || fail 'Use a strictly newer firmware build.'
    fi
    work=$(mktemp -d "$sdk/tmp/publisher.XXXXXXXX")
    (
        unset PYTHONHOME PYTHONPATH IDF_EXTRA_ACTIONS_PATH CMAKE_TOOLCHAIN_FILE CFLAGS CXXFLAGS LDFLAGS CC CXX
        export PATH="$sdk/venv/bin:$sdk/tools/xtensa-esp-elf/bin:$sdk/esp-idf/tools:/run/current-system/sw/bin"
        export IDF_PATH="$sdk/esp-idf" IDF_PYTHON_ENV_PATH="$sdk/venv" IDF_TOOLS_PATH="$sdk/tools"
        export IDF_TARGET=esp32s3 IDF_CCACHE_ENABLE=0 IDF_SKIP_CHECK_SUBMODULES=1 IDF_COMPONENT_MANAGER=0
        export PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1 CMAKE_POLICY_VERSION_MINIMUM=3.5 LC_ALL=C.UTF-8
        [[ $(git -C "$IDF_PATH" rev-parse HEAD) == 30aaf64524299d3bde422ca9a2848090d1bc5d0f &&
            $(idf.py --version) == 'ESP-IDF v5.5.2' ]] || fail 'Expected ESP-IDF v5.5.2.'
        cd firmware
        mkdir -p "$work/build/deps"
        cp "$sdk/cache/RadioLib.tar.gz" "$work/build/deps/RadioLib.tar.gz"
        if [[ $1 == first ]]; then
            if [[ ! -e $keys ]]; then mkdir -m 700 -p "$keys"; fi
            printf 'Creating your signing key. Keep the password and back up your encrypted key securely.\n'
            python ota_package.py keygen --private "$keys/owner.pem" --public "$keys/owner.pub"
        fi
        [[ -f $keys/owner.pem && ! -L $keys/owner.pem && -f $keys/owner.pub && ! -L $keys/owner.pub &&
            $(stat -c %s "$keys/owner.pub") == 65 ]] || fail 'Expected your existing owner key pair.'
        printf 'Building current checkout ll1-%s. Log: %s/build.log\n' "$number" "$work"
        idf.py -B "$work/build" -DLUNA_BUILD="$number" -DLUNA_OTA_PUBLIC_KEY="$keys/owner.pub" build >"$work/build.log" 2>&1
        printf 'Unlock your existing owner key to sign this release.\n'
        python android_bundle.py --build-dir "$work/build" --private "$keys/owner.pem" \
            --public "$keys/owner.pub" --out "$out"
    )
fi

# Never run Gradle in the signing environment. Only public, validated inputs are required here.
nix develop --offline --command bash -ec 'cd android && ./gradlew --offline -PrequireBundledFirmware=true \
    :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease'
printf 'Local debug APK: %s/android/app/build/outputs/apk/debug/app-debug.apk\n' "$root"
printf 'Release APK is unsigned. No device was accessed or release published.\n'
