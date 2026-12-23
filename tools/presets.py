"""Versioned public profile format for the Setup Station only. Never load radio backups."""

import json
from pathlib import Path


class Refuse(Exception):
    """Only fixed, non-sensitive messages are safe to show in the console."""


def require(condition, message):
    if not condition:
        raise Refuse(message)


PROFILES = {
    'walk': dict(version=1, modem='LONG_FAST', power_dbm=5, gps_s=30, broadcast_s=60,
                 smart=False, smart_s=30, smart_m=75, telemetry_s=900),
    'trail': dict(version=1, modem='LONG_FAST', power_dbm=5, gps_s=30, broadcast_s=120,
                  smart=True, smart_s=30, smart_m=75, telemetry_s=900),
    'eco': dict(version=1, modem='LONG_FAST', power_dbm=5, gps_s=120, broadcast_s=300,
                smart=False, smart_s=120, smart_m=150, telemetry_s=1800),
}


def validate(profile):
    require(isinstance(profile, dict) and profile.keys() == PROFILES['walk'].keys(),
            'Expected one Luna public profile, without extra or missing fields.')
    for key, example in PROFILES['walk'].items():
        require(type(profile[key]) is type(example), f'Wrong value type: {key}')
    require(profile['version'] == 1, 'Unsupported profile version.')
    require(profile['modem'] in ('LONG_FAST', 'MEDIUM_FAST'), 'Unsupported modem preset.')
    # Conservative project limits, not regulatory certification or measured performance.
    for key, low, high in [('power_dbm', 2, 14), ('gps_s', 30, 600), ('broadcast_s', 60, 1800),
                           ('smart_s', 30, 1800), ('smart_m', 25, 1000), ('telemetry_s', 900, 3600)]:
        require(low <= profile[key] <= high, f'{key} must be in {low}..{high}.')
    require(profile['gps_s'] <= profile['broadcast_s'], 'GPS period exceeds regular broadcast period.')
    if profile['smart']:
        require(profile['gps_s'] <= profile['smart_s'] <= profile['broadcast_s'],
                'Adaptive Reporting minimum must be between GPS and regular broadcast periods.')
    return profile


def _unique(pairs):
    require(len(pairs) == len(dict(pairs)), 'Duplicate profile field.')
    return dict(pairs)


def load(name):
    if name in PROFILES:
        return validate(PROFILES[name].copy())
    with Path(name).open('rb') as f:
        data = f.read(4097)
    require(len(data) <= 4096, 'Profile too large.')
    return validate(json.loads(data, object_pairs_hook=_unique))
