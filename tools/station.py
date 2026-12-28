"""Luna Tracker — local setup, Android tools and supervised Luna RadioLink USB pairing."""

import argparse
import json
import logging
import os
import platform
import re
import runpy
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
from contextlib import ExitStack
from importlib.metadata import version
from pathlib import Path

import monitor
import pair
import probe
import usb_setup
from probe import Refuse, require

PORTS = usb_setup.PORTS
PAIR_COMMANDS = {
    'inspect': 'check for two NEW boards or a matching pair over USB',
    'stage': 'provision only two NEW boards with one fresh key; does not arm',
    'verify': 'verify matching roles, state and pair proofs over USB',
    'arm': 'verify the pair, enable EU868 receiver first, then verify again',
}


def parser():
    cli = argparse.ArgumentParser(prog='luna', description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog='Start:    nix develop  →  luna setup  →  luna status --offline\n'
               'Android:  luna setup android  →  luna status android\n'
               'Release:  luna setup signing  →  luna deploy  ·  luna qr for just the install QR\n'
               'Emulator: luna setup emulator  →  luna emulator\n'
               'Radios:   luna ports  →  luna status  →  luna inspect\n'
               'Radio changes require interactive Konsole. Read docs/pairing.md before proceeding.')
    cmds = cli.add_subparsers(dest='command', title='commands', metavar='COMMAND')
    descriptions = {
        'status': 'check Android tools or read one or both boards (--offline skips USB)',
        'devices': 'list candidate USB sockets and aliases without identifying firmware',
        'setup': 'check local setup, generate USB configuration or prepare Android tools',
        'emulator': 'build and open Luna on Android, starting the emulator if needed',
        'apk': 'build and verify the signed Android debug APK in this checkout',
        'deploy': 'prepare signed APK and QR for GitHub Releases locally; no upload',
        'install': 'verify, install and open the local signed APK on one authorized USB phone',
        'qr': 'generate the stable install QR locally without signing or publishing',
        'ports': 'check both USB paths and permissions without opening a port',
        'watch': 'observe live receiver reports without coordinates or RF requests',
        'profiles': 'list Luna RadioLink report intervals offline',
        'profile': 'request a profile over RF via an armed receiver (interactive)',
        'ota-password': 'set or rotate the WPA2 SoftAP password on one armed board over USB (Konsole only)',
        **PAIR_COMMANDS,
    }
    for name, description in descriptions.items():
        sub = cmds.add_parser(name, help=description, description=description, allow_abbrev=False)
        if name == 'install':
            continue
        if name in ('apk', 'deploy', 'qr'):
            if name != 'qr':
                sub.add_argument('--offline', action='store_true', help='use the Gradle cache for the build')
            else:
                sub.add_argument('--check', action='store_true',
                                 help='verify the public GitHub Latest release before generating the QR')
            if name != 'apk':
                sub.add_argument('--repo', metavar='OWNER/REPO', help='GitHub repository (default: local origin)')
            if name == 'deploy':
                sub.add_argument('--keystore', type=Path, help='local release keystore outside this checkout (alias luna)')
            continue
        if name == 'emulator':
            sub.add_argument('--offline', action='store_true', help='use the Gradle cache for the default build')
            actions = sub.add_subparsers(dest='action', title='optional actions')
            start = actions.add_parser('start', allow_abbrev=False, help='start only Android in the foreground, without USB by default')
            start.add_argument('--receiver', action='store_true', help='pass through only the verified Receiver socket')
            start.add_argument('--headless', action='store_true', help='run without a desktop window or audio, using KVM')
            start.add_argument('--host-gpu', action='store_true', help='request host rendering instead of software in headless mode')
            actions.add_parser('install', help='install and open the local debug APK on the running Luna guest',
                               description='Build with luna apk first. Update the debug app on Luna_API_36 without wiping data.')
            actions.add_parser('check', help='check the running Luna guest over ADB, not a physical phone')
            continue
        if name == 'setup':
            sub.add_argument('target', nargs='?', choices=('usb', 'android', 'emulator', 'signing'),
                             help='usb: sockets; android: SDK; emulator: virtual phone; signing: new local release key')
            usb = sub.add_argument_group('USB configuration only')
            usb.add_argument('--tracker', metavar='PORT', help='verified Transmitter port from luna devices')
            usb.add_argument('--receiver', metavar='PORT', help='verified Receiver port from luna devices')
            usb.add_argument('--group', help='system group for both ports (default: luna)')
            usb.add_argument('--format', choices=('rules', 'nixos'), help='default: rules')
            usb.add_argument('--output', type=Path, metavar='FILE', help='create a new file instead of printing')
            continue
        if name == 'status':
            sub.add_argument('role', choices=(*PORTS, 'both', 'android', 'emulator'), nargs='?', default='both',
                             help='default: both radios; android and emulator do not open serial ports')
            sub.add_argument('--offline', action='store_true', help='check dependencies and assets only; no USB')
        if name == 'ota-password':
            sub.add_argument('role', choices=PORTS)
        if name == 'watch':
            sub.add_argument('role', choices=('receiver',))
            sub.add_argument('--seconds', default=300, type=int, help='observation window, 1–86400 (default: 300)')
        if name == 'profile':
            sub.set_defaults(role='receiver', profile=None)
            actions = sub.add_subparsers(dest='action', required=True)
            actions.add_parser('get', help='ask the tracker for its current report period')
            change = actions.add_parser('set', help='request a tracker report period change')
            change.add_argument('profile', choices=monitor.PROFILES)
        if name in ('status', 'ports'):
            for role, path in PORTS.items():
                sub.add_argument('--' + role, default=path, metavar='PORT', help='diagnostics only; default: ' + path)
        if name in ('status', 'ports', 'watch', 'devices', 'profiles'):
            sub.add_argument('--json', action='store_true', help='machine-readable output (JSON Lines for watch)')
    return cli


