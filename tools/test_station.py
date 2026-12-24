"""Offline acceptance checks for the exact CLI shipped in the Nix app."""

import io
import json
import os
import subprocess
import tempfile
import unittest
from contextlib import contextmanager, redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import monitor
import pair
import probe
import station
from meshtastic.protobuf import mesh_pb2, portnums_pb2
from presets import Refuse, load
from test_pair import fake


def run_cli(*args):
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err), patch('station.logging.disable'):
        code = station.main(list(args))
    return code, out.getvalue(), err.getvalue()


def position(seq, stamp, lat=520000000, source=mesh_pb2.Position.LOC_INTERNAL):
    raw = mesh_pb2.MeshPacket(id=seq, to=0xffffffff, rx_rssi=-75, rx_snr=5, hop_start=1, hop_limit=1)
    setattr(raw, 'from', 101)
    raw.decoded.portnum = portnums_pb2.POSITION_APP
    raw.decoded.payload = mesh_pb2.Position(latitude_i=lat, longitude_i=191234567, timestamp=stamp,
                                           time=1234, location_source=source, precision_bits=32).SerializeToString()
    return raw


class AndroidSetupTests(unittest.TestCase):
    def setUp(self):
        folder = self.enterContext(tempfile.TemporaryDirectory())
        self.home = Path(folder) / 'luna-tracker/android'
        self.enterContext(patch.dict(os.environ, XDG_STATE_HOME=folder, LUNA_FLAKE='/nix/store/test-source'))
        self.enterContext(patch('station.platform.machine', return_value='x86_64'))
        self.enterContext(patch('station.sys.stdin.isatty', return_value=True))
        self.build = self.enterContext(patch('station.subprocess.run'))
        for name in ('usb_setup.discover', 'station.ports', 'probe.SerialInterface'):
            op = self.enterContext(patch(name))
            self.addCleanup(op.assert_not_called)

    def test_android_is_optional_and_status_never_installs_it(self):
        code, out, _ = run_cli('status', '--offline', '--json')
        self.assertEqual(code, 0)
        self.assertFalse(json.loads(out)['android']['ready'])
        self.assertEqual(run_cli('status', 'android')[0], 1)
        with patch('station.platform.machine', return_value='aarch64'):
            self.assertEqual(run_cli('setup', 'android')[0], 2)
            self.assertEqual(run_cli('status', '--offline')[0], 0)
        self.build.assert_not_called()

    def test_setup_requires_interactive_consent_and_no_usb_options(self):
        with patch('station.sys.stdin.isatty', return_value=False):
            self.assertEqual(run_cli('setup', 'android')[0], 2)
        with patch('builtins.input', return_value=''):
            self.assertEqual(run_cli('setup', 'android')[0], 2)
        with patch('builtins.input', return_value='ACCEPT') as prompt:
            self.assertEqual(run_cli('setup', 'android', '--format', 'rules')[0], 2)
            prompt.assert_not_called()
        self.build.assert_not_called()
        self.assertFalse(self.home.parent.exists())

    def test_qr_check_forwards_repo_and_exit_status_without_android(self):
        self.enterContext(patch.dict(os.environ, LUNA_CHECKOUT='/checkout'))
        self.enterContext(patch('station.Path.is_file', return_value=True))
        android = self.enterContext(patch('station.android_status'))
        self.build.return_value.returncode = 1
        self.assertEqual(run_cli('qr', '--check', '--repo', 'org/app')[0], 1)
        self.build.assert_called_once()
        self.assertEqual(self.build.call_args.args[0][-5:], ['delivery.py', 'qr', '--repo', 'org/app', '--check'])
        android.assert_not_called()

    def test_install_qr_needs_no_android_and_signing_needs_android(self):
        with patch.dict(os.environ, LUNA_CHECKOUT='/checkout'), patch('station.Path.is_file', return_value=True):
            self.build.return_value.returncode = 0
            self.assertEqual(run_cli('qr')[0], 0)
            self.assertEqual(self.build.call_args.args[0][-2:], ['delivery.py', 'qr'])
            with patch('station.android_status', return_value={'ready': False}):
                self.assertEqual(run_cli('setup', 'signing')[0], 2)
                self.build.assert_called_once()
            with patch('station.android_status', return_value={'ready': True}):
                self.assertEqual(run_cli('setup', 'signing', '--format', 'rules')[0], 2)
                self.assertEqual(run_cli('setup', 'signing')[0], 0)
                self.assertEqual(self.build.call_args.args[0][-2:], ['delivery.py', 'signing'])
                self.assertEqual(run_cli('deploy', '--offline')[0], 0)
                self.assertEqual(self.build.call_args.args[0][-3:], ['delivery.py', 'deploy', '--offline'])
                self.assertEqual(run_cli('install')[0], 0)
                self.assertEqual(self.build.call_args.args[0][-2:], ['delivery.py', 'install'])

    def test_setup_will_not_replace_an_unrelated_link(self):
        self.home.parent.mkdir()
        self.home.symlink_to('other-sdk')
        self.assertEqual(run_cli('setup', 'android')[0], 2)
        self.build.assert_not_called()
        self.assertEqual(self.home.readlink(), Path('other-sdk'))

    def test_android_build_is_scoped_verified_and_repeatable(self):
        def install(command, *, check, env):
            self.assertEqual(command[:2], ['nix', 'build'])
            self.assertEqual(command[-1], 'path:/nix/store/test-source#luna-android')
            self.assertEqual(command[command.index('--out-link') + 1], str(self.home))
            self.assertTrue(check)
            self.assertEqual(env['NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE'], '1')
            for name in ('jdk/bin/java', 'jdk/bin/javac', 'sdk/platform-tools/adb',
                         'sdk/build-tools/36.0.0/aapt2', 'sdk/platforms/android-36/android.jar'):
                path = self.home / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'fixture')
                path.chmod(0o755)

        self.build.side_effect = install
        before = os.environ.get('NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE')
        with patch('builtins.input', return_value='ACCEPT') as prompt:
            self.assertEqual(run_cli('setup', 'android')[0], 0)
            self.assertEqual(run_cli('setup', 'android')[0], 0)
            prompt.assert_called_once()
        self.build.assert_called_once()
        self.assertEqual(os.environ.get('NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE'), before)
        code, out, _ = run_cli('status', 'android', '--json')
        self.assertEqual(code, 0)
        self.assertTrue(json.loads(out)['android']['ready'])
        (self.home / 'sdk/platform-tools/adb').chmod(0o644)
        self.assertEqual(run_cli('status', 'android')[0], 1)

    def test_failed_or_incomplete_build_is_not_ready(self):
        with patch('builtins.input', return_value='ACCEPT'):
            self.assertEqual(run_cli('setup', 'android')[0], 1)
            self.build.side_effect = subprocess.CalledProcessError(1, 'nix')
            self.assertEqual(run_cli('setup', 'android')[0], 1)
            self.assertEqual(run_cli('status', 'android')[0], 1)


