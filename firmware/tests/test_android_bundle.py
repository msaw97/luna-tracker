"""Android publisher tests. No owner credentials or hardware are accessed."""

import sys
import tempfile
import unittest
from hashlib import sha256
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import android_bundle as android
import ota_package as ota
if __package__:
    from . import test_factory_package as fixtures
else:
    import test_factory_package as fixtures


class AndroidBundleTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.public = self.root / "test.pub"
        self.point = ota.public_bytes(self.key.public_key())
        self.public.write_bytes(self.point)
        self.image = fixtures.image(point=self.point)
        for name, data in (("sdkconfig", fixtures.CONFIG), ("bootloader/bootloader.bin", fixtures.image(boot=True)),
                           ("partition_table/partition-table.bin", fixtures.partition_table()),
                           ("ota_data_initial.bin", b"\xff" * 8192), ("luna-link.bin", self.image)):
            path = self.root / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(data)

    def test_only_public_inputs_and_exact_signed_update(self):
        package, metadata = android.bundle(self.root, self.public, self.key)
        out = self.root / "radio"
        android.write_bundle(out, package, metadata)
        self.assertEqual({p.name for p in out.iterdir()}, {"release.properties", "ll1.lunafactory"})
        self.assertEqual((out / "ll1.lunafactory").read_bytes(), package)
        fields = dict(line.split("=") for line in (out / "release.properties").read_text().splitlines())
        self.assertEqual(set(fields), {"build", "factorySha256", "otaHeader"})
        self.assertEqual(fields["build"], "42")
        self.assertEqual(fields["factorySha256"], sha256(package).hexdigest())
        self.assertTrue(package.endswith(self.image))
        self.assertEqual(ota.verify_package(bytes.fromhex(fields["otaHeader"]) + self.image, self.point), 42)
        with self.assertRaises(FileExistsError):
            android.write_bundle(out, package, metadata)

    def test_rejects_mismatched_signer_and_incomplete_factory_build(self):
        with self.assertRaises(ota.OtaError):
            android.bundle(self.root, self.public, ec.generate_private_key(ec.SECP256R1()))
        (self.root / "sdkconfig").write_bytes(b"not a release build")
        with self.assertRaises(ota.OtaError):
            android.bundle(self.root, self.public, self.key)
