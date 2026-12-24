"""Offline Android delivery checks. No real signing keys, Git remotes or USB."""

import hashlib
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
from unittest.mock import Mock, patch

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
        self.api = self.enterContext(patch('delivery.http.client.HTTPSConnection'))
        self.connection = self.api.return_value
        self.repo = {'full_name': 'Org/App', 'private': False, 'visibility': 'public'}
        self.apk = {'name': 'luna.apk', 'state': 'uploaded', 'size': 1000}
        self.checksum = {'name': 'luna.apk.sha256', 'state': 'uploaded', 'size': 75}
        self.latest = {'draft': False, 'prerelease': False, 'published_at': '2026-01-01T00:00:00Z',
                       'assets': [self.apk, self.checksum], 'body': 'secret'}

    def qr(self, *args):
        with patch.object(sys, 'argv', ['delivery.py', 'qr', *args]):
            delivery.main()

    def metadata(self, data):
        response = Mock(status=200)
        response.read.return_value = json.dumps(data).encode()
        return response

    def test_default_is_offline_without_android_or_gh(self):
        self.qr('--repo', 'org/app')
        self.run.assert_not_called()
        self.api.assert_not_called()
        self.assertEqual(self.png.read_text(), 'https://github.com/org/app/releases/latest/download/luna.apk')
        self.assertIn('has not been checked', self.out.getvalue())

    def test_check_uses_only_github_metadata_for_the_normalized_origin(self):
        origin = subprocess.CompletedProcess([], 0, 'git@github.com:org/app.git/\n')
        self.run.return_value = origin
        self.connection.getresponse.side_effect = [self.metadata(self.repo), self.metadata(self.latest)]
        self.qr('--check')
        self.run.assert_called_once()
        self.assertEqual(self.run.call_args.args[0], ['git', 'remote', 'get-url', 'origin'])
        for call in self.api.call_args_list:
            self.assertEqual(call.args, ('api.github.com',))
            self.assertGreater(call.kwargs['timeout'], 0)
        requests = self.connection.request.call_args_list
        self.assertEqual([call.args for call in requests], [
            ('GET', '/repos/org/app'), ('GET', '/repos/org/app/releases/latest')])
        for call in requests:
            self.assertEqual(set(call.kwargs['headers']), {'User-Agent', 'Accept'})
        self.assertEqual(self.connection.close.call_count, 2)
        self.assertEqual(self.png.read_text(), 'https://github.com/org/app/releases/latest/download/luna.apk')
        self.assertIn('metadata only', self.out.getvalue())
        self.assertNotIn('secret', self.out.getvalue() + self.err.getvalue())

    def test_invalid_repo_or_origin_stops_before_network(self):
        self.run.return_value = subprocess.CompletedProcess([], 0, 'https://secret@github.com/org/app')
        for args in (('--repo', 'org/app?secret'), ()):
            with self.assertRaises(SystemExit) as exc:
                self.qr('--check', *args)
            self.assertNotIn('secret', str(exc.exception))
        self.run.assert_called_once()
        self.assertEqual(self.run.call_args.args[0][0], 'git')
        self.encode.assert_not_called()
        self.api.assert_not_called()
        self.assertFalse(self.png.parent.exists())

    def rejected(self, responses, hint):
        self.png.parent.mkdir(exist_ok=True)
        self.png.write_bytes(b'previous')
        self.connection.getresponse.side_effect = responses
        with self.assertRaisesRegex(SystemExit, hint) as exc:
            self.qr('--check', '--repo', 'org/app')
        self.assertNotIn('secret', str(exc.exception) + self.out.getvalue() + self.err.getvalue())
        self.encode.assert_not_called()
        self.assertEqual(self.png.read_bytes(), b'previous')

    def test_api_errors_preserve_existing_qr_and_distinguish_404_causes(self):
        self.rejected([Mock(status=404)], 'visibility.*404')
        self.rejected([self.metadata(self.repo), Mock(status=404)], 'Latest.*404')
        for status in (403, 429):
            self.rejected([Mock(status=status)], 'rate-limited')
        self.rejected([TimeoutError('secret')], 'public repository')
        for invalid in (b'secret', b' ' * (512 * 1024) + b'{}'):
            response = Mock(status=200)
            response.read.return_value = invalid
            self.rejected([response], 'public repository')
            response.read.assert_called_once_with(512 * 1024 + 1)
        self.rejected([self.metadata(self.repo), self.metadata(['secret'])], 'Latest')

    def test_wrong_or_nonpublic_repository_stops_before_latest(self):
        for change in ({'full_name': 'secret/app'}, {'private': True}, {'visibility': 'internal'}):
            self.rejected([self.metadata(self.repo | change)], 'public GitHub')

    def test_latest_must_be_published_full_and_assets_complete(self):
        for change in ({'draft': True}, {'prerelease': True}, {'published_at': None}, {'draft': 0}):
            self.rejected([self.metadata(self.repo), self.metadata(self.latest | change)], 'published full')
        for assets, name in (([], 'luna.apk'), ([self.checksum], 'luna.apk'), ([self.apk], 'luna.apk.sha256'),
                             ([self.apk, self.checksum | {'size': 0}], 'luna.apk.sha256')):
            self.rejected([self.metadata(self.repo), self.metadata(self.latest | {'assets': assets})], name)
        for change in ({'name': 'luna.apk.zip'}, {'state': 'starter'}, {'size': 0}, {'size': True}, {'size': '1'}):
            assets = [self.apk | change, self.checksum]
            self.rejected([self.metadata(self.repo), self.metadata(self.latest | {'assets': assets})], 'luna.apk')


