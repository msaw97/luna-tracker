"""Supervised Luna Link provisioning. Both ports stay open throughout each phase."""

import hmac
import os
import secrets
import sys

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
        print('Two NEW Luna Link boards. Check the physical sockets before staging.')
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
