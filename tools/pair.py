"""Setup Station: commission two stock XIAO nodes. See docs/pairing.md before connecting hardware."""

import argparse
import json
import logging
import os
import secrets
import sys
import time
from contextlib import ExitStack, redirect_stdout, redirect_stderr
from datetime import datetime, timezone
from pathlib import Path
from threading import Event

from meshtastic.protobuf import channel_pb2, config_pb2, mesh_pb2, portnums_pb2
from pubsub import pub

from presets import Refuse, load, require
from probe import connect

LoRa = config_pb2.Config.LoRaConfig
Position = config_pb2.Config.PositionConfig
Device = config_pb2.Config.DeviceConfig
Channel = channel_pb2.Channel
FIRMWARE = '2.7.15.567b8ea'
ROLES = ('tracker', 'receiver')
PHASES = ('preview', 'inspect', 'stage', 'arm', 'test', 'verify')


def identity(radio):
    require(radio.metadata and radio.myInfo, 'Missing local identity.')
    require(mesh_pb2.HardwareModel.Name(radio.metadata.hw_model) == 'SEEED_XIAO_S3',
            'Unexpected board; no other targets supported.')
    require(radio.metadata.firmware_version == FIRMWARE, 'Firmware not reviewed for this tool.')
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


def check_board(radio, role):
    require(role in ROLES, 'Unknown USB role.')
    num = identity(radio)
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
    ids = tuple(check_board(r, role) for r, role in zip(radios, ROLES, strict=True))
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


def write(node, sections, channel=None):
    # A Meshtastic transaction defers flash writes/reboot. It is not atomic across devices.
    # No commit on error. A new USB session after a cold restart is mandatory for verification.
    node.beginSettingsTransaction()
    if channel is not None:
        node.channels[0].CopyFrom(channel)
        node.writeChannel(0)
        time.sleep(0.35)
    for name, values in sections.items():
        config = section(node, name)
        for k, v in values.items():
            setattr(config, k, v)
        node.writeConfig(name)
        time.sleep(0.35)
    node.commitSettingsTransaction()
    time.sleep(0.5)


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


def run(phase, radios, profile):
    ids, favorite = preflight(radios)
    nodes = [r.localNode for r in radios]
    for role, node in zip(ROLES, nodes):
        lora, pos = node.localConfig.lora, node.localConfig.position
        actual = Device.Role.Name(node.localConfig.device.role)
        report(f'{role:8}  {actual:11}  {FIRMWARE}  {LoRa.RegionCode.Name(lora.region)}  '
               f'{LoRa.ModemPreset.Name(lora.modem_preset)}  GPS {Position.GpsMode.Name(pos.gps_mode)}  '
               f'GPS/report {pos.gps_update_interval}/{pos.position_broadcast_secs} s')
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
        for role, node in zip(ROLES, nodes):
            report(f'Staging {role} ...')
            fields = settings(profile, False, role == 'tracker')
            fields['lora']['tx_enabled'] = False
            write(node, fields, make_channel(key, False))
    elif phase == 'arm':
        pending = []
        for i, node in enumerate(nodes):
            lora = node.localConfig.lora
            armed = lora.region == LoRa.EU_868 and lora.tx_enabled
            check_settings(node, profile, False, armed, i == 0)
            if not armed:
                pending.append(node)
        require(pending, 'Already armed. Run test after reboot.')
        confirm('EU868', 'Confirm operation in Poland, antenna fit, separation and legal power. '
                'Enable RF on the private pair, still without GPS.')
        for node in pending:
            write(node, {'lora': dict(region=LoRa.EU_868, tx_enabled=True)})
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
            time.sleep(1)
        write(nodes[0], {'position': settings(profile, True)['position']}, make_channel(key, True))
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
            **{role: {'firmware': radio.metadata.firmware_version,
                      'role': Device.Role.Name(radio.localNode.localConfig.device.role)}
               for role, radio in zip(ROLES, radios)},
        }
    else:
        raise Refuse('Invalid phase.')
    report('Commands sent, NOT verified. Let saves finish; restart both, then run the next phase.')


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


def commission(phase, paths, profile, setup_html=None):
    require(phase in PHASES and phase != 'preview', 'Unknown USB phase.')
    require(sys.stdin.isatty() or phase in ('inspect', 'verify'), 'Writes require an interactive terminal.')
    require(len(paths) == 2 and len({os.stat(path).st_rdev for path in paths}) == 2,
            'Two distinct serial ports required.')
    if setup_html is not None:
        require(phase == 'verify' and setup_html.suffix.lower() == '.html', 'Use verify and a new .html file.')
    global console
    console = sys.stdout
    with open(os.devnull, 'w') as discard, redirect_stdout(discard), redirect_stderr(discard), ExitStack() as stack:
        radios = [stack.enter_context(connect(path)) for path in paths]
        card = run(phase, radios, profile)
    if setup_html is not None:
        write_setup_html(setup_html, card)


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
