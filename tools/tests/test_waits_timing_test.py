from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from tools.check_test_waits import slow_classes


class ClassTimingTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.results = Path(directory.name)
        self.main = self.results / "testDebugUnitTest"
        self.main.mkdir()

    def test_only_classes_over_the_limit_fail_even_if_individual_tests_are_fast(self):
        caller = self.results / "testWebViewCaller"
        caller.mkdir()
        for task, name, seconds in ((self.main, "AtLimit", 75), (caller, "OverLimit", 75.001)):
            (task / f"TEST-{name}.xml").write_text(
                f'<testsuite name="sample.{name}" time="{seconds}">'
                '<testcase name="fast" time="0.1"/></testsuite>'
            )
        error, = slow_classes(self.results)
        for detail in ("sample.OverLimit", "75.001s", "75s"):
            self.assertIn(detail, error)

    def test_missing_or_unusable_reports_fail(self):
        self.assertTrue(list(slow_classes(self.results)))
        self.main.rename(self.results / "testHaWebSocketTls")
        (self.results / "testHaWebSocketTls/TEST-Tls.xml").write_text('<testsuite name="Tls" time="1"/>')
        self.assertTrue(list(slow_classes(self.results)))
        self.main.mkdir()
        report = self.main / "TEST-example.xml"
        for xml in ("<broken", '<testsuite name="Example"/>', '<testsuite name="Example" time="NaN"/>'):
            with self.subTest(xml=xml):
                report.write_text(xml)
                error, = slow_classes(self.results)
                self.assertIn(report.name, error)
