"""Luna RadioLink receiver sessions. Only report type, configuration and RF quality leave the parser."""

import re
import time
from typing import NamedTuple

import probe
from probe import BAD_REPLY, Refuse, require


class Config(NamedTuple):
    gps_ms: int
    period_s: int
    sf: int

    @property
    def name(self):
        return next((name for name, preset in PRESETS.items() if self == preset), 'custom')

    def report_fields(self):
        # Preserve the original watch JSON for the three presets.
        return self._asdict() if self.name == 'custom' else {'period_s': self.period_s}


class FastConfig(NamedTuple):
    gps_ms: int
    period_ms: int
    sf: int
    gps_rate_verified: bool

    name = 'custom'

    def report_fields(self):
        return self._asdict()


# CFG2 extends the legacy settings with exactly these read-only wire combinations.
FAST_SETTINGS = {
    '200:1000:7', '200:800:7', '500:1000:7', '500:500:6',
    '200:400:6', '200:200:5', '200:1000:6', '200:400:5',
    '200:2000:8', '200:3000:9', '200:5000:10', '200:10000:7',
}
PRESETS = {'active': Config(1000, 1, 7), 'walk': Config(1000, 10, 7), 'eco': Config(300000, 300, 7)}
PROFILES = {name: preset.period_s for name, preset in PRESETS.items()}
MIN_SECONDS = {7: 1, 8: 2, 9: 3, 10: 5}
# Allow for the first report, three attempts at eco cadence and some margin.
PROFILE_SECONDS = 4 * max(PROFILES.values()) + 60


def number(field, low, high):
    require(re.fullmatch(r'-?[0-9]+', field), BAD_REPLY)
    value = int(field)
    require(low <= value <= high, BAD_REPLY)
    return value


def period(field, *, cfg2=False, status=False):
    if field.startswith(('M', 'U')):
        verified = field[0] == 'M'
        require(cfg2 and (verified or status) and field[1:] in FAST_SETTINGS, BAD_REPLY)
        gps_ms, period_ms, sf = map(int, field[1:].split(':'))
        return FastConfig(gps_ms, period_ms, sf, verified)
    for preset in PRESETS.values():
        if field == str(preset.period_s):
            return preset
    parts = field.split(':')
    require(len(parts) == 3 and all(re.fullmatch('[1-9][0-9]*', part) for part in parts), BAD_REPLY)
    gps_ms, seconds, sf = map(int, parts)
    require(gps_ms in (1000, 5000, 10000, 30000, 60000, 300000), BAD_REPLY)
    require(seconds in (1, 2, 3, 5, 10, 15, 30, 60, 120, 300), BAD_REPLY)
    require(sf in MIN_SECONDS and seconds >= MIN_SECONDS[sf], BAD_REPLY)
    shorter, longer = sorted((gps_ms, seconds * 1000))
    require(longer % shorter == 0, BAD_REPLY)
    return Config(gps_ms, seconds, sf)


class Receiver:
    def __init__(self, port):
        self.port = port
        self.challenge = probe.nonce()
        self.counter = 0
        require(probe.request(port, 'HELLO', self.challenge) == ('READY',), BAD_REPLY)
        self.next_cap = 'CFG1'
        self.cfg2 = False

    def replies(self, seconds):
        deadline = time.monotonic() + seconds
        while (reply := probe.receive(self.port, self.challenge, deadline)) is not None:
            # Optional, ordered capability lines must immediately follow READY.
            if reply[0] == 'CAPS':
                require(reply == ('CAPS', self.next_cap), BAD_REPLY)
                self.cfg2 = self.next_cap == 'CFG2'
                self.next_cap = None if self.cfg2 else 'CFG2'
                continue
            self.next_cap = None
            yield reply

    def report(self, reply):
        kind = reply[0]
        require((kind == 'S' and len(reply) == 5) or (kind == 'P' and len(reply) == 8), BAD_REPLY)
        config = period(reply[1], cfg2=self.cfg2, status=kind == 'S')
        counter = number(reply[2], self.counter + 1, 2**63 - 1)
        if kind == 'P':
            number(reply[3], 1, 2**63 - 1)
            number(reply[4], -900_000_000, 900_000_000)
            number(reply[5], -1_800_000_000, 1_800_000_000)
        rssi = number(reply[-2], -200, -1)
        snr10 = number(reply[-1], -500, 500)
        self.counter = counter
        return {'event': 'position' if kind == 'P' else 'status', **config.report_fields(),
                'rssi_dbm': rssi, 'snr_db': snr10 / 10}

    def watch(self, seconds, emit):
        for reply in self.replies(seconds):
            emit(self.report(reply))
        return self.counter > 0

    def response(self, seconds):
        for reply in self.replies(seconds):
            if reply[0] not in ('P', 'S'):
                return reply
            self.report(reply)  # Interleaved reports are not acknowledgements.
        raise Refuse('Profile request timed out. Outcome unknown; do not assume success or retry automatically.')

    def profile(self, name):
        if name is None:
            probe.send(self.port, 'GET', self.challenge)
        else:
            probe.send(self.port, 'SET', self.challenge, str(PROFILES[name]))
        require(self.response(probe.REPLY_SECONDS) == ('QUEUED',), BAD_REPLY)
        print('QUEUED, not confirmed. Waiting for RF acknowledgement (up to 21 minutes).', flush=True)
        reply = self.response(PROFILE_SECONDS)
        require(reply != ('FAILED',), 'RF request failed. Profile not confirmed.')
        require(len(reply) == 2 and reply[0] == 'APPLIED', BAD_REPLY)
        config = period(reply[1], cfg2=self.cfg2)
        require(name is None or config == PRESETS[name], 'Applied configuration differs from the request.')
        return config
