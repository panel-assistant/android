#!/usr/bin/env python3
"""Each CI job group runs every unit test exactly once (app/build.gradle.kts, hapaneld.testShard) and its other checks once."""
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
            legs = [leg['tasks'] for leg in job.get('strategy', {}).get('matrix', {}).get('include', [])
                    if ':app:testDebugUnitTest' in leg.get('tasks', '')]
            if legs:
                # A job without a shard runs them all.
                for tasks in legs:
                    self.assertNotRegex(tasks, r'--tests|(^| )(-x|--exclude-task) ', 'a leg that leaves tests out')
                sharded[name] = [(re.findall(r'hapaneld\.testShard=(\S+)', tasks) or ['1/1'])[0] for tasks in legs]
        self.assertEqual(set(sharded), {'build-self-hosted', 'unit-tests'})
        for name, specs in sharded.items():
            with self.subTest(job=name):
                self.assertEqual(sorted(specs), [f'{k}/{len(specs)}' for k in range(1, len(specs) + 1)])

    def test_the_once_per_workflow_checks_run_in_one_job(self):
        jobs = yaml.safe_load((ROOT / '.github/workflows/ci.yml').read_text())['jobs']
        for name in ('build-self-hosted', 'build'):
            with self.subTest(job=name):
                legs = [leg for leg in jobs[name]['strategy']['matrix']['include'] if leg.get('checks')]
                self.assertEqual(1, len(legs))


if __name__ == '__main__':
    unittest.main()