def port_state(path):
    try:
        info = os.stat(path)
        if not stat.S_ISCHR(info.st_mode):
            return 'not a character device', None
        if not os.access(path, os.R_OK | os.W_OK):
            return 'access denied or stale binding', None
        dev = info.st_rdev
        link = Path('/sys/dev/char') / f'{os.major(dev)}:{os.minor(dev)}'
        if not re.fullmatch('ttyACM[0-9]+', link.resolve().name):
            return 'not a CDC ACM serial port', None
        usb = (link / 'device').resolve().parent
        if tuple((usb / key).read_text().strip() for key in ('idVendor', 'idProduct')) != usb_setup.USB_MODEL:
            return 'unexpected USB model', None
        return 'ready', usb
    except FileNotFoundError:
        return 'missing or not bound', None
    except OSError:
        return 'cannot inspect USB device', None


def ports(args):
    roles = PORTS if getattr(args, 'role', 'both') == 'both' else (args.role,)
    results = {}
    devices = set()
    for role in roles:
        path = getattr(args, role, PORTS[role])
        require(path == PORTS[role] or re.fullmatch('/dev/ttyACM[0-9]+', path),
                'Use the socket aliases or select a diagnostic port from luna devices.')
        state, device = port_state(path)
        if device is not None and device in devices:
            raise Refuse('Both paths point to the same USB device. Check the physical sockets.')
        devices.add(device)
        results[role] = {'port': path, 'state': state}
    return results


def read_board(role, path):
    with probe.connect(path) as port:
        board = probe.info(port, probe.nonce())
    require(board.role in ('N', probe.ROLES[role]), 'Unexpected role. Check the physical sockets.')
    return {'role': board.role, 'provisioning': board.state}


def print_status(rows):
    for role, row in rows.items():
        print(f"{role.upper():8}  {row['port']}  ·  {row['state']}")
        if 'provisioning' in row:
            print(f"  Luna RadioLink  ·  {row['role']}  ·  {row['provisioning']}")


def format_period(fields):
    if 'gps_ms' not in fields:
        return f"{fields['period_s']} s"
    radio = f"{fields['period_ms']} ms" if 'period_ms' in fields else f"{fields['period_s']} s"
    warning = '  ·  GPS rate unverified' if fields.get('gps_rate_verified') is False else ''
    return f"GPS {fields['gps_ms']} ms  ·  radio {radio}  ·  SF{fields['sf']}{warning}"


