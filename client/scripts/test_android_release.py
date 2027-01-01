"""Release preflight tests. No signing keys, APKs or Android SDK required."""
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

with patch.dict(os.environ, ANDROID_HOME="/unused"):
    import android_release as release
    import android_delivery as delivery


class ReleaseChecks(unittest.TestCase):
    def test_reject_before_build_or_signing(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "artifacts/mobile/release-1001").mkdir(parents=True)
            with patch.object(release, "ROOT", root), patch.object(
                release, "signer", return_value="0" * 64
            ) as signer, patch.object(release, "stage") as build:
                for code, reason in [(0, "无效"), (2100000001, "无效"),
                                     (1001, "拒绝覆盖"), (1002, "指纹不一致")]:
                    with self.subTest(code=code), patch.object(
                        sys, "argv", ["script", "android-release", "--code", str(code)]
                    ), self.assertRaisesRegex(SystemExit, reason):
                        release.main()
                signer.assert_called_once()
                build.assert_not_called()
                self.assertFalse((root / "artifacts/mobile/release-1002").exists())

    def test_install_permission_only_in_update_capable_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            manifest = root / "gen/android/app/src/release/AndroidManifest.xml"
            release.configure_updates(root, release.PACKAGE)
            self.assertFalse(manifest.exists())
            (root / "mobile").mkdir()
            (root / "mobile/AppUpdates.java").touch()
            for suffix in (".preview", ".rehearsal", ".candidate"):
                release.configure_updates(root, release.PACKAGE + suffix)
                self.assertFalse(manifest.exists())
            release.configure_updates(root, release.PACKAGE)
            self.assertIn("android.permission.REQUEST_INSTALL_PACKAGES", manifest.read_text())

    def test_private_file_permissions(self):
        with tempfile.TemporaryDirectory() as tmp:
            keys = Path(tmp)
            (keys / "release.p12").touch(mode=0o600)
            password = keys / "password"
            password.touch()
            password.chmod(0o644)
            with self.assertRaisesRegex(SystemExit, "权限过宽"):
                release.signer(keys)

    def test_reject_other_package_or_debug_artifact(self):
        package = release.PACKAGE
        header = f"package: name='{package}' versionCode='1001' versionName='0.1.1'"
        for manifest, reason in [
            (header.replace(package, package + ".preview"), "包名"),
            (header.replace("1001", "1000"), "版本"),
            (header + "\napplication-debuggable", "调试"),
            (header + "\napplication-testOnly", "测试"),
        ]:
            with self.subTest(manifest=manifest), patch.object(
                release, "output", return_value=manifest
            ), self.assertRaisesRegex(SystemExit, reason):
                release.check_apk("unused.apk", package, 1001, "0.1.1")


    def test_reject_incorrect_signer_or_missing_scheme(self):
        pin = release.PIN.read_text().strip()
        report = (f"Signer #1 certificate SHA-256 digest: {pin}\nNumber of signers: 1\n"
                  "Verified using v2 scheme (APK Signature Scheme v2): true\n"
                  "Verified using v3 scheme (APK Signature Scheme v3): true")
        for bad in [report.replace(pin, "0" * 64), report.replace("signers: 1", "signers: 2"),
                    report.replace("v2): true", "v2): false"), report.replace("v3): true", "v3): false")]:
            with patch.object(release, "output", return_value=bad), self.assertRaisesRegex(
                SystemExit, "签名证书"
            ):
                release.verify_signature("unused.apk", pin)


class DeliveryChecks(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name) / "release-1001"
        self.folder.mkdir()
        self.name = "TapMyAgent-0.1.1-1001-arm64.apk"
        self.row = dict(file=self.name, commit="a" * 40, versionName="0.1.1", versionCode=1001)
        self.write_metadata()
        self.files = {self.name: b"apk", "THIRD_PARTY.md": b"index", "NOTICES.txt": b"text"}
        for name, data in self.files.items():
            (self.folder / name).write_bytes(data)
        (self.folder / "SHA256SUMS").write_text(delivery.checksums(self.files))
        for method in ["check_apk", "verify_signature"]:
            stub = patch.object(delivery, method)
            stub.start()
            self.addCleanup(stub.stop)

    def write_metadata(self):
        data = dict(package=release.PACKAGE, signerSha256=release.PIN.read_text().strip(),
                    builds=[self.row])
        (self.folder / "build.json").write_text(json.dumps(data))

    def test_only_review_files_and_no_overwrite(self):
        (self.folder / "password").write_text("private")
        archive = delivery.deliver(self.folder, 1001, False)
        delivery.verify_signature.assert_called_once_with(self.folder / self.name,
                                                         release.PIN.read_text().strip())
        with zipfile.ZipFile(archive) as bundle:
            files = {n: bundle.read(n) for n in bundle.namelist()}
        sums = files.pop("SHA256SUMS")
        self.assertEqual(set(files), set(self.files) | {"build.json", "PRIVACY.md", "INSTALL.md"})
        self.assertEqual(sums.decode(), delivery.checksums(files))
        with self.assertRaisesRegex(SystemExit, "拒绝覆盖"):
            delivery.deliver(self.folder, 1001, False)

    def test_candidate_must_use_own_package_and_temporary_signer(self):
        with self.assertRaisesRegex(SystemExit, "包名或签名"):
            delivery.verify(self.folder, 1001, candidate=True)
        path = self.folder / "build.json"
        data = json.loads(path.read_bytes())
        data["package"] += ".candidate"
        data["builds"][0]["commit"] = "workspace:" + "1" * 64
        path.write_text(json.dumps(data))
        with self.assertRaisesRegex(SystemExit, "包名或签名"):
            delivery.verify(self.folder, 1001, candidate=True)
        data["signerSha256"] = "9" * 64
        path.write_text(json.dumps(data))
        delivery.verify(self.folder, 1001, candidate=True)
        with self.assertRaisesRegex(SystemExit, "包名或签名"):
            delivery.verify(self.folder, 1001)

    def test_reject_changed_notice_or_apk(self):
        for name, original in self.files.items():
            (self.folder / name).write_bytes(b"modified")
            with self.subTest(name=name), self.assertRaisesRegex(SystemExit, "摘要"):
                delivery.verify(self.folder, 1001)
            (self.folder / name).write_bytes(original)
        delivery.verify_signature.assert_not_called()

    def test_reject_unexpected_filename(self):
        self.row["file"] = "../other.apk"
        self.write_metadata()
        with self.assertRaisesRegex(SystemExit, "文件名"):
            delivery.verify(self.folder, 1001)

    def test_legacy_build_requires_explicit_backfill(self):
        for name in delivery.NOTICES:
            (self.folder / name).unlink()
        (self.folder / "SHA256SUMS").write_text(delivery.checksums({self.name: b"apk"}))
        with self.assertRaisesRegex(SystemExit, "backfill"):
            delivery.deliver(self.folder, 1001, False)


if __name__ == "__main__":
    unittest.main()
