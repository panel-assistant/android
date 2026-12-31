"""Exercise the sleep guard against real Git trees and working files."""

import os
import shutil
import subprocess
import tempfile
import unittest
from contextlib import chdir
from pathlib import Path

import yaml

from tools.check_test_waits import new_sleeps


class SleepGuardTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(chdir(self.enterContext(tempfile.TemporaryDirectory())))
        subprocess.run(["git", "init", "-q"], check=True)
        self.test = Path("app/src/test/kotlin/QueueTest.kt")
        self.test.parent.mkdir(parents=True)
        self.test.write_text("fun test() { Thread.sleep(minOf(n, 10)) }\n")
        subprocess.run(["git", "add", "."], check=True)
        self.base = subprocess.check_output(["git", "write-tree"], text=True).strip()

    def test_moved_test_keeps_only_its_existing_sleep(self):
        moved = Path("lib/src/test/kotlin/QueueTest.kt")
        moved.parent.mkdir(parents=True)
        self.test.rename(moved)
        subprocess.run(["git", "add", "-A"], check=True)
        self.assertEqual([], list(new_sleeps(self.base)))
        moved.write_text(moved.read_text() + "fun more() { Thread.sleep(1) }\n")
        errors = list(new_sleeps(self.base))
        self.assertEqual(1, len(errors))
        self.assertIn(f"{moved}:2:", errors[0])

    def test_duplicate_on_same_line_and_changed_argument(self):
        self.test.write_text("Thread.sleep(minOf(n,10)); Thread.sleep(minOf(n,10))\n")
        self.assertEqual(1, len(list(new_sleeps(self.base))))
        self.test.write_text("Thread.sleep(minOf(n, 100))\n")
        self.assertIn("100", next(new_sleeps(self.base)))

    def test_only_code_in_test_sources_counts(self):
        self.test.write_text('''// Thread.sleep(2)
val example = """Thread.sleep(3)
TimeUnit.SECONDS.sleep(4)"""
val name = "Thread.sleep(5)"
/* Thread.sleep(6) */
''')
        Path("src/main/java").mkdir(parents=True)
        Path("src/main/java/Main.java").write_text("Thread.sleep(3);")
        java = Path("app/src/geckoTest/java/Example.java")
        java.parent.mkdir(parents=True)
        java.write_text("java.util.concurrent.TimeUnit.SECONDS\n  .sleep(/* reason */ 2);")
        errors = list(new_sleeps(self.base))
        self.assertEqual(1, len(errors))
        self.assertIn(f"{java}:1:", errors[0])

    def test_imported_sleep_calls(self):
        for source, call in (
            ("import java.util.concurrent.TimeUnit.SECONDS", "SECONDS.sleep(3)"),
            ("import java.util.concurrent.TimeUnit.*", "MILLISECONDS.sleep(2)"),
            ("import java.lang.Thread.sleep", "sleep(1)"),
            ("import android.os.SystemClock.sleep", "sleep(4)"),
        ):
            with self.subTest(source=source):
                self.test.write_text(f"{source}\nfun test() {{ {call} }}")
                self.assertIn(f"{self.test}:2: new {call}", "\n".join(new_sleeps(self.base)))

        self.test.write_text("// import java.lang.Thread.sleep\nfun test() { sleep(5) }")
        java = Path("src/test/java/ClockTest.java")
        java.parent.mkdir(parents=True)
        java.write_text(
            "import static java.lang.Thread.sleep;\n"
            "class ClockTest { void run() throws Exception { sleep(6); } }"
        )
        errors = list(new_sleeps(self.base))
        self.assertEqual(1, len(errors))
        self.assertIn(f"{java}:2: new sleep(6)", errors[0])

    def test_quotes_at_raw_string_boundary_do_not_hide_a_sleep(self):
        self.test.write_text('''fun test() {
    val s = """"quoted""""
    Thread.sleep(1)
    val b = "Thread.sleep(2)"
}''')
        errors = list(new_sleeps(self.base))
        self.assertEqual(1, len(errors))
        self.assertIn(f"{self.test}:3: new Thread.sleep(1)", errors[0])

    def test_apostrophe_in_kotlin_test_name_does_not_hide_later_calls(self):
        self.test.write_text("""fun `the owner's Area is written back`() {
    Thread.sleep(4321)
    val message = "Home Assistant's Area wins"
}""")
        errors = list(new_sleeps(self.base))
        self.assertEqual(1, len(errors))
        self.assertIn(f"{self.test}:2: new Thread.sleep(4321)", errors[0])

    def test_pull_request_ignores_previous_head_but_push_checks_the_whole_batch(self):
        root = Path(__file__).resolve().parents[2]
        workflow = yaml.safe_load((root / ".github/workflows/ci.yml").read_text())
        steps = workflow["jobs"]["host-contracts"]["steps"]
        step, = (s["run"] for s in steps if "check_test_waits.py" in s.get("run", ""))
        Path("tools").mkdir()
        shutil.copy(root / "tools/check_test_waits.py", "tools")
        commit = ["git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                  "commit", "-qm", "fixture", "--no-gpg-sign"]
        subprocess.run(commit, check=True)
        self.test.write_text("fun test() { Thread.sleep(42) }")
        subprocess.run(commit + ["-a"], check=True)

        def run(event, before):
            return subprocess.run(["bash", "-e", "-c", step], capture_output=True, text=True,
                                  env=dict(os.environ, GITHUB_EVENT_NAME=event, BEFORE=before))

        previous_head = "b" * 40
        self.assertIn("Thread.sleep(42)", run("pull_request", previous_head).stderr)
        subprocess.run(commit + ["--allow-empty"], check=True)
        pr = run("pull_request", previous_head)
        self.assertEqual(0, pr.returncode, pr.stderr)
        push = run("push", self.base)
        self.assertEqual(1, push.returncode)
        self.assertIn("Thread.sleep(42)", push.stderr)

        # A release push carries commits that were each checked when they were made.
        Path("app").mkdir(exist_ok=True)
        Path("app/version.properties").write_text("versionName=1.0.0\n")
        subprocess.run(["git", "add", "app/version.properties"], check=True)
        subprocess.run(commit, check=True)
        release = run("push", self.base)
        self.assertEqual(0, release.returncode, release.stderr)