def receiver_session(args, port):
    probe.require_receiver(port)
    if args.command == 'profile':
        if args.profile is None:
            pair.confirm('GET', 'Ask the tracker for its current profile over RF.')
        else:
            pair.confirm('TRACK', f'Change the tracker profile to {args.profile} over RF.')
        config = monitor.Receiver(port).profile(args.profile)
        print(f'APPLIED  {config.name}  ·  {format_period(config.report_fields())}')
        return 0

    def emit(event):
        if args.json:
            print(json.dumps(event), flush=True)
        else:
            print(f"{event['event']:8}  ·  {format_period(event)}  ·  RSSI {event['rssi_dbm']} dBm  ·  "
                  f"SNR {event['snr_db']} dB", flush=True)

    if not monitor.Receiver(port).watch(args.seconds, emit):
        print('Inconclusive: no live reports in this window.', file=sys.stderr)
        return 3
    return 0


def android_home():
    state = os.environ.get('XDG_STATE_HOME') or Path.home() / '.local/state'
    return Path(state) / 'luna-tracker' / 'android'


def android_status():
    """Check only Luna's local toolchain. Never start the ADB server or probe a phone."""
    home = android_home()
    tools = {
        'JDK 17': (home / 'jdk/bin/java', home / 'jdk/bin/javac'),
        'ADB': (home / 'sdk/platform-tools/adb',),
        'Build Tools 36.0.0': (home / 'sdk/build-tools/36.0.0/aapt2',),
    }
    missing = [name for name, paths in tools.items()
               if not all(path.is_file() and os.access(path, os.X_OK) for path in paths)]
    if not (home / 'sdk/platforms/android-36/android.jar').is_file():
        missing.append('SDK 36')
    supported = sys.platform == 'linux' and platform.machine() == 'x86_64'
    return {'supported': supported, 'ready': supported and not missing, 'missing': missing}


def print_android(info):
    if not info['supported']:
        print('ANDROID   optional  ·  requires x86_64-linux')
    elif info['ready']:
        print('ANDROID   ready  ·  JDK 17  ·  SDK 36  ·  Build Tools 36.0.0  ·  ADB')
    else:
        print(f"ANDROID   optional  ·  missing {', '.join(info['missing'])}  ·  luna setup android")


def setup_android():
    info = android_status()
    require(info['supported'], 'Android development requires x86_64-linux. The radio CLI also supports aarch64-linux.')
    if info['ready']:
        print_android(info)
        return 0
    if not build_android_package('android', 'JDK 17, Android SDK 36, Build Tools 36.0.0 and ADB'):
        return 1
    info = android_status()
    print_android(info)
    return 0 if info['ready'] else 1


def build_android_package(target, description):
    flake = os.environ.get('LUNA_FLAKE')
    require(flake, 'Run nix develop in the Luna Tracker checkout first.')
    home = android_home().with_name(target)
    if home.is_symlink():
        require(target == 'android' and home.readlink().match('/nix/store/*-luna-android'),
                f'Refusing to replace an existing {target} link.')
    else:
        require(not home.exists(), f'The {target} output path already exists and is not a Nix link.')
    require(sys.stdin.isatty(), f'Run luna setup {target} interactively to review the Android SDK license.')
    print(f'Nix will download {description} for local use.')
    print('Review the Android SDK License Agreement: https://developer.android.com/studio/terms')
    try:
        consent = input('Type ACCEPT to agree and continue, or press Enter to cancel: ')
    except EOFError:
        consent = ''
    require(consent == 'ACCEPT', 'Cancelled. No Android tools installed.')
    try:
        home.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(['nix', 'build', '--impure', '--no-write-lock-file', '--out-link', str(home),
                        f'path:{flake}#luna-{target}'], check=True,
                       env={**os.environ, 'NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE': '1'})
    except (OSError, subprocess.CalledProcessError):
        print(f'Could not prepare {target}. Check the Nix error above and retry.', file=sys.stderr)
        return False
    return True


