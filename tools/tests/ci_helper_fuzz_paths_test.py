#!/usr/bin/env python3
"""Per-change CI runs helper units and deterministic corpus replay, never libFuzzer."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW_DIR = ROOT / '.github/workflows'
WORKFLOW = yaml.safe_load((WORKFLOW_DIR / 'ci.yml').read_text())
STEP = next(step for step in WORKFLOW['jobs']['changes']['steps'] if step.get('id') == 'diff')['run']


def git(cwd, *args):
    return subprocess.run(
        ['git', '-c', 'user.name=CI test', '-c', 'user.email=ci@example.invalid', '-c', 'commit.gpgsign=false', *args],
        cwd=cwd, check=True, capture_output=True, text=True,
    ).stdout.strip()


class HelperCiFuzzPolicy(unittest.TestCase):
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
        # Pull request checkouts are GitHub's test merges: HEAD^1 is the base, HEAD^2 the pull request.
        for name, path in (
            ('pr-docs', 'docs/guide.md'),
            ('pr-helper', 'helper/fuzz/run.sh'),
            ('pr-kotlin', 'app/src/main/kotlin/K.kt'),
            ('pr-workflow', '.github/workflows/ci.yml'),
            ('pr-rename-out', None),
        ):
            git(cls.source, 'checkout', '-q', '-b', name, cls.commits['base'])
            if path:
                commit(name + '-change', path, name + '\n')
            else:
                # A helper file moved out of helper/ still changes the helper; rename detection would hide it.
                git(cls.source, 'mv', 'helper/src/daemon.c', 'moved.c')
                git(cls.source, 'commit', '-qm', name + '-change')
            git(cls.source, 'checkout', '-q', 'main')
            git(cls.source, 'merge', '-q', '--no-ff', '-m', name, name)
            cls.commits[name] = git(cls.source, 'rev-parse', 'HEAD')

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def outputs(self, event, head):
        """Run the step as GitHub would: a depth-2 checkout of head and the event name."""
        work = Path(tempfile.mkdtemp(dir=self.root))
        git(work, 'init', '-q')
        git(work, 'remote', 'add', 'origin', f'file://{self.source}')
        git(work, 'fetch', '-q', '--depth=2', 'origin', head)
        git(work, 'checkout', '-q', 'FETCH_HEAD')
        output = work / 'output'
        output.touch()
        env = os.environ | {'EVENT': event, 'GITHUB_OUTPUT': str(output), 'GITHUB_STEP_SUMMARY': os.devnull}
        subprocess.run(['bash', '-e', '-c', STEP], cwd=work, env=env, check=True, capture_output=True, text=True)
        return dict(line.split('=', 1) for line in output.read_text().splitlines())

    def test_pull_request_runs_helper_suites_only_on_helper_workflow_or_kotlin_changes(self):
        c = self.commits
        self.assertEqual({'host': 'false'}, self.outputs('pull_request', c['pr-docs']))
        self.assertEqual({'host': 'true'}, self.outputs('pull_request', c['pr-helper']))
        self.assertEqual({'host': 'true'}, self.outputs('pull_request', c['pr-kotlin']))
        self.assertEqual({'host': 'true'}, self.outputs('pull_request', c['pr-workflow']))
        self.assertEqual({'host': 'true'}, self.outputs('pull_request', c['pr-rename-out']), 'a helper file moved out')

    def test_push_and_manual_dispatch_run_helper_suites_without_fuzz_output(self):
        c = self.commits
        self.assertEqual({'host': 'true'}, self.outputs('push', c['pr-docs']))
        self.assertEqual({'host': 'true'}, self.outputs('workflow_dispatch', c['pr-docs']))
        checkout = WORKFLOW['jobs']['changes']['steps'][0]
        self.assertEqual("github.event_name == 'pull_request'", checkout['if'])

    def test_no_github_workflow_runs_libfuzzer_or_caches_fuzz_corpora(self):
        forbidden = ('HELPER_FUZZ_SECONDS', 'FUZZ_SECONDS', '--libfuzzer', '-fsanitize=fuzzer', 'helper-fuzz-corpus')
        for path in sorted(WORKFLOW_DIR.glob('*.yml')):
            text = path.read_text()
            for token in forbidden:
                self.assertFalse(token in text, f'{path.name} must not reference {token}')
        self.assertEqual(['host'], list(WORKFLOW['jobs']['changes']['outputs'].keys()))
        steps = {step.get('name'): step for step in WORKFLOW['jobs']['helper']['steps']}
        self.assertNotIn('Restore robustness corpus', steps)
        self.assertNotIn('Save robustness corpus', steps)
        self.assertNotIn('Upload robustness failure inputs', steps)
        self.assertIn('make -C helper test', steps['Unit tests']['run'])

    def test_make_helper_test_includes_deterministic_corpus_replay_without_libfuzzer(self):
        for extra in ([], ['FUZZ_SECONDS=35']):
            proc = subprocess.run(
                ['make', '-C', str(ROOT / 'helper'), '-qp', 'test-binaries', 'test-units', *extra],
                capture_output=True, text=True,
            )
            self.assertIn(proc.returncode, (0, 1), proc.stderr)
            db = proc.stdout
            units_line = next(line for line in db.splitlines() if line.startswith('test-units:'))
            self.assertFalse('run-fuzz-' in units_line, f'test-units must not include libFuzzer runs ({extra})')
            self.assertFalse('--libfuzzer' in db, f'make test database must not invoke libFuzzer ({extra})')
            for target in ('parser', 'recovery', 'cdprelay', 'ezsp', 'sensors'):
                self.assertIn(f'run-corpus-{target}', units_line.split())
                dry = subprocess.run(
                    ['make', '-C', str(ROOT / 'helper'), '-n', f'run-corpus-{target}', *extra],
                    check=True, capture_output=True, text=True,
                ).stdout
                self.assertIn(f'./fuzz/run.sh --target {target} 0', dry)
                self.assertFalse('--libfuzzer' in dry, f'run-corpus-{target} must not invoke libFuzzer')


if __name__ == '__main__':
    unittest.main()
