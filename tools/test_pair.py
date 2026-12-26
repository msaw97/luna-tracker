"""No hardware, serial session, credentials or RF required. Use the actual protobuf types."""

import io
import json
from contextlib import ExitStack, contextmanager, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import Mock, patch

from meshtastic.node import Node
from meshtastic.protobuf import localonly_pb2, mesh_pb2
from pubsub import pub

import pair
from presets import PROFILES, Refuse, load, validate

ORIGINAL = '2.7.15.567b8ea'
BETA = '2.7.26.54e0d8d'
BETA_PAIRS = ((BETA, ORIGINAL), (ORIGINAL, BETA), (BETA, BETA))


def fake(num):
    n = Mock(spec=Node)
    n.nodeNum = num
    n.localConfig = localonly_pb2.LocalConfig()
    n.moduleConfig = localonly_pb2.LocalModuleConfig()
    for key in ('device', 'lora', 'position', 'bluetooth', 'power', 'security', 'mqtt', 'telemetry'):
        pair.section(n, key).SetInParent()
    n.channels = [pair.Channel(index=i) for i in range(8)]
    n.channels[0].role = pair.Channel.PRIMARY
    n.channels[0].settings.psk = b'\x01'
    n.localConfig.position.gps_mode = pair.Position.ENABLED
    n.localConfig.lora.tx_enabled = True
    n.localConfig.position.rx_gpio = 44
    radio = SimpleNamespace(localNode=n, myInfo=mesh_pb2.MyNodeInfo(my_node_num=num),
                            metadata=SimpleNamespace(firmware_version=pair.FIRMWARE, hw_model=mesh_pb2.SEEED_XIAO_S3),
                            nodesByNum={num: {'isFavorite': True}}, getMyUser=lambda: {'isLicensed': False})
    n.setFavorite.side_effect = lambda peer: radio.nodesByNum.update({peer: {'isFavorite': True}})
    return radio


def sample(source, payload):
    p = mesh_pb2.MeshPacket(to=0xffffffff, hop_limit=1, hop_start=1, rx_rssi=-75, rx_snr=5)
    setattr(p, 'from', source)
    p.decoded.payload = payload
    p.decoded.portnum = pair.portnums_pb2.TEXT_MESSAGE_APP
    return p


class PairConnectionTests(unittest.TestCase):
    def setUp(self):
        self.stack = self.enterContext(ExitStack())
        self.enterContext(patch('pair.time.sleep'))
        self.enterContext(patch('pair.report'))
        self.enterContext(patch('pair.os.stat', side_effect=lambda path: SimpleNamespace(st_rdev=path)))
        self.opens = [0, 0]
        self.closed = []
        self.failures = 1

        @contextmanager
        def connect(path, *, interface):
            self.opens[path] += 1
            if path == 1 and self.opens[path] <= self.failures:
                raise pair.SerialException('hidden packet')
            try:
                yield SimpleNamespace(stream=SimpleNamespace(is_open=True), isConnected=Mock(), path=path)
            finally:
                self.closed.append(path)

        self.enterContext(patch('pair.connect', connect))

    def test_open_retries_both_snapshots_and_releases_old_peer(self):
        radios = pair.open_pair(self.stack, [0, 1])
        self.assertEqual(self.opens, [2, 2])
        self.assertEqual(self.closed, [0])
        self.assertEqual([r.path for r in radios], [0, 1])
        self.stack.close()
        self.assertCountEqual(self.closed, [0, 0, 1])

    def test_repeated_loss_stops_before_confirmation(self):
        self.failures = 2
        with patch('pair.run') as run, self.assertRaisesRegex(Refuse, 'No settings sent'):
            pair.commission('inspect', [0, 1], None)
        run.assert_not_called()
        self.assertEqual(self.opens, [2, 2])
        self.assertEqual(self.closed, [0, 0])

    def test_never_retry_after_entering_phase(self):
        self.failures = 0
        with patch('pair.run', side_effect=pair.SerialException('lost')) as run, self.assertRaises(pair.SerialException):
            pair.commission('inspect', [0, 1], None)
        run.assert_called_once()
        self.assertEqual(self.opens, [1, 1])
        self.assertCountEqual(self.closed, [0, 1])


