"""Offline Android delivery checks. No real signing keys, Git remotes or USB."""

import os
import stat
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

with patch.object(sys, 'path', [str(Path(__file__).resolve().parents[1] / 'android'), *sys.path]):
    import delivery


class DeliveryTests(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.dict(os.environ, XDG_DATA_HOME=str(root), JAVA_HOME='/test/jdk'))
        self.enterContext(redirect_stdout(StringIO()))
        self.key = root / 'luna-tracker/release.p12'
        self.run = self.enterContext(patch('delivery.subprocess.run'))

    def test_auto_url_is_the_same_for_all_supported_origins(self):
        url = 'https://github.com/org/luna-tracker/releases/latest/download/luna.apk'
        self.assertEqual(delivery.download_url('org/luna-tracker'), url)
        self.run.assert_not_called()
        for prefix in ('git@github.com:', 'ssh://git@github.com/', 'https://github.com/'):
            self.run.return_value = subprocess.CompletedProcess([], 0, prefix + 'org/luna-tracker.git\n')
            self.assertEqual(delivery.download_url(), url)
            self.assertEqual(self.run.call_args.args[0], ['git', 'remote', 'get-url', 'origin'])

    def test_never_echo_or_encode_an_invalid_origin(self):
        for origin in ('https://private@example.com/org/app', 'git@github.com:org/app?private',
                       'git@github.com:org/../private', 'file:///private', 'https://github.com/private/..'):
            self.run.return_value = subprocess.CompletedProcess([], 0, origin)
            with self.assertRaises(SystemExit) as exc:
                delivery.download_url()
            self.assertNotIn('private', str(exc.exception))

    def test_signing_requires_terminal_and_explicit_confirmation(self):
        with patch('delivery.sys.stdin.isatty', return_value=False), self.assertRaises(SystemExit):
            delivery.setup_signing()
        with patch('delivery.require_terminal'), patch('builtins.input', return_value=''), self.assertRaises(SystemExit):
            delivery.setup_signing()
        self.run.assert_not_called()
        self.assertFalse(self.key.parent.exists())

    def test_no_overwrite_or_key_under_checkout(self):
        with self.assertRaises(SystemExit):
            delivery.key_path(Path(delivery.__file__).resolve().with_name('release.p12'))
        self.key.parent.mkdir()
        self.key.symlink_to('absent')
        with self.assertRaises(SystemExit):
            delivery.setup_signing()
        self.assertTrue(self.key.is_symlink())
        self.run.assert_not_called()

    def test_new_private_key_or_nothing(self):
        self.enterContext(patch('delivery.require_terminal'))
        self.enterContext(patch('builtins.input', return_value='CREATE'))

        def generate(command, *, check, umask):
            self.assertTrue(check)
            self.assertEqual(umask, 0o077)
            self.assertNotIn('-storepass', command)
            self.assertEqual(command[command.index('-alias') + 1], 'luna')
            Path(command[command.index('-keystore') + 1]).write_bytes(b'fixture')

        self.run.side_effect = subprocess.CalledProcessError(1, 'keytool')
        with self.assertRaises(subprocess.CalledProcessError):
            delivery.setup_signing()
        self.assertFalse(self.key.exists())
        self.run.side_effect = generate
        delivery.setup_signing()
        self.assertEqual(stat.S_IMODE(self.key.stat().st_mode), 0o600)
        with self.assertRaises(SystemExit):
            delivery.setup_signing()
        self.assertEqual(self.run.call_count, 2)
        self.assertEqual(self.key.read_bytes(), b'fixture')

    def test_install_checks_file_and_signature_before_adb(self):
        output = self.key.parent
        output.mkdir()
        (output / 'luna.apk').write_bytes(b'local apk')
        (output / 'luna.apk.sha256').write_text('different  luna.apk\n')
        self.enterContext(patch('delivery.OUTPUT', output))
        self.enterContext(patch('delivery.sys.stdin.isatty', return_value=True))
        self.enterContext(patch('delivery.sys.stdout.isatty', return_value=True))
        with patch('delivery.verify', return_value='digest') as verify, self.assertRaisesRegex(SystemExit, 'checksum'):
            delivery.install(Path('/sdk/build-tools'))
        self.assertFalse(verify.call_args.args[2])
        self.run.assert_not_called()

    def test_install_confirms_one_usb_phone_and_preserves_data(self):
        def output(text):
            return subprocess.CompletedProcess([], 0, text, '')

        self.run.side_effect = [output(value) for value in (
            'private-id', 'SM-S921B', 'private-id', 'Performing Streamed Install\nSuccess\n', 'Status: ok\n')]
        with patch('builtins.input', return_value='INSTALL'), patch.dict(os.environ, ANDROID_SERIAL='emulator-5560'):
            delivery.install_usb('adb', 'luna.apk')
        commands = [call.args[0] for call in self.run.call_args_list]
        self.assertEqual(commands[0], ['adb', '-d', 'get-serialno'])
        self.assertEqual(commands[2], commands[0])
        self.assertEqual(commands[3], ['adb', '-s', 'private-id', 'install', '-r', 'luna.apk'])
        self.assertEqual(commands[4][-1], 'pl.lunatracker.app/.MainActivity')
        self.assertNotIn('ANDROID_SERIAL', self.run.call_args.kwargs['env'])
        self.assertNotIn('private-id', sys.stdout.getvalue())

    def test_no_install_if_phone_changes_or_user_cancels(self):
        for answer, calls in (('', 2), ('INSTALL', 3)):
            self.run.reset_mock()
            self.run.side_effect = [subprocess.CompletedProcess([], 0, v, '') for v in ('one', 'SM-S921B', 'two')]
            with patch('builtins.input', return_value=answer), self.assertRaises(SystemExit):
                delivery.install_usb('adb', 'luna.apk')
            self.assertEqual(self.run.call_count, calls)

    def test_adb_failure_is_redacted_and_does_not_uninstall(self):
        for reason in ('unauthorized', 'more than one device', 'no permissions', 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'):
            self.run.reset_mock()
            self.run.return_value = subprocess.CompletedProcess([], 1, '', f'private-id {reason}')
            with self.assertRaises(SystemExit) as exc:
                delivery.install_usb('adb', 'luna.apk')
            self.assertNotIn('private-id', str(exc.exception))
            self.run.assert_called_once()
