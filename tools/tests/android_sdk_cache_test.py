"""The Android SDK cache must restore cleanly on a runner whose image already ships some packages.

On Blacksmith every job restored an entry that included two packages the runner image ships. tar
extracted the files, could not set the time or mode of the image's own directories, and exited 2,
so actions/cache reported a miss on every job and the job then archived the entry again
(2026-11-10 to 2026-11-30). .github/scripts/android-sdk-cache-plan.sh now lists only the packages
the runner lacks; these tests run that script and restore its plan with tar as actions/cache does.

Source-text reason for the workflow test at the end: the YAML files are the artifacts GitHub
Actions consumes; which paths a cache step names is the contract.
"""

import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
PLAN = ROOT / ".github/scripts/android-sdk-cache-plan.sh"
BUILD_SDK = ["cmdline-tools;22.0", "platforms;android-37.0", "build-tools;36.0.0", "ndk;27.0.12077973", "cmake;3.22.1"]
# What the Blacksmith image shipped when the restores failed.
ON_THE_IMAGE = ["platforms;android-37.0", "build-tools;36.0.0"]


def _load_yaml(path):
    """PyYAML where installed; otherwise Ruby's, which every GitHub-hosted image carries."""
    try:
        import yaml
    except ImportError:
        script = "puts JSON.dump(YAML.safe_load(File.read(ARGV[0]), aliases: true))"
        return json.loads(subprocess.check_output(["ruby", "-ryaml", "-rjson", "-e", script, str(path)]))
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def _passwordless_sudo():
    try:
        return subprocess.run(["sudo", "-n", "true"], capture_output=True).returncode == 0
    except OSError:  # no sudo here
        return False


def _directory(package):
    return package.replace(";", "/")


def _install(sdk, packages):
    for package in packages:
        nested = sdk / _directory(package) / "bin"
        nested.mkdir(parents=True)
        (nested / "tool").write_text(package)
        (sdk / _directory(package) / "source.properties").write_text("Pkg.Revision=1\n")


def _plan(sdk, packages):
    """Run the plan script and read its step outputs as GitHub does."""
    done = subprocess.run(
        ["bash", str(PLAN), *packages], env={**os.environ, "ANDROID_HOME": str(sdk)}, capture_output=True, text=True, check=True
    )
    lines = done.stdout.splitlines()
    start, end = lines.index("paths<<PATHS"), lines.index("PATHS")
    (key,) = [line.removeprefix("key=") for line in lines[end + 1 :] if line.startswith("key=")]
    return lines[start + 1 : end], key


class PlanTest(unittest.TestCase):
    def setUp(self):
        self.sdk = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.sdk)

    def test_packages_the_runner_image_ships_are_left_out_of_the_cache(self):
        _install(self.sdk, ON_THE_IMAGE)
        paths, key = _plan(self.sdk, BUILD_SDK)
        self.assertEqual(
            paths,
            [f"{self.sdk}/cmdline-tools/22.0", f"{self.sdk}/ndk/27.0.12077973", f"{self.sdk}/cmake/3.22.1"],
        )
        self.assertEqual(key, "cmdline-tools-22.0-ndk-27.0.12077973-cmake-3.22.1")

    def test_a_bare_runner_caches_every_package_under_a_key_of_its_own(self):
        paths, key = _plan(self.sdk, BUILD_SDK)
        self.assertEqual(paths, [f"{self.sdk}/{_directory(package)}" for package in BUILD_SDK])
        self.assertEqual(
            key, "cmdline-tools-22.0-platforms-android-37.0-build-tools-36.0.0-ndk-27.0.12077973-cmake-3.22.1"
        )

    def test_a_runner_with_every_package_caches_nothing(self):
        _install(self.sdk, BUILD_SDK)
        self.assertEqual(_plan(self.sdk, BUILD_SDK), ([], ""))

    def test_no_package_named_is_a_usage_error(self):
        done = subprocess.run(["bash", str(PLAN)], capture_output=True, text=True)
        self.assertEqual(done.returncode, 2)


