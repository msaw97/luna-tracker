"""Linux discovery and setup: no serial, elevated permissions or real hardware."""

import json
import stat
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import usb_setup
from probe import Refuse
from test_station import run_cli

TX = 'pci-0000:01:00.0-usb-0:1:1.0'
RX = 'platform-usb-0:2.3:1.0'
DEVICES = [
    {'port': '/dev/ttyACM5', 'socket': TX, 'aliases': []},
    {'port': '/dev/ttyACM2', 'socket': RX, 'aliases': []},
]
SELECT = ['--tracker', '/dev/ttyACM5', '--receiver', '/dev/ttyACM2']


def device(name, number, socket, model=b'1001'):
    usb = SimpleNamespace(attributes={'idVendor': b'303a', 'idProduct': model, 'serial': b'never disclose'})
    return SimpleNamespace(sys_name=name, device_number=number,
                           properties={'ID_PATH': socket, 'ID_SERIAL': 'never disclose'},
                           find_parent=lambda *_: usb)


class UsbSetupTests(unittest.TestCase):
    def setUp(self):
        serial = self.enterContext(patch('probe.StationPort', side_effect=AssertionError('unexpected serial open')))
        self.addCleanup(serial.assert_not_called)

    def test_status_offline_does_not_enumerate_or_stat_ports(self):
        with patch('usb_setup.discover') as discovery, patch('station.ports') as ports:
            code, out, _ = run_cli('status', '--offline', '--json')
            self.assertEqual(code, 0)
            self.assertTrue(json.loads(out)['environment']['ready'])
            discovery.assert_not_called()
            ports.assert_not_called()

    def test_discovery_ignores_unrelated_hardware_and_private_properties(self):
        with patch('usb_setup.pyudev.Context') as context, patch('usb_setup.os.stat', side_effect=FileNotFoundError):
            context.return_value.list_devices.return_value = [
                device('ttyACM5', 50, TX), device('ttyACM3', 51, RX, b'1234'),
                device('ttyUSB2', 52, TX), device('ttyACM2', 53, RX),
            ]
            code, out, err = run_cli('devices', '--json')
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out), DEVICES[::-1])
        self.assertNotIn('never disclose', out + err)

    def test_private_port_directory_uses_hotplug_names_for_both_roles(self):
        with patch('usb_setup.os.path.isdir', return_value=True):
            self.assertEqual(usb_setup.port_aliases(), {'tracker': '/dev/luna-ports/tracker',
                                                        'receiver': '/dev/luna-ports/receiver'})
        with patch('usb_setup.os.path.isdir', return_value=False):
            self.assertEqual(usb_setup.port_aliases(), {'tracker': '/dev/luna-tracker', 'receiver': '/dev/luna-receiver'})

    def test_emulator_receiver_requires_specific_socket_model_and_raw_access(self):
        tracker = device('ttyACM5', 50, TX)
        receiver = device('ttyACM2', 53, RX)
        tracker.find_parent().device_number = 101
        usb = receiver.find_parent()
        usb.device_number = 102
        topology = {'devpath': '2.3', 'busnum': '1', 'devnum': '9'}

        class Attributes(dict):
            asstring = staticmethod(topology.__getitem__)

        usb.attributes = Attributes(usb.attributes)
        devices = {usb_setup.PORTS['tracker']: 50, usb_setup.PORTS['receiver']: 53, '/dev/bus/usb/001/009': 102}

        def lookup(path):
            return SimpleNamespace(st_mode=stat.S_IFCHR, st_rdev=devices[path])

        def tty(_, kind, number):
            self.assertEqual(kind, 'char')
            return {50: tracker, 53: receiver}[number]

        with patch('usb_setup.os.stat', side_effect=lookup), patch('usb_setup.os.access', return_value=True) as access, \
                patch('usb_setup.pyudev.Context'), patch('usb_setup.pyudev.Devices.from_device_number', side_effect=tty):
            target = usb_setup.receiver_usb()
            self.assertEqual(target.selector, 'vendorid=0x303a,productid=0x1001,hostbus=1,hostport=2.3')
            self.assertEqual(target.address, '9')
            for values, key, wrong in ((devices, usb_setup.PORTS['tracker'], 53), (devices, '/dev/bus/usb/001/009', 103),
                                       (topology, 'devpath', '2,hostaddr=7'), (topology, 'devnum', '0'),
                                       (topology, 'busnum', ''), (usb.attributes, 'idProduct', b'0000')):
                with patch.dict(values, {key: wrong}), self.assertRaises(Refuse):
                    usb_setup.receiver_usb()
            access.return_value = False
            with self.assertRaisesRegex(Refuse, 'raw USB'):
                usb_setup.receiver_usb()

    def test_first_run_needs_no_boards_and_preserves_existing_aliases(self):
        assigned = [dict(d, aliases=[role]) for d, role in zip(DEVICES, ('tracker', 'receiver'))]
        with patch('usb_setup.setup') as generate:
            with patch('usb_setup.discover', return_value=[]), patch('station.port_state', return_value=('missing', None)):
                code, out, _ = run_cli('setup')
                self.assertEqual(code, 0)
                self.assertIn('luna setup usb', out)
            with patch('usb_setup.discover', return_value=assigned), patch('station.port_state', side_effect=[('ready', 1), ('ready', 2)]):
                code, out, _ = run_cli('setup')
                self.assertEqual(code, 0)
                self.assertIn('USB aliases ready', out)
            generate.assert_not_called()

    def test_setup_follows_explicit_selection_not_enumeration(self):
        with patch('usb_setup.discover', return_value=DEVICES):
            code, rules, _ = run_cli('setup', *SELECT)
            self.assertEqual(code, 0)
            self.assertEqual(rules, usb_setup.render(TX, RX))
            self.assertEqual(run_cli('setup', 'usb', *SELECT), (0, rules, ''))
            self.assertEqual(rules.count('ENV{ID_VENDOR_ID}=="303a", ENV{ID_MODEL_ID}=="1001"'), 2)
            self.assertEqual(rules.count('MODE:="0660"'), 2)
            self.assertEqual(rules.count('GROUP:="luna"'), 2)
            self.assertTrue(any(TX in s and 'luna-tracker' in s for s in rules.splitlines()))
            self.assertTrue(any(RX in s and 'luna-receiver' in s for s in rules.splitlines()))
            code, module, _ = run_cli('setup', *SELECT, '--format', 'nixos', '--group', 'radios')
            self.assertEqual(code, 0)
            self.assertIn(f'trackerPath = "{TX}";', module)
            self.assertIn('group = "radios";', module)

    def test_setup_requires_two_detected_and_distinct_sockets(self):
        with patch('usb_setup.discover', return_value=DEVICES), patch('usb_setup.sys.stdin.isatty', return_value=False):
            for opts in ([], SELECT[:2], SELECT[:-1] + ['/dev/ttyACM5'], SELECT[:-1] + ['/dev/ttyACM8']):
                code, out, _ = run_cli('setup', *opts)
                self.assertEqual((code, out), (2, ''))
        for socket in (None, '', TX, '*', 'bad"name', 'bad\nname', '${builtins.currentSystem}'):
            with self.assertRaises(Refuse):
                usb_setup.render(TX, socket)
        for group in ('', 'bad"group', 'unsafe\n', '*', 'a' * 40):
            with self.assertRaises(Refuse):
                usb_setup.render(TX, RX, group)

    def test_output_is_new_and_never_replaces_existing_file(self):
        with tempfile.TemporaryDirectory() as folder, patch('usb_setup.discover', return_value=DEVICES):
            file = Path(folder) / '99-luna.rules'
            args = ['setup', *SELECT, '--output', str(file)]
            self.assertEqual(run_cli(*args)[0], 0)
            self.assertEqual(run_cli(*args, '--group', 'other')[0], 2)
            self.assertEqual(file.read_text(), usb_setup.render(TX, RX))
