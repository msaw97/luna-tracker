"""Read-only Linux USB discovery and unprivileged, socket-specific rule generation."""

import os
import re
import stat
import sys
from pathlib import Path
from typing import NamedTuple

import pyudev
from probe import Refuse, require

TEMPLATE = Path(__file__).resolve().parents[1] / 'nix' / 'usb' / 'luna.rules.in'
SOCKET = re.compile(r'[A-Za-z0-9][A-Za-z0-9_.:-]*')
GROUP = re.compile(r'[A-Za-z_][A-Za-z0-9_-]{0,30}')
USB_MODEL = ('303a', '1001')  # USB Serial/JTAG, also used by ROM and unrelated firmware.


def port_aliases():
    # A private /dev can have an administrator-maintained hotplug directory.
    # Do not fall back to stale per-device binds if a board is disconnected.
    prefix = '/dev/luna-ports/' if os.path.isdir('/dev/luna-ports') else '/dev/luna-'
    return {role: prefix + role for role in ('tracker', 'receiver')}


PORTS = port_aliases()


def discover():
    """Use kernel device numbers and udev properties, never serial numbers or radio data."""
    aliases = {}
    for role in ('tracker', 'receiver'):
        try:
            info = os.stat(PORTS[role])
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


class ReceiverUSB(NamedTuple):
    selector: str
    address: str  # Detect re-enumeration during confirmation; not an emulator option.


def receiver_usb():
    """Resolve the socket alias to one raw USB node, without opening either radio."""
    context = pyudev.Context()

    def parent(path):
        info = os.stat(path)
        require(stat.S_ISCHR(info.st_mode), f'{path} is not a character device.')
        tty = pyudev.Devices.from_device_number(context, 'char', info.st_rdev)
        usb = tty.find_parent('usb', 'usb_device')
        require(re.fullmatch(r'ttyACM[0-9]+', tty.sys_name) and usb is not None,
                f'{path} is not a USB CDC ACM port.')
        return usb

    try:
        usb = parent(PORTS['receiver'])
        if os.path.exists(PORTS['tracker']):
            require(parent(PORTS['tracker']).device_number != usb.device_number,
                    'Both aliases point to the same USB device. Check the physical sockets.')
        model = tuple(usb.attributes.get(key) for key in ('idVendor', 'idProduct'))
        require(model == tuple(value.encode('ascii') for value in USB_MODEL), 'Unexpected Receiver USB model.')
        bus, address, port = (usb.attributes.asstring(key) for key in ('busnum', 'devnum', 'devpath'))
        require(all(re.fullmatch('[1-9][0-9]{0,2}', value) for value in (bus, address))
                and int(address) <= 127 and re.fullmatch(r'[1-9][0-9]*(\.[1-9][0-9]*)*', port),
                'Invalid Receiver USB topology.')
        node = f'/dev/bus/usb/{int(bus):03d}/{int(address):03d}'
        require(os.access(node, os.R_OK | os.W_OK),
                'Need read/write access to the Receiver raw USB node. Serial permissions are separate.')
        raw = os.stat(node)
        require(stat.S_ISCHR(raw.st_mode) and raw.st_rdev == usb.device_number, 'Stale Receiver USB node.')
    except (OSError, KeyError, ValueError, pyudev.DeviceNotFoundError):
        raise Refuse(f"Cannot resolve {PORTS['receiver']}. Check the sockets with luna devices.") from None
    vendor, product = USB_MODEL
    # Emulator 37.3.9 -help-usb-passthrough: always include the bus and physical port.
    # The two boards share VID/PID, so a model-only fallback could take the Transmitter.
    return ReceiverUSB(f'vendorid=0x{vendor},productid=0x{product},hostbus={bus},hostport={port}', address)


def print_devices(rows, file):
    if not rows:
        print('No USB Serial/JTAG candidates detected. Check data cables and CDC ACM.', file=file)
        return
    print('Candidates only. The same USB model can be ROM or unrelated firmware.', file=file)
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
            'Select two USB candidates by /dev/ttyACM number. Run luna devices.')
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
