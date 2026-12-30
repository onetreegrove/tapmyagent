"""Exercise both version channels and the publish shell without any GitHub credentials."""
from pathlib import Path
import hashlib
import json
import os
import runpy
import shutil
import subprocess
import tempfile
import unittest

root = Path(__file__).resolve().parents[1]
release = runpy.run_path(str(root / "scripts/release.py"))
version = release["version"]


class CloudRelease(unittest.TestCase):
    def test_soak_evidence(self):
        verify = runpy.run_path(str(root / "scripts/soak-server.py"))["verify_week"]
        digest = "a" * 64
        rows = [dict(time=t, healthy=True, binarySha256=digest)
                for t in range(0, 168 * 3600 + 1, 60)]
        verify(rows, digest)
        for invalid in ([], rows[:-1], rows[:1] + rows[4:], rows + rows[:1],
                        [dict(rows[0], healthy=False)] + rows[1:],
                        [dict(rows[0], binarySha256="b" * 64)] + rows[1:]):
            with self.assertRaises(ValueError):
                verify(invalid, digest)

    def test_version(self):
        tags = ["v0.1.6", "v0.2.0-rc.1", "v0.2.0-rc.98", "v0.2.0", "v0.2.1-rc.1", "v1.0.0"]
        codes = [version(tag)[1] for tag in tags]
        self.assertEqual(sorted(set(codes)), codes)
        for tag in ("v01.0.0", "v1.0", "v1.0.0-rc.99", "v1.0.0-rc.0", "v21.0.0", "v1.0.0\nx", "v1.2.3/bug"):
            with self.assertRaises(ValueError):
                version(tag)

    def test_checkout(self):
        for tag in ("v0.2.0-rc.1", "v1.2.3"):
            with tempfile.TemporaryDirectory() as tmp:
                tree = Path(tmp)
                for rel in ("android/app/build.gradle.kts", "server-rs/Cargo.toml", "server-rs/Cargo.lock"):
                    (tree / rel).parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy(root / rel, tree / rel)
                release["prepare"](tag, tree)
                name, code = version(tag)
                for f in ("Cargo.toml", "Cargo.lock"):
                    self.assertIn(f'name = "tapmyagent"\nversion = "{name}"', (tree / "server-rs" / f).read_text())
                gradle = (tree / "android/app/build.gradle.kts").read_text()
                self.assertEqual(gradle, (root / "android/app/build.gradle.kts").read_text())
                badging = f"package: name='com.tapmyagent.android' versionCode='{code}' versionName='{name}'"
                self.assertEqual(release["check_apk"](badging, tree, tag), name)
                with self.assertRaises(ValueError):
                    release["check_apk"](badging.replace(name, "0.0.0"), tree)
                with self.assertRaises(ValueError):
                    release["check_apk"](badging.replace(str(code), "35"), tree)
                with self.assertRaises(ValueError):
                    release["check_apk"](badging, tree, "v1.0.0")

    def test_local_version(self):
        fields = json.loads((root / "android/release-version.json").read_text())
        self.assertEqual(fields, release["android_version"](fields["tag"]))
        self.assertIn(f'name = "tapmyagent"\nversion = "{fields["versionName"]}"',
                      (root / "server-rs/Cargo.toml").read_text())

    def test_bundle(self):
        import zipfile
        with tempfile.TemporaryDirectory() as tmp:
            tree = Path(tmp)
            (tree / "android").mkdir()
            (tree / "android/release-signer.sha256").write_text("0" * 64)
            paths = ["android-signed/TapMyAgent-Android-1.2.3-signed.apk",
                     "android-unsigned/TapMyAgent-Android-notices.zip"]
            for arch in ("arm64", "x86_64"):
                paths.extend([f"mac-{arch}/TapMyAgent-Mac-1.2.3-{arch}-internal.pkg",
                              f"mac-{arch}/TapMyAgent-Mac-notices.zip"])
            for path in paths:
                asset = tree / "incoming" / path
                asset.parent.mkdir(parents=True, exist_ok=True)
                if path.endswith(".zip"):
                    with zipfile.ZipFile(asset, "w") as archive:
                        archive.writestr("fixture", path)
                else:
                    asset.write_text(path)
                digest = hashlib.sha256(asset.read_bytes()).hexdigest()
                Path(str(asset) + ".sha256").write_text(f"{digest}  {asset.name}\n")
            assemble = runpy.run_path(str(root / "scripts/release.py"))["assemble"]
            assemble.__globals__.update(ROOT=tree, git=release["git"])
            assemble("v1.2.3")
            self.assertEqual(len(list((tree / "dist").iterdir())), 7)
            self.assertIn("TapMyAgent 1.2.3", (tree / "release-notes.md").read_text())
            shutil.rmtree(tree / "dist")
            asset.write_bytes(b"corrupt")
            with self.assertRaises(ValueError):
                assemble("v1.2.3")

    def test_publish(self):
        workflow = root / ".github/workflows/ci.yml"
        job = json.loads(subprocess.check_output([
            "ruby", "-ryaml", "-rjson", "-e",
            'puts YAML.load_file(ARGV[0])["jobs"]["publish"].to_json', workflow]))
        self.assertIn("github.event_name == 'push'", job["if"])
        self.assertIn("refs/tags/v", job["if"])
        self.assertEqual(job["needs"], ["plan", "bundle"])
        with tempfile.TemporaryDirectory() as tmp:
            tree = Path(tmp)
            fake = tree / "gh"
            fake.write_text("""#!/bin/bash
echo "$*" >> calls
if [[ $1 == api ]]; then echo "$CURRENT_SHA"; fi
if [[ $2 == create && $FAIL == yes ]]; then exit 1; fi
""")
            fake.chmod(0o700)
            dist = tree / "dist"
            dist.mkdir()
            (dist / "test.apk").write_bytes(b"ok")
            (dist / "SHA256SUMS").write_text(hashlib.sha256(b"ok").hexdigest() + "  test.apk\n")
            (tree / "release-notes.md").write_text("QA")
            if not shutil.which("sha256sum"):
                tool = tree / "sha256sum"
                tool.write_text('#!/bin/bash\nexec shasum -a 256 "$@"\n')
                tool.chmod(0o700)
            for tag, sha, fail in (("v1.2.3", "abc", "no"), ("v1.2.3-rc.1", "abc", "no"),
                                   ("v1.2.3", "abc", "yes"), ("v1.2.3", "changed", "no")):
                (tree / "calls").write_text("")
                env = dict(PATH=f"{tmp}:" + os.environ["PATH"], TAG=tag, GH_REPO="qa/test",
                           GITHUB_SHA="abc", CURRENT_SHA=sha, FAIL=fail)
                proc = subprocess.run(["bash", "-c", job["steps"][-1]["run"]], env=env, cwd=tree,
                                      capture_output=True)
                calls = (tree / "calls").read_text()
                ok = sha == "abc" and fail == "no"
                self.assertEqual(proc.returncode == 0, ok, proc.stderr)
                self.assertEqual("release edit" in calls, ok)
                self.assertEqual("release create" in calls, sha == "abc")
                self.assertEqual("--prerelease" in calls, "-rc." in tag)
                if ok:
                    self.assertIn("--verify-tag --draft", calls)
                    self.assertIn("--draft=false", calls)


if __name__ == "__main__":
    unittest.main()
