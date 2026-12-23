"""Local Android builds and GitHub Releases assets. No credentials, uploads or Git changes."""

import argparse
import hashlib
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

PACKAGE = 'pl.lunatracker.app'
OUTPUT = Path('build/delivery')


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def download_url(repo):
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}', repo)
            and repo.split('/')[1] not in ('.', '..'), 'Expected a GitHub repository: OWNER/REPO.')
    return f'https://github.com/{repo}/releases/latest/download/luna.apk'


def verify(tools, apk, debug):
    subprocess.run([tools / 'apksigner', 'verify', '--verbose', apk], check=True)
    metadata = subprocess.check_output([tools / 'aapt2', 'dump', 'badging', apk], text=True)
    package = PACKAGE + ('.debug' if debug else '')
    require(f"package: name='{package}'" in metadata and "launchable-activity: name='pl.lunatracker.app.MainActivity'" in metadata
            and ('application-debuggable' in metadata) == debug, 'Unexpected APK identity, variant or launcher.')
    with apk.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()


def release(tools, unsigned, url, key):
    # Never leave an unsigned or partially signed APK at the upload path.
    OUTPUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=OUTPUT) as folder:
        apk = Path(folder) / 'luna.apk'
        subprocess.run([tools / 'apksigner', 'sign', '--ks', key, '--ks-key-alias', 'luna',
                        '--out', apk, unsigned], check=True)
        digest = verify(tools, apk, False)
        checksum = apk.with_suffix('.apk.sha256')
        checksum.write_text(f'{digest}  luna.apk\n', encoding='ascii')
        qr = apk.with_name('install.png')
        subprocess.run(['qrencode', '-s', '10', '-m', '4', '-o', qr], input=url, text=True, check=True)
        for item in (apk, checksum, qr):
            item.replace(OUTPUT / item.name)
    print(f'Prepared {OUTPUT.resolve()}: luna.apk, luna.apk.sha256 and install.png')
    print(f'QR target: {url}\nNot uploaded. Publish a full GitHub release marked Latest with these assets.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('apk', 'deploy'))
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--repo')
    parser.add_argument('--keystore', type=Path)
    args = parser.parse_args()
    tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/36.0.0'
    debug = args.action == 'apk'
    if not debug:
        url = download_url(args.repo or '')
        data = os.environ.get('XDG_DATA_HOME') or Path.home() / '.local/share'
        key = args.keystore or Path(data) / 'luna-tracker/release.p12'
        require(key.is_file(), f'No release key at {key}. See docs/installation.md before creating one.')
        require(not key.resolve().is_relative_to(Path.cwd().parent), 'Keep the release key outside the checkout.')
        require(sys.stdin.isatty(), 'Run luna deploy interactively. Enter passwords only at the signing prompt.')
    variant = 'Debug' if debug else 'Release'
    command = ['sh', './gradlew', '--console=plain', f':app:assemble{variant}']
    if args.offline:
        command.append('--offline')
    subprocess.run(command, check=True)
    outputs = Path('app/build/outputs/apk')
    if debug:
        apk = outputs / 'debug/app-debug.apk'
        digest = verify(tools, apk, True)
        print(f'Local debug APK: {apk.resolve()}\nSHA-256: {digest}')
    else:
        release(tools, outputs / 'release/app-release-unsigned.apk', url, key)


if __name__ == '__main__':
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        sys.exit(130)
    except (OSError, subprocess.SubprocessError) as error:
        sys.exit(f'Android delivery stopped: {error}')