AVD = 'Luna_API_36'
IMAGE = 'system-images;android-36;default;x86_64'
CONSOLE = '5560'


def local_adb_env():
    env = os.environ.copy()
    for key in ('ANDROID_SERIAL', 'ADB_SERVER_SOCKET', 'ANDROID_ADB_SERVER_ADDRESS', 'ANDROID_ADB_SERVER_PORT'):
        env.pop(key, None)
    return env


def emulator_env():
    root = android_home().parent
    sdk = str(root / 'emulator/libexec/android-sdk')
    return {**local_adb_env(), 'JAVA_HOME': str(root / 'android/jdk'), 'ANDROID_HOME': sdk, 'ANDROID_SDK_ROOT': sdk,
            'ANDROID_AVD_HOME': str(root / 'avd')}


def emulator_files(env):
    sdk = Path(env['ANDROID_HOME'])
    avds = Path(env['ANDROID_AVD_HOME'])
    image = sdk.joinpath(*IMAGE.split(';'))
    tools = os.access(sdk / 'emulator/emulator', os.X_OK) and all(
        (image / name).is_file() for name in ('system.img', 'ramdisk.img', 'kernel-ranchu'))
    folder = avds / f'{AVD}.avd'
    index = avds / f'{AVD}.ini'
    config = folder / 'config.ini'
    avd = (index.is_file() and config.is_file() and f'path={folder}' in index.read_text().splitlines()
           and f'image.sysdir.1={IMAGE.replace(";", "/")}/' in config.read_text().splitlines())
    return {'android': android_status()['ready'], 'image': tools, 'avd': avd}


def setup_emulator():
    env = emulator_env()
    files = emulator_files(env)
    require(files['android'], 'Prepare the x86_64 Android toolchain first: luna setup android.')
    if not files['image']:
        if not build_android_package('emulator', 'Android Emulator and the Android 16 AOSP x86_64 image'):
            return 1
        require(emulator_files(env)['image'], 'Emulator or system image missing after the Nix build.')
    if not files['avd']:
        avds = Path(env['ANDROID_AVD_HOME'])
        avds.mkdir(mode=0o700, exist_ok=True)
        folder = avds / f'{AVD}.avd'
        require(not os.path.lexists(folder) and not os.path.lexists(avds / f'{AVD}.ini'),
                f'Existing {AVD} configuration is incomplete or different. Inspect {avds}; not overwriting it.')
        manager = android_home().with_name('emulator') / 'bin/avdmanager'
        result = subprocess.run([manager, 'create', 'avd', '-n', AVD, '-k', IMAGE, '-d', 'pixel_8', '-p', folder],
                                input='no\n', text=True, env=env, check=False)
        require(result.returncode == 0 and emulator_files(env)['avd'], 'Could not create the Luna virtual device.')
    print(f'EMULATOR  {AVD} prepared  ·  check host access with luna status emulator')
    return 0


def host_checks(env):
    display = bool(env.get('DISPLAY') or env.get('WAYLAND_DISPLAY'))
    kvm = os.access('/dev/kvm', os.R_OK | os.W_OK)
    if kvm:
        result = subprocess.run([Path(env['ANDROID_HOME']) / 'emulator/emulator', '-accel-check'],
                                env=env, text=True, capture_output=True, timeout=15, check=False)
        kvm = result.returncode == 0 and 'accel:\n0\n' in result.stdout
    render = os.access('/dev/dri/renderD128', os.R_OK | os.W_OK)
    return {'display': display, 'kvm': kvm, 'render_node': render}


