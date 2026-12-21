import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dispatch


SCRIPT = Path(__file__).resolve().with_name("dispatch.py")


class DispatchTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="notecore-dispatch-test-")
        self.root = Path(self.temp.name)
        self.repo = self.root / "repo"
        self.bare = self.root / "origin.git"
        self.clone = self.root / "clone"
        self.clone2 = self.root / "clone2"
        self.repo.mkdir()
        self.git(self.repo, ["init", "-q"])
        self.git(self.repo, ["checkout", "-q", "-b", "main"])
        self.git(self.repo, ["config", "user.name", "Dispatch Test"])
        self.git(self.repo, ["config", "user.email", "dispatch@example.invalid"])
        (self.repo / "README.md").write_text("test\n", encoding="utf-8")
        self.git(self.repo, ["add", "README.md"])
        self.git(self.repo, ["commit", "-q", "-m", "initial"])
        self.git(self.root, ["init", "-q", "--bare", str(self.bare)])
        self.git(self.repo, ["remote", "add", "origin", str(self.bare)])
        self.git(self.repo, ["push", "-q", "-u", "origin", "main"])
        self.git(self.root, ["clone", "-q", "-b", "main", str(self.bare), str(self.clone)])
        self.git(self.clone, ["config", "user.name", "Dispatch Test"])
        self.git(self.clone, ["config", "user.email", "dispatch@example.invalid"])

    def tearDown(self):
        self.temp.cleanup()

    def git(self, cwd, args):
        env = os.environ.copy()
        env["GIT_CONFIG_GLOBAL"] = os.devnull
        return subprocess.run(
            ["git", "-C", str(cwd), *args], check=True, text=True,
            capture_output=True, encoding="utf-8", env=env,
        )

    def cli(self, *args, repo=None, expected=0):
        stdout = io.StringIO()
        stderr = io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            result = dispatch.main(["--repo", str(repo or self.clone), *args])
        self.assertEqual(result, expected, msg=stdout.getvalue() + stderr.getvalue())
        return stdout.getvalue(), stderr.getvalue()

    def remote(self, *args):
        return self.git(self.bare, ["--git-dir", str(self.bare), *args]).stdout.strip()

    def claim_data(self, card):
        raw = self.remote("show", f"main:docs/dispatch/claims/{card}.json")
        return json.loads(raw)

    def claim(self, card="CARD-1", owner="session-1", branch="feature/card-1",
              repo=None, expected=0, extra=()):
        return self.cli(
            "claim", card, "--title", "Test card", "--owner", owner,
            "--branch", branch, "--scope", "docs/example.md", "--note", "started",
            *extra, repo=repo, expected=expected,
        )

    def test_open_claim_update_done_and_duplicate_is_rejected(self):
        self.cli("open", "CARD-1", "--title", "Test card", "--scope", "docs/example.md",
                 "--parent", "A01", "--note", "ready")
        self.assertEqual(self.claim_data("CARD-1")["status"], "open")
        self.claim()
        data = self.claim_data("CARD-1")
        self.assertEqual(data["status"], "running")
        self.assertEqual(data["owner"], "session-1")
        self.assertEqual(data["parent"], "A01")
        self.assertEqual(data["revision"], 2)
        self.assertEqual(len(data["history"]), 2)
        revision = data["revision"]

        self.claim(owner="session-2", branch="feature/other", expected=2)
        self.assertEqual(self.claim_data("CARD-1")["revision"], revision)

        self.cli("update", "CARD-1", "--status", "done", "--owner", "session-1", expected=2)
        self.cli("update", "CARD-1", "--status", "review", "--owner", "session-1",
                 "--commit", "abc123", "--evidence", "reports/test/verification.json")
        self.cli("update", "CARD-1", "--status", "done", "--owner", "integrator", "--force",
                 "--commit", "def456", "--evidence", "https://example.invalid/run/1",
                 "--note", "verified by integration")
        done = self.claim_data("CARD-1")
        self.assertEqual(done["status"], "done")
        self.assertEqual(done["owner"], "session-1")
        self.assertTrue(done["history"][-1]["forced"])
        self.assertEqual(done["history"][-1]["updated_by"], "integrator")
        self.assertEqual(done["commit"], "def456")
        self.assertEqual(done["evidence"][-1]["value"], "https://example.invalid/run/1")
        self.claim(owner="session-2", branch="feature/other", expected=2)
        self.cli("validate")

    def test_owner_release_force_recovery_and_reclaim(self):
        self.claim()
        self.cli("release", "CARD-1", "--owner", "session-2", "--reason", "not mine", expected=2)
        self.cli("release", "CARD-1", "--owner", "session-1", "--reason", "paused")
        released = self.claim_data("CARD-1")
        self.assertEqual(released["status"], "released")
        self.assertIsNone(released["owner"])
        active_list, _ = self.cli("list")
        self.assertNotIn("CARD-1", active_list)
        all_list, _ = self.cli("list", "--all")
        self.assertIn("CARD-1", all_list)
        self.claim(owner="session-2", branch="feature/card-1-take2")
        self.assertEqual(self.claim_data("CARD-1")["owner"], "session-2")
        self.assertEqual(self.claim_data("CARD-1")["scope"], ["docs/example.md"])

        self.cli("release", "CARD-1", "--owner", "integrator", "--force",
                 "--reason", "old session is gone; no unpushed work found")
        self.assertTrue(self.claim_data("CARD-1")["history"][-1]["forced"])

    def test_push_race_same_card_first_published_wins(self):
        self.git(self.root, ["clone", "-q", "-b", "main", str(self.bare), str(self.clone2)])
        self.git(self.clone2, ["config", "user.name", "Dispatch Test"])
        self.git(self.clone2, ["config", "user.email", "dispatch@example.invalid"])
        original_push = dispatch.push_commit
        raced = False

        def race_push(repo, remote, branch, commit):
            nonlocal raced
            if Path(repo).resolve() == self.clone.resolve() and not raced:
                raced = True
                env = os.environ.copy()
                env["GIT_CONFIG_GLOBAL"] = os.devnull
                result = subprocess.run([
                    sys.executable, str(SCRIPT), "--repo", str(self.clone2),
                    "claim", "RACE", "--title", "Race", "--owner", "session-2",
                    "--branch", "feature/race", "--scope", "docs/race.md",
                ], text=True, capture_output=True, encoding="utf-8", env=env)
                self.assertEqual(result.returncode, 0, msg=result.stderr)
            return original_push(repo, remote, branch, commit)

        dispatch.push_commit = race_push
        try:
            self.claim(card="RACE", owner="session-1", branch="feature/race", expected=2)
        finally:
            dispatch.push_commit = original_push
        data = self.claim_data("RACE")
        self.assertEqual(data["owner"], "session-2")
        self.assertEqual(data["revision"], 1)

    def test_push_conflict_retries_and_preserves_other_new_card(self):
        self.git(self.root, ["clone", "-q", "-b", "main", str(self.bare), str(self.clone2)])
        self.git(self.clone2, ["config", "user.name", "Dispatch Test"])
        self.git(self.clone2, ["config", "user.email", "dispatch@example.invalid"])
        original_push = dispatch.push_commit
        raced = False

        def race_push(repo, remote, branch, commit):
            nonlocal raced
            if Path(repo).resolve() == self.clone.resolve() and not raced:
                raced = True
                env = os.environ.copy()
                env["GIT_CONFIG_GLOBAL"] = os.devnull
                result = subprocess.run([
                    sys.executable, str(SCRIPT), "--repo", str(self.clone2),
                    "open", "OTHER", "--title", "Other", "--scope", "docs/other.md",
                ], text=True, capture_output=True, encoding="utf-8", env=env)
                self.assertEqual(result.returncode, 0, msg=result.stderr)
            return original_push(repo, remote, branch, commit)

        dispatch.push_commit = race_push
        try:
            self.claim(card="CARD-1")
        finally:
            dispatch.push_commit = original_push
        self.assertEqual(self.claim_data("CARD-1")["status"], "running")
        self.assertEqual(self.claim_data("OTHER")["status"], "open")
        board = self.remote("show", "main:docs/dispatch/BOARD.md")
        self.assertIn("CARD-1", board)
        self.assertIn("OTHER", board)
        self.cli("validate")

    def test_existing_remote_branch_requires_explicit_adoption(self):
        self.git(self.repo, ["push", "-q", "origin", "main:refs/heads/feature/existing"])
        self.claim(branch="feature/existing", expected=2)
        self.claim(branch="feature/existing", extra=("--adopt-existing",))
        self.assertEqual(self.claim_data("CARD-1")["status"], "running")

    def test_invalid_card_or_empty_title_does_not_publish(self):
        before = self.remote("rev-parse", "main")
        self.claim(card="../escape", expected=2)
        self.cli("open", "EMPTY-TITLE", "--title", "   ", "--scope", "docs/example.md", expected=2)
        self.assertEqual(self.remote("rev-parse", "main"), before)

    def test_dirty_worktree_is_not_touched(self):
        tracked = self.clone / "README.md"
        tracked.write_text("user modification\n", encoding="utf-8")
        (self.clone / "untracked.txt").write_text("keep me\n", encoding="utf-8")
        before = self.git(self.clone, ["status", "--porcelain"]).stdout
        self.claim()
        after = self.git(self.clone, ["status", "--porcelain"]).stdout
        self.assertEqual(after, before)
        self.assertEqual(tracked.read_text(encoding="utf-8"), "user modification\n")
        self.assertEqual((self.clone / "untracked.txt").read_text(encoding="utf-8"), "keep me\n")


if __name__ == "__main__":
    unittest.main()
