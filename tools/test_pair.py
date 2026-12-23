"""No hardware, serial session, credentials or RF required. Use the actual protobuf types."""

import io
import json
from contextlib import redirect_stdout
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

    def test_stage_recovery_without_key_regeneration_or_disclosure(self):
        self.b.writeConfig.side_effect = OSError('injected')
        with patch('pair.secrets.token_bytes', return_value=b'fixture!' * 4):
            with self.assertRaises(OSError):
                self.phase('stage')
        self.b.commitSettingsTransaction.assert_not_called()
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
