"""One-shot, interactive approval of a successful main build. Never run as an Actions runner."""

import getpass
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from hashlib import sha256
from pathlib import Path

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ci_radio as ci
from ci_radio import REPO, api, factory, gh, ota, require

# Never extract an Actions archive into the checkout or import code from it.
FILES = {'sdkconfig': 512 * 1024, 'luna-link.bin': ota.MAX_IMAGE,
         'bootloader/bootloader.bin': factory.MAX_BOOT, 'ota_data_initial.bin': len(factory.BLANK_OTA),
         'partition_table/partition-table.bin': factory.TABLE_SIZE}


def check_main(commit):
    require(json.loads(api('git/ref/heads/main'))['object']['sha'] == commit, 'main has moved. Start a new run.')


def check_run(run, commit):
    require(run['repository']['full_name'] == REPO and run['head_repository']['full_name'] == REPO and
            run['event'] in ('push', 'workflow_dispatch') and run['path'] == '.github/workflows/android.yml' and
            run['head_branch'] == 'main' and run['head_sha'] == commit and run['status'] == 'completed' and
            run['conclusion'] == 'success', 'Expected a successful Android workflow for the reviewed main commit.')


def fetch_candidate(run_id, commit):
    path = f'actions/runs/{run_id}'
    run = json.loads(api(path))
    check_run(run, commit)
    artifacts = json.loads(api(f'{path}/artifacts?per_page=100'))['artifacts']
    matches = [(a, m) for a in artifacts if (m := re.fullmatch(
        rf'radio-candidate-([1-9][0-9]{{0,9}})-{int(run["run_attempt"])}', a['name']))]
    require(len(matches) == 1, 'Expected one new candidate. Re-run all jobs if needed.')
    artifact, match = matches[0]
    require(not artifact['expired'] and 0 < artifact['size_in_bytes'] <= 5 * 1024 * 1024, 'Invalid artifact.')
    data = api(f'actions/artifacts/{int(artifact["id"])}/zip')
    require('sha256:' + sha256(data).hexdigest() == artifact['digest'], 'GitHub artifact digest mismatch.')
    return ci.next_number(ci.latest_number(), match[1]), data


def validated_package(data, number, point):
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(io.BytesIO(data)) as archive:
        names = archive.namelist()
        require(len(names) == len(FILES) and set(names) == FILES.keys(), 'Unexpected candidate contents.')
        root = Path(tmp)
        for name, limit in FILES.items():
            info = archive.getinfo(name)
            require(0 < info.file_size <= limit, 'Invalid candidate file size.')
            path = root / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(archive.read(info))
        public = root / 'verified.pub'
        public.write_bytes(point)
        package = factory.make_package(root, public)
    require(factory.HEADER.unpack_from(package)[1] == number, 'Candidate build number mismatch.')
    return package


def sign(package, number, commit, source, key):
    _, _, _, size, _ = factory.HEADER.unpack_from(package)
    update = ota.sign_package(package[-size:], key)
    signature = key.sign(ci.approval_bytes(number, commit, source, package), ec.ECDSA(hashes.SHA256()))
    return json.dumps({'commit': commit, 'source': source, 'signature': signature.hex(),
                       'otaHeader': update[:ota.HEADER_SIZE].hex()}).encode('ascii')


def approve(run_id, commit):
    require(sys.stdin.isatty() and sys.stdout.isatty() and not os.getenv('GITHUB_ACTIONS'),
            'Run only in a private terminal on the signing station.')
    require(re.fullmatch('[1-9][0-9]*', run_id) and re.fullmatch('[0-9a-f]{40}', commit), 'Invalid run or commit.')
    require(subprocess.check_output(['git', 'rev-parse', 'HEAD']).decode().strip() == commit and
            not subprocess.check_output(['git', 'status', '--porcelain']), 'Use a clean checkout of the reviewed commit.')
    check_main(commit)
    point, source = ci.owner_point(), ci.source_id()
    number, data = fetch_candidate(run_id, commit)
    package = validated_package(data, number, point)
    tag = f'radio-{number}'
    out = Path.home() / '.local/state/luna-tracker/radio-approvals' / tag
    print(f'{REPO} at {commit}\nRun {run_id}, {tag} (0.1.{number - 1})\nFactory SHA-256: {sha256(package).hexdigest()}')
    print('Confirm this number has never been issued for a different build, privately or publicly.')
    print('This publishes the radio prerelease and starts Android publication. No device is accessed.')
    require(input(f'Type {tag} to approve: ') == tag, 'Cancelled.')
    check_main(commit)
    require(ci.latest_number() < number, 'A newer release exists.')
    if out.exists():
        # Retry an interrupted upload, never re-sign different bytes under the same number.
        require((out / ci.IMAGE).read_bytes() == package, 'Number already used locally. Choose a newer build.')
        approval = (out / ci.APPROVAL).read_bytes()
    else:
        key = Path.home() / '.local/share/luna-ota/owner.pem'
        approval = sign(package, number, commit, source, ota._load_private(key))
        ci.verify_release(package, approval, number, point)
        out.mkdir(parents=True, mode=0o700)
        with ota._new_file(out / ci.IMAGE) as output:
            output.write(package)
        with ota._new_file(out / ci.APPROVAL) as output:
            output.write(approval)
    require(ci.verify_release(package, approval, number, point)[0] == source and json.loads(approval)['commit'] == commit,
            'Saved approval does not match the reviewed firmware.')
    check_main(commit)
    gh('release', 'create', tag, '--repo', REPO, '--target', commit, '--prerelease', '--latest=false',
       '--title', f'Luna RadioLink 0.1.{number - 1}', '--notes', f'Approved radio inputs for Android. Source: {commit}.',
       str(out / ci.IMAGE), str(out / ci.APPROVAL))
    print('Radio published. If dispatch fails, run Android on main without an override.')
    check_main(commit)
    gh('workflow', 'run', 'android.yml', '--repo', REPO, '--ref', 'main')
    print('Android workflow requested. Check Actions for the final APK.')


if __name__ == '__main__':
    try:
        require(len(sys.argv) == 3, 'Usage: bash firmware/approve_release.sh RUN_ID FULL_COMMIT')
        approve(*sys.argv[1:])
    except ota.OtaError as error:
        sys.exit(str(error))
    except (OSError, ValueError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile,
            getpass.GetPassWarning, EOFError, KeyboardInterrupt):
        sys.exit('Approval stopped. Check credentials, Actions run, candidate and existing release before retrying.')
