#!/usr/bin/env python3
"""The unit-test jobs of each CI job group together run every shard exactly once (app/build.gradle.kts, hapaneld.testShard)."""
from pathlib import Path
import re
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]


class UnitTestShards(unittest.TestCase):
    def test_no_shard_is_left_out_or_run_twice(self):
        jobs = yaml.safe_load((ROOT / '.github/workflows/ci.yml').read_text())['jobs']
        sharded = {}
        for name, job in jobs.items():
            legs = job.get('strategy', {}).get('matrix', {}).get('include', [])
            specs = re.findall(r'hapaneld\.testShard=(\d+)(?:-(\d+))?/(\d+)', ' '.join(leg.get('tasks', '') for leg in legs))
            if specs:
                sharded[name] = specs
        self.assertEqual(set(sharded), {'build-self-hosted', 'unit-tests'})
        for name, specs in sharded.items():
            with self.subTest(job=name):
                self.assertEqual(len({count for _, _, count in specs}), 1, 'one job group, one number of shards')
                run = sorted(k for first, last, _ in specs for k in range(int(first), int(last or first) + 1))
                self.assertEqual(run, list(range(1, int(specs[0][2]) + 1)))


if __name__ == '__main__':
    unittest.main()
