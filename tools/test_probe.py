import fcntl
import tempfile
import unittest
from unittest.mock import Mock, patch

from probe import SerialException, SerialInterface, connect, describe_position, snapshot


class ProbeTests(unittest.TestCase):
    def test_clock_is_not_a_position(self):
        result = describe_position({'time': 100}, False, 120)
        self.assertFalse(result['coordinates_present'])
        self.assertIsNone(result['reported_age_s'])

    def test_position_requires_internal_source_and_is_redacted(self):
        pos = dict(latitudeI=520123456, longitudeI=191234567, locationSource='LOC_INTERNAL', time=101)
        result = describe_position(pos, False, 120)
        self.assertTrue(result['internal_position_candidate'])
        self.assertEqual(result['reported_age_s'], 19)
        self.assertNotIn(str(pos['latitudeI']), str(result))
        self.assertNotIn(str(pos['longitudeI']), str(result))
        self.assertFalse(describe_position(pos, True, 120)['internal_position_candidate'])
        pos['locationSource'] = 'LOC_EXTERNAL'
        self.assertFalse(describe_position(pos, False, 120)['internal_position_candidate'])

    def test_disconnect_between_close_flushes_keeps_original_error(self):
        radio = SerialInterface(devPath='unused', connectNow=False)
        radio.stream = Mock()
        radio.heartbeatTimer = Mock()
        def unplug(_):
            radio.stream = None
        with tempfile.NamedTemporaryFile() as f, patch.object(radio, 'connect'), \
                patch('meshtastic.serial_interface.time.sleep', side_effect=unplug):
            with self.assertRaisesRegex(RuntimeError, 'original failure'):
                with connect(f.name, interface=Mock(return_value=radio)):
                    raise RuntimeError('original failure')
        radio.heartbeatTimer.cancel.assert_called_once()

    def test_stream_disappearing_during_startup_is_a_transport_failure(self):
        radio = Mock(stream=None, heartbeatTimer=None)
        radio.connect.side_effect = lambda: radio.stream.flush()
        with tempfile.NamedTemporaryFile() as f, self.assertRaises(SerialException):
            with connect(f.name, interface=Mock(return_value=radio)):
                self.fail('unexpected connection')

    def test_unrelated_attribute_error_is_not_swallowed(self):
        radio = Mock()
        radio.close.side_effect = AttributeError('unrelated')
        with tempfile.NamedTemporaryFile() as f, self.assertRaisesRegex(AttributeError, 'unrelated'):
            with connect(f.name, interface=Mock(return_value=radio)):
                pass

    def test_busy_port_is_not_touched_by_client(self):
        with tempfile.NamedTemporaryFile() as f, patch('probe.SerialInterface') as client:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(BlockingIOError):
                snapshot(f.name)
            client.assert_not_called()
