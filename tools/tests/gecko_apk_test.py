"""Run the bundled APK gate against both targets and mispackaged releases."""

from pathlib import Path
import subprocess
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

TOOLS = Path(__file__).resolve().parents[1]


class GeckoApkTest(unittest.TestCase):
    def test_release_gate(self):
        with tempfile.TemporaryDirectory() as temp:
            apk = Path(temp) / "unsigned.apk"

            def check(abi, *, extra=False, compressed=False, dex=True):
                with ZipFile(apk, "w") as out:
                    out.writestr(f"lib/{abi}/libxul.so", b"engine", ZIP_DEFLATED if compressed else ZIP_STORED)
                    if extra:
                        out.writestr("lib/x86/libother.so", b"other")
                    out.writestr("assets/omni.ja", b"assets")
                    out.writestr("assets/panel-gecko/manifest.json", b"{}")
                    out.writestr("classes.dex", b"main")
                    if dex:
                        out.writestr("classes2.dex", b"Lorg/mozilla/geckoview/GeckoView;")
                return subprocess.run(
                    ["python3", TOOLS / "check_gecko_apk.py", apk, abi],
                    capture_output=True, text=True, check=False,
                )

            for abi in ("arm64-v8a", "armeabi-v7a"):
                result = check(abi)
                self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("expected only", check(abi, extra=True).stderr)
            self.assertIn("uncompressed", check(abi, compressed=True).stderr)
            self.assertIn("missing GeckoView", check(abi, dex=False).stderr)

    def test_check_gecko_sharding(self):
        script = TOOLS.parent / ".github/scripts/check-gecko.sh"
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            log = root / "calls.log"
            gradlew = root / "gradlew"
            gradlew.write_text(f"#!/usr/bin/env bash\nprintf '%s\\n' \"$*\" >> {str(log)!r}\n")
            gradlew.chmod(0o755)

            def run(*args):
                log.unlink(missing_ok=True)
                result = subprocess.run(
                    ["bash", str(script), *args],
                    cwd=root, capture_output=True, text=True, check=False,
                )
                self.assertEqual(0, result.returncode, result.stderr)
                return log.read_text().splitlines()

            self.assertEqual(
                [
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest --no-daemon",
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=armeabi-v7a :app:compileDebugKotlin --no-daemon",
                ],
                run("--no-daemon"),
            )
            self.assertEqual(
                [
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest -Phapaneld.testShard=1/2 --info",
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=armeabi-v7a :app:compileDebugKotlin --info",
                ],
                run("-Phapaneld.testShard=1/2", "--info"),
            )
            self.assertEqual(
                [
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest -Phapaneld.testShard=2/2 --info",
                ],
                run("-Phapaneld.testShard=2/2", "--info"),
            )

            def source(path, text):
                file = root / "app/src" / path
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(text)

            shared = "test/kotlin/io/panelassistant/android"
            head = "package io.panelassistant.android"
            source(f"{shared}/dash/ReloadTest.kt", f"{head}.dash\nimport io.panelassistant.android.http.serve\n"
                   "class ReloadTest {\n val rig = DashboardRendererRig()\n val served = serve(PAGE)\n"
                   " val clock = io.panelassistant.android.util.ClockTest.fixed()\n}\ninternal class ReloadSlowlyTest")
            source(f"{shared}/dash/PagesTest.kt", f'{head}.dash\ninternal const val PAGE = "page"\nclass PagesTest')
            source(f"{shared}/http/ServerTest.kt", f"{head}.http\ninternal fun serve(page: String) = Routes(page)\nclass ServerTest")
            source(f"{shared}/http/RoutesTest.kt", f"{head}.http\ndata class Routes(val page: String)\nclass RoutesTest")
            source(f"{shared}/util/ClockTest.kt", f"{head}.util\nclass ClockTest {{\n companion object {{ fun fixed() = 0L }}\n}}")
            source(f"{shared}/other/PageTest.kt", f'{head}.other\ninternal const val PAGE = "other"\nclass PageTest')
            source(f"{shared}/VolumeTest.kt", f"{head}\nclass VolumeTest")
            source(f"{shared}/DashboardRendererRig.kt", f"{head}\nclass DashboardRendererRig")
            source("geckoTest/kotlin/io/panelassistant/android/gecko/BridgeTest.kt", f"{head}.gecko\nclass BridgeTest")
            self.assertEqual(
                [
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest"
                    " -Phapaneld.skipTestSources=app/build/skipped-test-sources.txt"
                    " --tests io.panelassistant.android.dash.ReloadTest"
                    " --tests io.panelassistant.android.dash.ReloadSlowlyTest"
                    " --tests io.panelassistant.android.gecko.BridgeTest --info",
                    "-Phapaneld.renderer=gecko -Phapaneld.abi=armeabi-v7a :app:compileDebugKotlin --info",
                ],
                run("--engine-tests", "--info"),
            )
            # The compile leaves out only tests that no chosen test uses, directly or through another one.
            self.assertEqual(
                ["io/panelassistant/android/VolumeTest.kt", "io/panelassistant/android/other/PageTest.kt"],
                (root / "app/build/skipped-test-sources.txt").read_text().split(),
            )
            # Nothing chosen from the shared tests is a broken rule, not a short run.
            (root / "app/src" / shared / "dash/ReloadTest.kt").unlink()
            log.unlink()
            broken = subprocess.run(["bash", str(script), "--engine-tests"], cwd=root, capture_output=True, check=False)
            self.assertNotEqual(0, broken.returncode)
            self.assertFalse(log.exists())

            # On the real sources the choice keeps each test that has caught a fault of the bundled engine.
            (root / "app").rename(root / "sample")
            (root / "app").symlink_to(TOOLS.parent / "app")
            chosen = {argument.rsplit(".", 1)[-1] for argument in run("--engine-tests")[0].split()}
            self.assertLessEqual(
                {"DashboardNetworkBlipTest", "DashboardButtonHomeReturnTest", "DashboardObserverListenerLifetimeTest",
                 "DashboardObserverReloadTest", "DashboardRendererGoneObserverCleanupTest", "GeckoBridgeStateTest"},
                chosen,
            )


if __name__ == "__main__":
    unittest.main()