def emulator_status(offline, as_json):
    env = emulator_env()
    checks = emulator_files(env)
    if not offline and all(checks.values()):
        checks.update(host_checks(env))
    # The display and DRM render node are optional for a headless software renderer.
    info = {**checks, 'ready': all(value for name, value in checks.items() if name not in ('display', 'render_node'))}
    if not offline:
        try:
            usb_setup.receiver_usb()
            info['receiver'] = 'raw USB accessible (guest not checked)'
        except Refuse as exc:
            info['receiver'] = str(exc)
    if as_json:
        print(json.dumps({'emulator': info}))
    else:
        print(f'EMULATOR  {AVD}  ·  ' + '  ·  '.join(f'{name}: {"OK" if ok else "missing"}' for name, ok in checks.items()))
        if 'receiver' in info:
            print('RECEIVER  ' + info['receiver'])
        if not info['ready']:
            print('Check KVM access (/dev/kvm).' if 'kvm' in checks else 'Run luna setup android and luna setup emulator.')
        elif checks.get('display') is False:
            print('No desktop required: luna emulator start --headless')
    return 0 if info['ready'] else 1


def emulator_command(receiver=False, headless=False, host_gpu=False):
    env = emulator_env()
    require(all(emulator_files(env).values()), 'Run luna setup android and luna setup emulator first.')
    host = host_checks(env)
    require(host['kvm'], 'KVM is required. Run luna status emulator.')
    require(headless or host['display'], 'No desktop session. Run luna emulator start --headless.')
    require(not host_gpu or host['render_node'], 'No accessible DRM render node. Retry without --host-gpu.')
    command = [Path(env['ANDROID_HOME']) / 'emulator/emulator', '-avd', AVD, '-port', CONSOLE,
               '-no-snapshot', '-accel', 'on', '-no-metrics']
    if headless:
        command.extend(['-no-window', '-no-audio'])
    if headless or host_gpu:
        command.extend(['-gpu', 'host' if host_gpu else 'swiftshader'])
    if receiver:
        pair.require_console()
        help_text = subprocess.run([command[0], '-help-usb-passthrough'], env=env, text=True, capture_output=True,
                                   timeout=10, check=False)
        syntax = '-usb-passthrough vendorid=VID,productid=PID[,hostbus=BUS,hostport=PORT]'
        require(help_text.returncode == 0 and any(line.strip() == syntax for line in help_text.stdout.splitlines()),
                'Cannot confirm socket-specific USB passthrough. Both boards share a USB model. Start without --receiver.')
        target = usb_setup.receiver_usb()
        pair.confirm('RECEIVER', 'Hand off only the receiver socket to the guest. Close serial clients. '
                     'USB handoff can reset the board.')
        with probe.connect(PORTS['receiver']) as port:
            probe.require_receiver(port)
        require(usb_setup.receiver_usb() == target, 'Receiver changed while confirming. Check the sockets.')
        command.extend(['-usb-passthrough', target.selector])
    return command, env


def guest_adb(*args, timeout=10, boot_probe=False):
    """Never implicitly select a phone, use a remote server or echo ADB output."""
    adb = android_home() / 'sdk/platform-tools/adb'
    require(os.access(adb, os.X_OK), 'Run luna setup android first.')
    try:
        result = subprocess.run([adb, '-s', f'emulator-{CONSOLE}', *args], env=local_adb_env(), text=True,
                                capture_output=True, timeout=timeout, check=False)
    except subprocess.TimeoutExpired:
        if boot_probe:
            return None
        raise Refuse(f'ADB timed out. Check {AVD} before retrying.') from None
    if boot_probe and result.returncode:
        return None
    if args[0] == 'install':
        require(result.returncode == 0 and 'Failure [' not in result.stdout + (result.stderr or ''),
                f'Debug APK update failed. Check the signature and installed version on {AVD}. Not uninstalling.')
    require(result.returncode == 0, f'ADB command failed. Check that {AVD} is running and booted.')
    return result.stdout.strip()


def luna_booted(*, polling=False):
    name = guest_adb('emu', 'avd', 'name', boot_probe=polling)
    if name is None:
        return False
    require(name.splitlines() in ([AVD], [AVD, 'OK']), f'Expected {AVD} on emulator-{CONSOLE}. Refusing another guest.')
    return guest_adb('shell', 'getprop', 'sys.boot_completed', boot_probe=polling) == '1'


def require_luna_guest():
    require(luna_booted(), 'Android is still booting. Try again shortly.')


