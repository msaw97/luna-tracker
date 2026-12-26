"""Setup Station: commission two stock XIAO nodes. See docs/pairing.md before connecting hardware."""

import argparse
import json
import logging
import os
import secrets
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, redirect_stdout, redirect_stderr
from datetime import datetime, timezone
from pathlib import Path
from threading import Event

from meshtastic.protobuf import admin_pb2, channel_pb2, config_pb2, mesh_pb2, portnums_pb2
from meshtastic.serial_interface import SerialInterface
from pubsub import pub
from serial import SerialException

from presets import Refuse, load, require
from probe import connect

LoRa = config_pb2.Config.LoRaConfig
Position = config_pb2.Config.PositionConfig
Device = config_pb2.Config.DeviceConfig
Channel = channel_pb2.Channel
FIRMWARE = '2.7.15.567b8ea'
READ_ONLY_BETA = '2.7.26.54e0d8d'
ROLES = ('tracker', 'receiver')
PHASES = ('preview', 'inspect', 'stage', 'arm', 'test', 'verify')
READ_ONLY_PHASES = ('inspect', 'verify')


def identity(radio, *, allow_beta=False):
    require(radio.metadata and radio.myInfo, 'Missing local identity.')
    require(mesh_pb2.HardwareModel.Name(radio.metadata.hw_model) == 'SEEED_XIAO_S3',
            'Unexpected board; no other targets supported.')
    version = radio.metadata.firmware_version
    if version == READ_ONLY_BETA:
        require(allow_beta, f'Firmware {FIRMWARE} required. Beta is limited to inspect and verify.')
    else:
        require(version == FIRMWARE, 'Firmware not reviewed for this tool.')
    num = radio.myInfo.my_node_num
    require(0 < num < 0xffffffff and radio.localNode.nodeNum == num, 'Invalid local node number.')
    user = radio.getMyUser()
    require(user and not user.get('isLicensed'), 'Missing user or licensed-mode node.')
    return num


def primary(node):
    require(len(node.channels or []) == 8 and node.channels[0].role == Channel.PRIMARY
            and all(c.index == i and (not i or c.role == Channel.DISABLED)
                    for i, c in enumerate(node.channels)), 'Need one primary and seven disabled channels.')
    return node.channels[0].settings


def check_board(radio, role, *, allow_beta=False):
    require(role in ROLES, 'Unknown USB role.')
    num = identity(radio, allow_beta=allow_beta)
    node = radio.localNode
    cfg = node.localConfig
    require(all(cfg.HasField(k) for k in ('device', 'lora', 'position', 'power', 'bluetooth', 'security'))
            and all(node.moduleConfig.HasField(k) for k in ('mqtt', 'telemetry')),
            'Incomplete local snapshot; stop.')
    expected = Device.TRACKER if role == 'tracker' else Device.CLIENT_MUTE
    require(cfg.device.role in (Device.CLIENT, expected) and not cfg.position.fixed_position
            and not cfg.power.is_power_saving, 'Check port roles, fixed position and power saving.')
    require(cfg.lora.region in (LoRa.UNSET, LoRa.EU_868), 'Not an EU_868 or fresh board.')
    require(not cfg.security.is_managed and not cfg.security.admin_channel_enabled
            and not any(cfg.security.admin_key) and not cfg.lora.ignore_incoming,
            'Review existing admin or filtering policy first.')
    primary(node)
    return num


def external_favorites(receiver):
    return {n for n, data in list(receiver.nodesByNum.items())
            if n != receiver.myInfo.my_node_num and data.get('isFavorite')}


def preflight(radios):
    return _check_pair(radios, allow_beta=False)


def _check_pair(radios, *, allow_beta):
    ids = tuple(check_board(r, role, allow_beta=allow_beta) for r, role in zip(radios, ROLES, strict=True))
    require(len(set(ids)) == 2, 'Expected two distinct nodes.')
    favorites = external_favorites(radios[1])
    require(not favorites - {ids[0]}, 'Receiver already has other favorites; review manually.')
    return ids, ids[0] in favorites


def factory_primary(node):
    s = primary(node)
    return node.localConfig.lora.region == LoRa.UNSET and s.name in ('', 'LongFast') and s.psk == b'\x01'


