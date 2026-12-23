"""Bounded USB observation. No setup writes, position requests or raw packet exports."""

import math
import re
import time
from contextlib import ExitStack
from queue import Empty, Full, Queue
from statistics import median
from threading import Event

import pair
from meshtastic.protobuf import mesh_pb2, portnums_pb2
from presets import require
from pubsub import pub

# GPS.cpp at 567b8ea: the stage-2 publication uses GNSS UTC, not NodeInfo.time.
# Parse only this record. Never print or retain an unfiltered firmware log line.
_PUBLICATION = re.compile(r'Publish pos@([0-9a-fA-F]{1,8}):2, hasVal=([01]), Sats=(\d{1,3}), GPSlock=([01])$')
_ANSI = re.compile(r'\x1b\[[0-9;]*m')


def publication(line):
    text = _ANSI.sub('', line).strip()
    match = _PUBLICATION.search(text)
    if not match or (match.start() and not text[:match.start()].rstrip().endswith('[GPS]')):
        return None
    stamp, valid, satellites, lock = match.groups()
    return (int(stamp, 16) if valid == lock == '1' else 0, int(satellites))


def receiver_peer(radio, profile):
    """Only listen on a configured Receiver, never infer a peer from recent traffic."""
    pair.check_board(radio, 'receiver')
    node = radio.localNode
    pair.check_settings(node, profile, False, True, False)
    pair.private_primary(node)
    favorites = pair.external_favorites(radio)
    require(len(favorites) == 1, 'Expected one external favorite. Run luna verify with both boards.')
    peer = next(iter(favorites))
    require(0 < peer < 0xffffffff, 'Invalid favorite. Run luna verify.')
    return peer


def displacement(a, b):
    """Great-circle distance in metres. Only the rounded distance leaves the process."""
    lat1, lon1 = (math.radians(v * 1e-7) for v in a)
    lat2, lon2 = (math.radians(v * 1e-7) for v in b)
    h = math.sin((lat2 - lat1) / 2)**2 + math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2)**2
    return round(12_742_000 * math.asin(math.sqrt(min(1, h))))


class Run:
    def __init__(self, peer, started):
        self.peer = peer  # None when listening to local GNSS publications
        self.started = started
        self.seen = set()
        self.ages = []
        self.last_fix = self.anchor = self.last_radio = self.last_position = None
        self.max_gap = self.max_fix_interval = None
        self.positions = self.publications = 0

    def fix(self, stamp, now, point=None):
        if not stamp:
            return {'fix': 'no valid GNSS timestamp'}
        if stamp > now or stamp < self.started:
            return {'fix': 'before start or clock mismatch'}
        if self.last_fix is not None and stamp <= self.last_fix:
            return {'fix': 'repeated or late'}
        event = {'fix': 'new', 'age_s': now - stamp}
        if self.last_fix is not None:
            event['fix_interval_s'] = stamp - self.last_fix
            self.max_fix_interval = max(self.max_fix_interval or 0, event['fix_interval_s'])
        if point is not None:
            if self.anchor is None:
                self.anchor = point
            event['from_start_m'] = displacement(self.anchor, point)
        self.last_fix = stamp
        self.ages.append(now - stamp)
        return event

    def gps(self, record, now):
        stamp, satellites = record
        self.publications += 1
        return {'event': 'GNSS', 'satellites': satellites, **self.fix(stamp, now)}

    def received(self, packet, elapsed, now):
        if (packet is None or self.peer is None or getattr(packet, 'from') != self.peer
                or packet.channel != 0 or packet.via_mqtt or not packet.HasField('decoded')
                or packet.rx_rssi >= 0 or not packet.id or packet.id in self.seen):
            return None
        if packet.rx_time and packet.rx_time < self.started:
            return None  # pre-session queued packet, not live reception
        self.seen.add(packet.id)
        self.last_radio = elapsed
        result = {'event': 'RF', 'rssi_dbm': packet.rx_rssi,
                  'snr_db': round(packet.rx_snr, 1) if math.isfinite(packet.rx_snr) else None}
        if packet.decoded.portnum != portnums_pb2.POSITION_APP:
            return result
        pos = mesh_pb2.Position.FromString(packet.decoded.payload)
        result.update(event='POSITION', precision_bits=pos.precision_bits or None,
                      satellites=pos.sats_in_view or None)
        if not (pos.HasField('latitude_i') and pos.HasField('longitude_i') and
                abs(pos.latitude_i) <= 900_000_000 and abs(pos.longitude_i) <= 1_800_000_000 and
                (pos.latitude_i, pos.longitude_i) != (0, 0)):
            return dict(result, fix='invalid coordinates')
        self.positions += 1
        if self.last_position is not None:
            gap = round(elapsed - self.last_position, 1)
            result['gap_s'] = gap
            self.max_gap = max(self.max_gap or 0, gap)
        self.last_position = elapsed
        if pos.location_source != mesh_pb2.Position.LOC_INTERNAL:
            return dict(result, fix='internal source unconfirmed')
        return result | self.fix(pos.timestamp, now, (pos.latitude_i, pos.longitude_i))

    def summary(self, elapsed, now):
        ages = sorted(self.ages)
        result = {'new_fixes': len(ages), 'last_fix_age_s': now - self.last_fix if ages else None,
                  'longest_fix_interval_s': self.max_fix_interval,
                  'median_arrival_age_s': median(ages) if ages else None,
                  'p95_arrival_age_s': ages[math.ceil(0.95 * len(ages)) - 1] if ages else None}
        if self.peer is None:
            return {'publications': self.publications, **result}
        return {'radio_packets': len(self.seen), 'positions': self.positions,
                'radio_silence_s': round(elapsed - self.last_radio, 1) if self.last_radio is not None else None,
                'longest_position_gap_s': self.max_gap, **result}


