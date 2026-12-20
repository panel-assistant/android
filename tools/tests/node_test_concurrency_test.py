#!/usr/bin/env python3
"""A node --test run over several browser test files caps how many run at once.

Without --test-concurrency, node runs one file per CPU it sees, and most tools/test files start their own
Chromium. A container sees every host core, so one job started 15 browsers on two CPUs.
"""
from pathlib import Path
import json
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]


class NodeTestConcurrency(unittest.TestCase):
    def test_multi_file_runs_cap_concurrency(self):
        runs = []
        for workflow in sorted((ROOT / '.github/workflows').glob('*.yml')):
            for number, line in enumerate(workflow.read_text().splitlines(), 1):
                if re.search(r'\bnode --test\b', line) and ('"${tests[@]}"' in line or '*.test.mjs' in line):
                    runs.append((f'{workflow.name}:{number}', line))
        scripts = json.loads((ROOT / 'tools/test/package.json').read_text())['scripts']
        runs.append(('tools/test/package.json test', scripts['test']))
        self.assertGreaterEqual(len(runs), 3)
        for where, line in runs:
            self.assertIn('--test-concurrency=4', line, where)


if __name__ == '__main__':
    unittest.main()