def private_primary(node):
    s = primary(node)
    require(s.name == 'LUNA' and len(s.psk) == 32 and len(set(s.psk)) > 1,
            'Expected factory UNSET or a previously staged Luna primary.')
    require(not s.uplink_enabled and not s.downlink_enabled, 'Unexpected channel forwarding.')
    return s


def existing_key(nodes, staging):
    # An interrupted stage may leave one new primary and one factory primary.
    existing = []
    for node in nodes:
        if staging and factory_primary(node):
            continue
        existing.append(private_primary(node).psk)
    require(len(set(existing)) <= 1, 'Different private pairs. Refusing to replace either.')
    require(len(existing) != 1 or all(n.localConfig.lora.region == LoRa.UNSET for n in nodes),
            'Do not merge a fresh device with an active pair.')
    return existing[0] if existing else None


def settings(p, tracking, tracker=True):
    # Set role before telemetry and position: role changes can reset their defaults.
    return {
        'device': dict(role=Device.TRACKER if tracker else Device.CLIENT_MUTE, rebroadcast_mode=Device.NONE),
        'bluetooth': dict(enabled=False),
        'mqtt': dict(enabled=False, map_reporting_enabled=False, proxy_to_client_enabled=False),
        'telemetry': dict(device_telemetry_enabled=True, device_update_interval=p['telemetry_s']),
        'position': dict(gps_mode=Position.ENABLED if tracking else Position.DISABLED,
                         gps_enabled=False, fixed_position=False, gps_update_interval=p['gps_s'],
                         position_broadcast_secs=p['broadcast_s'],
                         position_broadcast_smart_enabled=tracking and p['smart'],
                         broadcast_smart_minimum_distance=p['smart_m'],
                         broadcast_smart_minimum_interval_secs=p['smart_s'] if tracking and p['smart'] else p['broadcast_s'],
                         position_flags=Position.TIMESTAMP | Position.DOP | Position.SATINVIEW),
        'lora': dict(use_preset=True, modem_preset=LoRa.ModemPreset.Value(p['modem']),
                     channel_num=1, hop_limit=1, tx_power=p['power_dbm'], ignore_mqtt=True,
                     override_duty_cycle=False, config_ok_to_mqtt=False,
                     frequency_offset=0.0, override_frequency=0.0),
    }


def section(node, name):
    parent = node.moduleConfig if name in ('mqtt', 'telemetry') else node.localConfig
    return getattr(parent, name)


def check_settings(node, p, tracking, armed, tracker):
    for name, changes in settings(p, tracking, tracker).items():
        for field, value in changes.items():
            require(getattr(section(node, name), field) == value, f'Readback mismatch: {name}.{field}')
    s = primary(node)
    require(s.HasField('module_settings') and s.module_settings.position_precision == (32 if tracking else 0),
            'Position precision mismatch.')
    lora = node.localConfig.lora
    if armed:
        require(lora.region == LoRa.EU_868 and lora.tx_enabled, 'Not armed for EU_868.')
    else:
        require(not lora.tx_enabled, 'TX still enabled after staging. Stop before selecting the region.')


class PairSerial(SerialInterface):
    """Pace local Node calls at the USB boundary, including implicit session setup."""

    # SerialConsole.cpp at 567b8ea can poll USB at 20 s intervals on XIAO.
    # Node.writeConfig and writeChannel return before their replies and discard the packet ID.
    reply_timeout = 45

    def sendData(self, data, destinationId, portNum=portnums_pb2.PRIVATE_APP, **options):
        if portNum != portnums_pb2.ADMIN_APP:
            return super().sendData(data, destinationId, portNum=portNum, **options)
        stream, info = self.stream, self.myInfo
        require(self.isConnected.is_set() and info and stream and stream.is_open
                and destinationId == info.my_node_num == self.localNode.nodeNum
                and isinstance(data, admin_pb2.AdminMessage) and options.get('wantResponse')
                and options.get('onResponse') is None, 'Expected a connected local USB admin request.')
        operation = data.WhichOneof('payload_variant')
        reading = operation == 'get_config_request'
        done = Event()
        reply = None

        def received(packet):
            nonlocal reply
            reply = packet.get('raw')
            done.set()

        # 2.7.11 registers the callback by request ID before writing, even for fast replies.
        options.update(onResponse=received, onResponseAckPermitted=not reading)
        sent = super().sendData(data, destinationId, portNum=portNum, **options)
        require(done.wait(self.reply_timeout), f'No USB reply to {operation}. Wait for saves, restart both and inspect.')
        require(reply is not None and getattr(reply, 'from') == reply.to == destinationId
                and not reply.via_mqtt and reply.decoded.request_id == sent.id != 0,
                'Unexpected USB reply. Wait for saves, restart both and inspect.')
        decoded = reply.decoded
        if decoded.portnum == portnums_pb2.ROUTING_APP:
            routing = mesh_pb2.Routing.FromString(decoded.payload)
            require(not reading and routing.HasField('error_reason') and routing.error_reason == mesh_pb2.Routing.NONE,
                    f'USB request rejected: {operation}. Wait for saves, restart both and inspect.')
        else:
            require(reading and decoded.portnum == portnums_pb2.ADMIN_APP, 'Expected a local USB acknowledgement.')
            response = admin_pb2.AdminMessage.FromString(decoded.payload)
            field = admin_pb2.AdminMessage.ConfigType.Name(data.get_config_request).removesuffix('_CONFIG').lower()
            require(response.get_config_response.HasField(field), 'Unexpected USB config response.')
        return sent


