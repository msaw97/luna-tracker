"""Luna Setup Station — inspect, commission and observe a pair of Meshtastic radios."""

import argparse
import json
import logging
import os
import platform
import stat
import sys
from contextlib import redirect_stderr, redirect_stdout
from importlib.metadata import version
from pathlib import Path

import monitor
import pair
import probe
import usb_setup
from presets import PROFILES, Refuse, load, require

PORTS = {role: '/dev/luna-' + role for role in pair.ROLES}
PAIR_COMMANDS = {
    'inspect': 'check both boards and primary channels without changes',
    'stage': 'write the private pair with GPS and transmission disabled',
    'arm': 'verify staging, then enable EU_868 without location sharing',
    'test': 'exchange six RF messages; separately approve location sharing',
    'verify': 'check both radios after restart and optionally export the hardware card',
}


def parser():
    cli = argparse.ArgumentParser(prog='luna', description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog='Start:  luna status --offline  →  luna devices  →  luna setup\n'
               'Ready:  luna ports  →  luna status  →  luna inspect\n'
               'Bench:  luna watch tracker --seconds 300\n'
               'Writes require an interactive terminal. See docs/pairing.md before proceeding.')
    cmds = cli.add_subparsers(dest='command', title='commands', metavar='COMMAND')
    descriptions = {
        'status': 'check the environment and read one or both boards (--offline skips USB)',
        'devices': 'list supported USB sockets and current aliases without opening ports',
        'setup': 'generate USB rules or a NixOS configuration; never install or write radios',
        'ports': 'check both USB paths and permissions without opening a port',
        'watch': 'observe local GNSS or received LoRa reports; no radio requests',
        'profiles': 'compare built-in profiles offline',
        'preview': 'show requested settings offline, not device readback',
        **PAIR_COMMANDS,
    }
    for name, description in descriptions.items():
        sub = cmds.add_parser(name, help=description, description=description, allow_abbrev=False)
        if name == 'setup':
            sub.add_argument('--tracker', metavar='PORT', help='verified Transmitter port from luna devices')
            sub.add_argument('--receiver', metavar='PORT', help='verified Receiver port from luna devices')
            sub.add_argument('--group', default='luna', help='system group for both ports (default: luna)')
            sub.add_argument('--format', choices=('rules', 'nixos'), default='rules')
            sub.add_argument('--output', type=Path, metavar='FILE', help='create a new file instead of printing')
            continue
        if name == 'status':
            sub.add_argument('role', choices=(*pair.ROLES, 'both'), nargs='?', default='both')
            sub.add_argument('--offline', action='store_true', help='check dependencies and assets only; no USB')
        if name == 'watch':
            sub.add_argument('role', choices=pair.ROLES, help='tracker: USB GPS publications; receiver: private peer RF')
            sub.add_argument('--seconds', default=300, type=int, help='observation window, 1–86400 (default: 300)')
        if name not in ('profiles', 'preview', 'devices'):
            for role, path in PORTS.items():
                sub.add_argument('--' + role, default=path, metavar='PORT', help='default: ' + path)
        if name in ('preview', 'stage', 'arm', 'test', 'verify', 'watch'):
            sub.add_argument('--profile', default='walk', help='walk (default), trail, eco or a local profile file')
        if name == 'verify':
            sub.add_argument('--setup-html', type=Path, metavar='FILE', help='new offline HTML card, no live tracking')
        if name not in PAIR_COMMANDS:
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
        if not link.resolve().name.startswith('ttyACM'):
            return 'not a CDC ACM serial port', None
        usb = (link / 'device').resolve().parent
        if tuple((usb / key).read_text().strip() for key in ('idVendor', 'idProduct')) != usb_setup.USB_MODEL:
            return 'unexpected USB model', None
        return 'ready', dev
    except FileNotFoundError:
        return 'missing or not bound', None
    except OSError:
        return 'cannot inspect USB device', None


def ports(args):
    roles = pair.ROLES if getattr(args, 'role', 'both') == 'both' else (args.role,)
    results = {}
    devices = set()
    for role in roles:
        path = getattr(args, role)
        state, device = port_state(path)
        if device is not None and device in devices:
            raise Refuse('Both paths point to the same USB device. Check the physical sockets.')
        devices.add(device)
        results[role] = {'port': path, 'state': state}
    return results


def read_board(role, path):
    with open(os.devnull, 'w') as discard, redirect_stdout(discard), redirect_stderr(discard), probe.connect(path) as radio:
        pair.check_board(radio, role)
        factory = pair.factory_primary(radio.localNode)
        if not factory:
            pair.private_primary(radio.localNode)
        return probe.describe_radio(radio) | {'primary': 'factory' if factory else 'private',
                                             'external_favorites': len(pair.external_favorites(radio))}


def print_status(rows):
    for role, row in rows.items():
        print(f"{role.upper():8}  {row['port']}  ·  {row['state']}")
        if 'board' not in row:
            continue
        print(f"  {row['board']}  ·  firmware {row['firmware']}  ·  {row['role']}")
        print(f"  LoRa  {row['region']} / {row['preset']}  ·  {row['primary']} primary  ·  "
              f"TX flag {'on' if row['tx_setting'] else 'off'} (not RF evidence)")
        ar = f"{row['smart_min_s']} s + {row['smart_min_m']} m" if row['smart_broadcast'] else 'off'
        print(f"  GPS   {row['gps_mode']}  ·  GPS/report settings {row['gps_update_s']}/{row['broadcast_s']} s  ·  AR {ar}")
        if role == 'tracker':
            pos = row['position']
            source = 'internal position' if pos['internal_position_candidate'] else 'no internal position'
            age = f"{pos['reported_age_s']} s" if pos['age_source'] == 'timestamp' else 'unknown'
            print(f'  USB   {source} in snapshot  ·  GNSS age {age}')
        else:
            print(f"  USB   external favorites: {row['external_favorites']}")


