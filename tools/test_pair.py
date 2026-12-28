"""Exercise the station against in-memory LL1 peers. No real ports, keys or RF."""

import getpass
import hashlib
import hmac
import json
import re
import secrets
import unittest
import warnings
from contextlib import contextmanager
from unittest.mock import patch

import monitor
import station
from test_station import run_cli

CFG2_CAPS = 'CAPS @ CFG1\nCAPS @ CFG2\n'


class Board:
    def __init__(self, bench, socket):
        self.bench = bench
        self.socket = socket
        self.role = 'N'
        self.state = 'NEW'
        self.key = None
        self.setup = self.session = None
        self.incoming = bytearray()
        self.stream = ''
        self.boot_before = set()
        self.result = 'QUEUED @\nAPPLIED @ 10\n'
        self.wifi_reply = 'SAVED @\n'
        self.password = None
        self.fail = None

    def read(self, size):
        if not self.incoming:
            self.bench.elapsed += 0.2
            return b''
        data = bytes(self.incoming[:size])
        del self.incoming[:size]
        return data

    def write(self, line):
        if len(line) > 127 or not re.fullmatch(rb'LL1 [A-Z]+ [a-f0-9]{16}( [a-zA-Z0-9]+)*\n', line):
            raise AssertionError('malformed command')
        _, verb, nonce, *args = line[:-1].decode('ascii').split(' ')
        if int(nonce, 16) == 0:
            raise AssertionError('zero nonce')
        self.bench.calls.append((self.socket, verb))
        self.bench.private.add(nonce)
        if self.fail == verb:
            response = 'ERROR\n'
        else:
            response = self.reply(verb, nonce, args)
        if verb in self.boot_before:
            self.incoming.extend(b'LL1 BOOT\n')
        for item in response.splitlines():
            self.incoming.extend(('LL1 ' + item.replace('@', nonce) + '\n').encode('ascii'))
        return len(line)

    def reply(self, verb, nonce, args):
        if verb == 'INFO' and not args:
            self.setup = nonce
            proof = '-'
            if self.key:
                proof = hmac.new(self.key, nonce.encode('ascii'), hashlib.sha256).hexdigest()
                self.bench.private.add(proof)
            return f'INFO @ {self.role} {self.state} {proof}\n'
        if verb == 'STAGE' and nonce == self.setup and self.state == 'NEW':
            role, key = args
            if role != self.socket or not re.fullmatch('[a-f0-9]{64}', key):
                raise AssertionError('bad role or key')
            self.bench.private.add(key)
            self.role, self.state, self.key = role, 'STAGED', bytes.fromhex(key)
            return 'STAGED @\n'
        if verb == 'ARM' and nonce == self.setup and not args and self.key:
            self.state = 'ARMED'
            return 'ARMED @\n'
        if verb == 'WIFI' and nonce == self.setup and self.state == 'ARMED' and len(args) == 1:
            self.password = args[0]
            return self.wifi_reply
        if self.role == 'R' and self.state == 'ARMED':
            if verb == 'HELLO' and not args:
                self.session = nonce
                return 'READY @\n' + self.stream
            if nonce == self.session and ((verb == 'GET' and not args) or (verb == 'SET' and args == ['10'])):
                return self.result
        raise AssertionError('unexpected command or nonce')


