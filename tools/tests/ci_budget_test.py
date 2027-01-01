"""The CI budget check (.github/scripts/check_ci_budget.py) must be able to go red.

The script began as the one ha-integration runs; these tests pin the behaviour this
repository relies on: a workflow's wall-clock median and each set-up step's median
against .github/ci-budget.json, warnings on a push, never a failure from --this-run.

Source-text reason for the workflow tests at the end: the YAML files and the budget
JSON are the artifacts GitHub Actions consumes; their triggers and jobs are the contract.
"""

import contextlib
import importlib.util
import io
import json
import os
import subprocess
import tempfile
import unittest
import urllib.error
from datetime import UTC, datetime, timedelta
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs, urlparse


ROOT = Path(__file__).resolve().parents[2]
_SPEC = importlib.util.spec_from_file_location(
    "check_ci_budget", ROOT / ".github/scripts/check_ci_budget.py"
)
check_ci_budget = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(check_ci_budget)

RULE = {
    "budget_seconds": 10,
    "prefixes": ["Set up ", "Install ", "Restore "],
    "exempt": {
        "Initialize unavoidable": "reason",
        "hosted / Install Android build toolchain": "no cache on this runner",
    },
}


def _load_yaml(path):
    """PyYAML where installed; otherwise Ruby's, which every GitHub-hosted image carries."""
    try:
        import yaml
    except ImportError:
        script = "puts JSON.dump(YAML.safe_load(File.read(ARGV[0]), aliases: true))"
        loaded = json.loads(subprocess.check_output(["ruby", "-ryaml", "-rjson", "-e", script, str(path)]))
        if "true" in loaded:
            loaded[True] = loaded.pop("true")
        return loaded
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def _run(started, finished, **extra):
    return {"run_started_at": started, "updated_at": finished, **extra}


def _step(name, seconds, conclusion="success"):
    return {
        "name": name,
        "conclusion": conclusion,
        "started_at": "2026-11-10T00:00:00Z",
        "completed_at": f"2026-11-10T00:00:{seconds:02d}Z",
    }


def _job(name, *steps, status="completed"):
    return {"name": name, "status": status, "steps": list(steps)}


def _main(argv, fetch, env):
    out = io.StringIO()
    with mock.patch.object(check_ci_budget, "_fetch", fetch), mock.patch.dict(
        os.environ, env, clear=False
    ), contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
        result = check_ci_budget.main(argv)
    return result, out.getvalue()


class _Reply:
    """What urlopen returns: a context manager whose read() is the JSON body."""

    def __init__(self, body):
        self.body = body

    def __enter__(self):
        return self

    def __exit__(self, *_):
        return False

    def read(self):
        return json.dumps(self.body).encode()


def _server_error(url, code):
    return urllib.error.HTTPError(url, code, "Bad Gateway", {}, None)


def _weekly_over_http(budget_file, replies):
    """Run the weekly check through the real _fetch; replies(url, attempt) answers or raises."""
    attempts = {}
    sleeps = []

    def urlopen(request, timeout=None):
        url = request.full_url
        attempts[url] = attempts.get(url, 0) + 1
        return _Reply(replies(url, attempts[url]))

    out = io.StringIO()
    with mock.patch.object(check_ci_budget.urllib.request, "urlopen", urlopen), mock.patch.object(
        check_ci_budget.time, "sleep", sleeps.append
    ), mock.patch.dict(os.environ, {"GITHUB_TOKEN": "t"}, clear=False), contextlib.redirect_stdout(
        out
    ), contextlib.redirect_stderr(io.StringIO()):
        result = check_ci_budget.main(["--repository", "example/repo", "--budget-file", str(budget_file)])
    return result, out.getvalue(), sleeps, attempts


def _github(url, jobs=lambda run_id: [_job("unit", _step("Set up JDK 17", 4))], runs=3):
    """A small repository: one budgeted workflow, CI, with `runs` five-minute push runs, newest first."""
    path = urlparse(url).path
    if path.endswith("/actions/workflows"):
        return {"workflows": [{"name": "CI", "id": 7}]}
    if path.endswith("/jobs"):
        return {"jobs": jobs(int(path.split("/")[-2]))}
    return {"workflow_runs": [_run("2026-11-10T00:00:00Z", "2026-11-10T00:05:00Z", id=n) for n in range(runs)]}


