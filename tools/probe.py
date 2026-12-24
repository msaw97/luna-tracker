"""Read a local Meshtastic snapshot without printing identifiers, keys or coordinates."""

import argparse
import fcntl
import json
import logging
import os
import time
from contextlib import contextmanager, redirect_stderr, redirect_stdout

from meshtastic.protobuf import mesh_pb2
from meshtastic.serial_interface import SerialInterface
from serial import SerialException


def describe_position(pos, fixed, now):
    lat, lon = pos.get('latitudeI'), pos.get('longitudeI')
    coords = (isinstance(lat, int) and isinstance(lon, int)
              and abs(lat) <= 900_000_000 and abs(lon) <= 1_800_000_000
              and (lat, lon) != (0, 0))
    source = pos.get('locationSource', 'LOC_UNSET')
    stamp = pos.get('timestamp') or pos.get('time')
    result = {
        'coordinates_present': coords,
        'source': source,
        'internal_position_candidate': coords and not fixed and source == 'LOC_INTERNAL',
        'reported_age_s': now - stamp if coords and stamp else None,
        'age_source': ('timestamp' if pos.get('timestamp') else 'time') if coords and stamp else None,
    }
    for key in ('fixQuality', 'fixType', 'satsInView', 'HDOP'):
        if key in pos:
            result[key] = pos[key]
    return result


def check_port(port):
    # The library sets HUPCL before opening its own exclusive serial session.
    # Avoid even that change if a terminal already owns the port.
    fd = os.open(port, os.O_RDONLY | os.O_NONBLOCK | os.O_NOCTTY)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    finally:
        os.close(fd)


def _lost_stream(radio, error):
    # Meshtastic 2.7.11's reader can clear stream between the two close() flushes.
    return (radio.stream is None and error.obj is None
            and error.name in ('flush', 'write', 'read', 'close'))


@contextmanager
def connect(port, *, interface=None):
    check_port(port)
    radio = (interface or SerialInterface)(devPath=port, connectNow=False, timeout=15)
    try:
        try:
            radio.connect()
        except AttributeError as exc:
            if not _lost_stream(radio, exc):
                raise
            raise SerialException('USB disconnected during startup.') from None
        yield radio
    finally:
        if radio.heartbeatTimer:
            radio.heartbeatTimer.cancel()
        if radio.stream is not None:
            try:
                radio.close()
            except AttributeError as exc:
                # The reader has already closed the port. Preserve any original error.
                if not _lost_stream(radio, exc):
                    raise


def describe_radio(radio):
    if not radio.myInfo or not radio.metadata:
        raise RuntimeError('No local device metadata')
    config = radio.localNode.localConfig
    gps, lora = config.position, config.lora
    node = radio.getMyNodeInfo() or {}
    return {
        'board': mesh_pb2.HardwareModel.Name(radio.metadata.hw_model),
        'firmware': radio.metadata.firmware_version,
        'role': config.device.Role.Name(config.device.role),
        'uptime_s': node.get('deviceMetrics', {}).get('uptimeSeconds'),
        'gps_mode': gps.GpsMode.Name(gps.gps_mode),
        'fixed_position': gps.fixed_position,
        'gps_update_s': gps.gps_update_interval,
        'broadcast_s': gps.position_broadcast_secs,
        'smart_broadcast': gps.position_broadcast_smart_enabled,
        'smart_min_s': gps.broadcast_smart_minimum_interval_secs,
        'smart_min_m': gps.broadcast_smart_minimum_distance,
        'position': describe_position(node.get('position') or {}, gps.fixed_position, int(time.time())),
        'region': lora.RegionCode.Name(lora.region),
        'preset': lora.ModemPreset.Name(lora.modem_preset),
        'tx_setting': lora.tx_enabled,
    }


def snapshot(port):
    # The upstream library sometimes prints packet contents directly.
    with open(os.devnull, 'w') as discard, redirect_stdout(discard), redirect_stderr(discard), connect(port) as radio:
        return describe_radio(radio)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', default='/dev/luna-tracker')
    args = parser.parse_args()
    logging.disable(logging.CRITICAL)
    try:
        data = snapshot(args.port)
    except BlockingIOError:
        parser.exit(2, 'Serial port busy. Exit picocom with Ctrl+A, Ctrl+X and retry.\n')
    except (OSError, SerialException, RuntimeError, SerialInterface.MeshInterfaceError) as err:
        parser.exit(1, f'{type(err).__name__}: check port, permissions and Meshtastic firmware.\n')
    print(json.dumps(data, indent=2))


if __name__ == '__main__':
    main()