def ensure_emulator():
    # The console can already be listening while Android is still offline in ADB.
    process = None
    try:
        with socket.create_connection(('127.0.0.1', int(CONSOLE)), timeout=2):
            print(f'EMULATOR  Checking the running guest on emulator-{CONSOLE}…', flush=True)
    except ConnectionRefusedError:
        command, env = emulator_command()
        print(f'EMULATOR  Starting {AVD} and waiting for Android…', flush=True)
        process = subprocess.Popen(command, env=env, start_new_session=True, stdin=subprocess.DEVNULL,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        require(process is None or process.poll() is None,
                'Emulator closed during startup. Run luna emulator start to see the startup log.')
        if luna_booted(polling=True):
            return
        time.sleep(1)
    raise Refuse(f'Timed out waiting for {AVD} on emulator-{CONSOLE}. Check luna status emulator.')


def install_emulator(*, auto_start=False, offline=False):
    require(android_status()['ready'], 'Run luna setup android first.')
    checkout = os.environ.get('LUNA_CHECKOUT')
    require(checkout, 'Run nix develop from the root of your Luna Tracker checkout first.')
    android = Path(checkout) / 'android'
    tools = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'android/delivery.py'))
    if auto_start:
        print('ANDROID   Building the debug APK…', flush=True)
        try:
            tools['assemble']('Debug', offline, cwd=android, quiet=True)
        except subprocess.CalledProcessError:
            raise Refuse('Debug build failed. Run luna apk for the full build log.') from None
    source = android / 'app/build/outputs/apk/debug/app-debug.apk'
    require(source.is_file(), 'Missing local debug APK. Run luna apk first.')
    # Verify the exact bytes sent to the guest, even if another build runs during boot.
    with tempfile.TemporaryDirectory() as folder:
        apk = Path(folder) / source.name
        shutil.copyfile(source, apk)
        try:
            tools['verify'](android_home() / 'sdk/build-tools/36.0.0', apk, debug=True, verbose=not auto_start)
        except (SystemExit, subprocess.CalledProcessError):
            raise Refuse('Invalid signature, variant or launcher. Rebuild with luna apk.') from None
        if auto_start:
            ensure_emulator()
            print('ANDROID   Installing and opening Luna Tracker…', flush=True)
        else:
            require_luna_guest()
        result = guest_adb('install', '-r', apk, timeout=120)
        require('Success' in result.splitlines(), 'Debug APK installation not confirmed. Not launching.')
    require_luna_guest()
    component = 'pl.lunatracker.app.debug/pl.lunatracker.app.MainActivity'
    launch = guest_adb('shell', 'am', 'start', '-W', '-n', component, timeout=30)
    require('Status: ok' in launch.splitlines(), f'Installed. Open Luna Tracker manually on {AVD}.')
    print(f'ANDROID   Luna Tracker debug installed and opened on {AVD}.')
    return 0


def attached_candidates(usb_dump):
    """Count current Android USB host devices, never permissions or connection history."""
    # Android 16 AOSP may show no devices in shell lsusb even when UsbManager sees them.
    # Read only direct children in the structured dumpsys tree. Don't echo device details.
    vendor, product = (int(value, 16) for value in usb_setup.USB_MODEL)
    expected = {f'vendor_id={vendor}', f'product_id={product}'}
    host = device = None
    fields = set()
    count = 0
    for line in usb_dump.splitlines():
        text = line.strip()
        indent = len(line) - len(line.lstrip())
        if host is None:
            if text == 'host_manager={':
                host = indent
        elif device is not None:
            if indent == device and text == '}':
                count += fields == expected
                device = None
            elif indent == device + 2 and text.startswith(('vendor_id=', 'product_id=')):
                fields.add(text)
        elif indent == host + 2 and text == 'devices={':
            device = indent
            fields.clear()
        elif indent == host and text == '}':
            return count
    raise Refuse('Cannot verify current Android USB host devices. Check the Luna guest image.')