class EmulatorTests(unittest.TestCase):
    def setUp(self):
        folder = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(patch.dict(os.environ, XDG_STATE_HOME=folder, LUNA_FLAKE='/nix/store/test-source'))
        self.enterContext(patch('station.sys.stdin.isatty', return_value=True))
        self.android = self.enterContext(patch('station.android_status', return_value={'ready': True}))
        self.target = station.usb_setup.ReceiverUSB('vendorid=0x2886,productid=0x0059,hostbus=3,hostport=2', '7')
        self.usb = self.enterContext(patch('usb_setup.receiver_usb', return_value=self.target))
        self.run = self.enterContext(patch('station.subprocess.run'))
        self.run.return_value.returncode = 0
        self.env = station.emulator_env()
        for name in ('usb_setup.discover', 'station.ports', 'probe.SerialInterface'):
            op = self.enterContext(patch(name))
            self.addCleanup(op.assert_not_called)

    def image(self):
        root = Path(self.env['ANDROID_HOME'])
        image = root.joinpath(*station.IMAGE.split(';'))
        image.mkdir(parents=True)
        for file in ('kernel-ranchu', 'ramdisk.img', 'system.img'):
            (image / file).touch()
        tool = root / 'emulator/emulator'
        tool.parent.mkdir()
        tool.touch(mode=0o755)

    def avd(self):
        root = Path(self.env['ANDROID_AVD_HOME'])
        folder = root / 'Luna_API_36.avd'
        folder.mkdir(parents=True)
        (root / 'Luna_API_36.ini').write_text(f'path={folder}\n')
        (folder / 'config.ini').write_text('image.sysdir.1=system-images/android-36/default/x86_64/\n')
        return folder

    def test_setup_gates_optional_download_and_requires_android(self):
        self.android.return_value = {'ready': False}
        self.assertEqual(run_cli('setup', 'emulator')[0], 2)
        self.android.return_value = {'ready': True}
        with patch('builtins.input', return_value=''):
            self.assertEqual(run_cli('setup', 'emulator')[0], 2)
        self.run.assert_not_called()
        with patch('builtins.input', return_value='ACCEPT'):
            self.assertNotEqual(run_cli('setup', 'emulator')[0], 0)  # no image produced
        self.assertEqual(self.run.call_args.args[0][-1], 'path:/nix/store/test-source#luna-emulator')
        self.usb.assert_not_called()

    def test_setup_creates_private_avd_once_and_never_resets_user_data(self):
        self.image()

        def create(command, **kwargs):
            self.assertIn('create', command)
            self.assertNotIn('--force', command)
            self.assertEqual(kwargs['env']['ANDROID_AVD_HOME'], self.env['ANDROID_AVD_HOME'])
            (self.avd() / 'userdata.img').write_bytes(b'keep')
            return subprocess.CompletedProcess(command, 0)

        self.run.side_effect = create
        self.assertEqual(run_cli('setup', 'emulator')[0], 0)
        self.assertEqual(run_cli('setup', 'emulator')[0], 0)
        folder = Path(self.env['ANDROID_AVD_HOME']) / 'Luna_API_36.avd'
        (folder / 'config.ini').unlink()
        self.assertEqual(run_cli('setup', 'emulator')[0], 2)
        self.assertEqual((folder / 'userdata.img').read_bytes(), b'keep')
        self.run.assert_called_once()
        self.usb.assert_not_called()

    def test_offline_status_needs_no_display_usb_or_kvm(self):
        self.assertEqual(run_cli('status', 'emulator', '--offline')[0], 1)
        self.image()
        self.avd()
        with patch('station.host_checks') as host:
            code, out, _ = run_cli('status', 'emulator', '--offline', '--json')
            self.assertEqual(code, 0)
            self.assertTrue(json.loads(out)['emulator']['ready'])
            host.assert_not_called()
        self.usb.assert_not_called()
        self.run.assert_not_called()

    def test_launch_requires_kvm_and_never_hands_off_usb_by_default(self):
        self.image()
        self.avd()
        with patch('station.host_checks', return_value={'kvm': False}):
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
            self.run.assert_not_called()
        with patch('station.host_checks', return_value={'kvm': True, 'display': True}):
            self.assertEqual(run_cli('emulator', 'start')[0], 0)
        self.usb.assert_not_called()
        self.assertNotIn('-usb-passthrough', self.run.call_args.args[0])
        self.assertNotIn('-wipe-data', self.run.call_args.args[0])

    def test_headless_kvm_and_software_rendering_without_a_desktop(self):
        self.image()
        self.avd()
        host = {'kvm': True, 'display': False, 'render_node': False}
        with patch('station.host_checks', return_value=host):
            self.assertEqual(run_cli('emulator', 'start')[0], 2)
            self.assertEqual(run_cli('emulator', 'start', '--headless', '--host-gpu')[0], 2)
            self.run.assert_not_called()
            self.assertEqual(run_cli('emulator', 'start', '--headless')[0], 0)
            command = self.run.call_args.args[0]
            for option in ('-no-window', '-no-audio', '-no-metrics', 'swiftshader'):
                self.assertIn(option, command)
            self.assertNotIn('-usb-passthrough', command)
            host['render_node'] = True
            self.assertEqual(run_cli('emulator', 'start', '--headless', '--host-gpu')[0], 0)
            self.assertEqual(self.run.call_args.args[0][-2:], ['-gpu', 'host'])
            host['kvm'] = False
            self.assertEqual(run_cli('emulator', 'start', '--headless')[0], 2)
        self.usb.assert_not_called()

    def test_headless_status_and_receiver_confirmation_are_independent(self):
        self.image()
        self.avd()
        host = {'kvm': True, 'display': False, 'render_node': False}
        with patch('station.host_checks', return_value=host):
            code, out, _ = run_cli('status', 'emulator', '--json')
            self.assertEqual(code, 0)
            self.assertTrue(json.loads(out)['emulator']['ready'])
            self.usb.reset_mock()
            with patch('station.sys.stdin.isatty', return_value=False):
                self.assertEqual(run_cli('emulator', 'start', '--headless', '--receiver')[0], 2)
            self.usb.assert_not_called()
            self.run.assert_not_called()

    def test_handoff_requires_explicit_confirmation_and_stable_selector(self):
        self.image()
        self.avd()
        self.enterContext(patch('station.host_checks', return_value={'kvm': True, 'display': True}))
        self.run.return_value.stdout = '-usb-passthrough vendorid=VID,productid=PID'
        with patch('builtins.input') as prompt:
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
            self.usb.assert_not_called()
            prompt.assert_not_called()
        self.run.return_value.stdout = '  -usb-passthrough vendorid=VID,productid=PID[,hostbus=BUS,hostport=PORT]\n'
        with patch('builtins.input', return_value=''):
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
        with patch('builtins.input', return_value='RECEIVER'):
            for change in (self.target._replace(address='8'), self.target._replace(selector='another socket')):
                self.usb.side_effect = [self.target, change]
                self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
            self.usb.side_effect = None
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 0)
        for call in self.run.call_args_list[:-1]:
            self.assertEqual(call.args[0][1:], ['-help-usb-passthrough'])
        self.assertEqual(self.run.call_args.args[0][-2:], ['-usb-passthrough', self.target.selector])

    def adb(self):
        adb = station.android_home() / 'sdk/platform-tools/adb'
        adb.parent.mkdir(parents=True)
        adb.touch(mode=0o755)
        return adb

    def test_check_pins_adb_to_the_luna_guest_and_redacts_other_devices(self):
        adb = self.adb()
        self.run.return_value.stdout = 'Another_AVD\nOK\n'
        self.assertEqual(run_cli('emulator', 'check')[0], 2)
        self.run.assert_called_once()
        for host, matches, expected in ((True, 1, 0), (False, 1, 1), (True, 0, 1), (True, 2, 1)):
            output = ['Luna_API_36\nOK', '1', 'feature:android.hardware.usb.host' if host else '',
                      'private usb information\n  host_manager={\n' +
                      '    devices={\n      vendor_id=10374\n      product_id=89\n    }\n' * matches + '  }\n']
            self.run.side_effect = [subprocess.CompletedProcess([], 0, text) for text in output]
            code, out, err = run_cli('emulator', 'check')
            self.assertEqual(code, expected)
            self.assertNotIn('private', out + err)
            if not host:
                self.assertIn('OTG phone', out)
                self.assertEqual(self.run.call_args.args[0][-3:], ['pm', 'list', 'features'])
        for call in self.run.call_args_list:
            self.assertEqual(call.args[0][:3], [adb, '-s', 'emulator-5560'])

    def test_guest_usb_counts_only_complete_current_device_pairs(self):
        current = '    devices={\n      vendor_id=10374\n      product_id=89\n    }\n'
        history = current.replace('devices=', 'connections=')
        other = current.replace('=89', '=90') + current.replace('=10374', '=999')
        prefix = current + '  host_manager={\n' + other + history
        self.assertEqual(station.attached_xiaos(prefix + '  }\n' + current), 0)
        self.assertEqual(station.attached_xiaos(prefix + current + '  }\n'), 1)
        for malformed in ('permission denied', '  host_manager={\n' + current, prefix):
            with self.assertRaises(station.Refuse):
                station.attached_xiaos(malformed)

    def debug_build(self):
        root = station.android_home().parent / 'checkout'
        self.enterContext(patch.dict(os.environ, LUNA_CHECKOUT=str(root), ANDROID_SERIAL='phone',
                                     ADB_SERVER_SOCKET='tcp:remote:5037', ANDROID_ADB_SERVER_PORT='7777'))
        apk = root / 'android/app/build/outputs/apk/debug/app-debug.apk'
        apk.parent.mkdir(parents=True)
        apk.write_bytes(b'local debug build')
        self.metadata = ("package: name='pl.lunatracker.app.debug' versionCode='4' versionName='0.4.0-debug'\n"
                         "application-debuggable\n"
                         "launchable-activity: name='pl.lunatracker.app.MainActivity'\n")
        return apk

    def replies(self, *outputs):
        self.run.reset_mock()
        self.run.side_effect = [subprocess.CompletedProcess([], 0, text, '') for text in outputs]

    def test_install_checks_debug_signature_variant_and_launcher_before_adb(self):
        apk = self.debug_build()
        self.adb()
        apk.unlink()
        self.assertEqual(run_cli('emulator', 'install')[0], 2)
        self.run.assert_not_called()
        apk.write_bytes(b'unverified')
        self.run.side_effect = subprocess.CalledProcessError(1, 'apksigner')
        self.assertEqual(run_cli('emulator', 'install')[0], 2)
        self.run.assert_called_once()
        for wrong in ('.debug', 'application-debuggable', 'MainActivity'):
            self.replies('', self.metadata.replace(wrong, ''))
            self.assertEqual(run_cli('emulator', 'install')[0], 2)
            self.assertEqual(self.run.call_count, 2)
        self.usb.assert_not_called()

    def test_install_only_updates_and_opens_verified_debug_build_on_booted_luna(self):
        source = self.debug_build()
        adb = self.adb()
        self.replies('', self.metadata, 'Luna_API_36\nOK', '1', 'Success\n', 'Luna_API_36\nOK', '1', 'Status: ok\n')
        self.assertEqual(run_cli('emulator', 'install')[0], 0)
        sign, badging, *guest = self.run.call_args_list
        apk = sign.args[0][-1]
        self.assertNotEqual(apk, source)
        self.assertFalse(apk.exists())
        self.assertEqual(sign.args[0][0].name, 'apksigner')
        self.assertEqual(sign.args[0][1], 'verify')
        self.assertEqual(badging.args[0][1:], ['dump', 'badging', apk])
        for call in guest:
            self.assertEqual(call.args[0][:3], [adb, '-s', 'emulator-5560'])
            for key in ('ANDROID_SERIAL', 'ADB_SERVER_SOCKET', 'ANDROID_ADB_SERVER_PORT'):
                self.assertNotIn(key, call.kwargs['env'])
        identity = [['emu', 'avd', 'name'], ['shell', 'getprop', 'sys.boot_completed']]
        self.assertEqual([call.args[0][3:] for call in guest], [
            *identity, ['install', '-r', apk], *identity,
            ['shell', 'am', 'start', '-W', '-n', 'pl.lunatracker.app.debug/pl.lunatracker.app.MainActivity'],
        ])
        self.usb.assert_not_called()

    def test_no_install_or_launch_on_wrong_guest_incomplete_boot_or_failed_update(self):
        self.debug_build()
        self.adb()
        name = 'Luna_API_36\nOK'
        for responses in (['private guest'], [name, '0'], [name, '1', 'Failure [private]'],
                          [name, '1', 'Success', 'private guest'], [name, '1', 'Success', name, '1', 'Error']):
            self.replies('', self.metadata, *responses)
            code, out, err = run_cli('emulator', 'install')
            self.assertEqual(code, 2)
            self.assertNotIn('private', out + err)
            self.assertEqual(self.run.call_count, 2 + len(responses))
        self.usb.assert_not_called()


