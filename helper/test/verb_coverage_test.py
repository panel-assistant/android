#!/usr/bin/env python3
"""Prove verb-coverage.py passes on the live tree and fails when a verb lacks fuzz, unit or README coverage."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

HELPER = Path(__file__).resolve().parents[1]
SCRIPT = HELPER / 'test/verb-coverage.py'


def copy_helper_metadata(dst: Path) -> Path:
    for rel in ('README.md', 'src/commands.def', 'src/dispatch.c', 'fuzz/seeds.py'):
        target = dst / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(HELPER / rel, target)
    for header in (HELPER / 'src').glob('*.h'):
        shutil.copy2(header, dst / 'src' / header.name)
    test_dst = dst / 'test'
    test_dst.mkdir(parents=True, exist_ok=True)
    for test_file in (HELPER / 'test').iterdir():
        if test_file.is_file() and test_file.suffix in ('.c', '.h', '.py', '.sh'):
            shutil.copy2(test_file, test_dst / test_file.name)
    return dst


def run_check(helper_dir: Path, *extra: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(SCRIPT), '--helper', str(helper_dir), *extra],
        capture_output=True, text=True,
    )


class VerbCoverageGateTest(unittest.TestCase):
    def test_live_tree_passes_and_renders_every_verb(self):
        result = run_check(HELPER, '--table')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('verb coverage OK', result.stdout)
        self.assertIn('| `PING` |', result.stdout)
        self.assertIn('| `STKI2C` |', result.stdout)
        self.assertIn('| `EZSPPROBE` |', result.stdout)

    def test_uncovered_verb_fails_fuzz_unit_and_readme_checks(self):
        with tempfile.TemporaryDirectory() as tmp:
            copy = copy_helper_metadata(Path(tmp))
            with (copy / 'src/commands.def').open('a') as f:
                f.write('\nCOMMAND(UNCOVERED_SENTINEL, cmd_uncovered_sentinel)\n')
            with (copy / 'src/version.h').open('a') as f:
                f.write('\nvoid cmd_uncovered_sentinel(conn_ctx *ctx, const char *args);\n')
            result = run_check(copy)
            self.assertNotEqual(0, result.returncode, 'uncovered verb must fail gate')
            self.assertIn('without fuzz seed coverage: UNCOVERED_SENTINEL', result.stderr)
            self.assertIn('without wire-level unit test coverage: UNCOVERED_SENTINEL', result.stderr)
            self.assertIn('missing from helper/README.md Protocol table: UNCOVERED_SENTINEL', result.stderr)

    def test_fuzz_only_verb_fails_unit_check(self):
        with tempfile.TemporaryDirectory() as tmp:
            copy = copy_helper_metadata(Path(tmp))
            with (copy / 'src/commands.def').open('a') as f:
                f.write('\nCOMMAND(FUZZONLY_SENTINEL, cmd_fuzzonly_sentinel)\n')
            with (copy / 'src/version.h').open('a') as f:
                f.write('\nvoid cmd_fuzzonly_sentinel(conn_ctx *ctx, const char *args);\n')
            seeds = copy / 'fuzz/seeds.py'
            seeds.write_text(seeds.read_text().replace("noargs = set('", "noargs = set('FUZZONLY_SENTINEL "))
            readme = copy / 'README.md'
            readme.write_text(readme.read_text().replace('| `PING` |', '| `FUZZONLY_SENTINEL` | x | y |\n| `PING` |'))
            result = run_check(copy)
            self.assertNotEqual(0, result.returncode, 'verb with fuzz but no unit test must fail')
            self.assertNotIn('without fuzz seed coverage', result.stderr)
            self.assertIn('without wire-level unit test coverage: FUZZONLY_SENTINEL', result.stderr)

    def test_unit_only_verb_fails_fuzz_check(self):
        with tempfile.TemporaryDirectory() as tmp:
            copy = copy_helper_metadata(Path(tmp))
            with (copy / 'src/commands.def').open('a') as f:
                f.write('\nCOMMAND(UNITONLY_SENTINEL, cmd_unitonly_sentinel)\n')
            with (copy / 'src/version.h').open('a') as f:
                f.write('\nvoid cmd_unitonly_sentinel(conn_ctx *ctx, const char *args);\n')
            with (copy / 'test/unit.c').open('a') as f:
                f.write('\n/* test */ static const char *s = "UNITONLY_SENTINEL";\n')
            readme = copy / 'README.md'
            readme.write_text(readme.read_text().replace('| `PING` |', '| `UNITONLY_SENTINEL` | x | y |\n| `PING` |'))
            result = run_check(copy)
            self.assertNotEqual(0, result.returncode, 'verb with unit test but no fuzz seed must fail')
            self.assertIn('without fuzz seed coverage: UNITONLY_SENTINEL', result.stderr)
            self.assertNotIn('without wire-level unit test coverage', result.stderr)


if __name__ == '__main__':
    unittest.main()