def write(targets, channel=None):
    # Independent serial ports, one request in flight per board. Never advance either
    # transaction until every target has replied. The final commits are not atomic.
    nodes = [node for node, _ in targets]
    names = tuple(targets[0][1])
    require(all(tuple(fields) == names for _, fields in targets), 'Inconsistent USB write plan.')
    report('  Waiting for USB replies; each step may take ~20 s. Keep both boards connected.')
    with ThreadPoolExecutor(max_workers=len(nodes)) as pool:
        def step(label, action):
            for result in pool.map(action, nodes):
                pass  # consume all results and propagate exceptions before the next step
            report(f'  USB OK: {label} ({len(nodes)}/{len(nodes)})')

        step('session', lambda n: n.ensureSessionKey())
        step('begin', lambda n: n.beginSettingsTransaction())
        if channel is not None:
            for node in nodes:
                node.channels[0].CopyFrom(channel)
            step('channel', lambda n: n.writeChannel(0))
        for name in names:
            for node, fields in targets:
                config = section(node, name)
                for k, v in fields[name].items():
                    setattr(config, k, v)
            step(name, lambda n, key=name: n.writeConfig(key))
        step('commit', lambda n: n.commitSettingsTransaction())


def make_channel(key, tracking):
    c = Channel(index=0, role=Channel.PRIMARY)
    c.settings.name = 'LUNA'
    c.settings.psk = key
    c.settings.module_settings.position_precision = 32 if tracking else 0
    return c


# The upstream library sometimes uses print() rather than the logging module for raw packets.
# While a device is open, route only our explicit, sanitized messages to the terminal.
console = None


def report(*args):
    print(*args, file=console, flush=True)


def confirm(word, description):
    require(sys.stdin.isatty(), 'Interactive operator required.')
    report(description, f'Type {word} to proceed:')
    require(input().strip() == word, 'Cancelled.')


def reception(packet, source, payload):
    # A queue ACK, forwarded copy, direct message or replay is not a direct bench reception.
    return (packet is not None and getattr(packet, 'from') == source and packet.to == 0xffffffff
            and packet.channel == 0 and not packet.via_mqtt and packet.rx_rssi < 0
            and packet.hop_start == packet.hop_limit == 1
            and packet.decoded.portnum == portnums_pb2.TEXT_MESSAGE_APP
            and packet.decoded.payload == payload)


def exchange(sender, peer, seq):
    text = f'Luna bench {seq} {secrets.token_hex(8)}'
    done = Event()
    link = []

    def on_receive(packet, interface):
        raw = packet.get('raw')
        if interface is peer and reception(raw, sender.localNode.nodeNum, text.encode()):
            link.append((raw.rx_rssi, raw.rx_snr))
            done.set()

    pub.subscribe(on_receive, 'meshtastic.receive')
    try:
        sender.sendText(text, channelIndex=0, hopLimit=1, wantAck=False)
        require(done.wait(25), 'No direct peer receipt. Stop: inspect RF, antenna and packet metadata.')
        report(f'  {seq}/6: peer RX {link[0][0]} dBm, SNR {link[0][1]:.1f} dB')
    finally:
        pub.unsubscribe(on_receive, 'meshtastic.receive')


