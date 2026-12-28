"""Public CI inputs and release selection. No private key, device or Git write."""

import json
import os
import re
import subprocess
import sys
import tempfile
from hashlib import sha256
from pathlib import Path

import android_bundle as android
import factory_package as factory
import ota_package as ota
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

REPO = 'msaw97/luna-tracker'
ROOT = Path(__file__).resolve().parents[1]
IMAGE = 'll1.lunafactory'
APPROVAL = 'approval.json'
# Fixed trust anchor from the original reviewed ll1-1 image, NOT from a downloaded release.
BOOTSTRAP_PIN = '00f993cc7fdc45b9caa4c2089b68dc8ef0ed6321ae2981b6564a1000879f6b4d'
MAX_FACTORY = factory.HEADER.size + factory.MAX_BOOT + factory.TABLE_SIZE + len(factory.BLANK_OTA) + ota.MAX_IMAGE
BUILD_INPUTS = ('firmware/main', 'firmware/CMakeLists.txt', 'firmware/partitions.csv',
                'firmware/sdkconfig.defaults', 'firmware/dependencies.lock', 'firmware/ci_build.sh',
                '.github/workflows/firmware.yml')  # Includes the pinned IDF toolchain digest.


def require(ok, message):
    if not ok:
        raise ota.OtaError(message)


def owner_point():
    package = factory._read(ROOT / 'android/radio' / IMAGE, MAX_FACTORY)
    require(sha256(package).hexdigest() == BOOTSTRAP_PIN, 'Unexpected bootstrap radio image.')
    _, _, _, size, offset = factory.HEADER.unpack_from(package)
    return package[-size:][offset:offset + 65]


def source_id():
    # Git object IDs include contents, not checkout timestamps. Tests/docs/app edits need no new FW.
    tree = subprocess.check_output(['git', 'ls-tree', '-rz', 'HEAD', '--', *BUILD_INPUTS], cwd=ROOT)
    require(tree, 'Missing firmware tree.')
    return sha256(tree).hexdigest()


def gh(*args):
    return subprocess.check_output(['gh', *args], env={**os.environ, 'GH_HOST': 'github.com',
                                                      'GH_PROMPT_DISABLED': '1'}, timeout=120)


def api(path, *args):
    return gh('api', '--hostname', 'github.com', f'repos/{REPO}/{path}', *args)


def latest_number():
    # Never select by date or GitHub Latest: the latter belongs to the Android QR.
    names = api('tags?per_page=100', '--paginate', '--jq', '.[].name').decode().splitlines()
    numbers = [int(name[6:]) for name in names if re.fullmatch(r'radio-[1-9][0-9]{0,9}', name)]
    return max([1, *numbers])


def approval_bytes(build, commit, source, package):
    # Unlike LUNAOTA1, this separate, domain-specific approval covers the bootloader too.
    require(re.fullmatch('[0-9a-f]{40}', commit) and re.fullmatch('[0-9a-f]{64}', source),
            'Invalid commit or firmware tree.')
    return f'Luna RadioLink factory v1\n{REPO}\n{build}\n{commit}\n{source}\n{sha256(package).hexdigest()}\n'.encode('ascii')


def verify_release(package, approval, number, point):
    data = json.loads(approval)
    payload = approval_bytes(number, data['commit'], data['source'], package)
    owner = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
    try:
        owner.verify(bytes.fromhex(data['signature']), payload, ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        raise ota.OtaError('Invalid factory approval.') from None
    magic, build, boot, size, offset = factory.HEADER.unpack_from(package)
    app = package[-size:]
    require(magic == factory.MAGIC and build == number and app[offset:offset + 65] == point and
            len(package) == factory.HEADER.size + boot + factory.TABLE_SIZE + len(factory.BLANK_OTA) + size,
            'Incorrect factory build, size or owner.')
    header = bytes.fromhex(data['otaHeader'])
    require(len(header) == ota.HEADER_SIZE and ota.verify_package(header + app, point) == number,
            'Mismatched OTA image.')
    return data['source'], android.metadata(package, header)


def download(number, point, out):
    with tempfile.TemporaryDirectory() as tmp:
        gh('release', 'download', f'radio-{number}', '--repo', REPO, '--dir', tmp,
           '--pattern', IMAGE, '--pattern', APPROVAL)
        package = factory._read(Path(tmp) / IMAGE, MAX_FACTORY)
        source, metadata = verify_release(package, factory._read(Path(tmp) / APPROVAL, 2048), number, point)
        android.write_bundle(out, package, metadata)
        return source, sha256(package).hexdigest()


def next_number(last, requested):
    require(not requested or re.fullmatch('[1-9][0-9]{0,9}', requested), 'Invalid radio build override.')
    number = int(requested) if requested else last + 1
    require(last < number <= 2147483647, 'Use a strictly newer, unused radio build.')
    return number


def plan(out, requested):
    point = owner_point()
    last = latest_number()
    if last > 1:
        approved, pin = download(last, point, out)
        if approved == source_id() and not requested:
            return 'ready', last, pin
    # ll1-1 predates CI; never silently publish it as a build of current sources.
    return 'pending', next_number(last, requested), ''


def main():
    command, path = sys.argv[1:]
    if command == 'plan':
        status, number, pin = plan(Path(path), os.environ.get('REQUESTED_BUILD', ''))
        print(f'status={status}\nbuild={number}\npin={pin}')
    elif command == 'public':
        # Only a main candidate uses the published verification point. PRs use disposable keys.
        point = owner_point() if os.environ.get('CANDIDATE') == 'true' else ota.public_bytes(
            ec.generate_private_key(ec.SECP256R1()).public_key())
        with ota._new_file(Path(path)) as output:
            output.write(point)
    else:
        raise SystemExit('Expected plan or public.')


if __name__ == '__main__':
    main()