def print_profiles(rows):
    print('Requested settings  ·  EU_868 / slot 1  ·  not device readback')
    print('PROFILE     MODEM        POWER    GPS    REPORT    ADAPTIVE           TELEMETRY')
    for name, p in rows.items():
        ar = f"{p['smart_s']} s + {p['smart_m']} m" if p['smart'] else 'off'
        print(f"{name:11} {p['modem']:11} {p['power_dbm']:2} dBm {p['gps_s']:4} s {p['broadcast_s']:6} s    {ar:17} {p['telemetry_s']:5} s")


def observe(args, path, profile):
    output = sys.stdout

    def emit(elapsed, event):
        if args.json:
            text = json.dumps({'elapsed_s': round(elapsed, 1), **event}, allow_nan=False)
        else:
            fields = '  '.join(f"{key}={value if value is not None else '—'}" for key, value in event.items() if key != 'event')
            text = f"{elapsed:7.1f}s  {event['event']:8}  {fields}"
        print(text, file=output, flush=True)

    with open(os.devnull, 'w') as discard, redirect_stdout(discard), redirect_stderr(discard), probe.connect(path) as radio:
        enough = monitor.watch(radio, args.role, profile, args.seconds, emit)
    if not enough:
        print('Inconclusive: fewer than two advancing GNSS measurements. Check sky view, clocks and duration.', file=sys.stderr)
        return 3
    return 0


def environment():
    system = f'{platform.machine()}-{sys.platform}'
    versions = {name: version(name) for name in ('meshtastic', 'pyserial', 'pyudev')}
    assets = (usb_setup.TEMPLATE, Path(__file__).resolve().parents[1] / 'docs' / 'luna-lab.html')
    ready = (system in ('x86_64-linux', 'aarch64-linux') and versions['meshtastic'] == '2.7.11'
             and all(path.is_file() for path in assets))
    return {'system': system, 'python': platform.python_version(), **versions,
            'expected_firmware': pair.FIRMWARE, 'ready': ready}


def execute(args):
    command = args.command
    if command in ('devices', 'setup'):
        devices = usb_setup.discover()
        if command == 'setup':
            usb_setup.setup(args, devices)
        elif args.json:
            print(json.dumps(devices))
        else:
            usb_setup.print_devices(devices, sys.stdout)
        return 0
    if command == 'status':
        env = environment()
        if not args.json:
            state = 'ready' if env['ready'] else 'check the pinned Nix environment and assets'
            print(f"SETUP     {env['system']}  ·  Python {env['python']}  ·  {state}")
            print(f"  Meshtastic {env['meshtastic']}  ·  pyserial {env['pyserial']}  ·  pyudev {env['pyudev']}")
            print(f"  Expected firmware: {env['expected_firmware']}")
        if args.offline or not env['ready']:
            if args.json:
                print(json.dumps({'environment': env}))
            return 0 if env['ready'] else 1
    if command == 'profiles':
        if args.json:
            print(json.dumps(PROFILES))
        else:
            print_profiles(PROFILES)
        return 0
    if command == 'watch':
        require(1 <= args.seconds <= 86400, 'Use --seconds between 1 and 86400.')
    if command in ('stage', 'arm', 'test'):
        require(sys.stdin.isatty(), 'Run this phase in an interactive terminal on the Setup Station.')
    if hasattr(args, 'profile'):
        try:
            profile = load(args.profile)
        except (OSError, ValueError, RecursionError):
            raise Refuse('Cannot load profile. Use luna profiles or a valid public JSON file.') from None
        if command == 'preview' and args.json:
            print(json.dumps(profile))
            return 0
        if command != 'watch':
            print_profiles({args.profile if args.profile in PROFILES else 'custom': profile})
        if command == 'preview':
            return 0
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
                    row['state'] = 'read failed; check cable, permissions and Meshtastic firmware'
        if args.json:
            print(json.dumps({'environment': env, **rows} if command == 'status' else rows))
        else:
            print_status(rows)
            if any(row['state'] == 'missing or not bound' for row in rows.values()):
                print('Check luna devices and your host USB rules. See docs/installation.md.')
        return 0 if all(row['state'] in ('ready', 'read OK') for row in rows.values()) else 1
    for role, row in rows.items():
        require(row['state'] == 'ready', f"{role}: {row['state']}. Run luna ports.")
    if command == 'watch':
        return observe(args, rows[args.role]['port'], profile)
    paths = (args.tracker, args.receiver)
    pair.commission(command, paths, None if command == 'inspect' else profile, getattr(args, 'setup_html', None))
    return 0


def main(argv=None):
    logging.disable(logging.CRITICAL)
    cli = parser()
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
        print(f'{type(exc).__name__}: check the profile, USB ports and firmware.', file=sys.stderr)
        if args.command in ('stage', 'arm', 'test'):
            print('If interrupted, let both boards finish saving, restart and inspect before continuing.', file=sys.stderr)
        return 130 if isinstance(exc, KeyboardInterrupt) else 1


if __name__ == '__main__':
    sys.exit(main())
