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
