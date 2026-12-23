"""Linux discovery and setup: no serial, elevated permissions or real hardware."""

import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import usb_setup
from presets import Refuse
from test_station import run_cli

TX = 'pci-0000:01:00.0-usb-0:1:1.0'
RX = 'platform-usb-0:2.3:1.0'
DEVICES = [
    {'port': '/dev/ttyACM5', 'socket': TX, 'aliases': []},
    {'port': '/dev/ttyACM2', 'socket': RX, 'aliases': []},
]
SELECT = ['--tracker', '/dev/ttyACM5', '--receiver', '/dev/ttyACM2']


def device(name, number, socket, model=b'0059'):
    usb = SimpleNamespace(attributes={'idVendor': b'2886', 'idProduct': model, 'serial': b'never disclose'})
    return SimpleNamespace(sys_name=name, device_number=number,
                           properties={'ID_PATH': socket, 'ID_SERIAL': 'never disclose'},
                           find_parent=lambda *_: usb)


class UsbSetupTests(unittest.TestCase):
    def setUp(self):
        serial = self.enterContext(patch('probe.SerialInterface', side_effect=AssertionError('unexpected serial open')))
        self.addCleanup(serial.assert_not_called)

    def test_status_offline_does_not_enumerate_or_stat_ports(self):
        with patch('usb_setup.discover') as discovery, patch('station.ports') as ports:
            code, out, _ = run_cli('status', '--offline', '--json')
            self.assertEqual(code, 0)
            self.assertTrue(json.loads(out)['environment']['ready'])
            discovery.assert_not_called()
            ports.assert_not_called()

    def test_discovery_ignores_unrelated_hardware_and_private_properties(self):
        with patch('usb_setup.pyudev.Context') as context:
            context.return_value.list_devices.return_value = [
                device('ttyACM5', 50, TX), device('ttyACM3', 51, RX, b'1234'),
                device('ttyUSB2', 52, TX), device('ttyACM2', 53, RX),
            ]
            code, out, err = run_cli('devices', '--json')
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out), DEVICES[::-1])
        self.assertNotIn('never disclose', out + err)

    def test_setup_follows_explicit_selection_not_enumeration(self):
        with patch('usb_setup.discover', return_value=DEVICES):
            code, rules, _ = run_cli('setup', *SELECT)
            self.assertEqual(code, 0)
            self.assertEqual(rules, usb_setup.render(TX, RX))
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
