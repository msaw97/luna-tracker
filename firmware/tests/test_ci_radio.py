"""Exercise the CI hand-off offline, without GitHub, credentials or hardware."""

import io
import json
import sys
import tempfile
import unittest
import zipfile
from hashlib import sha256
from pathlib import Path
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import approve_release as signer
import ci_radio as ci

if __package__:
    from . import test_factory_package as fixtures
else:
    import test_factory_package as fixtures

COMMIT = 'a' * 40
SOURCE = 'b' * 64
RUN = {'repository': {'full_name': ci.REPO}, 'head_repository': {'full_name': ci.REPO},
       'head_sha': COMMIT, 'head_branch': 'main', 'event': 'push', 'conclusion': 'success',
       'status': 'completed', 'path': '.github/workflows/android.yml', 'run_attempt': 2}


def archive(point, **extra):
    data = io.BytesIO()
    entries = {'luna-link.bin': fixtures.image(point=point), 'sdkconfig': fixtures.CONFIG,
               'bootloader/bootloader.bin': fixtures.image(boot=True),
               'partition_table/partition-table.bin': fixtures.partition_table(),
               'ota_data_initial.bin': ci.factory.BLANK_OTA, **extra}
    with zipfile.ZipFile(data, 'w') as z:
        for name, value in entries.items():
            z.writestr(name, value)
    return data.getvalue()


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.point = ci.ota.public_bytes(self.key.public_key())
        self.data = archive(self.point)
        self.package = signer.validated_package(self.data, 42, self.point)
        self.approval = signer.sign(self.package, 42, COMMIT, SOURCE, self.key)

    def test_exact_approved_package_reaches_gradle(self):
        def download(*args):
            self.assertEqual(args[:3], ('release', 'download', 'radio-42'))
            directory = Path(args[args.index('--dir') + 1])
            (directory / ci.IMAGE).write_bytes(self.package)
            (directory / ci.APPROVAL).write_bytes(self.approval)

        pin = sha256(self.package).hexdigest()
        with (patch.object(ci, 'gh', download), patch.object(ci, 'owner_point', return_value=self.point),
              patch.object(ci, 'source_id', return_value=SOURCE) as source,
              patch.object(ci, 'latest_number', return_value=42)):
            out = self.root / 'radio'
            self.assertEqual(ci.plan(out, ''), ('ready', 42, pin))
            self.assertEqual((out / ci.IMAGE).read_bytes(), self.package)
            metadata = dict(line.split('=') for line in (out / 'release.properties').read_text().splitlines())
            self.assertEqual(metadata['factorySha256'], pin)
            self.assertEqual(metadata['build'], '42')
            binary = bytes.fromhex(metadata['otaHeader']) + fixtures.image(point=self.point)
            self.assertEqual(ci.ota.verify_package(binary, self.point), 42)
            source.return_value = 'c' * 64
            self.assertEqual(ci.plan(self.root / 'new', ''), ('pending', 43, ''))
            self.assertEqual(ci.plan(self.root / 'skip', '45'), ('pending', 45, ''))

    def test_first_run_never_releases_bootstrap(self):
        with patch.object(ci, 'latest_number', return_value=1):
            self.assertEqual(ci.plan(self.root, '')[:2], ('pending', 2))
        with patch.object(ci, 'api', return_value=b'radio-9\nandroid-100\nradio-11\nradio-2\n'):
            self.assertEqual(ci.latest_number(), 11)
        for bad in ['0', '41', '42', '-1', '043', '2147483648', '43\nstatus=ready']:
            with self.assertRaises(ValueError):
                ci.next_number(42, bad)

    def test_approval_binds_bootloader_owner_source_commit_and_build(self):
        tampered = bytearray(self.package)
        tampered[ci.factory.HEADER.size + 1] ^= 1
        for package, number, owner in [(tampered, 42, self.point), (self.package, 43, self.point),
                                       (self.package, 42, fixtures.POINT)]:
            with self.assertRaises(ValueError):
                ci.verify_release(package, self.approval, number, owner)
        for key, changed in [('commit', 'e' * 40), ('source', 'f' * 64), ('otaHeader', '00' * 112)]:
            modified = json.loads(self.approval)
            modified[key] = changed
            with self.assertRaises(ValueError):
                ci.verify_release(self.package, json.dumps(modified), 42, self.point)

    def test_candidate_rejects_wrong_build_owner_configuration_or_extra_files(self):
        for data, number, point in [(self.data, 41, self.point), (self.data, 42, fixtures.POINT),
                                    (archive(self.point, sdkconfig=b'bad'), 42, self.point),
                                    (archive(self.point, **{'../other': b'bad'}), 42, self.point)]:
            with self.assertRaises(ValueError):
                signer.validated_package(data, number, point)

    def test_only_successful_reviewed_main_run(self):
        signer.check_run(RUN, COMMIT)
        signer.check_run({**RUN, 'event': 'workflow_dispatch'}, COMMIT)
        for field, value in [('event', 'pull_request'), ('head_branch', 'other'), ('head_sha', 'e' * 40),
                             ('path', 'other.yml'), ('head_repository', {'full_name': 'fork/project'}),
                             ('conclusion', 'failure'), ('status', 'queued')]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                signer.check_run({**RUN, field: value}, COMMIT)

    def test_artifact_must_match_attempt_digest_and_version(self):
        artifact = {'name': 'radio-candidate-42-2', 'id': 27, 'expired': False, 'size_in_bytes': len(self.data),
                    'digest': 'sha256:' + sha256(self.data).hexdigest()}

        def fetch(last, **changes):
            pages = [json.dumps(RUN), json.dumps({'artifacts': [{**artifact, **changes}]}), self.data]
            with patch.object(signer, 'api', side_effect=pages), patch.object(ci, 'latest_number', return_value=last):
                return signer.fetch_candidate('1', COMMIT)

        self.assertEqual(fetch(41), (42, self.data))
        for changes in [{'expired': True}, {'digest': ''}, {'name': 'radio-candidate-42-1'}, {'last': 42}]:
            with self.assertRaises(ValueError):
                fetch(**{'last': 41, **changes})

    def test_local_handoff_retries_exact_release_then_dispatches_android(self):
        fake = self.root / 'fake-home'
        with (patch.object(signer.sys.stdin, 'isatty', return_value=True),
              patch.object(signer.sys.stdout, 'isatty', return_value=True),
              patch.dict(signer.os.environ, GITHUB_ACTIONS=''),
              patch.object(signer.Path, 'home', return_value=fake), patch('builtins.print'),
              patch.object(signer.subprocess, 'check_output', side_effect=[COMMIT.encode(), b''] * 2),
              patch.object(ci, 'source_id', return_value=SOURCE), patch.object(ci, 'latest_number', return_value=41),
              patch.object(ci, 'owner_point', return_value=self.point), patch.object(signer, 'check_main') as tip,
              patch.object(signer, 'fetch_candidate', return_value=(42, self.data)),
              patch.object(ci.ota, '_load_private', return_value=self.key) as unlock,
              patch.object(signer, 'gh', side_effect=[OSError('offline'), b'', b'']) as github,
              patch('builtins.input', return_value='radio-42')):
            with self.assertRaises(OSError):
                signer.approve('1234', COMMIT)
            signer.approve('1234', COMMIT)
            unlock.assert_called_once()
            tip.assert_called_with(COMMIT)
            first, retry, dispatch = github.call_args_list
            self.assertEqual(first, retry)
            self.assertEqual(retry.args[:3], ('release', 'create', 'radio-42'))
            self.assertIn('--prerelease', retry.args)
            self.assertIn('--latest=false', retry.args)
            self.assertEqual([Path(p).name for p in retry.args[-2:]], [ci.IMAGE, ci.APPROVAL])
            self.assertEqual(dispatch.args, ('workflow', 'run', 'android.yml', '--repo', ci.REPO, '--ref', 'main'))