class WallClockTest(unittest.TestCase):
    def test_median_over_budget_is_over_and_at_budget_passes(self):
        self.assertEqual(
            check_ci_budget.verdicts({"CI": 401.0}, {"CI": 400}),
            [("over", "CI", 401.0, 400)],
        )
        self.assertEqual(
            check_ci_budget.verdicts({"CI": 400.0}, {"CI": 400}),
            [("ok", "CI", 400.0, 400)],
        )

    def test_absence_of_data_is_not_a_pass(self):
        self.assertEqual(
            check_ci_budget.verdicts({"CI": None}, {"CI": 400}),
            [("no-data", "CI", None, 400)],
        )

    def test_unusable_runs_are_not_measured(self):
        for run in (
            {"updated_at": "2026-09-12T16:13:06Z"},
            _run("not a timestamp", "2026-09-12T16:13:06Z"),
            _run("2026-09-12T16:13:06Z", "2026-09-12T16:10:02Z"),
        ):
            self.assertIsNone(check_ci_budget.run_seconds(run))


class SetupStepTest(unittest.TestCase):
    def test_a_slow_setup_step_is_reported_and_work_is_not(self):
        times = check_ci_budget.setup_step_times(
            [_job("unit", _step("Install Android build toolchain", 28), _step("Run debug unit tests", 59))],
            RULE,
        )
        self.assertEqual(
            check_ci_budget.slow_setup_steps([times], 10),
            [("unit", "Install Android build toolchain", 28.0)],
        )

    def test_a_step_at_its_budget_passes(self):
        times = check_ci_budget.setup_step_times([_job("unit", _step("Set up JDK 17", 10))], RULE)
        self.assertEqual(check_ci_budget.slow_setup_steps([times], 10), [])

    def test_a_job_scoped_exemption_holds_only_in_that_job(self):
        """The toolchain install is cached on Blacksmith, not on the hosted runner."""
        times = check_ci_budget.setup_step_times(
            [
                _job("hosted", _step("Install Android build toolchain", 30)),
                _job("blacksmith", _step("Install Android build toolchain", 30)),
            ],
            RULE,
        )
        self.assertEqual(times, {("blacksmith", "Install Android build toolchain"): 30.0})

    def test_a_skipped_install_cost_nothing_and_one_cold_run_does_not_fail(self):
        samples = [
            check_ci_budget.setup_step_times([_job("unit", _step("Restore SDK", s, c))], RULE)
            for s, c in [(40, "success"), (40, "skipped"), (3, "success")]
        ]
        self.assertEqual(check_ci_budget.slow_setup_steps(samples, 10), [])

    def test_an_unfinished_job_is_left_out(self):
        times = check_ci_budget.setup_step_times(
            [_job("budget", _step("Set up job", 30), status="in_progress")], RULE
        )
        self.assertEqual(times, {})


class ModesTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.budget = Path(self.dir.name) / "budget.json"
        self.summary = Path(self.dir.name) / "summary.md"

    def test_this_run_warns_on_a_slow_setup_step_and_never_fails(self):
        created = datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")
        self.budget.write_text(json.dumps({"sample_size": 10, "budgets": {"CI": 400}, "setup_step": RULE}))

        def fetch(url, _token):
            if "/jobs" in url:
                return {"jobs": [_job("unit", _step("Install Android build toolchain", 28))]}
            return {"created_at": created}

        env = {
            "GITHUB_TOKEN": "t",
            "GITHUB_RUN_ID": "99",
            "GITHUB_WORKFLOW": "CI",
            "GITHUB_STEP_SUMMARY": str(self.summary),
        }
        args = ["--this-run", "--repository", "example/repo", "--budget-file", str(self.budget)]
        result, out = _main(args, fetch, env)
        self.assertEqual(result, 0)
        self.assertIn("::warning title=CI budget::Set-up step 'Install Android build toolchain' in job 'unit' took 28s", out)
        self.assertNotIn("CI took", out)
        self.assertIn("Install Android build toolchain", self.summary.read_text())

        def broken(_url, _token):
            raise OSError("HTTP Error 502")

        result, out = _main(args, broken, env)
        self.assertEqual(result, 0)
        self.assertIn("not checked", out)

    def test_this_run_over_its_wall_budget_is_warned(self):
        created = (datetime.now(UTC) - timedelta(seconds=3600)).strftime("%Y-%m-%dT%H:%M:%SZ")
        self.budget.write_text(json.dumps({"sample_size": 10, "budgets": {"CI": 400}}))
        env = {"GITHUB_TOKEN": "t", "GITHUB_RUN_ID": "99", "GITHUB_WORKFLOW": "CI"}
        result, out = _main(
            ["--this-run", "--repository", "example/repo", "--budget-file", str(self.budget)],
            lambda _u, _t: {"created_at": created},
            env,
        )
        self.assertEqual(result, 0)
        self.assertIn("::warning title=CI budget::CI took", out)

    def test_the_weekly_check_counts_push_runs_and_fails_on_a_slow_setup_step(self):
        self.budget.write_text(json.dumps({"sample_size": 3, "budgets": {"CI": 400}, "setup_step": RULE}))
        for seconds, failed in ((25, True), (4, False)):
            queries = []

            def fetch(url, _token, seconds=seconds):
                parsed = urlparse(url)
                if parsed.path.endswith("/actions/workflows"):
                    return {"workflows": [{"name": "CI", "id": 7}]}
                if parsed.path.endswith("/jobs"):
                    return {"jobs": [_job("unit", _step("Set up JDK 17", seconds))]}
                queries.append(parse_qs(parsed.query))
                return {"workflow_runs": [_run("2026-11-10T00:00:00Z", "2026-11-10T00:05:00Z", id=n) for n in range(3)]}

            result, out = _main(
                ["--repository", "example/repo", "--budget-file", str(self.budget)],
                fetch,
                {"GITHUB_TOKEN": "t"},
            )
            self.assertEqual(queries[0]["event"], ["push"])
            self.assertEqual(queries[0]["branch"], ["main"])
            self.assertEqual(result, 1 if failed else 0, out)
            self.assertEqual("SETUP    CI / unit / Set up JDK 17: median 25s" in out, failed)


    def test_the_weekly_median_leaves_out_the_budget_job(self):
        # The reporter runs last; a 29 s run reported by a 10 s budget job measures 29 s.
        self.budget.write_text(json.dumps({"sample_size": 3, "budgets": {"CI": 35}}))

        def fetch(url, _token):
            path = urlparse(url).path
            if path.endswith("/actions/workflows"):
                return {"workflows": [{"name": "CI", "id": 7}]}
            if path.endswith("/jobs"):
                return {"jobs": [{"name": "build", "completed_at": "2026-11-11T11:48:56Z"},
                                 {"name": "budget", "completed_at": "2026-11-11T11:49:05Z"}]}
            return {"workflow_runs": [_run("2026-11-11T11:48:27Z", "2026-11-11T11:49:06Z", id=n) for n in range(3)]}

        result, out = _main(["--repository", "example/repo", "--budget-file", str(self.budget)], fetch,
                            {"GITHUB_TOKEN": "t"})
        self.assertEqual(result, 0, out)
        self.assertIn("median 29s", out)