class PairTests(unittest.TestCase):
    def setUp(self):
        self.elapsed = 0
        self.calls = []
        self.private = set()
        self.tx = Board(self, 'T')
        self.rx = Board(self, 'R')
        self.closed = []
        self.enterContext(patch('probe.time.monotonic', side_effect=lambda: self.elapsed))
        self.port_state = self.enterContext(patch('station.port_state', side_effect=lambda path: ('ready', path)))
        self.enterContext(patch('probe.connect', self.connect))
        self.enterContext(patch('pair.require_console'))
        self.prompt = self.enterContext(patch('builtins.input', return_value=''))

    @contextmanager
    def connect(self, path):
        board = {station.PORTS['tracker']: self.tx, station.PORTS['receiver']: self.rx}[path]
        try:
            yield board
        finally:
            self.closed.append(board.socket)
            board.incoming.clear()

    def cli(self, *args, answer='', expected=0):
        self.prompt.return_value = answer
        self.calls.clear()
        code, out, err = run_cli(*args)
        self.assertFalse(any(value in out + err for value in self.private))
        self.assertEqual(code, expected)
        return out + err

    def paired(self, state='ARMED'):
        key = secrets.token_bytes(32)
        for board in (self.tx, self.rx):
            board.role, board.key, board.state = board.socket, key, state

    def test_new_stage_verify_and_arm_are_separate_and_nonce_bound(self):
        info = [('T', 'INFO'), ('R', 'INFO')]
        self.assertIn('NEW', self.cli('inspect'))
        self.assertEqual(self.calls, info)
        self.cli('verify', expected=2)
        self.cli('arm', answer='EU868', expected=2)
        self.prompt.assert_not_called()
        self.cli('stage', answer='stage', expected=2)
        self.assertEqual(self.calls, info)
        with patch('pair.hmac.compare_digest', wraps=hmac.compare_digest) as compare:
            self.assertIn('STAGED', self.cli('stage', answer='STAGE'))
            self.assertEqual(compare.call_count, 2)
        self.assertEqual(self.calls, info + [('T', 'STAGE'), ('R', 'STAGE')] + info)
        self.assertTrue(len(self.tx.key) == 32 and self.tx.key == self.rx.key)
        previous = self.tx.setup
        self.assertIn('STAGED', self.cli('verify'))
        self.assertEqual(self.calls, info)
        self.assertTrue(self.tx.setup == self.rx.setup != previous)
        self.cli('stage', answer='STAGE', expected=2)
        self.assertEqual(self.calls, info)
        self.cli('arm', answer='EU868 ', expected=2)
        self.assertEqual(self.calls, info)
        self.assertIn('ARMED', self.cli('arm', answer='EU868'))
        self.assertEqual(self.calls, info + [('R', 'ARM'), ('T', 'ARM')] + info)
        self.assertIn('ARMED', self.cli('arm'))
        self.assertEqual(self.calls, info)  # idempotent, no need to re-arm
        self.assertIn('ARMED', self.cli('verify'))
        self.cli('stage', answer='STAGE', expected=2)
        self.assertEqual(self.calls, info)

    def test_boot_preamble_only_during_info_and_hello(self):
        self.tx.boot_before = {'INFO'}
        self.rx.boot_before = {'INFO', 'HELLO'}
        self.assertIn('NEW', self.cli('inspect'))
        self.tx.boot_before.add('STAGE')
        self.assertIn('external full clean', self.cli('stage', answer='STAGE', expected=2))
        self.assertNotIn(('R', 'STAGE'), self.calls)
        self.paired('STAGED')
        self.rx.boot_before.add('ARM')
        self.assertIn('external full clean', self.cli('arm', answer='EU868', expected=2))
        self.assertNotIn(('T', 'ARM'), self.calls)
        self.paired()
        self.rx.stream = 'S @ 10 1 -70 30\n'
        self.assertIn('RSSI', self.cli('watch', 'receiver', '--seconds', '1'))
        self.rx.boot_before.update(('GET', 'SET'))
        self.cli('profile', 'get', answer='GET', expected=2)
        self.cli('profile', 'set', 'walk', answer='TRACK', expected=2)

    def test_identification_required_before_changes_and_no_partial_resume(self):
        self.rx.fail = 'INFO'
        self.cli('stage', answer='STAGE', expected=2)
        self.prompt.assert_not_called()
        self.assertEqual(self.calls, [('T', 'INFO'), ('R', 'INFO')])
        self.rx.fail = 'STAGE'
        self.assertIn('external full clean', self.cli('stage', answer='STAGE', expected=2))
        self.assertEqual(self.closed, ['R', 'T', 'R', 'T'])
        self.assertEqual((self.tx.state, self.rx.state), ('STAGED', 'NEW'))
        for action in ('inspect', 'stage', 'arm', 'verify'):
            self.assertIn('external full clean', self.cli(action, expected=2))
            self.assertEqual(self.calls, [('T', 'INFO'), ('R', 'INFO')])

    def test_readback_checks_actual_fresh_key_not_just_equal_proofs(self):
        with patch('test_pair.hmac.new') as mac:
            # Both peers agree with each other, not with the host's fresh key.
            wrong = secrets.token_hex(32)
            self.private.add(wrong)
            mac.return_value.hexdigest.side_effect = [wrong, wrong, secrets.token_hex(32)]
            self.assertIn('Fresh key not confirmed', self.cli('stage', answer='STAGE', expected=2))

    def test_wrong_role_state_key_or_failed_receiver_blocks_tracker(self):
        self.paired('STAGED')
        self.rx.role = 'T'
        self.cli('arm', expected=2)
        self.rx.role = 'R'
        self.rx.state = 'ARMED'
        self.cli('arm', expected=2)
        self.rx.state = 'STAGED'
        self.rx.key = secrets.token_bytes(32)
        self.cli('arm', expected=2)
        self.prompt.assert_not_called()
        self.paired('STAGED')
        self.rx.fail = 'ARM'
        self.assertIn('external full clean', self.cli('arm', answer='EU868', expected=2))
        self.assertEqual(self.calls, [('T', 'INFO'), ('R', 'INFO'), ('R', 'ARM')])
        self.rx.fail = None
        self.tx.fail = 'ARM'
        self.cli('arm', answer='EU868', expected=2)
        self.assertEqual((self.tx.state, self.rx.state), ('STAGED', 'ARMED'))
        self.cli('arm', answer='EU868', expected=2)
        self.assertEqual(self.calls, [('T', 'INFO'), ('R', 'INFO')])

    def test_status_works_independently_and_has_no_raw_fields(self):
        self.paired()
        data = json.loads(self.cli('status', 'receiver', '--json'))
        self.assertEqual(self.calls, [('R', 'INFO')])
        self.assertEqual(data['receiver'], {'role': 'R', 'provisioning': 'ARMED', 'state': 'read OK',
                                            'port': station.PORTS['receiver']})
        with patch('station.port_state', side_effect=[('ready', 1), ('missing', None)]):
            data = json.loads(self.cli('status', '--json', expected=1))
        self.assertEqual(data['tracker']['role'], 'T')
        self.assertEqual(data['receiver']['state'], 'missing')
        self.assertEqual(self.calls, [('T', 'INFO')])

    def test_ota_setup_and_rotation_use_one_alias_and_the_fresh_info_nonce(self):
        self.paired()
        for role, board, password in (('tracker', self.tx, 'aB09' * 4), ('receiver', self.rx, 'b01' * 21),
                                      ('tracker', self.tx, 'cD21' * 5)):
            self.private.add(password)
            self.port_state.reset_mock()
            self.closed.clear()
            previous = board.setup
            with patch('pair.getpass.getpass', return_value=password) as hidden:
                out = self.cli('ota-password', role, answer='OTA')
            self.assertEqual(hidden.call_count, 2)
            self.port_state.assert_called_once_with(station.PORTS[role])
            self.assertEqual(self.calls, [(board.socket, 'INFO'), (board.socket, 'WIFI')])
            self.assertEqual(self.closed, [board.socket])
            self.assertTrue(board.setup != previous and board.password == password)
            self.assertIn('SAVED', out)
            self.assertIn('not encrypted', out)

    def test_ota_checks_port_identity_and_state_before_asking_for_consent(self):
        with patch('pair.getpass.getpass') as hidden:
            with patch('station.port_state', return_value=('missing', None)):
                self.cli('ota-password', 'receiver', expected=2)
                self.assertEqual(self.closed, [])
            self.cli('ota-password', 'receiver', expected=2)  # NEW
            self.paired('STAGED')
            self.cli('ota-password', 'receiver', expected=2)
            self.paired()
            self.rx.role = 'T'
            self.cli('ota-password', 'receiver', expected=2)
            with patch.object(self.rx, 'reply', return_value='INFO stale R ARMED ' + 'a' * 64 + '\n'):
                self.cli('ota-password', 'receiver', expected=2)
            self.prompt.assert_not_called()
            hidden.assert_not_called()

    def test_ota_requires_exact_confirmation_and_two_matching_valid_entries(self):
        self.paired()
        sample = 'aB09' * 4
        self.private.update((sample, sample.swapcase(), sample[:-1], 'x' * 16))
        with patch('pair.getpass.getpass') as hidden:
            for answer in ('', 'ota', 'OTA ', 'STAGE'):
                self.cli('ota-password', 'tracker', answer=answer, expected=2)
                self.assertEqual(self.calls, [('T', 'INFO')])
            hidden.assert_not_called()
            for bad in ('', sample[:-1], sample * 4, 'x' * 16, sample + ' ', sample + '_', sample + 'é', sample + '\n'):
                hidden.side_effect = [bad, bad]
                self.cli('ota-password', 'tracker', answer='OTA', expected=2)
                self.assertEqual(self.calls, [('T', 'INFO')])
            hidden.side_effect = [sample, sample.swapcase()]
            self.cli('ota-password', 'tracker', answer='OTA', expected=2)
            self.assertEqual(self.calls, [('T', 'INFO')])

    def test_ota_no_stdin_or_echo_fallback_without_controlling_tty(self):
        self.paired()
        with patch('pair.sys.stdin') as stdin, patch('getpass.os.open', side_effect=OSError) as tty, \
                patch('getpass._raw_input') as read, warnings.catch_warnings():
            warnings.simplefilter('ignore', getpass.GetPassWarning)
            self.cli('ota-password', 'receiver', answer='OTA', expected=2)
            self.assertEqual(tty.call_args.args[0], '/dev/tty')
            stdin.fileno.assert_not_called()
            read.assert_not_called()
            self.assertIs(station.sys.stdin, stdin)
        self.assertEqual(self.calls, [('R', 'INFO')])

    def test_ota_aborts_on_second_prompt_failure_without_leaking_input(self):
        self.paired()
        sample = 'aB09' * 4
        self.private.add(sample)
        for failure, code in ((getpass.GetPassWarning, 2), (EOFError, 2), (OSError, 2), (KeyboardInterrupt, 130)):
            with patch('pair.getpass.getpass', side_effect=[sample, failure(sample)]):
                self.cli('ota-password', 'receiver', answer='OTA', expected=code)
                self.assertEqual(self.calls, [('R', 'INFO')])

    def test_ota_requires_exact_saved_ack_and_never_retries_or_echoes_wire_data(self):
        self.paired()
        sample = 'aB09' * 4
        self.private.add(sample)
        with patch('pair.getpass.getpass', return_value=sample):
            for bad in ('ERROR', '', 'BOOT\nSAVED @', 'SAVED stale', 'ARMED @', 'SAVED @ ' + sample, 'WIFI @ ' + sample):
                self.rx.wifi_reply = bad
                out = self.cli('ota-password', 'receiver', answer='OTA', expected=2)
                self.assertNotIn('SAVED', out)
                self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'WIFI')])

    def test_rx_requires_identified_armed_receiver_and_explicit_consent(self):
        for state, role in (('STAGED', 'R'), ('ARMED', 'T')):
            self.paired(state)
            self.rx.role = role
            self.cli('watch', 'receiver', expected=2)
            self.cli('profile', 'get', expected=2)
            self.assertEqual(self.calls, [('R', 'INFO')])
        self.prompt.assert_not_called()
        self.paired()
        self.cli('profile', 'set', 'walk', answer='track', expected=2)
        self.assertEqual(self.calls, [('R', 'INFO')])

    def test_watch_validates_both_report_kinds_but_never_outputs_location_or_counter(self):
        self.paired()
        self.private.update(('1789000000100', '150000123', '-123000123', '9001', '9002'))
        self.rx.stream = 'P @ 10 9001 1789000000100 150000123 -123000123 -105 -28\nS @ 300 9002 -72 20\n'
        out = self.cli('watch', 'receiver', '--seconds', '1', '--json')
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO')])
        self.assertEqual([json.loads(line) for line in out.splitlines()], [
            {'event': 'position', 'period_s': 10, 'rssi_dbm': -105, 'snr_db': -2.8},
            {'event': 'status', 'period_s': 300, 'rssi_dbm': -72, 'snr_db': 2.0},
        ])
        self.assertIn('RSSI', self.cli('watch', 'receiver', '--seconds', '1'))
        self.rx.stream = ''
        self.cli('watch', 'receiver', '--seconds', '1', expected=3)

    def test_watch_custom_config_displays_only_validated_settings_and_signal(self):
        self.paired()
        self.private.update(('1789000000100', '150000123', '-123000123', '9001', '9002'))
        self.rx.stream = ('CAPS @ CFG1\nP @ 30000:10:8 9001 1789000000100 150000123 -123000123 -105 -28\n'
                          'S @ 5000:15:10 9002 -72 20\n')
        out = self.cli('watch', 'receiver', '--seconds', '1', '--json')
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO')])
        self.assertEqual([json.loads(line) for line in out.splitlines()], [
            {'event': 'position', 'gps_ms': 30000, 'period_s': 10, 'sf': 8, 'rssi_dbm': -105, 'snr_db': -2.8},
            {'event': 'status', 'gps_ms': 5000, 'period_s': 15, 'sf': 10, 'rssi_dbm': -72, 'snr_db': 2.0},
        ])
        out = self.cli('watch', 'receiver', '--seconds', '1')
        self.assertIn('GPS 30000 ms  ·  radio 10 s  ·  SF8', out)
        self.assertIn('GPS 5000 ms  ·  radio 15 s  ·  SF10', out)

    def test_watch_cfg2_preserves_milliseconds_and_marks_only_unverified_status(self):
        self.paired()
        self.private.update(('1789000000100', '150000123', '-123000123', '9001', '9002'))
        self.rx.stream = (CFG2_CAPS + 'P @ M200:800:7 9001 1789000000100 150000123 -123000123 -105 -28\n'
                          'S @ U500:500:6 9002 -72 20\nS @ M200:400:5 9003 -70 30\nS @ 10 9004 -80 10\n')
        out = self.cli('watch', 'receiver', '--seconds', '1', '--json')
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO')])
        self.assertEqual([json.loads(line) for line in out.splitlines()], [
            {'event': 'position', 'gps_ms': 200, 'period_ms': 800, 'sf': 7, 'gps_rate_verified': True,
             'rssi_dbm': -105, 'snr_db': -2.8},
            {'event': 'status', 'gps_ms': 500, 'period_ms': 500, 'sf': 6, 'gps_rate_verified': False,
             'rssi_dbm': -72, 'snr_db': 2.0},
            {'event': 'status', 'gps_ms': 200, 'period_ms': 400, 'sf': 5, 'gps_rate_verified': True,
             'rssi_dbm': -70, 'snr_db': 3.0},
            {'event': 'status', 'period_s': 10, 'rssi_dbm': -80, 'snr_db': 1.0},
        ])
        out = self.cli('watch', 'receiver', '--seconds', '1')
        self.assertIn('GPS 200 ms  ·  radio 800 ms  ·  SF7', out)
        self.assertIn('GPS 500 ms  ·  radio 500 ms  ·  SF6  ·  GPS rate unverified', out)
        self.assertEqual(out.count('unverified'), 1)

    def test_caps_are_optional_ordered_once_after_ready_and_not_reports(self):
        self.paired()
        for caps in ('CAPS @ CFG1\n', CFG2_CAPS):
            self.rx.stream = caps
            self.cli('watch', 'receiver', '--seconds', '1', expected=3)
        for bad in ('CAPS stale CFG1', 'CAPS @', 'CAPS @ CFG2', 'CAPS @ CFG1 extra',
                    'CAPS @ CFG1\nCAPS @ CFG1', 'S @ 10 1 -70 30\nCAPS @ CFG1', 'CAPS @ CFG1 CFG2',
                    'CAPS @ CFG1\nCAPS stale CFG2', 'CAPS @ CFG1\nCAPS @ CFG2 extra', CFG2_CAPS + 'CAPS @ CFG2',
                    'CAPS @ CFG1\nS @ 10 1 -70 30\nCAPS @ CFG2'):
            self.rx.stream = bad + '\n'
            self.cli('watch', 'receiver', '--seconds', '1', expected=2)

    def test_fast_settings_require_cfg2_in_this_session_before_reports_or_queued(self):
        self.paired()
        self.rx.result = 'QUEUED @\nAPPLIED @ M200:800:7\n'
        for caps in ('', 'CAPS @ CFG1\n'):
            for prefix in ('M', 'U'):
                self.rx.stream = caps + f'S @ {prefix}200:800:7 1 -70 30\n'
                self.cli('watch', 'receiver', '--seconds', '1', expected=2)
            self.rx.stream = caps
            self.assertNotIn('APPLIED', self.cli('profile', 'get', answer='GET', expected=2))
        self.rx.stream = 'CAPS @ CFG1\n'
        self.rx.result = 'QUEUED @\nCAPS @ CFG2\nAPPLIED @ M200:800:7\n'
        self.cli('profile', 'get', answer='GET', expected=2)

    def test_watch_rejects_replay_foreign_session_and_malformed_measurements(self):
        self.paired()
        for bad in ('S @ 1 0 -70 30', 'S @ 1 2 -70 30', 'S @ 1 1 -70 30', 'S @ 5 3 -70 30', 'S @ 1 3 -70',
                    'S @ 1 3 +70 30', 'S @ 1 3 -70 2.0', 'S stale 1 3 -70 10', 'S @ 1 3 -70 30 extra',
                    'P @ 1 3 100 900000001 2 -65 10', 'P @ 1 3 100 3 -1800000001 -65 10', 'BOOT'):
            self.rx.stream = 'S @ 1 2 -70 20\n' + bad + '\n'
            self.cli('watch', 'receiver', '--seconds', '1', expected=2)

    def test_custom_profile_readback_and_preset_ack_compare_all_settings(self):
        self.paired()
        self.rx.stream = 'CAPS @ CFG1\nS @ 30000:3:9 1 -70 30\n'
        self.rx.result = 'QUEUED @\nS @ 60000:120:10 2 -70 30\nAPPLIED @ 30000:10:8\n'
        out = self.cli('profile', 'get', answer='GET')
        self.assertIn('APPLIED  custom  ·  GPS 30000 ms  ·  radio 10 s  ·  SF8', out)
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO'), ('R', 'GET')])
        for other in ('30000:10:7', '1000:10:8'):
            self.rx.result = f'QUEUED @\nAPPLIED @ {other}\n'
            self.cli('profile', 'set', 'walk', answer='TRACK', expected=2)
            self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO'), ('R', 'SET')])
        self.rx.result = 'QUEUED @\nAPPLIED @ 10\n'
        self.assertIn('APPLIED  walk  ·  10 s', self.cli('profile', 'set', 'walk', answer='TRACK'))

    def test_cfg2_profile_readback_interleaves_reports_and_cannot_confirm_a_preset(self):
        self.paired()
        self.rx.stream = CFG2_CAPS + 'S @ U200:1000:7 1 -70 30\n'
        self.rx.result = 'QUEUED @\nS @ M200:200:5 2 -70 30\nAPPLIED @ M200:200:5\n'
        out = self.cli('profile', 'get', answer='GET')
        self.assertIn('APPLIED  custom  ·  GPS 200 ms  ·  radio 200 ms  ·  SF5', out)
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO'), ('R', 'GET')])
        self.rx.result = 'QUEUED @\nAPPLIED @ M200:10000:7\n'
        self.assertNotIn('APPLIED', self.cli('profile', 'set', 'walk', answer='TRACK', expected=2))
        self.rx.result = 'QUEUED @\nAPPLIED @ 10\n'
        self.assertIn('APPLIED  walk  ·  10 s', self.cli('profile', 'set', 'walk', answer='TRACK'))
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO'), ('R', 'SET')])

    def test_cfg2_accepts_only_the_listed_settings_and_unverified_only_on_status(self):
        for gps, radio, sf in ((200, 1000, 7), (200, 800, 7), (500, 1000, 7), (500, 500, 6),
                               (200, 400, 6), (200, 200, 5), (200, 1000, 6), (200, 400, 5),
                               (200, 2000, 8), (200, 3000, 9), (200, 5000, 10), (200, 10000, 7)):
            token = f'{gps}:{radio}:{sf}'
            self.assertEqual(monitor.period('M' + token, cfg2=True), (gps, radio, sf, True))
            self.assertEqual(monitor.period('U' + token, cfg2=True, status=True), (gps, radio, sf, False))
        self.paired()
        self.rx.stream = CFG2_CAPS + 'P @ U200:800:7 1 100 3 2 -70 30\n'
        self.cli('watch', 'receiver', '--seconds', '1', expected=2)
        self.rx.stream = CFG2_CAPS
        self.rx.result = 'QUEUED @\nAPPLIED @ U200:800:7\n'
        self.assertNotIn('APPLIED', self.cli('profile', 'get', answer='GET', expected=2))
        for bad in ('200:800:7', 'm200:800:7', 'M200:1:7', 'M1000:1000:7', 'M500:800:7', 'M200:500:6',
                    'M200:200:7', 'U200:400:7', 'M0200:800:7', 'M200:0800:7', 'M200:800:07', 'M200:800:7:1'):
            with self.subTest(token=bad), self.assertRaises(station.Refuse):
                monitor.period(bad, cfg2=True, status=True)

    def test_period_presets_and_custom_boundaries(self):
        self.assertEqual(monitor.period('1'), (1000, 1, 7))
        self.assertEqual(monitor.period('10'), (1000, 10, 7))
        self.assertEqual(monitor.period('300'), (300000, 300, 7))
        for gps, seconds, sf in ((5000, 1, 7), (10000, 2, 8), (30000, 3, 9), (5000, 5, 10), (300000, 300, 10)):
            self.assertEqual(monitor.period(f'{gps}:{seconds}:{sf}'), (gps, seconds, sf))

    def test_malformed_custom_periods_fail_closed_on_reports_and_readback(self):
        self.paired()
        for bad in ('01', '1000:1', '1000::7', '1000:1:7:8', '+1000:1:7', '01000:1:7', '1000:01:7', '1000:1:07',
                    '1000:1:7x', '2000:2:8', '1000:4:7', '1000:1:6', '1000:10:11', '1000:1:8', '1000:2:9',
                    '1000:3:10', '5000:3:9', '10000:15:7'):
            with self.subTest(token=bad):
                self.rx.stream = f'CAPS @ CFG1\nS @ {bad} 1 -70 30\n'
                self.cli('watch', 'receiver', '--seconds', '1', expected=2)
                self.rx.stream = 'CAPS @ CFG1\n'
                self.rx.result = f'QUEUED @\nAPPLIED @ {bad}\n'
                self.assertNotIn('APPLIED', self.cli('profile', 'get', answer='GET', expected=2))

    def test_async_profile_confirmation_interleaves_reports_and_never_resends(self):
        self.paired()
        self.rx.stream = 'S @ 300 1 -100 5\n'
        self.rx.result = 'QUEUED @\nS @ 300 2 -90 4\nAPPLIED @ 10\n'
        self.assertIn('APPLIED  walk', self.cli('profile', 'set', 'walk', answer='TRACK'))
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO'), ('R', 'SET')])
        self.rx.result = 'QUEUED @\nAPPLIED @ 1\n'
        self.assertIn('APPLIED  active', self.cli('profile', 'get', answer='GET'))
        self.assertEqual(self.calls, [('R', 'INFO'), ('R', 'HELLO'), ('R', 'GET')])
        for bad in ('APPLIED @ 10\n', 'ERROR\n', 'QUEUED @\nFAILED @\n', 'QUEUED @\nAPPLIED @ 1\n',
                    'QUEUED @\nAPPLIED stale 10\n', 'QUEUED @\nAPPLIED @ 5\n', 'QUEUED @\n'):
            self.rx.result = bad
            self.cli('profile', 'set', 'walk', answer='TRACK', expected=2)
            self.assertEqual(self.calls.count(('R', 'SET')), 1)
        self.assertGreaterEqual(self.elapsed, monitor.PROFILE_SECONDS)
        self.assertGreater(monitor.PROFILE_SECONDS, 3 * 300)

    def test_malformed_replies_timeouts_and_driver_exceptions_are_private(self):
        self.private.add('sensitive packet')
        with patch.object(self.tx, 'reply', return_value='sensitive packet\n'):
            self.cli('inspect', expected=2)
        with patch.object(self.tx, 'reply', return_value=''):
            self.cli('inspect', expected=2)
        with patch.object(self.tx, 'write', side_effect=ValueError('sensitive packet')):
            self.cli('inspect', expected=1)
            self.cli('status', 'tracker', '--json', expected=1)