class RestoreOverTheImageTest(unittest.TestCase):
    """Restores an entry with tar, as actions/cache does, over an SDK whose image packages are another user's."""

    def setUp(self):
        # Two users are needed: the image's owner and the job's. Root can run the job as another
        # user; an ordinary user (a hosted runner) can hand a directory to root with passwordless sudo.
        if os.geteuid() == 0 and shutil.which("setpriv"):
            self.as_job, job, chown = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"], "65534", ["chown"]
        elif os.geteuid() != 0 and _passwordless_sudo():
            self.as_job, job, chown = [], str(os.geteuid()), ["sudo", "-n", "chown"]
        else:
            self.skipTest("needs root or passwordless sudo to give a package directory to another user")
        self.work = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.work)
        os.chmod(self.work, 0o755)
        # The runner image's SDK: the job can write to it, and its packages are another user's.
        self.sdk = self.work / "sdk"
        _install(self.sdk, ON_THE_IMAGE)
        subprocess.run(["chmod", "-R", "a+rwx", str(self.sdk)], check=True)
        # An earlier job's complete SDK, from which that job saved the cache entry.
        self.saved_from = self.work / "saved-from"
        _install(self.saved_from, BUILD_SDK)
        subprocess.run([*chown, "-R", job, str(self.work)], check=True)
        self.addCleanup(subprocess.run, [*chown, "-R", str(os.geteuid()), str(self.work)], check=True)
        for package in ON_THE_IMAGE:
            subprocess.run([*chown, "-R", "0", str(self.sdk / _directory(package))], check=True)

    def _job(self, *command, **kwargs):
        return subprocess.run([*self.as_job, *command], capture_output=True, text=True, **kwargs)

    def _restore(self, packages):
        """Save the packages as one entry and extract it over the runner's SDK; return tar's result."""
        entry = self.work / "cache.tar"
        self._job("tar", "-cf", str(entry), "-C", str(self.saved_from), *map(_directory, packages), check=True)
        return self._job("tar", "-xf", str(entry), "-C", str(self.sdk))

    def test_an_entry_holding_an_image_package_fails_to_restore(self):
        """The hazard itself, so the next test cannot pass on a fixture that never fails."""
        restored = self._restore(BUILD_SDK)
        self.assertEqual(restored.returncode, 2, restored.stderr)
        self.assertIn("platforms/android-37.0: Cannot utime: Operation not permitted", restored.stderr)

    def test_the_planned_entry_restores_cleanly_and_completes_the_sdk(self):
        paths, _key = _plan(self.sdk, BUILD_SDK)
        planned = [package for package in BUILD_SDK if f"{self.sdk}/{_directory(package)}" in paths]
        self.assertEqual(planned, [package for package in BUILD_SDK if package not in ON_THE_IMAGE])
        restored = self._restore(planned)
        self.assertEqual(restored.returncode, 0, restored.stderr)
        for package in BUILD_SDK:
            self.assertTrue((self.sdk / _directory(package) / "source.properties").is_file(), package)


class WorkflowContractTest(unittest.TestCase):
    def test_every_android_sdk_cache_step_takes_its_paths_from_the_plan(self):
        restores = saves = 0
        for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
            for name, job in _load_yaml(path)["jobs"].items():
                steps = job.get("steps", [])
                by_id = {step["id"]: step for step in steps if "id" in step}
                for step in steps:
                    if not step.get("uses", "").startswith("actions/cache"):
                        continue
                    where = f"{path.name} {name} {step.get('name')}"
                    cached = str(step["with"]["path"])
                    self.assertNotIn("android/sdk", cached, f"{where} names an SDK path itself")
                    if not step["with"]["key"].startswith("android-sdk-"):
                        continue
                    plan_id = cached.removeprefix("${{ steps.").removesuffix(".outputs.paths }}")
                    self.assertEqual(cached, f"${{{{ steps.{plan_id}.outputs.paths }}}}", where)
                    self.assertEqual(
                        step["with"]["key"],
                        f"android-sdk-v2-${{{{ runner.os }}}}-${{{{ steps.{plan_id}.outputs.key }}}}",
                        where,
                    )
                    # An empty plan (nothing to cache, or not a Blacksmith runner) skips the step.
                    self.assertTrue(
                        step["if"].startswith(
                            f"startsWith(runner.name, 'blacksmith-') && steps.{plan_id}.outputs.paths != ''"
                        ),
                        where,
                    )
                    plan = by_id[plan_id]
                    self.assertLess(steps.index(plan), steps.index(step), where)
                    self.assertEqual(plan["if"], "startsWith(runner.name, 'blacksmith-')", where)
                    self.assertRegex(
                        plan["run"], r'^\.github/scripts/android-sdk-cache-plan\.sh ("[^"]+" )+>> "\$GITHUB_OUTPUT"$', where
                    )
                    if step["uses"].startswith("actions/cache/restore@"):
                        restores += 1
                    else:
                        self.assertTrue(step["uses"].startswith("actions/cache/save@"), where)
                        self.assertIn(".outputs.cache-hit != 'true'", step["if"], where)
                        saves += 1
        self.assertGreater(restores, 0, "no workflow restores the Android SDK cache; this test checked nothing")
        self.assertEqual(restores, saves)


if __name__ == "__main__":
    unittest.main()