def pending_arm(nodes, profile):
    """Validate the entire pair before offering any RF write."""
    pending = []
    for i, node in enumerate(nodes):
        lora = node.localConfig.lora
        armed = lora.region == LoRa.EU_868 and lora.tx_enabled
        check_settings(node, profile, False, armed, i == 0)
        if not armed:
            pending.append(node)
    return pending


def run(phase, radios, profile):
    if phase in READ_ONLY_PHASES:
        ids, favorite = _check_pair(radios, allow_beta=True)
    else:
        ids, favorite = preflight(radios)
    nodes = [r.localNode for r in radios]
    versions = [r.metadata.firmware_version for r in radios]
    for role, node, version in zip(ROLES, nodes, versions):
        lora, pos = node.localConfig.lora, node.localConfig.position
        actual = Device.Role.Name(node.localConfig.device.role)
        report(f'{role:8}  {actual:11}  {version}  {LoRa.RegionCode.Name(lora.region)}  '
               f'{LoRa.ModemPreset.Name(lora.modem_preset)}  GPS {Position.GpsMode.Name(pos.gps_mode)}  '
               f'GPS/report {pos.gps_update_interval}/{pos.position_broadcast_secs} s')
    if READ_ONLY_BETA in versions:
        report('Beta firmware: inspect and verify only. Not approved for field use.')
    key = existing_key(nodes, phase in ('stage', 'inspect'))
    if phase == 'inspect':
        fresh = sum(factory_primary(node) for node in nodes)
        report(('Matching private primary.', 'Incomplete stage: one factory board.', 'Two factory primaries.')[fresh],
               'Read-only inspection; no profile or RF verification.')
        return
    if phase == 'stage':
        confirm('STAGE', 'Confirm physical tracker / receiver ports, antennas and backups. '
                'Write private USB-only setup, disable Bluetooth, MQTT, GPS and TX. No new region.')
        if key is None:
            key = secrets.token_bytes(32)
        report('Staging tracker + receiver ...')
        targets = []
        for role, node in zip(ROLES, nodes):
            fields = settings(profile, False, role == 'tracker')
            fields['lora']['tx_enabled'] = False
            targets.append((node, fields))
        write(targets, make_channel(key, False))
    elif phase == 'arm':
        pending = pending_arm(nodes, profile)
        require(pending, 'Already armed. Run test after reboot.')
        confirm('EU868', 'Confirm operation in Poland, antenna fit, separation and legal power. '
                'Enable RF on the private pair, still without GPS.')
        write([(node, {'lora': dict(region=LoRa.EU_868, tx_enabled=True)}) for node in pending])
    elif phase == 'test':
        for i, node in enumerate(nodes):
            check_settings(node, profile, False, True, i == 0)
        confirm('TEST', 'Send 3 non-location messages each way on the private channel in Poland.')
        for i in range(6):
            if i:
                time.sleep(15)
            exchange(radios[i % 2], radios[1 - i % 2], i + 1)
        report('Bench RF: 3/3 in both directions. Not a range or GPS test.')
        confirm('TRACK', 'Register tracker on receiver and enable precise private position reports on tracker.')
        if not favorite:
            nodes[1].setFavorite(ids[0])
            report('  USB OK: favorite')
        write([(nodes[0], {'position': settings(profile, True)['position']})], make_channel(key, True))
    elif phase == 'verify':
        for i, node in enumerate(nodes):
            check_settings(node, profile, i == 0, True, i == 0)
        require(favorite, 'Receiver favorite missing. Inspect node database after fresh radio traffic.')
        report('Private configuration and receiver favorite verified. Field GPS and range remain unverified.')
        # Only allowlisted fields from the two verified local USB snapshots, never a raw export.
        lora = nodes[0].localConfig.lora
        return {
            'verifiedAt': datetime.now(timezone.utc).isoformat(timespec='seconds'),
            'region': LoRa.RegionCode.Name(lora.region), 'slot': lora.channel_num,
            'modem': LoRa.ModemPreset.Name(lora.modem_preset), 'powerDbm': lora.tx_power,
            **{role: {'firmware': version, 'role': Device.Role.Name(node.localConfig.device.role)}
               for role, node, version in zip(ROLES, nodes, versions)},
        }
    else:
        raise Refuse('Invalid phase.')
    report('USB commands OK. Saved settings NOT verified. Let saves finish; restart both, then inspect.')


