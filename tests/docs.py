"""Small offline fixtures for the documentation check."""
from pathlib import Path
import runpy
import tempfile
import unittest

checker = runpy.run_path(str(Path(__file__).resolve().parents[1] / "scripts/check-docs.py"))


class DocumentationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.page = self.root / "README.md"
        self.allowed = checker["commands"](
            'const HELP: &str = "tapmyagent install | agy-resolve ID confirmed|cancelled";'
        )

    def errors(self, body):
        self.page.write_text(body)
        return list(checker["check"](self.root, self.page, self.allowed))

    def test_links_and_headings(self):
        (self.root / "a b.md").write_text("# AGY 安装\n")
        self.assertEqual(self.errors("[ok](a%20b.md#agy-安装) [web](https://example.org)"), [])
        errors = self.errors("[bad](a%20b.md#unknown)\n[ref]: missing.md\n[x](../outside)")
        self.assertEqual(len(errors), 3)
        self.assertIn("missing heading", errors[0])

    def test_commands_are_data(self):
        marker = self.root / "unexpected"
        errors = self.errors(
            f"`tapmyagent cancelled`\n```sh\n~/.local/bin/tapmyagent install\n"
            f"tapmyagent old-command\ntouch {marker}\n```"
        )
        self.assertFalse(marker.exists())
        self.assertEqual(len(errors), 2)
        self.assertIn("cancelled", errors[0])
        self.assertIn("old-command", errors[1])


if __name__ == "__main__":
    unittest.main()
