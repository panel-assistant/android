#!/usr/bin/env python3
"""Build the DEX jar loaded by the root helper's app_process child."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


APKSIGNER_SHA256 = "3716d9311e55d2b0918a2fd9d54ba9e406c5f6abeea700b287f11259bc163dec"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    output = parser.parse_args().output
    root = Path(__file__).resolve().parents[2]
    sdk = Path(os.getenv("ANDROID_SDK_ROOT") or os.getenv("ANDROID_HOME") or "/opt/android-sdk")
    build_tools = sdk / "build-tools/36.0.0"
    apksigner = build_tools / "lib/apksigner.jar"
    if hashlib.sha256(apksigner.read_bytes()).hexdigest() != APKSIGNER_SHA256:
        raise SystemExit(f"Unexpected SHA-256 for {apksigner}")

    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        work = Path(temporary)
        classes = work / "classes"
        classes.mkdir()
        subprocess.run([
            "javac", "--release", "8", "-g:none", "-classpath", apksigner, "-d", classes,
            root / "helper/verifier/VerifyApk.java",
            root / "app/src/main/java/io/panelassistant/android/util/InstallPins.java",
        ], check=True)
        subprocess.run([
            build_tools / "d8", "--release", "--min-api", "26", "--output", work,
            apksigner, *sorted(classes.rglob("*.class")),
        ], check=True)
        dex, = work.glob("classes*.dex")
        with zipfile.ZipFile(work / "verifier.jar", "w") as jar:
            # ZipInfo's default timestamp is 1980-01-01, independent of build time.
            jar.writestr(zipfile.ZipInfo("classes.dex"), dex.read_bytes(), zipfile.ZIP_DEFLATED)
        (work / "verifier.jar").replace(output)


if __name__ == "__main__":
    main()
