"""Local Android signing and GitHub Releases assets. No uploads or Git changes."""

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

PACKAGE = 'pl.lunatracker.app'
OUTPUT = Path('build/delivery')


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def download_url(repo=None):
    if repo is None:
        origin = subprocess.run(['git', 'remote', 'get-url', 'origin'], text=True, capture_output=True, check=False)
        match = re.fullmatch(r'(?:git@github\.com:|https://github\.com/|ssh://git@github\.com/)([^\s]+)',
                             origin.stdout.strip())
        require(origin.returncode == 0 and match, 'No supported GitHub origin. Pass --repo OWNER/REPO.')
        repo = match[1].removesuffix('/').removesuffix('.git')
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}', repo)
            and repo.split('/')[1] not in ('.', '..'), 'Expected a GitHub repository: OWNER/REPO.')
    return f'https://github.com/{repo}/releases/latest/download/luna.apk'


def write_qr(url, path):
    subprocess.run(['qrencode', '-s', '10', '-m', '4', '-o', path], input=url, text=True, check=True)


def require_terminal():
    require(sys.stdin.isatty() and sys.stdout.isatty() and sys.stderr.isatty(),
            'Run in an interactive terminal. Never pass signing passwords on the command line.')


def key_path(custom=None):
    data = os.environ.get('XDG_DATA_HOME') or Path.home() / '.local/share'
    key = custom or Path(data) / 'luna-tracker/release.p12'
    require(key.is_absolute() and not key.resolve().is_relative_to(Path(__file__).resolve().parents[1]),
            'Keep the release key outside the checkout at an absolute path.')
    require(not key.is_symlink(), 'Refusing a symlink at the release key path.')
    return key


def setup_signing():
    key = key_path()
    require(not os.path.lexists(key), 'A path already exists for the release key. Not replacing it.')
    require_terminal()
    print('Only create a key for a new app. Updates need the original signing key.')
    print(f'New PKCS12 keystore (alias luna): {key}')
    require(input('Type CREATE to continue, or press Enter to cancel: ') == 'CREATE', 'Cancelled. No key created.')
    key.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    # keytool owns the hidden password prompts. Link only a complete file, never overwrite a key.
    with tempfile.TemporaryDirectory(dir=key.parent) as temp:
        pending = Path(temp) / 'release.p12'
        subprocess.run([Path(os.environ['JAVA_HOME']) / 'bin/keytool', '-genkeypair', '-storetype', 'PKCS12',
                        '-keystore', pending, '-alias', 'luna', '-dname', 'CN=Luna Tracker', '-keyalg', 'RSA',
                        '-keysize', '3072', '-validity', '10000'], check=True, umask=0o077)
        require(pending.is_file() and pending.stat().st_size, 'No release key created. Retry setup.')
        pending.chmod(0o600)
        os.link(pending, key)
    print('Release key created. Back it up securely offline and store the password separately. No upload.')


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
        write_qr(url, qr)
        for item in (apk, checksum, qr):
            item.replace(OUTPUT / item.name)
    print(f'Prepared {OUTPUT.resolve()}: luna.apk, luna.apk.sha256 and install.png')
    print(f'QR target: {url}\nNot uploaded. Publish a full GitHub release marked Latest with these assets.')


def install(tools):
    """Install the exact release checked before confirmation, never a Gradle debug output."""
    require(sys.stdin.isatty() and sys.stdout.isatty(), 'Run luna install in an interactive terminal.')
    source = OUTPUT / 'luna.apk'
    checksum = OUTPUT / 'luna.apk.sha256'
    require(source.is_file() and checksum.is_file(), 'Missing local release. Run luna deploy first.')
    with tempfile.TemporaryDirectory() as folder:
        apk = Path(folder) / source.name
        shutil.copyfile(source, apk)
        digest = verify(tools, apk, False)
        require(checksum.read_text(encoding='ascii').strip() == f'{digest}  luna.apk',
                'APK checksum mismatch. Not installing. Check the local release files.')
        install_usb(Path(os.environ['ANDROID_HOME']) / 'platform-tools/adb', apk)