class PairSerialTests(unittest.TestCase):
    """Use the pinned Node and response dispatcher; replace only the USB transport."""

    def setUp(self):
        radio = self.radio = pair.PairSerial(devPath='unused', connectNow=False)
        radio.stream = SimpleNamespace(is_open=True)
        radio.myInfo = mesh_pb2.MyNodeInfo(my_node_num=101)
        radio.nodesByNum = {101: {}}
        radio.nodes = {}
        radio.isConnected.set()
        radio.reply_timeout = 0  # synchronous replies; any missed callback fails immediately
        node = radio.localNode
        node.nodeNum = 101
        node.channels = fake(101).localNode.channels
        self.sent = []
        self.out = self.enterContext(redirect_stdout(io.StringIO()))
        self.fault = None
        self.enterContext(patch.object(radio, '_sendToRadioImpl', side_effect=self.deliver))

    def deliver(self, frame):
        packet = frame.packet
        self.assertEqual(packet.to, 101)
        self.assertTrue(packet.decoded.want_response)
        admin = pair.admin_pb2.AdminMessage.FromString(packet.decoded.payload)
        action = admin.WhichOneof('payload_variant')
        self.sent.append(action)
        reply = mesh_pb2.MeshPacket(to=101)
        setattr(reply, 'from', 101)
        decoded = reply.decoded
        decoded.request_id = packet.id
        if action == 'get_config_request':
            answer = pair.admin_pb2.AdminMessage(session_passkey=b'testonly')
            answer.get_config_response.sessionkey.SetInParent()
            decoded.portnum = pair.portnums_pb2.ADMIN_APP
            decoded.payload = answer.SerializeToString()
        else:
            decoded.portnum = pair.portnums_pb2.ROUTING_APP
            decoded.payload = mesh_pb2.Routing(error_reason=mesh_pb2.Routing.NONE).SerializeToString()
        if self.fault and self.fault[0] == action:
            match self.fault[1]:
                case 'timeout': return
                case 'wrong-id': decoded.request_id ^= 1
                case 'foreign': setattr(reply, 'from', 202)
                case 'empty': decoded.payload = b''
                case 'nak': decoded.payload = mesh_pb2.Routing(error_reason=mesh_pb2.Routing.BAD_REQUEST).SerializeToString()
        self.radio._handlePacketFromRadio(reply)

    def stage(self):
        pair.write([(self.radio.localNode, pair.settings(load('walk'), False))], pair.make_channel(b'fixture!' * 4, False))

    def test_waits_for_each_local_reply_including_implicit_request(self):
        self.stage()
        self.assertEqual(self.sent, ['get_config_request', 'begin_edit_settings', 'set_channel', 'set_config',
                                     'set_config', 'set_module_config', 'set_module_config', 'set_config',
                                     'set_config', 'commit_edit_settings'])
        self.assertIn('USB OK: commit (1/1)', self.out.getvalue())
        self.assertNotIn('USB ACK', self.out.getvalue())
        self.assertNotIn('fixture!', self.out.getvalue())

    def test_missing_session_response_stops_before_begin(self):
        self.fault = ('get_config_request', 'timeout')
        with self.assertRaises(Refuse):
            self.stage()
        self.assertEqual(self.sent, ['get_config_request'])

    def test_bad_reply_stops_before_next_command(self):
        for problem in ('timeout', 'wrong-id', 'foreign', 'empty', 'nak'):
            with self.subTest(problem=problem):
                self.sent.clear()
                self.fault = ('set_channel', problem)
                with self.assertRaises(Refuse):
                    self.stage()
                self.assertEqual(self.sent[-1], 'set_channel')
                self.assertNotIn('commit_edit_settings', self.sent)

    def test_no_commit_success_message_after_timeout(self):
        self.fault = ('commit_edit_settings', 'timeout')
        with self.assertRaises(Refuse):
            self.stage()
        self.assertEqual(self.sent.count('commit_edit_settings'), 1)
        self.assertNotIn('USB OK: commit', self.out.getvalue())

    def test_admin_is_local_only_and_text_still_uses_normal_dispatch(self):
        with self.assertRaises(Refuse):
            self.radio.sendData(pair.admin_pb2.AdminMessage(begin_edit_settings=True), 202,
                                portNum=pair.portnums_pb2.ADMIN_APP, wantResponse=True)
        self.assertFalse(self.sent)
        with patch.object(self.radio, '_sendToRadioImpl') as send:
            self.radio.sendText('bench', channelIndex=0, hopLimit=1, wantAck=False)
        packet = send.call_args.args[0].packet
        self.assertEqual((packet.to, packet.decoded.portnum), (0xffffffff, pair.portnums_pb2.TEXT_MESSAGE_APP))
        self.assertFalse(self.radio.responseHandlers)

    def test_lost_connection_cannot_start_writing(self):
        self.radio.isConnected.clear()
        with self.assertRaises(Refuse):
            self.stage()
        self.assertFalse(self.sent)


