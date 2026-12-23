#!/usr/bin/env bash
# Build a separate development AVD for the pinned AOSP 16 phone image. No USB access.
set -euo pipefail
umask 077
root=${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker
out=$root/usb-host
sdk=$root/emulator/libexec/android-sdk
rel=system-images/android-36/default/x86_64
stock=$sdk/$rel
if [[ ! -f $stock/system.img || ! -d $root/android ]]; then
    echo 'Run luna setup android and luna setup emulator first.' >&2
    exit 1
fi
if [[ -e $out || -L $out ]]; then
    echo "Not overwriting $out" >&2
    exit 1
fi
if [[ ${1:-} != --build ]]; then
    pkgs=$(nix eval --impure --raw --expr '(builtins.getFlake (toString ./.)).inputs.nixpkgs.outPath')
    exec nix shell "$pkgs#android-tools" "$pkgs#openssl.bin" "$pkgs#e2fsprogs" "$pkgs#gptfdisk" -c bash "$0" --build
fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
# Layout and AVB sizes below are for this exact SDK build only. Fail closed on upgrades.
expected=e4a0d85f11c5996ff3eded87800ac55a441829fb193502841ea128af82027d86
printf '%s  %s\n' "$expected" "$stock/system.img" | sha256sum --check
sgdisk -p "$stock/system.img" | grep -Eq '1 +2048 +4095 +.* vbmeta$'
sgdisk -p "$stock/system.img" | grep -Eq '2 +4096 +3706879 +.* super$'
dd if="$stock/system.img" of=vbmeta.img bs=1M skip=1 count=1 status=none
dd if="$stock/system.img" of=super.img bs=1M skip=2 count=1808 status=none
# This device mounts vendor from super, not from the standalone SDK vendor.img.
lpdump super.img | grep -qF 'super: 3065856 .. 3263624: vendor (197768 sectors)'
lpunpack -p system -p vendor super.img .
old=$(avbtool calculate_vbmeta_digest --image vbmeta.img)
grep -qF "androidboot.vbmeta.digest=$old" "$stock/VerifiedBootParams.textproto"
test "$(stat -c%s vendor.img)" = $((197768 * 512))
avbtool erase_footer --image vendor.img
test "$(stat -c%s vendor.img)" = 99573760

# The kernel has xHCI. Enable Android's UsbHostManager for real device enumeration.
xml=/etc/permissions/android.hardware.usb.host.xml
(umask 022; printf '<permissions>\n    <feature name="android.hardware.usb.host" />\n</permissions>\n' > host.xml)
printf 'u:object_r:vendor_configs_file:s0\0' > label
printf 'write host.xml %s\nea_set -f label %s security.selinux\n' "$xml" "$xml" > edits
debugfs -w -f edits vendor.img
debugfs -R "dump $xml result.xml" vendor.img
debugfs -R "ea_get -f result.label $xml security.selinux" vendor.img
cmp host.xml result.xml
cmp label result.label
e2fsck -fn vendor.img

# Create a disposable development signing key, never the app release key. Keep verity on.
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:4096 -out dev.pem 2>keygen.log
avbtool add_hashtree_footer --image vendor.img --partition_name vendor --partition_size $((197768 * 512)) \
    --hash_algorithm sha256 --do_not_generate_fec --key dev.pem --algorithm SHA256_RSA4096
avbtool verify_image --image vendor.img --key dev.pem
avbtool make_vbmeta_image --output new.img --algorithm SHA256_RSA4096 --key dev.pem \
    --include_descriptors_from_image vbmeta.img --include_descriptors_from_image vendor.img
for part in vbmeta new; do
    avbtool info_image --image "$part.img" > "$part.txt"
    grep 'Partition Name:' "$part.txt" | sort > "$part.names"
done
cmp vbmeta.names new.names
grep -q '^Flags: *0$' new.txt
grep -qF "$(avbtool info_image --image vendor.img | grep 'Root Digest:')" new.txt
new=$(avbtool calculate_vbmeta_digest --image new.img)
size=$((6848 - 5120 + $(stat -c%s new.img)))
cp --reflink=auto --no-preserve=mode "$stock/system.img" guest.img
dd if=new.img of=guest.img bs=1M seek=1 conv=notrunc status=none
dd if=vendor.img of=guest.img bs=4096 seek=$(((4096 + 3065856) / 8)) conv=notrunc status=none

# Isolate the SDK view and all AVD data. Reuse luna's normal USB and ADB checks.
mkdir "$out"
state=$out/state/luna-tracker
view=$state/emulator/libexec/android-sdk
image=$view/$rel
mkdir -p "$image"
ln -s "$root/android" "$state/android"
ln -s "$root/emulator/bin" "$state/emulator/bin"
for f in "$sdk"/*; do
    [[ ${f##*/} == system-images ]] || ln -s "$f" "$view/"
done
for f in "$stock"/*; do
    case ${f##*/} in system.img|VerifiedBootParams.textproto) continue ;; esac
    ln -s "$f" "$image/"
done
mv guest.img "$image/system.img"
sed -e "s/$old/$new/g" -e "s/vbmeta.size=6848/vbmeta.size=$size/g" \
    "$stock/VerifiedBootParams.textproto" > "$image/VerifiedBootParams.textproto"
XDG_STATE_HOME=$out/state luna setup emulator
printf 'Use this guest in a development shell with: export XDG_STATE_HOME=%q\n' "$out/state"
