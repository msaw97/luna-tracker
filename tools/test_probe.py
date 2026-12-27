"""Bounded LL1 wire/transport checks with no physical device or PTY."""

import io
import secrets
import termios
import time
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import probe


class WireTests(unittest.TestCase):
    def setUp(self):
        self.nonce = probe.nonce()

    def test_linux_exclusive_serial_avoids_modem_control_and_hangup(self):
        with patch('serial.serialposix.fcntl.ioctl') as ioctl:
            closed = probe.StationPort()
            closed._update_dtr_state()
            closed._update_rts_state()
            ioctl.assert_not_called()
        with patch('probe.StationPort') as serial, patch('probe.os.stat', return_value=SimpleNamespace(st_rdev=7)), \
                patch('probe.os.fstat', return_value=SimpleNamespace(st_rdev=7)), \
                patch('probe.termios.tcgetattr', return_value=[0, 0, termios.HUPCL | termios.CLOCAL]), \
                patch('probe.termios.tcsetattr') as configure:
            with probe.connect('fake') as port:
                self.assertIs(port, serial.return_value.__enter__.return_value)
                self.assertEqual(serial.call_args.kwargs['baudrate'], 115200)
                self.assertTrue(serial.call_args.kwargs['exclusive'])
                self.assertGreater(serial.call_args.kwargs['write_timeout'], 0)
                self.assertEqual(configure.call_args.args[-1][2], termios.CLOCAL)
            serial.return_value.__exit__.assert_called_once()
            with patch('probe.os.fstat', return_value=SimpleNamespace(st_rdev=8)), \
                    self.assertRaises(probe.Refuse), probe.connect('fake'):
                self.fail('accepted changed alias')

    def test_nonce_rejects_zero_and_wire_is_lf_terminated(self):
        with patch('probe.secrets.token_hex', side_effect=['0' * 16, self.nonce]) as random:
            self.assertTrue(probe.nonce() == self.nonce)
            self.assertEqual(random.call_count, 2)
        wire = io.BytesIO()
        probe.send(wire, 'INFO', self.nonce)
        self.assertTrue(wire.getvalue() == f'LL1 INFO {self.nonce}\n'.encode('ascii'))
        for nonce in ('0' * 16, 'a' * 15, 'A' * 16, 'z' * 16, 'b' * 17):
            with self.assertRaises(probe.Refuse):
                probe.send(wire, 'INFO', nonce)
        for value in ('\n', 'x' * 127, ' ', 'é'):
            with self.assertRaises(probe.Refuse):
                probe.send(wire, 'SET', self.nonce, value)
        with patch.object(wire, 'write', return_value=1), self.assertRaises(probe.Refuse):
            probe.send(wire, 'INFO', self.nonce)

    def test_frame_limits_and_invalid_replies(self):
        def read(data):
            return probe.receive(io.BytesIO(data), self.nonce, time.monotonic() + 1)

        start = f'LL1 INFO {self.nonce} '.encode('ascii')
        boundary = start.ljust(126, b'x')
        self.assertEqual(read(boundary + b'\n')[0], 'INFO')
        for data in (boundary + b'x\n', start + b'x\r\n', start + b'x\t\n', start + b'x\x00\n',
                     start + b'\xff\n', start + b' x\n', b'LL1 ERROR\n', b'LL1 BOOT\n', b'\n',
                     start.replace(b'LL1', b'LL2') + b'x\n', b'LL1 INFO 0 N NEW -\n'):
            with self.assertRaises(probe.Refuse):
                read(data + start + b'x\n')

    def test_truncated_frame_never_completed_by_another_command(self):
        with patch('probe.time.monotonic', side_effect=[0, 0, 1]):
            self.assertIsNone(probe.receive(io.BytesIO(b'LL'), self.nonce, 1))

    def test_info_requires_consistent_role_state_and_full_lowercase_proof(self):
        valid = secrets.token_hex(32)
        for fields in (('T', 'NEW', '-'), ('N', 'NEW', valid), ('N', 'STAGED', valid), ('T', 'ARMED', '-'),
                       ('X', 'ARMED', valid), ('T', 'STAGING', valid), ('R', 'ARMED', 'A' * 64),
                       ('T', 'STAGED', valid[:-1]), ('T', 'STAGED', valid + '0'), ('R', 'ARMED', valid, 'x')):
            with patch('probe.request', return_value=('INFO', *fields)), self.assertRaises(probe.Refuse):
                probe.info(None, self.nonce)
        with patch('probe.request', return_value=('INFO', 'R', 'ARMED', valid)):
            self.assertTrue(valid not in repr(probe.info(None, self.nonce)))