class PairTests(unittest.TestCase):
    def setUp(self):
        self.out = self.enterContext(redirect_stdout(io.StringIO()))
        self.enterContext(patch('pair.time.sleep'))
        self.confirm = self.enterContext(patch('pair.confirm'))
        self.radios = [fake(101), fake(202)]
        self.a, self.b = [r.localNode for r in self.radios]
        for i, radio in enumerate(self.radios):
            def send(text, i=i, **kwargs):
                peer = self.radios[1 - i]
                packet = sample(self.radios[i].localNode.nodeNum, text.encode())
                pub.sendMessage('meshtastic.receive.text', packet={'raw': packet}, interface=peer)
            radio.sendText = send

    def phase(self, phase, profile='walk'):
        return pair.run(phase, self.radios, load(profile))

    def test_setup_snapshot_is_verified_allowlisted_and_read_only(self):
        self.assertIsNone(self.phase('inspect'))
        for phase in ('stage', 'arm', 'test'):
            self.assertIsNone(self.phase(phase))
        card = self.phase('verify')
        self.assertEqual(set(card), {'tracker', 'receiver', 'verifiedAt', 'region', 'slot', 'modem', 'powerDbm'})
        for key, role in [('tracker', 'TRACKER'), ('receiver', 'CLIENT_MUTE')]:
            self.assertEqual(card[key], {'firmware': pair.FIRMWARE, 'role': role})
        self.assertEqual((card['region'], card['slot'], card['modem'], card['powerDbm']),
                         ('EU_868', 1, 'LONG_FAST', 5))
        template = '<script type="application/json" id="hardware-card">null</script>'
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / 'lab.html'
            with patch.object(Path, 'read_text', return_value=template):
                pair.write_setup_html(dest, card)
                with self.assertRaises(Refuse):
                    pair.write_setup_html(dest, card)
            self.assertEqual(json.loads(dest.read_text().split('>', 1)[1].split('<')[0]), card)
        self.radios[1].metadata.firmware_version = 'unreviewed'
        with self.assertRaises(Refuse):
            self.phase('verify')

    def set_versions(self, versions):
        for radio, version in zip(self.radios, versions, strict=True):
            radio.metadata.firmware_version = version

    def test_beta_readback_reports_actual_firmware_per_role_without_writes_or_rf(self):
        for phase in ('stage', 'arm', 'test'):
            self.phase(phase)  # Commission the fake pair on the original firmware first.
        self.confirm.reset_mock()
        exchange = self.enterContext(patch('pair.exchange'))
        for node in (self.a, self.b):
            node.reset_mock()
        for versions in BETA_PAIRS:
            self.set_versions(versions)
            for phase in ('inspect', 'verify'):
                with self.subTest(phase=phase, versions=versions), redirect_stdout(io.StringIO()) as out:
                    card = self.phase(phase)
                    rows = [line.split()[:3] for line in out.getvalue().splitlines() if line.startswith(pair.ROLES)]
                    self.assertEqual(rows, [['tracker', 'TRACKER', versions[0]], ['receiver', 'CLIENT_MUTE', versions[1]]])
                    self.assertIn('Not approved for field use', out.getvalue())
                    if phase == 'verify':
                        self.assertEqual(tuple(card[role]['firmware'] for role in pair.ROLES), versions)
        self.confirm.assert_not_called()
        exchange.assert_not_called()
        self.assertFalse(self.a.method_calls or self.b.method_calls)

    def test_beta_refused_by_default_and_before_any_write_or_rf_phase(self):
        self.assertEqual(pair.FIRMWARE, ORIGINAL)
        self.radios[0].metadata.firmware_version = BETA
        with self.assertRaisesRegex(Refuse, 'Firmware'):
            pair.identity(self.radios[0])
        with self.assertRaisesRegex(Refuse, 'Firmware'):
            pair.check_board(self.radios[0], 'tracker')
        for versions in BETA_PAIRS:
            self.set_versions(versions)
            with self.subTest(versions=versions), self.assertRaisesRegex(Refuse, 'Firmware'):
                pair.preflight(self.radios)
            for phase in ('stage', 'arm', 'test'):
                with self.subTest(phase=phase, versions=versions), self.assertRaisesRegex(Refuse, 'Firmware'):
                    self.phase(phase)
        self.confirm.assert_not_called()
        self.assertFalse(self.a.method_calls or self.b.method_calls)

    def test_beta_reads_still_require_exact_build_and_valid_configuration(self):
        for phase in ('stage', 'arm', 'test'):
            self.phase(phase)
        self.set_versions((BETA, '2.7.26.54e0d8d-extra'))
        for phase in ('inspect', 'verify'):
            with self.assertRaisesRegex(Refuse, 'Firmware'):
                self.phase(phase)
        self.set_versions((ORIGINAL, BETA))
        self.b.localConfig.security.is_managed = True
        for phase in ('inspect', 'verify'):
            with self.assertRaisesRegex(Refuse, 'admin'):
                self.phase(phase)
        self.b.localConfig.security.is_managed = False
        self.b.moduleConfig.mqtt.enabled = True
        with self.assertRaisesRegex(Refuse, 'mqtt.enabled'):
            self.phase('verify')
        self.b.moduleConfig.mqtt.enabled = False
        self.radios[1].nodesByNum.clear()
        with self.assertRaisesRegex(Refuse, 'favorite missing'):
            self.phase('verify')

    def test_roundtrip_every_profile(self):
        for name in PROFILES:
            self.phase('stage', name)
            self.assertEqual(self.a.localConfig.device.role, pair.Device.TRACKER)
            self.assertEqual(self.b.localConfig.device.role, pair.Device.CLIENT_MUTE)
            self.assertEqual(self.a.localConfig.position.rx_gpio, 44)
            for node in [self.a, self.b]:
                self.assertFalse(node.localConfig.lora.tx_enabled)
                self.assertFalse(node.localConfig.lora.override_duty_cycle)
                self.assertFalse(pair.primary(node).module_settings.position_precision)
            self.phase('arm', name)
            self.phase('test', name)
            self.phase('verify', name)
            self.assertEqual(pair.primary(self.a).module_settings.position_precision, 32)
            self.assertEqual(self.b.localConfig.position.gps_mode, pair.Position.DISABLED)
            if not PROFILES[name]['smart']:
                self.assertEqual(self.a.localConfig.position.broadcast_smart_minimum_interval_secs,
                                 PROFILES[name]['broadcast_s'])
        self.b.setFavorite.assert_called_once_with(101)

    def test_stage_overlaps_ports_but_stops_both_on_failed_step(self):
        from threading import Barrier
        both = Barrier(2, timeout=3)
        self.a.beginSettingsTransaction.side_effect = both.wait
        self.b.beginSettingsTransaction.side_effect = both.wait
        self.b.writeConfig.side_effect = Refuse('no reply')
        with self.assertRaises(Refuse):
            self.phase('stage')
        for board in (self.a, self.b):
            board.writeConfig.assert_called_once_with('device')
            board.commitSettingsTransaction.assert_not_called()

    def test_stage_recovery_without_key_regeneration_or_disclosure(self):
        self.b.commitSettingsTransaction.side_effect = OSError('injected')
        with patch('pair.secrets.token_bytes', return_value=b'fixture!' * 4):
            with self.assertRaises(OSError):
                self.phase('stage')
        self.a.commitSettingsTransaction.assert_called_once_with()
        self.radios[1] = fake(202)
        self.phase('stage')
        self.assertEqual(pair.primary(self.radios[1].localNode).psk, b'fixture!' * 4)
        self.assertNotIn('fixture!', self.out.getvalue())

    def test_inspect_and_operator_cancel_do_not_write(self):
        self.phase('inspect')
        self.confirm.side_effect = Refuse('cancel')
        with self.assertRaises(Refuse):
            self.phase('stage')
        self.a.beginSettingsTransaction.assert_not_called()
        self.b.beginSettingsTransaction.assert_not_called()

    def test_foreign_settings_and_alias_refused_before_any_write(self):
        for bad in [fake(101), fake(202), fake(303), fake(404), fake(505), fake(606)]:
            match bad.localNode.nodeNum:
                case 202: bad.localNode.channels[1].role = pair.Channel.SECONDARY
                case 303: bad.metadata.firmware_version = 'other'
                case 404: bad.localNode.localConfig.position.fixed_position = True
                case 505: bad.localNode.channels[0].settings.name = 'private'
                case 606: bad.nodesByNum[999] = {'isFavorite': True}
            self.radios[1] = bad
            with self.assertRaises(Refuse):
                self.phase('stage')
            self.a.beginSettingsTransaction.assert_not_called()

    def test_arm_requires_private_matching_readback(self):
        with self.assertRaises(Refuse):
            self.phase('arm')
        self.phase('stage')
        for section, field, value in [(pair.primary(self.b), 'psk', b'otherkey'*4),
                                      (self.b.localConfig.lora, 'override_duty_cycle', True),
                                      (self.b.moduleConfig.mqtt, 'enabled', True),
                                      (self.a.localConfig.position, 'gps_mode', pair.Position.ENABLED),
                                      (pair.primary(self.b).module_settings, 'position_precision', 32)]:
            old = getattr(section, field)
            setattr(section, field, value)
            with self.assertRaises(Refuse):
                self.phase('arm')
            setattr(section, field, old)
        self.assertEqual(self.a.commitSettingsTransaction.call_count, 1)
        self.assertEqual(self.a.localConfig.lora.region, pair.LoRa.UNSET)
        self.radios.reverse()
        with self.assertRaises(Refuse):
            self.phase('arm')

    def test_failed_radio_test_does_not_activate_position(self):
        self.phase('stage')
        self.phase('arm')
        with patch('pair.exchange', side_effect=Refuse('no RX')):
            with self.assertRaises(Refuse):
                self.phase('test')
        self.assertEqual(pair.primary(self.a).module_settings.position_precision, 0)
        self.b.setFavorite.assert_not_called()
        with self.assertRaises(Refuse):
            self.phase('verify')

    def test_peer_receipt_filter(self):
        for field, value in [('from', 202), ('to', 202), ('channel', 1), ('via_mqtt', True),
                              ('rx_rssi', 0), ('hop_limit', 0)]:
            p = sample(101, b'new')
            setattr(p, field, value)
            self.assertFalse(pair.reception(p, 101, b'new'))
        self.assertFalse(pair.reception(sample(101, b'old'), 101, b'new'))

    def test_profile_whitelist_and_bounds(self):
        for changes in [dict(smart=1), dict(gps_s=True), dict(override_duty_cycle=True),
                        dict(modem='OTHER'), dict(power_dbm=0), dict(gps_s=90), dict(smart=True, smart_s=10)]:
            with self.assertRaises(Refuse):
                validate(PROFILES['walk'] | changes)
        with tempfile.NamedTemporaryFile() as f:
            f.write(json.dumps(PROFILES['eco']).encode())
            f.flush()
            self.assertEqual(load(f.name), PROFILES['eco'])
