"""Exercise the upstream preflight against synthetic, disposable Git histories."""

import os
import runpy
from unittest.mock import patch
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().with_name("audit-upstream.py")


class AuditTests(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.repo = Path(scratch.name)
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
        self.git("init", "-q")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        self.base = self.commit("initial")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, env=self.env).strip().decode()

    def commit(self, value):
        (self.repo / "shared").write_text(value)
        self.git("add", ".")
        self.git("commit", "-qm", value)
        return self.git("rev-parse", "HEAD")

    def audit(self, code, *args):
        run = subprocess.run([sys.executable, SCRIPT, *args], cwd=self.repo, env=self.env,
                             capture_output=True, text=True)
        self.assertEqual(run.returncode, code, run.stdout + run.stderr)
        return run.stdout

    def test_conflict_without_paths_still_blocks(self):
        audit = runpy.run_path(str(SCRIPT))
        run = subprocess.run

        def simulate(args, **kwargs):
            if args[:2] == ["git", "merge-tree"]:
                return subprocess.CompletedProcess(args, 1, stdout=b"tree\0")
            return run(args, cwd=self.repo, env=self.env, stdout=subprocess.PIPE)

        with patch.object(sys, "argv", [str(SCRIPT), self.base, self.base]), \
                patch.object(subprocess, "run", side_effect=simulate):
            self.assertEqual(audit["main"](), 1)

    def test_conflict_preserves_dirty_checkout_and_objects(self):
        fork = self.commit("fork")
        self.git("switch", "-q", "--detach", self.base)
        upstream = self.commit("upstream")
        (self.repo / "shared").write_text("uncommitted")
        before = self.git("count-objects", "-v")
        self.assertIn("'shared'", self.audit(1, fork, upstream))
        self.assertEqual(before, self.git("count-objects", "-v"))
        self.assertEqual(self.git("rev-parse", "HEAD"), upstream)
        self.assertEqual((self.repo / "shared").read_text(), "uncommitted")

    def test_size_limit_and_ordered_cuts(self):
        for i in range(298):
            (self.repo / str(i)).touch()
        cut = self.commit("warn")
        self.assertIn("WARN", self.audit(0, self.base, cut))
        (self.repo / "extra").touch()
        head = self.commit("block")
        self.assertIn("BLOCK", self.audit(1, self.base, head))
        self.assertIn("Large first-parent commit", self.audit(0, self.base, head, cut))
        self.audit(2, self.base, cut, head)
        self.audit(2, self.base, "missing")


if __name__ == "__main__":
    unittest.main()
