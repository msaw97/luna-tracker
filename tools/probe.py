"""Luna RadioLink on a local Linux CDC ACM port. Never echo wire data or driver errors."""

import os
import re
import secrets
import termios
import time
from contextlib import contextmanager
from dataclasses import dataclass

import serial

MAX_LINE = 127  # including LF
REPLY_SECONDS = 5
ROLES = {'tracker': 'T', 'receiver': 'R'}
BAD_REPLY = 'Invalid Luna RadioLink reply. Check the socket and running firmware.'
TIMEOUT = 'No Luna RadioLink reply. Check the USB cable and running firmware (not ROM).'


class Refuse(Exception):
    """Only fixed, non-sensitive messages may reach the console."""


def require(condition, message):
    if not condition:
        raise Refuse(message)


class StationPort(serial.Serial):
    # pyserial's Linux open() normally drives these separately, even with flow
    # control off. Do not send either modem-control ioctl to USB Serial/JTAG.
    def _update_dtr_state(self):
        pass

    def _update_rts_state(self):
        pass


@contextmanager
def connect(path):
    try:
        with StationPort(path, baudrate=115200, exclusive=True, timeout=0.2, write_timeout=2) as port:
            fd = port.fileno()
            require(os.fstat(fd).st_rdev == os.stat(path).st_rdev, 'USB alias changed. Check the sockets.')
            attrs = termios.tcgetattr(fd)
            if attrs[2] & termios.HUPCL:
                attrs[2] &= ~termios.HUPCL
                termios.tcsetattr(fd, termios.TCSANOW, attrs)
            yield port
    except (OSError, termios.error):
        raise Refuse('Serial access failed. Check USB, permissions and other serial clients.') from None


def nonce():
    while True:
        value = secrets.token_hex(8)
        if value != '0' * 16:
            return value


def send(port, verb, challenge, *args):
    require(re.fullmatch('[0-9a-f]{16}', challenge) and challenge != '0' * 16, 'Invalid challenge.')
    fields = ('LL1', verb, challenge, *args)
    require(all(re.fullmatch('[A-Za-z0-9]+', field) for field in fields), 'Invalid command.')
    line = (' '.join(fields) + '\n').encode('ascii')
    require(len(line) <= MAX_LINE, 'Command too long.')
    require(port.write(line) == len(line), 'Incomplete USB write.')


def receive(port, challenge, deadline, *, handshake=False):
    """One whole nonce-bound reply under an absolute deadline, or None on timeout."""
    line = bytearray()
    while time.monotonic() < deadline:
        char = port.read(1)
        if not char:
            continue
        if char != b'\n':
            require(32 <= char[0] <= 126 and len(line) < MAX_LINE - 1, BAD_REPLY)
            line.extend(char)
            continue
        fields = line.decode('ascii').split(' ')
        # A reset banner can precede INFO or READY. In an established session
        # a reset invalidates the challenge; never skip it during a write.
        if handshake and fields == ['LL1', 'BOOT']:
            line.clear()
            continue
        require(fields != ['LL1', 'ERROR'], 'Luna RadioLink rejected the request.')
        require(len(fields) >= 3 and all(fields) and fields[0] == 'LL1', BAD_REPLY)
        # An armed receiver can still be streaming from a previous USB session.
        if handshake and fields[1] in ('P', 'S') and fields[2] != challenge:
            line.clear()
            continue
        require(fields[2] == challenge, BAD_REPLY)
        return (fields[1], *fields[3:])
    return None


def request(port, verb, challenge, *args):
    send(port, verb, challenge, *args)
    reply = receive(port, challenge, time.monotonic() + REPLY_SECONDS, handshake=verb in ('INFO', 'HELLO'))
    require(reply is not None, TIMEOUT)
    return reply


@dataclass(frozen=True, repr=False)
class Info:
    role: str
    state: str
    proof: str


def info(port, challenge):
    reply = request(port, 'INFO', challenge)
    require(len(reply) == 4 and reply[0] == 'INFO', BAD_REPLY)
    _, role, state, proof = reply
    if state == 'NEW':
        require(role == 'N' and proof == '-', BAD_REPLY)
    else:
        require(role in ROLES.values() and state in ('STAGED', 'ARMED') and re.fullmatch('[0-9a-f]{64}', proof), BAD_REPLY)
    return Info(role, state, proof)


def require_receiver(port):
    board = info(port, nonce())
    require(board.role == 'R' and board.state == 'ARMED', 'Expected an ARMED Luna RadioLink receiver on this socket.')
