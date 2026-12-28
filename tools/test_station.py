"""Offline acceptance checks for the exact CLI shipped in the Nix app."""

import io
import json
import os
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import station


def run_cli(*args):
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err), patch('station.logging.disable'):
        code = station.main(list(args))
    return code, out.getvalue(), err.getvalue()


class AndroidSetupTests(unittest.TestCase):
    def setUp(self):
        folder = self.enterContext(tempfile.TemporaryDirectory())
        self.home = Path(folder) / 'luna-tracker/android'
        self.enterContext(patch.dict(os.environ, XDG_STATE_HOME=folder, LUNA_FLAKE='/nix/store/test-source'))
        self.enterContext(patch('station.platform.machine', return_value='x86_64'))
        self.enterContext(patch('station.sys.stdin.isatty', return_value=True))
        self.build = self.enterContext(patch('station.subprocess.run'))
        for name in ('usb_setup.discover', 'station.ports', 'probe.StationPort'):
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
        self.target = station.usb_setup.ReceiverUSB('vendorid=0x303a,productid=0x1001,hostbus=3,hostport=2', '7')
        self.usb = self.enterContext(patch('usb_setup.receiver_usb', return_value=self.target))
        self.run = self.enterContext(patch('station.subprocess.run'))
        self.run.return_value.returncode = 0
        self.env = station.emulator_env()
        for name in ('usb_setup.discover', 'station.ports', 'probe.StationPort'):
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
        self.enterContext(patch('pair.require_console'))
        opened = self.enterContext(patch('probe.connect'))
        identify = self.enterContext(patch('probe.require_receiver'))
        self.run.return_value.stdout = '-usb-passthrough vendorid=VID,productid=PID'
        with patch('builtins.input') as prompt:
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
            self.usb.assert_not_called()
            prompt.assert_not_called()
        self.run.return_value.stdout = '  -usb-passthrough vendorid=VID,productid=PID[,hostbus=BUS,hostport=PORT]\n'
        with patch('builtins.input', return_value=''):
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
        opened.assert_not_called()
        with patch('builtins.input', return_value='RECEIVER'):
            identify.side_effect = station.Refuse('wrong role')
            self.assertEqual(run_cli('emulator', 'start', '--receiver')[0], 2)
            opened.assert_called_once_with(station.PORTS['receiver'])
            identify.side_effect = None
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
                      '    devices={\n      vendor_id=12346\n      product_id=4097\n    }\n' * matches + '  }\n']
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
        current = '    devices={\n      vendor_id=12346\n      product_id=4097\n    }\n'
        history = current.replace('devices=', 'connections=')
        other = current.replace('=4097', '=90') + current.replace('=12346', '=999')
        prefix = current + '  host_manager={\n' + other + history
        self.assertEqual(station.attached_candidates(prefix + '  }\n' + current), 0)
        self.assertEqual(station.attached_candidates(prefix + current + '  }\n'), 1)
        for malformed in ('permission denied', '  host_manager={\n' + current, prefix):
            with self.assertRaises(station.Refuse):
                station.attached_candidates(malformed)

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
        self.run.side_effect = [subprocess.CompletedProcess([], 1 if text is None else 0, text or '', '') for text in outputs]

    def auto_run(self, *, running=False):
        self.debug_build()
        self.adb()
        self.console = self.enterContext(patch('station.socket.create_connection'))
        self.launch = self.enterContext(patch('station.subprocess.Popen'))
        self.sleep = self.enterContext(patch('station.time.sleep'))
        self.launch.return_value.poll.return_value = None
        if not running:
            self.console.side_effect = ConnectionRefusedError
            self.image()
            self.avd()
            self.enterContext(patch('station.host_checks', return_value={'kvm': True, 'display': True}))
        self.addCleanup(self.usb.assert_not_called)

    def test_one_command_builds_starts_and_waits_for_a_verified_guest(self):
        self.auto_run()
        name = 'Luna_API_36\nOK'
        self.replies('', '', self.metadata, None, name, '0', name, '1', 'Success', name, '1', 'Status: ok')
        self.assertEqual(run_cli('emulator')[0], 0)
        build, sign, badging, *guest = self.run.call_args_list
        self.assertIn(':app:assembleDebug', build.args[0])
        self.assertNotIn('--offline', build.args[0])
        self.assertEqual(build.kwargs['cwd'], Path(os.environ['LUNA_CHECKOUT']) / 'android')
        self.assertEqual(sign.args[0][1], 'verify')
        self.assertEqual(badging.args[0][1:3], ['dump', 'badging'])
        self.console.assert_called_once_with(('127.0.0.1', 5560), timeout=2)
        self.launch.assert_called_once()
        command = self.launch.call_args.args[0]
        self.assertEqual(command[1:5], ['-avd', 'Luna_API_36', '-port', '5560'])
        for option in ('-wipe-data', '-no-window', '-usb-passthrough'):
            self.assertNotIn(option, command)
        self.assertTrue(self.launch.call_args.kwargs['start_new_session'])
        self.assertNotIn('ADB_SERVER_SOCKET', self.launch.call_args.kwargs['env'])
        self.assertEqual(self.sleep.call_count, 2)
        self.assertTrue(all(c.args[0][1:3] == ['-s', 'emulator-5560'] for c in guest))
        self.assertEqual([c.args[0][3] for c in guest],
                         ['emu', 'emu', 'shell', 'emu', 'shell', 'install', 'emu', 'shell', 'shell'])
        self.assertEqual(guest[-1].args[0][4:6], ['am', 'start'])

    def test_one_command_reuses_guest_without_starting_another_or_requiring_display(self):
        self.auto_run(running=True)
        name = 'Luna_API_36\nOK'
        self.replies('', '', self.metadata, name, '1', 'Success', name, '1', 'Status: ok')
        self.assertEqual(run_cli('emulator', '--offline')[0], 0)
        self.assertIn('--offline', self.run.call_args_list[0].args[0])
        self.launch.assert_not_called()
        self.sleep.assert_not_called()

    def test_one_command_does_not_fall_back_to_stale_build_or_wrong_guest(self):
        self.auto_run(running=True)
        self.run.side_effect = subprocess.CalledProcessError(1, 'gradlew')
        self.assertEqual(run_cli('emulator')[0], 2)
        self.run.assert_called_once()
        self.replies('', '', 'invalid package')
        self.assertEqual(run_cli('emulator')[0], 2)
        self.console.assert_not_called()
        self.replies('', '', self.metadata, 'private guest')
        code, out, err = run_cli('emulator')
        self.assertEqual(code, 2)
        self.assertNotIn('private', out + err)
        self.assertEqual(self.run.call_count, 4)
        self.launch.assert_not_called()
        self.sleep.assert_not_called()

    def test_one_command_stops_on_early_exit_or_boot_timeout(self):
        self.auto_run()
        self.launch.return_value.poll.return_value = 1
        self.replies('', '', self.metadata)
        code, _, err = run_cli('emulator')
        self.assertEqual(code, 2)
        self.assertIn('luna emulator start', err)
        self.assertEqual(self.run.call_count, 3)
        self.launch.return_value.poll.return_value = None
        self.replies('', '', self.metadata, 'Luna_API_36', '0')
        with patch('station.time.monotonic', side_effect=[0, 1, 181]):
            code, _, err = run_cli('emulator')
        self.assertEqual(code, 2)
        self.assertIn('Timed out', err)
        self.assertEqual(self.run.call_count, 5)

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
    def setUp(self):
        serial = self.enterContext(patch('probe.StationPort', side_effect=AssertionError('unexpected serial open')))
        self.addCleanup(serial.assert_not_called)

    def test_duplicates_invalid_duration_and_offline_profiles_never_open_serial(self):
        with patch('station.port_state', return_value=('ready', 10)):
            self.assertEqual(json.loads(run_cli('profiles', '--json')[1]), {'active': 1, 'walk': 10, 'eco': 300})
            self.assertEqual(run_cli('ports')[0], 2)
            self.assertEqual(run_cli('inspect')[0], 2)
            self.assertEqual(run_cli('watch', 'receiver', '--seconds', '0')[0], 2)
            self.assertEqual(run_cli('watch', 'receiver', '--seconds', '86401')[0], 2)
            self.assertEqual(run_cli('status', 'tracker', '--tracker', 'tcp://untrusted')[0], 2)

    def test_writes_use_fixed_aliases_and_named_profiles_only(self):
        with patch('station.ports') as ports:
            for args in (('stage', '--tracker', '/dev/ttyACM0'), ('arm', '--receiver', '/dev/ttyACM1'),
                         ('profile', 'set', '/tmp/profile'), ('profile', 'set', 'M200:800:7'),
                         ('profile', 'set', '200:800:7'), ('watch', 'tracker')):
                with self.assertRaises(SystemExit):
                    run_cli(*args)
            ports.assert_not_called()

    def test_ota_rejects_overrides_and_does_not_repeat_invalid_arguments(self):
        with patch('station.logging.disable'), patch('station.ports') as ports, redirect_stderr(io.StringIO()) as err:
            for args in ((), ('both',), ('tracker', '--tracker', '/dev/ttyACM0'), ('receiver', '--json'),
                         ('tracker', '--password', 'private'), ('tracker', 'private'), ('private',)):
                with self.assertRaises(SystemExit):
                    station.main(['ota-password', *args])
            self.assertNotIn('private', err.getvalue())
            ports.assert_not_called()

    def test_changes_require_konsole_and_interactive_streams_before_usb(self):
        with patch.dict(os.environ, KONSOLE_VERSION='', KONSOLE_DBUS_SERVICE=''), patch('station.ports') as ports:
            with patch('station.sys.stdin.isatty', return_value=False):
                for args in (('stage',), ('arm',), ('profile', 'get'), ('profile', 'set', 'active'),
                             ('ota-password', 'receiver')):
                    self.assertEqual(run_cli(*args)[0], 2)
            with patch('station.sys.stdin.isatty', return_value=True):
                self.assertEqual(run_cli('stage')[0], 2)  # redirected output
            ports.assert_not_called()
            with patch('sys.stdin.isatty', return_value=True), patch('sys.stdout.isatty', return_value=True), \
                    patch('sys.stderr.isatty', return_value=True):
                with self.assertRaises(station.Refuse):
                    station.pair.require_console()
                with patch.dict(os.environ, KONSOLE_VERSION='test'):
                    station.pair.require_console()
