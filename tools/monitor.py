"""Luna Link receiver sessions. Only report type, period and RF quality leave the parser."""

import re
import time

import probe
from probe import BAD_REPLY, Refuse, require

PROFILES = {'active': 1, 'walk': 10, 'eco': 300}
# Allow for the first report, three attempts at eco cadence and some margin.
PROFILE_SECONDS = 4 * max(PROFILES.values()) + 60


def number(field, low, high):
    require(re.fullmatch(r'-?[0-9]+', field), BAD_REPLY)
    value = int(field)
    require(low <= value <= high, BAD_REPLY)
    return value


def period(field):
    require(field in ('1', '10', '300'), BAD_REPLY)
    return int(field)


class Receiver:
    def __init__(self, port):
        self.port = port
        self.challenge = probe.nonce()
        self.counter = 0
        require(probe.request(port, 'HELLO', self.challenge) == ('READY',), BAD_REPLY)

    def report(self, reply):
        kind = reply[0]
        require((kind == 'S' and len(reply) == 5) or (kind == 'P' and len(reply) == 8), BAD_REPLY)
        seconds = period(reply[1])
        counter = number(reply[2], self.counter + 1, 2**63 - 1)
        if kind == 'P':
            number(reply[3], 1, 2**63 - 1)
            number(reply[4], -900_000_000, 900_000_000)
            number(reply[5], -1_800_000_000, 1_800_000_000)
        rssi = number(reply[-2], -200, -1)
        snr10 = number(reply[-1], -500, 500)
        self.counter = counter
        return {'event': 'position' if kind == 'P' else 'status', 'period_s': seconds,
                'rssi_dbm': rssi, 'snr_db': snr10 / 10}

    def watch(self, seconds, emit):
        deadline = time.monotonic() + seconds
        while (reply := probe.receive(self.port, self.challenge, deadline)) is not None:
            emit(self.report(reply))
        return self.counter > 0

    def response(self, seconds):
        deadline = time.monotonic() + seconds
        while (reply := probe.receive(self.port, self.challenge, deadline)) is not None:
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
        seconds = period(reply[1])
        require(name is None or seconds == PROFILES[name], 'Applied period differs from the request.')
        return seconds
