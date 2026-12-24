"""Offline Android delivery checks. No real signing keys, Git remotes or USB."""

import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

with patch.object(sys, 'path', [str(Path(__file__).resolve().parents[1] / 'android'), *sys.path]):
    import delivery


class QrTests(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.png = root / 'delivery/install.png'
        self.enterContext(patch('delivery.OUTPUT', self.png.parent))
        self.enterContext(patch.dict(os.environ, clear=True, GH_HOST='other.example'))
        self.out = self.enterContext(redirect_stdout(StringIO()))
        self.err = self.enterContext(redirect_stderr(StringIO()))
        self.run = self.enterContext(patch('delivery.subprocess.run'))
        self.encode = self.enterContext(patch('delivery.write_qr', side_effect=lambda url, path: path.write_text(url)))
        self.repo = {'full_name': 'Org/App', 'private': True, 'visibility': 'private'}
        self.apk = {'name': 'luna.apk', 'state': 'uploaded', 'size': 1000}
        self.checksum = {'name': 'luna.apk.sha256', 'state': 'uploaded', 'size': 75}
        self.latest = {'draft': False, 'prerelease': False, 'published_at': '2026-01-01T00:00:00Z',
                       'assets': [self.apk, self.checksum], 'body': 'secret'}

    def qr(self, *args):
        with patch.object(sys, 'argv', ['delivery.py', 'qr', *args]):
            delivery.main()

    def metadata(self, data):
        return subprocess.CompletedProcess([], 0, json.dumps(data).encode(), b'secret')

    def test_default_is_offline_without_android_or_gh(self):
        self.qr('--repo', 'org/app')
        self.run.assert_not_called()
        self.assertEqual(self.png.read_text(), 'https://github.com/org/app/releases/latest/download/luna.apk')
        self.assertIn('has not been checked', self.out.getvalue())

    def test_check_uses_only_github_metadata_for_the_normalized_origin(self):
        origin = subprocess.CompletedProcess([], 0, 'git@github.com:org/app.git/\n')
        self.run.side_effect = [origin, self.metadata(self.repo), self.metadata(self.latest)]
        self.qr('--check')
        gh = ['gh', 'api', '--hostname', 'github.com', '--method', 'GET']
        self.assertEqual([call.args[0] for call in self.run.call_args_list], [
            ['git', 'remote', 'get-url', 'origin'], gh + ['repos/org/app'], gh + ['repos/org/app/releases/latest']])
        for call in self.run.call_args_list[1:]:
            self.assertTrue(call.kwargs['capture_output'])
            self.assertEqual(call.kwargs['stdin'], subprocess.DEVNULL)
            self.assertGreater(call.kwargs['timeout'], 0)
        self.assertEqual(self.png.read_text(), 'https://github.com/org/app/releases/latest/download/luna.apk')
        self.assertIn('metadata only', self.out.getvalue())
        self.assertNotIn('secret', self.out.getvalue() + self.err.getvalue())

    def test_invalid_repo_or_origin_stops_before_gh(self):
        self.run.return_value = subprocess.CompletedProcess([], 0, 'https://secret@github.com/org/app')
        for args in (('--repo', 'org/app?secret'), ()):
            with self.assertRaises(SystemExit) as exc:
                self.qr('--check', *args)
            self.assertNotIn('secret', str(exc.exception))
        self.run.assert_called_once()
        self.assertEqual(self.run.call_args.args[0][0], 'git')
        self.encode.assert_not_called()
        self.assertFalse(self.png.parent.exists())

    def rejected(self, responses, hint):
        self.png.parent.mkdir(exist_ok=True)
        self.png.write_bytes(b'previous')
        self.run.side_effect = responses
        with self.assertRaisesRegex(SystemExit, hint) as exc:
            self.qr('--check', '--repo', 'org/app')
        self.assertNotIn('secret', str(exc.exception) + self.out.getvalue() + self.err.getvalue())
        self.encode.assert_not_called()
        self.assertEqual(self.png.read_bytes(), b'previous')

    def test_gh_failures_are_redacted_and_preserve_existing_qr(self):
        failed = subprocess.CompletedProcess([], 1, b'secret', b'secret')
        self.rejected([FileNotFoundError('secret')], 'GitHub CLI')
        self.rejected([failed], 'gh auth login')
        self.rejected([subprocess.TimeoutExpired('secret', 20)], 'access')
        self.rejected([subprocess.CompletedProcess([], 0, b'secret')], 'access')
        self.rejected([self.metadata(self.repo), failed], 'Latest')
        self.rejected([self.metadata(self.repo), self.metadata(['secret'])], 'Latest')

    def test_wrong_or_nonprivate_repository_stops_before_latest(self):
        for change in ({'full_name': 'secret/app'}, {'private': False}, {'visibility': 'internal'}):
            self.rejected([self.metadata(self.repo | change)], 'private GitHub')

    def test_latest_must_be_published_full_and_assets_complete(self):
        for change in ({'draft': True}, {'prerelease': True}, {'published_at': None}, {'draft': 0}):
            self.rejected([self.metadata(self.repo), self.metadata(self.latest | change)], 'published full')
        for assets, name in (([], 'luna.apk'), ([self.checksum], 'luna.apk'), ([self.apk], 'luna.apk.sha256'),
                             ([self.apk, self.checksum | {'size': 0}], 'luna.apk.sha256')):
            self.rejected([self.metadata(self.repo), self.metadata(self.latest | {'assets': assets})], name)
        for change in ({'name': 'luna.apk.zip'}, {'state': 'starter'}, {'size': 0}, {'size': True}, {'size': '1'}):
            assets = [self.apk | change, self.checksum]
            self.rejected([self.metadata(self.repo), self.metadata(self.latest | {'assets': assets})], 'luna.apk')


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