class StationTests(unittest.TestCase):
    def test_offline_commands_and_duplicate_port_never_open_serial(self):
        with patch('probe.SerialInterface') as serial, patch('station.port_state', return_value=('ready', 10)):
            self.assertEqual(run_cli('profiles')[0], 0)
            self.assertEqual(json.loads(run_cli('preview', '--json')[1]), load('walk'))
            self.assertEqual(run_cli('ports')[0], 2)
            self.assertEqual(run_cli('inspect')[0], 2)
            self.assertEqual(run_cli('watch', 'tracker', '--seconds', '0')[0], 2)
            self.assertEqual(run_cli('watch', 'receiver', '--profile', '/missing/file')[0], 2)
            serial.assert_not_called()

    def test_write_refused_without_operator(self):
        with patch('station.sys.stdin.isatty', return_value=False), patch('pair.commission') as op:
            for name in ('stage', 'arm', 'test'):
                self.assertEqual(run_cli(name)[0], 2)
            op.assert_not_called()

    def test_one_missing_board_and_snapshot_redaction(self):
        radio = fake(101)
        radio.getMyNodeInfo = lambda: {'position': {'latitudeI': 521234567, 'longitudeI': 191234567,
                                                     'locationSource': 'LOC_INTERNAL', 'time': 100}}

        @contextmanager
        def connect(_):
            print('not for terminal')
            yield radio

        with patch('station.port_state', side_effect=[('ready', 1), ('missing', None)]), patch('probe.connect', connect):
            code, out, err = run_cli('status', '--json')
        self.assertEqual(code, 1)
        data = json.loads(out)
        self.assertEqual(data['receiver']['state'], 'missing')
        self.assertEqual(data['tracker']['position']['age_source'], 'time')
        self.assertEqual(data['tracker']['primary'], 'factory')
        for secret in ('not for terminal', '521234567', '191234567'):
            self.assertNotIn(secret, out + err)
        radio.localNode.beginSettingsTransaction.assert_not_called()

    def test_errors_never_dump_device_data(self):
        with patch('station.port_state', return_value=('ready', 1)), patch('probe.connect', side_effect=ValueError('hidden packet')):
            code, out, err = run_cli('status', 'tracker')
        self.assertEqual(code, 1)
        self.assertNotIn('hidden packet', out + err)

    def test_inspect_validates_but_never_generates_a_key(self):
        radios = [fake(101), fake(202)]
        with patch('pair.report'), patch('pair.secrets.token_bytes') as random_key:
            pair.run('inspect', radios, None)
            pair.primary(radios[0].localNode).name = 'unexpected'
            with self.assertRaises(Refuse):
                pair.run('inspect', radios, None)
            random_key.assert_not_called()

    def test_arm_requires_explicit_tx_off_on_staged_boards(self):
        radios = [fake(101), fake(202)]
        with patch('pair.report'), patch('pair.time.sleep'), patch('pair.confirm') as confirm:
            pair.run('stage', radios, load('walk'))
            radios[0].localNode.localConfig.lora.tx_enabled = True
            with self.assertRaises(Refuse):
                pair.run('arm', radios, load('walk'))
            self.assertEqual(confirm.call_count, 1)

    def test_receiver_monitor_checks_profile_primary_and_favorites(self):
        tx, rx = fake(101), fake(202)
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('walk'))
        with patch('pair.report'), patch('pair.time.sleep'), patch('pair.confirm'), patch('pair.exchange'):
            for phase in ('stage', 'arm', 'test'):
                pair.run(phase, [tx, rx], load('walk'))
        self.assertEqual(monitor.receiver_peer(rx, load('walk')), 101)
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('eco'))
        rx.nodesByNum[303] = {'isFavorite': True}
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('walk'))
        del rx.nodesByNum[303]
        pair.primary(rx.localNode).uplink_enabled = True
        with self.assertRaises(Refuse):
            monitor.receiver_peer(rx, load('walk'))

    def test_local_log_allowlist_and_timestamp_instead_of_node_time(self):
        line = 'Publish pos@65:2, hasVal=1, Sats=9, GPSlock=1'
        self.assertEqual(monitor.publication('DEBUG [GPS] ' + line + '\x1b[0m'), (101, 9))
        self.assertIsNone(monitor.publication('chat: ' + line))
        self.assertIsNone(monitor.publication('GPS: ' + line + ' extra'))
        self.assertEqual(monitor.publication(line.replace('GPSlock=1', 'GPSlock=0')), (0, 9))
        self.assertEqual(monitor.publication(line.replace('hasVal=1', 'hasVal=0')), (0, 9))
        run = monitor.Run(None, 100)
        for stamp in (0, 90, 101, 101, 100, 220, 990):
            run.gps((stamp, 8), 224)
        self.assertEqual(run.summary(125, 225)['new_fixes'], 2)
        self.assertEqual(run.summary(125, 225)['last_fix_age_s'], 5)

    def test_receiver_separates_contact_measurement_and_displacement(self):
        run = monitor.Run(101, 100)
        first = position(1, 101)
        event = run.received(first, 2, 102)
        self.assertEqual(event['from_start_m'], 0)
        self.assertIsNone(run.received(first, 5, 105))
        run.received(position(2, 101), 62, 162)
        run.received(position(3, 0), 122, 222)
        run.received(position(4, 250, source=mesh_pb2.Position.LOC_MANUAL), 151, 251)
        last = run.received(position(5, 280, lat=520004500), 182, 282)
        self.assertEqual(last['from_start_m'], 50)
        self.assertEqual(last['fix_interval_s'], 179)
        ping = position(6, 290)
        ping.decoded.portnum = portnums_pb2.TELEMETRY_APP
        run.received(ping, 195, 295)
        result = run.summary(200, 300)
        self.assertEqual((result['radio_packets'], result['positions'], result['new_fixes']), (6, 5, 2))
        self.assertEqual((result['radio_silence_s'], result['last_fix_age_s']), (5, 20))
        self.assertEqual(result['longest_position_gap_s'], 60)
        self.assertEqual(result['longest_fix_interval_s'], 179)
        self.assertEqual((result['median_arrival_age_s'], result['p95_arrival_age_s']), (1.5, 2))
        self.assertNotIn('191234567', str((event, last, result)))
        self.assertNotIn('520004500', str((event, last, result)))

    def test_foreign_backlogged_or_missing_rf_metadata_ignored(self):
        run = monitor.Run(101, 100)
        for field, value in [('from', 202), ('channel', 1), ('via_mqtt', True), ('rx_rssi', 0), ('id', 0), ('rx_time', 90)]:
            raw = position(1, 100)
            setattr(raw, field, value)
            self.assertIsNone(run.received(raw, 1, 101))
        run.received(position(2, 105, lat=910000000), 6, 106)
        self.assertEqual(run.summary(7, 107)['new_fixes'], 0)
        self.assertEqual(run.summary(7, 107)['radio_packets'], 1)

    def test_lost_usb_never_yields_a_successful_summary(self):
        radio = fake(101)
        radio.stream = None
        with self.assertRaises(Refuse):
            monitor.watch(radio, 'tracker', load('walk'), 5, lambda *args: None)

    def test_probe_timestamp_precedence(self):
        result = probe.describe_position({'latitudeI': 10, 'longitudeI': 20, 'time': 155, 'timestamp': 100}, False, 160)
        self.assertEqual((result['age_source'], result['reported_age_s']), ('timestamp', 60))