class TransientApiErrorTest(unittest.TestCase):
    """GitHub answered one request of the weekly check with a 502 on 2026-11-30 and the run failed."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.budget = Path(self.dir.name) / "budget.json"
        self.budget.write_text(json.dumps({"sample_size": 3, "budgets": {"CI": 400}, "setup_step": RULE}))

    def test_the_weekly_check_tries_again_after_a_server_error(self):
        def replies(url, attempt):
            if url.endswith("/runs/1/jobs?filter=latest&per_page=100") and attempt == 1:
                raise _server_error(url, 502)
            return _github(url)

        result, out, sleeps, attempts = _weekly_over_http(self.budget, replies)
        self.assertEqual(result, 0, out)
        self.assertIn("ok       CI: median 300s", out)
        self.assertEqual(sleeps, [2])
        self.assertEqual(sorted(attempts.values()), [1, 1, 1, 1, 2])

    def test_a_server_error_that_stays_fails_the_weekly_check_after_bounded_tries(self):
        def replies(url, attempt):
            if urlparse(url).path.endswith("/jobs"):
                raise _server_error(url, 502)
            return _github(url)

        with self.assertRaises(urllib.error.HTTPError):
            _weekly_over_http(self.budget, replies)

        sleeps = []

        def urlopen(request, timeout=None):
            raise _server_error(request.full_url, 503)

        with mock.patch.object(check_ci_budget.urllib.request, "urlopen", urlopen), mock.patch.object(
            check_ci_budget.time, "sleep", sleeps.append
        ), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(urllib.error.HTTPError):
            check_ci_budget._fetch_retrying("https://api.github.com/x", "t")
        self.assertEqual(sleeps, [2, 4, 8])

    def test_a_refused_request_is_not_tried_again(self):
        def replies(url, attempt):
            raise _server_error(url, 403)

        with self.assertRaises(urllib.error.HTTPError):
            _weekly_over_http(self.budget, replies)
        sleeps = []
        with mock.patch.object(
            check_ci_budget.urllib.request, "urlopen", lambda request, timeout=None: (_ for _ in ()).throw(_server_error(request.full_url, 403))
        ), mock.patch.object(check_ci_budget.time, "sleep", sleeps.append), self.assertRaises(urllib.error.HTTPError):
            check_ci_budget._fetch_retrying("https://api.github.com/x", "t")
        self.assertEqual(sleeps, [])

    def test_a_push_run_does_not_wait_on_a_server_error(self):
        """The per-push job only advises; it reports 'not checked' at once and never fails."""
        created = datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")
        env = {"GITHUB_TOKEN": "t", "GITHUB_RUN_ID": "99", "GITHUB_WORKFLOW": "CI"}
        for failing in ("/runs/99", "/runs/99/jobs"):
            sleeps = []
            asked = []

            def urlopen(request, timeout=None, failing=failing, asked=asked):
                asked.append(urlparse(request.full_url).path)
                if asked[-1].endswith(failing):
                    raise _server_error(request.full_url, 502)
                return _Reply({"created_at": created})

            out = io.StringIO()
            with mock.patch.object(check_ci_budget.urllib.request, "urlopen", urlopen), mock.patch.object(
                check_ci_budget.time, "sleep", sleeps.append
            ), mock.patch.dict(os.environ, env, clear=False), contextlib.redirect_stdout(out), contextlib.redirect_stderr(
                io.StringIO()
            ):
                result = check_ci_budget.main(
                    ["--this-run", "--repository", "example/repo", "--budget-file", str(self.budget)]
                )
            self.assertEqual(result, 0, failing)
            self.assertIn("not checked (HTTPError", out.getvalue(), failing)
            self.assertTrue(asked[-1].endswith(failing), asked)
            self.assertEqual(asked.count(asked[-1]), 1, asked)
            self.assertEqual(sleeps, [], failing)


class CutStepTest(unittest.TestCase):
    """A set-up step that has been cut must not keep the weekly check red until half the sample turns over."""

    # "Install the pinned NDK and CMake" in Wake-word prebuilt, newest run first, as sampled on 2026-12-02:
    # under 2 s since the packages came from a cache (2026-11-10), 9 to 28 s in the seven runs before.
    WAKE_WORD = [1, 1, 1, 9, 9, 18, 23, 16, 16, 28]

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.budget = Path(self.dir.name) / "budget.json"
        self.budget.write_text(json.dumps({"sample_size": 10, "budgets": {"CI": 400}, "setup_step": RULE}))

    def _weekly(self, newest_first):
        def jobs(run_id):
            return [_job("rebuild", _step("Install the pinned NDK and CMake", newest_first[run_id]))]

        return _weekly_over_http(self.budget, lambda url, _attempt: _github(url, jobs, runs=len(newest_first)))

    def test_a_step_whose_newest_run_is_within_budget_passes_despite_an_older_slow_median(self):
        self.assertGreater(sorted(self.WAKE_WORD)[4] + sorted(self.WAKE_WORD)[5], 20, "the median is over")
        result, out, _sleeps, _attempts = self._weekly(self.WAKE_WORD)
        self.assertEqual(result, 0, out)
        self.assertNotIn("SETUP", out)

    def test_a_step_still_slow_in_its_newest_run_fails(self):
        result, out, _sleeps, _attempts = self._weekly(self.WAKE_WORD[::-1])
        self.assertEqual(result, 1, out)
        self.assertIn("SETUP    CI / rebuild / Install the pinned NDK and CMake: median 12.5s > 10s per step (10 runs)", out)

    def test_one_cold_newest_run_does_not_fail(self):
        result, out, _sleeps, _attempts = self._weekly([40, 3, 3, 3, 3])
        self.assertEqual(result, 0, out)
        self.assertNotIn("SETUP", out)


class NewStepTest(unittest.TestCase):
    """One run of a step just added or renamed, usually a cold one, must not fail the weekly check on its own."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.budget = Path(self.dir.name) / "budget.json"
        self.budget.write_text(json.dumps({"sample_size": 10, "budgets": {"CI": 400}, "setup_step": RULE}))

    def _weekly(self, steps_by_run):
        def jobs(run_id):
            return [_job("API 27", *(_step(name, seconds) for name, seconds in steps_by_run[run_id]))]

        return _weekly_over_http(self.budget, lambda url, _attempt: _github(url, jobs, runs=len(steps_by_run)))

    def test_the_first_cold_run_of_a_renamed_step_does_not_fail(self):
        # The emulator job's install step was renamed with a new cache key: its first run downloads.
        runs = [[("Install the emulator image", 25)]] + [[("Install build SDK, NDK, and emulator image", 1)]] * 9
        result, out, _sleeps, _attempts = self._weekly(runs)
        self.assertEqual(result, 0, out)
        self.assertNotIn("SETUP", out)

    def test_a_new_step_slow_in_both_of_its_runs_fails(self):
        runs = [[("Install the emulator image", 25)]] * 2 + [[("Install build SDK, NDK, and emulator image", 1)]] * 8
        result, out, _sleeps, _attempts = self._weekly(runs)
        self.assertEqual(result, 1, out)
        self.assertIn("SETUP    CI / API 27 / Install the emulator image: median 25s > 10s per step (10 runs)", out)

    def test_a_new_step_warm_on_its_second_run_passes(self):
        runs = [[("Install the emulator image", 1)], [("Install the emulator image", 25)]]
        runs += [[("Install build SDK, NDK, and emulator image", 1)]] * 8
        result, out, _sleeps, _attempts = self._weekly(runs)
        self.assertEqual(result, 0, out)

    def test_a_push_still_warns_on_its_own_slow_new_step(self):
        created = datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")

        def fetch(url, _token):
            if "/jobs" in url:
                return {"jobs": [_job("API 27", _step("Install the emulator image", 25))]}
            return {"created_at": created}

        env = {"GITHUB_TOKEN": "t", "GITHUB_RUN_ID": "99", "GITHUB_WORKFLOW": "CI"}
        result, out = _main(["--this-run", "--repository", "example/repo", "--budget-file", str(self.budget)], fetch, env)
        self.assertEqual(result, 0)
        self.assertIn("::warning title=CI budget::Set-up step 'Install the emulator image' in job 'API 27' took 25s", out)