def watch(radio, role, profile, seconds, emit):
    """Callbacks only enqueue; output and statistics belong to the calling thread."""
    tracker = role == 'tracker'
    if tracker:
        pair.check_board(radio, role)
        require(radio.localNode.localConfig.position.gps_mode == pair.Position.ENABLED,
                'Tracker GPS is disabled. A staged pair must pass the radio test first.')
        peer = None
    else:
        peer = receiver_peer(radio, profile)
    queue = Queue(maxsize=128)
    lost, overflow = Event(), Event()
    start = time.monotonic()
    run = Run(peer, int(time.time()))

    def put(value):
        if value is not None:
            try:
                queue.put_nowait((time.monotonic() - start, int(time.time()), value))
            except Full:
                overflow.set()

    def on_log(line, interface):
        if interface is radio:
            put(publication(line))

    def on_receive(packet, interface):
        if interface is radio:
            put(packet.get('raw'))

    def on_lost(interface):
        if interface is radio:
            lost.set()

    events = [(on_lost, 'meshtastic.connection.lost'),
              (on_log, 'meshtastic.log.line') if tracker else (on_receive, 'meshtastic.receive')]
    with ExitStack() as cleanup:
        for callback, topic in events:
            pub.subscribe(callback, topic)
            cleanup.callback(pub.unsubscribe, callback, topic)
        emit(0, {'event': 'start', 'source': role, 'duration_s': seconds})
        next_status = 30
        while True:
            require(not lost.is_set() and radio.stream and radio.stream.is_open, 'USB disconnected. Recheck ports.')
            require(not overflow.is_set(), 'USB event queue overflow. Repeat the test.')
            elapsed = time.monotonic() - start
            if elapsed >= seconds:
                break
            if elapsed >= next_status:
                emit(elapsed, {'event': 'status', **run.summary(elapsed, int(time.time()))})
                next_status += 30
            try:
                t, now, item = queue.get(timeout=min(1, seconds - elapsed))
            except Empty:
                continue
            event = run.gps(item, now) if tracker else run.received(item, t, now)
            if event:
                emit(t, event)
        emit(elapsed, {'event': 'summary', **run.summary(elapsed, int(time.time()))})
    return len(run.ages) >= 2
