"""Install the TapMyAgent gateway without starting it or changing launchd."""
import os
import runpy
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


def main():
    if sys.platform != "darwin" or os.getuid() == 0 or sys.version_info < (3, 13):
        raise SystemExit("请在 Mac 使用普通用户和 Python 3.13 或更新版本安装")
    os.umask(0o077)
    source = Path(__file__).resolve().parents[1] / "server"
    command = "tapmyagent"
    settings = runpy.run_path(str(source / command))
    state = settings["state"]
    link = Path.home() / ".local/bin" / command
    target = state / "server"
    if any(os.path.lexists(p) for p in (link, target, state / command, state / "src")):
        raise SystemExit("检测到现有安装或同名路径，未覆盖")
    pin = source.parent / "android/app/src/preview/res/raw/codex_share.pem"
    public = pin.read_bytes()
    if b"PRIVATE KEY" in public or public != settings["private"](settings["shared"] / "tls.pem").read_bytes():
        raise SystemExit("Android 公钥证书与 Mac 共享证书不一致")
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    settings["private"](state)
    with tempfile.TemporaryDirectory(dir=state) as tmp:
        stage = Path(tmp) / "server"
        stage.mkdir()
        for name in ["config.json", "package.json", "bun.lock"]:
            shutil.copyfile(source / name, stage / name)
        if settings["local"].exists():
            shutil.copyfile(settings["local"], stage / "config.local.json")
        shutil.copytree(source / "src", stage / "src")
        (stage / "mac-public.pem").write_bytes(public)
        cli = stage / command
        code = (source / command).read_text().split("\n", 1)[1]
        cli.write_text(f"#!{sys.executable} -I\n{code}")
        cli.chmod(0o700)
        subprocess.run([settings["bun"], "--no-env-file", "install", "--frozen-lockfile"], cwd=stage, check=True)
        link.parent.mkdir(parents=True, exist_ok=True)
        stage.rename(target)
        try:
            link.symlink_to(target / command)
        except OSError:
            target.rename(stage)
            raise
    print(f"安装完成，服务尚未启动。检查环境请运行 {link} doctor")


if __name__ == "__main__":
    main()
