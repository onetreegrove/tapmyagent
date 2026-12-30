from contextlib import closing
import errno
import json
import runpy
import socket
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


class ManagementTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.state = root/"state"
        self.state.mkdir()
        self.db = self.state/"devices.sqlite"
        self.cfg = root/".gemini/config/config.json"
        self.cfg.parent.mkdir(parents=True)
        self.cfg.write_text('{"sidecars":{"other":{"enabled":true}}}')
        self.cfg.chmod(0o600)
        api = root/".gemini/antigravity/bin/agentapi"
        api.parent.mkdir(parents=True)
        api.touch()
        mod = runpy.run_path(str(Path(__file__).parents[1]/"tapmyagent"))
        self.mode = mod["agy_mode"]
        self.check_port = mod["check_port"]
        self.manage = mod["agy_receipts"]
        self.mode.__globals__.update(home=root,state=self.state,db=self.db,active=lambda: True,ready=lambda: True)

    def test_restart_accepts_time_wait_but_rejects_live_listener(self):
        with socket.socket() as listener:
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind(("127.0.0.1", 0))
            listener.listen(1)
            address = listener.getsockname()
            with self.assertRaises(OSError) as conflict:
                self.check_port(address)
            self.assertEqual(errno.EADDRINUSE, conflict.exception.errno)
            with socket.create_connection(address, timeout=2) as client:
                peer, _ = listener.accept()
                # The server actively closes first, just like gateway shutdown.
                peer.close()
                self.assertEqual(b"", client.recv(1))
        self.check_port(address)

    def test_enable_disable_keeps_other_settings(self):
        (self.state/"agy-connected").touch()
        with patch("subprocess.check_output", return_value=b"2.43.1"):
            self.mode(True)
            self.mode(True)
        self.assertTrue((self.state/"agy-enabled").exists())
        data = json.loads(self.cfg.read_text())
        self.assertTrue(data["sidecars"]["tapmyagent-continuation"]["enabled"])
        data["unrelated"] = 12
        self.cfg.write_text(json.dumps(data))
        self.mode(False)
        self.assertFalse((self.state/"agy-enabled").exists())
        self.assertEqual(json.loads(self.cfg.read_text()), {"sidecars":{"other":{"enabled":True}},"unrelated":12})

    def test_hooks_preserve_user_settings_and_decline_name_conflicts(self):
        hooks=self.mode.__globals__["agy_hooks"]
        file=self.cfg.with_name("hooks.json")
        file.write_text('{"unrelated":{"enabled":false}}')
        file.chmod(0o600)
        (self.state/"agy-enabled").touch()
        hooks(True)
        hooks(True)
        self.assertTrue((self.state/"agy-hooks-enabled").exists())
        entry=json.loads(file.read_text())["tapmyagent-desktop-live"]
        self.assertEqual(len(entry),6)
        self.assertIn("agy-hook.ts",entry["PreToolUse"][0]["hooks"][0]["command"])
        hooks(False)
        self.assertFalse((self.state/"agy-hooks-enabled").exists())
        self.assertEqual(json.loads(file.read_text()),{"unrelated":{"enabled":False}})
        original='{"tapmyagent-desktop-live":{"enabled":false}}'
        file.write_text(original)
        with self.assertRaises(SystemExit):hooks(True)
        self.assertEqual(file.read_text(),original)

    def test_unknown_receipt_requires_stopped_gateway(self):
        with closing(sqlite3.connect(self.db)) as db:
            self.db.chmod(0o600)
            db.executescript("CREATE TABLE agy_delivery(device,client,status); INSERT INTO agy_delivery VALUES('d1','a','unknown'),('d2','a','unknown');")
            args = ["agy-resolve","d1","a","cancelled"]
            with self.assertRaises(SystemExit):
                self.manage(args)
            self.manage.__globals__.update(active=lambda:False)
            self.manage(args)
            self.assertEqual(db.execute("SELECT status FROM agy_delivery ORDER BY device").fetchall(),[("cancelled",),("unknown",)])
            with self.assertRaises(SystemExit):
                self.manage(["agy-resolve","a","cancelled"])

    def test_stats_preserve_undated_legacy_receipts(self):
        with closing(sqlite3.connect(self.db)) as db:
            self.db.chmod(0o600)
            db.executescript("""
                CREATE TABLE agy_delivery(device,client,thread,project,revision,step,digest,status);
                INSERT INTO agy_delivery(device,client,status) VALUES('d','a','cancelled');
            """)
            with patch("builtins.print") as output:
                self.manage(["agy-stats"])
            self.assertEqual(json.loads(output.call_args[0][0]), [
                dict(status="cancelled", count=1, dated=0, first=None, last=None, payloadBytes=11)
            ])
            self.assertFalse(db.execute("SELECT 1 FROM sqlite_master WHERE name='agy_request'").fetchall())
