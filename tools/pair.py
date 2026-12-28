"""Supervised Luna RadioLink provisioning. Selected ports stay open throughout each phase."""

import getpass
import hmac
import os
import re
import secrets
import sys
import termios
import warnings

import probe
from probe import require

RECOVERY = ('If provisioning is partial or uncertain, stop. Do not retry or rekey. '
            'Both boards need external full clean provisioning before starting over.')


def require_console():
    require(all(stream.isatty() for stream in (sys.stdin, sys.stdout, sys.stderr))
            and (os.environ.get('KONSOLE_VERSION') or os.environ.get('KONSOLE_DBUS_SERVICE')),
            'Run interactively in Konsole on the Setup Station, without redirection.')


def confirm(word, description):
    require_console()
    print(description)
    try:
        answer = input(f'Type {word} to proceed, or press Enter to cancel: ')
    except EOFError:
        answer = ''
    require(answer == word, 'Cancelled. No changes requested.')


def prompt_ota_password():
    with warnings.catch_warnings():
        warnings.simplefilter('error', getpass.GetPassWarning)
        # Unix getpass opens /dev/tty itself. Disable its separate stdin fallback
        # as well as the warning-and-echo fallback, even if stdin is a terminal.
        stdin = sys.stdin
        try:
            sys.stdin = None
            password = getpass.getpass('New WPA2 password: ')
            repeat = getpass.getpass('Repeat WPA2 password: ')
        except (getpass.GetPassWarning, EOFError, OSError, termios.error, UnicodeError):
            raise probe.Refuse('Hidden password input unavailable or interrupted. No change requested.') from None
        finally:
            sys.stdin = stdin
    require(re.fullmatch('[A-Za-z0-9]{16,63}', password) and len(set(password)) > 1,
            'Use 16–63 ASCII letters or digits, not all the same.')
    require(repeat.isascii() and hmac.compare_digest(password, repeat), 'Passwords do not match.')
    return password


def ota_password(port, role):
    challenge = probe.nonce()
    board = probe.info(port, challenge)
    require(board.role == probe.ROLES[role] and board.state == 'ARMED',
            f'Expected an ARMED {role}. Check the physical socket.')
    confirm('OTA', f'Set or replace the WPA2 SoftAP password on the {role} over plaintext USB. '
            'Storage on the board is not encrypted.\n'
            'Use a unique random password per board, never the radio pairing key or any other key.\n'
            'Use 16–63 ASCII letters or digits, not all the same.')
    reply = probe.request(port, 'WIFI', challenge, prompt_ota_password())
    require(reply == ('SAVED',), probe.BAD_REPLY)
    print(f'{role}: WPA2 password SAVED. Wi-Fi was not started. '
          'To start the access point, hold BOOT for 3–10 seconds while awake, then release.')


def check_pair(ports, challenge, key=None):
    tracker = probe.info(ports['tracker'], challenge)
    receiver = probe.info(ports['receiver'], challenge)
    require(tracker.state == receiver.state, 'Different board states. ' + RECOVERY)
    if tracker.state == 'NEW':
        require(key is None, 'Staging not confirmed.')
        return 'NEW'
    require((tracker.role, receiver.role) == ('T', 'R'), 'Wrong roles. Check both physical sockets.')
    require(hmac.compare_digest(tracker.proof, receiver.proof), 'Pair proofs differ. ' + RECOVERY)
    if key is not None:
        expected = hmac.new(key, challenge.encode('ascii'), 'sha256').hexdigest()
        require(hmac.compare_digest(tracker.proof, expected), 'Fresh key not confirmed.')
    return tracker.state


def stage(ports, challenge):
    key = bytearray(secrets.token_bytes(32))
    try:
        for socket, role in probe.ROLES.items():
            reply = probe.request(ports[socket], 'STAGE', challenge, role, key.hex())
            require(reply == ('STAGED',), probe.BAD_REPLY)
        require(check_pair(ports, probe.nonce(), key) == 'STAGED', 'Expected two STAGED boards.')
    finally:
        key[:] = bytes(len(key))


def arm(ports, challenge):
    for socket in ('receiver', 'tracker'):
        reply = probe.request(ports[socket], 'ARM', challenge)
        require(reply == ('ARMED',), probe.BAD_REPLY)
    require(check_pair(ports, probe.nonce()) == 'ARMED', 'Expected two ARMED boards.')


def commission(action, ports):
    challenge = probe.nonce()
    state = check_pair(ports, challenge)
    if action == 'inspect' and state == 'NEW':
        print('Two NEW Luna RadioLink boards. Check the physical sockets before staging.')
        return
    if action == 'stage':
        require(state == 'NEW', 'STAGE requires two NEW boards. No rekey.')
        confirm('STAGE', 'Provision both NEW boards with one fresh key over direct USB. '
                'Check the tracker and receiver sockets. No key backup or rekey.')
    else:
        require(state != 'NEW', 'No pair to verify. Both boards are NEW.')
        print(f'{state}: roles and pair proofs verified over USB. Not an RF test.')
        if action in ('inspect', 'verify') or state == 'ARMED':
            return
        require(action == 'arm' and state == 'STAGED', 'ARM requires a verified STAGED pair.')
        confirm('EU868', 'Enable EU868 radio operation, receiver first, then tracker. '
                'Confirm antennas, local authorization and readiness for position reports.')

    try:
        if action == 'stage':
            stage(ports, challenge)
            print('Both boards STAGED; fresh key verified. Not armed. Next: luna verify.')
        else:
            arm(ports, challenge)
            print('Both boards ARMED and verified over USB.')
    except (Exception, KeyboardInterrupt):
        print(RECOVERY, file=sys.stderr)
        raise
