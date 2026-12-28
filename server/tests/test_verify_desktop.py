"""Synthetic desktop stores only. No agentapi, credentials or user data."""
import importlib.util
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("probe", Path(__file__).parents[1]/"tools/verify-desktop.py")
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class DesktopProbe(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.enterContext(patch.object(probe, "root", self.root))
        self.sender = self.enterContext(patch.object(probe.subprocess, "run", side_effect=AssertionError))
        (self.root/"conversations").mkdir()
        self.steps = sqlite3.connect(self.root/"conversations/a.db")
        self.addCleanup(self.steps.close)
        self.steps.executescript("""
            CREATE TABLE steps(idx,step_type,status);
            INSERT INTO steps VALUES (0,14,3),(1,15,3),(2,14,3),(3,101,3),(4,15,3);
        """)
        self.c = sqlite3.connect(":memory:")
        self.addCleanup(self.c.close)
        self.c.executescript("""
            CREATE TABLE conversation_summaries(conversation_id,project_id,step_count,not_fully_idle,
                status,source,app_data_dir,nesting_depth);
            INSERT INTO conversation_summaries VALUES ('a','project',5,0,'CASCADE_RUN_STATUS_IDLE','','antigravity',0);
            CREATE TABLE conversations_fts(conversation_id,chunk_index,archived,user_body,agent_body,
                user_step_byte_offsets,agent_step_byte_offsets);
        """)
        self.tag = "P0-123456789abc"
        self.before = probe.Target("a", "project", 2, {0: ("user", "旧消息测试文本"), 1: ("agent", "回答")})
        self.answer = self.tag + "\n旧消息测试"
        self.populate(self.answer)

    def populate(self, answer, last=4):
        self.c.execute("DELETE FROM conversations_fts")
        user, agent = "旧消息测试文本\n", "回答\n"
        self.c.execute("INSERT INTO conversations_fts VALUES ('a',0,0,?,?,?,?)", (
            user + probe.prompt(self.tag), agent + answer,
            json.dumps([[0, 0], [2, len(user.encode())]]), json.dumps([[1, 0], [last, len(agent.encode())]])))

    def verify(self):
        return probe.verify(self.c, self.before, self.tag)

    def test_utf8_with_system_message(self):
        self.assertIs(self.verify(), True)

    def test_without_system_message(self):
        self.steps.executescript("DELETE FROM steps WHERE idx=3; UPDATE steps SET idx=3 WHERE idx=4;")
        self.c.execute("UPDATE conversation_summaries SET step_count=4")
        self.populate(self.answer, last=3)
        self.assertIs(self.verify(), True)

    def test_marker_alone_is_not_context(self):
        self.populate(self.tag)
        self.assertIs(self.verify(), False)

    def test_pending_is_not_success(self):
        self.c.execute("UPDATE conversation_summaries SET not_fully_idle=1")
        self.assertIsNone(self.verify())

    def test_marker_in_other_thread(self):
        self.c.execute("INSERT INTO conversations_fts VALUES ('b',0,0,?,'',NULL,NULL)", (self.tag,))
        with self.assertRaises(SystemExit):
            self.verify()

    def test_project_change_and_archive(self):
        self.c.execute("UPDATE conversation_summaries SET project_id='different'")
        with self.assertRaises(SystemExit):
            self.verify()
        self.c.execute("UPDATE conversation_summaries SET project_id='project'")
        self.c.execute("UPDATE conversations_fts SET archived=1")
        with self.assertRaises(SystemExit):
            self.verify()

    def test_tool_and_concurrent_input(self):
        for kind in [132, 14]:
            with self.steps:
                self.steps.execute("UPDATE steps SET step_type=? WHERE idx=3", (kind,))
            with self.assertRaises(SystemExit):
                self.verify()

    def test_no_replay(self):
        (self.root/"p0-started").touch()
        with patch.object(probe.os, "umask"), self.assertRaises(SystemExit):
            probe.run([self.before], self.root)
        self.sender.assert_not_called()
