"""Check the contents of a single-ABI bundled-renderer APK before signing."""

import argparse
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile


def check_apk(path: Path, abi: str) -> None:
    if path.stat().st_size > 256 * 1024 * 1024:
        raise ValueError("GeckoView APK exceeds the 256 MiB upload limit")
    with ZipFile(path) as apk:
        files = apk.namelist()
        abis = {name.split("/")[1] for name in files if name.startswith("lib/") and name.endswith(".so")}
        if abis != {abi}:
            raise ValueError(f"expected only {abi}, found {sorted(abis)}")
        engine = f"lib/{abi}/libxul.so"
        for name in (engine, "assets/omni.ja", "assets/panel-gecko/manifest.json"):
            if files.count(name) != 1 or not apk.getinfo(name).file_size:
                raise ValueError(f"expected one nonempty {name}")
        if apk.getinfo(engine).compress_type != ZIP_STORED:
            raise ValueError("libxul.so must be stored uncompressed")
        if not any(
            b"Lorg/mozilla/geckoview/" in apk.read(name)
            for name in files if name.startswith("classes") and name.endswith(".dex")
        ):
            raise ValueError("missing GeckoView classes")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("abi", choices=("arm64-v8a", "armeabi-v7a"))
    args = parser.parse_args()
    check_apk(args.apk, args.abi)