def write_setup_html(destination, card):
    template = (Path(__file__).resolve().parents[1] / 'docs' / 'luna-lab.html').read_text(encoding='utf-8')
    marker = '<script type="application/json" id="hardware-card">null</script>'
    require(template.count(marker) == 1, 'Expected one blank hardware card in the simulator.')
    payload = json.dumps(card, sort_keys=True).replace('<', r'\u003c')
    try:
        with destination.open('x', encoding='utf-8') as output:
            output.write(template.replace(marker, marker.replace('null', payload)))
    except FileExistsError:
        raise Refuse('Setup HTML already exists. Choose a new filename.') from None
    report('Offline HTML created. Hardware card only; tracking remains a simulation.')


def open_pair(stack, paths):
    """Retry only the initial USB snapshots, never an operator action or a write."""
    require(len(paths) == 2, 'Two USB ports required.')
    devices = tuple(os.stat(path).st_rdev for path in paths)
    require(len(set(devices)) == 2, 'Two distinct serial ports required.')
    for attempt in range(2):
        try:
            with ExitStack() as opened:
                # Each worker owns a separate stack so either port can fail first.
                slots = [opened.enter_context(ExitStack()) for _ in paths]
                with ThreadPoolExecutor(max_workers=2) as pool:
                    jobs = [pool.submit(slot.enter_context, connect(path, interface=PairSerial))
                            for slot, path in zip(slots, paths)]
                    radios = [job.result() for job in jobs]
                for radio in radios:
                    stream = radio.stream
                    if not radio.isConnected.is_set() or stream is None or not stream.is_open:
                        raise SerialException('USB disconnected during startup.')
                require(tuple(os.stat(path).st_rdev for path in paths) == devices,
                        'USB mapping changed. Check both physical sockets and run luna ports.')
                stack.enter_context(opened.pop_all())
                return radios
        except (SerialException, SerialInterface.MeshInterfaceError):
            if attempt:
                raise Refuse('USB read failed twice before confirmation. No settings sent. '
                             'Check both cables, close other clients and run luna inspect.') from None
            report('USB read interrupted. Reopening both ports once; no settings sent.')
            time.sleep(3)


def commission(phase, paths, profile, setup_html=None):
    require(phase in PHASES and phase != 'preview', 'Unknown USB phase.')
    require(sys.stdin.isatty() or phase in READ_ONLY_PHASES, 'Writes require an interactive terminal.')
    if setup_html is not None:
        require(phase == 'verify' and setup_html.suffix.lower() == '.html', 'Use verify and a new .html file.')
    global console
    previous, console = console, sys.stdout
    try:
        with open(os.devnull, 'w') as discard, redirect_stdout(discard), redirect_stderr(discard), ExitStack() as stack:
            radios = open_pair(stack, paths)
            card = run(phase, radios, profile)
        if setup_html is not None:
            write_setup_html(setup_html, card)
    finally:
        console = previous


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('phase', nargs='?', choices=PHASES, default='preview')
    parser.add_argument('--profile', default='walk', help='walk, trail, eco or a local profile JSON file')
    parser.add_argument('--tracker', default='/dev/luna-tracker')
    parser.add_argument('--receiver', default='/dev/luna-receiver')
    parser.add_argument('--setup-html', type=Path, metavar='FILE',
                        help='verify only: create a new offline simulator with a hardware and firmware snapshot')
    args = parser.parse_args()
    if args.setup_html is not None and (args.phase != 'verify' or args.setup_html.suffix.lower() != '.html'):
        parser.error('--setup-html requires verify and a new .html file')
    logging.disable(logging.CRITICAL)
    try:
        profile = load(args.profile)
        print('Requested profile (not device readback):', json.dumps(profile, sort_keys=True))
        if args.phase == 'preview':
            print('Offline preview only. EU_868 slot 1; stage -> arm -> test -> verify. Read docs/pairing.md.')
            return
        commission(args.phase, (args.tracker, args.receiver), profile, args.setup_html)
    except Refuse as exc:
        parser.exit(2, f'Stopped: {exc}\n')
    except (Exception, KeyboardInterrupt, SystemExit) as exc:
        # Third-party exceptions may contain a raw packet, device ID or channel configuration.
        parser.exit(1, f'{type(exc).__name__}: check profile, both USB ports and firmware. '
                    'If interrupted, wait for saves, power-cycle both and inspect before continuing.\n')


if __name__ == '__main__':
    main()