def check_emulator():
    require_luna_guest()
    host = 'feature:android.hardware.usb.host' in guest_adb('shell', 'pm', 'list', 'features').splitlines()
    print(f'ANDROID   {AVD} booted  ·  USB host feature: {"yes" if host else "no"}')
    if not host:
        print('This image does not advertise Android USB host support. Use a physical OTG phone for Receiver tests.')
        return 1
    matches = attached_candidates(guest_adb('shell', 'dumpsys', 'usb'))
    print(f'USB       matching USB devices: {matches}  ·  not proof of firmware, app permission, role or radio traffic')
    return 0 if matches == 1 else 1


def environment():
    system = f'{platform.machine()}-{sys.platform}'
    versions = {name: version(name) for name in ('pyserial', 'pyudev')}
    ready = system in ('x86_64-linux', 'aarch64-linux') and usb_setup.TEMPLATE.is_file()
    return {'system': system, 'python': platform.python_version(), **versions,
            'protocol': 'Luna RadioLink LL1', 'ready': ready}


def print_environment(env):
    state = 'ready' if env['ready'] else 'check the pinned Nix environment and assets'
    print(f"SETUP     {env['system']}  ·  Python {env['python']}  ·  {state}")
    print(f"  {env['protocol']}  ·  pyserial {env['pyserial']}  ·  pyudev {env['pyudev']}")


def setup(args):
    usb_options = any(x is not None for x in (args.tracker, args.receiver, args.group, args.format, args.output))
    if args.target in ('android', 'emulator', 'signing'):
        require(not usb_options, 'USB options do not apply to Android. Use luna setup usb.')
        if args.target == 'signing':
            return delivery('signing')
        return setup_android() if args.target == 'android' else setup_emulator()
    devices = usb_setup.discover()
    if not args.target and not usb_options and (len(devices) < 2 or any(d['aliases'] for d in devices)):
        # A first checkout needs no boards. Never reassign existing aliases implicitly.
        env = environment()
        print_environment(env)
        print_android(android_status())
        rows = ports(argparse.Namespace(**PORTS))
        print_status(rows)
        if all(row['state'] == 'ready' for row in rows.values()):
            print('USB aliases ready. Run luna status to read both radios.')
        elif len(devices) < 2:
            print('For USB setup, connect both boards and run luna devices, then luna setup usb.')
        else:
            print('Check permissions and sockets with luna devices. Use luna setup usb to regenerate rules.')
        return 0 if env['ready'] else 1
    args.group = 'luna' if args.group is None else args.group
    args.format = args.format or 'rules'
    usb_setup.setup(args, devices)
    return 0


def delivery(command, *options):
    if command != 'qr':
        require(android_status()['ready'], 'Run luna setup android first.')
    checkout = os.environ.get('LUNA_CHECKOUT')
    require(checkout and (Path(checkout) / 'android/delivery.py').is_file(),
            'Run nix develop from the root of your Luna Tracker checkout first.')
    return subprocess.run([sys.executable, '-IB', 'delivery.py', command, *options],
                          cwd=Path(checkout) / 'android', check=False).returncode


