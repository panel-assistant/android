#!/usr/bin/env python3
"""ci.yml fuzzes the helper only when a pull request or push changes helper/ or ci.yml, or a person runs it."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = yaml.safe_load((ROOT / '.github/workflows/ci.yml').read_text())
STEP = next(step for step in WORKFLOW['jobs']['changes']['steps'] if step.get('id') == 'diff')['run']


def git(cwd, *args):
    return subprocess.run(['git', '-c', 'user.name=CI test', '-c', 'user.email=ci@example.invalid', '-c', 'commit.gpgsign=false', *args],
                          cwd=cwd, check=True, capture_output=True, text=True).stdout.strip()


class HelperFuzzPaths(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.root = Path(cls.temp.name)
        cls.source = cls.root / 'source'
        cls.source.mkdir()
        git(cls.source, 'init', '-q', '-b', 'main')
        cls.commits = {}

        def commit(name, path, text):
            target = cls.source / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
            git(cls.source, 'add', '.')
            git(cls.source, 'commit', '-qm', name)
            cls.commits[name] = git(cls.source, 'rev-parse', 'HEAD')

        commit('base', 'helper/src/daemon.c', 'a\n')
        commit('kotlin', 'app/src/main/kotlin/K.kt', 'k\n')
        commit('helper', 'helper/src/daemon.c', 'b\n')
        commit('docs', 'README.md', 'docs\n')
        commit('workflow', '.github/workflows/ci.yml', 'w\n')
        commit('other-workflow', '.github/workflows/lint.yml', 'l\n')
        # Pull request checkouts are GitHub's test merges: HEAD^1 is the base, HEAD^2 the pull request.
        for name, path in (('pr-docs', 'docs/guide.md'), ('pr-helper', 'helper/fuzz/run.sh'), ('pr-rename-out', None)):
            git(cls.source, 'checkout', '-q', '-b', name, cls.commits['base'])
            if path:
                commit(name + '-change', path, name + '\n')
            else:
                git(cls.source, 'mv', 'helper/src/daemon.c', 'moved.c')
                git(cls.source, 'commit', '-qm', name + '-change')
            git(cls.source, 'checkout', '-q', 'main')
            git(cls.source, 'merge', '-q', '--no-ff', '-m', name, name)
            cls.commits[name] = git(cls.source, 'rev-parse', 'HEAD')
        # A helper file moved out of helper/ still changes the helper; git's rename detection would list only its new path.
        git(cls.source, 'mv', 'helper/fuzz/run.sh', 'outside.sh')
        git(cls.source, 'commit', '-qm', 'rename-out')
        cls.commits['rename-out'] = git(cls.source, 'rev-parse', 'HEAD')

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def outputs(self, event, before, head, merge_parent=None):
        """Run the step as GitHub would: a depth-2 checkout of head, the event name and the push's before."""
        work = Path(tempfile.mkdtemp(dir=self.root))
        git(work, 'init', '-q')
        git(work, 'remote', 'add', 'origin', f'file://{self.source}')
        git(work, 'fetch', '-q', '--depth=2', 'origin', head)
        git(work, 'checkout', '-q', 'FETCH_HEAD')
        output = work / 'output'
        output.touch()
        env = os.environ | {'EVENT': event, 'BEFORE': before, 'GITHUB_OUTPUT': str(output), 'GITHUB_STEP_SUMMARY': os.devnull}
        subprocess.run(['bash', '-e', '-c', STEP], cwd=work, env=env, check=True, capture_output=True, text=True)
        return dict(line.split('=', 1) for line in output.read_text().splitlines())

    def test_a_push_fuzzes_when_any_commit_it_brings_changes_the_helper_or_ci_yml(self):
        c = self.commits
        self.assertEqual('true', self.outputs('push', c['kotlin'], c['docs'])['fuzz'], 'a helper commit inside the push')
        self.assertEqual('true', self.outputs('push', c['docs'], c['workflow'])['fuzz'])
        self.assertEqual('false', self.outputs('push', c['helper'], c['docs'])['fuzz'])
        self.assertEqual('false', self.outputs('push', c['base'], c['kotlin'])['fuzz'])
        self.assertEqual('false', self.outputs('push', c['workflow'], c['other-workflow'])['fuzz'])
        self.assertEqual('true', self.outputs('push', c['pr-rename-out'], c['rename-out'])['fuzz'], 'a helper file moved out')
        # The helper suites themselves still run on every push.
        self.assertEqual('true', self.outputs('push', c['helper'], c['docs'])['host'])

    def test_a_pull_request_fuzzes_only_when_it_changes_the_helper_or_ci_yml(self):
        c = self.commits
        self.assertEqual({'host': 'false', 'fuzz': 'false'}, self.outputs('pull_request', '', c['pr-docs']))
        self.assertEqual({'host': 'true', 'fuzz': 'true'}, self.outputs('pull_request', '', c['pr-helper']))
        self.assertEqual({'host': 'true', 'fuzz': 'true'}, self.outputs('pull_request', '', c['pr-rename-out']), 'a helper file moved out')

    def test_an_unreadable_push_and_a_manual_run_fuzz(self):
        c = self.commits
        self.assertEqual('true', self.outputs('push', '0' * 40, c['docs'])['fuzz'], 'a new branch')
        self.assertEqual('true', self.outputs('push', 'f' * 40, c['docs'])['fuzz'], 'a before commit the remote lacks')
        self.assertEqual('true', self.outputs('push', '', c['docs'])['fuzz'])
        self.assertEqual('true', self.outputs('workflow_dispatch', '', c['docs'])['fuzz'])

    def test_the_unit_tests_and_corpus_cache_follow_the_fuzz_output(self):
        steps = {step.get('name'): step for step in WORKFLOW['jobs']['helper']['steps']}
        self.assertIn("needs.changes.outputs.fuzz == 'true'", steps['Unit tests']['env']['FUZZ_SECONDS'])
        self.assertTrue(steps['Unit tests']['env']['FUZZ_SECONDS'].endswith("|| '0' }}"))
        self.assertIn("needs.changes.outputs.fuzz == 'true'", steps['Restore robustness corpus']['if'])
        self.assertIn("needs.changes.outputs.fuzz == 'true'", steps['Save robustness corpus']['if'])
        checkout = WORKFLOW['jobs']['changes']['steps'][0]
        self.assertIn("github.event_name == 'push'", checkout['if'])


if __name__ == '__main__':
    unittest.main()
