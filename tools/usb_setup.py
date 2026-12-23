"""Read-only Linux USB discovery and unprivileged, socket-specific rule generation."""

import os
import re
import stat
import sys
from pathlib import Path

import pyudev
from presets import Refuse, require

TEMPLATE = Path(__file__).resolve().parents[1] / 'nix' / 'usb' / 'luna.rules.in'
SOCKET = re.compile(r'[A-Za-z0-9][A-Za-z0-9_.:-]*')
GROUP = re.compile(r'[A-Za-z_][A-Za-z0-9_-]{0,30}')
USB_MODEL = ('2886', '0059')


def discover():
    """Use kernel device numbers and udev properties, never serial numbers or radio data."""
    aliases = {}
    for role in ('tracker', 'receiver'):
        try:
            info = os.stat('/dev/luna-' + role)
        except OSError:
            continue
        if stat.S_ISCHR(info.st_mode):
            aliases.setdefault(info.st_rdev, []).append(role)
    rows = []
    for device in pyudev.Context().list_devices(subsystem='tty'):
        if not re.fullmatch(r'ttyACM[0-9]+', device.sys_name):
            continue
        try:
            usb = device.find_parent('usb', 'usb_device')
            if usb is None or tuple(usb.attributes.get(k) for k in ('idVendor', 'idProduct')) != tuple(
                    s.encode('ascii') for s in USB_MODEL):
                continue
            socket = device.properties.get('ID_PATH', '')
            rows.append({'port': '/dev/' + device.sys_name,
                         'socket': socket if SOCKET.fullmatch(socket) else None,
                         'aliases': aliases.get(device.device_number, [])})
        except (OSError, KeyError):  # unplugged while enumerating
            continue
    return sorted(rows, key=lambda row: row['port'])


def print_devices(rows, file):
    if not rows:
        print('No supported XIAO detected. Check USB data cables and CDC ACM.', file=file)
        return
    print('USB DEVICE      ALIAS               SOCKET (udev ID_PATH)', file=file)
    for row in rows:
        alias = ','.join(row['aliases']) or '—'
        print(f"{row['port']:15} {alias:19} {row['socket'] or 'unavailable'}", file=file)


def render(tracker, receiver, group='luna', output_format='rules'):
    require(tracker and receiver and SOCKET.fullmatch(tracker) and SOCKET.fullmatch(receiver),
            'Missing or unsafe ID_PATH. Check udev on the host. No rules generated.')
    require(tracker != receiver, 'Select two different physical USB sockets.')
    require(GROUP.fullmatch(group), 'Invalid group name. Use a dedicated system group.')
    if output_format == 'nixos':
        return ('{\n  hardware.luna = {\n    enable = true;\n'
                f'    group = "{group}";\n    trackerPath = "{tracker}";\n'
                f'    receiverPath = "{receiver}";\n  }};\n}}\n')
    require(output_format == 'rules', 'Unknown setup format.')
    template = TEMPLATE.read_text(encoding='utf-8')
    return template.replace('@tracker@', tracker).replace('@receiver@', receiver).replace('@group@', group)


def setup(args, rows):
    if not args.tracker and not args.receiver and sys.stdin.isatty() and sys.stderr.isatty():
        print_devices(rows, file=sys.stderr)
        require(len(rows) >= 2, 'Connect both boards first.')
        for role in ('tracker', 'receiver'):
            print(f'Enter the verified {role} port (e.g. /dev/ttyACM0): ', end='', file=sys.stderr, flush=True)
            setattr(args, role, input().strip())
    require(args.tracker and args.receiver, 'Specify both --tracker and --receiver using luna devices.')
    sockets = {row['port']: row['socket'] for row in rows}
    require(args.tracker in sockets and args.receiver in sockets,
            'Select two currently detected XIAO devices by /dev/ttyACM number. Run luna devices.')
    text = render(sockets[args.tracker], sockets[args.receiver], args.group, args.format)
    if args.output is None:
        print(text, end='')
        return
    try:
        with args.output.open('x', encoding='utf-8') as output:
            output.write(text)
    except FileExistsError:
        raise Refuse('Output already exists. Choose a new filename.') from None
    except OSError:
        raise Refuse('Cannot write the setup file. Use a new file in a writable directory.') from None
    print('Created a USB configuration for review. Not installed. See docs/installation.md.')
