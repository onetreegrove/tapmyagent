"""Release preflight tests. No signing keys, APKs or Android SDK required."""
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

with patch.dict(os.environ, ANDROID_HOME="/unused"):
    import android_release as release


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


if __name__ == "__main__":
    unittest.main()
