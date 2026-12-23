"""Offline acceptance checks for the exact CLI shipped in the Nix app."""

import io
import json
import unittest
from contextlib import contextmanager, redirect_stderr, redirect_stdout
from unittest.mock import patch

import monitor
import pair
import probe
import station
from meshtastic.protobuf import mesh_pb2, portnums_pb2
from presets import Refuse, load
from test_pair import fake


def run_cli(*args):
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err), patch('station.logging.disable'):
        code = station.main(list(args))
    return code, out.getvalue(), err.getvalue()


def position(seq, stamp, lat=520000000, source=mesh_pb2.Position.LOC_INTERNAL):
    raw = mesh_pb2.MeshPacket(id=seq, to=0xffffffff, rx_rssi=-75, rx_snr=5, hop_start=1, hop_limit=1)
    setattr(raw, 'from', 101)
    raw.decoded.portnum = portnums_pb2.POSITION_APP
    raw.decoded.payload = mesh_pb2.Position(latitude_i=lat, longitude_i=191234567, timestamp=stamp,
                                           time=1234, location_source=source, precision_bits=32).SerializeToString()
    return raw


class StationTests(unittest.TestCase):
    def test_offline_commands_and_duplicate_port_never_open_serial(self):
        with patch('probe.SerialInterface') as serial, patch('station.port_state', return_value=('ready', 10)):
            self.assertEqual(run_cli('profiles')[0], 0)
            self.assertEqual(json.loads(run_cli('preview', '--json')[1]), load('walk'))
            self.assertEqual(run_cli('ports')[0], 2)
            self.assertEqual(run_cli('inspect')[0], 2)
            self.assertEqual(run_cli('watch', 'tracker', '--seconds', '0')[0], 2)
            self.assertEqual(run_cli('watch', 'receiver', '--profile', '/missing/file')[0], 2)
            serial.assert_not_called()

    def test_write_refused_without_operator(self):
        with patch('station.sys.stdin.isatty', return_value=False), patch('pair.commission') as op:
            for name in ('stage', 'arm', 'test'):
                self.assertEqual(run_cli(name)[0], 2)
            op.assert_not_called()

    def test_one_missing_board_and_snapshot_redaction(self):
        radio = fake(101)
        radio.getMyNodeInfo = lambda: {'position': {'latitudeI': 521234567, 'longitudeI': 191234567,
                                                     'locationSource': 'LOC_INTERNAL', 'time': 100}}

        @contextmanager
        def connect(_):
            print('not for terminal')
            yield radio

        with patch('station.port_state', side_effect=[('ready', 1), ('missing', None)]), patch('probe.connect', connect):
            code, out, err = run_cli('status', '--json')
        self.assertEqual(code, 1)
        data = json.loads(out)
        self.assertEqual(data['receiver']['state'], 'missing')
        self.assertEqual(data['tracker']['position']['age_source'], 'time')
        self.assertEqual(data['tracker']['primary'], 'factory')
        for secret in ('not for terminal', '521234567', '191234567'):
            self.assertNotIn(secret, out + err)
        radio.localNode.beginSettingsTransaction.assert_not_called()

    def test_errors_never_dump_device_data(self):
        with patch('station.port_state', return_value=('ready', 1)), patch('probe.connect', side_effect=ValueError('hidden packet')):
            code, out, err = run_cli('status', 'tracker')
        self.assertEqual(code, 1)
        self.assertNotIn('hidden packet', out + err)

    def test_inspect_validates_but_never_generates_a_key(self):
        radios = [fake(101), fake(202)]
        with patch('pair.report'), patch('pair.secrets.token_bytes') as random_key:
            pair.run('inspect', radios, None)
            pair.primary(radios[0].localNode).name = 'unexpected'
            with self.assertRaises(Refuse):
                pair.run('inspect', radios, None)
            random_key.assert_not_called()

    def test_arm_requires_explicit_tx_off_on_staged_boards(self):
        radios = [fake(101), fake(202)]
        with patch('pair.report'), patch('pair.time.sleep'), patch('pair.confirm') as confirm:
            pair.run('stage', radios, load('walk'))
            radios[0].localNode.localConfig.lora.tx_enabled = True
            with self.assertRaises(Refuse):
                pair.run('arm', radios, load('walk'))
            self.assertEqual(confirm.call_count, 1)

    def test_receiver_monitor_checks_profile_primary_and_favorites(self):
        tx, rx = fake(101), fake(202)
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('walk'))
        with patch('pair.report'), patch('pair.time.sleep'), patch('pair.confirm'), patch('pair.exchange'):
            for phase in ('stage', 'arm', 'test'):
                pair.run(phase, [tx, rx], load('walk'))
        self.assertEqual(monitor.receiver_peer(rx, load('walk')), 101)
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('eco'))
        rx.nodesByNum[303] = {'isFavorite': True}
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('walk'))
        del rx.nodesByNum[303]
        pair.primary(rx.localNode).uplink_enabled = True
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('walk'))

    def test_local_log_allowlist_and_timestamp_instead_of_node_time(self):
        line = 'Publish pos@65:2, hasVal=1, Sats=9, GPSlock=1'
        self.assertEqual(monitor.publication('DEBUG [GPS] ' + line + '\x1b[0m'), (101, 9))
        self.assertIsNone(monitor.publication('chat: ' + line))
        self.assertIsNone(monitor.publication('GPS: ' + line + ' extra'))
        self.assertEqual(monitor.publication(line.replace('GPSlock=1', 'GPSlock=0')), (0, 9))
        self.assertEqual(monitor.publication(line.replace('hasVal=1', 'hasVal=0')), (0, 9))
        run = monitor.Run(None, 100)
        for stamp in (0, 90, 101, 101, 100, 220, 990):
            run.gps((stamp, 8), 224)
        self.assertEqual(run.summary(125, 225)['new_fixes'], 2)
        self.assertEqual(run.summary(125, 225)['last_fix_age_s'], 5)

    def test_receiver_separates_contact_measurement_and_displacement(self):
        run = monitor.Run(101, 100)
        first = position(1, 101)
        event = run.received(first, 2, 102)
        self.assertEqual(event['from_start_m'], 0)
        self.assertIsNone(run.received(first, 5, 105))
        run.received(position(2, 101), 62, 162)
        run.received(position(3, 0), 122, 222)
        run.received(position(4, 250, source=mesh_pb2.Position.LOC_MANUAL), 151, 251)
        last = run.received(position(5, 280, lat=520004500), 182, 282)
        self.assertEqual(last['from_start_m'], 50)
        self.assertEqual(last['fix_interval_s'], 179)
        ping = position(6, 290)
        ping.decoded.portnum = portnums_pb2.TELEMETRY_APP
        run.received(ping, 195, 295)
        result = run.summary(200, 300)
        self.assertEqual((result['radio_packets'], result['positions'], result['new_fixes']), (6, 5, 2))
        self.assertEqual((result['radio_silence_s'], result['last_fix_age_s']), (5, 20))
        self.assertEqual(result['longest_position_gap_s'], 60)
        self.assertEqual(result['longest_fix_interval_s'], 179)
        self.assertEqual((result['median_arrival_age_s'], result['p95_arrival_age_s']), (1.5, 2))
        self.assertNotIn('191234567', str((event, last, result)))
        self.assertNotIn('520004500', str((event, last, result)))

    def test_foreign_backlogged_or_missing_rf_metadata_ignored(self):
        run = monitor.Run(101, 100)
        for field, value in [('from', 202), ('channel', 1), ('via_mqtt', True), ('rx_rssi', 0), ('id', 0), ('rx_time', 90)]:
            raw = position(1, 100)
            setattr(raw, field, value)
            self.assertIsNone(run.received(raw, 1, 101))
        run.received(position(2, 105, lat=910000000), 6, 106)
        self.assertEqual(run.summary(7, 107)['new_fixes'], 0)
        self.assertEqual(run.summary(7, 107)['radio_packets'], 1)

    def test_lost_usb_never_yields_a_successful_summary(self):
        radio = fake(101)
        radio.stream = None
        with self.assertRaises(Refuse):
            monitor.watch(radio, 'tracker', load('walk'), 5, lambda *args: None)

    def test_probe_timestamp_precedence(self):
        result = probe.describe_position({'latitudeI': 10, 'longitudeI': 20, 'time': 155, 'timestamp': 100}, False, 160)
        self.assertEqual((result['age_source'], result['reported_age_s']), ('timestamp', 60))
