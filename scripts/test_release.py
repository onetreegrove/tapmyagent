"""Distribution preflight and failure paths. No signing identities or SDKs needed."""
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import mac_release
import release


class DistributionTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.args = SimpleNamespace(product="gateway", code=None, signed=False,
                                    notarize=False, key=None, notes=None)
        for name, value in (("DEST", self.root), ("version", lambda: "1.2.3"),
                            ("output", lambda *args: "a" * 40 if "rev-parse" in args else "")):
            stub = patch.object(release, name, value)
            stub.start()
            self.addCleanup(stub.stop)

    @staticmethod
    def mock_mac(folder, signed, notarize):
        for arch in ("arm64", "x86_64"):
            (folder / f"TapMyAgent-Mac-1.2.3-{arch}.pkg").write_bytes(arch.encode())
        (folder / "THIRD_PARTY.md").write_text("example | 50d858e0985ecc7f")
        (folder / "NOTICES.txt").write_text("===== 50d858e0985ecc7f =====\nexample\n\n")
        return dict(version="1.2.3", notarized=notarize)

    def test_internal_package_cannot_be_signed_as_update_or_overwritten(self):
        with patch.object(release, "package", self.mock_mac):
            release.assemble(self.args)
            folder = self.root / "gateway-1.2.3-internal"
            self.assertEqual(len(list(folder.glob("*-internal.pkg"))), 2)
            self.assertFalse((folder / "update.json").exists())
            with self.assertRaises(ValueError):
                release.sign.manifest("tauri-gateway-v1.2.3", folder, "")
            with self.assertRaisesRegex(ValueError, "拒绝覆盖"):
                release.assemble(self.args)
            with next(folder.glob("*.pkg")).open("ab") as f:
                f.write(b"tampered")
            check = subprocess.run(["shasum", "-a", "256", "-c", "SHA256SUMS"],
                                   cwd=folder, capture_output=True)
            self.assertNotEqual(check.returncode, 0)

    def test_no_partial_output_or_unexpected_files(self):
        def rogue(folder, *args):
            result = self.mock_mac(folder, *args)
            (folder / "temporary.key").touch()
            return result
        with patch.object(release, "package", rogue), self.assertRaisesRegex(ValueError, "交付目录"):
            release.assemble(self.args)
        self.assertEqual(list(self.root.iterdir()), [])

    def test_missing_or_linked_notice(self):
        notice = self.root / "NOTICES.txt"
        for kind in ("missing", "empty", "symlink"):
            if kind == "empty":
                notice.touch()
            if kind == "symlink":
                notice.unlink()
                notice.symlink_to(Path(__file__).resolve())
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                release.checksum(self.root, {notice.name})

    def test_mismatched_license_text(self):
        self.mock_mac(self.root, False, False)
        release.verify_notices(self.root)
        with (self.root / "NOTICES.txt").open("a") as file:
            file.write("changed")
        with self.assertRaisesRegex(ValueError, "许可原文"):
            release.verify_notices(self.root)

    def test_signing_and_notary_gates(self):
        with patch.object(release, "package") as build:
            self.args.notarize = True
            with self.assertRaisesRegex(ValueError, "签名"):
                release.assemble(self.args)
            self.args.notarize = False
            self.args.key = self.root / "unused.key"
            self.args.notes = self.root / "notes"
            for signed in (False, True):
                self.args.signed = signed
                with self.assertRaisesRegex(ValueError, "公证"):
                    release.assemble(self.args)
            self.args.notarize = True
            with patch.object(release, "output", return_value="dirty"), self.assertRaisesRegex(ValueError, "干净"):
                release.assemble(self.args)
            build.assert_not_called()
        with patch.dict("os.environ", {}, clear=True), self.assertRaisesRegex(ValueError, "MAC_APP_IDENTITY"):
            mac_release.package(self.root, signed=True)

    def test_only_sign_after_notarization_and_include_envelope_in_checksums(self):
        self.args.signed = self.args.notarize = True
        self.args.key = Path("/unused.key")
        self.args.notes = self.root / "notes"
        self.args.notes.write_text("Release")
        def envelope(tag, folder, notes, key):
            self.assertEqual(tag, "tauri-gateway-v1.2.3")
            self.assertTrue(json.loads((folder / "build.json").read_bytes())["notarized"])
            (folder / "update.json").write_bytes(b"test")
        with patch.object(release, "package", self.mock_mac), patch.object(release.sign, "sign", envelope):
            release.assemble(self.args)
        sums = (self.root / "gateway-1.2.3-signed/SHA256SUMS").read_text()
        self.assertIn("  update.json\n", sums)
        self.assertIn("  TapMyAgent-Mac-1.2.3-x86_64.pkg\n", sums)

    def test_wrong_architecture_rejected_before_execution(self):
        path = self.root / "tapmyagent"
        path.touch()
        with patch.object(mac_release, "output", return_value="arm64"), patch.object(
                mac_release, "run") as run, self.assertRaisesRegex(ValueError, "架构"):
            mac_release.check_payload(path, "x86_64", "1.2.3")
        run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