def install_usb(adb, apk):
    # Use the local ADB server. Do not select an emulator or a wireless target implicitly.
    env = os.environ.copy()
    for name in ('ANDROID_SERIAL', 'ADB_SERVER_SOCKET', 'ANDROID_ADB_SERVER_ADDRESS', 'ANDROID_ADB_SERVER_PORT'):
        env.pop(name, None)

    def run(*args, timeout=15):
        try:
            result = subprocess.run([adb, *args], env=env, capture_output=True, text=True, errors='replace',
                                    timeout=timeout, check=False)
        except subprocess.TimeoutExpired:
            raise SystemExit('ADB timed out. Check the phone before retrying.') from None
        message = result.stdout + result.stderr
        if result.returncode or 'Failure [' in message:
            for reason, hint in (
                ('unauthorized', 'Unlock the phone and approve USB debugging for this computer.'),
                ('more than one', 'Connect only one USB phone.'),
                ('no permissions', 'Check host USB permissions for ADB. Do not run Luna as root.'),
                ('INSTALL_FAILED_UPDATE_INCOMPATIBLE', 'Signing key mismatch. Keep the installed app and its data.'),
                ('INSTALL_FAILED_VERSION_DOWNGRADE', 'The installed app is newer. Build a newer release.'),
                ('INSTALL_FAILED_USER_RESTRICTED', 'Android declined the installation. Check device policy.'),
            ):
                if reason in message:
                    raise SystemExit(hint)
            raise SystemExit('ADB failed. Check the USB data cable, debugging authorization and phone screen.')
        return result.stdout.strip()

    def usb_target():
        serial = run('-d', 'get-serialno')
        require(serial and serial != 'unknown' and not serial.startswith('emulator-'),
                'Connect one authorized physical phone over USB.')
        return serial

    target = usb_target()
    model = run('-s', target, 'shell', 'getprop', 'ro.product.model')
    require(re.fullmatch(r'[\w .()+/-]{1,80}', model), 'Cannot identify the phone model.')
    print(f'USB phone: {model}  ·  install or update {PACKAGE} and open Luna Tracker.')
    require(input('Type INSTALL to continue, or press Enter to cancel: ') == 'INSTALL', 'Installation cancelled.')
    require(usb_target() == target, 'USB phone changed. Not installing.')
    result = run('-s', target, 'install', '-r', apk, timeout=120)
    require('Success' in result.splitlines(), 'Installation not confirmed. Check the phone.')
    print('Luna Tracker installed. Opening USB diagnostics…')
    launch = run('-s', target, 'shell', 'am', 'start', '-W', '-n', f'{PACKAGE}/.MainActivity', timeout=30)
    require('Status: ok' in launch.splitlines(), 'Installed. Open Luna Tracker manually on the phone.')
    print('Android confirmed launch. Disconnect the computer before connecting the Receiver.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('apk', 'deploy', 'signing', 'qr', 'install'))
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--repo')
    parser.add_argument('--keystore', type=Path)
    args = parser.parse_args()
    if args.action == 'signing':
        setup_signing()
        return
    if args.action == 'qr':
        url = download_url(args.repo)
        OUTPUT.mkdir(parents=True, exist_ok=True)
        qr = OUTPUT / 'install.png'
        with tempfile.TemporaryDirectory(dir=OUTPUT) as folder:
            pending = Path(folder) / qr.name
            write_qr(url, pending)
            pending.replace(qr)
        print(f'Install QR: {qr.resolve()}\nTarget: {url}\nLocal only. Release availability has not been checked.')
        return
    tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/36.0.0'
    if args.action == 'install':
        install(tools)
        return
    debug = args.action == 'apk'
    if not debug:
        url = download_url(args.repo)
        key = key_path(args.keystore)
        require(key.is_file(), 'No release key. Restore the original key or run luna setup signing for a new app.')
        require(key.stat().st_mode & 0o077 == 0, 'Release key is accessible to other users. Restrict its permissions first.')
        require_terminal()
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