def execute(args):
    command = args.command
    if command == 'setup':
        return setup(args)
    if command in ('apk', 'deploy', 'qr', 'install'):
        options = ['--offline'] if getattr(args, 'offline', False) else []
        if getattr(args, 'repo', None) is not None:
            options.extend(['--repo', args.repo])
        if command == 'qr' and args.check:
            options.append('--check')
        if getattr(args, 'keystore', None):
            options.extend(['--keystore', str(args.keystore.absolute())])
        return delivery(command, *options)
    if command == 'emulator':
        if args.action is None:
            return install_emulator(auto_start=True, offline=args.offline)
        require(not args.offline, 'Use luna emulator --offline without a subcommand to build and run.')
        if args.action == 'start':
            command, env = emulator_command(args.receiver, args.headless, args.host_gpu)
            return subprocess.run(command, env=env, check=False).returncode
        return install_emulator() if args.action == 'install' else check_emulator()
    if command == 'devices':
        devices = usb_setup.discover()
        if args.json:
            print(json.dumps(devices))
        else:
            usb_setup.print_devices(devices, sys.stdout)
        return 0
    if command == 'status':
        if args.role == 'emulator':
            require(all(getattr(args, role) == path for role, path in PORTS.items()),
                    'Emulator diagnostics use the fixed Receiver alias, not custom serial ports.')
            return emulator_status(args.offline, args.json)
        android = android_status()
        if args.role == 'android':
            if args.json:
                print(json.dumps({'android': android}))
            else:
                print_android(android)
            return 0 if android['ready'] else 1
        env = environment()
        summary = {'environment': env, 'android': android}
        if not args.json:
            print_environment(env)
            print_android(android)
        if args.offline or not env['ready']:
            if args.json:
                print(json.dumps(summary))
            return 0 if env['ready'] else 1
    if command == 'profiles':
        if args.json:
            print(json.dumps(monitor.PROFILES))
        else:
            for name, seconds in monitor.PROFILES.items():
                print(f'{name:8}  {seconds} s')
        return 0
    if command == 'watch':
        require(1 <= args.seconds <= 86400, 'Use --seconds between 1 and 86400.')
    if command in ('stage', 'arm', 'profile', 'ota-password'):
        pair.require_console()
    rows = ports(args)
    if command in ('ports', 'status'):
        if command == 'status':
            for role, row in rows.items():
                if row['state'] != 'ready':
                    continue
                try:
                    row.update(read_board(role, row['port']))
                    row['state'] = 'read OK'
                except Refuse as exc:
                    row['state'] = str(exc)
                except BlockingIOError:
                    row['state'] = 'port busy; close other serial clients'
                except (Exception, SystemExit):  # noqa: BLE001 - upstream exceptions can contain private packets
                    row['state'] = 'read failed; check cable, permissions and Luna RadioLink firmware'
        if args.json:
            print(json.dumps({**summary, **rows} if command == 'status' else rows))
        else:
            print_status(rows)
            if any(row['state'] == 'missing or not bound' for row in rows.values()):
                print('Check luna devices and your host USB rules. See docs/installation.md.')
        return 0 if all(row['state'] in ('ready', 'read OK') for row in rows.values()) else 1
    for role, row in rows.items():
        require(row['state'] == 'ready', f"{role}: {row['state']}. Run luna ports.")
    with ExitStack() as stack:
        opened = {role: stack.enter_context(probe.connect(row['port'])) for role, row in rows.items()}
        if command in ('watch', 'profile'):
            return receiver_session(args, opened['receiver'])
        if command == 'ota-password':
            pair.ota_password(opened[args.role], args.role)
        else:
            pair.commission(command, opened)
    return 0


def main(argv=None):
    logging.disable(logging.CRITICAL)
    cli = parser()
    if argv is None:
        argv = sys.argv[1:]
    # argparse normally repeats invalid arguments, including a mistakenly supplied password.
    if argv and argv[0] == 'ota-password' and (len(argv) != 2 or argv[1] not in (*PORTS, '-h', '--help')):
        cli.error('Use luna ota-password tracker|receiver. Never pass a password on the command line.')
    args = cli.parse_args(argv)
    if not args.command:
        cli.print_help()
        return 0
    try:
        return execute(args)
    except Refuse as exc:
        print(f'Stopped: {exc}', file=sys.stderr)
        return 2
    except (Exception, SystemExit, KeyboardInterrupt) as exc:  # noqa: BLE001 - terminal privacy boundary
        # Never pass through a library exception; it may embed a raw packet.
        if args.command == 'emulator' or getattr(args, 'target', None) == 'emulator' or getattr(args, 'role', None) == 'emulator':
            print(f'{type(exc).__name__}: check luna status emulator and the local desktop session.', file=sys.stderr)
        elif (args.command in ('apk', 'deploy', 'qr', 'install') or getattr(args, 'target', None) in ('android', 'signing')
              or getattr(args, 'role', None) == 'android'):
            print('Android tool check or setup interrupted. Retry from nix develop.', file=sys.stderr)
        else:
            print('Operation interrupted. Check the USB sockets and Luna RadioLink firmware.', file=sys.stderr)
        return 130 if isinstance(exc, KeyboardInterrupt) else 1


if __name__ == '__main__':
    sys.exit(main())
