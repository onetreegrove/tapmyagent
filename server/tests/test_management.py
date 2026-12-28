from contextlib import closing
import json
import runpy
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
        self.manage = mod["agy_receipts"]
        self.mode.__globals__.update(home=root,state=self.state,db=self.db,active=lambda: True,ready=lambda: True)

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

    def test_unknown_receipt_requires_stopped_gateway(self):
        with closing(sqlite3.connect(self.db)) as db:
            self.db.chmod(0o600)
            db.executescript("CREATE TABLE agy_delivery(client,status); INSERT INTO agy_delivery VALUES('a','unknown');")
            args = ["agy-resolve","a","cancelled"]
            with self.assertRaises(SystemExit):
                self.manage(args)
            self.manage.__globals__.update(active=lambda:False)
            self.manage(args)
            self.assertEqual(db.execute("SELECT status FROM agy_delivery").fetchone(),("cancelled",))
