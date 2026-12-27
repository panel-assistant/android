"""Exercise the sleep guard against real Git trees and working files."""

import subprocess
import tempfile
import unittest
from contextlib import chdir
from pathlib import Path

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
