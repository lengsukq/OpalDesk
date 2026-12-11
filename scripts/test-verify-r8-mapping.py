#!/usr/bin/env python3
"""Regression tests for the APK/mapping pairing verifier."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
import uuid
import zipfile


spec = importlib.util.spec_from_file_location("mapping_verifier", Path(__file__).with_name("verify-r8-mapping.py"))
verifier = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verifier)


class VerifyMappingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.uid = str(uuid.uuid4())
        self.apk = self.root / "test.apk"
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("assets/sentry-debug-meta.properties", f"io.sentry.ProguardUuids={self.uid}\n")
        self.folder = self.root / self.uid
        self.folder.mkdir()
        self.mapping = self.folder / "mapping.txt"
        self.mapping.write_text("Example -> a:\n")
        (self.folder / "association.properties").write_text(
            f"uuid={self.uid}\napkSha256={verifier.digest(self.apk)}\nmappingSha256={verifier.digest(self.mapping)}\n")

    def test_valid_pair(self):
        self.assertEqual(verifier.verify(self.apk, self.root), self.uid)

    def test_replaced_mapping_rejected(self):
        self.mapping.write_text("Different -> a:\n")
        with self.assertRaises(ValueError):
            verifier.verify(self.apk, self.root)

    def test_modified_apk_rejected(self):
        with zipfile.ZipFile(self.apk, "a") as archive:
            archive.writestr("classes.dex", b"different build")
        with self.assertRaises(ValueError):
            verifier.verify(self.apk, self.root)


if __name__ == "__main__":
    unittest.main()