class ReleaseTests(unittest.TestCase):
    tools = Path('/sdk/build-tools')
    url = 'https://github.com/org/app/releases/latest/download/luna.apk'

    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.output = root / 'delivery'
        self.unsigned = root / 'unsigned.apk'
        self.unsigned.write_bytes(b'unsigned')
        self.enterContext(patch('delivery.OUTPUT', self.output))
        self.enterContext(redirect_stdout(StringIO()))
        self.run = self.enterContext(patch('delivery.subprocess.run', side_effect=self.apksigner))
        self.badging = self.enterContext(patch('delivery.subprocess.check_output'))
        self.encode = self.enterContext(patch('delivery.write_qr', side_effect=lambda url, path: path.write_text(url)))

    def apksigner(self, command, *, check):
        self.assertTrue(check)
        self.assertEqual(command[0], self.tools / 'apksigner')
        if command[1] == 'sign':
            self.assertEqual(command[-1], self.unsigned)
            self.signed = command[command.index('--out') + 1]
            self.signed.write_bytes(b'signed apk')
        else:
            self.assertEqual(command[1:], ['verify', '--verbose', self.signed])

    def release(self, code='27', name='0.3.1+4', package='pl.lunatracker.app', extra=''):
        self.badging.return_value = (
            f"package: name='{package}' versionCode='{code}' versionName='{name}' compileSdkVersion='36'\n"
            "launchable-activity: name='pl.lunatracker.app.MainActivity'\n" + extra)
        delivery.release(self.tools, self.unsigned, self.url, Path('unused'))

    def test_manifest_and_checksum_describe_the_verified_signed_apk(self):
        self.release()
        self.assertEqual(self.run.call_count, 2)
        self.badging.assert_called_once_with([self.tools / 'aapt2', 'dump', 'badging', self.signed], text=True)
        self.assertEqual((self.output / 'luna.apk').read_bytes(), b'signed apk')
        digest = hashlib.sha256(b'signed apk').hexdigest()
        self.assertEqual(json.loads((self.output / 'luna-update.json').read_text()),
                         {'versionCode': 27, 'versionName': '0.3.1+4', 'sha256': digest})
        self.assertEqual((self.output / 'luna.apk.sha256').read_text(), f'{digest}  luna.apk\n')
        self.assertEqual((self.output / 'install.png').read_text(), self.url)

    def test_version_limits_are_inclusive(self):
        for code, name in ((1, 'a'), (2100000000, 'aB0.+_-' + 'z' * 57)):
            self.release(code, name)
            update = json.loads((self.output / 'luna-update.json').read_text())
            self.assertEqual((update['versionCode'], update['versionName']), (code, name))

    def test_invalid_signed_badging_cannot_replace_a_release(self):
        self.output.mkdir()
        manifest = self.output / 'luna-update.json'
        manifest.write_bytes(b'previous')
        for change in (
            {'package': 'pl.lunatracker.app.debug'}, {'extra': 'application-debuggable\n'},
            {'package': 'other', 'extra': "package: name='pl.lunatracker.app' versionCode='1' versionName='x'\n"},
            {'code': '0'}, {'code': '-1'}, {'code': '2100000001'}, {'code': '1+2'}, {'code': ''},
            {'name': ''}, {'name': 'a' * 65}, {'name': 'a b'}, {'name': 'ł'}, {'name': '$(secret)'},
            {'name': "ok' versionName='secret"},
        ):
            with self.subTest(change=change):
                with self.assertRaises(SystemExit) as exc:
                    self.release(**change)
                self.assertNotIn('secret', str(exc.exception) + sys.stdout.getvalue())
        self.encode.assert_not_called()
        self.assertEqual(list(self.output.iterdir()), [manifest])
        self.assertEqual(manifest.read_bytes(), b'previous')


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
        verify = self.enterContext(patch('delivery.verify', return_value={'sha256': 'digest'}))
        with self.assertRaisesRegex(SystemExit, 'checksum'):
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