# Project rule: no CI job runs longer than ten minutes. A job's timeout-minutes
# is what fails it at ten, on GitHub and on the private CI alike (its runner enforces it too). A job
# listed here does no work of its own, and the reason says what bounds it instead.
JOB_MINUTES = 10
JOB_TIME_EXEMPT = {
    "release.yml verify": "waits for the source branch's checks on the source commit, at most 150 polls 10 s apart, and builds or tests nothing itself",
    "testbox.yml testbox": "keeps a machine open for one SSH session, and ends when that has been idle or after 30 minutes",
}


class WorkflowContractTest(unittest.TestCase):
    def setUp(self):
        self.config = json.loads((ROOT / ".github/ci-budget.json").read_text(encoding="utf-8"))
        self.workflows = {
            path.name: _load_yaml(path)
            for path in sorted((ROOT / ".github/workflows").glob("*.yml"))
        }

    def test_every_branch_push_workflow_has_a_budget(self):
        """A new workflow that runs on pushes to main must arrive with a budget."""
        on_push = set()
        for workflow in self.workflows.values():
            triggers = workflow.get(True, workflow.get("on", {}))
            push = triggers.get("push") if isinstance(triggers, dict) else None
            if isinstance(triggers, dict) and "push" in triggers and not (push or {}).get("tags"):
                on_push.add(workflow["name"])
        self.assertEqual(on_push, set(self.config["budgets"]))

    def test_release_branches_receive_the_same_push_checks_as_main(self):
        for path, workflow in self.workflows.items():
            triggers = workflow.get(True, workflow.get("on", {}))
            push = triggers.get("push") or {}
            if "main" in push.get("branches", []):
                self.assertIn("release/[0-9]+.[0-9]+", push["branches"], path)
                if path in {"ci.yml", "lint.yml", "security-analysis.yml"}:
                    self.assertNotIn("paths", push, path)
                    self.assertNotIn("paths-ignore", push, path)

    def test_every_budgeted_workflow_warns_on_its_own_slow_push(self):
        checked = set()
        for path, workflow in self.workflows.items():
            jobs = workflow["jobs"]
            for name, job in jobs.items():
                steps = " ".join(step.get("run", "") for step in job.get("steps", []))
                if "check_ci_budget.py --this-run" not in steps:
                    continue
                checked.add(workflow["name"])
                self.assertEqual(job["runs-on"], "ubuntu-24.04", path)
                self.assertTrue(job["if"].startswith("${{ always() && "), path)
                self.assertIn("github.event_name == 'push'", job["if"], path)
                self.assertIn("github.ref == 'refs/heads/main'", job["if"], path)
                self.assertEqual(set(job["needs"]), set(jobs) - {name}, path)
                self.assertEqual(job["permissions"]["actions"], "read", path)
                self.assertTrue(all(step.get("continue-on-error") for step in job["steps"]), path)
        self.assertEqual(checked, set(self.config["budgets"]))

    def test_every_job_fails_once_it_has_run_for_ten_minutes(self):
        exempt = set()
        for path, workflow in self.workflows.items():
            for name, job in workflow["jobs"].items():
                where = f"{path} {name}"
                if where in JOB_TIME_EXEMPT:
                    exempt.add(where)
                    continue
                limit = job.get("timeout-minutes")
                self.assertIsInstance(limit, int, f"{where} needs a numeric timeout-minutes")
                self.assertLessEqual(limit, JOB_MINUTES, where)
                for step in job.get("steps", []):
                    if "timeout-minutes" in step:
                        self.assertLessEqual(step["timeout-minutes"], limit, f"{where} {step.get('name')}")
        self.assertEqual(exempt, set(JOB_TIME_EXEMPT), "an exemption names a job that no longer exists")
        for where, reason in JOB_TIME_EXEMPT.items():
            self.assertGreaterEqual(len(reason.split()), 8, where)

    def test_no_workflow_budget_passes_ten_minutes(self):
        for workflow, seconds in self.config["budgets"].items():
            self.assertLessEqual(seconds, JOB_MINUTES * 60, workflow)

    def test_the_per_step_budget_is_ten_seconds_and_every_exemption_has_a_reason(self):
        rule = self.config["setup_step"]
        self.assertEqual(rule["budget_seconds"], 10)
        for step, reason in rule["exempt"].items():
            self.assertGreaterEqual(len(reason.split()), 8, step)


if __name__ == "__main__":
    unittest.main()
